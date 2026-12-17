package com.barberflow.app.messaging

import android.app.Notification
import android.content.ComponentName
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal const val LISTENER_DISCONNECTED_DIAGNOSTIC =
    "Android desligou a leitura de notificações; tentando religar"

internal data class QueuedOperationalWork(
    val batch: OperationalBatch,
    val notificationKey: String,
    val attempt: Int = 0,
)

internal data class RetryDirective(val nextAttemptAt: Long)

/**
 * Decouples operational notification consumption from per-conversation retry backoff so one
 * temporarily unavailable chat never stalls replies for other clients.
 */
internal class OperationalEventDispatcher(
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    capacity: Int = MAX_QUEUE_CAPACITY,
    private val onFatalError: (Exception) -> Unit = {},
    private val processAttempt: suspend (QueuedOperationalWork) -> RetryDirective?,
) {
    private val queue = Channel<QueuedOperationalWork>(capacity)
    private val pendingRetries = ConcurrentHashMap<String, Job>()
    private val closed = AtomicBoolean(false)
    private val fatalHandled = AtomicBoolean(false)
    val isClosed: Boolean get() = closed.get()
    val isFatalHandled: Boolean get() = fatalHandled.get()

    private val consumer: Job = scope.launch {
        for (work in queue) {
            try {
                val retry = processAttempt(work)
                if (retry != null && work.attempt < MAX_RETRIES && !closed.get()) {
                    scheduleRetry(work.copy(attempt = work.attempt + 1), retry.nextAttemptAt)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                close()
                try {
                    onFatalError(error)
                } finally {
                    fatalHandled.set(true)
                }
                break
            }
        }
    }

    fun enqueue(batch: OperationalBatch, notificationKey: String): Boolean {
        if (closed.get()) return false
        // A newer notification snapshot supersedes any sleeping retry for the same conversation.
        pendingRetries.remove(batch.identityHash)?.cancel()
        return queue.trySend(QueuedOperationalWork(batch, notificationKey, attempt = 0)).isSuccess
    }

    private fun scheduleRetry(nextWork: QueuedOperationalWork, retryAt: Long) {
        val conversationId = nextWork.batch.identityHash
        val waitMs = (retryAt - now()).coerceIn(1L, MAX_RETRY_DELAY_MS)
        val retryJob = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                delay(waitMs)
                // Guard against minor nanoTime vs wall-clock skew so claimOutbox sees now() >= nextAttemptAt.
                val remaining = retryAt - now()
                if (remaining in 1L..50L) delay(remaining)
                if (!closed.get()) {
                    // Best effort: if the queue is saturated or closed, drop the retry without pausing all clients.
                    queue.trySend(nextWork)
                }
            } finally {
                if (self != null) pendingRetries.remove(conversationId, self)
            }
        }
        pendingRetries.put(conversationId, retryJob)?.cancel()
        if (closed.get()) {
            if (pendingRetries.remove(conversationId, retryJob)) retryJob.cancel()
        } else {
            retryJob.start()
        }
    }

    fun close() {
        closed.set(true)
        val snapshot = pendingRetries.values.toList()
        pendingRetries.clear()
        snapshot.forEach { it.cancel() }
        queue.close()
    }

    suspend fun stopAndJoin() {
        closed.set(true)
        val snapshot = pendingRetries.values.toList()
        pendingRetries.clear()
        snapshot.forEach { it.cancel() }
        queue.close()
        consumer.cancelAndJoin()
        snapshot.forEach { it.join() }
    }

    companion object {
        internal const val MAX_QUEUE_CAPACITY = 256
        internal const val MAX_RETRIES = 2
        internal const val MAX_RETRY_DELAY_MS = 5_000L
    }
}

