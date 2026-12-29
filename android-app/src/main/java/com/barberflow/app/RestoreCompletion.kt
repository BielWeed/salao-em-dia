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
    afterPreferencesAttempt: suspend (RestoreCompletion) -> Unit = {},
): RestoreCompletion = DataMaintenanceLock.withMaintenance {
    val restoreCompletion = restore()
    val cleanupCompletion = try {
        clearPreferences()
        RestoreCompletion.COMPLETE
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // The database transaction has already committed. Never claim rollback here: any failure (an Error that is not
        // out of memory, like NoClassDefFoundError, included) is cleanup pending, never a crash.
        RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    }
    val finalCompletion = if (restoreCompletion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING ||
        cleanupCompletion == RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    ) {
        RestoreCompletion.PREFERENCES_CLEANUP_PENDING
    } else {
        RestoreCompletion.COMPLETE
    }
    try {
        afterPreferencesAttempt(finalCompletion)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (vm: VirtualMachineError) {
        throw vm
    } catch (_: Throwable) {
        // O banco já foi trocado e a limpeza já foi tentada; falha no pós-passo nunca altera o resultado.
    }
    finalCompletion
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
    undoPauseOnFailure: () -> Unit = {},
    afterPreferencesAttempt: suspend (RestoreCompletion) -> Unit = {},
): RestoreCompletion {
    val validated = prepare()
    return DataMaintenanceLock.withMaintenance {
        restoreWithCompletionThenClearPreferences(
            // A pausa roda DENTRO do desfazer: se ela falhar, o banco continua intocado e a memória do robô não pode ser zerada.
            restore = { undoPauseIfItFailed(undoPauseOnFailure) { pauseBeforeWrite(); restore(validated) } },
            clearPreferences = clearPreferences,
            afterPreferencesAttempt = afterPreferencesAttempt,
        )
    }
}

/**
 * Roda a pausa do robô e a troca dos dados; se QUALQUER das duas FALHAR (a exceção sai antes de qualquer gravação: depois do commit as falhas viram
 * [RestoreCompletion.PREFERENCES_CLEANUP_PENDING] e nunca chegam aqui), devolve o robô ao estado de antes da pausa.
 * Cancelamento e [VirtualMachineError] não desfazem: não se sabe até onde a troca chegou (ex.: `erase` pode relançar
 * [VirtualMachineError] após o commit), e robô pausado com reset de memória é o lado seguro.
 */
internal suspend fun <R> undoPauseIfItFailed(undoPause: () -> Unit, block: suspend () -> R): R = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (vm: VirtualMachineError) {
    throw vm
} catch (failure: Throwable) {
    // O banco não mudou: a memória do robô (fala da dona, espera, janela cega) continua valendo e a manutenção não a zera.
    DataMaintenanceLock.markDatabaseUntouched()
    try {
        undoPause()
    } catch (undoFailure: Throwable) {
        // O erro que importa é o da troca; o de desfazer a pausa só acompanha.
        failure.addSuppressed(undoFailure)
    }
    throw failure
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
