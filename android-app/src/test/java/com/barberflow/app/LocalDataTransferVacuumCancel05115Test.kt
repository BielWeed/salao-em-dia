package com.barberflow.app

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.messaging.MessagingSettings
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressão do lote 0.5.115: os passos de manutenção pós-commit em [LocalDataTransfer.erase]
 * (`writableDatabase`, `VACUUM` e `PRAGMA wal_checkpoint(TRUNCATE)`) continuam melhor esforço
 * para falhas operacionais do SQLite, mas precisam relançar [CancellationException] e
 * [VirtualMachineError].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalDataTransferVacuumCancel05115Test {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private class HookState {
        val afterEraseCommit = AtomicBoolean(false)
        val postCommitWritableCalls = AtomicInteger(0)
        val vacuumCalls = AtomicInteger(0)
        val checkpointCalls = AtomicInteger(0)
        val onPostCommitWritable = AtomicReference<(() -> Unit)?>(null)
        val onVacuum = AtomicReference<(() -> Unit)?>(null)
        val onCheckpoint = AtomicReference<(() -> Unit)?>(null)

        fun reset() {
            afterEraseCommit.set(false)
            postCommitWritableCalls.set(0)
            vacuumCalls.set(0)
            checkpointCalls.set(0)
            onPostCommitWritable.set(null)
            onVacuum.set(null)
            onCheckpoint.set(null)
        }
    }

    private fun withHookedDatabase(block: suspend (AppDatabase, HookState) -> Unit) = runBlocking {
        val state = HookState()
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            wrapHelper(delegateFactory.create(config), state)
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(factory)
            .build()
            .also { it.openHelper.writableDatabase }
        try {
            db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
            state.reset()
            block(db, state)
        } finally {
            state.reset()
            db.close()
        }
    }

    private fun wrapHelper(delegate: SupportSQLiteOpenHelper, state: HookState): SupportSQLiteOpenHelper {
        val lock = Any()
        var cachedRaw: SupportSQLiteDatabase? = null
        var cachedWrapped: SupportSQLiteDatabase? = null
        fun wrapped(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (cachedRaw === raw && cachedWrapped != null) {
                cachedWrapped!!
            } else {
                val created = wrapDatabase(raw, state)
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
                "getWritableDatabase" -> {
                    // `db.withTransaction` pode trocar de thread (transactionExecutor -> Dispatchers.IO),
                    // então identificamos o chamador pós-commit pela pilha em LocalDataTransfer fora de androidx.room.
                    val isPostCommitCaller = if (state.afterEraseCommit.get()) {
                        val frames = Thread.currentThread().stackTrace
                        frames.any {
                            it.className == "com.barberflow.app.LocalDataTransfer" ||
                                it.className.startsWith("com.barberflow.app.LocalDataTransfer$")
                        } &&
                            frames.none { it.className.startsWith("androidx.room.") }
                    } else {
                        false
                    }
                    if (isPostCommitCaller) {
                        state.afterEraseCommit.set(false)
                        state.postCommitWritableCalls.incrementAndGet()
                        state.onPostCommitWritable.get()?.invoke()
                    }
                    wrapped(delegate.writableDatabase)
                }
                "getReadableDatabase" -> wrapped(delegate.readableDatabase)
                "toString" -> "LocalDataTransferVacuum05115OpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase, state: HookState): SupportSQLiteDatabase {
        val txSuccessStack = ThreadLocal.withInitial { ArrayDeque<Boolean>() }
        val txSawDelete = ThreadLocal.withInitial { false }
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "beginTransaction",
                "beginTransactionWithListener",
                "beginTransactionNonExclusive",
                "beginTransactionWithListenerNonExclusive",
                -> {
                    val result = invokeTarget(delegate, method, args)
                    val stack = txSuccessStack.get()!!
                    if (stack.isEmpty()) {
                        txSawDelete.set(false)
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
                    invokeTarget(delegate, method, args)
                }
                "endTransaction" -> {
                    val stack = txSuccessStack.get()!!
                    val wasSuccessful = if (stack.isNotEmpty()) stack.pop() else false
                    val isOutermost = stack.isEmpty()
                    val sawDelete = if (isOutermost) {
                        val value = txSawDelete.get() == true
                        txSawDelete.set(false)
                        value
                    } else {
                        false
                    }
                    invokeTarget(delegate, method, args)
                    if (isOutermost && wasSuccessful && sawDelete) {
                        state.afterEraseCommit.set(true)
                    }
                    null
                }
                "execSQL" -> {
                    val sql = args?.firstOrNull() as? String
                    if (sql != null && sql.trimStart().startsWith("DELETE FROM ", ignoreCase = true)) {
                        if (txSuccessStack.get()!!.isNotEmpty()) {
                            txSawDelete.set(true)
                        }
                    }
                    if (args?.size == 1 && sql?.trim().equals("VACUUM", ignoreCase = true)) {
                        state.vacuumCalls.incrementAndGet()
                        state.onVacuum.get()?.invoke()
                    }
                    invokeTarget(delegate, method, args)
                }
                "query" -> {
                    val sql = args?.firstOrNull() as? String
                    if (sql != null && sql.contains("wal_checkpoint(TRUNCATE)", ignoreCase = true)) {
                        state.checkpointCalls.incrementAndGet()
                        state.onCheckpoint.get()?.invoke()
                    }
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "LocalDataTransferVacuum05115Database"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase
    }

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    private fun Throwable.hasMessageInChain(expected: String): Boolean =
        generateSequence(this) { it.cause }.any { it.message == expected }

    @Test
    fun `erase rethrows CancellationException thrown by VACUUM`() = withHookedDatabase { db, state ->
        state.onVacuum.set { throw CancellationException("cancel-vacuum") }

        try {
            LocalDataTransfer(db).erase()
            fail("erase deveria relançar CancellationException em vez de retornar COMPLETE")
        } catch (cancelled: CancellationException) {
            assertTrue(
                "mensagem esperada na cadeia: ${cancelled.message}",
                cancelled.hasMessageInChain("cancel-vacuum"),
            )
        }

        assertEquals(1, state.vacuumCalls.get())
        assertEquals(0, state.checkpointCalls.get())
        assertNull("o DELETE já havia sido confirmado antes do VACUUM", db.dao().client("client"))
    }

    @Test
    fun `erase rethrows CancellationException thrown by post-commit writableDatabase`() = withHookedDatabase { db, state ->
        state.onPostCommitWritable.set { throw CancellationException("cancel-writable") }

        try {
            LocalDataTransfer(db).erase()
            fail("erase deveria relançar CancellationException de writableDatabase")
        } catch (cancelled: CancellationException) {
            assertTrue(
                "mensagem esperada na cadeia: ${cancelled.message}",
                cancelled.hasMessageInChain("cancel-writable"),
            )
        }

        assertEquals(1, state.postCommitWritableCalls.get())
        assertEquals(0, state.vacuumCalls.get())
        assertEquals(0, state.checkpointCalls.get())
        assertNull("o DELETE já havia sido confirmado antes de writableDatabase", db.dao().client("client"))
    }

    @Test
    fun `erase rethrows CancellationException thrown by wal_checkpoint`() = withHookedDatabase { db, state ->
        state.onCheckpoint.set { throw CancellationException("cancel-checkpoint") }

        try {
            LocalDataTransfer(db).erase()
            fail("erase deveria relançar CancellationException de wal_checkpoint")
        } catch (cancelled: CancellationException) {
            assertTrue(
                "mensagem esperada na cadeia: ${cancelled.message}",
                cancelled.hasMessageInChain("cancel-checkpoint"),
            )
        }

        assertEquals(1, state.vacuumCalls.get())
        assertEquals(1, state.checkpointCalls.get())
        assertNull("o DELETE já havia sido confirmado antes do checkpoint", db.dao().client("client"))
    }

    @Test
    fun `erase rethrows VirtualMachineError thrown by VACUUM`() = withHookedDatabase { db, state ->
        state.onVacuum.set { throw OutOfMemoryError("oom-vacuum") }

        try {
            LocalDataTransfer(db).erase()
            fail("erase deveria relançar VirtualMachineError de VACUUM")
        } catch (oom: OutOfMemoryError) {
            assertTrue(
                "mensagem esperada na cadeia: ${oom.message}",
                oom.hasMessageInChain("oom-vacuum"),
            )
        }

        assertEquals(1, state.vacuumCalls.get())
        assertEquals(0, state.checkpointCalls.get())
        assertNull("o DELETE já havia sido confirmado antes do VACUUM", db.dao().client("client"))
    }

    @Test
    fun `erase keeps best effort when VACUUM throws SQLiteException`() = withHookedDatabase { db, state ->
        state.onVacuum.set { throw SQLiteException("database busy") }

        val completion = LocalDataTransfer(db).erase()

        assertEquals(RestoreCompletion.COMPLETE, completion)
        assertEquals(1, state.vacuumCalls.get())
        assertEquals(1, state.checkpointCalls.get())
        assertNull(db.dao().client("client"))
    }

    private fun assertPostCommitVmeKeepsPausedAndResets(
        message: String,
        configure: (HookState) -> Unit,
        assertCounts: (HookState) -> Unit,
    ) = withHookedDatabase { db, state ->
        val messaging = MessagingSettings(context)
        messaging.clearLocalData()
        messaging.operationalEnabled = true
        messaging.paused = false
        val resetCalls = AtomicInteger(0)
        val hook: () -> Unit = { resetCalls.incrementAndGet() }
        val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            configure(state)
            val pause = MaintenancePause(messaging)
            var undoCalls = 0
            var clearCalls = 0
            try {
                eraseAllLocalData(
                    pauseBeforeWrite = pause::pause,
                    undoPauseOnFailure = {
                        undoCalls++
                        pause.undo()
                    },
                    erase = { LocalDataTransfer(db).erase(context) },
                    clearPreferences = {
                        clearCalls++
                        messaging.clearLocalData()
                    },
                )
                fail("eraseAllLocalData deveria propagar OutOfMemoryError pós-commit")
            } catch (oom: OutOfMemoryError) {
                assertTrue(
                    "mensagem esperada na cadeia: ${oom.message}",
                    oom.hasMessageInChain(message),
                )
            }

            assertTrue("robô deve permanecer pausado após VirtualMachineError pós-commit", messaging.paused)
            assertEquals("undoPause não pode rodar em VirtualMachineError", 0, undoCalls)
            assertEquals("clearPreferences não roda quando VirtualMachineError aborta erase", 0, clearCalls)
            assertTrue(
                "markDatabaseUntouched não pode ser chamado (maintenanceEpoch deve avançar)",
                DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
            )
            assertEquals("notifyMaintenanceReset deve rodar uma vez", 1, resetCalls.get())
            assertFalse("trava de manutenção deve ser liberada", DataMaintenanceLock.isMaintenanceActive)
            assertCounts(state)
            assertNull("o DELETE já havia sido confirmado antes da falha", db.dao().client("client"))
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
            messaging.clearLocalData()
        }
    }

    @Test
    fun `eraseAllLocalData keeps robot paused and resets memory on post-commit VirtualMachineError in VACUUM`() =
        assertPostCommitVmeKeepsPausedAndResets(
            message = "oom-after-commit-vacuum",
            configure = { state -> state.onVacuum.set { throw OutOfMemoryError("oom-after-commit-vacuum") } },
            assertCounts = { state ->
                assertEquals(1, state.vacuumCalls.get())
                assertEquals(0, state.checkpointCalls.get())
            },
        )

    @Test
    fun `eraseAllLocalData keeps robot paused and resets memory on post-commit VirtualMachineError in writableDatabase`() =
        assertPostCommitVmeKeepsPausedAndResets(
            message = "oom-after-commit-writable",
            configure = { state -> state.onPostCommitWritable.set { throw OutOfMemoryError("oom-after-commit-writable") } },
            assertCounts = { state ->
                assertEquals(1, state.postCommitWritableCalls.get())
                assertEquals(0, state.vacuumCalls.get())
                assertEquals(0, state.checkpointCalls.get())
            },
        )

    @Test
    fun `eraseAllLocalData keeps robot paused and resets memory on post-commit VirtualMachineError in wal_checkpoint`() =
        assertPostCommitVmeKeepsPausedAndResets(
            message = "oom-after-commit-checkpoint",
            configure = { state -> state.onCheckpoint.set { throw OutOfMemoryError("oom-after-commit-checkpoint") } },
            assertCounts = { state ->
                assertEquals(1, state.vacuumCalls.get())
                assertEquals(1, state.checkpointCalls.get())
            },
        )
}