internal suspend fun deliverOperationalReply(
    bindings: ConversationBindings,
    settings: MessagingSettings,
    expected: ConversationBinding?,
    conversationId: String,
    now: () -> Long,
    extraPermitted: () -> Boolean,
    effect: () -> SendResult,
): SendResult {
    if (expected == null) return SendResult.Unavailable("Conversa não vinculada")
    var quotaOutcome = OperationalQuotaResult.ALLOWED
    val delivery = bindings.deliverIfCurrent(
        expected = expected,
        permitted = {
            val baseOk = settings.operationalEnabled && !settings.paused && settings.listenerConnected && extraPermitted()
            if (!baseOk) {
                false
            } else {
                quotaOutcome = settings.claimOperationalReplyOutcome(conversationId, now(), expected.automationSince)
                quotaOutcome == OperationalQuotaResult.ALLOWED &&
                    settings.operationalEnabled && !settings.paused && settings.listenerConnected && extraPermitted()
            }
        },
        effect = effect,
    )
    return when (quotaOutcome) {
        OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT -> {
            bindings.pause(conversationId, needsAttention = true)
            SendResult.Unavailable(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON)
        }
        OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT -> {
            bindings.pause(conversationId, needsAttention = true)
            SendResult.Unavailable(MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON)
        }
        OperationalQuotaResult.GLOBAL_HOURLY_LIMIT ->
            SendResult.Unavailable(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC)
        OperationalQuotaResult.REJECTED ->
            SendResult.Unavailable(MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON)
        OperationalQuotaResult.ALLOWED -> delivery
    }
}

/**
 * Records an operational send result only when the outcome is terminal (no further retry scheduled),
 * so a single unavailable message never consumes all global failure strikes across its own retries.
 */
internal suspend fun finalizeOperationalAttempt(
    result: SendResult?,
    work: QueuedOperationalWork,
    settings: MessagingSettings,
    canRetry: suspend () -> Boolean,
    findPendingRetryAt: suspend () -> Long?,
): RetryDirective? {
    val retry = if (
        result is SendResult.Unavailable &&
        !MessagingSettings.isQuotaUnavailable(result) &&
        work.attempt < OperationalEventDispatcher.MAX_RETRIES &&
        canRetry()
    ) {
        findPendingRetryAt()?.let(::RetryDirective)
    } else {
        null
    }
    if (result != null && retry == null) {
        settings.recordOperationalResult(result)
    }
    return retry
}

internal suspend fun findOperationalPendingRetryAt(
    db: AppDatabase,
    batch: OperationalBatch,
): Long? {
    val batchOutboxIds = batch.events.asSequence()
        .filter { !it.own && !it.media }
        .map { "reply:${it.eventKey}" }
        .toSet()
    if (batchOutboxIds.isEmpty()) return null
    return db.dao().pendingOutboxForConversation(batch.identityHash)
        .firstOrNull { it.id in batchOutboxIds && it.attempts in 1..2 && it.nextAttemptAt > 0L }
        ?.nextAttemptAt
}

