package com.barberflow.app.messaging

import android.app.Notification
import android.content.ComponentName
import android.os.PowerManager
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.barberflow.app.BuildConfig
import com.barberflow.app.devolverRoboDeManutencaoInterrompida
import com.barberflow.app.reconciliarLimpezaPendenteCopiaBloqueandoRobo
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.resolveStoreTimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val LISTENER_DISCONNECTED_DIAGNOSTIC =
    "Android desligou a leitura de notificações; tentando religar"
internal const val TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC =
    "Não foi possível ler a notificação no momento."

internal data class QueuedOperationalWork(
    val batch: OperationalBatch,
    val notificationKey: String,
    val attempt: Int = 0,
    /** eventKey -> robot clock when the robot first saw the event (prazo contado da chegada, ver [OperationalEventAge]). */
    val receivedAt: Map<String, Long> = emptyMap(),
    /** Own events of snapshots this one replaced in the queue; not part of `batch.events`, which must match the live notification. */
    val carriedOwnEvents: List<OperationalEvent> = emptyList(),
    /** own eventKey -> inbound eventKeys at the same timestamp that preceded it in its source snapshot (absent = legacy fallback). */
    val carriedOwnPrecedence: Map<String, Set<String>> = emptyMap(),
    val skewAttempt: Int = 0,
    val trayAttempt: Int = 0,
)

internal data class RetryDirective(
    val nextAttemptAt: Long,
    val futureSkew: Boolean = false,
    val preserveAttempt: Boolean = false,
    val trayRetry: Boolean = false,
    val delayMs: Long? = null,
)

/**
 * Decouples operational notification consumption from per-conversation retry backoff so one
 * temporarily unavailable chat never stalls replies for other clients.
 *
 * The queue holds ONE entry per conversation, in order of first arrival (pico de mensagens: um cliente que manda
 * várias mensagens não ocupa várias vagas nem vai para o fim da fila). A notification from a conversation that is
 * already waiting REPLACES the snapshot to process and keeps its place; the item the worker already took is never
 * touched (a notification that arrives meanwhile becomes a new entry behind the others). Own events ("Você"/robot
 * echo) of a replaced snapshot travel as [QueuedOperationalWork.carriedOwnEvents], apart from `batch.events`, which
 * must keep matching the live notification. The own events of an item the worker took are also remembered (bounded)
 * until the conversation's next entry, because the worker may discard the item as stale without recording them.
 */
