package com.barberflow.app

import com.barberflow.app.data.DataMaintenanceLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RestoreCompletionTest {
    @Test fun `preference failure after restore reports committed data`() = runBlocking {
        var restored = false
        val result = restoreThenClearPreferences(
            restore = { restored = true },
            clearPreferences = { check(restored); error("Local storage failed") }
        )
        assertTrue(restored)
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
    }

    @Test fun `restore failure preserves failure and never clears preferences`() = runBlocking {
        val original = IllegalArgumentException("Invalid backup")
        var cleared = false
        val result = runCatching { restoreThenClearPreferences({ throw original }, { cleared = true }) }
        // The maintenance lock runs the work in withContext, so coroutine stack-trace recovery may hand back a copy.
        val failure = result.exceptionOrNull()
        assertEquals(original::class, failure!!::class)
        assertEquals(original.message, failure.message)
        assertFalse(cleared)
    }

    @Test fun `success clears preferences after restoration`() = runBlocking {
        val effects = mutableListOf<String>()
        val result = restoreThenClearPreferences({ effects += "restore" }, { effects += "clear" })
        assertEquals(listOf("restore", "clear"), effects)
        assertEquals(RestoreCompletion.COMPLETE, result)
    }

    @Test fun `cancellation is not converted to a cleanup warning`() = runBlocking {
        val cancelled = CancellationException("Stopped")
        val failure = runCatching { restoreThenClearPreferences({}, { throw cancelled }) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancelled.message, failure!!.message)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `restoreThenClearPreferences keeps maintenance lock active across restore and preference cleanup`() = runBlocking {
        var activeDuringRestore = false
        var activeDuringClear = false
        val result = restoreThenClearPreferences(
            restore = { activeDuringRestore = DataMaintenanceLock.isMaintenanceActive },
            clearPreferences = { activeDuringClear = DataMaintenanceLock.isMaintenanceActive },
        )
        assertEquals(RestoreCompletion.COMPLETE, result)
        assertTrue(activeDuringRestore)
        assertTrue(activeDuringClear)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `validateAndRestore rejects invalid backup before pausing robot or touching storage`() = runBlocking {
        var paused = false
        var restored = false
        var cleared = false

        val readFailure = BackupValidationException(BackupValidationError.FILE_TOO_LARGE)
        val fromRead = runCatching {
            validateAndRestore(
                readJson = { throw readFailure },
                validate = { fail("validate não deve rodar se leitura já falhou") },
                pauseBeforeWrite = { paused = true },
                restore = { restored = true },
                clearPreferences = { cleared = true },
            )
        }.exceptionOrNull()
        assertSame(readFailure, fromRead)
        assertFalse("Falha na leitura não pode pausar o robô", paused)
        assertFalse(restored)
        assertFalse(cleared)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)

        val validationFailure = BackupValidationException(BackupValidationError.NEWER_APP_VERSION)
        val fromValidation = runCatching {
            validateAndRestore(
                readJson = { "{}" },
                validate = { throw validationFailure },
                pauseBeforeWrite = { paused = true },
                restore = { restored = true },
                clearPreferences = { cleared = true },
            )
        }.exceptionOrNull()
        assertSame(validationFailure, fromValidation)
        assertFalse("Falha na validação não pode pausar o robô", paused)
        assertFalse(restored)
        assertFalse(cleared)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `validateAndRestore validates first then pauses restores and clears under maintenance lock`() = runBlocking {
        val steps = mutableListOf<String>()
        val result = validateAndRestore(
            readJson = {
                assertFalse("Leitura ocorre antes de travar manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "read"
                "{\"ok\":true}"
            },
            validate = {
                assertFalse("Validação ocorre antes de travar manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "validate"
            },
            pauseBeforeWrite = {
                assertTrue("Pausa ocorre dentro da trava de manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "pause"
            },
            restore = {
                assertTrue("Restore ocorre dentro da trava de manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "restore"
            },
            clearPreferences = {
                assertTrue("Limpeza ocorre dentro da trava de manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "clear"
            },
        )
        assertEquals(RestoreCompletion.COMPLETE, result)
        assertEquals(listOf("read", "validate", "pause", "restore", "clear"), steps)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `validateAndRestore single-pass overload prepares once and forwards validated value under lock`() = runBlocking {
        val steps = mutableListOf<String>()
        var prepareCalls = 0
        var received: String? = null
        val result = validateAndRestore(
            prepare = {
                prepareCalls += 1
                assertFalse("Preparação/validação ocorre antes de travar manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "prepare"
                "validated-payload"
            },
            pauseBeforeWrite = {
                assertTrue("Pausa ocorre dentro da trava de manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "pause"
            },
            restore = { value ->
                assertTrue("Restore ocorre dentro da trava de manutenção", DataMaintenanceLock.isMaintenanceActive)
                received = value
                steps += "restore"
            },
            clearPreferences = {
                assertTrue("Limpeza ocorre dentro da trava de manutenção", DataMaintenanceLock.isMaintenanceActive)
                steps += "clear"
            },
        )
        assertEquals(RestoreCompletion.COMPLETE, result)
        assertEquals(1, prepareCalls)
        assertEquals("validated-payload", received)
        assertEquals(listOf("prepare", "pause", "restore", "clear"), steps)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `OutOfMemoryError during preference cleanup after commit reports cleanup pending`() = runBlocking {
        var restored = false
        val result = restoreThenClearPreferences(
            restore = { restored = true },
            clearPreferences = { throw OutOfMemoryError("oom after commit") },
        )
        assertTrue(restored)
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `validateAndRestoreWithCompletion propagates pre-commit OOM without clearing preferences`() = runBlocking {
        var paused = false
        var restored = false
        var cleared = false

        val prepareOom = runCatching {
            validateAndRestoreWithCompletion(
                prepare = { throw OutOfMemoryError("oom in prepare") },
                pauseBeforeWrite = { paused = true },
                restore = {
                    restored = true
                    RestoreCompletion.COMPLETE
                },
                clearPreferences = { cleared = true },
            )
        }.exceptionOrNull()
        assertTrue(prepareOom is OutOfMemoryError)
        assertFalse("OOM na validação não pode pausar o robô", paused)
        assertFalse(restored)
        assertFalse(cleared)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)

        val transactionOom = BackupValidationException(BackupValidationError.OUT_OF_MEMORY, cause = OutOfMemoryError("oom in tx"))
        val fromTransaction = runCatching {
            validateAndRestoreWithCompletion(
                prepare = { "validated" },
                pauseBeforeWrite = { paused = true },
                restore = { throw transactionOom },
                clearPreferences = { cleared = true },
            )
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(fromTransaction)
        assertEquals(BackupValidationError.OUT_OF_MEMORY, fromTransaction!!.error)
        assertTrue(paused)
        assertFalse("OOM antes do commit não pode limpar preferências", cleared)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }

    @Test fun `validateAndRestoreWithCompletion preserves PREFERENCES_CLEANUP_PENDING from post-commit restore preferences and still clears preferences`() = runBlocking {
        var cleared = false
        val fromEncaixePending = validateAndRestoreWithCompletion(
            prepare = { "validated" },
            pauseBeforeWrite = {},
            restore = { RestoreCompletion.PREFERENCES_CLEANUP_PENDING },
            clearPreferences = { cleared = true },
        )
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, fromEncaixePending)
        assertTrue("clearPreferences ainda deve rodar quando preferências pós-commit do restore falham", cleared)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)

        val fromClearOom = validateAndRestoreWithCompletion(
            prepare = { "validated" },
            pauseBeforeWrite = {},
            restore = { RestoreCompletion.COMPLETE },
            clearPreferences = { throw OutOfMemoryError("oom in clearPreferences") },
        )
        assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, fromClearOom)
        assertFalse(DataMaintenanceLock.isMaintenanceActive)
    }
}
