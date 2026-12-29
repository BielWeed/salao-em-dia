package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.ArrayDeque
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressao do lote 0.5.118l em [ConversationBindings]:
 * - [ConversationBindings.pause], [ConversationBindings.pauseIfCurrent] e
 *   [ConversationBindings.unlink] executam `onLeftWaiting` sob `NonCancellable`
 *   quando cancelados apos o commit SQLite, relancando o cancelamento original.
 * - `notifyCancelledConfirmations` preserva a mesma instancia de
 *   [VirtualMachineError] lancada por `onLabelBlockedConfirmations` (exercitada
 *   via `resume` para nao depender de `DataMaintenanceLock.withProcessingIfIdle`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationBindingsPostCommit05118Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val afterExclusiveCommitOnce = AtomicReference<(() -> Unit)?>(null)
    private lateinit var db: AppDatabase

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
                "toString" -> "ConversationBindings05118OpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase {
        val txSuccessStack = ThreadLocal.withInitial { ArrayDeque<Boolean>() }
        val txHadCancelPendingOutbox = ThreadLocal.withInitial { false }
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "compileStatement" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    val stmt = invokeTarget(delegate, method, args) as SupportSQLiteStatement
                    if (sql.contains("UPDATE outbox SET state='CANCELLED'", ignoreCase = true)) {
                        wrapCancelPendingOutboxStatement(stmt, txHadCancelPendingOutbox)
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
                    if (stack.isEmpty()) txHadCancelPendingOutbox.set(false)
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
                    val hadCancelPendingOutbox = if (isOutermost) {
                        val value = txHadCancelPendingOutbox.get() == true
                        txHadCancelPendingOutbox.set(false)
                        value
                    } else {
                        false
                    }
                    delegate.endTransaction()
                    if (isOutermost && wasSuccessful && hadCancelPendingOutbox) {
                        afterExclusiveCommitOnce.getAndSet(null)?.invoke()
                    }
                    null
                }
                "toString" -> "ConversationBindings05118Database"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase
    }

    private fun wrapCancelPendingOutboxStatement(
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
                "toString" -> "ConversationBindings05118CancelPendingOutboxStatement"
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

    private suspend fun seedConversation(
        chatId: String,
        outboxId: String,
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        deduplicationKey: String = HumanWaiting.handoffKey(chatId, 1_000L, "ev-$outboxId"),
    ) {
        val clientId = "c-$chatId"
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, "Ana", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Ana",
                clientId = clientId,
                paused = paused,
                lastSeenAt = 1_000L,
                invalidStreak = invalidStreak,
                pausedAt = pausedAt,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatId,
                clientId = clientId,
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
        db.menus().save(ConversationMenuEntity(chatId, "MAIN", "[]", 1_000L))
        dao.enqueue(
            OutboxEntity(
                id = outboxId,
                conversationId = chatId,
                body = "Mensagem pendente",
                deduplicationKey = deduplicationKey,
                state = "PENDING",
                attempts = 0,
            ),
        )
    }

    private fun causeChainContains(error: Throwable, target: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it === target }

    private suspend fun runWithPostCommitCancel(
        root: CancellationException,
        action: suspend () -> Unit,
    ): Throwable {
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        coroutineScope {
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    action()
                } catch (error: Throwable) {
                    caught.set(error)
                    if (error is CancellationException) throw error
                }
            }
            afterExclusiveCommitOnce.set { job.cancel(root) }
            job.start()
            job.join()
        }
        assertNull("hook pos-commit deve ter disparado", afterExclusiveCommitOnce.get())
        assertTrue("job deve terminar cancelado", job.isCancelled)
        return requireNotNull(caught.get())
    }

    @Before
    fun setUp() {
        afterExclusiveCommitOnce.set(null)
        db = openHookedDatabase()
    }

    @After
    fun tearDown() {
        afterExclusiveCommitOnce.set(null)
        db.close()
    }

    @Test(timeout = 30_000)
    fun `pause executa onLeftWaiting e relanca root apos cancelamento pos-commit`() = runBlocking {
        val chat = "wa:" + "a".repeat(64)
        val outboxId = "reply:pc-pause-1"
        val leftWaiting = mutableListOf<String>()
        val inTx = mutableListOf<Boolean>()
        val bindings = ConversationBindings(
            db = db,
            onLeftWaiting = {
                leftWaiting += it
                inTx += db.inTransaction()
            },
        )
        val root = CancellationException("pause post-commit cancel")
        seedConversation(
            chatId = chat,
            outboxId = outboxId,
            paused = false,
            pausedAt = 1_000L,
            invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
        )
        val thrown = runWithPostCommitCancel(root) {
            bindings.pause(chat, needsAttention = false, now = 2_000L)
        }

        assertTrue(thrown is CancellationException)
        assertTrue("root deve estar na cadeia de causas", causeChainContains(thrown, root))
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf(false), inTx)
        val saved = requireNotNull(db.dao().messagingBinding(chat))
        assertTrue(saved.paused)
        assertEquals(0, saved.invalidStreak)
        assertEquals(2_000L, saved.pausedAt)
        assertNull(db.dao().conversation(chat))
        assertNull(db.menus().get(chat))
        assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
    }

    @Test(timeout = 30_000)
    fun `pauseIfCurrent executa onLeftWaiting e relanca root apos cancelamento pos-commit`() =
        runBlocking {
            val chat = "wa:" + "b".repeat(64)
            val outboxId = "reply:pc-pause-cur-1"
            val leftWaiting = mutableListOf<String>()
            val inTx = mutableListOf<Boolean>()
            val bindings = ConversationBindings(
                db = db,
                onLeftWaiting = {
                    leftWaiting += it
                    inTx += db.inTransaction()
                },
            )
            val root = CancellationException("pauseIfCurrent post-commit cancel")
            seedConversation(
                chatId = chat,
                outboxId = outboxId,
                paused = false,
                pausedAt = 1_000L,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
            )
            val expected = requireNotNull(db.dao().messagingBinding(chat))
            val thrown = runWithPostCommitCancel(root) {
                bindings.pauseIfCurrent(expected, needsAttention = false, now = 2_500L)
            }

            assertTrue(thrown is CancellationException)
            assertTrue("root deve estar na cadeia de causas", causeChainContains(thrown, root))
            assertEquals(listOf(chat), leftWaiting)
            assertEquals(listOf(false), inTx)
            val saved = requireNotNull(db.dao().messagingBinding(chat))
            assertTrue(saved.paused)
            assertEquals(0, saved.invalidStreak)
            assertEquals(2_500L, saved.pausedAt)
            assertNull(db.dao().conversation(chat))
            assertNull(db.menus().get(chat))
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
        }

    @Test(timeout = 30_000)
    fun `unlink executa onLeftWaiting e relanca root apos cancelamento pos-commit`() = runBlocking {
        val chat = "wa:" + "c".repeat(64)
        val outboxId = "reply:pc-unlink-1"
        val leftWaiting = mutableListOf<String>()
        val inTx = mutableListOf<Boolean>()
        val bindings = ConversationBindings(
            db = db,
            onLeftWaiting = {
                leftWaiting += it
                inTx += db.inTransaction()
            },
        )
        val root = CancellationException("unlink post-commit cancel")
        seedConversation(chatId = chat, outboxId = outboxId)
        val thrown = runWithPostCommitCancel(root) {
            bindings.unlink(chat)
        }

        assertTrue(thrown is CancellationException)
        assertTrue("root deve estar na cadeia de causas", causeChainContains(thrown, root))
        assertEquals(listOf(chat), leftWaiting)
        assertEquals(listOf(false), inTx)
        val saved = requireNotNull(db.dao().messagingBinding(chat))
        assertNull(saved.clientId)
        assertTrue(saved.paused)
        assertEquals(0, saved.invalidStreak)
        assertEquals(0L, saved.pausedAt)
        assertNull(db.dao().conversation(chat))
        assertNull(db.menus().get(chat))
        assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
    }

    @Test(timeout = 30_000)
    fun `pause needsAttention em loop breaker e falhas nao disparam onLeftWaiting`() = runBlocking {
        val chat = "wa:" + "d".repeat(64)
        val missing = "wa:" + "9".repeat(64)
        val outboxId = "reply:pc-pause-neg-1"
        val leftWaiting = mutableListOf<String>()
        val bindings = ConversationBindings(db = db, onLeftWaiting = { leftWaiting += it })
        seedConversation(
            chatId = chat,
            outboxId = outboxId,
            paused = false,
            pausedAt = 1_000L,
            invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
        )
        val expected = requireNotNull(db.dao().messagingBinding(chat))

        assertTrue(bindings.pause(chat, needsAttention = true, now = 3_000L))
        assertFalse(bindings.pause(missing, now = 3_000L))
        assertFalse(bindings.unlink(missing))
        val stale = expected.copy(automationSince = expected.automationSince + 1L)
        assertFalse(bindings.pauseIfCurrent(stale, needsAttention = false, now = 3_000L))
        assertTrue(leftWaiting.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        assertEquals(1_000L, requireNotNull(db.dao().messagingBinding(chat)).pausedAt)
    }

    @Test(timeout = 30_000)
    fun `notifyCancelledConfirmations propaga mesma instancia de OOM sem cancelamento`() =
        runBlocking {
            val chat = "wa:" + "e".repeat(64)
            val confirmId = "reply:pc-confirm-oom-1"
            val leftWaiting = mutableListOf<String>()
            val received = mutableListOf<Pair<String?, List<String>>>()
            val boom = OutOfMemoryError("confirm oom")
            val bindings = ConversationBindings(
                db = db,
                onLeftWaiting = { leftWaiting += it },
                onLabelBlockedConfirmations = { clientId, confirmations ->
                    received += clientId to confirmations.map { it.id }
                    throw boom
                },
            )
            seedConversation(
                chatId = chat,
                outboxId = confirmId,
                paused = true,
                pausedAt = 1_000L,
                deduplicationKey = "confirm:$confirmId|a:apt-1",
            )
            val caught = AtomicReference<Throwable?>(null)
            try {
                bindings.resume(chat, now = 4_000L)
            } catch (error: Throwable) {
                caught.set(error)
            }

            val thrown = requireNotNull(caught.get())
            assertTrue(thrown is OutOfMemoryError)
            assertSame(boom, thrown)
            assertEquals(listOf(chat), leftWaiting)
            assertEquals(listOf("c-$chat" to listOf(confirmId)), received)
            assertEquals("CANCELLED", db.dao().outboxMessage(confirmId)?.state)
            assertNull(db.dao().conversation(chat))
            assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        }

    @Test(timeout = 30_000)
    fun `notifyCancelledConfirmations propaga mesmo OOM apos cancelamento pos-commit`() =
        runBlocking {
            val chat = "wa:" + "f".repeat(64)
            val confirmId = "reply:pc-confirm-oom-2"
            val leftWaiting = mutableListOf<String>()
            val received = mutableListOf<Pair<String?, List<String>>>()
            val root = CancellationException("resume confirm post-commit cancel")
            val boom = OutOfMemoryError("confirm oom post-commit")
            val bindings = ConversationBindings(
                db = db,
                onLeftWaiting = { leftWaiting += it },
                onLabelBlockedConfirmations = { clientId, confirmations ->
                    received += clientId to confirmations.map { it.id }
                    throw boom
                },
            )
            seedConversation(
                chatId = chat,
                outboxId = confirmId,
                paused = true,
                pausedAt = 1_000L,
                deduplicationKey = "confirm:$confirmId|a:apt-2",
            )
            val thrown = runWithPostCommitCancel(root) {
                bindings.resume(chat, now = 4_500L)
            }

            assertTrue(thrown is OutOfMemoryError)
            assertSame(boom, thrown)
            assertFalse(thrown is CancellationException)
            assertTrue(root.suppressed.isEmpty())
            assertEquals(listOf(chat), leftWaiting)
            assertEquals(listOf("c-$chat" to listOf(confirmId)), received)
            assertEquals("CANCELLED", db.dao().outboxMessage(confirmId)?.state)
            assertNull(db.dao().conversation(chat))
            assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
        }
}