internal class OperationalEventDispatcher(
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val capacity: Int = MAX_QUEUE_CAPACITY,
    private val maxReceipts: Int = MAX_RECEIPTS,
    private val onFatalError: (Exception) -> Unit = {},
    private val keepAwake: suspend (Long, suspend () -> Unit) -> Unit = { _, block -> block() },
    private val cacheStore: DispatcherCacheStore? = null,
    private val processAttempt: suspend (QueuedOperationalWork) -> RetryDirective?,
) {
    private val lock = Any()
    // Insertion order = first arrival; `waiting[id] = newer` keeps the position of an existing key.
    private val waiting = LinkedHashMap<String, QueuedOperationalWork>()
    // eventKey -> robot clock when the event was first seen; ordered by sighting time and pruned by age (see recordReceipts).
    private val firstSeenAt = LinkedHashMap<String, Long>()
    // The item the worker took and has not finished (under `lock`). A notification of the same conversation that arrives
    // meanwhile supersedes it: its retry is stale (see scheduleRetry).
    private var inFlight: QueuedOperationalWork? = null
    private var inFlightSuperseded = false
    private var inFlightRedeliverable = false
    private var inFlightSameSnapshotSeen = false
    // Own events ("Você"/robot echo) of items the worker took, per conversation, until the conversation's next entry. The
    // worker may discard an item as stale (notification dismissed, replaced mid-processing) without ever recording the
    // owner's reply; the next notification no longer carries it, and without this memory the robot would answer after the owner.
    private val ownMemory = LinkedHashMap<String, RememberedOwn>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val persistWake = Channel<Unit>(Channel.CONFLATED)
    private val instanceOrder = nextDispatcherOrder.incrementAndGet()
    private val waitLatches = ArrayList<CountDownLatch>()
    private var closingFlushRegistered = false
    private var cacheLoaded = cacheStore == null
    private var cacheLoadDeferredByTransient = false
    private var snapshotGeneration = 0L
    private var persistedGeneration = 0L
    private var snapshotClearEpoch = cacheStore?.currentClearEpoch() ?: 0L
    // Guarded strictly by `lock` (never concurrent with `enqueue` redelivery checks or `requeueRetry`).
    private val pendingRetries = HashMap<String, PendingRetry>()
    private val closed = AtomicBoolean(false)
    private val fatalHandled = AtomicBoolean(false)
    val isClosed: Boolean get() = closed.get()
    val isFatalHandled: Boolean get() = fatalHandled.get()
    /** Conversations waiting for the worker (the item being processed is not counted). */
    internal val pendingConversations: Int get() = synchronized(lock) { waiting.size }
    internal fun hasWaitingForConversation(conversationId: String): Boolean = synchronized(lock) {
        waiting.containsKey(conversationId)
    }
    /** Events whose first sighting is remembered (tests only look at it). */
    internal val trackedReceipts: Int get() {
        while (true) {
            if (awaitClosingFlushesBeforeLoad()) return synchronized(lock) { firstSeenAt.size }
            val count = synchronized(lock) {
                val store = cacheStore
                if (!cacheLoaded && !closed.get() && store != null && closingFlushesFor(store, instanceOrder).isNotEmpty()) {
                    null
                } else {
                    val currentTime = now()
                    val wasAlreadyLoaded = cacheLoaded
                    ensureCacheLoadedLocked(currentTime)
                    if (wasAlreadyLoaded) reloadIfDeferredLocked(store, currentTime)
                    firstSeenAt.size
                }
            }
            if (count != null) return count
        }
    }

    private class PendingRetry(
        val job: Job,
        val work: QueuedOperationalWork,
    )

    private class RememberedOwn(
        val events: List<OperationalEvent>,
        val receivedAt: Map<String, Long>,
        val rememberedAt: Long,
        val displayLabel: String = "",
        val identitySource: OperationalIdentitySource = OperationalIdentitySource.SHORTCUT,
        val restoredFromDisk: Boolean = false,
        val precedence: Map<String, Set<String>> = emptyMap(),
    )

    private class CarriedOwn(
        val events: List<OperationalEvent>,
        val precedence: Map<String, Set<String>>,
    )

    private fun QueuedOperationalWork.isSameSnapshot(
        incomingBatch: OperationalBatch,
        incomingKey: String,
    ): Boolean = notificationKey == incomingKey && batch == incomingBatch

    /**
     * Marca se uma reentrega idêntica recebida durante `inFlight` deve ser reenfileirada caso `processAttempt`
     * termine sem retry (ex.: ouvinte caído, notificação substituída ou ausente). Sucesso nunca marca `true`.
     */
    internal fun setInFlightRedeliverable(work: QueuedOperationalWork, allowed: Boolean) {
        synchronized(lock) {
            if (inFlight === work && !inFlightSuperseded && !closed.get()) {
                inFlightRedeliverable = allowed
            }
        }
    }

    /** Costura de teste: expõe o job de persistência assíncrona do snapshot. */
    internal fun currentPersistJobForTest(): Job? = persistJob

    private val persistJob: Job? = if (cacheStore == null) {
        null
    } else {
        scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            var flushedAfterClose = false
            try {
                while (true) {
                    val closedChannel = persistWake.receiveCatching().isClosed
                    flushPersistSnapshot()
                    if (closedChannel) {
                        flushedAfterClose = true
                        break
                    }
                }
            } finally {
                if (closed.get() && !flushedAfterClose) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try {
                            flushPersistSnapshot()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w(
                                "BarberFlow",
                                "falha ao persistir snapshot no encerramento: ${error.javaClass.simpleName.ifBlank { "Exception" }}",
                            )
                        }
                    }
                }
            }
        }
    }

    private val consumer: Job = scope.launch {
        while (true) {
            val work = nextWork() ?: break
            var completedNoRetry = false
            try {
                val retry = processAttempt(work)
                if (retry != null && !closed.get()) {
                    if (retry.trayRetry) {
                        if (work.trayAttempt < MAX_TRAY_RETRIES) {
                            scheduleRetry(work.copy(trayAttempt = work.trayAttempt + 1), retry)
                        }
                    } else if (retry.futureSkew || retry.preserveAttempt) {
                        if (work.skewAttempt < MAX_SKEW_RETRIES) {
                            scheduleRetry(work.copy(skewAttempt = work.skewAttempt + 1), retry)
                        }
                    } else if (work.attempt < MAX_RETRIES) {
                        scheduleRetry(work.copy(attempt = work.attempt + 1), retry)
                    }
                } else if (retry == null) {
                    completedNoRetry = true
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
            } finally {
                var wakeForRedeliver = false
                synchronized(lock) {
                    if (completedNoRetry &&
                        !closed.get() &&
                        !inFlightSuperseded &&
                        inFlight === work &&
                        inFlightRedeliverable &&
                        inFlightSameSnapshotSeen
                    ) {
                        val id = work.batch.identityHash
                        if (!waiting.containsKey(id) && !pendingRetries.containsKey(id) && waiting.size < capacity) {
                            waiting[id] = work.copy(attempt = 0, skewAttempt = 0, trayAttempt = 0)
                            wakeForRedeliver = true
                        }
                    }
                    inFlight = null
                    inFlightSuperseded = false
                    inFlightRedeliverable = false
                    inFlightSameSnapshotSeen = false
                }
                if (wakeForRedeliver) wake.trySend(Unit)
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
        val work = first.value
        inFlight = work
        inFlightSuperseded = false
        inFlightRedeliverable = false
        inFlightSameSnapshotSeen = false
        rememberOwn(work)
        work
    }

    private fun ensureCacheLoadedLocked(currentTime: Long) {
        if (cacheLoaded) return
        cacheLoaded = true
        val store = cacheStore ?: return
        snapshotClearEpoch = store.currentClearEpoch()
        loadCacheFromStoreLocked(store, currentTime)
    }

    private fun reloadIfDeferredLocked(store: DispatcherCacheStore?, currentTime: Long) {
        if (cacheLoadDeferredByTransient &&
            store != null &&
            store.currentClearEpoch() == snapshotClearEpoch
        ) {
            loadCacheFromStoreLocked(store, currentTime)
        }
    }

    private fun loadCacheFromStoreLocked(
        store: DispatcherCacheStore,
        currentTime: Long,
    ): Boolean = when (val result = store.readResult()) {
        is DispatcherCacheReadResult.Loaded -> {
            cacheLoadDeferredByTransient = false
            applyLoadedSnapshotLocked(result.snapshot, currentTime)
            true
        }
        DispatcherCacheReadResult.Empty,
        DispatcherCacheReadResult.KeyUnavailable,
        -> {
            cacheLoadDeferredByTransient = false
            true
        }
        DispatcherCacheReadResult.TemporarilyUnavailable -> {
            cacheLoadDeferredByTransient = true
            false
        }
    }

    private fun applyLoadedSnapshotLocked(snapshot: DispatcherCacheSnapshot, currentTime: Long) {
        var firstSeenChanged = false
        for ((key, seenAt) in snapshot.firstSeenAt) {
            if (seenAt > 0L &&
                currentTime - seenAt <= OperationalEventAge.ANSWER_LIMIT_MS &&
                seenAt - currentTime <= FUTURE_GENERATION_TOLERANCE_MS
            ) {
                val existing = firstSeenAt[key]
                if (existing == null || seenAt < existing) {
                    firstSeenAt[key] = seenAt
                    firstSeenChanged = true
                }
            }
        }
        val maxOwnAge = OperationalEventAge.OWN_OBSERVABLE_MS +
            OperationalEventAge.BLIND_ANSWER_LIMIT_MS
        var ownMemoryChanged = false
        for (entry in snapshot.ownConversations) {
            if (entry.rememberedAt > 0L &&
                currentTime - entry.rememberedAt <= OperationalEventAge.OWN_OBSERVABLE_MS &&
                entry.rememberedAt - currentTime <= FUTURE_GENERATION_TOLERANCE_MS &&
                entry.events.isNotEmpty()
            ) {
                val validEvents = entry.events
                    .filter {
                        it.own &&
                            currentTime - it.timestamp <= maxOwnAge &&
                            it.timestamp - currentTime <= FUTURE_GENERATION_TOLERANCE_MS
                    }
                    .distinctBy { it.eventKey }
                    .sortedBy { it.timestamp }
                    .takeLast(MAX_CARRIED_OWN_EVENTS)
                if (validEvents.isNotEmpty()) {
                    val existing = ownMemory[entry.id]
                    ownMemory[entry.id] = if (existing == null) {
                        RememberedOwn(
                            events = validEvents,
                            receivedAt = entry.receivedAt,
                            rememberedAt = entry.rememberedAt,
                            displayLabel = entry.displayLabel,
                            identitySource = entry.identitySource,
                            restoredFromDisk = true,
                        )
                    } else {
                        val existingKeys = existing.events.mapTo(HashSet()) { it.eventKey }
                        val hasDiskOnlyEvent = validEvents.any { it.eventKey !in existingKeys }
                        val mergedEvents = (validEvents + existing.events)
                            .distinctBy { it.eventKey }
                            .sortedBy { it.timestamp }
                            .takeLast(MAX_CARRIED_OWN_EVENTS)
                        val mergedKeys = mergedEvents.mapTo(HashSet()) { it.eventKey }
                        val displayLabel = existing.displayLabel.ifEmpty { entry.displayLabel }
                        val identitySource = if (existing.displayLabel.isNotEmpty()) {
                            existing.identitySource
                        } else {
                            entry.identitySource
                        }
                        RememberedOwn(
                            events = mergedEvents,
                            receivedAt = mergeMinTimestamps(
                                entry.receivedAt,
                                existing.receivedAt,
                                mergedKeys,
                            ),
                            rememberedAt = maxOf(existing.rememberedAt, entry.rememberedAt),
                            displayLabel = displayLabel,
                            identitySource = identitySource,
                            restoredFromDisk = existing.restoredFromDisk || hasDiskOnlyEvent,
                            precedence = existing.precedence,
                        )
                    }
                    ownMemoryChanged = true
                }
            }
        }
        if (firstSeenChanged) reorderFirstSeenAtLocked()
        if (ownMemoryChanged) reorderOwnMemoryLocked()
    }

    private fun reorderFirstSeenAtLocked() {
        if (firstSeenAt.size <= 1) return
        val sorted = firstSeenAt.entries
            .map { it.key to it.value }
            .sortedBy { it.second }
        firstSeenAt.clear()
        for ((key, value) in sorted) {
            firstSeenAt[key] = value
        }
    }

    private fun reorderOwnMemoryLocked() {
        if (ownMemory.size <= 1) return
        val sorted = ownMemory.entries
            .map { it.key to it.value }
            .sortedBy { it.second.rememberedAt }
        ownMemory.clear()
        for ((key, value) in sorted) {
            ownMemory[key] = value
        }
    }

    private fun mergeMinTimestamps(
        first: Map<String, Long>,
        second: Map<String, Long>,
        allowedKeys: Set<String>,
    ): Map<String, Long> {
        val merged = LinkedHashMap<String, Long>(allowedKeys.size)
        for ((key, value) in first) {
            if (key in allowedKeys && value > 0L) {
                val current = merged[key]
                if (current == null || value < current) {
                    merged[key] = value
                }
            }
        }
        for ((key, value) in second) {
            if (key in allowedKeys && value > 0L) {
                val current = merged[key]
                if (current == null || value < current) {
                    merged[key] = value
                }
            }
        }
        return merged
    }

    private fun buildPersistSnapshotLocked(currentTime: Long): DispatcherCacheSnapshot {
        val validReceipts = ArrayList<Pair<String, Long>>(minOf(firstSeenAt.size, DispatcherCacheStore.MAX_PERSISTED_RECEIPTS))
        for ((key, seenAt) in firstSeenAt) {
            if (seenAt > 0L &&
                currentTime - seenAt <= OperationalEventAge.ANSWER_LIMIT_MS &&
                seenAt - currentTime <= FUTURE_GENERATION_TOLERANCE_MS
            ) {
                validReceipts.add(key to seenAt)
            }
        }
        val trimmedReceipts = LinkedHashMap<String, Long>()
        val receiptStart = (validReceipts.size - DispatcherCacheStore.MAX_PERSISTED_RECEIPTS).coerceAtLeast(0)
        for (i in receiptStart until validReceipts.size) {
            val pair = validReceipts[i]
            trimmedReceipts[pair.first] = pair.second
        }

        val mergedOwn = LinkedHashMap<String, PersistedOwnConversation>()
        fun mergeOwn(
            id: String,
            displayLabel: String,
            identitySource: OperationalIdentitySource,
            rememberedAt: Long,
            receivedAt: Map<String, Long>,
            events: List<OperationalEvent>,
        ) {
            if (rememberedAt <= 0L ||
                currentTime - rememberedAt > OperationalEventAge.OWN_OBSERVABLE_MS ||
                rememberedAt - currentTime > FUTURE_GENERATION_TOLERANCE_MS
            ) {
                return
            }
            val existing = mergedOwn.remove(id)
            val combinedEvents = ((existing?.events ?: emptyList()) + events)
                .asSequence()
                .filter {
                    it.own &&
                        currentTime - it.timestamp <= OperationalEventAge.OWN_OBSERVABLE_MS + OperationalEventAge.BLIND_ANSWER_LIMIT_MS &&
                        it.timestamp - currentTime <= FUTURE_GENERATION_TOLERANCE_MS
                }
                .distinctBy { it.eventKey }
                .sortedBy { it.timestamp }
                .toList()
                .takeLast(DispatcherCacheStore.MAX_PERSISTED_OWN_EVENTS)
            if (combinedEvents.isEmpty()) return
            val ownKeys = combinedEvents.mapTo(HashSet()) { it.eventKey }
            val combinedReceived = mergeMinTimestamps(
                existing?.receivedAt ?: emptyMap(),
                receivedAt,
                ownKeys,
            )
            val label = displayLabel.ifEmpty { existing?.displayLabel ?: "" }
            val source = if (displayLabel.isNotEmpty()) identitySource else (existing?.identitySource ?: identitySource)
            mergedOwn[id] = PersistedOwnConversation(
                id = id,
                displayLabel = label,
                identitySource = source,
                rememberedAt = maxOf(existing?.rememberedAt ?: 0L, rememberedAt),
                receivedAt = combinedReceived,
                events = combinedEvents,
            )
        }
        fun mergeWork(work: QueuedOperationalWork) {
            val own = (work.carriedOwnEvents + work.batch.events.filter { it.own })
            if (own.isEmpty()) return
            mergeOwn(
                id = work.batch.identityHash,
                displayLabel = work.batch.displayLabel,
                identitySource = work.batch.identitySource,
                rememberedAt = currentTime,
                receivedAt = work.receivedAt,
                events = own,
            )
        }

        for ((id, entry) in ownMemory) {
            mergeOwn(id, entry.displayLabel, entry.identitySource, entry.rememberedAt, entry.receivedAt, entry.events)
        }
        inFlight?.let(::mergeWork)
        for (pending in pendingRetries.values) {
            mergeWork(pending.work)
        }
        for (work in waiting.values) {
            mergeWork(work)
        }
        while (mergedOwn.size > DispatcherCacheStore.MAX_PERSISTED_CONVERSATIONS) {
            val oldest = mergedOwn.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
        return DispatcherCacheSnapshot(
            firstSeenAt = trimmedReceipts,
            ownConversations = mergedOwn.values.toList(),
        )
    }

    private fun awaitClosingFlushesBeforeLoad(): Boolean {
        val store = cacheStore ?: return false
        while (true) {
            val flushes = synchronized(lock) {
                if (cacheLoaded || closed.get()) return false
                closingFlushesFor(store, instanceOrder)
            }
            if (flushes.isEmpty()) return false
            if (waitForFlushesOrAbort(flushes)) return true
        }
    }

    private fun waitForFlushesOrAbort(flushes: List<ClosingFlush>): Boolean {
        for (flush in flushes) {
            if (flush.job.isCompleted || synchronized(lock) { cacheLoaded || closed.get() }) return false
            if (Thread.currentThread().isInterrupted) return true
            val perFlush = CountDownLatch(1)
            val handle = flush.job.invokeOnCompletion { perFlush.countDown() }
            try {
                val shouldAwait = synchronized(lock) {
                    if (cacheLoaded || closed.get() || flush.job.isCompleted) {
                        false
                    } else {
                        waitLatches.add(perFlush)
                        true
                    }
                }
                if (shouldAwait) {
                    perFlush.await()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return true
            } finally {
                synchronized(lock) { waitLatches.remove(perFlush) }
                handle.dispose()
            }
        }
        return false
    }

    private suspend fun flushPersistSnapshot() {
        val store = cacheStore ?: return
        val pendingFlushes = closingFlushesFor(store, instanceOrder)
        for (flush in pendingFlushes) {
            flush.job.join()
        }
        val pending = synchronized(lock) {
            if (!cacheLoaded || snapshotGeneration == persistedGeneration) {
                null
            } else {
                if (cacheLoadDeferredByTransient) {
                    if (store.currentClearEpoch() != snapshotClearEpoch) return@synchronized null
                    if (!loadCacheFromStoreLocked(store, now())) return@synchronized null
                }
                val gen = snapshotGeneration
                val epoch = snapshotClearEpoch
                val snapshot = buildPersistSnapshotLocked(now())
                Triple(gen, epoch, snapshot)
            }
        } ?: return
        val (gen, epoch, snapshot) = pending
        if (store.write(snapshot, epoch)) {
            synchronized(lock) {
                if (persistedGeneration < gen) persistedGeneration = gen
            }
        }
    }

    /**
     * Devolve conversas cujas falas próprias foram restauradas do disco após morte do processo e não apareceram na
     * varredura inicial da bandeja, para que o serviço grave a pausa no banco antes mesmo de o cliente voltar a escrever.
     */
    internal fun takeRestoredOwnToFlush(seenConversationIds: Set<String>): List<QueuedOperationalWork> {
        while (true) {
            if (awaitClosingFlushesBeforeLoad()) return emptyList()
            val pending = synchronized(lock) {
                val store = cacheStore
                if (!cacheLoaded && !closed.get() && store != null && closingFlushesFor(store, instanceOrder).isNotEmpty()) {
                    return@synchronized null
                }
                val currentTime = now()
                val wasAlreadyLoaded = cacheLoaded
                ensureCacheLoadedLocked(currentTime)
                if (wasAlreadyLoaded) reloadIfDeferredLocked(store, currentTime)
                val result = ArrayList<QueuedOperationalWork>()
                val updated = ArrayList<Pair<String, RememberedOwn>>()
                for ((id, entry) in ownMemory) {
                    if (!entry.restoredFromDisk || id in seenConversationIds) continue
                    updated.add(
                        id to RememberedOwn(
                            events = entry.events,
                            receivedAt = entry.receivedAt,
                            rememberedAt = entry.rememberedAt,
                            displayLabel = entry.displayLabel,
                            identitySource = entry.identitySource,
                            restoredFromDisk = false,
                            precedence = entry.precedence,
                        ),
                    )
                    if (currentTime - entry.rememberedAt <= OperationalEventAge.OWN_OBSERVABLE_MS &&
                        entry.rememberedAt - currentTime <= FUTURE_GENERATION_TOLERANCE_MS
                    ) {
                        result.add(
                            QueuedOperationalWork(
                                batch = OperationalBatch(
                                    identityHash = id,
                                    identitySource = entry.identitySource,
                                    displayLabel = entry.displayLabel,
                                    events = emptyList(),
                                ),
                                notificationKey = "",
                                receivedAt = entry.receivedAt,
                                carriedOwnEvents = entry.events,
                            ),
                        )
                    }
                }
                for ((id, cleared) in updated) {
                    ownMemory[id] = cleared
                }
                result
            }
            if (pending != null) return pending
        }
    }

    fun enqueue(batch: OperationalBatch, notificationKey: String): Boolean {
        while (true) {
            if (awaitClosingFlushesBeforeLoad()) return false
            var cancelledRetry: Job? = null
            var shouldWakePersist = false
            var retryAfterFlushWait = false
            val enqueued = synchronized(lock) {
                if (closed.get()) return false
                val store = cacheStore
                if (!cacheLoaded && store != null && closingFlushesFor(store, instanceOrder).isNotEmpty()) {
                    retryAfterFlushWait = true
                    return@synchronized false
                }
                val arrivedAt = now()
                val wasAlreadyLoaded = cacheLoaded
                ensureCacheLoadedLocked(arrivedAt)
                if (wasAlreadyLoaded) reloadIfDeferredLocked(store, arrivedAt)
                val id = batch.identityHash
                val previous = waiting[id]
                // Reentrega idêntica não cancela backoff nem zera attempt/skewAttempt/trayAttempt.
                if (previous != null && previous.isSameSnapshot(batch, notificationKey)) {
                    return true
                }
                val sleeping = pendingRetries[id]
                if (sleeping != null && sleeping.work.isSameSnapshot(batch, notificationKey)) {
                    return true
                }
                val active = inFlight
                if (previous == null && !inFlightSuperseded && active != null &&
                    active.batch.identityHash == id && active.isSameSnapshot(batch, notificationKey)
                ) {
                    inFlightSameSnapshotSeen = true
                    return true
                }
                val remembered = forgetOwn(id, arrivedAt)
                // Where an event was first seen when the global record already dropped it: the entries this one replaces know.
                val earlierReceipts = (remembered?.receivedAt ?: emptyMap()) + (previous?.receivedAt ?: emptyMap())
                // The first sighting of a notification the queue refuses is recorded too: it keeps a fresh message fresh
                // when it fits later. The record is bounded (age and size), so refusing does not make it grow.
                val (receipts, receiptAdded) = recordReceipts(batch.events, arrivedAt, earlierReceipts)
                // Conversations, not notifications, fill the queue. Over capacity the notification stays in the Android tray
                // and is picked up again by the next sweep (onListenerConnected) or by the conversation's next message.
                if (previous == null && waiting.size >= capacity) {
                    // Not queued: the own events stay remembered for the conversation's next entry.
                    if (remembered != null) ownMemory[id] = remembered
                    if (receiptAdded && cacheStore != null) {
                        snapshotGeneration += 1L
                        shouldWakePersist = true
                    }
                    return@synchronized false
                }
                val carried = carryOwnEvents(previous, remembered, batch, arrivedAt)
                var carriedAdded = false
                for (event in carried.events) {
                    receipts[event.eventKey] = firstSeenAt.getOrPut(event.eventKey) {
                        carriedAdded = true
                        earlierReceipts[event.eventKey] ?: arrivedAt
                    }
                }
                // A newer notification snapshot supersedes any sleeping retry, and the retry of the item being processed.
                cancelledRetry = pendingRetries.remove(id)?.job
                if (inFlight?.batch?.identityHash == id) inFlightSuperseded = true
                val ownChanged = remembered != null ||
                    batch.events.any { it.own } ||
                    previous?.carriedOwnEvents?.isNotEmpty() == true ||
                    previous?.batch?.events?.any { it.own } == true ||
                    carried.events.isNotEmpty()
                waiting[id] = QueuedOperationalWork(
                    batch = batch,
                    notificationKey = notificationKey,
                    attempt = 0,
                    receivedAt = receipts,
                    carriedOwnEvents = carried.events,
                    carriedOwnPrecedence = carried.precedence,
                    skewAttempt = 0,
                    trayAttempt = 0,
                )
                if ((receiptAdded || carriedAdded || ownChanged) && cacheStore != null) {
                    snapshotGeneration += 1L
                    shouldWakePersist = true
                }
                true
            }
            if (retryAfterFlushWait) continue
            cancelledRetry?.cancel()
            if (shouldWakePersist) persistWake.trySend(Unit)
            if (enqueued) wake.trySend(Unit)
            return enqueued
        }
    }

    /**
     * Remembers when the robot first saw each event; an event seen again keeps its first time. [earlier] has the times
     * recorded by the entries this one replaces, used when the global record no longer has the event.
     */
    private fun recordReceipts(
        events: List<OperationalEvent>,
        arrivedAt: Long,
        earlier: Map<String, Long>,
    ): Pair<MutableMap<String, Long>, Boolean> {
        // An entry older than the answer window can never change a decision again (the event would be too old either
        // way), so pruning by age is lossless and keeps the map small. The size cap is only a backstop for clock jumps.
        val iterator = firstSeenAt.entries.iterator()
        while (iterator.hasNext()) {
            val oldest = iterator.next()
            if (firstSeenAt.size > maxReceipts || arrivedAt - oldest.value > OperationalEventAge.ANSWER_LIMIT_MS) {
                iterator.remove()
            } else if (oldest.value <= arrivedAt) {
                break
            }
            // Otherwise it was written by a clock that was ahead: it stays and must not freeze the pruning behind it.
        }
        var added = false
        val receipts = HashMap<String, Long>(events.size * 2)
        for (event in events) {
            receipts[event.eventKey] = firstSeenAt.getOrPut(event.eventKey) {
                added = true
                earlier[event.eventKey] ?: arrivedAt
            }
        }
        return receipts to added
    }

    private fun rememberOwn(work: QueuedOperationalWork) {
        val rememberedAt = now()
        val own = (work.carriedOwnEvents + work.batch.events.filter { it.own })
            .asSequence()
            .filter { it.timestamp - rememberedAt <= FUTURE_GENERATION_TOLERANCE_MS }
            .distinctBy { it.eventKey }
            .toList()
        if (own.isEmpty()) return
        val ownKeys = own.mapTo(HashSet()) { it.eventKey }
        val precedence = HashMap<String, Set<String>>()
        val overflowed = HashSet<String>()
        for ((key, preceded) in work.carriedOwnPrecedence) {
            if (key in ownKeys) mergeOwnPrecedence(precedence, overflowed, key, preceded)
        }
        for ((key, preceded) in extractOwnPrecedence(work.batch.events)) {
            if (key in ownKeys) mergeOwnPrecedence(precedence, overflowed, key, preceded)
        }
        val id = work.batch.identityHash
        val existingDisk = ownMemory[id]?.takeIf { entry ->
            entry.restoredFromDisk &&
                entry.rememberedAt > 0L &&
                rememberedAt - entry.rememberedAt <= OperationalEventAge.OWN_OBSERVABLE_MS &&
                entry.rememberedAt - rememberedAt <= FUTURE_GENERATION_TOLERANCE_MS
        }
        val maxOwnAge = OperationalEventAge.OWN_OBSERVABLE_MS +
            OperationalEventAge.BLIND_ANSWER_LIMIT_MS
        val validDiskEvents = existingDisk?.events?.filter {
            it.own &&
                rememberedAt - it.timestamp <= maxOwnAge &&
                it.timestamp - rememberedAt <= FUTURE_GENERATION_TOLERANCE_MS
        }.orEmpty()
        val diskToMerge = existingDisk?.takeIf { validDiskEvents.isNotEmpty() }
        val mergedEvents = if (diskToMerge != null) {
            (validDiskEvents + own)
                .distinctBy { it.eventKey }
                .sortedBy { it.timestamp }
                .takeLast(MAX_CARRIED_OWN_EVENTS)
        } else {
            own
        }
        val mergedReceivedAt = if (diskToMerge != null) {
            mergeMinTimestamps(
                diskToMerge.receivedAt,
                work.receivedAt,
                mergedEvents.mapTo(HashSet()) { it.eventKey } + work.receivedAt.keys,
            )
        } else {
            work.receivedAt
        }
        val mergedRememberedAt = if (diskToMerge != null) {
            maxOf(diskToMerge.rememberedAt, rememberedAt)
        } else {
            rememberedAt
        }
        val mergedDisplayLabel = if (diskToMerge != null) {
            work.batch.displayLabel.ifEmpty { diskToMerge.displayLabel }
        } else {
            work.batch.displayLabel
        }
        val mergedIdentitySource = if (diskToMerge != null && work.batch.displayLabel.isEmpty()) {
            diskToMerge.identitySource
        } else {
            work.batch.identitySource
        }
        ownMemory.remove(id)
        ownMemory[id] = RememberedOwn(
            events = mergedEvents,
            receivedAt = mergedReceivedAt,
            rememberedAt = mergedRememberedAt,
            displayLabel = mergedDisplayLabel,
            identitySource = mergedIdentitySource,
            restoredFromDisk = mergedEvents.any { it.eventKey !in ownKeys },
            precedence = precedence,
        )
        val iterator = ownMemory.entries.iterator()
        while (iterator.hasNext()) {
            val oldest = iterator.next().value
            val expired = rememberedAt - oldest.rememberedAt > OperationalEventAge.OWN_OBSERVABLE_MS
            val farInFuture = oldest.rememberedAt - rememberedAt > FUTURE_GENERATION_TOLERANCE_MS
            if (ownMemory.size > MAX_REMEMBERED_CONVERSATIONS || expired || farInFuture) {
                iterator.remove()
            } else if (oldest.rememberedAt <= rememberedAt) {
                break
            }
            // Gravado com relógio levemente adiantado (dentro da tolerância): fica sem travar a poda do que vem atrás.
        }
    }

    private fun forgetOwn(conversationId: String, arrivedAt: Long): RememberedOwn? {
        val remembered = ownMemory.remove(conversationId) ?: return null
        return remembered.takeIf {
            arrivedAt - it.rememberedAt <= OperationalEventAge.OWN_OBSERVABLE_MS &&
                it.rememberedAt - arrivedAt <= FUTURE_GENERATION_TOLERANCE_MS
        }
    }

    private fun carryOwnEvents(
        replaced: QueuedOperationalWork?,
        remembered: RememberedOwn?,
        incoming: OperationalBatch,
        arrivedAt: Long,
    ): CarriedOwn {
        val live = incoming.events.mapTo(HashSet()) { it.eventKey }
        val candidates = buildList {
            if (remembered != null) addAll(remembered.events)
            if (replaced != null) {
                addAll(replaced.carriedOwnEvents)
                addAll(replaced.batch.events.filter { it.own })
            }
        }
        val carried = candidates
            .asSequence()
            // Folga da janela de cegueira: fala de até 60 min mais 60 min ainda pode valer; o processador filtra de novo.
            .filter {
                it.eventKey !in live &&
                    arrivedAt - it.timestamp <= OperationalEventAge.OWN_OBSERVABLE_MS + OperationalEventAge.BLIND_ANSWER_LIMIT_MS &&
                    it.timestamp - arrivedAt <= FUTURE_GENERATION_TOLERANCE_MS
            }
            .distinctBy { it.eventKey }
            .sortedBy { it.timestamp }
            .toList()
            .takeLast(MAX_CARRIED_OWN_EVENTS)
        if (carried.isEmpty()) return CarriedOwn(emptyList(), emptyMap())
        val carriedKeys = carried.mapTo(HashSet()) { it.eventKey }
        val precedence = HashMap<String, Set<String>>()
        val overflowed = HashSet<String>()
        remembered?.precedence?.forEach { (key, preceded) ->
            if (key in carriedKeys) mergeOwnPrecedence(precedence, overflowed, key, preceded)
        }
        replaced?.carriedOwnPrecedence?.forEach { (key, preceded) ->
            if (key in carriedKeys) mergeOwnPrecedence(precedence, overflowed, key, preceded)
        }
        replaced?.batch?.events?.let(::extractOwnPrecedence)?.forEach { (key, preceded) ->
            if (key in carriedKeys) mergeOwnPrecedence(precedence, overflowed, key, preceded)
        }
        return CarriedOwn(carried, precedence)
    }

    /**
     * Captura, por eco próprio, quais chaves inbound do MESMO timestamp o precediam no snapshot de origem.
     * `hasOwnBetween` só consulta o conjunto em empate de timestamp, mantendo memória mínima quando não há empate,
     * e ecos seguidos sem novo inbound compartilham a mesma instância imutável de [Set].
     */
    private fun extractOwnPrecedence(events: List<OperationalEvent>): Map<String, Set<String>> {
        if (events.none { it.own }) return emptyMap()
        val sorted = events.sortedBy { it.timestamp }
        val result = HashMap<String, Set<String>>()
        val overflowed = HashSet<String>()
        val inboundAtTimestamp = LinkedHashSet<String>()
        var cachedSnapshot: Set<String>? = null
        var hasTimestamp = false
        var currentTimestamp = 0L
        for (event in sorted) {
            if (!hasTimestamp || event.timestamp != currentTimestamp) {
                hasTimestamp = true
                currentTimestamp = event.timestamp
                inboundAtTimestamp.clear()
                cachedSnapshot = null
            }
            if (event.own) {
                if (event.eventKey.isNotBlank()) {
                    if (inboundAtTimestamp.size > MAX_CARRIED_OWN_EVENTS) {
                        result.remove(event.eventKey)
                        overflowed.add(event.eventKey)
                    } else if (event.eventKey !in overflowed && event.eventKey !in result) {
                        val snapshot = cachedSnapshot ?: (
                            if (inboundAtTimestamp.isEmpty()) {
                                emptySet()
                            } else {
                                java.util.Collections.unmodifiableSet(inboundAtTimestamp.toSet())
                            }
                            ).also { cachedSnapshot = it }
                        result[event.eventKey] = snapshot
                    }
                }
            } else if (event.eventKey.isNotBlank() && inboundAtTimestamp.add(event.eventKey)) {
                cachedSnapshot = null
            }
        }
        return result
    }

    private fun mergeOwnPrecedence(
        target: MutableMap<String, Set<String>>,
        overflowedKeys: MutableSet<String>,
        eventKey: String,
        incoming: Set<String>?,
    ) {
        if (incoming == null || eventKey in overflowedKeys) return
        if (incoming.size > MAX_CARRIED_OWN_EVENTS) {
            target.remove(eventKey)
            overflowedKeys.add(eventKey)
            return
        }
        val existing = target[eventKey]
        if (existing == null) {
            target[eventKey] = incoming
            return
        }
        if (incoming.isEmpty() || existing.containsAll(incoming)) return
        if (existing.isEmpty()) {
            target[eventKey] = incoming
            return
        }
        val merged = LinkedHashSet<String>(minOf(MAX_CARRIED_OWN_EVENTS, existing.size + incoming.size))
        merged.addAll(existing)
        for (key in incoming) {
            if (key in merged) continue
            if (merged.size >= MAX_CARRIED_OWN_EVENTS) {
                target.remove(eventKey)
                overflowedKeys.add(eventKey)
                return
            }
            merged.add(key)
        }
        target[eventKey] = java.util.Collections.unmodifiableSet(merged)
    }

    /**
     * A retry follows the same rule: a newer snapshot already waiting wins, and one conversation never holds two places.
     * Only the retry still registered for its conversation may come back: [enqueue] unregisters (and cancels) it, so a
     * timer that had already passed its delay cannot put an old snapshot behind the new one.
     */
    private fun requeueRetry(work: QueuedOperationalWork, self: Job) {
        val requeued = synchronized(lock) {
            if (closed.get()) return
            val id = work.batch.identityHash
            if (pendingRetries[id]?.job !== self) return
            pendingRetries.remove(id)
            // Best effort: if the queue is saturated, drop the retry without pausing all clients.
            if (waiting.containsKey(id) || waiting.size >= capacity) return
            waiting[id] = work
            true
        }
        if (requeued) wake.trySend(Unit)
    }

    private fun scheduleRetry(nextWork: QueuedOperationalWork, retry: RetryDirective) {
        val conversationId = nextWork.batch.identityHash
        val retryAt = retry.nextAttemptAt
        val maxDelayMs = if (retry.futureSkew) {
            MAX_RETRY_DELAY_MS + OperationalMessageProcessor.FUTURE_SKEW_BUFFER_MS
        } else {
            MAX_RETRY_DELAY_MS
        }
        val fixedDelayMs = retry.delayMs
        val waitMs = if (fixedDelayMs != null) {
            fixedDelayMs.coerceIn(1L, maxDelayMs)
        } else {
            (retryAt - now()).coerceIn(1L, maxDelayMs)
        }
        val maxExtraWaitMs = minOf(maxDelayMs, RETRY_WAKE_LOCK_BUFFER_MS)
        val retryJob = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                keepAwake(waitMs + RETRY_WAKE_LOCK_BUFFER_MS) {
                    delay(waitMs)
                    if (fixedDelayMs == null) {
                        // Guard against nanoTime vs wall-clock skew or a single NTP step-back so
                        // claimOutbox sees now() >= nextAttemptAt. Uma única espera limitada evita
                        // prender relógios congelados de teste por 5 s em laço; um 2º recuo raro
                        // ainda é reagendado por pendingBackoffRetryAt + preserveAttempt.
                        val remaining = retryAt - now()
                        if (!closed.get() && remaining > 0L) {
                            delay(remaining.coerceAtMost(maxExtraWaitMs))
                        }
                    }
                }
                if (!closed.get() && self != null) requeueRetry(nextWork, self)
            } finally {
                if (self != null) {
                    synchronized(lock) {
                        if (pendingRetries[conversationId]?.job === self) pendingRetries.remove(conversationId)
                    }
                }
            }
        }
        // Registered under the lock, together with the checks that make it worth having: a newer snapshot of this
        // conversation (already waiting, or that arrived while this one was processed) makes this retry stale.
        var replacedJob: Job? = null
        val register = synchronized(lock) {
            val superseded = inFlightSuperseded && inFlight?.batch?.identityHash == conversationId
            if (closed.get() || superseded || waiting.containsKey(conversationId)) {
                false
            } else {
                replacedJob = pendingRetries.put(conversationId, PendingRetry(retryJob, nextWork))?.job
                true
            }
        }
        replacedJob?.cancel()
        if (register) retryJob.start() else retryJob.cancel()
    }

    fun resetState() {
        val (latches, retries) = synchronized(lock) {
            cacheLoaded = true
            cacheLoadDeferredByTransient = false
            waiting.clear()
            firstSeenAt.clear()
            ownMemory.clear()
            snapshotGeneration += 1L
            persistedGeneration = snapshotGeneration
            if (inFlight != null) inFlightSuperseded = true
            inFlightRedeliverable = false
            inFlightSameSnapshotSeen = false
            cacheStore?.let { store ->
                store.clear()
                snapshotClearEpoch = store.currentClearEpoch()
            }
            val toWake = waitLatches.toList().also { waitLatches.clear() }
            val toCancel = pendingRetries.values.map { it.job }.also { pendingRetries.clear() }
            toWake to toCancel
        }
        latches.forEach { it.countDown() }
        retries.forEach { it.cancel() }
    }

    private fun beginClose(): Triple<ClosingFlush?, List<CountDownLatch>, List<Job>> = synchronized(lock) {
        closed.set(true)
        val flushToAttach = if (!closingFlushRegistered) {
            closingFlushRegistered = true
            val store = cacheStore
            val job = persistJob
            if (store != null && job != null) registerClosingFlushLocked(store, job, instanceOrder) else null
        } else {
            null
        }
        val latches = waitLatches.toList().also { waitLatches.clear() }
        val retries = pendingRetries.values.map { it.job }.also { pendingRetries.clear() }
        Triple(flushToAttach, latches, retries)
    }

    fun close() {
        val (flushToAttach, latches, retries) = beginClose()
        flushToAttach?.let(::attachClosingFlushCleanup)
        latches.forEach { it.countDown() }
        retries.forEach { it.cancel() }
        wake.close()
        persistWake.close()
    }

    suspend fun stopAndJoin() {
        val (flushToAttach, latches, retries) = beginClose()
        flushToAttach?.let(::attachClosingFlushCleanup)
        latches.forEach { it.countDown() }
        retries.forEach { it.cancel() }
        wake.close()
        persistWake.close()
        consumer.cancelAndJoin()
        retries.forEach { it.join() }
        persistJob?.join()
    }

    companion object {
        /** Conversations waiting (not notifications). */
        internal const val MAX_QUEUE_CAPACITY = 2_048
        internal const val MAX_RETRIES = 2
        internal const val MAX_SKEW_RETRIES = 2
        internal const val MAX_TRAY_RETRIES = 2
        internal const val MAX_RETRY_DELAY_MS = 5_000L
        private const val RETRY_WAKE_LOCK_BUFFER_MS = 5_000L
        private const val MAX_CARRIED_OWN_EVENTS = 25
        private const val MAX_RECEIPTS = 65_536
        /** Conversations whose own events are remembered after the worker took them; each is forgotten after 30 min. */
        private const val MAX_REMEMBERED_CONVERSATIONS = 256

        private class ClosingFlush(
            val key: Any,
            val job: Job,
            val order: Long,
        )

        private val nextDispatcherOrder = AtomicLong(0L)
        // Ordem de travas: `dispatcher.lock` -> `handoffLock` (folha; nunca adquire outra trava).
        private val handoffLock = Any()
        private val closingFlushesByKey = HashMap<Any, MutableList<ClosingFlush>>()

        private fun registerClosingFlushLocked(
            store: DispatcherCacheStore,
            job: Job,
            order: Long,
        ): ClosingFlush? {
            if (job.isCompleted) return null
            val key = store.handoffKey()
            val flush = ClosingFlush(key = key, job = job, order = order)
            synchronized(handoffLock) {
                if (job.isCompleted) return null
                closingFlushesByKey.getOrPut(key) { ArrayList() }.add(flush)
            }
            return flush
        }

        private fun attachClosingFlushCleanup(flush: ClosingFlush) {
            flush.job.invokeOnCompletion {
                synchronized(handoffLock) {
                    val list = closingFlushesByKey[flush.key]
                    if (list != null) {
                        list.remove(flush)
                        if (list.isEmpty()) closingFlushesByKey.remove(flush.key)
                    }
                }
            }
        }

        private fun closingFlushesFor(
            store: DispatcherCacheStore,
            maxOrderExclusive: Long,
        ): List<ClosingFlush> {
            val key = store.handoffKey()
            return synchronized(handoffLock) {
                val list = closingFlushesByKey[key] ?: return@synchronized emptyList()
                list.filter { it.order < maxOrderExclusive && !it.job.isCompleted }
            }
        }
    }
}

internal suspend fun deliverOperationalReply(
    bindings: ConversationBindings,
    settings: MessagingSettings,
    expected: ConversationBinding?,
    conversationId: String,
    now: () -> Long,
    extraPermitted: () -> Boolean,
    onListenerDisconnected: () -> Unit = {},
    effect: () -> SendResult,
): SendResult {
    if (expected == null) return SendResult.Unavailable("Conversa não vinculada")
    var quotaOutcome = OperationalQuotaResult.ALLOWED
    val delivery = bindings.deliverIfCurrent(
        expected = expected,
        permitted = {
            if (!settings.operationalEnabled || settings.isPausedAsStored()) {
                false
            } else if (!settings.listenerConnected) {
                onListenerDisconnected()
                false
            } else if (!extraPermitted()) {
                if (settings.operationalEnabled && !settings.isPausedAsStored() && !settings.listenerConnected) {
                    onListenerDisconnected()
                }
                false
            } else {
                val outcome = settings.claimOperationalReplyOutcomeIfActive(conversationId, now(), expected.automationSince)
                if (outcome == null) {
                    if (settings.operationalEnabled && !settings.isPausedAsStored() && !settings.listenerConnected) {
                        onListenerDisconnected()
                    }
                    false
                } else {
                    quotaOutcome = outcome
                    quotaOutcome == OperationalQuotaResult.ALLOWED
                }
            }
        },
        effect = effect,
    )
    return when (quotaOutcome) {
        OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT -> {
            bindings.pauseIfCurrent(expected, needsAttention = true, now = now())
            SendResult.Unavailable(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON)
        }
        OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT -> {
            bindings.pauseIfCurrent(expected, needsAttention = true, now = now())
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
    futureSkewRetryAt: Long? = null,
    onFutureSkewExhausted: (suspend () -> Unit)? = null,
    backoffRetryAt: Long? = null,
    maintenanceEpoch: Long? = null,
): RetryDirective? {
    fun maintenanceChanged(): Boolean =
        maintenanceEpoch != null &&
            (DataMaintenanceLock.isMaintenanceActive || DataMaintenanceLock.currentMaintenanceEpoch != maintenanceEpoch)
    if (maintenanceChanged()) return null
    if (result == null && futureSkewRetryAt != null) {
        if (work.skewAttempt < OperationalEventDispatcher.MAX_SKEW_RETRIES && canRetry()) {
            if (maintenanceChanged()) return null
            return RetryDirective(futureSkewRetryAt, futureSkew = true)
        }
        if (maintenanceChanged()) return null
        if (work.skewAttempt >= OperationalEventDispatcher.MAX_SKEW_RETRIES) {
            if (onFutureSkewExhausted != null) {
                onFutureSkewExhausted()
            } else if (work.batch.events.any { !it.own && !it.media }) {
                settings.diagnostic(OperationalMessageProcessor.FUTURE_TIMESTAMP_SILENCE_REASON)
            }
        }
        return null
    }
    if ((result == null || result == SendResult.Sent) && backoffRetryAt != null) {
        // O envio que saiu zera a contagem de falhas mesmo com outra linha ainda esperando a vez.
        if (result == SendResult.Sent) settings.recordOperationalResult(result)
        return if (work.skewAttempt < OperationalEventDispatcher.MAX_SKEW_RETRIES && canRetry()) {
            if (maintenanceChanged()) return null
            RetryDirective(backoffRetryAt, preserveAttempt = true)
        } else {
            null
        }
    }
    val retry = if (
        result is SendResult.Unavailable &&
        !MessagingSettings.isQuotaUnavailable(result) &&
        work.attempt < OperationalEventDispatcher.MAX_RETRIES &&
        canRetry()
    ) {
        findPendingRetryAt()?.let { RetryDirective(it) }
    } else {
        null
    }
    if (maintenanceChanged()) return null
    if (result != null && retry == null) {
        settings.recordOperationalResult(result)
    }
    return retry
}

internal fun isRedeliverableOperationalOutcome(
    result: SendResult?,
    snapshotMismatchSeen: Boolean,
    trayUnreadableSeen: Boolean,
    unreadableInSend: Boolean,
    listenerDisconnectedSeen: Boolean = false,
): Boolean = when {
    result == null -> snapshotMismatchSeen || trayUnreadableSeen || listenerDisconnectedSeen
    result is SendResult.Unavailable && !MessagingSettings.isQuotaUnavailable(result) ->
        unreadableInSend ||
            result.reason == "Notificação substituída" ||
            result.reason == "Notificação atualizada" ||
            result.reason == "Notificação indisponível" ||
            (result.reason == "Vínculo ou autorização alterados" && (snapshotMismatchSeen || listenerDisconnectedSeen)) ||
            (result.reason == "Automação pausada" && listenerDisconnectedSeen)
    else -> false
}

internal suspend fun findOperationalPendingRetryAt(
    db: AppDatabase,
    batch: OperationalBatch,
    carriedOutboxId: String? = null,
    allowZeroNextAttempt: Boolean = false,
): Long? {
    val batchOutboxIds = batch.events.asSequence()
        .filter { !it.own && !it.media }
        .map { "reply:${it.eventKey}" }
        .toSet()
    if (batchOutboxIds.isEmpty()) return null
    val session = db.dao().conversation(batch.identityHash)
    val activePromptSession = session != null && !session.paused && session.step != "HUMAN"
    return db.dao().pendingOutboxForConversation(batch.identityHash)
        // O aviso/lembrete do pedido de barbeiro ou um prompt preservado (lista reconstruída, pergunta do nome)
        // que saiu de carona neste lote tem o id do balão em que foi criado, não o de agora.
        .firstOrNull {
            val matchesBatch = it.id in batchOutboxIds ||
                (carriedOutboxId != null && it.id == carriedOutboxId) ||
                HumanWaiting.isNotice(it.deduplicationKey) ||
                (activePromptSession &&
                    !it.deduplicationKey.startsWith(PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX))
            matchesBatch && it.attempts in 0..2 && (it.nextAttemptAt > 0L || (allowZeroNextAttempt && it.nextAttemptAt == 0L))
        }
        ?.nextAttemptAt
}

internal sealed interface TrayNotificationLookup {
    data class Found(val notification: StatusBarNotification) : TrayNotificationLookup
    data object Missing : TrayNotificationLookup
    data object Unreadable : TrayNotificationLookup
}

/**
 * Separa "li a bandeja e a notificação não está mais lá" ([TrayNotificationLookup.Missing]) de
 * "não consegui ler a bandeja" ([TrayNotificationLookup.Unreadable]: `activeNotifications` nulo ou exceção).
 * Só `Missing` conta como notificação dispensada pelo dono/WhatsApp.
 */
internal fun lookupTrayNotification(
    notificationKey: String,
    readActiveNotifications: () -> Array<StatusBarNotification>?,
    onUnreadable: () -> Unit = {},
): TrayNotificationLookup = try {
    val active = readActiveNotifications()
    if (active == null) {
        onUnreadable()
        TrayNotificationLookup.Unreadable
    } else {
        val found = active.firstOrNull { it.key == notificationKey }
        if (found != null) TrayNotificationLookup.Found(found) else TrayNotificationLookup.Missing
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: RemoteException) {
    onUnreadable()
    TrayNotificationLookup.Unreadable
} catch (_: RuntimeException) {
    onUnreadable()
    TrayNotificationLookup.Unreadable
}

class WhatsAppNotificationService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = Channel<Pair<IncomingMessage, Notification>>(32)
    private val observationUpdates = Channel<String>(Channel.CONFLATED)
    private val settings by lazy { MessagingSettings(this, now = { clock() }) }
    private val dispatcherLock = Any()
    @Volatile private var operationalDispatcher: OperationalEventDispatcher? = null
    private val maintenanceResetHook: () -> Unit = {
        val dispatcher = synchronized(dispatcherLock) { operationalDispatcher }
        if (dispatcher != null) {
            dispatcher.resetState()
        } else {
            FileDispatcherCacheStore.clear(applicationContext)
        }
        try {
            watchState().clearBlindWindow()
            BlindWindowNotice(applicationContext).clear()
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "não consegui limpar janela de cegueira na manutenção: ${error.javaClass.simpleName}")
        }
    }
    @Volatile private var serviceDestroyed = false
    @Volatile private var fatalPauseFailed = false
    @Volatile private var pendingQueuePauseJob: Job? = null
    @Volatile private var pendingLegacyQueuePauseJob: Job? = null
    internal var databaseProvider: (() -> AppDatabase)? = null
    internal var cacheStoreProvider: (() -> DispatcherCacheStore)? = null
    private val db by lazy { databaseProvider?.invoke() ?: AppDatabase.open(this) }
    internal var replyPacing: ReplyPacing = ReplyPacing.Default
    internal var profileSerialProvider: ((UserHandle) -> Long)? = null
    internal var activeNotificationsProvider: (() -> Array<StatusBarNotification>?)? = null
    internal var operationalAttemptHandler: (suspend (QueuedOperationalWork) -> RetryDirective?)? = null
    internal var rebindRequester: ((ComponentName) -> Unit)? = null
    /** Costura de teste: relógio usado pelo sinal de vida, janela de cegueira, fila e processador. */
    internal var clock: () -> Long = System::currentTimeMillis

    /** Costura de teste: relógio monotônico usado pelo backoff da releitura da bandeja e medição do pacing. */
    @Volatile
    internal var elapsedClock: () -> Long = SystemClock::elapsedRealtime

    private fun watchState(): RobotWatchState = RobotWatchState(applicationContext, now = { clock() })

    private fun recordAliveSignal(force: Boolean = false) {
        try {
            val state = watchState()
            // Sem horário: o relógio é lido dentro da trava do sinal de vida (ver [RobotWatchState.recordAlive]).
            state.recordAlive(force = force)
            // Sem horário: o relógio é lido dentro da trava do sinal de vida (ver [RobotWatchState.clearBlindWindowIfExpired]).
            state.clearBlindWindowIfExpired()
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "não consegui gravar sinal de vida do ouvinte: ${error.javaClass.simpleName}")
        }
    }

    private data class TraySweepSnapshot(
        val notificationKey: String,
        val eventKeys: List<String>,
    )

    private data class SweepTriggerBudget(
        val snapshot: TraySweepSnapshot,
        val cycles: Int,
        val exhausted: Boolean = false,
    )

    /** Costura de teste: atrasos das releituras quando activeNotifications falha ou vem nulo na reconexão ou ao esgotar tentativas. */
    @Volatile
    internal var reconnectSweepRetryDelaysMs: List<Long> = RECONNECT_SWEEP_RETRY_DELAYS_MS
    private val sweepLock = Any()
    // Ler a bandeja e pôr na fila é um passo só: sem isto, o retrato lido há pouco entraria por cima da mensagem que
    // acabou de chegar, seria descartado por não bater com a bandeja, e o cliente ficaria sem resposta.
    private val trayOrderLock = Any()
    @Volatile private var reconnectSweepJob: Job? = null
    // Bandeja que oscila: a releitura seguinte parte da próxima espera, senão o robô releria tudo a cada poucos segundos.
    private var nextSweepStep = 0
    private var lastGoodSweepAt = -1L
    private var consecutiveGoodSweeps = 0
    private val sweepBudgetsByConversation = LinkedHashMap<String, SweepTriggerBudget>()

    private fun traySweepSnapshot(notificationKey: String, batch: OperationalBatch): TraySweepSnapshot =
        TraySweepSnapshot(notificationKey = notificationKey, eventKeys = batch.events.map { it.eventKey })

    private fun putSweepBudgetLocked(conversationId: String, budget: SweepTriggerBudget) {
        sweepBudgetsByConversation.remove(conversationId)
        sweepBudgetsByConversation[conversationId] = budget
        while (sweepBudgetsByConversation.size > MAX_SWEEP_BUDGET_CONVERSATIONS) {
            val oldest = sweepBudgetsByConversation.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }

    private fun isExhaustedSweepSnapshot(conversationId: String, snapshot: TraySweepSnapshot): Boolean =
        synchronized(sweepLock) {
            val budget = sweepBudgetsByConversation[conversationId]
            budget != null && budget.exhausted && budget.snapshot == snapshot
        }

    private fun cancelTraySweep() {
        val job = synchronized(sweepLock) {
            nextSweepStep = 0
            lastGoodSweepAt = -1L
            consecutiveGoodSweeps = 0
            sweepBudgetsByConversation.clear()
            reconnectSweepJob.also { reconnectSweepJob = null }
        }
        job?.cancel()
    }

    // Releitura tardia única: não acumula corrotinas, encerra na primeira leitura boa e avisa no diagnóstico se esgotar.
    private fun scheduleTraySweep(triggerWork: QueuedOperationalWork? = null) {
        val delays = reconnectSweepRetryDelaysMs
        var budgetExhausted = false
        val jobToStart = synchronized(sweepLock) {
            if (serviceDestroyed || !isCurrentConnectedInstance()) return
            if (reconnectSweepJob?.isCompleted == false) return
            val nowElapsed = elapsedClock()
            val sinceGoodSweep = if (lastGoodSweepAt >= 0L && nowElapsed >= lastGoodSweepAt) {
                nowElapsed - lastGoodSweepAt
            } else {
                -1L
            }
            val withinMemory = sinceGoodSweep in 0..SWEEP_BACKOFF_MEMORY_MS
            if (!withinMemory) {
                nextSweepStep = 0
                consecutiveGoodSweeps = 0
            }
            val maxSnapshotCycles = delays.size.coerceAtLeast(1)
            val maxGlobalCycles = maxOf(delays.size, MAX_GLOBAL_CONSECUTIVE_SWEEPS)
            if (triggerWork != null) {
                val conversationId = triggerWork.batch.identityHash
                val snapshot = traySweepSnapshot(triggerWork.notificationKey, triggerWork.batch)
                val existing = sweepBudgetsByConversation[conversationId]
                val previousCycles = if (existing != null && existing.snapshot == snapshot) existing.cycles else 0
                if (previousCycles >= maxSnapshotCycles || consecutiveGoodSweeps >= maxGlobalCycles) {
                    if (previousCycles >= maxSnapshotCycles) {
                        putSweepBudgetLocked(
                            conversationId,
                            SweepTriggerBudget(snapshot = snapshot, cycles = previousCycles, exhausted = true),
                        )
                    }
                    budgetExhausted = true
                    return@synchronized null
                }
                putSweepBudgetLocked(
                    conversationId,
                    SweepTriggerBudget(snapshot = snapshot, cycles = previousCycles + 1, exhausted = false),
                )
            } else if (consecutiveGoodSweeps >= maxGlobalCycles) {
                budgetExhausted = true
                return@synchronized null
            }
            // Em listas curtas de teste (<= 2 esperas) para no penúltimo passo; em produção (5 esperas) avança até 120 s (sem WakeLock).
            val maxStart = if (delays.size <= 2) (delays.lastIndex - 1).coerceAtLeast(0) else delays.lastIndex
            val firstStep = if (withinMemory) nextSweepStep.coerceIn(0, maxStart) else 0
            scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                try {
                    for (step in firstStep..delays.lastIndex) {
                        val delayMs = delays[step]
                        // Com a tela apagada o celular dormiria no meio da espera curta e a mensagem venceria sem resposta.
                        if (delayMs <= SWEEP_AWAKE_LIMIT_MS) withCpuAwake(delayMs + 5_000L) { delay(delayMs) } else delay(delayMs)
                        if (serviceDestroyed || !isCurrentConnectedInstance()) return@launch
                        val seenConversationIds = HashSet<String>()
                        val read = synchronized(trayOrderLock) {
                            readActiveNotificationsOrNull()?.also { retry ->
                                synchronized(sweepLock) {
                                    if (reconnectSweepJob === self) {
                                        nextSweepStep = step + 1
                                        lastGoodSweepAt = elapsedClock()
                                        consecutiveGoodSweeps += 1
                                    }
                                }
                                retry.sortedBy { it.postTime }.forEach { sbn ->
                                    handlePosted(sbn, skipExhaustedSweepSnapshot = true)?.let { seenConversationIds.add(it) }
                                }
                            }
                        }
                        if (read != null) {
                            flushRestoredOwnNotIn(seenConversationIds)
                            return@launch
                        }
                    }
                    if (!serviceDestroyed && isCurrentConnectedInstance()) {
                        settings.diagnostic(TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC)
                    }
                } finally {
                    synchronized(sweepLock) {
                        if (reconnectSweepJob === self) reconnectSweepJob = null
                    }
                }
            }.also { reconnectSweepJob = it }
        }
        if (budgetExhausted) {
            if (!serviceDestroyed && isCurrentConnectedInstance()) {
                settings.diagnostic(TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC)
            }
            return
        }
        jobToStart?.start()
    }

    /** Costura de teste: simula fila operacional indisponível com o serviço ainda vivo. */
    internal fun closeOperationalDispatcherForTest() {
        val dispatcher = synchronized(dispatcherLock) {
            operationalDispatcher.also { operationalDispatcher = null }
        }
        dispatcher?.close()
    }

    /** Costura de teste: expõe o job atual da pausa assíncrona por erro de fila operacional. */
    internal fun currentQueuePauseJobForTest(): Job? = pendingQueuePauseJob

    /** Costura de teste: expõe o job de persistência assíncrona do snapshot do despachante. */
    internal fun currentPersistJobForTest(): Job? =
        synchronized(dispatcherLock) { operationalDispatcher }?.currentPersistJobForTest()

    /** Costura de teste: aguarda o fim da pausa assíncrona disparada por erro de fila operacional. */
    internal fun awaitQueuePauseForTest(timeoutMs: Long = 5_000L) {
        val job = checkNotNull(pendingQueuePauseJob) { "pausa assíncrona por erro de fila não foi agendada" }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted) {
            check(System.currentTimeMillis() < deadline) { "pausa assíncrona por erro de fila não terminou" }
            Thread.sleep(10)
        }
    }

    /** Costura de teste: simula fila legada de eventos indisponível com o serviço ainda vivo. */
    internal fun closeEventsForTest() {
        events.close()
    }

    /** Costura de teste: aguarda o fim da pausa assíncrona do ramo legado (fila de eventos cheia/indisponível). */
    internal fun awaitLegacyQueuePauseForTest(timeoutMs: Long = 5_000L) {
        val job = checkNotNull(pendingLegacyQueuePauseJob) { "pausa assíncrona legada não foi agendada" }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!job.isCompleted) {
            check(System.currentTimeMillis() < deadline) { "pausa assíncrona legada não terminou" }
            Thread.sleep(10)
        }
    }

    private fun scheduleLegacyQueuePause() {
        val jobToStart = synchronized(dispatcherLock) {
            if (serviceDestroyed || pendingLegacyQueuePauseJob?.isCompleted == false) return
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (synchronized(dispatcherLock) { serviceDestroyed }) return@launch
                try {
                    settings.underOperationalLock {
                        if (!settings.operationalEnabled && (!settings.paused || settings.pausedOnlyForHourlyLimit())) {
                            settings.paused = true
                            settings.diagnostic("Pausado: fila de eventos indisponível ou cheia.")
                        }
                    }
                } catch (_: RuntimeException) {
                    fatalPauseFailed = true
                    clearListenerConnectedIfCurrent()
                    Log.e("BarberFlow", "Não foi possível persistir a pausa; serviço interrompido.")
                }
            }.also { pendingLegacyQueuePauseJob = it }
        }
        jobToStart.start()
    }

    private fun scheduleQueuePause(expectedDispatcher: OperationalEventDispatcher?) {
        val jobToStart = synchronized(dispatcherLock) {
            if (serviceDestroyed || operationalDispatcher !== expectedDispatcher || pendingQueuePauseJob?.isCompleted == false) return
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                if (synchronized(dispatcherLock) { serviceDestroyed || operationalDispatcher !== expectedDispatcher }) return@launch
                try {
                    if (!settings.paused || settings.pausedOnlyForHourlyLimit()) {
                        if (synchronized(dispatcherLock) { serviceDestroyed || operationalDispatcher !== expectedDispatcher }) return@launch
                        val wasRunning = settings.pauseForSafety()
                        if (wasRunning) {
                            settings.diagnostic("Pausado: fila operacional indisponível.")
                            // Pausa de segurança que a dona não fez: avisa. Já fora da trava (o setter terminou).
                            RobotAlerts(applicationContext).raise(RobotAlertKind.FALHAS) {
                                settings.alertStillApplies(RobotAlertKind.FALHAS)
                            }
                        }
                    }
                } catch (_: RuntimeException) {
                    fatalPauseFailed = true
                    clearListenerConnectedIfCurrent()
                    Log.e("BarberFlow", "Não foi possível persistir a pausa; serviço interrompido.")
                }
            }.also { pendingQueuePauseJob = it }
        }
        jobToStart.start()
    }

    private fun readActiveNotificationsOrNull(): Array<StatusBarNotification>? = try {
        val provider = activeNotificationsProvider
        if (provider != null) provider() else activeNotifications
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RemoteException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun isCurrentConnectedInstance(): Boolean = synchronized(activeInstanceLock) {
        activeInstance === this && settings.listenerConnected
    }

    /** Costura de teste: lê se o acesso às notificações está liberado (lança `RuntimeException` quando o sistema falha). */
    @Volatile
    internal var listenerAccessReader: () -> Boolean = {
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    }
    internal val operationalDispatcherFatalHandled: Boolean get() = operationalDispatcher?.isFatalHandled == true
    private fun markListenerConnected() {
        synchronized(activeInstanceLock) {
            activeInstance = this
            settings.setListenerConnected(true)
        }
    }

    private fun clearListenerConnectedIfCurrent(persistLastKnown: Boolean = true): Boolean = synchronized(activeInstanceLock) {
        if (activeInstance != null && activeInstance !== this) return false
        activeInstance = null
        settings.setListenerConnected(false, persistLastKnown = persistLastKnown)
        true
    }

    private fun persistDisconnectedIfStillDown() {
        try {
            synchronized(activeInstanceLock) {
                val current = activeInstance
                val live = current != null && !current.serviceDestroyed
                if (!live && !settings.listenerConnected) {
                    RobotWatchState(applicationContext).setLastKnownConnected(false, commit = true)
                }
            }
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "não consegui persistir desconexão do ouvinte: ${error.javaClass.simpleName}")
        }
    }

    private fun serial(user: UserHandle): Long = profileSerialProvider?.invoke(user) ?: try {
        getSystemService(UserManager::class.java)?.getSerialNumberForUser(user) ?: -1L
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RemoteException) {
        -1L
    } catch (_: RuntimeException) {
        -1L
    }
    private suspend fun authorized(onListenerDisconnected: (() -> Unit)? = null): Boolean {
        if (!isAndroidSupportedForRobot()) return false
        val activation = ActivationRuntime.get(this)
        activation.initialize()
        if (settings.paused || !settings.operationalEnabled) return false
        if (!settings.listenerConnected) {
            if (activation.view().automationAllowed) onListenerDisconnected?.invoke()
            return false
        }
        return activation.view().automationAllowed
    }

    /** Leitura pura para uso dentro de `db.withTransaction`: zero E/S, zero `commit()`, zero `Mutex`. */
    private fun authorizedInTransaction(
        activation: ActivationController,
        onListenerDisconnected: (() -> Unit)? = null,
    ): Boolean {
        if (!isAndroidSupportedForRobot()) return false
        if (settings.isPausedAsStored() || !settings.operationalEnabled) return false
        if (!settings.listenerConnected) {
            if (activation.view().automationAllowed) onListenerDisconnected?.invoke()
            return false
        }
        return activation.view().automationAllowed
    }

    private suspend fun resolveAlertZone(): ZoneId = try {
        resolveStoreTimeZone(db)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        DEFAULT_STORE_ZONE
    }

    private suspend fun deliverSignalWithZone(signal: AlertSignal) {
        try {
            // Já consumido: resolve o fuso e entrega em NonCancellable para não perder o sinal em corrida com onDestroy.
            withContext(NonCancellable) {
                val alertZone = if (signal is AlertSignal.HourlyPause) resolveAlertZone() else DEFAULT_STORE_ZONE
                RobotAlerts(applicationContext, zone = { alertZone }).deliverSignal(settings, signal)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "Aviso do robô não entregue: ${error.javaClass.simpleName}")
        }
    }

    /** Costura de teste: executada no `finally` de [processOperationalAttempt], logo antes de `takeAlertSignal()`. */
    @Volatile
    internal var beforeTakeAlertSignalForTest: (() -> Unit)? = null

    private suspend fun deliverPendingAlertSuspend(beforeTakeAlertSignal: (() -> Unit)? = null) {
        if (!currentCoroutineContext().isActive) return
        val signal = try {
            beforeTakeAlertSignal?.invoke()
            settings.takeAlertSignal()
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "Aviso do robô não entregue: ${error.javaClass.simpleName}")
            null
        } ?: return
        deliverSignalWithZone(signal)
    }

    /**
     * Entrega o aviso que a trava de segurança deixou gravado (3 falhas, limite da hora, fim da pausa) FORA dela
     * e fora da thread principal: só agenda em [scope] quando há sinal gravado no disco, evitando trava operacional,
     * `commit()`, criação de canal, `notify()` ou leitura de banco no callback do sistema. Se `onDestroy` cancelar
     * antes da corrotina começar, o sinal permanece no disco para a próxima reconexão ou rodada do vigia.
     */
    private fun deliverPendingAlert() {
        if (serviceDestroyed) return
        try {
            if (!settings.hasAlertSignalStored) return
            scope.launch(Dispatchers.IO) { deliverPendingAlertSuspend() }
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "Aviso do robô não entregue: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun processOperationalAttempt(work: QueuedOperationalWork): RetryDirective? {
        var primary: Throwable? = null
        return try {
            processOperationalAttemptCore(work)
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            // A 3ª falha ou a 301ª resposta da hora acabaram de pausar o robô dentro da trava: agora, fora dela, avisa.
            // Não deixa CancellationException de saída de NonCancellable sobrescrever falha fatal do Room.
            try {
                deliverPendingAlertSuspend(beforeTakeAlertSignal = beforeTakeAlertSignalForTest)
            } catch (cancelled: CancellationException) {
                val caught = primary
                if (caught != null) {
                    if (caught is CancellationException) {
                        addSuppressedToSameClassRoot(caught, cancelled)
                    } else if (caught !== cancelled) {
                        caught.addSuppressed(cancelled)
                    }
                } else {
                    throw cancelled
                }
            }
        }
    }

    /**
     * Grava a fala do dono de um item que a bandeja não confirma (ou que o ouvinte caído não deixa conferir) e anota que a cliente
     * ficou sem resposta, para um "ok" posterior não marcar o horário que ela pediu para mudar. Nunca responde.
     */
    private suspend fun recordOwnerSpeechOfStaleWork(work: QueuedOperationalWork) {
        // Lido ANTES de gravar: reler dentro do catch acusa o estado de depois da falha, e o ouvinte pode ter mudado no meio.
        val wasConnected = settings.listenerConnected
        val activation = ActivationRuntime.get(this)
        try {
            OperationalMessageProcessor(
                db = db,
                adapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String): SendResult =
                        SendResult.Unavailable("Notificação indisponível")
                },
                enabled = { authorized() },
                enabledInTransaction = { authorizedInTransaction(activation) },
                now = { clock() },
                settings = settings,
                // Sem isto o aviso "o robô não entendeu" ficava na bandeja depois de o dono já ter respondido.
                onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(applicationContext, db, notice) },
            ).recordOwnerSpeechOfStaleBatch(work.batch, work.carriedOwnEvents)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            // Com o ouvinte caído isto é um extra: falha ao gravar não pode virar parada fatal do robô (antes nada era gravado).
            if (wasConnected) throw error
            Log.w("BarberFlow", "Fala do dono não gravada com o ouvinte caído: ${error.javaClass.simpleName}")
        }
    }

    private suspend fun hasPendingConfirmationForBatch(batch: OperationalBatch): Boolean {
        val batchOutboxIds = batch.events.asSequence()
            .filter { !it.own && !it.media }
            .map { "reply:${it.eventKey}" }
            .toSet()
        if (batchOutboxIds.isEmpty()) return false
        return DataMaintenanceLock.withProcessingIfIdle {
            db.dao().pendingConfirmations(batch.identityHash).any { it.id in batchOutboxIds && it.attempts < 3 }
        } == true
    }

    private suspend fun hasPendingConfirmationForConversation(conversationId: String): Boolean =
        DataMaintenanceLock.withProcessingIfIdle {
            db.dao().pendingConfirmations(conversationId).isNotEmpty()
        } == true

    private suspend fun cancelPendingConfirmationsOfStaleWork(
        work: QueuedOperationalWork,
        allInConversation: Boolean = false,
    ) {
        val activation = ActivationRuntime.get(this)
        OperationalMessageProcessor(
            db = db,
            adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult =
                    SendResult.Unavailable("Notificação indisponível")
            },
            enabled = { authorized() },
            enabledInTransaction = { authorizedInTransaction(activation) },
            now = { clock() },
            settings = settings,
        ).cancelPendingConfirmationsOfStaleBatch(work.batch, allInConversation = allInConversation)
    }

    private suspend fun processOperationalAttemptCore(work: QueuedOperationalWork): RetryDirective? {
        val roboAindaPendente = try {
            reconciliarLimpezaPendenteCopiaBloqueandoRobo(applicationContext, db) { clock() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!settings.operationalEnabled) {
                Log.w("BarberFlow", "Reconciliação da cópia falhou com robô desligado: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                return null
            }
            throw error
        }
        if (roboAindaPendente) {
            Log.w("BarberFlow", "Limpeza pendente do robô não concluída; tentativa ignorada.")
            return null
        }
        val epochBeforeProcess = DataMaintenanceLock.currentMaintenanceEpoch
        fun maintenanceChanged(): Boolean =
            DataMaintenanceLock.isMaintenanceActive || DataMaintenanceLock.currentMaintenanceEpoch != epochBeforeProcess
        if (maintenanceChanged()) return null
        if (!settings.operationalEnabled) return null
        val currentDispatcher = synchronized(dispatcherLock) { operationalDispatcher }
        // Android unbound the listener (rebind, service teardown): the tray is not readable, so recording the message as
        // "robô desligado" in inbound_events would burn it for good. Leave the database alone; onListenerConnected re-reads
        // the active notifications and they come back through the queue.
        if (!settings.listenerConnected) {
            currentDispatcher?.setInFlightRedeliverable(work, true)
            // Só a fala do dono entra no banco, e nunca a mensagem do cliente: se a notificação já foi dispensada, a releitura
            // não a traz de volta e a fala se perderia (o robô responderia por cima do dono); se ela só ficou ilegível, a
            // releitura traz a mesma fala, já gravada, que não pausa de novo.
            recordOwnerSpeechOfStaleWork(work)
            return null
        }
        if (!isAndroidSupportedForRobot()) {
            if (!settings.paused) settings.diagnostic(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            return null
        }
        val batch = work.batch
        val notificationKey = work.notificationKey
        // A bandeja que não pôde ser lida (nula/exceção) NÃO é notificação dispensada: a resposta ainda vale e tenta de novo.
        val trayUnreadableSeen = AtomicBoolean(false)
        val trayUnreadableInSend = AtomicBoolean(false)
        val snapshotMismatchSeen = AtomicBoolean(false)
        val listenerDisconnectedSeen = AtomicBoolean(false)
        val markListenerDisconnected: () -> Unit = { listenerDisconnectedSeen.set(true) }
        fun lookupCurrentWithTray(): Pair<TrayNotificationLookup, Array<StatusBarNotification>?> {
            var active: Array<StatusBarNotification>? = null
            val lookup = lookupTrayNotification(
                notificationKey = notificationKey,
                readActiveNotifications = {
                    val provider = activeNotificationsProvider
                    (if (provider != null) provider() else activeNotifications).also { active = it }
                },
                onUnreadable = {
                    settings.diagnostic("Notificações do Android indisponíveis no momento.")
                },
            ).also { if (it === TrayNotificationLookup.Unreadable) trayUnreadableSeen.set(true) }
            return lookup to active
        }
        fun currentNotification(): StatusBarNotification? =
            (lookupCurrentWithTray().first as? TrayNotificationLookup.Found)?.notification
        fun matchesLookup(lookup: TrayNotificationLookup): Boolean? = try {
            when (lookup) {
                TrayNotificationLookup.Unreadable -> null
                TrayNotificationLookup.Missing -> {
                    snapshotMismatchSeen.set(true)
                    false
                }
                is TrayNotificationLookup.Found -> {
                    val current = lookup.notification
                    if (current.user != Process.myUserHandle()) {
                        snapshotMismatchSeen.set(true)
                        false
                    } else {
                        val userSerial = serial(current.user)
                        if (userSerial < 0L) {
                            trayUnreadableSeen.set(true)
                            settings.diagnostic("Notificações do Android indisponíveis no momento.")
                            null
                        } else {
                            val parsed = OperationalNotificationParser.parse(current.packageName, userSerial, current.notification)
                            val matched = parsed?.identityHash == batch.identityHash && parsed.events == batch.events
                            if (!matched) snapshotMismatchSeen.set(true)
                            matched
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RemoteException) {
            trayUnreadableSeen.set(true)
            settings.diagnostic("Notificações do Android indisponíveis no momento.")
            null
        } catch (_: RuntimeException) {
            trayUnreadableSeen.set(true)
            settings.diagnostic("Notificações do Android indisponíveis no momento.")
            null
        }
        fun currentMatches(): Boolean = matchesLookup(lookupCurrentWithTray().first) == true
        fun hasNewerBatchWaiting(): Boolean = synchronized(dispatcherLock) { operationalDispatcher }
            ?.hasWaitingForConversation(batch.identityHash) == true
        fun hasSameConversationInTray(active: Array<StatusBarNotification>?): Boolean =
            active?.any { sbn ->
                sbn.packageName == "com.whatsapp.w4b" &&
                    sbn.user == Process.myUserHandle() &&
                    sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
                    try {
                        OperationalNotificationParser.parse(sbn.packageName, serial(sbn.user), sbn.notification)
                            ?.identityHash == batch.identityHash
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: RemoteException) {
                        false
                    } catch (_: RuntimeException) {
                        false
                    }
            } == true
        fun goneFromTray(): Boolean {
            val (lookup, active) = lookupCurrentWithTray()
            return matchesLookup(lookup) == false && !hasSameConversationInTray(active)
        }
        // O WhatsApp pode ter tirado a notificação só para pôr a seguinte: "sumiu" só vale se continuar assim 1 s depois.
        suspend fun stillGoneFromTray(): Boolean {
            delay(TRAY_UNREADABLE_RETRY_MS)
            return goneFromTray()
        }
        val (initialLookup, initialTray) = lookupCurrentWithTray()
        val initialMatched = matchesLookup(initialLookup)
        if (initialMatched != true) {
            // Bandeja ilegível por um instante (não "sumiu"): nada foi gravado ainda, relê em 1 s (o despachante limita as tentativas).
            // Na última tentativa o despachante descarta o pedido de nova leitura: segue o caminho normal, senão a fala do dono
            // nunca chega ao banco e confirmações já gravadas ficariam PENDING para sempre.
            if (trayUnreadableSeen.get() && work.trayAttempt < OperationalEventDispatcher.MAX_TRAY_RETRIES) {
                return RetryDirective(
                    clock() + TRAY_UNREADABLE_RETRY_MS,
                    trayRetry = true,
                    delayMs = TRAY_UNREADABLE_RETRY_MS,
                )
            }
            // Notificação dispensada ou trocada antes do robô chegar: não responde, mas a fala do dono nela precisa pausar a
            // conversa NO BANCO (a memória da fila some se o serviço for recriado).
            if (maintenanceChanged()) return null
            currentDispatcher?.setInFlightRedeliverable(work, true)
            recordOwnerSpeechOfStaleWork(work)
            // Notificação sumiu da bandeja ou ficou estruturalmente ilegível (ex.: >25 mensagens) sem outra parseável
            // da mesma conversa e sem lote mais novo na fila: encerra confirmação PENDING (também de lotes anteriores) e avisa o dono.
            val missingFromTray = initialMatched == false &&
                !hasSameConversationInTray(initialTray) &&
                !hasNewerBatchWaiting()
            // Num lote novo, relê em 1 s antes de cancelar: o WhatsApp pode ter tirado a notificação só para pôr a seguinte.
            if (missingFromTray && work.trayAttempt == 0 && work.attempt == 0 && settings.listenerConnected &&
                hasPendingConfirmationForConversation(batch.identityHash)
            ) {
                return RetryDirective(
                    clock() + TRAY_UNREADABLE_RETRY_MS,
                    trayRetry = true,
                    delayMs = TRAY_UNREADABLE_RETRY_MS,
                )
            }
            // Nas novas tentativas espera aqui mesmo: elas são contadas, e a última não ganha outra passada.
            val waitsReturn = missingFromTray && (work.trayAttempt > 0 || work.attempt > 0) && settings.listenerConnected &&
                hasPendingConfirmationForConversation(batch.identityHash)
            val stillUnavailable = waitsReturn && stillGoneFromTray()
            if (maintenanceChanged()) return null
            val newerWaiting = waitsReturn && hasNewerBatchWaiting()
            val notificationMissing = stillUnavailable && !newerWaiting
            if (trayUnreadableSeen.get() && work.trayAttempt < OperationalEventDispatcher.MAX_TRAY_RETRIES) {
                return RetryDirective(
                    clock() + TRAY_UNREADABLE_RETRY_MS,
                    trayRetry = true,
                    delayMs = TRAY_UNREADABLE_RETRY_MS,
                )
            }
            // Voltou a mesma notificação durante a espera: segue atendendo. Desistir aqui deixaria a confirmação parada.
            val cameBack = waitsReturn && !stillUnavailable && !newerWaiting && currentMatches()
            if (maintenanceChanged()) return null
            if (cameBack) {
                snapshotMismatchSeen.set(false)
                currentDispatcher?.setInFlightRedeliverable(work, false)
            } else {
                if ((trayUnreadableSeen.get() || notificationMissing) && !newerWaiting && settings.listenerConnected) {
                    // Chega aqui só com sumiço/ilegibilidade estrutural confirmados ou bandeja ilegível: `waitsReturn` encerra também confirmações de lotes anteriores.
                    cancelPendingConfirmationsOfStaleWork(work, allInConversation = waitsReturn)
                }
                if (trayUnreadableSeen.get() && !maintenanceChanged() && authorized(markListenerDisconnected)) {
                    scheduleTraySweep(work)
                }
                return null
            }
        }
        val bindings = ConversationBindings(db)
        val state = watchState()
        val blindAt = clock()
        val blindSnapshot = state.activeBlindWindowSnapshot(blindAt)
        val blindFrom = blindSnapshot.from
        val blindUntil = blindSnapshot.until
        val blindResumedAt = blindSnapshot.resumedAt
        val effectiveReceivedAt = resolveOperationalReceivedAt(db, batch.events, work.receivedAt)
        val persistedRetryEventKeys = if (blindSnapshot.isActive) {
            loadPendingBlindRetryEventKeys(db, batch.identityHash, batch.events)
        } else {
            emptySet()
        }
        var expectedBinding: ConversationBinding? = null
        var pacingElapsedMs = 0L
        val pacedRunner = ReplyPacing {
            val started = elapsedClock()
            replyPacing.beforeSend()
            val nowElapsed = elapsedClock()
            val waited = if (nowElapsed >= started) {
                (nowElapsed - started).coerceIn(0L, ReplyPacing.MAX_DELAY_MS + 1_000L)
            } else {
                0L
            }
            pacingElapsedMs = (pacingElapsedMs + waited).coerceAtMost(OperationalAndroidAdapter.MAX_PACING_EXTENSION_MS)
        }
        // Capturado fora de qualquer transação SQLite para não reexecutar limpeza/IPC se instance ainda for null.
        val activation = ActivationRuntime.get(this)
        val adapter = OperationalAndroidAdapter(
            applicationContext,
            batch,
            notificationKey,
            currentNotification = {
                trayUnreadableInSend.set(false)
                when (val lookup = lookupCurrentWithTray().first) {
                    is TrayNotificationLookup.Found -> lookup.notification
                    TrayNotificationLookup.Missing -> null
                    TrayNotificationLookup.Unreadable -> {
                        trayUnreadableInSend.set(true)
                        throw SecurityException("Notificações do Android indisponíveis no momento.")
                    }
                }
            },
            profileSerial = ::serial,
            authorized = { authorized(markListenerDisconnected) },
            deliver = { effect ->
                val activeOutboxSend = currentCoroutineContext()[OutboxSend]
                deliverOperationalReply(
                    bindings = bindings,
                    settings = settings,
                    expected = expectedBinding,
                    conversationId = batch.identityHash,
                    now = { clock() },
                    extraPermitted = {
                        if (!activation.view().automationAllowed) {
                            trayUnreadableInSend.set(false)
                            false
                        } else {
                            val matched = matchesLookup(lookupCurrentWithTray().first)
                            if (matched == null) {
                                trayUnreadableInSend.set(true)
                                activeOutboxSend?.trayUnreadable?.set(true)
                                false
                            } else {
                                trayUnreadableInSend.set(false)
                                matched
                            }
                        }
                    },
                    onListenerDisconnected = markListenerDisconnected,
                    effect = effect,
                )
            },
            now = { clock() },
            maxEventAgeMs = { OperationalAndroidAdapter.MAX_EVENT_AGE_MS + pacingElapsedMs },
            eventReceivedAt = effectiveReceivedAt,
            blindFrom = blindFrom,
            blindUntil = blindUntil,
            blindResumedAt = blindResumedAt,
            persistedRetryEventKeys = persistedRetryEventKeys,
            onTrayUnreadable = {
                trayUnreadableSeen.set(true)
                trayUnreadableInSend.set(true)
                settings.diagnostic("Notificações do Android indisponíveis no momento.")
            },
        )
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = adapter,
            enabled = { authorized(markListenerDisconnected) },
            enabledInTransaction = { authorizedInTransaction(activation, markListenerDisconnected) },
            now = { clock() },
            onDispatch = { expectedBinding = it },
            settings = settings,
            replyPacing = pacedRunner,
            snapshotCurrent = { currentMatches() },
            notificationDismissed = { goneFromTray() && stillGoneFromTray() && !hasNewerBatchWaiting() },
            resetBackoffOnEmpty = work.attempt == 0 && work.skewAttempt == 0 && work.trayAttempt == 0,
            onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(applicationContext, db, notice) },
            blindWindow = { at -> state.activeBlindWindow(at) },
            blindResumeAt = { at -> state.activeBlindResumeAt(at) },
            onBlindOverdue = { conversationId, displayName, windowFrom ->
                val notice = BlindWindowNotice(applicationContext, now = { clock() })
                waitWhileSecretStoreBusy { notice.entriesTemporarilyUnavailable() }
                notice.record(windowFrom, conversationId, displayName)
            },
        )
        // Inicializa licença e libera eventual pausa horária vencida FORA de qualquer transação SQLite.
        activation.initialize()
        settings.releaseExpiredHourlyLimitPauseIfNeeded()
        val result = processor.process(batch, effectiveReceivedAt, work.carriedOwnEvents, work.carriedOwnPrecedence)
        val unreadableInSend = trayUnreadableInSend.get() &&
            result is SendResult.Unavailable &&
            !MessagingSettings.isQuotaUnavailable(result)
        if (unreadableInSend &&
            work.trayAttempt < OperationalEventDispatcher.MAX_TRAY_RETRIES &&
            authorized(markListenerDisconnected)
        ) {
            return RetryDirective(
                clock() + TRAY_UNREADABLE_RETRY_MS,
                trayRetry = true,
                delayMs = TRAY_UNREADABLE_RETRY_MS,
            )
        }
        val directive = finalizeOperationalAttempt(
            result = result,
            work = work,
            settings = settings,
            canRetry = { !unreadableInSend && authorized(markListenerDisconnected) && (currentMatches() || trayUnreadableSeen.get()) },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, batch, processor.lastCarriedOutboxId) },
            futureSkewRetryAt = processor.futureSkewRetryAt,
            onFutureSkewExhausted = { processor.recordFutureSkewSilence(batch) },
            backoffRetryAt = processor.pendingBackoffRetryAt,
            maintenanceEpoch = epochBeforeProcess,
        )
        if (maintenanceChanged()) return null
        val skewBlocked = processor.futureSkewRetryAt != null
        val backoffBlocked = processor.pendingBackoffRetryAt != null
        if (result == SendResult.Sent && !trayUnreadableSeen.get()) {
            synchronized(sweepLock) {
                sweepBudgetsByConversation.remove(batch.identityHash)
                consecutiveGoodSweeps = 0
            }
        }
        val redeliverableOutcome = directive == null &&
            !skewBlocked &&
            !backoffBlocked &&
            isRedeliverableOperationalOutcome(
                result = result,
                snapshotMismatchSeen = snapshotMismatchSeen.get(),
                trayUnreadableSeen = trayUnreadableSeen.get(),
                unreadableInSend = unreadableInSend,
                listenerDisconnectedSeen = listenerDisconnectedSeen.get(),
            )
        // A espera terminou (ou a 1ª confirmação saiu), a bandeja falhou na leitura e restou resposta/confirmação PENDING:
        // tenta de novo enquanto houver tentativas; sem novas tentativas, encerra confirmações pendentes e avisa o dono.
        var cancelledOrphanConfirmations = false
        if (directive == null && !skewBlocked && trayUnreadableSeen.get()) {
            val canScheduleRetry = work.trayAttempt < OperationalEventDispatcher.MAX_TRAY_RETRIES && authorized(markListenerDisconnected)
            val needsRetry = result == null || (result == SendResult.Sent && hasPendingConfirmationForBatch(batch)) || unreadableInSend
            if (maintenanceChanged()) return null
            if (needsRetry && canScheduleRetry) {
                return RetryDirective(
                    clock() + TRAY_UNREADABLE_RETRY_MS,
                    trayRetry = true,
                    delayMs = TRAY_UNREADABLE_RETRY_MS,
                )
            }
            if (!canScheduleRetry && settings.listenerConnected && !listenerDisconnectedSeen.get()) {
                if (redeliverableOutcome) {
                    currentDispatcher?.setInFlightRedeliverable(work, true)
                }
                processor.cancelPendingConfirmationsOfStaleBatch(batch)
                cancelledOrphanConfirmations = true
                val stillNeedsLateSweep = result == null || (
                    result is SendResult.Unavailable &&
                        !MessagingSettings.isQuotaUnavailable(result) &&
                        findOperationalPendingRetryAt(
                            db,
                            batch,
                            processor.lastCarriedOutboxId,
                            allowZeroNextAttempt = unreadableInSend,
                        ) != null
                    )
                if (stillNeedsLateSweep && authorized(markListenerDisconnected) && !listenerDisconnectedSeen.get() && !maintenanceChanged()) {
                    scheduleTraySweep(work)
                }
            }
        }
        if (!cancelledOrphanConfirmations && redeliverableOutcome) {
            currentDispatcher?.setInFlightRedeliverable(work, true)
        }
        if (directive == null && result == null && listenerDisconnectedSeen.get() && !maintenanceChanged()) {
            recordOwnerSpeechOfStaleWork(work)
        }
        // Rede de segurança terminal: só cancela confirmação PENDING órfã do lote quando o desfecho é realmente
        // terminal (não em corrida de "Notificação atualizada/substituída" com conversa na bandeja ou batch novo na fila).
        if (!cancelledOrphanConfirmations &&
            directive == null &&
            !skewBlocked &&
            !backoffBlocked &&
            result is SendResult.Unavailable &&
            !MessagingSettings.isQuotaUnavailable(result) &&
            settings.listenerConnected &&
            !listenerDisconnectedSeen.get()
        ) {
            var newerBatchWaiting = hasNewerBatchWaiting()
            val isNotificationReplaced = result.reason == "Notificação atualizada" ||
                result.reason == "Notificação substituída"
            val isAuthorized = authorized(markListenerDisconnected)
            val attemptsExhausted = work.attempt >= OperationalEventDispatcher.MAX_RETRIES
            var chatGoneConfirmed = false
            val chatGone = if (!newerBatchWaiting) {
                val initiallyGone = goneFromTray()
                if (initiallyGone &&
                    isAuthorized &&
                    (!attemptsExhausted || isNotificationReplaced) &&
                    hasPendingConfirmationForConversation(batch.identityHash)
                ) {
                    val stillGone = stillGoneFromTray()
                    newerBatchWaiting = hasNewerBatchWaiting()
                    chatGoneConfirmed = stillGone
                    stillGone
                } else {
                    initiallyGone
                }
            } else {
                false
            }
            val trulyTerminal = !isAuthorized || attemptsExhausted || chatGone
            if (settings.listenerConnected &&
                !listenerDisconnectedSeen.get() &&
                !maintenanceChanged() &&
                !newerBatchWaiting &&
                !(isNotificationReplaced && !chatGone) &&
                trulyTerminal
            ) {
                processor.cancelPendingConfirmationsOfStaleBatch(batch, allInConversation = chatGoneConfirmed)
            }
        }
        if (!cancelledOrphanConfirmations &&
            directive == null &&
            !skewBlocked &&
            !backoffBlocked &&
            listenerDisconnectedSeen.get() &&
            !maintenanceChanged() &&
            isRedeliverableOperationalOutcome(
                result = result,
                snapshotMismatchSeen = snapshotMismatchSeen.get(),
                trayUnreadableSeen = trayUnreadableSeen.get(),
                unreadableInSend = unreadableInSend,
                listenerDisconnectedSeen = true,
            )
        ) {
            currentDispatcher?.setInFlightRedeliverable(work, true)
        }
        return directive
    }

    private suspend fun <T> withCpuAwake(
        timeoutMs: Long = WAKE_LOCK_TIMEOUT_MS,
        block: suspend () -> T,
    ): T {
        val wakeLock: PowerManager.WakeLock? = try {
            val powerManager: PowerManager? = getSystemService(PowerManager::class.java)
            val lock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            if (lock != null) {
                lock.setReferenceCounted(false)
                lock.acquire(timeoutMs)
            }
            lock
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RemoteException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        return try {
            block()
        } finally {
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld) wakeLock.release()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RemoteException) {
                    Log.w("BarberFlow", "não consegui soltar wake lock da resposta: ${error.javaClass.simpleName}")
                } catch (error: RuntimeException) {
                    Log.w("BarberFlow", "não consegui soltar wake lock da resposta: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun createOperationalDispatcher(): OperationalEventDispatcher = OperationalEventDispatcher(
        scope = scope,
        now = { clock() },
        onFatalError = {
            Log.e("BarberFlow", "Falha operacional; automação interrompida sem repetição de envio.")
            try {
                // Se a dona já tinha pausado, não há novidade para avisar. A pausa da hora conta como "rodando": o erro
                // fatal a troca por uma pausa que não volta sozinha, e o aviso quieto "volta às HH:mm" ficaria mentindo.
                val wasRunning = settings.pauseForSafety()
                settings.diagnostic("Automação pausada após falha. Confira a conversa antes de retomar.")
                if (wasRunning) {
                    RobotAlerts(applicationContext, now = { clock() })
                        .raise(RobotAlertKind.FALHAS) {
                            settings.alertStillApplies(RobotAlertKind.FALHAS)
                        }
                }
            } catch (_: RuntimeException) {
                fatalPauseFailed = true
                clearListenerConnectedIfCurrent()
                Log.e("BarberFlow", "Não foi possível persistir a pausa; serviço interrompido.")
            }
        },
        keepAwake = { timeoutMs, block -> withCpuAwake(timeoutMs, block) },
        cacheStore = cacheStoreProvider?.invoke() ?: FileDispatcherCacheStore.forContext(applicationContext),
        processAttempt = { work -> withCpuAwake { operationalAttemptHandler?.invoke(work) ?: processOperationalAttempt(work) } },
    )

    private fun ensureOperationalDispatcher(): OperationalEventDispatcher? = synchronized(dispatcherLock) {
        if (serviceDestroyed || fatalPauseFailed) return null
        val current = operationalDispatcher ?: return null
        if (!current.isClosed) return current
        if (!current.isFatalHandled || settings.pausedAsStored) return current
        createOperationalDispatcher().also { operationalDispatcher = it }
    }

    override fun onCreate() {
        super.onCreate()
        synchronized(dispatcherLock) {
            serviceDestroyed = false
            fatalPauseFailed = false
            pendingQueuePauseJob = null
            pendingLegacyQueuePauseJob = null
            operationalDispatcher = createOperationalDispatcher()
        }
        DataMaintenanceLock.addMaintenanceHook(maintenanceResetHook)
        scope.launch(Dispatchers.IO) {
            for (observation in observationUpdates) {
                try {
                    settings.recordNotificationObservation(observation)
                } catch (error: RuntimeException) {
                    Log.w("BarberFlow", "Observação de notificação não gravada: ${error.javaClass.simpleName}")
                }
            }
        }
        scope.launch {
            for ((message, notification) in events) {
                try {
                    val adapter = AndroidMessagingAdapter(applicationContext) { conversation ->
                        if (conversation == message.conversationId) notification else null
                    }
                    TestReplyProcessor(settings, adapter).process(message)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IllegalStateException) {
                    // Persistence failure: stop consuming before any additional external effect.
                    Log.e("BarberFlow", "Armazenamento de segurança indisponível; processamento interrompido.")
                    clearListenerConnectedIfCurrent()
                    events.close()
                    break
                }
            }
        }
    }

    private fun flushRestoredOwnNotIn(seenConversationIds: Set<String>) {
        if (serviceDestroyed || !settings.operationalEnabled) return
        val staleOwn = ensureOperationalDispatcher()?.takeRestoredOwnToFlush(seenConversationIds).orEmpty()
        if (staleOwn.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            for (work in staleOwn) {
                if (serviceDestroyed) break
                try {
                    recordOwnerSpeechOfStaleWork(work)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RuntimeException) {
                    Log.w("BarberFlow", "Fala do dono restaurada não gravada: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    override fun onListenerConnected() {
        cancelTraySweep()
        markListenerConnected()
        background(
            Runnable {
                try {
                    if (serviceDestroyed || !isCurrentConnectedInstance()) return@Runnable
                    val roboAindaPendente = try {
                        runBlocking {
                            reconciliarLimpezaPendenteCopiaBloqueandoRobo(applicationContext, db) { clock() }
                        }
                    } catch (cancelled: CancellationException) {
                        Log.w("BarberFlow", "Reconciliação da cópia cancelada no ouvinte: ${cancelled.javaClass.simpleName.ifBlank { "CancellationException" }}")
                        return@Runnable
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Runnable
                    } catch (error: Exception) {
                        Log.w("BarberFlow", "Não consegui reconciliar limpeza pendente da cópia: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                        false
                    }
                    if (roboAindaPendente) {
                        Log.w("BarberFlow", "Limpeza pendente do robô não concluída; ouvinte em espera.")
                        return@Runnable
                    }
                    try {
                        runBlocking { devolverRoboDeManutencaoInterrompida(applicationContext, db) }
                    } catch (cancelled: CancellationException) {
                        return@Runnable
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Runnable
                    } catch (error: Exception) {
                        Log.w("BarberFlow", "Não consegui conferir manutenção interrompida: ${error.javaClass.simpleName.ifBlank { "Exception" }}")
                    }
                    if (serviceDestroyed || !isCurrentConnectedInstance()) return@Runnable
                    try {
                        val state = watchState()
                        val heartbeat = recordListenerConnected(settings, state)
                        if (heartbeat.opened) {
                            val duration = state.lastBlindDurationMs
                            Log.i("BarberFlow", "Janela de cegueira aberta: $duration ms")
                            RobotDiary(applicationContext, now = { clock() }).recordOutage(from = heartbeat.at - duration, durationMs = duration)
                        }
                    } catch (error: RuntimeException) {
                        Log.w("BarberFlow", "Não consegui atualizar janela de cegueira: ${error.javaClass.simpleName}")
                    }
                    if (serviceDestroyed || !isCurrentConnectedInstance()) return@Runnable
                    robotIsBack()
                    val seenConversationIds = HashSet<String>()
                    val active = synchronized(trayOrderLock) {
                        if (serviceDestroyed || !isCurrentConnectedInstance()) return@Runnable
                        readActiveNotificationsOrNull()?.also { read ->
                            read.sortedBy { it.postTime }.forEach { sbn ->
                                handlePosted(sbn)?.let { seenConversationIds.add(it) }
                            }
                        }
                    }
                    if (active != null) {
                        flushRestoredOwnNotIn(seenConversationIds)
                        return@Runnable
                    }
                    // A bandeja falhou ou veio nula logo na reconexão: o que chegou com o robô fora ainda está lá. Relê após atrasos
                    // crescentes (uma notificação repetida é normal: a fila e o processador já descartam o que foi visto).
                    scheduleTraySweep()
                } catch (error: RuntimeException) {
                    Log.w("BarberFlow", "onListenerConnected: ${error.javaClass.simpleName.ifBlank { "RuntimeException" }}")
                }
            },
        )
    }
    override fun onListenerDisconnected() {
        // Mantém listenerConnected = false em memória sem .apply() duplicado; persistDisconnectedIfStillDown() grava em background com .commit().
        val cleared = clearListenerConnectedIfCurrent(persistLastKnown = false)
        cancelTraySweep()
        if (!cleared) return
        background(
            Runnable {
                try {
                    // Outra instância já pode ter conectado enquanto este callback aguardava na fila serial:
                    // não grava desconexão, não sobrescreve diagnostic e não pede rebind com o ouvinte vivo.
                    if (isLiveListenerConnected()) return@Runnable
                    persistDisconnectedIfStillDown()
                    recordAliveSignal(force = true)
                    RobotDiary(applicationContext, now = { clock() }).recordDisconnected()
                    settings.diagnostic(LISTENER_DISCONNECTED_DIAGNOSTIC)
                    // `null` = o sistema falhou ao responder: NÃO é "permissão tirada". Sem prova, não avisa e ainda pede para religar.
                    val hasPermission: Boolean? = try {
                        listenerAccessReader()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: RemoteException) {
                        null
                    } catch (_: RuntimeException) {
                        null
                    }
                    if (hasPermission == false) {
                        // O celular tirou a permissão de ler as mensagens: sem ela o Android não religa nada sozinho, então avisa já.
                        // Robô pausado pela dona ou nunca ligado: não há o que avisar. A pausa da hora volta sozinha: ali avisa.
                        try {
                            // Lê sem `operationalLock` nem liberação horária com `.commit()` na thread principal; lê o limite da hora
                            // antes de `pausedAsStored` para não perder uma expiração concorrente.
                            val hourlyPause = settings.pausedOnlyForHourlyLimitAsStored
                            if (settings.operationalEnabled && (!settings.pausedAsStored || hourlyPause)) {
                                RobotAlerts(applicationContext).raise(RobotAlertKind.PERMISSAO) {
                                    val hourlyNow = settings.pausedOnlyForHourlyLimitAsStored
                                    settings.operationalEnabled && (!settings.pausedAsStored || hourlyNow) && !settings.listenerConnected
                                }
                            }
                        } catch (error: RuntimeException) {
                            Log.w("BarberFlow", "Aviso de permissão não entregue: ${error.javaClass.simpleName}")
                        }
                    }
                    if (hasPermission != false && !isLiveListenerConnected()) {
                        val component = ComponentName(this, WhatsAppNotificationService::class.java)
                        try {
                            val customRebind = rebindRequester
                            if (customRebind != null) {
                                customRebind(component)
                            } else {
                                NotificationListenerService.requestRebind(component)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: RemoteException) {
                            Log.w("BarberFlow", "não consegui pedir religação do ouvinte: ${error.javaClass.simpleName}")
                        } catch (error: RuntimeException) {
                            Log.w("BarberFlow", "não consegui pedir religação do ouvinte: ${error.javaClass.simpleName}")
                        }
                    }
                } catch (error: RuntimeException) {
                    Log.w("BarberFlow", "onListenerDisconnected: ${error.javaClass.simpleName.ifBlank { "RuntimeException" }}")
                }
            },
        )
    }

    /**
     * O ouvinte voltou a ficar conectado: se o robô está ligado, o aviso de parada acabou; o vigia recomeça a contar
     * do zero; o modo "robô ligado" e o alarme do vigia são garantidos. Nada daqui pode derrubar a conexão.
     */
    private fun robotIsBack() {
        try {
            val watchState = RobotWatchState(applicationContext)
            watchState.disconnectedStrikes = 0
            deliverPendingAlert()
            RobotAlerts(applicationContext).clearIfRunning(settings, storedOnly = true)
            if (settings.operationalEnabled) {
                BlindWindowNotice(applicationContext, now = { clock() }).retryPending()
            }
            // Lê sem `operationalLock` nem liberação horária com `.commit()` na thread principal; lê o limite da hora
            // antes de `pausedAsStored` para não perder uma expiração concorrente.
            val hourlyPause = settings.pausedOnlyForHourlyLimitAsStored
            val keepAlive = watchState.keepAliveSnapshot()
            if (settings.operationalEnabled &&
                (!settings.pausedAsStored || hourlyPause) &&
                !keepAlive.stoppedForLicense &&
                !keepAlive.permanentFailure
            ) {
                KeepAlive.start(applicationContext)
            }
            RobotWatchdog.ensureArmed(applicationContext)
        } catch (error: RuntimeException) {
            Log.w("BarberFlow", "Não consegui atualizar o aviso do robô: ${error.javaClass.simpleName}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Instância já destruída recebendo notificação atrasada do Android (o Handler do sistema não é limpo no
        // onDestroy): não grava sinal de vida nem pausa o robô; a instância nova relê a bandeja em onListenerConnected.
        if (serviceDestroyed || sbn == null) return
        background(
            Runnable {
                try {
                    if (serviceDestroyed) return@Runnable
                    // Grava firstSeenAt/ownMemory antes do sinal de vida para fechar a janela de SIGKILL com lastAliveAt avançado.
                    synchronized(trayOrderLock) { handlePosted(sbn) }
                    if (!serviceDestroyed && (activeInstance == null || isLiveListenerConnected())) {
                        recordAliveSignal()
                    }
                    // Uma pausa da hora que terminou sozinha avisa o fim aqui (a trava só grava; quem fala com o sistema é fora dela).
                    deliverPendingAlert()
                } catch (error: RuntimeException) {
                    Log.w("BarberFlow", "onNotificationPosted: ${error.javaClass.simpleName.ifBlank { "RuntimeException" }}")
                }
            },
        )
    }

    private fun handlePosted(
        sbn: StatusBarNotification?,
        skipExhaustedSweepSnapshot: Boolean = false,
    ): String? {
        if (serviceDestroyed) return null
        val value = sbn ?: return null
        if (value.packageName != "com.whatsapp.w4b") return null
        if (value.user != Process.myUserHandle()) return null
        if (settings.operationalEnabled) {
            if (value.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
            if (!isAndroidSupportedForRobot()) {
                if (!settings.pausedAsStored) {
                    settings.diagnostic(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
                }
                return null
            }
            val outcome = try {
                OperationalNotificationParser.parseOutcome(value.packageName, serial(value.user), value.notification)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RemoteException) {
                OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
            } catch (_: RuntimeException) {
                OperationalParseOutcome.Rejected(unsafeIndividualStyle = false)
            }
            val batch = when (outcome) {
                is OperationalParseOutcome.Parsed -> outcome.batch
                is OperationalParseOutcome.Rejected -> {
                    if (outcome.unsafeIndividualStyle && !settings.pausedAsStored) {
                        settings.diagnostic("Notificação sem metadados seguros; nenhum agendamento processado.")
                    }
                    return null
                }
            }
            if (skipExhaustedSweepSnapshot &&
                isExhaustedSweepSnapshot(batch.identityHash, traySweepSnapshot(value.key, batch))
            ) {
                return batch.identityHash
            }
            val dispatcher = ensureOperationalDispatcher()
            if (dispatcher == null || !dispatcher.enqueue(batch, value.key)) {
                // Destruído no meio do caminho ou thread interrompida aguardando flush de encerramento:
                // teardown/interrupção normal, não é fila cheia nem falha que justifique pausar a automação.
                if (serviceDestroyed || Thread.currentThread().isInterrupted) return null
                if (dispatcher == null || dispatcher.isClosed) {
                    // Se o dispatcher está fechado e o robô já está pausado (manual ou erro fatal), não agenda pausa
                    // assíncrona atrasada que poderia repausar o robô logo após a dona religá-lo.
                    val hourly = settings.pausedOnlyForHourlyLimitAsStored
                    if (dispatcher == null || !settings.pausedAsStored || hourly) {
                        scheduleQueuePause(dispatcher)
                    }
                } else {
                    settings.diagnostic("Fila operacional momentaneamente cheia; novas mensagens serão reavaliadas.")
                }
                return null
            }
            return batch.identityHash
        }
        val outcome = try {
            NotificationParser.parseOutcome(value.packageName, value.key, value.notification, value.postTime)
        } catch (_: RuntimeException) {
            settings.diagnostic("Notificação inválida; conteúdo ignorado.")
            LegacyParseOutcome.Corrupted
        }
        val parsed = (outcome as? LegacyParseOutcome.Parsed)?.message
        if (value.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0) {
            val observation = if (outcome === LegacyParseOutcome.Corrupted) {
                NotificationParser.INCOMPATIBLE_OBSERVATION
            } else {
                NotificationParser.observation(value.notification, parsed)
            }
            observationUpdates.trySend(observation)
        }
        if (parsed == null) return null
        if (events.trySend(parsed to value.notification).isFailure) {
            if (serviceDestroyed) return null
            // Nunca pega operationalLock nem grava pausa com .commit() na Main Thread.
            val hourly = settings.pausedOnlyForHourlyLimitAsStored
            if (!settings.pausedAsStored || hourly) {
                scheduleLegacyQueuePause()
            }
        }
        return null
    }

    /** `adb shell dumpsys activity service com.salaoemdia.app/com.barberflow.app.messaging.WhatsAppNotificationService`: o diário do robô. */
    override fun dump(fd: java.io.FileDescriptor?, writer: java.io.PrintWriter?, args: Array<out String>?) {
        val out = writer ?: return
        try {
            out.println("Diário do robô (versão ${BuildConfig.VERSION_NAME}, distribuição ${if (BuildConfig.PLAY_DISTRIBUTION) "play" else "apk"})")
            val zone = if (
                DataMaintenanceLock.isMaintenanceActive ||
                BancoDanificado.observar(applicationContext).value != null
            ) {
                DEFAULT_STORE_ZONE
            } else {
                try {
                    runBlocking { resolveStoreTimeZone(db) }
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    DEFAULT_STORE_ZONE
                } catch (_: Exception) {
                    DEFAULT_STORE_ZONE
                }
            }
            RobotDiary(applicationContext).report(watchState(), zone = zone).forEach(out::println)
        } catch (_: RuntimeException) {
            out.println("Diário indisponível")
        }
    }

    /** Costura de teste: expõe [dump] protegido para os testes unitários. */
    internal fun dumpForTest(
        fd: java.io.FileDescriptor?,
        writer: java.io.PrintWriter?,
        args: Array<out String>?,
    ) = dump(fd, writer, args)

    override fun onDestroy() {
        // Stop the worker first: it must never see "listener disconnected" while it still drains the queue.
        DataMaintenanceLock.removeMaintenanceHook(maintenanceResetHook)
        // Marca destruído ANTES de fechar a fila de eventos: uma notificação no meio do teardown não pode achar a fila
        // fechada e pausar o robô.
        val dispatcher = synchronized(dispatcherLock) {
            serviceDestroyed = true
            operationalDispatcher
        }
        cancelTraySweep()
        events.close()
        observationUpdates.close()
        dispatcher?.close()
        scope.cancel()
        if (clearListenerConnectedIfCurrent(persistLastKnown = false)) {
            // Exceção consciente na Main thread: commit() único sob activeInstanceLock -> LAST_CONNECTED_LOCK evita falso "parou sem avisar" após SIGKILL pós-onDestroy().
            persistDisconnectedIfStillDown()
        }
        super.onDestroy()
    }

    companion object {
        private const val WAKE_LOCK_TAG = "SalaoEmDia:resposta"
        private const val WAKE_LOCK_TIMEOUT_MS = 30_000L
        private const val TRAY_UNREADABLE_RETRY_MS = 1_000L
        private const val SWEEP_AWAKE_LIMIT_MS = 30_000L
        private const val SWEEP_BACKOFF_MEMORY_MS = 10 * 60_000L
        internal const val MAX_SWEEP_BUDGET_CONVERSATIONS = 256
        internal const val MAX_GLOBAL_CONSECUTIVE_SWEEPS = 8
        /** Atrasos crescentes (1 s, 3 s, 10 s, 30 s e 2 min) para reler activeNotifications na reconexão ou após esgotar tentativas. */
        internal val RECONNECT_SWEEP_RETRY_DELAYS_MS = listOf(1_000L, 3_000L, 10_000L, 30_000L, 120_000L)
        private val activeInstanceLock = Any()
        @Volatile internal var activeInstance: WhatsAppNotificationService? = null

        private val listenerWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "whatsapp-listener").apply { isDaemon = true }
        }

        /** Costura de teste: executa callbacks do ouvinte na hora. Por padrão, thread serial própria (sem travar a Main thread). */
        @Volatile internal var background: (Runnable) -> Unit = { task -> listenerWorker.execute(task) }

        /** Verdadeiro só quando há uma instância viva e conectada do ouvinte NESTE processo (marca em memória). */
        internal fun isLiveListenerConnected(): Boolean = synchronized(activeInstanceLock) {
            val current = activeInstance
            current != null && !current.serviceDestroyed
        }
    }
}
