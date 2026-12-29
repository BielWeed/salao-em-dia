package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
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
 * Regressão do lote 0.5.116: em [ConversationBindings] (`runCommittedTransaction`),
 * [VirtualMachineError] lançado em `postCommit` após cancelamento pós-commit precisa
 * propagar diretamente (sem ser engolido como suprimida em [CancellationException]),
 * preservando o commit no banco e mantendo `Exception`/`AssertionError` como suprimidas.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationBindingsVme05116Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val afterExclusiveCommitOnce = AtomicReference<(() -> Unit)?>(null)
    private lateinit var db: AppDatabase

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
                "toString" -> "ConversationBindings05116OpenHelper"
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
                "toString" -> "ConversationBindings05116Database"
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
                "toString" -> "ConversationBindings05116CancelPendingOutboxStatement"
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

    private suspend fun seedHumanGroup(chatId: String, noticeId: String) {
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
                body = "Ja avisei a equipe.",
                deduplicationKey = HumanWaiting.handoffKey(chatId, 1_000L, "ev-n"),
                state = "PENDING",
                attempts = 0,
            ),
        )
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
    fun `runCommittedTransaction propaga OutOfMemoryError em postCommit apos cancelamento pos-commit`() = runBlocking {
        val chat = "wa:" + "1".repeat(64)
        val noticeId = "reply:vme-rtr-1"
        seedHumanGroup(chat, noticeId)
        val root = CancellationException("rtr post-commit cancel")
        val boom = OutOfMemoryError("leftWaiting oom")
        val bindings = ConversationBindings(
            db = db,
            onLeftWaiting = { throw boom },
        )
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                bindings.returnToRobot(chat, requireWaitingForBarber = true, now = 2_000L)
            } catch (error: Throwable) {
                caught.set(error)
                if (error is CancellationException) throw error
            }
        }
        afterExclusiveCommitOnce.set { job.cancel(root) }
        job.start()
        job.join()

        assertNull("hook pos-commit deve ter disparado", afterExclusiveCommitOnce.get())
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is OutOfMemoryError)
        assertSame(boom, thrown)
        assertFalse(thrown is CancellationException)
        assertTrue(root.suppressed.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage(noticeId)?.state)
        assertNull(db.dao().conversation(chat))
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
    }

    @Test(timeout = 30_000)
    fun `runCommittedTransaction propaga OutOfMemoryError em postCommit apos cancel sem causa`() = runBlocking {
        val chat = "wa:" + "2".repeat(64)
        val noticeId = "reply:vme-rtr-2"
        seedHumanGroup(chat, noticeId)
        val boom = OutOfMemoryError("leftWaiting oom no-cause")
        val bindings = ConversationBindings(
            db = db,
            onLeftWaiting = { throw boom },
        )
        val caught = AtomicReference<Throwable?>(null)
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) {
            try {
                bindings.returnToRobot(chat, requireWaitingForBarber = true, now = 2_500L)
            } catch (error: Throwable) {
                caught.set(error)
                if (error is CancellationException) throw error
            }
        }
        afterExclusiveCommitOnce.set { job.cancel() }
        job.start()
        job.join()

        assertNull("hook pos-commit deve ter disparado", afterExclusiveCommitOnce.get())
        val thrown = requireNotNull(caught.get())
        assertTrue(thrown is OutOfMemoryError)
        assertSame(boom, thrown)
        assertFalse(thrown is CancellationException)
        assertEquals("CANCELLED", db.dao().outboxMessage(noticeId)?.state)
        assertNull(db.dao().conversation(chat))
        assertFalse(requireNotNull(db.dao().messagingBinding(chat)).paused)
    }

    @Test(timeout = 30_000)
    fun `runCommittedTransaction continua embrulhando IllegalStateException e AssertionError como suprimidas`() = runBlocking {
        val chatIse = "wa:" + "3".repeat(64)
        val noticeIse = "reply:vme-rtr-ise"
        seedHumanGroup(chatIse, noticeIse)
        val rootIse = CancellationException("rtr post-commit cancel ise")
        val postIse = IllegalStateException("leftWaiting ise")
        val bindingsIse = ConversationBindings(
            db = db,
            onLeftWaiting = { throw postIse },
        )
        val caughtIse = AtomicReference<Throwable?>(null)
        lateinit var jobIse: Job
        jobIse = launch(start = CoroutineStart.LAZY) {
            try {
                bindingsIse.returnToRobot(chatIse, requireWaitingForBarber = true, now = 3_000L)
            } catch (error: Throwable) {
                caughtIse.set(error)
                throw error
            }
        }
        afterExclusiveCommitOnce.set { jobIse.cancel(rootIse) }
        jobIse.start()
        jobIse.join()

        assertNull(afterExclusiveCommitOnce.get())
        assertTrue(jobIse.isCancelled)
        val thrownIse = requireNotNull(caughtIse.get())
        assertTrue(thrownIse is CancellationException)
        assertEquals(1, rootIse.suppressed.size)
        assertSame(postIse, rootIse.suppressed[0])
        assertTrue(thrownIse.suppressedAnywhere().any { it === postIse })
        assertEquals("CANCELLED", db.dao().outboxMessage(noticeIse)?.state)
        assertNull(db.dao().conversation(chatIse))

        val chatAssert = "wa:" + "4".repeat(64)
        val noticeAssert = "reply:vme-rtr-assert"
        seedHumanGroup(chatAssert, noticeAssert)
        val rootAssert = CancellationException("rtr post-commit cancel assert")
        val postAssert = AssertionError("leftWaiting assertion")
        val bindingsAssert = ConversationBindings(
            db = db,
            onLeftWaiting = { throw postAssert },
        )
        val caughtAssert = AtomicReference<Throwable?>(null)
        lateinit var jobAssert: Job
        jobAssert = launch(start = CoroutineStart.LAZY) {
            try {
                bindingsAssert.returnToRobot(chatAssert, requireWaitingForBarber = true, now = 3_500L)
            } catch (error: Throwable) {
                caughtAssert.set(error)
                throw error
            }
        }
        afterExclusiveCommitOnce.set { jobAssert.cancel(rootAssert) }
        jobAssert.start()
        jobAssert.join()

        assertNull(afterExclusiveCommitOnce.get())
        assertTrue(jobAssert.isCancelled)
        val thrownAssert = requireNotNull(caughtAssert.get())
        assertTrue(thrownAssert is CancellationException)
        assertEquals(1, rootAssert.suppressed.size)
        assertSame(postAssert, rootAssert.suppressed[0])
        assertTrue(thrownAssert.suppressedAnywhere().any { it === postAssert })
        assertEquals("CANCELLED", db.dao().outboxMessage(noticeAssert)?.state)
        assertNull(db.dao().conversation(chatAssert))
    }
}
