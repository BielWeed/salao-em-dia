package com.barberflow.app.messaging

import androidx.room.withTransaction
import com.barberflow.app.data.AppDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * Garante que efeitos pós-commit rodem sob [NonCancellable] mesmo se a corrotina for cancelada ao
 * sair de [withTransaction] (depois do commit SQLite), sem envolver a própria transação em
 * [NonCancellable] (preservando timeouts de I/O).
 *
 * O `withTransaction` do Room 2.6.1 devolve o cancelamento na hora, mas a transação segue no fio dela: lá dentro as leituras
 * e gravações não olham o cancelamento (só um `withTransaction` interno olha, e aí desfaz tudo), então ela pode gravar
 * depois que o chamador já foi embora. Por isso o
 * [coroutineScope]: ele só termina quando a transação (filha dele) acabou, e só aí se decide se houve gravação.
 *
 * Como `ready = true` só roda na última linha síncrona de `block` (sem ponto de suspensão antes de
 * `setTransactionSuccessful`/`endTransaction`) e a recuperação captura apenas
 * [CancellationException], rollback ou falha SQLite no commit (`commitFailed`) nunca disparam [postCommit]. Essa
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
    var commitFailed = false
    var committedValue: T? = null
    var failure: Throwable? = null
    try {
        coroutineScope {
            try {
                withTransaction {
                    // Cancelado, o chamador só recebe o cancelamento; a falha do COMMIT aparece aqui, no fim da transação.
                    currentCoroutineContext().job.invokeOnCompletion { end ->
                        commitFailed = end != null && end !is CancellationException
                    }
                    val value = block()
                    committedValue = value
                    ready = true
                }
            } catch (error: Throwable) {
                failure = error
            }
        }
    } catch (_: CancellationException) {
        // Cancelado enquanto esperava: o desfecho da transação já está guardado acima.
    }
    val ended = failure
    if (ended != null && (ended !is CancellationException || !ready || commitFailed)) throw ended
    val primaryCancellation = ended as CancellationException?
    @Suppress("UNCHECKED_CAST")
    val result = committedValue as T
    if (needsPostCommit(result)) {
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
