package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.horaCurta
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Instant
import java.time.ZoneId
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Regressoes do lote 0.5.100: pos-commit em ConversationBindings, timeoutAfter e bootCount. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BindingsNoticesGuards05100Test {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val watchPrefs get() = app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val safetyPrefs get() = app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val originalBoot = StoppedWithoutWarning.bootCountProvider
    private val originalEnabled = KeepAlive.enabled

    private lateinit var db: AppDatabase
    private lateinit var settings: MessagingSettings

    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()

    private val afterCommitOnce = AtomicReference<(() -> Unit)?>(null)
    private val failCommitOnce = AtomicBoolean(false)

    private fun openHookedDatabase(): AppDatabase {
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            wrapHelper(delegateFactory.create(config))
        }
        return Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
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
                "toString" -> "HookedOpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase {
        val txSuccessStack = ThreadLocal.withInitial { ArrayDeque<Boolean>() }
        val txTouchedTarget = ThreadLocal.withInitial { false }
        val abortOnEnd = ThreadLocal.withInitial { false }
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "compileStatement" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    val stmt = invokeTarget(delegate, method, args) as SupportSQLiteStatement
                    if (touchesTargetTable(sql)) {
                        wrapTargetStatement(stmt, txTouchedTarget)
                    } else {
                        stmt
                    }
                }
                "execSQL" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    val result = invokeTarget(delegate, method, args)
                    if (touchesTargetTable(sql)) {
                        txTouchedTarget.set(true)
                    }
                    result
                }
                "beginTransaction",
                "beginTransactionWithListener",
                "beginTransactionNonExclusive",
                "beginTransactionWithListenerNonExclusive",
                -> {
                    val result = invokeTarget(delegate, method, args)
                    val stack = txSuccessStack.get()!!
                    if (stack.isEmpty()) {
                        txTouchedTarget.set(false)
                        abortOnEnd.set(false)
                    }
                    stack.push(false)
                    result
                }
                "setTransactionSuccessful" -> {
                    val stack = txSuccessStack.get()!!
                    val outermost = stack.size == 1
                    val touchedTarget = txTouchedTarget.get() == true
                    val abort = if (outermost && touchedTarget && failCommitOnce.compareAndSet(true, false)) {
                        abortOnEnd.set(true)
                        true
                    } else {
                        if (stack.isNotEmpty()) {
                            stack.pop()
                            stack.push(true)
                        }
                        false
                    }
                    if (!abort) delegate.setTransactionSuccessful()
                    null
                }
                "endTransaction" -> {
                    val stack = txSuccessStack.get()!!
                    val wasSuccessful = if (stack.isNotEmpty()) stack.pop() else false
                    val isOutermost = stack.isEmpty()
                    val touchedTarget = if (isOutermost) {
                        val value = txTouchedTarget.get() == true
                        txTouchedTarget.set(false)
                        value
                    } else {
                        false
                    }
                    val shouldAbort = isOutermost && abortOnEnd.get() == true
                    if (shouldAbort) abortOnEnd.set(false)
                    delegate.endTransaction()
                    if (shouldAbort) throw SQLiteFullException("simulated commit failure")
                    if (isOutermost && wasSuccessful && touchedTarget) {
                        afterCommitOnce.getAndSet(null)?.invoke()
                    }
                    null
                }
                "toString" -> "HookedSupportSQLiteDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase
    }

    private fun touchesTargetTable(sql: String): Boolean {
        if (sql.contains("room_table_modification", ignoreCase = true)) return false
        return sql.contains("messaging_bindings", ignoreCase = true) ||
            sql.contains("outbox", ignoreCase = true)
    }

    private fun wrapTargetStatement(
        delegate: SupportSQLiteStatement,
        txTouchedTarget: ThreadLocal<Boolean>,
    ): SupportSQLiteStatement =
        Proxy.newProxyInstance(
            SupportSQLiteStatement::class.java.classLoader,
            arrayOf(SupportSQLiteStatement::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "execute",
                "executeInsert",
                "executeUpdateDelete",
                -> {
                    txTouchedTarget.set(true)
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "HookedTargetStatement"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteStatement

    private fun invokeTarget(
        target: Any,
        method: java.lang.reflect.Method,
        args: Array<out Any?>?,
    ): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    private fun posted(chatId: String = chat): Notification? =
        shadowOf(manager).getNotification(chatId, BarberRequestAlerts.NOTIFICATION_ID)

    private suspend fun seedActiveChatWithConfirmation(
        outboxId: String,
        clientId: String = "c1",
        clientName: String = "Joao Silva",
        step: String = "HUMAN",
        paused: Boolean = false,
    ) {
        val dao = db.dao()
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = clientName,
                clientId = clientId,
                paused = paused,
                lastSeenAt = clock - 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = clientId,
                step = step,
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = clock - 1_000L,
                bookingKey = "bk-$outboxId",
            ),
        )
        dao.enqueue(OutboxEntity(outboxId, chat, "Confirmado", "confirm:$outboxId|a:apt-$outboxId"))
    }

    private suspend fun runExpectingPostCommitCancel(
        action: suspend (ConversationBindings) -> Unit,
    ): Pair<List<String>, List<Pair<String?, List<String>>>> = coroutineScope {
        val leftWaiting = mutableListOf<String>()
        val warnings = mutableListOf<Pair<String?, List<String>>>()
        val bindings = ConversationBindings(
            db,
            onLeftWaiting = { leftWaiting += it },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                warnings += clientId to confirmations.map { it.id }
            },
        )
        val caught = AtomicReference<CancellationException?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                action(bindings)
            } catch (cancelled: CancellationException) {
                caught.set(cancelled)
                throw cancelled
            }
        }
        afterCommitOnce.set { job.cancel() }
        job.start()
        job.join()

        assertTrue("corrotina deve terminar cancelada apos commit", job.isCancelled)
        assertNotNull("CancellationException pos-commit deve ser relancada", caught.get())
        assertNull("hook pos-commit deve ter sido consumido", afterCommitOnce.get())
        leftWaiting to warnings
    }

    @Before
    fun setUp() {
        afterCommitOnce.set(null)
        failCommitOnce.set(false)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        BarberRequestThrottle(app).clear()
        manager.cancelAll()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        StoppedWithoutWarning.bootCountProvider = { 7 }
        KeepAlive.enabled = { true }
        settings = MessagingSettings(app, now = { clock }).apply {
            operationalEnabled = true
            paused = false
        }
        db = openHookedDatabase()
    }

    @After
    fun tearDown() {
        afterCommitOnce.set(null)
        failCommitOnce.set(false)
        ReturnToRobotReceiver.resetForTest()
        StoppedWithoutWarning.bootCountProvider = originalBoot
        KeepAlive.enabled = originalEnabled
        BarberRequestThrottle(app).clear()
        manager.cancelAll()
        settings.setListenerConnected(false)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        db.close()
    }

    @Test(timeout = 30_000)
    fun `block post-commit cancel fires onLeftWaiting and confirmation warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:blk-1")

        val (leftWaiting, warnings) = runExpectingPostCommitCancel { bindings ->
            bindings.block(chat)
        }

        assertTrue(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:blk-1")?.state)
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf("c1" to listOf("reply:blk-1")), warnings)
    }

    @Test(timeout = 30_000)
    fun `relink post-commit cancel fires onLeftWaiting and confirmation warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:rel-1")
        db.dao().saveClient(ClientEntity("c2", "Maria Souza", ""))

        val (leftWaiting, warnings) = runExpectingPostCommitCancel { bindings ->
            bindings.relink(chat, "c2", clock)
        }

        assertEquals("c2", requireNotNull(db.dao().messagingBinding(chat)).clientId)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:rel-1")?.state)
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf("c1" to listOf("reply:rel-1")), warnings)
    }

    @Test(timeout = 30_000)
    fun `resume post-commit cancel fires onLeftWaiting and confirmation warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:res-1", paused = true)

        val (leftWaiting, warnings) = runExpectingPostCommitCancel { bindings ->
            bindings.resume(chat, clock)
        }

        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:res-1")?.state)
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf("c1" to listOf("reply:res-1")), warnings)
    }

    @Test(timeout = 30_000)
    fun `returnToRobot post-commit cancel fires onLeftWaiting and warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:rtr-1", paused = true)

        val (leftWaiting, warnings) = runExpectingPostCommitCancel { bindings ->
            bindings.returnToRobot(chat, requireWaitingForBarber = true, now = clock)
        }

        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        assertNull(db.dao().conversation(chat))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:rtr-1")?.state)
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf("c1" to listOf("reply:rtr-1")), warnings)
    }

    @Test(timeout = 30_000)
    fun `observe label block post-commit cancel fires onLeftWaiting and warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:obs-1")
        val markerId = preBlockId("contato-marcelo")
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = markerId,
                displayLabel = "Marcelo",
                clientId = null,
                paused = true,
                lastSeenAt = 0L,
                blocked = true,
                pausedAt = 0L,
            ),
        )

        val (leftWaiting, warnings) = runExpectingPostCommitCancel { bindings ->
            bindings.observe(chat, "Marcelo", clock)
        }

        assertTrue(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:obs-1")?.state)
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf("c1" to listOf("reply:obs-1")), warnings)
    }

    @Test(timeout = 30_000)
    fun `separate post-commit cancel fires onLeftWaiting and confirmation warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:sep-1")

        val (leftWaiting, warnings) = runExpectingPostCommitCancel { bindings ->
            bindings.separate(chat, clock)
        }

        assertNull(requireNotNull(db.dao().messagingBinding(chat)).clientId)
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:sep-1")?.state)
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf("c1" to listOf("reply:sep-1")), warnings)
    }

    @Test(timeout = 30_000)
    fun `unblock and unblockSemMarcaSolta post-commit cancel fire onLeftWaiting`() = runBlocking {
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(chat, "Contato", null, paused = true, lastSeenAt = clock - 1_000L, blocked = true),
        )

        val (leftUnblock, warningsUnblock) = runExpectingPostCommitCancel { bindings ->
            bindings.unblock(chat, clock)
        }
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals(listOf(chat), leftUnblock)
        assertTrue(warningsUnblock.isEmpty())

        db.dao().saveMessagingBinding(
            requireNotNull(db.dao().messagingBinding(chat)).copy(blocked = true, paused = true),
        )
        val (leftUndo, warningsUndo) = runExpectingPostCommitCancel { bindings ->
            bindings.unblockSemMarcaSolta(chat, clock + 1_000L)
        }
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals(listOf(chat), leftUndo)
        assertTrue(warningsUndo.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `rollback before commit never fires onLeftWaiting or warning on block`() = runBlocking {
        seedActiveChatWithConfirmation("reply:rb-1")
        val leftWaiting = mutableListOf<String>()
        val warnings = mutableListOf<Pair<String?, List<String>>>()
        val bindings = ConversationBindings(
            db,
            onLeftWaiting = { leftWaiting += it },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                warnings += clientId to confirmations.map { it.id }
            },
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_block_outbox BEFORE UPDATE ON outbox BEGIN SELECT RAISE(ABORT, 'rollback'); END",
        )
        try {
            val failed = runCatching { bindings.block(chat) }
            assertTrue("falha no SQLite deve abortar block", failed.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_block_outbox")
        }

        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals("PENDING", db.dao().outboxMessage("reply:rb-1")?.state)
        assertTrue("rollback nunca pode disparar onLeftWaiting", leftWaiting.isEmpty())
        assertTrue("rollback nunca pode disparar aviso de confirmacao", warnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `commit failure in endTransaction never fires onLeftWaiting on block`() = runBlocking {
        seedActiveChatWithConfirmation("reply:cf-1")
        val leftWaiting = mutableListOf<String>()
        val warnings = mutableListOf<Pair<String?, List<String>>>()
        val bindings = ConversationBindings(
            db,
            onLeftWaiting = { leftWaiting += it },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                warnings += clientId to confirmations.map { it.id }
            },
        )
        failCommitOnce.set(true)

        val failed = runCatching { bindings.block(chat) }

        assertTrue("falha no commit deve propagar SQLiteFullException", failed.exceptionOrNull() is SQLiteFullException)
        assertFalse("hook de falha no commit deve ter sido consumido", failCommitOnce.get())
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).blocked)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cf-1")?.state)
        assertTrue("falha de commit nunca pode disparar onLeftWaiting", leftWaiting.isEmpty())
        assertTrue("falha de commit nunca pode disparar aviso de confirmacao", warnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `returnToRobot timeout after commit clears notification and warning`() = runBlocking {
        seedActiveChatWithConfirmation("reply:t-rtr", paused = true)
        assertTrue(BarberRequestAlerts(app).raise(chat, "Joao Silva"))
        assertNotNull(posted(chat))
        ReturnToRobotReceiver.databaseProvider = { db }
        ReturnToRobotReceiver.background = { it.run() }

        val enteredAfterCommit = AtomicBoolean(false)
        val releaseAfterCommit = CountDownLatch(1)
        afterCommitOnce.set {
            enteredAfterCommit.set(true)
            releaseAfterCommit.await(8_400L, TimeUnit.MILLISECONDS)
        }
        val startedAt = System.nanoTime()
        try {
            ReturnToRobotReceiver().onReceive(app, ReturnToRobotReceiver.intentFor(app, chat))
        } finally {
            releaseAfterCommit.countDown()
        }

        assertTrue("hook pos-commit deve ter executado", enteredAfterCommit.get())
        assertNull("hook pos-commit deve ter sido consumido", afterCommitOnce.get())
        assertTrue(
            "timeout de 8s deve ter disparado",
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) >= 7_800L,
        )
        assertNull("aviso deve sair da bandeja mesmo com timeout pos-commit", posted(chat))
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        assertNull(db.dao().conversation(chat))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:t-rtr")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:t-rtr"))
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Joao Silva"))
    }

    @Test(timeout = 30_000)
    fun `barber alert with notUnderstoodReturnsAt sets timeoutAfter and without keeps 0`() {
        val alerts = BarberRequestAlerts(app)
        assertTrue(
            alerts.raise(
                conversationId = chat,
                displayName = "Joao Silva",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = clock + 25 * 60_000L,
                nowMs = clock,
            ),
        )
        assertEquals(25 * 60_000L, requireNotNull(posted(chat)).timeoutAfter)

        val other = "wa:" + "b".repeat(64)
        assertTrue(
            alerts.raise(
                conversationId = other,
                displayName = "Pedro Lima",
                notUnderstoodReturnsAt = null,
                notUnderstoodReturnsAtEpochMs = clock + 25 * 60_000L,
                nowMs = clock,
            ),
        )
        assertEquals(0L, requireNotNull(posted(other)).timeoutAfter)
    }

    @Test(timeout = 30_000)
    fun `barber alert handles expired overflow and null epochMs safely`() {
        val alerts = BarberRequestAlerts(app)

        assertTrue(
            alerts.raise(
                conversationId = chat,
                displayName = "Joao Silva",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = clock - 1_000L,
                nowMs = clock,
            ),
        )
        assertEquals(1L, requireNotNull(posted(chat)).timeoutAfter)

        val overflowChat = "wa:" + "c".repeat(64)
        assertTrue(
            alerts.raise(
                conversationId = overflowChat,
                displayName = "Lucas Rocha",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = Long.MAX_VALUE,
                nowMs = -100L,
            ),
        )
        assertEquals(PAUSE_AUTO_RESUME_MS, requireNotNull(posted(overflowChat)).timeoutAfter)

        val fallbackChat = "wa:" + "d".repeat(64)
        assertTrue(
            alerts.raise(
                conversationId = fallbackChat,
                displayName = "Ana Lima",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = null,
                nowMs = clock,
            ),
        )
        assertEquals(PAUSE_AUTO_RESUME_MS, requireNotNull(posted(fallbackChat)).timeoutAfter)

        val maxZeroChat = "wa:" + "e".repeat(64)
        assertTrue(
            alerts.raise(
                conversationId = maxZeroChat,
                displayName = "Bruno Lima",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = Long.MAX_VALUE,
                nowMs = 0L,
            ),
        )
        assertEquals(PAUSE_AUTO_RESUME_MS, requireNotNull(posted(maxZeroChat)).timeoutAfter)

        val maxNowChat = "wa:" + "f".repeat(64)
        assertTrue(
            alerts.raise(
                conversationId = maxNowChat,
                displayName = "Carla Dias",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = Long.MAX_VALUE,
                nowMs = 1_700_000_000_000L,
            ),
        )
        assertEquals(PAUSE_AUTO_RESUME_MS, requireNotNull(posted(maxNowChat)).timeoutAfter)

        val futureCapChat = "wa:" + "0".repeat(64)
        assertTrue(
            alerts.raise(
                conversationId = futureCapChat,
                displayName = "Diego Alves",
                notUnderstoodReturnsAt = "10:00",
                notUnderstoodReturnsAtEpochMs = clock + 24 * 60 * 60_000L,
                nowMs = clock,
            ),
        )
        assertEquals(PAUSE_AUTO_RESUME_MS, requireNotNull(posted(futureCapChat)).timeoutAfter)
    }

    @Test(timeout = 30_000)
    fun `ownerNoticeDelivery passes remaining timeoutAfter for loop breaker`() = runBlocking {
        val dao = db.dao()
        val pausedAt = clock - 20 * 60_000L
        dao.saveSettings(BotSettingsEntity(paused = true, timezone = "UTC"))
        dao.saveClient(ClientEntity("c1", "Ana Lima", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Ana",
                clientId = "c1",
                paused = false,
                lastSeenAt = pausedAt,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = pausedAt,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(chat, "c1", "HUMAN", null, null, null, null, false, pausedAt, "bk-loop"),
        )

        OwnerNoticeDelivery.deliver(
            app,
            db,
            OwnerNotice.BarberRequested(chat, at = clock, robotDidNotUnderstand = true),
        )

        val notification = requireNotNull(posted(chat))
        assertEquals(40 * 60_000L, notification.timeoutAfter)
        val expectedText = ClientesTextos.statusNaoEntendeuTexto(horaCurta(pausedAt + PAUSE_AUTO_RESUME_MS, ZoneId.of("UTC")))
        assertEquals(expectedText, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test(timeout = 30_000)
    fun `stoppedWithoutWarning preserves bootCount on -1 without false reboot`() {
        val state = RobotWatchState(app)
        var boot = 7
        StoppedWithoutWarning.bootCountProvider = { boot }

        // Processo 1: registra bootCount valido = 7.
        StoppedWithoutWarning.onAppCreate(app, 12, clock)
        assertEquals(7, state.lastBootCount)
        assertEquals(0, StoppedWithoutWarning.read(app).total)

        // Processo 2: leitura falha (-1); preserva 7 e conta morte sem aviso.
        state.recordActiveAlert(RobotAlertKind.DESCONECTADO.name, 0L)
        settings.setListenerConnected(true)
        boot = -1
        StoppedWithoutWarning.onAppCreate(app, 12, clock + 1_000L)
        assertEquals(7, state.lastBootCount)
        assertEquals(RobotAlertKind.DESCONECTADO.name, state.activeAlertSnapshot().kind)
        assertEquals(1, StoppedWithoutWarning.read(app).total)

        // Processo 3: leitura volta a 7; nao gera falso reboot e conta nova morte.
        settings.setListenerConnected(true)
        boot = 7
        StoppedWithoutWarning.onAppCreate(app, 12, clock + 2_000L)
        assertEquals(7, state.lastBootCount)
        assertEquals(RobotAlertKind.DESCONECTADO.name, state.activeAlertSnapshot().kind)
        assertEquals(2, StoppedWithoutWarning.read(app).total)

        // Processo 4: reinicio real (boot = 8); atualiza para 8, limpa alerta e nao conta.
        settings.setListenerConnected(true)
        boot = 8
        StoppedWithoutWarning.onAppCreate(app, 12, clock + 3_000L)
        assertEquals(8, state.lastBootCount)
        assertNull(state.activeAlertSnapshot().kind)
        assertEquals(2, StoppedWithoutWarning.read(app).total)
    }

    @Test(timeout = 30_000)
    fun `stoppedWithoutWarning keeps -1 when no valid bootCount existed yet`() {
        val state = RobotWatchState(app)
        StoppedWithoutWarning.bootCountProvider = { -1 }

        StoppedWithoutWarning.onAppCreate(app, 12, clock)

        assertEquals(-1, state.lastBootCount)
        assertEquals(0, StoppedWithoutWarning.read(app).total)
    }
}
