package com.barberflow.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Guarda síncrona para impedir abertura duplicada de seletor de arquivos por duplo toque
 * antes de o sistema pausar a tela ou de `busy` virar verdadeiro.
 * Sempre libera no callback do seletor, em falha síncrona de `launch()` e em `ON_RESUME`.
 */
internal class FilePickerGuard {
    private val inFlight = AtomicBoolean(false)

    val isInFlight: Boolean
        get() = inFlight.get()

    fun launch(
        onFailure: ((Exception) -> Unit)? = null,
        action: () -> Unit,
    ): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        return try {
            action()
            true
        } catch (error: Exception) {
            inFlight.set(false)
            onFailure?.invoke(error)
            false
        } catch (error: Throwable) {
            inFlight.set(false)
            throw error
        }
    }

    fun release() {
        inFlight.set(false)
    }
}

@Composable
internal fun rememberFilePickerGuard(): FilePickerGuard {
    val guard = remember { FilePickerGuard() }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(guard, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                guard.release()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    return guard
}
