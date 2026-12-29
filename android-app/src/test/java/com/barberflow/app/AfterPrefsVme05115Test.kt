package com.barberflow.app

import com.barberflow.app.data.DataMaintenanceLock
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Regressão do lote 0.5.115: [VirtualMachineError] em `afterPreferencesAttempt`
 * propaga em [validateAndRestoreWithCompletion] e [eraseAllLocalData] sem desfazer
 * a pausa nem suprimir o reset de manutenção, enquanto demais falhas pós-passo
 * continuam absorvidas e `OutOfMemoryError` em `clearPreferences` continua virando
 * [RestoreCompletion.PREFERENCES_CLEANUP_PENDING].
 */
class AfterPrefsVme05115Test {

    private fun Throwable.hasMessageInChain(expected: String): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = this
        while (current != null && visited.add(current)) {
            if (current.message == expected) return true
            current = current.cause
        }
        return false
    }

    @Test(timeout = 30_000)
    fun `validateAndRestoreWithCompletion propaga OutOfMemoryError em afterPreferencesAttempt sem perder demais contratos`() = runBlocking {
        val resetCalls = AtomicInteger(0)
        val hook: () -> Unit = { resetCalls.incrementAndGet() }
        val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            var undoCalls = 0
            var clearCalls = 0
            var activeInsideAfter: Boolean? = null
            var receivedCompletion: RestoreCompletion? = null
            try {
                validateAndRestoreWithCompletion(
                    prepare = { "validated" },
                    pauseBeforeWrite = {},
                    restore = { RestoreCompletion.COMPLETE },
                    clearPreferences = { clearCalls++ },
                    undoPauseOnFailure = { undoCalls++ },
                    afterPreferencesAttempt = { completion ->
                        activeInsideAfter = DataMaintenanceLock.isMaintenanceActive
                        receivedCompletion = completion
                        throw OutOfMemoryError("oom-after-prefs-restore")
                    },
                )
                fail("validateAndRestoreWithCompletion deveria propagar OutOfMemoryError de afterPreferencesAttempt")
            } catch (oom: OutOfMemoryError) {
                assertTrue(
                    "mensagem esperada na cadeia: ${oom.message}",
                    oom.hasMessageInChain("oom-after-prefs-restore"),
                )
            }
            assertEquals(1, clearCalls)
            assertEquals(RestoreCompletion.COMPLETE, receivedCompletion)
            assertEquals(true, activeInsideAfter)
            assertEquals("undoPause não pode rodar em VirtualMachineError pós-commit", 0, undoCalls)
            assertTrue(
                "maintenanceEpoch deve avançar quando afterPreferencesAttempt propaga VirtualMachineError",
                DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
            )
            assertEquals("notifyMaintenanceReset deve rodar uma vez", 1, resetCalls.get())
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            for (nonVmFailure in listOf(
                IllegalStateException("falha-after-restore"),
                AssertionError("erro-nao-vme-after-restore"),
            )) {
                val result = validateAndRestoreWithCompletion(
                    prepare = { "validated" },
                    pauseBeforeWrite = {},
                    restore = { RestoreCompletion.COMPLETE },
                    clearPreferences = {},
                    undoPauseOnFailure = { undoCalls++ },
                    afterPreferencesAttempt = { throw nonVmFailure },
                )
                assertEquals(RestoreCompletion.COMPLETE, result)
                assertEquals(0, undoCalls)
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            }

            var completionOnClearOom: RestoreCompletion? = null
            val pending = validateAndRestoreWithCompletion(
                prepare = { "validated" },
                pauseBeforeWrite = {},
                restore = { RestoreCompletion.COMPLETE },
                clearPreferences = { throw OutOfMemoryError("oom-clear-restore") },
                undoPauseOnFailure = { undoCalls++ },
                afterPreferencesAttempt = { completion -> completionOnClearOom = completion },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, pending)
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, completionOnClearOom)
            assertEquals(0, undoCalls)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }

    @Test(timeout = 30_000)
    fun `eraseAllLocalData propaga OutOfMemoryError em afterPreferencesAttempt sem perder demais contratos`() = runBlocking {
        val resetCalls = AtomicInteger(0)
        val hook: () -> Unit = { resetCalls.incrementAndGet() }
        val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            var undoCalls = 0
            var clearCalls = 0
            var afterEraseCalls = 0
            var activeInsideAfter: Boolean? = null
            var receivedCompletion: RestoreCompletion? = null
            try {
                eraseAllLocalData(
                    pauseBeforeWrite = {},
                    erase = { RestoreCompletion.COMPLETE },
                    clearPreferences = { clearCalls++ },
                    undoPauseOnFailure = { undoCalls++ },
                    afterErase = { afterEraseCalls++ },
                    afterPreferencesAttempt = { completion ->
                        activeInsideAfter = DataMaintenanceLock.isMaintenanceActive
                        receivedCompletion = completion
                        throw OutOfMemoryError("oom-after-prefs-erase")
                    },
                )
                fail("eraseAllLocalData deveria propagar OutOfMemoryError de afterPreferencesAttempt")
            } catch (oom: OutOfMemoryError) {
                assertTrue(
                    "mensagem esperada na cadeia: ${oom.message}",
                    oom.hasMessageInChain("oom-after-prefs-erase"),
                )
            }
            assertEquals(1, clearCalls)
            assertEquals(RestoreCompletion.COMPLETE, receivedCompletion)
            assertEquals(true, activeInsideAfter)
            assertEquals("afterErase não deve rodar quando afterPreferencesAttempt propaga VirtualMachineError", 0, afterEraseCalls)
            assertEquals("undoPause não pode rodar em VirtualMachineError pós-commit", 0, undoCalls)
            assertTrue(
                "maintenanceEpoch deve avançar quando afterPreferencesAttempt propaga VirtualMachineError",
                DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
            )
            assertEquals("notifyMaintenanceReset deve rodar uma vez", 1, resetCalls.get())
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            var absorbedAfterEraseCalls = 0
            for (nonVmFailure in listOf(
                IllegalStateException("falha-after-erase"),
                AssertionError("erro-nao-vme-after-erase"),
            )) {
                val result = eraseAllLocalData(
                    pauseBeforeWrite = {},
                    erase = { RestoreCompletion.COMPLETE },
                    clearPreferences = {},
                    undoPauseOnFailure = { undoCalls++ },
                    afterErase = { absorbedAfterEraseCalls++ },
                    afterPreferencesAttempt = { throw nonVmFailure },
                )
                assertEquals(RestoreCompletion.COMPLETE, result)
                assertEquals(0, undoCalls)
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            }
            assertEquals(2, absorbedAfterEraseCalls)

            var completionOnClearOom: RestoreCompletion? = null
            var clearOomAfterEraseCalls = 0
            val pending = eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { RestoreCompletion.COMPLETE },
                clearPreferences = { throw OutOfMemoryError("oom-clear-erase") },
                undoPauseOnFailure = { undoCalls++ },
                afterErase = { clearOomAfterEraseCalls++ },
                afterPreferencesAttempt = { completion -> completionOnClearOom = completion },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, pending)
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, completionOnClearOom)
            assertEquals(1, clearOomAfterEraseCalls)
            assertEquals(0, undoCalls)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }
}
