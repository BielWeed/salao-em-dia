package com.barberflow.app.data

import com.barberflow.app.RestoreCompletion
import com.barberflow.app.eraseAllLocalData
import com.barberflow.app.validateAndRestoreWithCompletion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DataMaintenanceLockTest {

    @Test(timeout = 30_000)
    fun `withMaintenance marks active and makes withProcessingIfIdle discard without running`() = runBlocking {
        withTimeout(10_000) {
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
            val enteredMaintenance = CompletableDeferred<Unit>()
            val releaseMaintenance = CompletableDeferred<Unit>()
            val processingRan = AtomicBoolean(false)

            val maintenanceJob = async(Dispatchers.IO) {
                DataMaintenanceLock.withMaintenance {
                    assertTrue(DataMaintenanceLock.isMaintenanceActive)
                    enteredMaintenance.complete(Unit)
                    releaseMaintenance.await()
                    "done"
                }
            }

            enteredMaintenance.await()
            assertTrue(DataMaintenanceLock.isMaintenanceActive)
            val skipped = DataMaintenanceLock.withProcessingIfIdle {
                processingRan.set(true)
                "processed"
            }
            assertNull("Processamento durante manutenção deve ser descartado", skipped)
            assertFalse("Bloco de processamento não pode rodar durante manutenção", processingRan.get())

            releaseMaintenance.complete(Unit)
            assertEquals("done", maintenanceJob.await())
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            val after = DataMaintenanceLock.withProcessingIfIdle {
                processingRan.set(true)
                "processed"
            }
            assertEquals("processed", after)
            assertTrue(processingRan.get())
        }
    }

    @Test(timeout = 30_000)
    fun `withMaintenance waits for active processing to finish and allows same-coroutine reentrancy`() = runBlocking {
        withTimeout(10_000) {
            val processingEntered = CompletableDeferred<Unit>()
            val releaseProcessing = CompletableDeferred<Unit>()
            val maintenanceEntered = AtomicBoolean(false)
            val order = mutableListOf<String>()

            val processingJob = async(Dispatchers.IO) {
                DataMaintenanceLock.withProcessingIfIdle {
                    processingEntered.complete(Unit)
                    releaseProcessing.await()
                    synchronized(order) { order += "processing-end" }
                    "ok"
                }
            }

            processingEntered.await()

            val maintenanceJob = async(Dispatchers.IO) {
                DataMaintenanceLock.withMaintenance {
                    maintenanceEntered.set(true)
                    synchronized(order) { order += "maintenance-start" }
                    // Reentrância na mesma corrotina não pode dar deadlock.
                    DataMaintenanceLock.withMaintenance {
                        synchronized(order) { order += "maintenance-nested" }
                    }
                    "maintained"
                }
            }

            // Aguarda até o sinal de manutenção ficar ativo antes de liberar o processamento em andamento.
            var tries = 0
            while (!DataMaintenanceLock.isMaintenanceActive && tries++ < 200) {
                Thread.sleep(5)
            }
            assertTrue(DataMaintenanceLock.isMaintenanceActive)
            assertFalse("Manutenção não pode entrar enquanto o processamento ainda segura o mutex", maintenanceEntered.get())

            releaseProcessing.complete(Unit)
            assertEquals("ok", processingJob.await())
            assertEquals("maintained", maintenanceJob.await())
            assertEquals(listOf("processing-end", "maintenance-start", "maintenance-nested"), order)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        }
    }

    // ---------- caca G5: so uma troca de dados que de fato aconteceu zera a memoria do robo ----------

    /** Roda [body] com um ouvinte da manutencao e devolve o resultado (ou a falha) e quantas vezes a memoria do robo foi zerada. */
    private suspend fun <T> withResetCount(body: suspend () -> T): Pair<Result<T>, Int> {
        val resets = AtomicInteger(0)
        val hook: () -> Unit = { resets.incrementAndGet() }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            val result = runCatching { body() }
            return result to resets.get()
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }

    @Test(timeout = 30_000)
    fun `caca G5 - restore that fails before writing leaves the robot memory alone and undoes the pause`() = runBlocking {
        var undone = 0
        val (result, resets) = withResetCount {
            validateAndRestoreWithCompletion(
                prepare = { "validada" },
                pauseBeforeWrite = {},
                restore = { throw IllegalStateException("disco cheio") },
                clearPreferences = {},
                undoPauseOnFailure = { undone++ },
            )
        }
        assertTrue("a falha tem que subir ao chamador", result.exceptionOrNull() is IllegalStateException)
        assertEquals("o banco nao mudou: a memoria do robo (fala da dona, espera, janela cega) continua valendo", 0, resets)
        assertEquals(1, undone)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test(timeout = 30_000)
    fun `caca G5 - restore that completes resets the robot memory once`() = runBlocking {
        val (result, resets) = withResetCount {
            validateAndRestoreWithCompletion(
                prepare = { "validada" },
                pauseBeforeWrite = {},
                restore = { RestoreCompletion.COMPLETE },
                clearPreferences = {},
            )
        }
        assertEquals(RestoreCompletion.COMPLETE, result.getOrNull())
        assertEquals(1, resets)
    }

    @Test(timeout = 30_000)
    fun `caca G5 - restore committed but preferences cleanup failed still resets the robot memory`() = runBlocking {
        val (result, resets) = withResetCount {
            validateAndRestoreWithCompletion(
                prepare = { "validada" },
                pauseBeforeWrite = {},
                restore = { RestoreCompletion.COMPLETE },
                clearPreferences = { throw IllegalStateException("preferencias presas") },
            )
        }
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result.getOrNull())
        assertEquals("o banco ja foi trocado", 1, resets)
    }

    @Test(timeout = 30_000)
    fun `caca G5 - erase that fails before deleting leaves the robot memory alone and a completed erase resets it`() = runBlocking {
        val (failed, failedResets) = withResetCount {
            eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { throw IllegalStateException("banco ocupado") },
                clearPreferences = {},
            )
        }
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
        assertEquals(0, failedResets)

        val (done, doneResets) = withResetCount {
            eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { RestoreCompletion.COMPLETE },
                clearPreferences = {},
            )
        }
        assertEquals(RestoreCompletion.COMPLETE, done.getOrNull())
        assertEquals(1, doneResets)
    }

    @Test(timeout = 30_000)
    fun `caca G5 - cancellation in the middle of the swap still resets because nobody knows how far it went`() = runBlocking {
        var undone = 0
        val (result, resets) = withResetCount {
            validateAndRestoreWithCompletion(
                prepare = { "validada" },
                pauseBeforeWrite = {},
                restore = { throw CancellationException("cancelada no meio") },
                clearPreferences = {},
                undoPauseOnFailure = { undone++ },
            )
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(1, resets)
        assertEquals("cancelamento nao desfaz a pausa (robo pausado e o lado seguro)", 0, undone)
    }

    @Test(timeout = 30_000)
    fun `withProcessingIfIdle allows same-coroutine reentrancy without deadlock`() = runBlocking {
        withTimeout(5_000) {
            val result = DataMaintenanceLock.withProcessingIfIdle {
                DataMaintenanceLock.withProcessingIfIdle { "reentrant-ok" }
            }
            assertEquals("reentrant-ok", result)
        }
    }

    @Test(timeout = 30_000)
    fun `caca G5 - a failure nobody declared as before the swap keeps resetting`() = runBlocking {
        val (result, resets) = withResetCount {
            DataMaintenanceLock.withMaintenance { throw IllegalStateException("falha sem declaracao") }
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(1, resets)
    }

    @Test(timeout = 30_000)
    fun `withMaintenance inside withProcessingIfIdle fails immediately without changing isMaintenanceActive`() = runBlocking {
        withTimeout(5_000) {
            var maintenanceBlockRan = false
            val (result, resets) = withResetCount {
                DataMaintenanceLock.withProcessingIfIdle {
                    assertFalse(DataMaintenanceLock.isMaintenanceActive)
                    DataMaintenanceLock.withMaintenance {
                        maintenanceBlockRan = true
                    }
                }
            }
            val error = result.exceptionOrNull()
            assertTrue(
                "withMaintenance dentro de withProcessingIfIdle deve falhar com IllegalStateException",
                error is IllegalStateException,
            )
            assertTrue(
                "mensagem deve apontar o aninhamento proibido: ${error?.message}",
                error?.message?.contains("withProcessingIfIdle") == true,
            )
            assertFalse("bloco de manutenção não pode executar", maintenanceBlockRan)
            assertFalse("isMaintenanceActive não deve permanecer ligado", DataMaintenanceLock.isMaintenanceActive)
            assertEquals("não deve disparar reset de manutenção", 0, resets)
            assertEquals("after-ok", DataMaintenanceLock.withProcessingIfIdle { "after-ok" })
        }
    }
}
