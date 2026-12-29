package com.barberflow.app.messaging

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.118m: efeitos pós-commit sob [NonCancellable] em
 * [OperationalMessageProcessor] (cancelamento pós-commit, isolamento entre avisos e
 * entrega de todos os avisos mesmo com cancelamento no primeiro).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OmpPostCommitCancel05118Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val chat = "wa:" + "a".repeat(64)
    private val chat2 = "wa:" + "b".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val afterCancelOutboxCommitOnce = AtomicReference<(() -> Unit)?>(null)
    private val onClientQueryOnce = AtomicReference<(() -> Unit)?>(null)

    private lateinit var db: AppDatabase
    private lateinit var settings: MessagingSettings

    private fun Throwable.causeChainContains(target: Throwable): Boolean =
        generateSequence(this) { it.cause }.any { it === target }

    private fun openHookedDatabase(): AppDatabase {
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            wrapHelper(delegateFactory.create(config))
        }
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(factory)
            .build()
            .also { it.openHelper.writableDatabase }
    }

    private fun wrapHelper(delegate: SupportSQLiteOpenHelper): SupportSQLiteOpenHelper {
        val lock = Any()
        var cachedRaw: SupportSQLiteDatabase? = null
        var cachedWrapped: SupportSQLiteDatabase? = null
        fun wrapped(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (cachedRaw === raw && cachedWrapped != null) {
                cachedWrapped!!
            } else {
                val created = wrapDatabase(raw)
                cachedRaw = raw
                cachedWrapped = created
                created
            }
        }
        return Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getWritableDatabase" -> wrapped(delegate.writableDatabase)
                "getReadableDatabase" -> wrapped(delegate.readableDatabase)
                "toString" -> "OmpPostCommit05118OpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase {
        val txSuccessStack = ThreadLocal.withInitial { ArrayDeque<Boolean>() }
        val txHadCancelOutbox = ThreadLocal.withInitial { false }
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "query" -> {
                    val sql = when (val first = args?.firstOrNull()) {
                        is SupportSQLiteQuery -> first.sql
                        is String -> first
                        else -> ""
                    }
                    if (sql.contains("FROM clients", ignoreCase = true)) {
                        onClientQueryOnce.getAndSet(null)?.invoke()
                    }
                    invokeTarget(delegate, method, args)
                }
                "compileStatement" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    val stmt = invokeTarget(delegate, method, args) as SupportSQLiteStatement
                    if (sql.contains("UPDATE outbox SET state='CANCELLED'", ignoreCase = true)) {
                        wrapCancelOutboxStatement(stmt, txHadCancelOutbox)
                    } else {
                        stmt
                    }
                }
                "beginTransaction",
                "beginTransactionWithListener",
                "beginTransactionNonExclusive",
                "beginTransactionWithListenerNonExclusive",
                -> {
                    val result = invokeTarget(delegate, method, args)
                    val stack = txSuccessStack.get()!!
                    if (stack.isEmpty()) txHadCancelOutbox.set(false)
                    stack.push(false)
                    result
                }
                "setTransactionSuccessful" -> {
                    val stack = txSuccessStack.get()!!
                    if (stack.isNotEmpty()) {
                        stack.pop()
                        stack.push(true)
                    }
                    delegate.setTransactionSuccessful()
                    null
                }
                "endTransaction" -> {
                    val stack = txSuccessStack.get()!!
                    val wasSuccessful = if (stack.isNotEmpty()) stack.pop() else false
                    val isOutermost = stack.isEmpty()
                    val hadCancelOutbox = if (isOutermost) {
                        val value = txHadCancelOutbox.get() == true
                        txHadCancelOutbox.set(false)
                        value
                    } else {
                        false
                    }
                    delegate.endTransaction()
                    if (isOutermost && wasSuccessful && hadCancelOutbox) {
                        afterCancelOutboxCommitOnce.getAndSet(null)?.invoke()
                    }
                    null
                }
                "toString" -> "OmpPostCommit05118Database"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase
    }

    private fun wrapCancelOutboxStatement(
        delegate: SupportSQLiteStatement,
        txFlag: ThreadLocal<Boolean>,
    ): SupportSQLiteStatement =
        Proxy.newProxyInstance(
            SupportSQLiteStatement::class.java.classLoader,
            arrayOf(SupportSQLiteStatement::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "executeUpdateDelete" -> {
                    txFlag.set(true)
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "OmpPostCommit05118CancelOutboxStatement"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteStatement

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    private suspend fun seedStaleLoopHumanChat(outboxId: String, aptId: String) {
        val slotStart = clock + 24 * 60 * 60_000L
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity("client", "Cliente", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Cliente",
                clientId = "client",
                paused = false,
                lastSeenAt = clock - 10_000L,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = clock - 10_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = "client",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = clock - 10_000L,
                bookingKey = "bk-$aptId",
            ),
        )
        dao.insertAppointment(
            AppointmentEntity(
                id = aptId,
                clientId = "client",
                professionalId = "barber",
                serviceId = "cut",
                startsAtEpochMs = slotStart,
                endsAtEpochMs = slotStart + 30 * 60_000L,
                status = "CONFIRMED",
            ),
        )
        dao.enqueue(
            OutboxEntity(outboxId, chat, "Horário confirmado", "confirm:$outboxId|a:$aptId"),
        )
    }

    private suspend fun seedLabelBlockChat(outboxId: String) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity("c1", "Ana Silva", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Ana Silva",
                clientId = "c1",
                paused = false,
                lastSeenAt = clock - 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = "c1",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = clock - 1_000L,
                bookingKey = "bk-$outboxId",
            ),
        )
        dao.enqueue(
            OutboxEntity(outboxId, chat, "Confirmado", "confirm:$outboxId|a:apt-$outboxId"),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = preBlockId("contato-marcelo"),
                displayLabel = "Marcelo",
                clientId = null,
                paused = true,
                lastSeenAt = 0L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
    }

    @Before
    fun setUp() {
        afterCancelOutboxCommitOnce.set(null)
        onClientQueryOnce.set(null)
        settings = MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db = openHookedDatabase()
    }

    @After
    fun tearDown() {
        afterCancelOutboxCommitOnce.set(null)
        onClientQueryOnce.set(null)
        settings.setListenerConnected(false)
        settings.clearLocalData()
        db.close()
    }

    @Test(timeout = 30_000)
    fun `pauseForOwnerSpeechOfStaleBatch grava aviso antes de LeftWaiting e relanca root`() =
        runBlocking {
            val outboxId = "reply:stale-own-1"
            seedStaleLoopHumanChat(outboxId, "apt-stale-own-1")
            val root = CancellationException("stale own post-commit cancel")
            val delivered = mutableListOf<OwnerNotice>()
            var warningRecordedBeforeNotice = false
            var noticeWasNonCancellable = false
            lateinit var job: Job
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { clock },
                settings = settings,
                onOwnerNotice = { notice ->
                    yield()
                    noticeWasNonCancellable = job.isCancelled && currentCoroutineContext().isActive
                    warningRecordedBeforeNotice = settings.isConfirmationWarningRecorded(outboxId)
                    delivered += notice
                },
            )
            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent("ev-own-1", "Oi, já vi", clock, own = true)),
            )
            val caught = AtomicReference<Throwable?>(null)
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    processor.recordOwnerSpeechOfStaleBatch(batch)
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            afterCancelOutboxCommitOnce.set { job.cancel(root) }
            job.start()
            job.join()

            assertNull("hook pos-commit deve ter disparado", afterCancelOutboxCommitOnce.get())
            assertTrue(job.isCancelled)
            val thrown = requireNotNull(caught.get())
            assertTrue(thrown is CancellationException)
            assertTrue(thrown.causeChainContains(root))
            assertTrue(noticeWasNonCancellable)
            assertTrue(warningRecordedBeforeNotice)
            assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
            assertTrue(requireNotNull(db.dao().messagingBinding(chat)).paused)
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(settings.isConfirmationWarningRecorded(outboxId))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
        }

    @Test(timeout = 30_000)
    fun `pauseForOwnerSpeechOfStaleBatch isola erro no aviso e ainda entrega LeftWaiting`() =
        runBlocking {
            val outboxId = "reply:stale-own-err"
            seedStaleLoopHumanChat(outboxId, "apt-stale-own-err")
            val root = CancellationException("stale own err post-commit cancel")
            val delivered = mutableListOf<OwnerNotice>()
            var noticeWasNonCancellable = false
            lateinit var job: Job
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { clock },
                settings = settings,
                onOwnerNotice = { notice ->
                    yield()
                    noticeWasNonCancellable = job.isCancelled && currentCoroutineContext().isActive
                    delivered += notice
                },
            )
            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent("ev-own-err", "Oi, já vi", clock, own = true)),
            )
            val caught = AtomicReference<Throwable?>(null)
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    processor.recordOwnerSpeechOfStaleBatch(batch)
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            afterCancelOutboxCommitOnce.set {
                onClientQueryOnce.set { throw SQLiteException("client read boom") }
                job.cancel(root)
            }
            job.start()
            job.join()

            assertNull(afterCancelOutboxCommitOnce.get())
            assertNull(onClientQueryOnce.get())
            assertTrue(job.isCancelled)
            val thrown = requireNotNull(caught.get())
            assertTrue(thrown is CancellationException)
            assertTrue(thrown.causeChainContains(root))
            assertEquals(1, root.suppressed.size)
            assertTrue(root.suppressed[0] is SQLiteException)
            assertTrue(noticeWasNonCancellable)
            assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
        }

    @Test(timeout = 30_000)
    fun `cancelPendingConfirmationsOfStaleBatch grava aviso pos-commit e relanca root`() =
        runBlocking {
            val eventId = "ev-stale-cancel-1"
            val outboxId = "reply:$eventId"
            val slotStart = clock + 24 * 60 * 60_000L
            db.dao().saveClient(ClientEntity("client", "Cliente", ""))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chat,
                    displayLabel = "Cliente",
                    clientId = "client",
                    paused = false,
                    lastSeenAt = clock - 1_000L,
                ),
            )
            db.dao().insertAppointment(
                AppointmentEntity(
                    id = "apt-stale-c1",
                    clientId = "client",
                    professionalId = "barber",
                    serviceId = "cut",
                    startsAtEpochMs = slotStart,
                    endsAtEpochMs = slotStart + 30 * 60_000L,
                    status = "CONFIRMED",
                ),
            )
            db.dao().enqueue(
                OutboxEntity(outboxId, chat, "Confirmado", "confirm:$eventId|a:apt-stale-c1"),
            )
            val root = CancellationException("stale cancel post-commit")
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { clock },
                settings = settings,
            )
            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent(eventId, "1", clock, own = false)),
            )
            val caught = AtomicReference<Throwable?>(null)
            lateinit var job: Job
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    processor.cancelPendingConfirmationsOfStaleBatch(batch)
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            afterCancelOutboxCommitOnce.set { job.cancel(root) }
            job.start()
            job.join()

            assertNull("hook pos-commit deve ter disparado", afterCancelOutboxCommitOnce.get())
            assertTrue(job.isCancelled)
            val thrown = requireNotNull(caught.get())
            assertTrue(thrown is CancellationException)
            assertTrue(thrown.causeChainContains(root))
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(settings.isConfirmationWarningRecorded(outboxId))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
        }

    @Test(timeout = 30_000)
    fun `deliverOwnerNotices entrega segundo aviso quando primeiro lanca CancellationException`() =
        runBlocking {
            val cancel1 = CancellationException("first notice cancel")
            val cancel2 = CancellationException("second notice cancel")
            val delivered = mutableListOf<OwnerNotice>()
            val observedLeftWaiting = mutableListOf(chat, chat2)
            var secondNotice = false
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { clock },
                settings = settings,
                onOwnerNotice = { notice ->
                    delivered += notice
                    if (!secondNotice) {
                        secondNotice = true
                        throw cancel1
                    }
                    throw cancel2
                },
            )
            val caught = AtomicReference<Throwable?>(null)
            runCatching {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {},
                    observedLeftWaiting = observedLeftWaiting,
                    labelBlockedClientId = { null },
                    labelBlockedConfirmations = { emptyList() },
                )
            }.onFailure { caught.set(it) }

            assertEquals(
                listOf(
                    OwnerNotice.LeftWaiting(chat, resetThrottle = true),
                    OwnerNotice.LeftWaiting(chat2, resetThrottle = true),
                ),
                delivered,
            )
            assertTrue(observedLeftWaiting.isEmpty())
            val thrown = requireNotNull(caught.get())
            assertSame(cancel1, thrown)
            assertEquals(1, cancel1.suppressed.size)
            assertSame(cancel2, cancel1.suppressed[0])
        }

    @Test(timeout = 30_000)
    fun `runObserve sem cancelamento em observe entrega LeftWaiting se warnBlock cancelar`() =
        runBlocking {
            seedLabelBlockChat("reply:obs-warn-cancel")
            val observedLeftWaiting = mutableListOf<String>()
            var labelBlockedClientId: String? = null
            var labelBlockedConfirmations: List<OutboxEntity> = emptyList()
            val bindings = ConversationBindings(
                db,
                onLeftWaiting = { observedLeftWaiting += it },
                onLabelBlockedConfirmations = { clientId, confirmations ->
                    labelBlockedClientId = clientId
                    labelBlockedConfirmations = confirmations
                },
            )
            val cancelCause = CancellationException("cancelled inside warnBlock")
            val delivered = mutableListOf<OwnerNotice>()
            var noticeWasNonCancellable = false
            lateinit var job: Job
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { clock },
                settings = settings,
                onOwnerNotice = { notice ->
                    yield()
                    noticeWasNonCancellable = job.isCancelled && currentCoroutineContext().isActive
                    delivered += notice
                },
            )
            val caught = AtomicReference<Throwable?>(null)
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    processor.runObserveWithLabelBlockDelivery(
                        observe = {
                            bindings.observe(chat, "Marcelo", clock)
                            onClientQueryOnce.set {
                                job.cancel(cancelCause)
                                throw cancelCause
                            }
                        },
                        observedLeftWaiting = observedLeftWaiting,
                        labelBlockedClientId = { labelBlockedClientId },
                        labelBlockedConfirmations = { labelBlockedConfirmations },
                    )
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            job.start()
            job.join()

            assertNull("warnBlock deve ter disparado query em clients", onClientQueryOnce.get())
            assertTrue(job.isCancelled)
            val thrown = requireNotNull(caught.get())
            assertTrue(thrown is CancellationException)
            assertTrue(thrown.causeChainContains(cancelCause))
            assertTrue(noticeWasNonCancellable)
            assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
            assertTrue(observedLeftWaiting.isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertTrue(requireNotNull(db.dao().messagingBinding(chat)).blocked)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:obs-warn-cancel")?.state)
        }

    @Test(timeout = 30_000)
    fun `continueAfterObserveCheck grava aviso antes de LeftWaiting e relanca root pos-commit`() =
        runBlocking {
            val outboxId = "reply:auto-resume-1"
            val slotStart = clock + 24 * 60 * 60_000L
            db.dao().saveSettings(BotSettingsEntity(paused = true))
            db.dao().saveClient(ClientEntity("client", "Cliente", ""))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chat,
                    displayLabel = "Cliente",
                    clientId = "client",
                    paused = true,
                    lastSeenAt = clock - 70 * 60_000L,
                    pausedAt = clock - 70 * 60_000L,
                ),
            )
            db.dao().insertAppointment(
                AppointmentEntity(
                    id = "apt-auto-1",
                    clientId = "client",
                    professionalId = "barber",
                    serviceId = "cut",
                    startsAtEpochMs = slotStart,
                    endsAtEpochMs = slotStart + 30 * 60_000L,
                    status = "CONFIRMED",
                ),
            )
            db.dao().enqueue(
                OutboxEntity(outboxId, chat, "Confirmado", "confirm:$outboxId|a:apt-auto-1"),
            )
            val root = CancellationException("continue post-commit cancel")
            val delivered = mutableListOf<OwnerNotice>()
            var warningRecordedBeforeNotice = false
            var noticeWasNonCancellable = false
            lateinit var job: Job
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { clock },
                settings = settings,
                onOwnerNotice = { notice ->
                    yield()
                    noticeWasNonCancellable = job.isCancelled && currentCoroutineContext().isActive
                    warningRecordedBeforeNotice = settings.isConfirmationWarningRecorded(outboxId)
                    delivered += notice
                },
            )
            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent("ev-auto-1", "oi", clock, own = false)),
            )
            val caught = AtomicReference<Throwable?>(null)
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    processor.process(batch)
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            afterCancelOutboxCommitOnce.set { job.cancel(root) }
            job.start()
            job.join()

            assertNull("hook pos-commit deve ter disparado", afterCancelOutboxCommitOnce.get())
            assertTrue(job.isCancelled)
            val thrown = requireNotNull(caught.get())
            assertTrue(thrown is CancellationException)
            assertTrue(thrown.causeChainContains(root))
            assertTrue(noticeWasNonCancellable)
            assertTrue(warningRecordedBeforeNotice)
            assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(settings.isConfirmationWarningRecorded(outboxId))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        }
}
