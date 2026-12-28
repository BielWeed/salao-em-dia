package com.barberflow.app.ui

import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import org.robolectric.pluginapi.NativeRuntimeLoader
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Um sandbox do Robolectric por teste. O Robolectric reaproveita o mesmo sandbox entre testes e o Compose guarda
 * em estático (`AndroidUiDispatcher.Main`, `GlobalSnapshotManager`) o Looper do primeiro teste; nos seguintes a
 * tela nunca recompõe depois de uma mudança de estado. Nome de classe inédito na configuração = chave de
 * sandbox inédita = estáticos novos. Custa alguns segundos por teste: use só onde há interação.
 *
 * O Robolectric guarda no máximo 3 sandboxes por SDK que conhece (45 na 4.14.1) e desliga o mais velho, que é o da própria classe: com
 * 45 testes ou mais todos passam e a classe falha no fim ("classMethod", RejectedExecutionException). Por isso o teto.
 */
class FreshSandboxRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
    init {
        check(children.size <= MAX_TESTES) { "${testClass.simpleName} tem ${children.size} testes; o teto por classe é $MAX_TESTES: divida a classe" }
    }

    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
        InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
            .addInstrumentedClass("com.barberflow.app.ui.FreshSandbox\$${counter.incrementAndGet()}")
            .build()

    override fun afterTest(method: FrameworkMethod, bootstrappedMethod: Method) {
        try {
            super.afterTest(method, bootstrappedMethod)
        } finally {
            drainSandboxIo(bootstrappedMethod.declaringClass.classLoader)
        }
    }

    private fun drainSandboxIo(loader: ClassLoader?) {
        // Espera qualquer ensureLoaded() em andamento sem segurar o monitor durante awaitTermination.
        synchronized(NativeRuntimeLoader::class.java) {}
        if (loader != null) {
            try {
                val archClass = Class.forName("androidx.arch.core.executor.ArchTaskExecutor", false, loader)
                val instance = archClass.getDeclaredField("sInstance").apply { isAccessible = true }.get(null)
                if (instance != null) {
                    val executors = listOfNotNull(
                        readField(archClass, instance, "mDefaultTaskExecutor"),
                        readField(archClass, instance, "mDelegate"),
                    )
                    val seenExecutors = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                    val seenServices = Collections.newSetFromMap(IdentityHashMap<ExecutorService, Boolean>())
                    for (executor in executors) {
                        if (!seenExecutors.add(executor)) continue
                        val diskIo = findFieldInHierarchy(executor.javaClass, "mDiskIO")
                            ?.get(executor) as? ExecutorService ?: continue
                        if (!seenServices.add(diskIo)) continue
                        shutdownAndAwait(diskIo)
                    }
                }
            } catch (_: ClassNotFoundException) {
            } catch (_: NoSuchFieldException) {
            }
        }
        synchronized(NativeRuntimeLoader::class.java) {}
    }

    private fun readField(owner: Class<*>, target: Any, name: String): Any? =
        owner.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun findFieldInHierarchy(start: Class<*>, name: String): Field? {
        var current: Class<*>? = start
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun shutdownAndAwait(executor: ExecutorService) {
        executor.shutdown()
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow()
                executor.awaitTermination(2, TimeUnit.SECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            executor.shutdownNow()
        }
    }

    private companion object {
        val counter = AtomicInteger()
        const val MAX_TESTES = 44
    }
}