class WhatsAppNotificationService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = Channel<Pair<IncomingMessage, Notification>>(32)
    private val settings by lazy { MessagingSettings(this) }
    private val dispatcherLock = Any()
    @Volatile private var operationalDispatcher: OperationalEventDispatcher? = null
    @Volatile private var serviceDestroyed = false
    @Volatile private var fatalPauseFailed = false
    internal var databaseProvider: (() -> AppDatabase)? = null
    private val db by lazy { databaseProvider?.invoke() ?: AppDatabase.open(this) }
    internal var replyPacing: ReplyPacing = ReplyPacing.Default
    internal var profileSerialProvider: ((UserHandle) -> Long)? = null
    internal var activeNotificationsProvider: (() -> Array<StatusBarNotification>?)? = null
    internal var operationalAttemptHandler: (suspend (QueuedOperationalWork) -> RetryDirective?)? = null
    internal var rebindRequester: ((ComponentName) -> Unit)? = null
    internal val operationalDispatcherFatalHandled: Boolean get() = operationalDispatcher?.isFatalHandled == true
    private fun serial(user: UserHandle): Long = profileSerialProvider?.invoke(user) ?: try {
        getSystemService(UserManager::class.java).getSerialNumberForUser(user)
    } catch (_: RuntimeException) { -1 }
    private suspend fun authorized(): Boolean {
        if (!isAndroidSupportedForRobot()) return false
        if (settings.paused || !settings.operationalEnabled || !settings.listenerConnected) return false
        val activation = ActivationRuntime.get(this)
        activation.initialize()
        return activation.view().automationAllowed
    }

    private suspend fun processOperationalAttempt(work: QueuedOperationalWork): RetryDirective? {
        if (!settings.operationalEnabled) return null
        if (!isAndroidSupportedForRobot()) {
            if (!settings.paused) settings.diagnostic(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            return null
        }
        val batch = work.batch
        val notificationKey = work.notificationKey
        fun currentNotification(): StatusBarNotification? = try {
            (activeNotificationsProvider?.invoke() ?: activeNotifications)?.firstOrNull { it.key == notificationKey }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            settings.diagnostic("Notificações do Android indisponíveis no momento.")
            null
        }
        fun currentMatches(): Boolean = try {
            val current = currentNotification()
            if (current == null || current.user != Process.myUserHandle()) {
                false
            } else {
                val parsed = OperationalNotificationParser.parse(current.packageName, serial(current.user), current.notification)
                parsed?.identityHash == batch.identityHash && parsed.events == batch.events
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            settings.diagnostic("Não foi possível ler a notificação no momento.")
            false
        }
        if (!currentMatches()) return null
        val bindings = ConversationBindings(db)
        var expectedBinding: ConversationBinding? = null
        var pacingElapsedMs = 0L
        val pacedRunner = ReplyPacing {
            val started = System.currentTimeMillis()
            replyPacing.beforeSend()
            val waited = (System.currentTimeMillis() - started).coerceIn(0L, ReplyPacing.MAX_DELAY_MS + 1_000L)
            pacingElapsedMs = (pacingElapsedMs + waited).coerceAtMost(OperationalAndroidAdapter.MAX_PACING_EXTENSION_MS)
        }
        val adapter = OperationalAndroidAdapter(
            applicationContext,
            batch,
            notificationKey,
            currentNotification = ::currentNotification,
            profileSerial = ::serial,
            authorized = { authorized() },
            deliver = { effect ->
                deliverOperationalReply(
                    bindings = bindings,
                    settings = settings,
                    expected = expectedBinding,
                    conversationId = batch.identityHash,
                    now = System::currentTimeMillis,
                    extraPermitted = {
                        ActivationRuntime.get(this@WhatsAppNotificationService).view().automationAllowed && currentMatches()
                    },
                    effect = effect,
                )
            },
            maxEventAgeMs = { OperationalAndroidAdapter.MAX_EVENT_AGE_MS + pacingElapsedMs },
        )
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = adapter,
            enabled = { authorized() },
            onDispatch = { expectedBinding = it },
            settings = settings,
            replyPacing = pacedRunner,
            snapshotCurrent = { currentMatches() },
            notificationDismissed = { currentNotification() == null },
            resetBackoffOnEmpty = work.attempt == 0,
        )
        val result = processor.process(batch)
        return finalizeOperationalAttempt(
            result = result,
            work = work,
            settings = settings,
            canRetry = { authorized() && currentMatches() },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, batch) },
        )
    }

    private fun createOperationalDispatcher(): OperationalEventDispatcher = OperationalEventDispatcher(
        scope = scope,
        onFatalError = {
            Log.e("BarberFlow", "Falha operacional; automação interrompida sem repetição de envio.")
            try {
                settings.paused = true
                settings.diagnostic("Automação pausada após falha. Confira a conversa antes de retomar.")
            } catch (_: RuntimeException) {
                fatalPauseFailed = true
                settings.setListenerConnected(false)
                Log.e("BarberFlow", "Não foi possível persistir a pausa; serviço interrompido.")
            }
        },
        processAttempt = { work -> operationalAttemptHandler?.invoke(work) ?: processOperationalAttempt(work) },
    )

    private fun ensureOperationalDispatcher(): OperationalEventDispatcher? = synchronized(dispatcherLock) {
        if (serviceDestroyed || fatalPauseFailed) return null
        val current = operationalDispatcher ?: return null
        if (!current.isClosed) return current
        if (!current.isFatalHandled || settings.paused) return current
        createOperationalDispatcher().also { operationalDispatcher = it }
    }

    override fun onCreate() {
        super.onCreate()
        synchronized(dispatcherLock) {
            serviceDestroyed = false
            fatalPauseFailed = false
            operationalDispatcher = createOperationalDispatcher()
        }
        scope.launch {
            for ((message, notification) in events) {
                try {
                    val adapter = AndroidMessagingAdapter(applicationContext) { conversation ->
                        if (conversation == message.conversationId) notification else null
                    }
                    TestReplyProcessor(settings, adapter).process(message)
                } catch (_: IllegalStateException) {
                    // Persistence failure: stop consuming before any additional external effect.
                    Log.e("BarberFlow", "Armazenamento de segurança indisponível; processamento interrompido.")
                    settings.setListenerConnected(false)
                    events.close()
                    break
                }
            }
        }
    }

    override fun onListenerConnected() {
        settings.setListenerConnected(true)
        val active = try {
            activeNotificationsProvider?.invoke() ?: activeNotifications
        } catch (_: RuntimeException) {
            null
        } ?: return
        active.sortedBy { it.postTime }.forEach { handlePosted(it) }
    }
    override fun onListenerDisconnected() {
        settings.setListenerConnected(false)
        settings.diagnostic(LISTENER_DISCONNECTED_DIAGNOSTIC)
        val hasPermission = try {
            NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        } catch (_: RuntimeException) {
            false
        }
        if (hasPermission) {
            val component = ComponentName(this, WhatsAppNotificationService::class.java)
            try {
                val customRebind = rebindRequester
                if (customRebind != null) {
                    customRebind(component)
                } else {
                    NotificationListenerService.requestRebind(component)
                }
            } catch (_: RuntimeException) { }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        handlePosted(sbn)
    }

    private fun handlePosted(sbn: StatusBarNotification?) {
        val value = sbn ?: return
        if (value.packageName != "com.whatsapp.w4b") return
        if (value.user != Process.myUserHandle()) return
        if (settings.operationalEnabled) {
            if (value.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
            if (!isAndroidSupportedForRobot()) {
                if (!settings.paused) {
                    settings.diagnostic(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
                }
                return
            }
            val batch = try { OperationalNotificationParser.parse(value.packageName, serial(value.user), value.notification) }
            catch (_: RuntimeException) { null }
            if (batch == null) {
                if (!settings.paused) {
                    val style = try {
                        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(value.notification)
                    } catch (_: RuntimeException) {
                        null
                    }
                    if (style != null && !style.isGroupConversation && style.conversationTitle == null) {
                        settings.diagnostic("Notificação sem metadados seguros; nenhum agendamento processado.")
                    }
                }
                return
            }
            val dispatcher = ensureOperationalDispatcher()
            if (dispatcher == null || !dispatcher.enqueue(batch, value.key)) {
                if (dispatcher == null || dispatcher.isClosed) {
                    if (!settings.paused) {
                        settings.paused = true
                        settings.diagnostic("Pausado: fila operacional indisponível.")
                    }
                } else {
                    settings.diagnostic("Fila operacional momentaneamente cheia; novas mensagens serão reavaliadas.")
                }
            }
            return
        }
        val parsed = try {
            NotificationParser.parse(value.packageName, value.key, value.notification, value.postTime)
        } catch (_: RuntimeException) {
            settings.diagnostic("Notificação inválida; conteúdo ignorado.")
            null
        }
        if (value.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0) {
            settings.recordNotificationObservation(NotificationParser.observation(value.notification, parsed))
        }
        if (parsed == null) return
        if (events.trySend(parsed to value.notification).isFailure) {
            settings.paused = true
            settings.diagnostic("Pausado: fila de eventos indisponível ou cheia.")
        }
    }

    override fun onDestroy() {
        settings.setListenerConnected(false)
        events.close()
        val dispatcher = synchronized(dispatcherLock) {
            serviceDestroyed = true
            operationalDispatcher
        }
        dispatcher?.close()
        scope.cancel()
        super.onDestroy()
    }
}
