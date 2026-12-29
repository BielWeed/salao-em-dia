package com.barberflow.app.messaging

import androidx.room.withTransaction
import com.barberflow.app.data.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Garante que efeitos pós-commit rodem sob [NonCancellable] mesmo se a corrotina for cancelada ao
 * sair de [withTransaction] (depois do commit SQLite), sem envolver a própria transação em
 * [NonCancellable] (preservando timeouts de I/O).
 *
 * Como `ready = true` só roda na última linha síncrona de `block` (sem ponto de suspensão antes de
 * `setTransactionSuccessful`/`endTransaction`) e a recuperação captura apenas
 * [CancellationException], rollback ou falha SQLite no commit nunca disparam [postCommit]. Essa
 * garantia contra rollback só vale fora de transação externa (`TransactionElement` ausente); em
 * uso aninhado, os chamadores devem apenas coletar em lista local ou usar no-op. Se houve
 * cancelamento pós-commit, [postCommit] conclui (eventual falha não-[VirtualMachineError] vira
 * suprimida na raiz da cadeia de clones para não mascarar o cancelamento) e a exceção original é
 * relançada ao chamador. [VirtualMachineError] é devolvido como valor normal para fora de
 * [withContext] (`NonCancellable`) para evitar clonagem/alocação pelo `StackTraceRecovery`.
 */
internal suspend fun <T> AppDatabase.runCommittedTransaction(
    needsPostCommit: (T) -> Boolean,
    postCommit: suspend (T) -> Unit,
    block: suspend () -> T,
): T {
    var ready = false
    var committedValue: T? = null
    var primaryCancellation: CancellationException? = null
    val result = try {
        withTransaction {
            val value = block()
            committedValue = value
            ready = true
            value
        }
    } catch (cancelled: CancellationException) {
        primaryCancellation = cancelled
        if (!ready) throw cancelled
        @Suppress("UNCHECKED_CAST")
        committedValue as T
    }
    if (ready && needsPostCommit(result)) {
        val vmError: VirtualMachineError? = if (primaryCancellation != null) {
            withContext(NonCancellable) {
                try {
                    postCommit(result)
                    null
                } catch (vm: VirtualMachineError) {
                    vm
                } catch (postError: Throwable) {
                    addSuppressedToSameClassRoot(primaryCancellation, postError)
                    null
                }
            }
        } else {
            withContext(NonCancellable) {
                try {
                    postCommit(result)
                    null
                } catch (vm: VirtualMachineError) {
                    vm
                }
            }
        }
        if (vmError != null) throw vmError
    }
    if (primaryCancellation != null) throw primaryCancellation
    return result
}
