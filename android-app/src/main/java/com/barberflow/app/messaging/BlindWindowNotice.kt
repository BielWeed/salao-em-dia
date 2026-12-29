package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Aviso único à dona com os clientes que escreveram durante uma janela de cegueira e passaram do limite de 60 min.
 *
 * Regras que esta classe garante:
 * - UMA notificação por janela, mesmo id ([NOTIFICATION_ID]), atualizada conforme a varredura encontra clientes,
 *   com `setOnlyAlertOnce(true)` para tocar uma única vez por janela.
 * - As gravações rápidas são consolidadas em UM único `notify()` ~1 s depois ([POST_DELAY_MS]) lido das preferências,
 *   evitando descarte silencioso pelo Android ("Shedding update") acima de ~5 atualizações/s.
 * - Nomes formatados até 5, depois "e mais N"; deduplicados por conversa dentro da mesma janela.
 * - Na tela bloqueada aparece só o título genérico com a contagem, sem nome de cliente (`VISIBILITY_PRIVATE`).
 * - Toque abre o WhatsApp Business (`com.whatsapp.w4b`), com fallback para abrir o próprio app ([MainActivity]).
 * - Nunca lança: sem permissão, com canal bloqueado ou erro do sistema, não posta e segue.
 */
internal class BlindWindowNotice internal constructor(
    context: Context,
    private val now: () -> Long = System::currentTimeMillis,
    private val secretBox: SecretBox,
    /** Costura de teste: troca a entrega ao sistema (para simular `SecurityException` ou capturar postagens). */
    private val notifier: ((Int, Notification) -> Unit)? = null,
) {
    constructor(
        context: Context,
        now: () -> Long = System::currentTimeMillis,
        notifier: ((Int, Notification) -> Unit)? = null,
    ) : this(context, now, DEFAULT_SECRET_BOX, notifier)
    private val context: Context = context.applicationContext ?: context
    private val preferences = this.context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private sealed interface ReadEntriesResult {
        data class Loaded(val entries: List<Pair<String, String>>) : ReadEntriesResult
        data object TransientUnavailable : ReadEntriesResult
        data object UnreadableOrCorrupt : ReadEntriesResult
    }

    /**
     * Registra um cliente que ficou sem resposta nesta janela ([windowFrom], o INÍCIO dela: uma 2ª queda que junta as
     * janelas avança o fim mas não o início, e a lista já feita não pode ser zerada) nas preferências e agenda UM único
     * `notify()` consolidado ~1 s depois ([POST_DELAY_MS]), removendo qualquer agendamento pendente anterior.
     * Devolve `true` só se registrou e agendou a postagem. Nunca lança.
     */
    fun record(windowFrom: Long, conversationId: String, displayName: String): Boolean = synchronized(LOCK) {
        try {
            if (windowFrom <= 0L || conversationId.isBlank()) return@synchronized false
            val cleanName = displayName.trim().ifBlank { "Contato" }
            val storedWindow = preferences.getLong(KEY_WINDOW_FROM, 0L)
            val entries = if (storedWindow == windowFrom) {
                when (val readResult = readEntriesState()) {
                    is ReadEntriesResult.Loaded -> readResult.entries.toMutableList()
                    ReadEntriesResult.TransientUnavailable -> return@synchronized false
                    ReadEntriesResult.UnreadableOrCorrupt -> mutableListOf()
                }
            } else {
                mutableListOf()
            }
            val existingIndex = entries.indexOfFirst { it.first == conversationId }
            if (storedWindow == windowFrom && existingIndex >= 0 && entries[existingIndex].second == cleanName) {
                return@synchronized retryPendingIfUnscheduledLocked()
            }
            if (existingIndex >= 0) {
                entries[existingIndex] = conversationId to cleanName
            } else if (entries.size < MAX_ENTRIES) {
                entries += conversationId to cleanName
            } else {
                return@synchronized retryPendingIfUnscheduledLocked()
            }
            // Persiste a pendência antes de checar permissão/canal para retryPending() entregar quando a dona religar.
            if (!saveEntries(windowFrom, entries)) return@synchronized false
            if (storedWindow != 0L && storedWindow != windowFrom) {
                cancelNotification()
            }
            if (!RobotAlerts.canPost(context)) return@synchronized false
            ensureChannel()
            if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) return@synchronized false
            schedulePostLocked()
        } catch (error: Exception) {
            Log.w(TAG, "aviso de clientes sem resposta não saiu: ${error.javaClass.simpleName}")
            false
        }
    }

    /**
     * Reagenda a postagem que ficou pendente no disco (processo morto no atraso de 1 s ou falha na entrega).
     * Preferência antiga sem a marca de pendência conta como já postada e nunca repete.
     * Descarta pendência (ou nomes já entregues) com mais de 24 h ou no futuro além de [FUTURE_GENERATION_TOLERANCE_MS].
     * Nunca lança.
     */
    fun retryPending(): Boolean = synchronized(LOCK) {
        try {
            if (!preferences.getBoolean(KEY_POST_PENDING, false)) {
                purgeExpiredDeliveredLocked()
                return@synchronized false
            }
            val windowFrom = preferences.getLong(KEY_WINDOW_FROM, 0L)
            val storedRecordedAt = preferences.getLong(KEY_PENDING_RECORDED_AT, 0L)
            // Instalações antigas sem pending_recorded_at usam window_from como fallback.
            val referenceAt = if (storedRecordedAt > 0L) storedRecordedAt else windowFrom
            if (windowFrom <= 0L || isExpiredReference(referenceAt, now())) {
                cancelScheduledPostLocked()
                persistExpiredClear()
                return@synchronized false
            }
            retryPendingIfUnscheduledLocked()
        } catch (error: Exception) {
            Log.w(TAG, "aviso pendente de clientes sem resposta não saiu: ${error.javaClass.simpleName}")
            false
        }
    }

    /** Tira o aviso da bandeja, cancela postagem pendente e limpa os nomes acumulados (apagar dados ou restaurar cópia). Nunca lança. */
    fun clear() = synchronized(LOCK) {
        cancelScheduledPostLocked()
        cancelNotification()
        try {
            persistClear()
        } catch (error: Exception) {
            Log.w(TAG, "não consegui limpar estado do aviso de clientes sem resposta: ${error.javaClass.simpleName}")
        }
    }

    private fun retryPendingIfUnscheduledLocked(): Boolean {
        if (scheduledPost != null) return false
        if (!preferences.getBoolean(KEY_POST_PENDING, false)) return false
        when (val readResult = readEntriesState()) {
            ReadEntriesResult.TransientUnavailable -> return false
            ReadEntriesResult.UnreadableOrCorrupt -> {
                persistExpiredClear()
                return false
            }
            is ReadEntriesResult.Loaded -> if (readResult.entries.isEmpty()) {
                persistExpiredClear()
                return false
            }
        }
        if (!RobotAlerts.canPost(context)) return false
        ensureChannel()
        if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) return false
        return schedulePostLocked()
    }

    private fun schedulePostLocked(): Boolean {
        cancelScheduledPostLocked()
        val handler = Handler(Looper.getMainLooper())
        val runnable = object : Runnable {
            override fun run() {
                dispatchPost(this)
            }
        }
        // Mantém a CPU acordada durante o atraso de 1 s: sem WakeLock o Doze congela uptimeMillis().
        val wakeLock = acquireWakeLock(context, SCHEDULE_WAKE_LOCK_TIMEOUT_MS)
        scheduledHandler = handler
        scheduledPost = runnable
        scheduledWakeLock = wakeLock
        val posted = try {
            handler.postDelayed(runnable, POST_DELAY_MS)
        } catch (error: RuntimeException) {
            if (scheduledPost === runnable) {
                scheduledPost = null
                scheduledHandler = null
                scheduledWakeLock = null
            }
            releaseWakeLock(wakeLock)
            throw error
        }
        if (!posted) {
            if (scheduledPost === runnable) {
                scheduledPost = null
                scheduledHandler = null
                scheduledWakeLock = null
            }
            releaseWakeLock(wakeLock)
            return false
        }
        return true
    }

    private fun dispatchPost(self: Runnable) {
        // Confere antes de adquirir WakeLock / acordar o executor se este agendamento já foi cancelado ou trocado.
        val delayWakeLock: PowerManager.WakeLock?
        synchronized(LOCK) {
            if (scheduledPost !== self) return
            delayWakeLock = scheduledWakeLock
            scheduledWakeLock = null
        }
        val wakeLock = try {
            acquireWakeLock(context)
        } finally {
            releaseWakeLock(delayWakeLock)
        }
        try {
            background(
                Runnable {
                    try {
                        postPending(self)
                    } finally {
                        releaseWakeLock(wakeLock)
                    }
                },
            )
        } catch (error: Exception) {
            releaseWakeLock(wakeLock)
            synchronized(LOCK) {
                if (scheduledPost === self) {
                    scheduledPost = null
                    scheduledHandler = null
                }
            }
            Log.w(TAG, "não consegui despachar aviso de clientes sem resposta: ${error.javaClass.simpleName}")
        }
    }

    private fun postPending(self: Runnable) = synchronized(LOCK) {
        if (scheduledPost !== self) return@synchronized
        scheduledPost = null
        scheduledHandler = null
        try {
            if (!preferences.getBoolean(KEY_POST_PENDING, false)) return@synchronized
            val entries = when (val readResult = readEntriesState()) {
                ReadEntriesResult.TransientUnavailable -> return@synchronized
                ReadEntriesResult.UnreadableOrCorrupt -> {
                    persistExpiredClear()
                    return@synchronized
                }
                is ReadEntriesResult.Loaded -> readResult.entries
            }
            if (entries.isEmpty()) {
                persistExpiredClear()
                return@synchronized
            }
            if (!RobotAlerts.canPost(context)) return@synchronized
            ensureChannel()
            if (RobotAlerts.isChannelBlocked(context, CHANNEL_ID)) return@synchronized
            deliver(build(entries.map { it.second }))
            // Só limpa a pendência depois de entregar. Mantém entries/window_from por até 24 h para atualizar a mesma
            // janela (ex.: 2ª queda) e impedir repost; retryPending() expurga tudo ao passar de PENDING_MAX_AGE_MS.
            preferences.edit()
                .putBoolean(KEY_POST_PENDING, false)
                .remove(KEY_PENDING_RECORDED_AT)
                .putLong(KEY_POSTED_AT, now())
                .commit()
        } catch (error: Exception) {
            Log.w(TAG, "aviso de clientes sem resposta não saiu: ${error.javaClass.simpleName}")
        }
    }

    private fun cancelNotification() {
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (error: Exception) {
            Log.w(TAG, "não consegui cancelar o aviso de clientes sem resposta: ${error.javaClass.simpleName}")
        }
    }

    private fun deliver(notification: Notification) {
        val send = notifier
        if (send != null) {
            send(NOTIFICATION_ID, notification)
        } else {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: throw IllegalStateException("NotificationManager unavailable")
            manager.notify(NOTIFICATION_ID, notification)
        }
    }

    internal fun openIntent(): Intent {
        val launch = try {
            context.packageManager?.getLaunchIntentForPackage(WHATSAPP_BUSINESS_PACKAGE)
        } catch (_: RuntimeException) {
            null
        }
        return if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(context, MainActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
        }
    }

    private fun build(names: List<String>): Notification {
        val title = title(names.size)
        val body = text(names)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            openIntent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val generic = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(title)
            .build()
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_robo)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(generic)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .keepSoundOnAndroid16()
            .build()
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        // Só cria se ainda não existe: preserva a importância configurada pela dona (no aparelho e no shadow de teste).
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                enableVibration(true)
                description = "Avisa quais clientes escreveram enquanto o robô ficou parado e passaram do prazo de resposta."
            },
        )
    }

    internal fun readEntries(): List<Pair<String, String>> =
        when (val result = readEntriesState()) {
            is ReadEntriesResult.Loaded -> result.entries
            ReadEntriesResult.TransientUnavailable,
            ReadEntriesResult.UnreadableOrCorrupt -> emptyList()
        }

    /** `true` quando a lista gravada existe, mas o cofre do aparelho está ocupado agora (ver [waitWhileSecretStoreBusy]). */
    internal fun entriesTemporarilyUnavailable(): Boolean = synchronized(LOCK) {
        readEntriesState() == ReadEntriesResult.TransientUnavailable
    }

    private fun readEntriesState(): ReadEntriesResult {
        val raw = preferences.getString(KEY_ENTRIES, null) ?: return ReadEntriesResult.Loaded(emptyList())
        if (raw.isBlank()) return ReadEntriesResult.Loaded(emptyList())
        val jsonText = if (raw.startsWith(ENCRYPTED_PREFIX)) {
            try {
                secretBox.decrypt(raw)
            } catch (error: Exception) {
                Log.w(TAG, "não consegui decifrar aviso de clientes sem resposta: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                return if (AndroidKeyStoreSecretBox.isTransientOrUserAuthFailure(error)) {
                    ReadEntriesResult.TransientUnavailable
                } else {
                    ReadEntriesResult.UnreadableOrCorrupt
                }
            }
        } else {
            // Legado em texto claro: leitura transparente para migração; a próxima escrita regrava cifrado.
            raw
        }
        return try {
            val array = JSONArray(jsonText)
            val entries = buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val name = obj.optString("name", "").trim().ifBlank { "Contato" }
                    if (id.isNotEmpty()) add(id to name)
                }
            }
            ReadEntriesResult.Loaded(entries)
        } catch (error: Exception) {
            Log.w(TAG, "não consegui ler aviso de clientes sem resposta: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
            ReadEntriesResult.UnreadableOrCorrupt
        }
    }

    private fun purgeExpiredDeliveredLocked() {
        val hasEntries = preferences.contains(KEY_ENTRIES)
        val hasWindow = preferences.contains(KEY_WINDOW_FROM)
        val hasPostedAt = preferences.contains(KEY_POSTED_AT)
        val hasRecordedAt = preferences.contains(KEY_PENDING_RECORDED_AT)
        if (!hasEntries && !hasWindow && !hasPostedAt && !hasRecordedAt) return
        val postedAt = preferences.getLong(KEY_POSTED_AT, 0L)
        val windowFrom = preferences.getLong(KEY_WINDOW_FROM, 0L)
        val referenceAt = if (postedAt > 0L) postedAt else windowFrom
        if (isExpiredReference(referenceAt, now())) {
            persistExpiredClear()
        }
    }

    private fun isExpiredReference(referenceAt: Long, currentTime: Long): Boolean =
        currentTime <= 0L ||
            referenceAt <= 0L ||
            (currentTime > referenceAt && currentTime - referenceAt > PENDING_MAX_AGE_MS) ||
            (referenceAt > currentTime && referenceAt - currentTime > FUTURE_GENERATION_TOLERANCE_MS)

    private fun persistExpiredClear() {
        val editor = preferences.edit()
            .remove(KEY_POST_PENDING)
            .remove(KEY_PENDING_RECORDED_AT)
            .remove(KEY_POSTED_AT)
            .remove(KEY_ENTRIES)
            .remove(KEY_WINDOW_FROM)
        editor.commit()
    }

    private fun persistClear() {
        val editor = preferences.edit().clear()
        editor.commit()
    }

    private fun saveEntries(windowFrom: Long, entries: List<Pair<String, String>>): Boolean {
        val array = JSONArray()
        for ((id, name) in entries) {
            array.put(JSONObject().put("id", id).put("name", name))
        }
        val encrypted = secretBox.encrypt(array.toString())
        if (encrypted == null) {
            Log.w(TAG, "aviso de clientes sem resposta não gravado: falha ao cifrar")
            return false
        }
        return preferences.edit()
            .putLong(KEY_WINDOW_FROM, windowFrom)
            .putString(KEY_ENTRIES, encrypted)
            .putBoolean(KEY_POST_PENDING, true)
            .putLong(KEY_PENDING_RECORDED_AT, now())
            .remove(KEY_POSTED_AT)
            .commit()
    }

    companion object {
        private const val TAG = "BlindWindowNotice"
        internal const val ENCRYPTED_PREFIX = MessagingSettings.DISMISSED_ENCRYPTED_PREFIX
        private val DEFAULT_SECRET_BOX = AndroidKeyStoreSecretBox(
            keyAlias = "salao_blind_window_notice_v1",
            aad = "blind_window_notice_entries",
            tag = TAG,
            encryptFailureMessage = "não consegui cifrar aviso de clientes sem resposta",
            keyStoreUnavailableMessage = "AndroidKeyStore indisponível ao cifrar aviso de clientes sem resposta",
            prefix = ENCRYPTED_PREFIX,
        )
        private val LOCK = Any()
        private var scheduledHandler: Handler? = null
        private var scheduledPost: Runnable? = null
        private var scheduledWakeLock: PowerManager.WakeLock? = null
        private val worker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "blind-window-notice").apply { isDaemon = true }
        }

        /** Costura de teste: por padrão entrega em thread de fundo sob WakeLock curto. */
        @Volatile internal var background: (Runnable) -> Unit = { task -> worker.execute(task) }

        internal const val WAKE_LOCK_TAG = "SalaoEmDia:BlindWindowNotice"
        internal const val SCHEDULE_WAKE_LOCK_TIMEOUT_MS = 3_000L
        internal const val WAKE_LOCK_TIMEOUT_MS = 5_000L
        const val CHANNEL_ID = "clientes_sem_resposta"
        const val CHANNEL_NAME = "Clientes sem resposta"
        /** Próximo id livre após 7110 (PaidReminder). */
        const val NOTIFICATION_ID = 7112
        private const val REQUEST_OPEN = 7112
        internal const val PREFS_FILE = "blind_window_notice"
        // Chave nova ("window_from"): o valor antigo ("window_until") tinha outro sentido; na atualização a lista recomeça uma vez.
        private const val KEY_WINDOW_FROM = "window_from"
        private const val KEY_ENTRIES = "entries"
        private const val KEY_POST_PENDING = "post_pending"
        internal const val KEY_PENDING_RECORDED_AT = "pending_recorded_at"
        internal const val KEY_POSTED_AT = "posted_at"
        internal const val MAX_NAMES_SHOWN = 5
        internal const val POST_DELAY_MS = 1_000L
        internal const val PENDING_MAX_AGE_MS = 24 * 60 * 60_000L
        private const val MAX_ENTRIES = 200

        private fun acquireWakeLock(
            context: Context,
            timeoutMs: Long = WAKE_LOCK_TIMEOUT_MS,
        ): PowerManager.WakeLock? = try {
            val powerManager = context.getSystemService(PowerManager::class.java)
            val lock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            if (lock != null) {
                lock.setReferenceCounted(false)
                lock.acquire(timeoutMs)
            }
            lock
        } catch (_: RuntimeException) {
            null
        }

        private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
            if (wakeLock == null) return
            runCatching {
                if (wakeLock.isHeld) wakeLock.release()
            }
        }

        private fun cancelScheduledPostLocked() {
            val runnable = scheduledPost
            val handler = scheduledHandler
            val wakeLock = scheduledWakeLock
            scheduledPost = null
            scheduledHandler = null
            scheduledWakeLock = null
            if (runnable != null && handler != null) {
                handler.removeCallbacks(runnable)
            }
            releaseWakeLock(wakeLock)
        }

        fun title(count: Int): String =
            if (count == 1) "1 cliente ficou sem resposta" else "$count clientes ficaram sem resposta"

        fun formatNames(names: List<String>): String {
            val clean = names.map { it.trim().ifBlank { "Contato" } }
            return when {
                clean.isEmpty() -> "Contato"
                clean.size == 1 -> clean[0]
                clean.size <= MAX_NAMES_SHOWN -> "${clean.dropLast(1).joinToString(", ")} e ${clean.last()}"
                else -> {
                    val shown = clean.take(MAX_NAMES_SHOWN).joinToString(", ")
                    val remaining = clean.size - MAX_NAMES_SHOWN
                    "$shown e mais $remaining"
                }
            }
        }

        fun text(names: List<String>): String =
            "O robô ficou parado e não deu tempo de responder: ${formatNames(names)}. Responda pelo WhatsApp."
    }
}
