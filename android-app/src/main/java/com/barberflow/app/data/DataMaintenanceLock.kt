package com.barberflow.app.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Exclusão compartilhada entre manutenção destrutiva do banco (restaurar cópia, apagar dados)
 * e o processamento automático de mensagens do WhatsApp.
 *
 * Enquanto uma manutenção está ativa ([isMaintenanceActive] == true), o processamento do robô
 * deve descartar eventos sem gravar. A [processingMutex] garante que a manutenção aguarda qualquer
 * lote já em processamento terminar antes de tocar nas tabelas e impede que outro lote rode em
 * paralelo durante a transação.
 */
object DataMaintenanceLock {
    private object MaintenanceContextKey : CoroutineContext.Key<MaintenanceContextElement>
    private object MaintenanceContextElement : AbstractCoroutineContextElement(MaintenanceContextKey)

    val processingMutex: Mutex = Mutex()
    private val activeMaintenanceCount = AtomicInteger(0)
    private val maintenanceHooks = CopyOnWriteArraySet<() -> Unit>()

    /** `true` enquanto restaurar cópia ou apagar dados está em andamento (ou aguardando a trava). */
    val isMaintenanceActive: Boolean
        get() = activeMaintenanceCount.get() > 0

    internal fun addMaintenanceHook(hook: () -> Unit) {
        maintenanceHooks.add(hook)
    }

    internal fun removeMaintenanceHook(hook: () -> Unit) {
        maintenanceHooks.remove(hook)
    }

    internal fun notifyMaintenanceReset() {
        for (hook in maintenanceHooks) {
            try {
                hook()
            } catch (_: RuntimeException) {
            }
        }
    }

    /**
     * Executa [block] sob exclusão de manutenção e [NonCancellable].
     * Reentrante na mesma corrotina para permitir compor transação do banco e limpeza de preferências
     * sem deadlock.
     */
    suspend fun <T> withMaintenance(block: suspend () -> T): T {
        if (coroutineContext[MaintenanceContextKey] != null) {
            return block()
        }
        coroutineContext.ensureActive()
        return withContext(NonCancellable) {
            activeMaintenanceCount.incrementAndGet()
            try {
                processingMutex.withLock {
                    try {
                        withContext(MaintenanceContextElement) {
                            block()
                        }
                    } finally {
                        notifyMaintenanceReset()
                    }
                }
            } finally {
                activeMaintenanceCount.decrementAndGet()
            }
        }
    }

    /**
     * Executa [block] sob [processingMutex], descartando (retornando `null`) sem gravar se uma
     * manutenção estiver ativa antes ou logo após adquirir a trava.
     */
    suspend fun <T> withProcessingIfIdle(block: suspend () -> T): T? {
        if (isMaintenanceActive) return null
        return processingMutex.withLock {
            if (isMaintenanceActive) return@withLock null
            block()
        }
    }
}
