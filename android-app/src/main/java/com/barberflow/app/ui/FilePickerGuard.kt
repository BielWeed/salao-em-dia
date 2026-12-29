package com.barberflow.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Guarda síncrona para impedir abertura duplicada de seletor de arquivos por duplo toque
 * antes de o sistema pausar a tela ou de `busy` virar verdadeiro.
 * Sempre libera no callback do seletor, em falha síncrona de `launch()` e em `ON_RESUME`.
 */
internal class FilePickerGuard(
    private val onInFlightChange: ((Boolean) -> Unit)? = null,
    private val onReadState: (() -> Unit)? = null,
    initialInFlight: Boolean = false,
) {
    private val inFlight = AtomicBoolean(initialInFlight)

    val isInFlight: Boolean
        get() {
            onReadState?.invoke()
            return inFlight.get()
        }

    fun launch(
        onFailure: ((Exception) -> Unit)? = null,
        action: () -> Unit,
    ): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        return try {
            onInFlightChange?.invoke(true)
            action()
            true
        } catch (error: Exception) {
            release()
            onFailure?.invoke(error)
            false
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    fun release() {
        if (inFlight.getAndSet(false)) {
            onInFlightChange?.invoke(false)
        }
    }
}

@Composable
internal fun rememberFilePickerGuard(): FilePickerGuard {
    val inFlightState = rememberSaveable { mutableStateOf(false) }
    val guard = remember(inFlightState) {
        FilePickerGuard(
            onInFlightChange = { value -> inFlightState.value = value },
            onReadState = { inFlightState.value },
            initialInFlight = inFlightState.value,
        )
    }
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
