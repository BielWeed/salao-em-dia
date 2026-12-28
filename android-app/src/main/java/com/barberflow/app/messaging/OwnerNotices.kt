package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.agenda.AGENDA_LOCALE
import com.barberflow.app.agenda.TIME_FORMATTER
import com.barberflow.app.clientesconversas.horaCurta
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.conversas.waitingForBarber
import com.barberflow.app.conversation.BookingChange
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BarberDao
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

/**
 * O que o robô acabou de fazer e o dono precisa saber no celular. É recolhido DENTRO da transação do lote e só entregue
 * depois que ela gravou ([OperationalMessageProcessor]): lote desfeito não avisa, evento repetido não avisa.
 */
sealed interface OwnerNotice {
    /**
     * O cliente desta conversa pediu um atendente ou o robô desistiu na 3ª mensagem não entendida (a conversa foi para HUMAN).
     * [at] é a hora do lote, para o limite de 1 aviso por 30 min.
     */
    data class BarberRequested(
        val conversationId: String,
        val at: Long = System.currentTimeMillis(),
        val robotDidNotUnderstand: Boolean = false,
    ) : OwnerNotice

    /**
     * A conversa deixou de esperar o barbeiro (cliente mandou "0" ou a pausa de 1 hora expirou sozinha):
     * o aviso do pedido sai da bandeja só depois da gravação. Com [resetThrottle] (retomada automática após 1 h),
     * age igual ao "Devolver ao robô" (`ownerReturned`), limpando também a janela de som de 30 min.
     */
    data class LeftWaiting(val conversationId: String, val resetThrottle: Boolean = false) : OwnerNotice

    /** O robô criou, cancelou ou remarcou um horário de verdade. [at] é a hora do lote, para saber o ano atual no aviso. */
    data class BookingChanged(val change: BookingChange, val at: Long = 0L) : OwnerNotice
}

/** Nome legível do cliente no aviso de horário (sanitizado contra bidi, controles e códigos técnicos `wa:`). */
internal fun bookingNoticeClientName(
    binding: MessagingBindingEntity?,
    client: ClientEntity?,
): String = when {
    binding != null -> safeConversationName(binding, client)
    client != null && client.nameConfirmed -> sanitizeClientDisplayNameOrNull(client.name) ?: "Cliente"
    else -> "Cliente"
}

/** Tudo que o aviso de horário precisa para ser escrito. Separado do banco para o texto ser testado sozinho. */
internal data class BookingNotice(
    val kind: BookingChangeKind,
    val appointmentId: String,
    val clientName: String,
    val startsAtEpochMs: Long,
    val previousStartsAtEpochMs: Long?,
    val serviceName: String,
    val professionalName: String,
    val zone: ZoneId,
    val nowEpochMs: Long = startsAtEpochMs,
)

/**
 * Um lote do WhatsApp (várias mensagens seguidas) pode marcar e remarcar, ou remarcar duas vezes, o MESMO horário. Como o
 * aviso lê o horário final no banco, entregar cada evento solto avisaria duas vezes e com o horário errado. Aqui o lote vira
 * o que o dono precisa saber, no máximo UM aviso por agendamento, na posição do primeiro evento dele:
 * - marcado + remarcado -> marcado, no horário final;
 * - remarcado A->B + B->C -> remarcado A->C (o horário final vem do banco; se voltou ao A, [OwnerNoticeDelivery] não avisa);
 * - marcado + cancelado -> nada (o dono nunca soube desse horário);
 * - remarcado + cancelado -> cancelado, liberando o horário que o dono conhecia (o A).
 * Avisos que não são de horário passam como estão, na mesma ordem.
 */
internal fun consolidateOwnerNotices(notices: List<OwnerNotice>): List<OwnerNotice> {
    val folded = LinkedHashMap<String, BookingChange?>()
    val lastAt = HashMap<String, Long>()
    for (notice in notices) {
        if (notice !is OwnerNotice.BookingChanged) continue
        val change = notice.change
        folded[change.appointmentId] = if (change.appointmentId in folded) mergeBookingChange(folded[change.appointmentId], change) else change
        if (notice.at > 0L) lastAt[change.appointmentId] = notice.at
    }
    val emitted = HashSet<String>()
    val result = ArrayList<OwnerNotice>(notices.size)
    for (notice in notices) {
        if (notice !is OwnerNotice.BookingChanged) {
            result += notice
            continue
        }
        val id = notice.change.appointmentId
        if (!emitted.add(id)) continue
        folded[id]?.let { result += OwnerNotice.BookingChanged(it, lastAt[id] ?: 0L) }
    }
    return result
}

