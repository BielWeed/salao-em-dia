package com.barberflow.app.data

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * Executa [block] sob [context] sem deixar [VirtualMachineError] atravessar a fronteira de
 * [withContext], evitando que o StackTraceRecovery do kotlinx.coroutines clone o erro (e aloque
 * heap durante um OutOfMemoryError).
 */
@Suppress("UNCHECKED_CAST")
internal suspend fun <T> withContextExactVm(
    context: CoroutineContext,
    block: suspend () -> T,
): T {
    var vmError: VirtualMachineError? = null
    val result = try {
        withContext(context) {
            try {
                block()
            } catch (vm: VirtualMachineError) {
                vmError = vm
                null
            }
        }
    } catch (cancelled: CancellationException) {
        val fatal = vmError
        if (fatal != null) throw fatal
        throw cancelled
    }
    val fatal = vmError
    if (fatal != null) throw fatal
    return result as T
}
