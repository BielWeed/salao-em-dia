package com.barberflow.app.data

import android.util.Log
import com.barberflow.app.messaging.invalidateStatusCountsCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    private object ProcessingContextKey : CoroutineContext.Key<ProcessingContextElement>

    /** Um por chamada de [withMaintenance]; carrega o que a troca de dados declarou sobre o próprio resultado. */
    private class MaintenanceContextElement : AbstractCoroutineContextElement(MaintenanceContextKey) {
        @Volatile var databaseUntouched: Boolean = false
    }

    /** Marca a corrotina que já segura [processingMutex] via [withProcessingIfIdle] para permitir reentrância sem deadlock. */
    private object ProcessingContextElement : AbstractCoroutineContextElement(ProcessingContextKey)

    val processingMutex: Mutex = Mutex()
    private val activeMaintenanceCount = AtomicInteger(0)
    private val maintenanceEpoch = AtomicLong(0L)
    private val maintenanceHooks = CopyOnWriteArraySet<() -> Unit>()

    /** `true` enquanto restaurar cópia ou apagar dados está em andamento (ou aguardando a trava). */
    val isMaintenanceActive: Boolean
        get() = activeMaintenanceCount.get() > 0

    /** Contador monotônico incrementado a cada reset de manutenção (exceto quando [markDatabaseUntouched] preserva o banco). */
    internal val currentMaintenanceEpoch: Long
        get() = maintenanceEpoch.get()

    /** `true` quando a corrotina atual já segura [processingMutex] via [withProcessingIfIdle]. */
    internal fun isHoldingProcessingLock(context: CoroutineContext): Boolean =
        context[ProcessingContextKey] != null

    internal fun addMaintenanceHook(hook: () -> Unit) {
        maintenanceHooks.add(hook)
    }

    internal fun removeMaintenanceHook(hook: () -> Unit) {
        maintenanceHooks.remove(hook)
    }

    internal fun notifyMaintenanceReset() {
        maintenanceEpoch.incrementAndGet()
        invalidateStatusCountsCache()
        for (hook in maintenanceHooks) {
            try {
                hook()
            } catch (e: RuntimeException) {
                Log.w("BarberFlow", "maintenance reset hook failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * A troca de dados desta manutenção falhou ANTES de gravar qualquer coisa (a transação desfez tudo): o banco segue o
     * mesmo, então a memória do robô (fala da dona, fila de espera, janela cega) continua valendo e [withMaintenance] não a
     * zera. Só vale dentro de [withMaintenance]; sem declaração, qualquer saída zera, que é o lado seguro.
     */
    internal suspend fun markDatabaseUntouched() {
        coroutineContext[MaintenanceContextKey]?.databaseUntouched = true
    }

    /**
     * Executa [block] sob exclusão de manutenção e [NonCancellable].
     * Reentrante na mesma corrotina para permitir compor transação do banco e limpeza de preferências
     * sem deadlock. Ao sair zera a memória do robô ([notifyMaintenanceReset]), exceto quando a troca declarou, por
     * [markDatabaseUntouched], que falhou antes de gravar: cancelamento ou falha sem declaração zeram sempre.
     */
    suspend fun <T> withMaintenance(block: suspend () -> T): T {
        if (coroutineContext[MaintenanceContextKey] != null) {
            return block()
        }
        check(coroutineContext[ProcessingContextKey] == null) {
            "withMaintenance não pode rodar dentro de withProcessingIfIdle"
        }
        coroutineContext.ensureActive()
        return withContextExactVm(NonCancellable) {
            activeMaintenanceCount.incrementAndGet()
            try {
                processingMutex.withLock {
                    val maintenance = MaintenanceContextElement()
                    try {
                        withContextExactVm(maintenance) {
                            block()
                        }
                    } finally {
                        if (!maintenance.databaseUntouched) notifyMaintenanceReset()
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
     * Reentrante na mesma corrotina (ex.: `OperationalMessageProcessor.process` acionando `returnToRobot`).
     */
    suspend fun <T> withProcessingIfIdle(block: suspend () -> T): T? {
        if (coroutineContext[ProcessingContextKey] != null) return block()
        if (isMaintenanceActive) return null
        check(coroutineContext[MaintenanceContextKey] == null) {
            "withProcessingIfIdle não pode rodar dentro de withMaintenance"
        }
        return processingMutex.withLock {
            if (isMaintenanceActive) return@withLock null
            var vmError: VirtualMachineError? = null
            val result = try {
                withContext<T?>(ProcessingContextElement) {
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
            @Suppress("UNCHECKED_CAST")
            result as T
        }
    }
}
