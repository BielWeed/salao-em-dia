package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.conversation.extractFirstName
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Aviso no celular quando um cliente pede para falar com o barbeiro (plano aprovado 18/12/2026).
 *
 * Regras que esta classe garante:
 * - Uma notificação POR CONVERSA (`tag = conversationId`, id 7105): o mesmo pedido de novo substitui o primeiro.
 * - Nunca lança para dentro do robô: sem permissão, com notificações desligadas ou com erro do sistema, não posta e segue.
 * - Na tela bloqueada só aparece a versão genérica, sem o nome do cliente (`VISIBILITY_PRIVATE` + versão pública).
 * - Toque e "Ver cliente" abrem a tela Clientes; "Já atendi, devolver ao robô" vai para [ReturnToRobotReceiver].
 * - Cada conversa tem as próprias intenções (`data` única), explícitas e imutáveis: uma notificação nunca age sobre outra.
 */
internal class BarberRequestAlerts(
    context: Context,
    /** Costura de teste: troca a entrega ao sistema (para simular `SecurityException`). */
    private val notifier: ((String?, Int, Notification) -> Unit)? = null,
) {
    private val context: Context = context.applicationContext ?: context

    /**
     * Devolve `true` só se a notificação saiu de verdade. Nunca lança.
     * [silent]: fica na bandeja (o dono sempre vê quem espera) mas sem som nem vibração, para o celular não tocar de novo.
     * [notUnderstoodReturnsAt]: o robô parou porque não entendeu (o cliente NÃO pediu ninguém) e volta sozinho nessa hora ("11:12").
     * [stillValid] e [onPosted]: rodam sob [LOCK] em conjunto com [cancel] e [ownerReturned]. [onPosted] só dispara
     * quando o aviso saiu com som ([silent] == false e canal audível), para canal silenciado não queimar o throttle.
     * Ordem de travas: Room/`DataMaintenanceLock` são sempre liberados ANTES de adquirir [LOCK] (nunca consultar Room
     * dentro de [LOCK], porque [ownerReturned] também é chamado pela tela Clientes na thread principal).
     */
    fun raise(
        conversationId: String,
        displayName: String,
        silent: Boolean = false,
        notUnderstoodReturnsAt: String? = null,
        stillValid: () -> Boolean = { true },
        onPosted: () -> Unit = {},
        notUnderstoodReturnsAtEpochMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = try {
        synchronized(LOCK) {
            if (!RobotAlerts.canPost(context)) {
                false
            } else {
                ensureChannel()
                // Canal desligado pelo dono: o Android descarta o aviso sem erro. Devolver `false` evita gastar a janela de 30 min
                // de toque com um aviso que nunca apareceu.
                if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) {
                    false
                } else if (!stillValid()) {
                    false
                } else {
                    deliver(
                        conversationId,
                        build(
                            conversationId = conversationId,
                            displayName = displayName,
                            silent = silent,
                            notUnderstoodReturnsAt = notUnderstoodReturnsAt,
                            notUnderstoodReturnsAtEpochMs = notUnderstoodReturnsAtEpochMs,
                            nowMs = nowMs,
                        ),
                    )
                    // Canal silenciado (IMPORTANCE_LOW/MIN) ou aviso silencioso: posta na bandeja, mas não queima a guarda de som.
                    if (!silent && RobotAlerts.isChannelAudible(context, CHANNEL_ID)) {
                        onPosted()
                    }
                    true
                }
            }
        }
    } catch (error: Exception) {
        Log.w(TAG, "aviso de pedido do barbeiro não saiu: ${error.javaClass.simpleName}")
        false
    }

    /** Tira o aviso desta conversa da bandeja e invalida entregas concorrentes em voo. Nunca lança. */
    fun cancel(conversationId: String) {
        synchronized(LOCK) {
            invalidateLocked(conversationId)
            cancelLocked(conversationId)
        }
    }

    private fun cancelLocked(conversationId: String) {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(conversationId, NOTIFICATION_ID)
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar o aviso de pedido do barbeiro: ${error.javaClass.simpleName}")
        }
    }

    private fun deliver(conversationId: String, notification: Notification) {
        val send = notifier
        if (send != null) {
            send(conversationId, NOTIFICATION_ID, notification)
        } else {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: throw IllegalStateException("NotificationManager unavailable")
            manager.notify(conversationId, NOTIFICATION_ID, notification)
        }
    }

    /**
     * O DONO devolveu a conversa (botão da notificação, cartão da tela Clientes, tela Conversas): tira o aviso, invalida
     * entregas concorrentes em voo e zera o limite de 30 min dessa conversa sob [LOCK], para um novo pedido do mesmo
     * cliente tocar de novo. Não é o "0" do cliente (esse só tira o aviso).
     */
    fun ownerReturned(conversationId: String) {
        synchronized(LOCK) {
            invalidateLocked(conversationId)
            cancelLocked(conversationId)
            try {
                BarberRequestThrottle(context).forget(conversationId)
            } catch (error: Exception) {
                Log.w(TAG, "não consegui zerar o limite de avisos: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun build(
        conversationId: String,
        displayName: String,
        silent: Boolean = false,
        notUnderstoodReturnsAt: String? = null,
        notUnderstoodReturnsAtEpochMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Notification {
        // Sem nome de verdade (rótulo que o próprio app inventa, ou vazio): título genérico e "essa pessoa" no corpo.
        val named = !isPlaceholderName(displayName)
        val publicTitle = if (notUnderstoodReturnsAt != null) ClientesTextos.ROBO_NAO_ENTENDEU else PUBLIC_TITLE
        val title = when {
            !named -> publicTitle
            notUnderstoodReturnsAt != null -> displayName
            else -> title(displayName)
        }
        val text = if (notUnderstoodReturnsAt != null) {
            ClientesTextos.statusNaoEntendeuTexto(notUnderstoodReturnsAt)
        } else {
            text(if (named) extractFirstName(displayName) else null)
        }
        val data = dataFor(conversationId)
        val open = PendingIntent.getActivity(
            context,
            requestCode(conversationId),
            MainActivity.openTabIntent(context, MainTab.CLIENTES, data),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val giveBack = PendingIntent.getBroadcast(
            context,
            requestCode(conversationId),
            ReturnToRobotReceiver.intentFor(context, conversationId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val generic = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(publicTitle)
            .build()
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .addAction(NotificationCompat.Action.Builder(0, ACTION_VIEW, open).build())
            // Desfaz o silêncio do robô naquela conversa: no Android 12+ pede o desbloqueio do celular antes.
            .addAction(NotificationCompat.Action.Builder(0, ACTION_GIVE_BACK, giveBack).setAuthenticationRequired(true).build())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(generic)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(silent)
            .keepSoundOnAndroid16()
        if (notUnderstoodReturnsAt != null) {
            builder.setTimeoutAfter(notUnderstoodTimeoutMs(notUnderstoodReturnsAtEpochMs, nowMs))
        }
        return builder.build()
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        // Criar um canal que já existe não muda nada: o que o dono ajustou nas configurações do celular vale.
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                enableVibration(true)
                description = "Avisa quando uma cliente pede para falar com alguém do salão e o robô para de responder."
            },
        )
    }

    companion object {
        private const val TAG = "BarberRequestAlerts"
        private val LOCK = Any()
        internal const val MAX_TRACKED_CONVERSATIONS = 256
        private var nextGeneration = 0L
        private var evictedGeneration = 0L
        private val invalidations = LinkedHashMap<String, Long>()
        const val CHANNEL_ID = "pedido_barbeiro"

        /**
         * Época monotônica em memória para detectar [cancel], [ownerReturned] ou [invalidateAll] concorrentes
         * entre a leitura do Room e a postagem sob [LOCK], sem fazer consulta Room bloqueante dentro da trava.
         */
        internal fun generationOf(conversationId: String): Long = synchronized(LOCK) {
            maxOf(evictedGeneration, invalidations[conversationId] ?: 0L)
        }

        internal fun invalidateAll() = synchronized(LOCK) {
            nextGeneration++
            evictedGeneration = nextGeneration
            invalidations.clear()
        }

        private fun invalidateLocked(conversationId: String) {
            nextGeneration++
            invalidations.remove(conversationId)
            invalidations[conversationId] = nextGeneration
            while (invalidations.size > MAX_TRACKED_CONVERSATIONS) {
                val oldest = invalidations.entries.iterator()
                if (!oldest.hasNext()) break
                val entry = oldest.next()
                evictedGeneration = maxOf(evictedGeneration, entry.value)
                oldest.remove()
            }
        }
        const val CHANNEL_NAME = "Cliente pediu atendimento"
        const val NOTIFICATION_ID = 7105
        const val PUBLIC_TITLE = "Uma cliente quer falar com alguém do salão"
        const val ACTION_VIEW = "Ver cliente"
        const val ACTION_GIVE_BACK = "Já atendi, devolver ao robô"

        fun title(name: String): String = "$name quer falar com alguém do salão"

        /**
         * Rótulos que o PRÓPRIO app põe no lugar de um nome que não veio: "Conversa" (o WhatsApp não mandou nome do contato:
         * `OperationalNotificationParser` e `OperationalMessageProcessor`), "Contato" (`safeConversationName`, sem rótulo
         * nenhum) e "Cliente WhatsApp" (o cadastro provisório do robô). Comparação pelo texto inteiro: um contato que se
         * chama "Conversa Fiada Barbearia" é um nome de verdade.
         */
        internal fun isPlaceholderName(name: String): Boolean =
            name.isBlank() || PLACEHOLDER_NAMES.any { it.equals(name.trim(), ignoreCase = true) }

        private val PLACEHOLDER_NAMES = listOf("Conversa", "Contato", "Cliente WhatsApp")

        fun text(firstName: String?): String =
            "O robô parou de responder ${firstName ?: "essa pessoa"}. Responda no WhatsApp e, quando terminar, devolva ao robô na tela Clientes."

        /** `data` única por conversa: sem isso o Android trataria as intenções de duas conversas como a mesma. */
        internal fun dataFor(conversationId: String): Uri =
            Uri.Builder().scheme("barberflow").authority("pedido-barbeiro").appendPath(conversationId).build()

        private fun requestCode(conversationId: String): Int = NOTIFICATION_ID * 31 + conversationId.hashCode()

        private fun notUnderstoodTimeoutMs(returnsAtEpochMs: Long?, nowMs: Long): Long {
            if (returnsAtEpochMs == null || returnsAtEpochMs == Long.MAX_VALUE) return PAUSE_AUTO_RESUME_MS
            if (returnsAtEpochMs <= nowMs) return 1L
            val remaining = returnsAtEpochMs - nowMs
            return if (remaining <= 0L) PAUSE_AUTO_RESUME_MS else remaining.coerceAtMost(PAUSE_AUTO_RESUME_MS)
        }
    }
}

/**
 * O botão "Já atendi, devolver ao robô" da notificação. Não exportado: só recebe a intenção imutável que o próprio app
 * pôs na notificação. Valida a ação e o formato do id ANTES de abrir o banco e roda o MESMO caminho seguro do cartão
 * da tela Clientes ([ConversationBindings.returnToRobot] com `requireWaitingForBarber`): nunca desbloqueia, nunca tira
 * a pausa geral do robô, não age durante restauração ou apagamento e, se não conseguir devolver, deixa o aviso lá.
 */
class ReturnToRobotReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_RETURN_TO_ROBOT) return
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID) ?: return
        if (!ID_REGEX.matches(conversationId)) return
        val app = context.applicationContext ?: context
        // goAsync mantém o receptor vivo enquanto o trabalho de fundo termina (limite curto: a devolução é uma gravação
        // pequena). Fora de uma entrega real do Android (chamada direta nos testes) ele devolve null.
        val finished = AtomicBoolean(false)
        var pending: PendingResult? = null
        var dispatched = false
        try {
            pending = goAsync()
            val goAsyncStartedElapsed = elapsedClock()
            val pendingResult = pending
            background(
                Runnable {
                    try {
                        val waitedMs = (elapsedClock() - goAsyncStartedElapsed).coerceAtLeast(0L)
                        val remainingTimeoutMs = TIMEOUT_MS - waitedMs
                        if (remainingTimeoutMs <= 0L) {
                            Log.w(TAG, "devolução ao robô demorou demais")
                        } else {
                            runBlocking { withTimeout(remainingTimeoutMs) { handle(app, conversationId) } }
                        }
                    } catch (cancelled: CancellationException) {
                        Log.w(TAG, "devolução ao robô demorou demais")
                    } catch (error: Exception) {
                        Log.w(TAG, "devolução ao robô não concluída: ${error.javaClass.simpleName}")
                    } finally {
                        if (finished.compareAndSet(false, true)) pendingResult?.finish()
                    }
                },
            )
            dispatched = true
        } finally {
            if (!dispatched && finished.compareAndSet(false, true)) pending?.finish()
        }
    }

    private suspend fun handle(context: Context, conversationId: String) {
        val db = databaseProvider(context)
        val alerts = BarberRequestAlerts(context)
        val settings = MessagingSettings(context)
        val bindings = ConversationBindings(
            db,
            onLeftWaiting = { alerts.ownerReturned(it) },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                recordUnsentConfirmationWarning(db, settings, clientId, confirmations)
            },
        )
        when (bindings.returnToRobot(conversationId, requireWaitingForBarber = true)) {
            // Devolveu: o próprio gancho já tirou o aviso.
            ReturnToRobotResult.RETURNED -> Unit
            // A conversa já não espera mais o barbeiro (devolvida, bloqueada, apagada): o aviso ficou velho.
            ReturnToRobotResult.NOT_WAITING -> alerts.cancel(conversationId)
            // Cliente em duas conversas, manutenção ou falha: continua esperando, o aviso continua.
            ReturnToRobotResult.CLIENT_LINKED_ELSEWHERE, ReturnToRobotResult.MAINTENANCE, ReturnToRobotResult.FAILED -> Unit
        }
    }

    companion object {
        private const val TAG = "ReturnToRobotReceiver"
        const val ACTION_RETURN_TO_ROBOT = "com.barberflow.app.action.RETURN_TO_ROBOT"
        const val EXTRA_CONVERSATION_ID = "com.barberflow.app.extra.CONVERSATION_ID"
        private const val TIMEOUT_MS = 8_000L
        private val ID_REGEX = Regex("wa:[0-9a-f]{64}")
        private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "devolver-ao-robo").apply { isDaemon = true } }

        @Volatile internal var background: (Runnable) -> Unit = { task -> worker.execute(task) }
        @Volatile internal var databaseProvider: (Context) -> AppDatabase = { AppDatabase.open(it) }
        @Volatile internal var elapsedClock: () -> Long = SystemClock::elapsedRealtime

        internal fun resetForTest() {
            background = { task -> worker.execute(task) }
            databaseProvider = { AppDatabase.open(it) }
            elapsedClock = SystemClock::elapsedRealtime
        }

        /** Intenção explícita, com `data` única por conversa (o Android compara por ela e não pelos extras). */
        fun intentFor(context: Context, conversationId: String): Intent =
            Intent(context, ReturnToRobotReceiver::class.java)
                .setAction(ACTION_RETURN_TO_ROBOT)
                .setData(BarberRequestAlerts.dataFor(conversationId))
                .putExtra(EXTRA_CONVERSATION_ID, conversationId)
    }
}
