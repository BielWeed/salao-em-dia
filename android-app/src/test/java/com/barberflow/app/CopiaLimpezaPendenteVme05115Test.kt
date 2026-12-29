package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
 * Regressão do lote 0.5.115: [CopiaLimpezaPendente] e [reconciliarLimpezaPendenteCopia]
 * preservam o tratamento de melhor esforço para falhas comuns, mas precisam relançar
 * [VirtualMachineError] (ex.: [OutOfMemoryError]) sem apagar sentinelas pendentes nem
 * engolir o erro fatal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CopiaLimpezaPendenteVme05115Test {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private class HookState {
        val reconcileWritableCalls = AtomicInteger(0)
        val vacuumCalls = AtomicInteger(0)
        val checkpointCalls = AtomicInteger(0)
        val deleteSingleKeyCalls = AtomicInteger(0)
        val deleteRoboCutoffCalls = AtomicInteger(0)
        val onReconcileWritable = AtomicReference<(() -> Unit)?>(null)
        val onVacuum = AtomicReference<(() -> Unit)?>(null)
        val onCheckpoint = AtomicReference<(() -> Unit)?>(null)
        val onDeleteSingleKey = AtomicReference<((String) -> Unit)?>(null)
        val onDeleteRoboCutoff = AtomicReference<(() -> Unit)?>(null)

        fun reset() {
            reconcileWritableCalls.set(0)
            vacuumCalls.set(0)
            checkpointCalls.set(0)
            deleteSingleKeyCalls.set(0)
            deleteRoboCutoffCalls.set(0)
            onReconcileWritable.set(null)
            onVacuum.set(null)
            onCheckpoint.set(null)
            onDeleteSingleKey.set(null)
            onDeleteRoboCutoff.set(null)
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
                    val isReconcileWritableCaller = if (
                        state.onReconcileWritable.get() != null &&
                        DataMaintenanceLock.isMaintenanceActive
                    ) {
                        val frames = Thread.currentThread().stackTrace
                        frames.any {
                            it.className == "com.barberflow.app.CopiaLimpezaPendenteKt" ||
                                it.className.startsWith("com.barberflow.app.CopiaLimpezaPendenteKt$")
                        } && frames.none {
                            it.className.startsWith("androidx.room.") ||
                                it.className.endsWith("_Impl")
                        }
                    } else {
                        false
                    }
                    if (isReconcileWritableCaller) {
                        state.reconcileWritableCalls.incrementAndGet()
                        state.onReconcileWritable.get()?.invoke()
                    }
                    wrapped(delegate.writableDatabase)
                }
                "getReadableDatabase" -> wrapped(delegate.readableDatabase)
                "toString" -> "CopiaLimpezaPendenteVme05115OpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase, state: HookState): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when {
                method.name == "execSQL" && args != null && args.size == 1 && args[0] == "VACUUM" -> {
                    state.vacuumCalls.incrementAndGet()
                    state.onVacuum.get()?.invoke()
                    invokeTarget(delegate, method, args)
                }
                method.name == "query" && args != null && args.size == 1 && args[0] == "PRAGMA wal_checkpoint(TRUNCATE)" -> {
                    state.checkpointCalls.incrementAndGet()
                    state.onCheckpoint.get()?.invoke()
                    invokeTarget(delegate, method, args)
                }
                method.name == "execSQL" &&
                    args != null &&
                    args.size == 2 &&
                    args[0] == "DELETE FROM inbound_events WHERE eventKey = ?" -> {
                    val key = (args[1] as? Array<*>)?.firstOrNull() as? String
                    if (key != null) {
                        state.deleteSingleKeyCalls.incrementAndGet()
                        state.onDeleteSingleKey.get()?.invoke(key)
                    }
                    invokeTarget(delegate, method, args)
                }
                method.name == "execSQL" &&
                    args != null &&
                    args.size == 2 &&
                    args[0] == "DELETE FROM inbound_events WHERE eventKey IN (?, ?)" -> {
                    state.deleteRoboCutoffCalls.incrementAndGet()
                    state.onDeleteRoboCutoff.get()?.invoke()
                    invokeTarget(delegate, method, args)
                }
                method.name == "toString" -> "CopiaLimpezaPendenteVme05115Database"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    private fun Throwable.hasMessageInChain(expected: String): Boolean =
        generateSequence(this) { it.cause }.any { it.message == expected }

    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia propaga OutOfMemoryError no writableDatabase sem apagar danificados`() =
        withHookedDatabase { db, state ->
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            val resetCalls = AtomicInteger(0)
            val hook: () -> Unit = { resetCalls.incrementAndGet() }
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
            DataMaintenanceLock.addMaintenanceHook(hook)
            state.onReconcileWritable.set { throw OutOfMemoryError("oom-reconcile-writable") }
            try {
                try {
                    reconciliarLimpezaPendenteCopia(context, db)
                    fail("reconciliarLimpezaPendenteCopia deveria propagar OutOfMemoryError de writableDatabase")
                } catch (oom: OutOfMemoryError) {
                    assertTrue(
                        "mensagem esperada na cadeia: ${oom.message}",
                        oom.hasMessageInChain("oom-reconcile-writable"),
                    )
                }
            } finally {
                state.onReconcileWritable.set(null)
                DataMaintenanceLock.removeMaintenanceHook(hook)
            }

            assertEquals(1, state.reconcileWritableCalls.get())
            assertEquals(0, state.vacuumCalls.get())
            assertEquals(0, state.checkpointCalls.get())
            assertFalse("trava de manutenção deve ser liberada", DataMaintenanceLock.isMaintenanceActive)
            assertTrue(
                "maintenanceEpoch deve avançar quando VirtualMachineError interrompe a reconciliação",
                DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
            )
            assertEquals(1, resetCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )
        }

    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia propaga OutOfMemoryError no VACUUM sem apagar danificados`() =
        withHookedDatabase { db, state ->
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            val resetCalls = AtomicInteger(0)
            val hook: () -> Unit = { resetCalls.incrementAndGet() }
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
            DataMaintenanceLock.addMaintenanceHook(hook)
            state.onVacuum.set { throw OutOfMemoryError("oom-reconcile-vacuum") }
            try {
                try {
                    reconciliarLimpezaPendenteCopia(context, db)
                    fail("reconciliarLimpezaPendenteCopia deveria propagar OutOfMemoryError do VACUUM")
                } catch (oom: OutOfMemoryError) {
                    assertTrue(
                        "mensagem esperada na cadeia: ${oom.message}",
                        oom.hasMessageInChain("oom-reconcile-vacuum"),
                    )
                }
            } finally {
                state.onVacuum.set(null)
                DataMaintenanceLock.removeMaintenanceHook(hook)
            }

            assertEquals(1, state.vacuumCalls.get())
            assertEquals(0, state.checkpointCalls.get())
            assertFalse("trava de manutenção deve ser liberada", DataMaintenanceLock.isMaintenanceActive)
            assertTrue(
                "maintenanceEpoch deve avançar quando VirtualMachineError interrompe o VACUUM",
                DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
            )
            assertEquals(1, resetCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )

            // Falha operacional comum continua em melhor esforço e conclui a limpeza da chave.
            state.onVacuum.set { throw IllegalStateException("falha comum no vacuum") }
            try {
                assertTrue(reconciliarLimpezaPendenteCopia(context, db))
            } finally {
                state.onVacuum.set(null)
            }
            assertEquals(2, state.vacuumCalls.get())
            assertEquals(1, state.checkpointCalls.get())
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
        }

    @Test(timeout = 30_000)
    fun `reconciliarLimpezaPendenteCopia propaga OutOfMemoryError no wal_checkpoint sem apagar danificados`() =
        withHookedDatabase { db, state ->
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            val resetCalls = AtomicInteger(0)
            val hook: () -> Unit = { resetCalls.incrementAndGet() }
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
            DataMaintenanceLock.addMaintenanceHook(hook)
            state.onCheckpoint.set { throw OutOfMemoryError("oom-reconcile-checkpoint") }
            try {
                try {
                    reconciliarLimpezaPendenteCopia(context, db)
                    fail("reconciliarLimpezaPendenteCopia deveria propagar OutOfMemoryError do wal_checkpoint")
                } catch (oom: OutOfMemoryError) {
                    assertTrue(
                        "mensagem esperada na cadeia: ${oom.message}",
                        oom.hasMessageInChain("oom-reconcile-checkpoint"),
                    )
                }
            } finally {
                state.onCheckpoint.set(null)
                DataMaintenanceLock.removeMaintenanceHook(hook)
            }

            assertEquals(1, state.vacuumCalls.get())
            assertEquals(1, state.checkpointCalls.get())
            assertFalse("trava de manutenção deve ser liberada", DataMaintenanceLock.isMaintenanceActive)
            assertTrue(
                "maintenanceEpoch deve avançar quando VirtualMachineError interrompe o wal_checkpoint",
                DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
            )
            assertEquals(1, resetCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )
        }

    @Test(timeout = 30_000)
    fun `apagarChaveBestEffort propaga OutOfMemoryError sem apagar copia_limpeza danificados`() =
        withHookedDatabase { db, state ->
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            state.onDeleteSingleKey.set { key ->
                if (key == CopiaLimpezaPendente.CHAVE_DANIFICADOS) {
                    throw OutOfMemoryError("oom-apagar-chave")
                }
            }
            try {
                try {
                    CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_DANIFICADOS)
                    fail("apagarChaveBestEffort deveria propagar OutOfMemoryError")
                } catch (oom: OutOfMemoryError) {
                    assertTrue(
                        "mensagem esperada na cadeia: ${oom.message}",
                        oom.hasMessageInChain("oom-apagar-chave"),
                    )
                }
            } finally {
                state.onDeleteSingleKey.set(null)
            }

            assertEquals(1, state.deleteSingleKeyCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )

            // Falha comum continua absorvida em melhor esforço.
            state.onDeleteSingleKey.set { key ->
                if (key == CopiaLimpezaPendente.CHAVE_DANIFICADOS) {
                    throw IllegalStateException("falha comum ao apagar chave")
                }
            }
            try {
                CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_DANIFICADOS)
            } finally {
                state.onDeleteSingleKey.set(null)
            }
            assertEquals(2, state.deleteSingleKeyCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )

            CopiaLimpezaPendente.apagarChaveBestEffort(db, CopiaLimpezaPendente.CHAVE_DANIFICADOS)
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
        }

    @Test(timeout = 30_000)
    fun `dispensarPendenciaRobo propaga OutOfMemoryError e desfaz transacao preservando pendente`() =
        withHookedDatabase { db, state ->
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_SENTINELA, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            state.onDeleteRoboCutoff.set { throw OutOfMemoryError("oom-dispensar-robo-pendente") }
            try {
                try {
                    CopiaLimpezaPendente.dispensarPendenciaRobo(db)
                    fail("dispensarPendenciaRobo deveria propagar OutOfMemoryError")
                } catch (oom: OutOfMemoryError) {
                    assertTrue(
                        "mensagem esperada na cadeia: ${oom.message}",
                        oom.hasMessageInChain("oom-dispensar-robo-pendente"),
                    )
                }
            } finally {
                state.onDeleteRoboCutoff.set(null)
            }

            assertEquals(1, state.deleteRoboCutoffCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA),
            )
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))

            // Sem erro fatal, a expansão preserva danificados e encaixe e dispensa robo e cutoff.
            CopiaLimpezaPendente.dispensarPendenciaRobo(db)
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_SENTINELA))
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE),
            )
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
            assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        }

    @Test(timeout = 30_000)
    fun `dispensarPendenciaRobo propaga OutOfMemoryError preservando chaves filhas existentes`() =
        withHookedDatabase { db, state ->
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_DANIFICADOS, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_ENCAIXE, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_CUTOFF, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            db.dao().insertEvent(
                InboundEventEntity(CopiaLimpezaPendente.CHAVE_ROBO, CopiaLimpezaPendente.SENTINELA_ERASE),
            )
            state.onDeleteRoboCutoff.set { throw OutOfMemoryError("oom-dispensar-robo-chaves") }
            try {
                try {
                    CopiaLimpezaPendente.dispensarPendenciaRobo(db)
                    fail("dispensarPendenciaRobo deveria propagar OutOfMemoryError")
                } catch (oom: OutOfMemoryError) {
                    assertTrue(
                        "mensagem esperada na cadeia: ${oom.message}",
                        oom.hasMessageInChain("oom-dispensar-robo-chaves"),
                    )
                }
            } finally {
                state.onDeleteRoboCutoff.set(null)
            }

            assertEquals(1, state.deleteRoboCutoffCalls.get())
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS),
            )
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE),
            )
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF),
            )
            assertEquals(
                CopiaLimpezaPendente.SENTINELA_ERASE,
                db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO),
            )
        }
}