private fun mergeBookingChange(earlier: BookingChange?, next: BookingChange): BookingChange? {
    if (earlier == null) return next
    return when (earlier.kind) {
        BookingChangeKind.BOOKED -> when (next.kind) {
            BookingChangeKind.CANCELLED -> null
            else -> earlier
        }
        BookingChangeKind.RESCHEDULED -> when (next.kind) {
            BookingChangeKind.RESCHEDULED -> earlier
            BookingChangeKind.CANCELLED -> BookingChange(BookingChangeKind.CANCELLED, next.appointmentId, earlier.previousStartsAtEpochMs ?: next.previousStartsAtEpochMs)
            BookingChangeKind.BOOKED -> next
        }
        BookingChangeKind.CANCELLED -> next
    }
}

/** Lê o que falta no banco (já gravado) e entrega o aviso. Nunca lança, para nada daqui derrubar o robô. */
internal object OwnerNoticeDelivery {
    private const val TAG = "OwnerNoticeDelivery"

    suspend fun deliver(context: Context, db: AppDatabase, notice: OwnerNotice) {
        try {
            when (notice) {
                is OwnerNotice.BarberRequested -> deliverBarberRequest(context, db, notice.conversationId, notice.at, notice.robotDidNotUnderstand)
                is OwnerNotice.LeftWaiting -> if (notice.resetThrottle) {
                    BarberRequestAlerts(context).ownerReturned(notice.conversationId)
                } else {
                    BarberRequestAlerts(context).cancel(notice.conversationId)
                }
                is OwnerNotice.BookingChanged -> deliverBooking(context, db, notice.change, notice.at)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "aviso ao dono não saiu: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun deliverBarberRequest(
        context: Context,
        db: AppDatabase,
        conversationId: String,
        at: Long,
        robotDidNotUnderstand: Boolean = false,
    ) {
        // Captura a geração antes de ler o Room: qualquer cancel()/ownerReturned()/cancelAll() concorrente
        // sobe a geração sob BarberRequestAlerts.LOCK e aborta a postagem sem consultar o banco dentro da trava.
        val generation = BarberRequestAlerts.generationOf(conversationId)
        val dao = db.dao()
        val binding = dao.messagingBinding(conversationId) ?: return
        val session = dao.conversation(conversationId) ?: return
        val client = binding.clientId?.let { dao.client(it) }
        // A conversa pode ter sido bloqueada, devolvida ou deixado de esperar entre a gravação e agora: usa a mesma regra da tela Clientes.
        val displayName = if (robotDidNotUnderstand) {
            if (!isLoopBreakerHumanWait(binding, session)) return
            if (conversationDisplayState(binding, session, now = at) != ConversationDisplayState.NEEDS_YOU) return
            safeConversationName(binding, client)
        } else {
            val waiting = waitingForBarber(listOf(binding), listOf(session), listOfNotNull(client), now = at).firstOrNull()
                ?: return
            waiting.name
        }
        val notUnderstoodReturnsAtEpochMs = if (robotDidNotUnderstand) {
            if (binding.pausedAt > Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS) {
                Long.MAX_VALUE
            } else {
                binding.pausedAt + PAUSE_AUTO_RESUME_MS
            }
        } else {
            null
        }
        val notUnderstoodReturnsAt = notUnderstoodReturnsAtEpochMs?.let {
            horaCurta(it, businessZone(dao))
        }
        // Cliente que alterna "atendente"/"0" ou "0"/texto inválido não faz o celular do dono tocar sem parar: o aviso TOCA no
        // máximo 1 vez por conversa a cada 30 min. Dentro da janela ele continua aparecendo na bandeja, só que sem som nem vibração.
        val throttle = BarberRequestThrottle(context)
        val rings = throttle.allows(conversationId, at)
        // A mesma regra de nome da tela Conversas: nome confirmado do cadastro, senão o rótulo do contato (nunca o nome provisório).
        // Revalidação e throttle.record rodam atomicamente sob BarberRequestAlerts.LOCK junto com cancel()/ownerReturned().
        BarberRequestAlerts(context).raise(
            conversationId = conversationId,
            displayName = displayName,
            silent = !rings,
            // A mesma hora que a tela Clientes mostra.
            notUnderstoodReturnsAt = notUnderstoodReturnsAt,
            stillValid = { BarberRequestAlerts.generationOf(conversationId) == generation },
            onPosted = { if (rings) throttle.record(conversationId, at) },
            notUnderstoodReturnsAtEpochMs = notUnderstoodReturnsAtEpochMs,
            nowMs = at,
        )
    }

    private suspend fun businessZone(dao: BarberDao): ZoneId = try {
        ZoneId.of(dao.settingsValue()?.timezone ?: "America/Sao_Paulo")
    } catch (_: java.time.DateTimeException) {
        ZoneId.of("America/Sao_Paulo")
    }

    private suspend fun deliverBooking(context: Context, db: AppDatabase, change: BookingChange, at: Long) {
        if (DataMaintenanceLock.isMaintenanceActive) return
        // Captura a geração antes de ler o Room: qualquer cancelAll() concorrente sobe a geração
        // sob BookingAlerts.LOCK e aborta a postagem sem consultar o banco dentro da trava.
        val generation = BookingAlerts.currentGeneration()
        val dao = db.dao()
        val appointment = dao.appointment(change.appointmentId) ?: return
        val expected = if (change.kind == BookingChangeKind.CANCELLED) "CANCELLED" else "CONFIRMED"
        // O horário pode ter mudado de novo entre a gravação e agora: avisa só o estado que ainda é verdade.
        if (appointment.status != expected) return
        // Remarcou e voltou ao mesmo horário dentro do lote: para o dono nada mudou, e "10:00 → 10:00" não ajuda ninguém.
        if (change.kind == BookingChangeKind.RESCHEDULED && change.previousStartsAtEpochMs == appointment.startsAtEpochMs) return
        val client = dao.client(appointment.clientId)
        val binding = dao.bindingsForClient(appointment.clientId).firstOrNull()
        val name = bookingNoticeClientName(binding, client)
        val zone = businessZone(dao)
        if (DataMaintenanceLock.isMaintenanceActive) return
        BookingAlerts(context).raise(
            BookingNotice(
                kind = change.kind,
                appointmentId = appointment.id,
                clientName = name,
                startsAtEpochMs = appointment.startsAtEpochMs,
                previousStartsAtEpochMs = change.previousStartsAtEpochMs,
                // Com "qualquer profissional" o agendamento já guarda o escolhido.
                serviceName = dao.service(appointment.serviceId)?.name ?: "Serviço",
                professionalName = dao.professional(appointment.professionalId)?.name ?: "Profissional",
                zone = zone,
                nowEpochMs = if (at > 0L) at else System.currentTimeMillis(),
            ),
            stillValid = { BookingAlerts.currentGeneration() == generation },
        )
    }

    /** Apagar os dados ou restaurar uma cópia: nenhum aviso de cliente ou horário pode ficar na bandeja. Nunca lança. */
    fun cancelAll(context: Context) {
        try {
            // Invalida entregas em voo antes de limpar throttle e bandeja para nenhuma entrega tardia repor aviso ou limite.
            BarberRequestAlerts.invalidateAll()
            BookingAlerts.invalidateAll()
            BarberRequestThrottle(context).clear()
            BlindWindowNotice(context).clear()
            RobotWatchState(context).clearBlindWindow()
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            for (active in manager.activeNotifications) {
                if (active.id == BarberRequestAlerts.NOTIFICATION_ID ||
                    active.id == BookingAlerts.NOTIFICATION_ID ||
                    active.id == BlindWindowNotice.NOTIFICATION_ID
                ) {
                    manager.cancel(active.tag, active.id)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar os avisos de cliente: ${error.javaClass.simpleName}")
        }
    }
}

/**
 * Aviso no celular quando o robô marca, cancela ou remarca um horário (plano aprovado 18/12/2026).
 *
 * - Canal `agenda_robo`, id 7106, uma notificação por TIPO de evento: `novo:<id>`, `cancelado:<id>`, `remarcado:<id>:<novoInicio>`
 *   (um não apaga o outro; o mesmo evento repetido substitui a si mesmo e não toca de novo).
 * - Toque abre o app em Hoje. Na tela bloqueada só aparece a versão genérica, sem nome.
 * - Nunca lança: sem permissão ou com erro do sistema, não posta e segue.
 */
internal class BookingAlerts(
    context: Context,
    private val notifier: ((String?, Int, Notification) -> Unit)? = null,
) {
    private val context: Context = context.applicationContext ?: context

    fun raise(
        notice: BookingNotice,
        stillValid: () -> Boolean = { true },
    ): Boolean = try {
        synchronized(LOCK) {
            if (DataMaintenanceLock.isMaintenanceActive) {
                false
            } else if (!RobotAlerts.canPost(context)) {
                false
            } else {
                ensureChannel()
                if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) {
                    false
                } else if (DataMaintenanceLock.isMaintenanceActive || !stillValid()) {
                    false
                } else {
                    val tag = tagFor(notice)
                    val notification = build(notice, tag)
                    val send = notifier
                    if (send != null) {
                        send(tag, NOTIFICATION_ID, notification)
                    } else {
                        val manager = context.getSystemService(NotificationManager::class.java)
                            ?: throw IllegalStateException("NotificationManager unavailable")
                        manager.notify(tag, NOTIFICATION_ID, notification)
                    }
                    true
                }
            }
        }
    } catch (error: Exception) {
        Log.w(TAG, "aviso de horário não saiu: ${error.javaClass.simpleName}")
        false
    }

    private fun build(notice: BookingNotice, tag: String): Notification {
        val title = title(notice.kind, notice.clientName)
        val text = text(notice)
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID * 31 + tag.hashCode(),
            // Abre em Hoje: sem atalho para um dia específico da Agenda.
            MainActivity.openTabIntent(context, MainTab.HOJE, Uri.Builder().scheme("barberflow").authority("horario").appendPath(tag).build()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val generic = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(publicTitle(notice.kind))
            .build()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(generic)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .keepSoundOnAndroid16()
            .build()
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                enableVibration(true)
                description = "Avisa quando o robô marca, cancela ou remarca um horário."
            },
        )
    }

    companion object {
        private const val TAG = "BookingAlerts"
        private val LOCK = Any()
        private var generation = 0L
        const val CHANNEL_ID = "agenda_robo"
        const val CHANNEL_NAME = "Horários marcados pelo robô"
        const val NOTIFICATION_ID = 7106

        /**
         * Época monotônica em memória para detectar [invalidateAll] concorrente (acionado por [OwnerNoticeDelivery.cancelAll])
         * entre a leitura do Room e a postagem sob [LOCK], sem fazer consulta bloqueante dentro da trava.
         */
        internal fun currentGeneration(): Long = synchronized(LOCK) { generation }

        internal fun invalidateAll() = synchronized(LOCK) {
            generation++
        }

        private val DAY_MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM", AGENDA_LOCALE)
        private val DAY_MONTH_YEAR: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy", AGENDA_LOCALE)

        fun tagFor(notice: BookingNotice): String = when (notice.kind) {
            BookingChangeKind.BOOKED -> "novo:${notice.appointmentId}"
            BookingChangeKind.CANCELLED -> "cancelado:${notice.appointmentId}"
            BookingChangeKind.RESCHEDULED -> "remarcado:${notice.appointmentId}:${notice.startsAtEpochMs}"
        }

        fun title(kind: BookingChangeKind, clientName: String): String {
            val safeName = sanitizeClientDisplayNameOrNull(clientName) ?: "Cliente"
            return when (kind) {
                BookingChangeKind.BOOKED -> "Novo horário: $safeName"
                BookingChangeKind.CANCELLED -> "Horário cancelado: $safeName"
                BookingChangeKind.RESCHEDULED -> "Horário remarcado: $safeName"
            }
        }

        fun publicTitle(kind: BookingChangeKind): String = when (kind) {
            BookingChangeKind.BOOKED -> "Novo horário marcado pelo robô"
            BookingChangeKind.CANCELLED -> "Horário cancelado pelo robô"
            BookingChangeKind.RESCHEDULED -> "Horário remarcado pelo robô"
        }

        fun text(notice: BookingNotice): String {
            val todayYear = Instant.ofEpochMilli(notice.nowEpochMs).atZone(notice.zone).year
            fun dayAndTime(epochMs: Long): String {
                val at = Instant.ofEpochMilli(epochMs).atZone(notice.zone)
                val dayFormatter = if (at.year == todayYear) DAY_MONTH else DAY_MONTH_YEAR
                return "${at.format(dayFormatter)} às ${at.format(TIME_FORMATTER)}"
            }
            return when (notice.kind) {
                BookingChangeKind.BOOKED -> {
                    val at = Instant.ofEpochMilli(notice.startsAtEpochMs).atZone(notice.zone)
                    val weekday = at.dayOfWeek.getDisplayName(TextStyle.FULL, AGENDA_LOCALE)
                        .replaceFirstChar { it.titlecase(AGENDA_LOCALE) }
                    "$weekday ${dayAndTime(notice.startsAtEpochMs)} · ${notice.serviceName} com ${notice.professionalName}"
                }
                BookingChangeKind.CANCELLED ->
                    "${dayAndTime(notice.previousStartsAtEpochMs ?: notice.startsAtEpochMs)} ficou livre"
                BookingChangeKind.RESCHEDULED -> {
                    val old = notice.previousStartsAtEpochMs
                    if (old == null) "Agora ${dayAndTime(notice.startsAtEpochMs)}"
                    else "${dayAndTime(old)} → ${dayAndTime(notice.startsAtEpochMs)}"
                }
            }
        }
    }
}

/**
 * Limite de 1 TOQUE do aviso "quer falar com alguém do salão" por conversa a cada 30 minutos (dentro da janela o aviso sai silencioso).
 *
 * Fica em SharedPreferences (não em memória): sobrevive a reinício do serviço, e o app limpo/restaurado zera junto com os
 * dados (ver [OwnerNoticeDelivery.cancelAll]). A chave é o identificador da conversa, que já é um hash e não tem telefone.
 * Só guarda a hora; entradas com mais de 30 min são varridas a cada gravação, então o arquivo nunca cresce.
 */
internal class BarberRequestThrottle(context: Context) {
    private val preferences = (context.applicationContext ?: context).getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun allows(conversationId: String, at: Long): Boolean = synchronized(THROTTLE_LOCK) {
        val last = preferences.getLong(KEY_PREFIX + conversationId, Long.MIN_VALUE)
        // Relógio recuado ou marca inválida/negativa: o aviso ao dono vale mais que o limite, deixa passar.
        last < 0L || at < last || at - last >= WINDOW_MS
    }

    fun record(conversationId: String, at: Long) = synchronized(THROTTLE_LOCK) {
        val editor = preferences.edit()
        for ((key, value) in preferences.all) {
            if (key.startsWith(KEY_PREFIX) && value is Long && (value < 0L || at < value || at - value >= WINDOW_MS)) {
                editor.remove(key)
            }
        }
        editor.putLong(KEY_PREFIX + conversationId, at).apply()
    }

    /** O dono devolveu a conversa: o próximo pedido dela volta a tocar. */
    fun forget(conversationId: String) {
        synchronized(THROTTLE_LOCK) {
            val editor = preferences.edit().remove(KEY_PREFIX + conversationId)
            if (Looper.myLooper() == Looper.getMainLooper()) editor.apply() else editor.commit()
        }
    }

    fun clear() {
        synchronized(THROTTLE_LOCK) {
            val editor = preferences.edit().clear()
            if (Looper.myLooper() == Looper.getMainLooper()) editor.apply() else editor.commit()
        }
    }

    companion object {
        const val WINDOW_MS = 30 * 60_000L
        private val THROTTLE_LOCK = Any()
        private const val FILE = "barber_request_throttle"
        private const val KEY_PREFIX = "last_"
    }
}
