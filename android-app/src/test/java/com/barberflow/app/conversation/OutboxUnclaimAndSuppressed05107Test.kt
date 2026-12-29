package com.barberflow.app.conversation

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.addSuppressedToSameClassRoot
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
 * Regressões do lote 0.5.107:
 * 1) Guarda `unclaimStarted` em [OutboxDispatcher] evita segundo `unclaimGroup` no `catch`
 *    quando o `unclaimGroup` pré-envio falha ou é cancelado.
 * 2) [addSuppressedToSameClassRoot] anexa erros secundários na raiz da cadeia de clones de mesma
 *    classe gerada pelo stack-trace recovery de `kotlinx.coroutines`, com proteção contra ciclos
 *    e auto-supressão.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OutboxUnclaimAndSuppressed05107Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val unclaimExecutions = AtomicInteger(0)
    private val onUnclaimExecute = AtomicReference<((Int) -> Unit)?>(null)
    private val afterClaimCommitOnce = AtomicReference<(() -> Unit)?>(null)
    private val afterUnclaimCommitOnce = AtomicReference<(() -> Unit)?>(null)
    private val afterExclusiveCommitOnce = AtomicReference<(() -> Unit)?>(null)

    private lateinit var db: AppDatabase

    private class SubCancellationException(message: String) : CancellationException(message)

    private class CyclicCancellationException(message: String) : CancellationException(message) {
        var nextCause: Throwable? = null
        override val cause: Throwable?
            get() = nextCause
    }

    private fun Throwable.suppressedAnywhere(): List<Throwable> =
        generateSequence(this) { it.cause }.flatMap { it.suppressed.asSequence() }.toList()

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
                "toString" -> "Outbox05107HookedOpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase {
        val txSuccessStack = ThreadLocal.withInitial { ArrayDeque<Boolean>() }
        val txHadClaim = ThreadLocal.withInitial { false }
        val txHadUnclaim = ThreadLocal.withInitial { false }
        val txHadCancelPendingOutbox = ThreadLocal.withInitial { false }
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "compileStatement" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    val stmt = invokeTarget(delegate, method, args) as SupportSQLiteStatement
                    when {
                        sql.contains("UPDATE outbox SET state='PENDING'", ignoreCase = true) &&
                            sql.contains("AND state='UNCERTAIN'", ignoreCase = true) &&
                            !sql.contains("nextAttemptAt", ignoreCase = true) ->
                            wrapUnclaimStatement(stmt, txHadUnclaim)
                        sql.contains("UPDATE outbox SET state='UNCERTAIN'", ignoreCase = true) ->
                            wrapClaimStatement(stmt, txHadClaim)
                        sql.contains("UPDATE outbox SET state='CANCELLED'", ignoreCase = true) ->
                            wrapCancelPendingOutboxStatement(stmt, txHadCancelPendingOutbox)
                        else -> stmt
                    }
                }
                "beginTransaction",
                "beginTransactionWithListener",
                "beginTransactionNonExclusive",
                "beginTransactionWithListenerNonExclusive",
                -> {
                    val result = invokeTarget(delegate, method, args)
                    val stack = txSuccessStack.get()!!
                    if (stack.isEmpty()) {
                        txHadClaim.set(false)
                        txHadUnclaim.set(false)
                        txHadCancelPendingOutbox.set(false)
                    }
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
                    val hadClaim = if (isOutermost) {
                        val value = txHadClaim.get() == true
                        txHadClaim.set(false)
                        value
                    } else {
                        false
                    }
                    val hadUnclaim = if (isOutermost) {
                        val value = txHadUnclaim.get() == true
                        txHadUnclaim.set(false)
                        value
                    } else {
                        false
                    }
                    val hadCancelPendingOutbox = if (isOutermost) {
                        val value = txHadCancelPendingOutbox.get() == true
                        txHadCancelPendingOutbox.set(false)
                        value
                    } else {
                        false
                    }
                    delegate.endTransaction()
                    if (isOutermost && wasSuccessful) {
                        if (hadClaim) {
                            afterClaimCommitOnce.getAndSet(null)?.invoke()
                        }
                        if (hadUnclaim) {
                            afterUnclaimCommitOnce.getAndSet(null)?.invoke()
                        }
                        if (hadCancelPendingOutbox) {
                            afterExclusiveCommitOnce.getAndSet(null)?.invoke()
                        }
                    }
                    null
                }
                "toString" -> "Outbox05107HookedDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase
    }

    private fun wrapUnclaimStatement(
        delegate: SupportSQLiteStatement,
        txHadUnclaim: ThreadLocal<Boolean>,
    ): SupportSQLiteStatement =
        Proxy.newProxyInstance(
            SupportSQLiteStatement::class.java.classLoader,
            arrayOf(SupportSQLiteStatement::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "executeUpdateDelete" -> {
                    txHadUnclaim.set(true)
                    val count = unclaimExecutions.incrementAndGet()
                    onUnclaimExecute.get()?.invoke(count)
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "Outbox05107UnclaimStatement"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteStatement

    private fun wrapClaimStatement(
        delegate: SupportSQLiteStatement,
        txHadClaim: ThreadLocal<Boolean>,
    ): SupportSQLiteStatement = wrapTxFlagStatement(delegate, txHadClaim, "Outbox05107ClaimStatement")

    private fun wrapCancelPendingOutboxStatement(
        delegate: SupportSQLiteStatement,
        txHadCancelPendingOutbox: ThreadLocal<Boolean>,
    ): SupportSQLiteStatement =
        wrapTxFlagStatement(delegate, txHadCancelPendingOutbox, "Outbox05107CancelPendingOutboxStatement")

    private fun wrapTxFlagStatement(
        delegate: SupportSQLiteStatement,
        txFlag: ThreadLocal<Boolean>,
        label: String,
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
                "toString" -> label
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

    private suspend fun seedHumanGroup(
        chatId: String,
        noticeId: String = "reply:n",
        partnerId: String? = "reply:c",
        noticeBody: String = "Ja avisei a equipe.",
        partnerBody: String = "Horario confirmado!",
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
                paused = false,
                lastSeenAt = 1_000L,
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
        if (partnerId != null) {
            dao.enqueue(
                OutboxEntity(
                    id = partnerId,
                    conversationId = chatId,
                    body = partnerBody,
                    deduplicationKey = "confirm:05107-$chatId",
                    state = "PENDING",
                    attempts = 0,
                ),
            )
        }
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
        unclaimExecutions.set(0)
        onUnclaimExecute.set(null)
        afterClaimCommitOnce.set(null)
        afterUnclaimCommitOnce.set(null)
        afterExclusiveCommitOnce.set(null)
        db = openHookedDatabase()
    }

    @After
    fun tearDown() {
        onUnclaimExecute.set(null)
        afterClaimCommitOnce.set(null)
        afterUnclaimCommitOnce.set(null)
        afterExclusiveCommitOnce.set(null)
        db.close()
    }

    // ---------- 1) addSuppressedToSameClassRoot ----------

    @Test
    fun `addSuppressedToSameClassRoot attaches error to root of chained same-class clones`() {
        val root = CancellationException("root")
        val mid = CancellationException("mid").apply { initCause(root) }
        val outer = CancellationException("outer").apply { initCause(mid) }
        val secondary = IllegalStateException("cleanup boom")

        addSuppressedToSameClassRoot(outer, secondary)

        assertEquals(1, root.suppressed.size)
        assertSame(secondary, root.suppressed[0])
        assertTrue(mid.suppressed.isEmpty())
        assertTrue(outer.suppressed.isEmpty())
    }

    @Test
    fun `addSuppressedToSameClassRoot does not climb past cause of different class`() {
        val foreignCause = IllegalStateException("foreign cause")
        val sameRoot = CancellationException("same root").apply { initCause(foreignCause) }
        val outer = CancellationException("outer").apply { initCause(sameRoot) }
        val secondary = RuntimeException("cleanup boom")

        addSuppressedToSameClassRoot(outer, secondary)

        assertEquals(1, sameRoot.suppressed.size)
        assertSame(secondary, sameRoot.suppressed[0])
        assertTrue(outer.suppressed.isEmpty())
        assertTrue(foreignCause.suppressed.isEmpty())

        val base = CancellationException("base")
        val sub = SubCancellationException("sub").apply { initCause(base) }
        val subSecondary = RuntimeException("sub cleanup")

        addSuppressedToSameClassRoot(sub, subSecondary)

        assertEquals(1, sub.suppressed.size)
        assertSame(subSecondary, sub.suppressed[0])
        assertTrue(base.suppressed.isEmpty())
    }

    @Test
    fun `addSuppressedToSameClassRoot avoids self-suppression for root mid and outer`() {
        val root = CancellationException("root")
        val mid = CancellationException("mid").apply { initCause(root) }
        val outer = CancellationException("outer").apply { initCause(mid) }

        addSuppressedToSameClassRoot(outer, root)
        addSuppressedToSameClassRoot(outer, mid)
        addSuppressedToSameClassRoot(outer, outer)
        addSuppressedToSameClassRoot(root, root)

        assertTrue(root.suppressed.isEmpty())
        assertTrue(mid.suppressed.isEmpty())
        assertTrue(outer.suppressed.isEmpty())
    }

    @Test(timeout = 5_000)
    fun `addSuppressedToSameClassRoot breaks defensive cause cycles without infinite loop`() {
        val selfCycle = CyclicCancellationException("self").apply { nextCause = this }
        addSuppressedToSameClassRoot(selfCycle, selfCycle)
        assertTrue(selfCycle.suppressed.isEmpty())

        val selfError = IllegalStateException("self cycle error")
        addSuppressedToSameClassRoot(selfCycle, selfError)
        assertEquals(1, selfCycle.suppressed.size)
        assertSame(selfError, selfCycle.suppressed[0])

        val nodeA = CyclicCancellationException("node-a")
        val nodeB = CyclicCancellationException("node-b")
        nodeA.nextCause = nodeB
        nodeB.nextCause = nodeA

        addSuppressedToSameClassRoot(nodeA, nodeA)
        addSuppressedToSameClassRoot(nodeA, nodeB)
        assertTrue(nodeA.suppressed.isEmpty())
        assertTrue(nodeB.suppressed.isEmpty())

        val cycleError = IllegalStateException("two-node cycle error")
        addSuppressedToSameClassRoot(nodeA, cycleError)
        assertEquals(1, nodeB.suppressed.size)
        assertSame(cycleError, nodeB.suppressed[0])
        assertTrue(nodeA.suppressed.isEmpty())
    }

    // ---------- 2) OutboxDispatcher: guarda unclaimStarted ----------

    @Test(timeout = 30_000)
    fun `deferGate pre-send unclaim Exception is not retried a second time by catch`() = runBlocking {
        seedHumanGroup("chat-defer-exc")
        var deferCalls = 0
        onUnclaimExecute.set {
            throw SQLiteException("defer unclaim boom")
        }
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = { ++deferCalls == 2 },
            now = { 2_000L },
        )

        val caught = runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()

        assertTrue("deve propagar SQLiteException do unclaim pré-envio", caught is SQLiteException)
        assertEquals("defer unclaim boom", caught!!.message)
        assertTrue("não pode anexar erro duplicado de um segundo unclaim", caught.suppressed.isEmpty())
        assertEquals("unclaimOutbox deve ser tentado apenas uma vez", 1, unclaimExecutions.get())
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:c"))
        assertEquals("UNCERTAIN", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("UNCERTAIN", partner.state)
        assertEquals(1, partner.attempts)
    }

    @Test(timeout = 30_000)
    fun `deferGate pre-send unclaim cancellation after commit does not unclaim twice`() = runBlocking {
        seedHumanGroup("chat-defer-cancel", partnerId = null)
        var deferCalls = 0
        val cancelCause = CancellationException("cancel after defer unclaim commit")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var dispatchJob: Job
        afterUnclaimCommitOnce.set {
            // Dispara logo após delegate.endTransaction() comitar o unclaim (linha já em PENDING, attempts = 0):
            // db.withTransaction / unclaimGroup(..., onError = null) propaga cancelCause até o
            // catch (CancellationException) de OutboxDispatcher, onde !unclaimStarted impede um 2º unclaimOutbox.
            dispatchJob.cancel(cancelCause)
            throw cancelCause
        }
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = { ++deferCalls == 2 },
            now = { 2_000L },
        )

        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n")
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        dispatchJob.start()
        dispatchJob.join()

        assertTrue(dispatchJob.isCancelled)
        assertNull("hook pós-commit do unclaim deve ter disparado", afterUnclaimCommitOnce.get())
        assertTrue(caught.get() is CancellationException)
        assertEquals("catch não pode executar unclaimOutbox pela segunda vez", 1, unclaimExecutions.get())
        assertTrue(calls.isEmpty())

        val notice = requireNotNull(db.dao().outboxMessage("reply:n"))
        assertEquals("PENDING", notice.state)
        assertEquals(0, notice.attempts)
    }

    @Test(timeout = 30_000)
    fun `maintenance pre-send unclaim Exception is not retried a second time by catch`() = runBlocking {
        seedHumanGroup("chat-maint-exc")
        var pauseCalls = 0
        val releaseMaintenance = CompletableDeferred<Unit>()
        val maintenanceActive = CountDownLatch(1)
        val maintenanceJob = AtomicReference<Job?>(null)
        val testScope = this
        afterClaimCommitOnce.set {
            maintenanceJob.set(
                testScope.launch(Dispatchers.Default) {
                    DataMaintenanceLock.withMaintenance {
                        DataMaintenanceLock.markDatabaseUntouched()
                        maintenanceActive.countDown()
                        releaseMaintenance.await()
                    }
                },
            )
            assertTrue(
                "manutenção deve ativar logo após commit do claim",
                maintenanceActive.await(5, TimeUnit.SECONDS),
            )
        }
        onUnclaimExecute.set {
            throw SQLiteException("maintenance unclaim boom")
        }
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = {
                pauseCalls++
                false
            },
            now = { 2_000L },
        )

        val caught = try {
            runCatching { dispatcher.dispatch("reply:n", listOf("reply:c")) }.exceptionOrNull()
        } finally {
            releaseMaintenance.complete(Unit)
            maintenanceJob.get()?.join()
        }

        assertFalse(DataMaintenanceLock.isMaintenanceActive)
        assertEquals("deve ter saído no ramo de manutenção antes do 2º pauseGate", 1, pauseCalls)
        assertTrue(caught is SQLiteException)
        assertEquals("maintenance unclaim boom", caught!!.message)
        assertTrue(caught.suppressed.isEmpty())
        assertEquals("unclaimOutbox não pode rodar segunda vez no catch", 1, unclaimExecutions.get())
        assertTrue(calls.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `maintenance pre-send unclaim CancellationException is not retried a second time by catch`() = runBlocking {
        seedHumanGroup("chat-maint-cancel", partnerId = null)
        var pauseCalls = 0
        val releaseMaintenance = CompletableDeferred<Unit>()
        val maintenanceActive = CountDownLatch(1)
        val maintenanceJob = AtomicReference<Job?>(null)
        val testScope = this
        afterClaimCommitOnce.set {
            maintenanceJob.set(
                testScope.launch(Dispatchers.Default) {
                    DataMaintenanceLock.withMaintenance {
                        DataMaintenanceLock.markDatabaseUntouched()
                        maintenanceActive.countDown()
                        releaseMaintenance.await()
                    }
                },
            )
            assertTrue(
                "manutenção deve ativar logo após commit do claim",
                maintenanceActive.await(5, TimeUnit.SECONDS),
            )
        }
        val cancelCause = CancellationException("cancel inside maintenance unclaim")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var dispatchJob: Job
        onUnclaimExecute.set {
            dispatchJob.cancel(cancelCause)
            throw cancelCause
        }
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = {
                pauseCalls++
                false
            },
            now = { 2_000L },
        )

        try {
            dispatchJob = launch(start = CoroutineStart.LAZY) {
                try {
                    dispatcher.dispatch("reply:n")
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            dispatchJob.start()
            dispatchJob.join()
        } finally {
            releaseMaintenance.complete(Unit)
            maintenanceJob.get()?.join()
        }

        assertFalse(DataMaintenanceLock.isMaintenanceActive)
        assertEquals(1, pauseCalls)
        assertTrue(dispatchJob.isCancelled)
        assertTrue(caught.get() is CancellationException)
        assertEquals("catch não pode executar unclaimOutbox novamente após cancelamento no unclaim", 1, unclaimExecutions.get())
        assertTrue(calls.isEmpty())
    }

    // ---------- 3) OutboxDispatcher + OMP + ConversationBindings: suppressed na raiz ----------

    @Test(timeout = 30_000)
    fun `dispatch catch with chained same-class CancellationException attaches unclaim error to root`() = runBlocking {
        seedHumanGroup("chat-clone-root")
        val root = CancellationException("root defer cancel")
        val outer = CancellationException("cloned defer cancel").apply { initCause(root) }
        var deferCalls = 0
        val caught = AtomicReference<Throwable?>(null)
        lateinit var dispatchJob: Job
        val (adapter, calls) = recordingAdapter()
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            deferGate = {
                if (++deferCalls == 2) {
                    onUnclaimExecute.set { throw SQLiteException("cloned unclaim boom") }
                    dispatchJob.cancel(root)
                    throw outer
                }
                false
            },
            now = { 2_000L },
        )

        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                dispatcher.dispatch("reply:n", listOf("reply:c"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        dispatchJob.start()
        dispatchJob.join()

        assertTrue(dispatchJob.isCancelled)
        assertSame(outer, caught.get())
        assertEquals(1, unclaimExecutions.get())
        assertEquals(1, root.suppressed.size)
        assertTrue(root.suppressed[0] is SQLiteException)
        assertEquals("cloned unclaim boom", root.suppressed[0].message)
        assertTrue("suppressed deve ficar na raiz e não no clone intermediário", outer.suppressed.isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `dispatch unclaim error survives outer withContext stack-trace recovery on root`() = runBlocking {
        seedHumanGroup("chat-outer-wc")
        val root = CancellationException("adapter cancel root")
        val caught = AtomicReference<Throwable?>(null)
        lateinit var dispatchJob: Job
        val (adapter, calls) = recordingAdapter { _, _ ->
            requireNotNull(currentCoroutineContext()[OutboxSend]).tracksSendStart.set(true)
            onUnclaimExecute.set { throw SQLiteException("outer boundary unclaim boom") }
            dispatchJob.cancel(root)
            throw root
        }
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            now = { 2_000L },
        )

        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                withContext(CoroutineName("outer-dispatch-boundary")) {
                    dispatcher.dispatch("reply:n", listOf("reply:c"))
                }
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        dispatchJob.start()
        dispatchJob.join()

        assertTrue(dispatchJob.isCancelled)
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is CancellationException)
        assertEquals(1, calls.size)
        assertEquals(1, root.suppressed.size)
        assertTrue(root.suppressed[0] is SQLiteException)
        assertEquals("outer boundary unclaim boom", root.suppressed[0].message)
        assertTrue(
            "erro de unclaim deve sobreviver ao withContext externo na cadeia de causas",
            thrown.suppressedAnywhere().any { it is SQLiteException && it.message == "outer boundary unclaim boom" },
        )
    }

    @Test(timeout = 30_000)
    fun `runObserveWithLabelBlockDelivery attaches notice cancel to root and skips self-suppression on root`() = runBlocking {
        val chat = "wa:" + "b".repeat(64)
        val root = CancellationException("observe root cancel")
        val outer = CancellationException("observe cloned cancel").apply { initCause(root) }
        val secondary = CancellationException("notice secondary cancel")
        val observedLeftWaiting = mutableListOf(chat)
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { 2_000L },
            settings = null,
            onOwnerNotice = { throw secondary },
        )
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                processor.runObserveWithLabelBlockDelivery(
                    observe = {
                        job.cancel(root)
                        throw outer
                    },
                    observedLeftWaiting = observedLeftWaiting,
                    labelBlockedClientId = { null },
                    labelBlockedConfirmations = { emptyList() },
                )
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        job.start()
        job.join()

        assertSame(outer, caught.get())
        assertEquals(1, root.suppressed.size)
        assertSame(secondary, root.suppressed[0])
        assertTrue(outer.suppressed.isEmpty())
        assertTrue(observedLeftWaiting.isEmpty())

        // Quando o erro secundário é o próprio root da cadeia clonada, não lança IllegalArgumentException.
        val rootSelf = CancellationException("observe root self")
        val outerSelf = CancellationException("observe cloned self").apply { initCause(rootSelf) }
        val selfLeftWaiting = mutableListOf(chat)
        val selfProcessor = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { 2_000L },
            settings = null,
            onOwnerNotice = { throw rootSelf },
        )
        val caughtSelf = AtomicReference<Throwable?>(null)
        lateinit var selfJob: Job
        selfJob = launch(start = CoroutineStart.LAZY) {
            try {
                selfProcessor.runObserveWithLabelBlockDelivery(
                    observe = {
                        selfJob.cancel(rootSelf)
                        throw outerSelf
                    },
                    observedLeftWaiting = selfLeftWaiting,
                    labelBlockedClientId = { null },
                    labelBlockedConfirmations = { emptyList() },
                )
            } catch (error: Throwable) {
                caughtSelf.set(error)
                throw error
            }
        }
        selfJob.start()
        selfJob.join()

        assertSame(outerSelf, caughtSelf.get())
        assertTrue(rootSelf.suppressed.isEmpty())
        assertTrue(outerSelf.suppressed.isEmpty())
        assertTrue(selfLeftWaiting.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `returnToRobot post-commit error survives DataMaintenanceLock withContext on cancellation root`() = runBlocking {
        val chat = "wa:" + "c".repeat(64)
        seedHumanGroup(chat, noticeId = "reply:rtr-n", partnerId = "reply:rtr-c")
        val root = CancellationException("rtr post-commit cancel")
        val postError = IllegalStateException("leftWaiting boom")
        val bindings = ConversationBindings(
            db = db,
            onLeftWaiting = { throw postError },
        )
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                bindings.returnToRobot(chat, requireWaitingForBarber = true, now = 2_000L)
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        afterExclusiveCommitOnce.set { job.cancel(root) }
        job.start()
        job.join()

        assertTrue(job.isCancelled)
        assertNull("hook pós-commit do returnToRobot deve ter disparado", afterExclusiveCommitOnce.get())
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is CancellationException)
        assertEquals(1, root.suppressed.size)
        assertSame(postError, root.suppressed[0])
        assertTrue(
            "erro no postCommit deve sobreviver ao withContext de DataMaintenanceLock",
            thrown.suppressedAnywhere().any { it === postError },
        )

        // Também cobre job.cancel() sem causa explícita (JobCancellationException clonada via CopyableThrowable).
        val chatNoCause = "wa:" + "d".repeat(64)
        seedHumanGroup(chatNoCause, noticeId = "reply:rtr-nc-n", partnerId = "reply:rtr-nc-c")
        val postErrorNoCause = IllegalStateException("leftWaiting boom no-cause")
        val bindingsNoCause = ConversationBindings(
            db = db,
            onLeftWaiting = { throw postErrorNoCause },
        )
        val caughtNoCause = AtomicReference<Throwable?>(null)
        lateinit var jobNoCause: Job
        jobNoCause = launch(start = CoroutineStart.LAZY) {
            try {
                bindingsNoCause.returnToRobot(chatNoCause, requireWaitingForBarber = true, now = 3_000L)
            } catch (error: Throwable) {
                caughtNoCause.set(error)
                throw error
            }
        }
        afterExclusiveCommitOnce.set { jobNoCause.cancel() }
        jobNoCause.start()
        jobNoCause.join()

        assertTrue(jobNoCause.isCancelled)
        assertNull("hook pós-commit do returnToRobot deve ter disparado", afterExclusiveCommitOnce.get())
        val thrownNoCause = requireNotNull(caughtNoCause.get())
        assertTrue(thrownNoCause is CancellationException)
        assertTrue(
            "erro no postCommit deve sobreviver em JobCancellationException sem causa explícita",
            thrownNoCause.suppressedAnywhere().any { it === postErrorNoCause },
        )
    }
}
