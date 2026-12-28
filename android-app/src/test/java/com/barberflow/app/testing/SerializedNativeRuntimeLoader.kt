package com.barberflow.app.testing

import org.robolectric.nativeruntime.DefaultNativeRuntimeLoader
import org.robolectric.pluginapi.NativeRuntimeLoader
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serializa o carregamento do nativeruntime do Robolectric 4.14.1 entre sandboxes distintos na
 * mesma JVM (Issue #10116: `maybeCopyFonts()` abre um ZipFileSystem global para o jar de fontes
 * e `DefaultNativeRuntimeLoader` marca `loaded = true` antes de concluir `System.load`).
 *
 * Sem `@Priority`, vence `DefaultNativeRuntimeLoader` (`@Priority(Integer.MIN_VALUE)`) no
 * `PluginFinder` do Robolectric (`0 > Integer.MIN_VALUE`). `NativeRuntimeLoader` está em
 * `PACKAGES_TO_NEVER_ACQUIRE`, então `NativeRuntimeLoader::class.java` é o mesmo monitor global
 * em todos os sandboxes da JVM.
 */
class SerializedNativeRuntimeLoader : DefaultNativeRuntimeLoader() {
    override fun ensureLoaded() {
        synchronized(NativeRuntimeLoader::class.java) {
            val flag = loadedFlag()
            if (flag.get()) return
            try {
                super.ensureLoaded()
            } catch (t: Throwable) {
                flag.set(false)
                throw t
            }
        }
    }

    private fun loadedFlag(): AtomicBoolean =
        loadedField.get(null) as AtomicBoolean

    private companion object {
        val loadedField: Field = DefaultNativeRuntimeLoader::class.java
            .getDeclaredField("loaded")
            .apply { isAccessible = true }
    }
}
