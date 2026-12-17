package com.barberflow.app

import com.barberflow.app.data.DataMaintenanceLock
import kotlinx.coroutines.CancellationException

internal enum class RestoreCompletion { COMPLETE, PREFERENCES_CLEANUP_PENDING }

internal suspend fun restoreThenClearPreferences(
    restore: suspend () -> Unit,
    clearPreferences: () -> Unit,
): RestoreCompletion = restoreWithCompletionThenClearPreferences(
    restore = {
        restore()
        RestoreCompletion.COMPLETE
    },
    clearPreferences = clearPreferences,
)

internal suspend fun restoreWithCompletionThenClearPreferences(
    restore: suspend () -> RestoreCompletion,
    clearPreferences: () -> Unit,
): RestoreCompletion = DataMaintenanceLock.withMaintenance {
    val restoreCompletion = restore()
    val cleanupCompletion = try {
        clearPreferences()
        RestoreCompletion.COMPLETE
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OutOfMemoryError) {
        // The database transaction has already committed. Never claim rollback here.
        RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    } catch (_: Exception) {
        // The database transaction has already committed. Never claim rollback here.
        RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    }
    if (restoreCompletion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING ||
        cleanupCompletion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    ) {
        RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    } else {
        RestoreCompletion.COMPLETE
    }
}

/**
 * Lê e valida a cópia em uma única passagem ANTES de pausar o robô ou alterar qualquer dado local.
 * Se a leitura ou validação falhar, nada é pausado nem alterado; só após validar entra em
 * [DataMaintenanceLock.withMaintenance], pausa, restaura com o resultado já validado e limpa as
 * preferências locais.
 */
internal suspend fun <T> validateAndRestore(
    prepare: suspend () -> T,
    pauseBeforeWrite: () -> Unit,
    restore: suspend (T) -> Unit,
    clearPreferences: () -> Unit,
): RestoreCompletion = validateAndRestoreWithCompletion(
    prepare = prepare,
    pauseBeforeWrite = pauseBeforeWrite,
    restore = { validated ->
        restore(validated)
        RestoreCompletion.COMPLETE
    },
    clearPreferences = clearPreferences,
)

internal suspend fun <T> validateAndRestoreWithCompletion(
    prepare: suspend () -> T,
    pauseBeforeWrite: () -> Unit,
    restore: suspend (T) -> RestoreCompletion,
    clearPreferences: () -> Unit,
): RestoreCompletion {
    val validated = prepare()
    return DataMaintenanceLock.withMaintenance {
        pauseBeforeWrite()
        restoreWithCompletionThenClearPreferences(
            restore = { restore(validated) },
            clearPreferences = clearPreferences,
        )
    }
}

/**
 * Sobrecarga de compatibilidade para fluxos que separam leitura e validação de uma string JSON.
 */
internal suspend fun validateAndRestore(
    readJson: suspend () -> String,
    validate: (String) -> Unit,
    pauseBeforeWrite: () -> Unit,
    restore: suspend (String) -> Unit,
    clearPreferences: () -> Unit,
): RestoreCompletion = validateAndRestore(
    prepare = {
        val json = readJson()
        validate(json)
        json
    },
    pauseBeforeWrite = pauseBeforeWrite,
    restore = restore,
    clearPreferences = clearPreferences,
)
