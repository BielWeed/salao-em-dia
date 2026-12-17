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
    /** eventKey -> robot clock when the robot first saw the event (prazo contado da chegada, ver [OperationalEventAge]). */
    val receivedAt: Map<String, Long> = emptyMap(),
    /** Own events of snapshots this one replaced in the queue; not part of `batch.events`, which must match the live notification. */
    val carriedOwnEvents: List<OperationalEvent> = emptyList(),
)

internal data class RetryDirective(val nextAttemptAt: Long)

/**
 * Decouples operational notification consumption from per-conversation retry backoff so one
 * temporarily unavailable chat never stalls replies for other clients.
 *
 * The queue holds ONE entry per conversation, in order of first arrival (pico de mensagens: um cliente que manda
 * várias mensagens não ocupa várias vagas nem vai para o fim da fila). A notification from a conversation that is
 * already waiting REPLACES the snapshot to process and keeps its place; the item the worker already took is never
 * touched (a notification that arrives meanwhile becomes a new entry behind the others). Own events ("Você"/robot
 * echo) of a replaced snapshot travel as [QueuedOperationalWork.carriedOwnEvents], apart from `batch.events`, which
 * must keep matching the live notification.
 */
internal class OperationalEventDispatcher(
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val capacity: Int = MAX_QUEUE_CAPACITY,
    private val onFatalError: (Exception) -> Unit = {},
    private val processAttempt: suspend (QueuedOperationalWork) -> RetryDirective?,
) {
    private val lock = Any()
    // Insertion order = first arrival; `waiting[id] = newer` keeps the position of an existing key.
    private val waiting = LinkedHashMap<String, QueuedOperationalWork>()
    // eventKey -> robot clock when the event was first seen; ordered by sighting time and pruned by age (see recordReceipts).
    private val firstSeenAt = LinkedHashMap<String, Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val pendingRetries = ConcurrentHashMap<String, Job>()
    private val closed = AtomicBoolean(false)
    private val fatalHandled = AtomicBoolean(false)
    val isClosed: Boolean get() = closed.get()
    val isFatalHandled: Boolean get() = fatalHandled.get()
    /** Conversations waiting for the worker (the item being processed is not counted). */
    internal val pendingConversations: Int get() = synchronized(lock) { waiting.size }

    private val consumer: Job = scope.launch {
        while (true) {
            val work = nextWork() ?: break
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

    private suspend fun nextWork(): QueuedOperationalWork? {
        while (true) {
            takeFirst()?.let { return it }
            // Producers add under the lock and then signal, so a signal can never be lost between the check and the wait.
            if (wake.receiveCatching().isClosed) return takeFirst()
        }
    }

    private fun takeFirst(): QueuedOperationalWork? = synchronized(lock) {
        val iterator = waiting.entries.iterator()
        if (!iterator.hasNext()) return null
        val first = iterator.next()
        iterator.remove()
        first.value
    }

    fun enqueue(batch: OperationalBatch, notificationKey: String): Boolean {
        synchronized(lock) {
            if (closed.get()) return false
            val arrivedAt = now()
            val receipts = recordReceipts(batch.events, arrivedAt)
            val previous = waiting[batch.identityHash]
            // Conversations, not notifications, fill the queue. Over capacity the notification stays in the Android tray
            // and is picked up again by the next sweep (onListenerConnected) or by the conversation's next message.
            if (previous == null && waiting.size >= capacity) return false
            val carried = if (previous == null) emptyList() else carryOwnEvents(previous, batch, arrivedAt)
            carried.forEach { receipts[it.eventKey] = firstSeenAt[it.eventKey] ?: arrivedAt }
            // A newer notification snapshot supersedes any sleeping retry for the same conversation.
            pendingRetries.remove(batch.identityHash)?.cancel()
            waiting[batch.identityHash] = QueuedOperationalWork(
                batch = batch,
                notificationKey = notificationKey,
                attempt = 0,
                receivedAt = receipts,
                carriedOwnEvents = carried,
            )
        }
        wake.trySend(Unit)
        return true
    }

    /** Remembers when the robot first saw each event; an event seen again keeps its first time. */
    private fun recordReceipts(events: List<OperationalEvent>, arrivedAt: Long): MutableMap<String, Long> {
        // An entry older than the answer window can never change a decision again (the event would be too old either
        // way), so pruning by age is lossless and keeps the map small. The size cap is only a backstop for clock jumps.
        val iterator = firstSeenAt.entries.iterator()
        while (iterator.hasNext()) {
            val oldest = iterator.next()
            if (arrivedAt - oldest.value > OperationalEventAge.ANSWER_LIMIT_MS || firstSeenAt.size > MAX_RECEIPTS) {
                iterator.remove()
            } else {
                break
            }
        }
        val receipts = HashMap<String, Long>(events.size * 2)
        for (event in events) receipts[event.eventKey] = firstSeenAt.getOrPut(event.eventKey) { arrivedAt }
        return receipts
    }

    private fun carryOwnEvents(
        replaced: QueuedOperationalWork,
        incoming: OperationalBatch,
        arrivedAt: Long,
    ): List<OperationalEvent> {
        val live = incoming.events.mapTo(HashSet()) { it.eventKey }
        return (replaced.carriedOwnEvents + replaced.batch.events.filter { it.own })
            .asSequence()
            .filter { it.eventKey !in live && arrivedAt - it.timestamp <= OperationalEventAge.ANSWER_LIMIT_MS }
            .distinctBy { it.eventKey }
            .sortedBy { it.timestamp }
            .toList()
            .takeLast(MAX_CARRIED_OWN_EVENTS)
    }

    /** A retry follows the same rule: a newer snapshot already waiting wins, and one conversation never holds two places. */
    private fun requeueRetry(work: QueuedOperationalWork) {
        synchronized(lock) {
            if (closed.get()) return
            // Best effort: if the queue is saturated, drop the retry without pausing all clients.
            if (waiting.containsKey(work.batch.identityHash) || waiting.size >= capacity) return
            waiting[work.batch.identityHash] = work
        }
        wake.trySend(Unit)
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
                if (!closed.get()) requeueRetry(nextWork)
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
        synchronized(lock) { closed.set(true) }
        val snapshot = pendingRetries.values.toList()
        pendingRetries.clear()
        snapshot.forEach { it.cancel() }
        wake.close()
    }

    suspend fun stopAndJoin() {
        synchronized(lock) { closed.set(true) }
        val snapshot = pendingRetries.values.toList()
        pendingRetries.clear()
        snapshot.forEach { it.cancel() }
        wake.close()
        consumer.cancelAndJoin()
        snapshot.forEach { it.join() }
    }

    companion object {
        /** Conversations waiting (not notifications). */
        internal const val MAX_QUEUE_CAPACITY = 2_048
        internal const val MAX_RETRIES = 2
        internal const val MAX_RETRY_DELAY_MS = 5_000L
        private const val MAX_CARRIED_OWN_EVENTS = 25
        private const val MAX_RECEIPTS = 65_536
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
            eventReceivedAt = work.receivedAt,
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
        val result = processor.process(batch, work.receivedAt, work.carriedOwnEvents)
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
