package com.barberflow.app.messaging

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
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

/** Regressoes do lote 0.5.100: cancelamento pos-observe em OMP e unclaim no OutboxDispatcher. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OmpOutboxCancel05100Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val failClientLookupOnce = AtomicBoolean(false)

    private lateinit var db: AppDatabase
    private lateinit var settings: MessagingSettings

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
                "toString" -> "OmpCancelHookedOpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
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
                    if (sql.contains("FROM clients", ignoreCase = true) &&
                        failClientLookupOnce.compareAndSet(true, false)
                    ) {
                        throw SQLiteException("client read boom")
                    }
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "OmpCancelHookedDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    private suspend fun seedLabelBlockChat(
        outboxId: String,
        clientId: String = "c1",
        clientName: String = "Ana Silva",
        blockedLabel: String = "Marcelo",
        withPendingConfirmation: Boolean = true,
    ) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = clientName,
                clientId = clientId,
                paused = false,
                lastSeenAt = clock - 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = clientId,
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
        if (withPendingConfirmation) {
            dao.enqueue(OutboxEntity(outboxId, chat, "Confirmado", "confirm:$outboxId|a:apt-$outboxId"))
        }
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = preBlockId("contato-marcelo"),
                displayLabel = blockedLabel,
                clientId = null,
                paused = true,
                lastSeenAt = 0L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
    }

    private suspend fun seedHumanGroup(
        chatId: String,
        noticeId: String = "reply:n",
        partnerId: String = "reply:c",
        noticeBody: String = "Ja avisei a equipe.",
        partnerBody: String = "Horario confirmado!",
    ) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity("c-outbox", "Ana", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Ana",
                clientId = "c-outbox",
                paused = false,
                lastSeenAt = 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatId,
                clientId = "c-outbox",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1_000L,
                bookingKey = "bk-$chatId",
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = noticeId,
                conversationId = chatId,
                body = noticeBody,
                deduplicationKey = HumanWaiting.handoffKey(chatId, 1_000L, "ev-n"),
                state = "PENDING",
                attempts = 0,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = partnerId,
                conversationId = chatId,
                body = partnerBody,
                deduplicationKey = "confirm:omp-cancel-1",
                state = "PENDING",
                attempts = 0,
            ),
        )
    }

    private fun installFailUnclaimTrigger() {
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_unclaim BEFORE UPDATE OF state ON outbox " +
                "WHEN OLD.state = 'UNCERTAIN' AND NEW.state = 'PENDING' " +
                "BEGIN SELECT RAISE(ABORT, 'unclaim boom'); END",
        )
    }

    private fun recordingAdapter(
        onSend: suspend (String, String) -> SendResult = { _, _ -> SendResult.Sent },
    ): Pair<MessagingAdapter, MutableList<Pair<String, String>>> {
        val calls = mutableListOf<Pair<String, String>>()
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                calls += conversationId to body
                return onSend(conversationId, body)
            }
        }
        return adapter to calls
    }

    @Before
    fun setUp() {
        failClientLookupOnce.set(false)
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
        failClientLookupOnce.set(false)
        settings.setListenerConnected(false)
        settings.clearLocalData()
        db.close()
    }

    @Test(timeout = 30_000)
    fun `observe cancel delivers warning and LeftWaiting under NonCancellable`() = runBlocking {
        seedLabelBlockChat("reply:obs-c1")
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
        val delivered = mutableListOf<OwnerNotice>()
        var noticeWasNonCancellable = false
        var noticeWasActive = false
        val cancelCause = CancellationException("cancelled after observe commit")
        val caught = AtomicReference<Throwable?>(null)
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
                noticeWasActive = currentCoroutineContext().isActive
                delivered += notice
            },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        bindings.observe(chat, "Marcelo", clock)
                        job.cancel()
                        throw cancelCause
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

        assertTrue(job.isCancelled)
        assertSame(cancelCause, caught.get())
        assertTrue(cancelCause.suppressed.isEmpty())
        assertTrue(noticeWasNonCancellable)
        assertTrue(noticeWasActive)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
        assertTrue(observedLeftWaiting.isEmpty())
        assertTrue(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:obs-c1")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:obs-c1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        val warning = settings.dismissedConfirmationWarnings.single().message
        assertTrue(warning.contains("Ana Silva"))
        assertTrue(warning.contains("já foi gravada na agenda, mas não foi enviada"))
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
    }

    @Test(timeout = 30_000)
    fun `observe cancel skips warned confirmation and deduplicates ids`() = runBlocking {
        seedLabelBlockChat("reply:obs-old")
        assertTrue(settings.recordUnsentConfirmationWarningIfNew("Ana Silva", listOf("reply:obs-old"), clock - 10_000L))
        val rowOld = requireNotNull(db.dao().outboxMessage("reply:obs-old"))
        val rowNew = OutboxEntity("reply:obs-new", chat, "Confirmado", "confirm:obs-new|a:apt-new", state = "CANCELLED")
        val observedLeftWaiting = mutableListOf(chat)
        val delivered = mutableListOf<OwnerNotice>()
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = { delivered += it },
        )
        val cancelOldCause = CancellationException("cancelled with warned id only")
        val caughtOld = AtomicReference<Throwable?>(null)
        lateinit var jobOld: Job
        jobOld = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        jobOld.cancel()
                        throw cancelOldCause
                    },
                    observedLeftWaiting = mutableListOf(),
                    labelBlockedClientId = { "c1" },
                    labelBlockedConfirmations = { listOf(rowOld) },
                )
            } catch (error: Throwable) {
                caughtOld.set(error)
                throw error
            }
        }
        jobOld.start()
        jobOld.join()

        assertSame(cancelOldCause, caughtOld.get())
        assertTrue(cancelOldCause.suppressed.isEmpty())
        assertEquals(clock - 10_000L, settings.dismissedConfirmationWarnings.single().recordedAt)

        val cancelCause = CancellationException("cancelled with dup ids")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        job.cancel()
                        throw cancelCause
                    },
                    observedLeftWaiting = observedLeftWaiting,
                    labelBlockedClientId = { "c1" },
                    labelBlockedConfirmations = { listOf(rowOld, rowNew, rowNew) },
                )
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertSame(cancelCause, caught.get())
        assertTrue(cancelCause.suppressed.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:obs-old"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:obs-new"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertEquals(clock, settings.dismissedConfirmationWarnings.single().recordedAt)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
        assertTrue(observedLeftWaiting.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `observe cancel attaches warning error and still delivers LeftWaiting`() = runBlocking {
        seedLabelBlockChat("reply:obs-err")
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
        val delivered = mutableListOf<OwnerNotice>()
        var noticeWasNonCancellable = false
        val cancelCause = CancellationException("cancelled with warning error")
        val caught = AtomicReference<Throwable?>(null)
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
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        bindings.observe(chat, "Marcelo", clock)
                        failClientLookupOnce.set(true)
                        job.cancel()
                        throw cancelCause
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

        assertSame(cancelCause, caught.get())
        assertEquals(1, cancelCause.suppressed.size)
        assertTrue(cancelCause.suppressed[0] is SQLiteException)
        assertTrue(cancelCause.suppressed[0].message?.contains("client read boom") == true)
        assertTrue(noticeWasNonCancellable)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
        assertTrue(observedLeftWaiting.isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `observe cancel suppresses secondary notice cancel`() = runBlocking {
        seedLabelBlockChat("reply:obs-sec")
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
        val secondary = CancellationException("notice boom")
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = { throw secondary },
        )
        val cancelCause = CancellationException("primary observe cancel")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        bindings.observe(chat, "Marcelo", clock)
                        job.cancel()
                        throw cancelCause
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

        assertSame(cancelCause, caught.get())
        assertEquals(1, cancelCause.suppressed.size)
        assertSame(secondary, cancelCause.suppressed[0])
        assertTrue(observedLeftWaiting.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:obs-sec"))
    }

    @Test(timeout = 30_000)
    fun `observe cancel avoids self suppression when notice throws same error`() = runBlocking {
        seedLabelBlockChat("reply:obs-self")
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
        val cancelCause = CancellationException("same cancel instance")
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = { throw cancelCause },
        )
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        bindings.observe(chat, "Marcelo", clock)
                        job.cancel()
                        throw cancelCause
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

        assertSame(cancelCause, caught.get())
        assertTrue(cancelCause.suppressed.isEmpty())
        assertTrue(observedLeftWaiting.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:obs-self"))
    }

    @Test(timeout = 30_000)
    fun `observe cancel without label block rethrows cleanly without notices`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("c1", "Ana Silva", ""))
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
        val delivered = mutableListOf<OwnerNotice>()
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = { delivered += it },
        )
        val cancelCause = CancellationException("cancelled without block")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        bindings.observe(chat, "Ana Silva", clock)
                        job.cancel()
                        throw cancelCause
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

        assertSame(cancelCause, caught.get())
        assertTrue(cancelCause.suppressed.isEmpty())
        assertTrue(delivered.isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).blocked)
    }

    @Test(timeout = 30_000)
    fun `observe cancel with null settings still delivers LeftWaiting`() = runBlocking {
        seedLabelBlockChat("reply:obs-null")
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
        val delivered = mutableListOf<OwnerNotice>()
        var noticeWasNonCancellable = false
        val cancelCause = CancellationException("cancelled with null settings")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { clock },
            settings = null,
            onOwnerNotice = { notice ->
                yield()
                noticeWasNonCancellable = job.isCancelled && currentCoroutineContext().isActive
                delivered += notice
            },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        bindings.observe(chat, "Marcelo", clock)
                        job.cancel()
                        throw cancelCause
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

        assertSame(cancelCause, caught.get())
        assertTrue(cancelCause.suppressed.isEmpty())
        assertTrue(noticeWasNonCancellable)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
        assertTrue(observedLeftWaiting.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `process happy path label block records warning and LeftWaiting`() = runBlocking {
        seedLabelBlockChat("reply:proc-lbl")
        val fake = FakeMessagingAdapter()
        val delivered = mutableListOf<OwnerNotice>()
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = { delivered += it },
        )
        val batch = OperationalBatch(
            identityHash = chat,
            identitySource = OperationalIdentitySource.SHORTCUT,
            displayLabel = "Marcelo",
            events = listOf(OperationalEvent("ev-proc-lbl", "Oi", clock, false)),
        )

        val result = processor.process(batch)

        assertNull(result)
        assertTrue(fake.sent.isEmpty())
        assertTrue(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:proc-lbl")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:proc-lbl"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true)), delivered)
    }

    @Test(timeout = 30_000)
    fun `dispatch cancel before adapter with unclaim error keeps cancel`() = runBlocking {
        seedHumanGroup("chat-cancel-dg")
        val (adapter, calls) = recordingAdapter()
        val cancelCause = CancellationException("cancelled in deferGate")
        var deferCalls = 0
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = {
                if (++deferCalls == 2) {
                    installFailUnclaimTrigger()
                    job.cancel()
                    throw cancelCause
                }
                false
            },
            now = { 2_000L },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n", listOf("reply:c"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertSame(cancelCause, caught.get())
        assertEquals(1, cancelCause.suppressed.size)
        assertTrue(cancelCause.suppressed[0] is SQLiteConstraintException)
        assertTrue(cancelCause.suppressed[0] is SQLiteException)
        assertTrue(cancelCause.suppressed[0].message?.contains("unclaim boom") == true)
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `dispatch cancel before adapter with dropped table keeps cancel`() = runBlocking {
        seedHumanGroup("chat-cancel-drop")
        val (adapter, calls) = recordingAdapter()
        val cancelCause = CancellationException("cancelled with dropped outbox")
        var deferCalls = 0
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = {
                if (++deferCalls == 2) {
                    db.openHelper.writableDatabase.execSQL("DROP TABLE outbox")
                    job.cancel()
                    throw cancelCause
                }
                false
            },
            now = { 2_000L },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n", listOf("reply:c"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertSame(cancelCause, caught.get())
        assertEquals(1, cancelCause.suppressed.size)
        assertTrue(cancelCause.suppressed[0] is SQLiteException)
        assertTrue(cancelCause.suppressed[0].message?.contains("outbox") == true)
        assertTrue(calls.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `dispatch cancel in adapter before sendStarted keeps cancel`() = runBlocking {
        seedHumanGroup("chat-cancel-adp")
        val cancelCause = CancellationException("cancelled before sendStarted")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        val (adapter, calls) = recordingAdapter { _, _ ->
            requireNotNull(currentCoroutineContext()[OutboxSend]).tracksSendStart.set(true)
            installFailUnclaimTrigger()
            job.cancel(cancelCause)
            throw cancelCause
        }
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            now = { 2_000L },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n", listOf("reply:c"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is CancellationException)
        val suppressed = generateSequence(thrown) { it.cause }.flatMap { it.suppressed.asSequence() }.toList()
        assertEquals(1, suppressed.size)
        assertTrue(suppressed[0] is SQLiteException)
        assertTrue(suppressed[0].message?.contains("unclaim boom") == true)
        assertEquals(1, cancelCause.suppressed.size)
        assertSame(suppressed[0], cancelCause.suppressed[0])
        assertEquals(1, calls.size)

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `dispatch cancel after sendStarted skips unclaim even with trigger`() = runBlocking {
        seedHumanGroup("chat-cancel-sent")
        val cancelCause = CancellationException("cancelled after sendStarted")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        val (adapter, calls) = recordingAdapter { _, _ ->
            val outboxSend = requireNotNull(currentCoroutineContext()[OutboxSend])
            outboxSend.tracksSendStart.set(true)
            outboxSend.sendStarted.set(true)
            installFailUnclaimTrigger()
            job.cancel(cancelCause)
            throw cancelCause
        }
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            now = { 2_000L },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n", listOf("reply:c"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is CancellationException)
        assertTrue(thrown.suppressed.isEmpty())
        assertEquals(1, calls.size)

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `dispatch cancel before sendStarted unclaims group and restores body`() = runBlocking {
        val originalBody = "Ja avisei a equipe."
        seedHumanGroup("chat-cancel-ok", noticeBody = originalBody)
        val cancelCause = CancellationException("cancelled before sendStarted ok")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        val (adapter, calls) = recordingAdapter { _, _ ->
            requireNotNull(currentCoroutineContext()[OutboxSend]).tracksSendStart.set(true)
            job.cancel(cancelCause)
            throw cancelCause
        }
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            now = { 2_000L },
        )
        job = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n", listOf("reply:c"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is CancellationException)
        assertTrue(thrown.suppressed.isEmpty())
        assertEquals(1, calls.size)

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("PENDING", notice.state)
        assertEquals(0, notice.attempts)
        assertEquals(originalBody, notice.body)
        assertEquals("PENDING", partner.state)
        assertEquals(0, partner.attempts)
    }
}
