package com.barberflow.app.agenda

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val PREFS_NAME = "barber_flow_agenda"
private const val KEY_PERMITIR_ENCAIXE = "permitir_encaixe"
private const val DEFAULT_PERMITIR_ENCAIXE = true

private fun encaixePrefs(context: Context): SharedPreferences =
    (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

fun permitirEncaixe(context: Context): Boolean =
    encaixePrefs(context).getBoolean(KEY_PERMITIR_ENCAIXE, DEFAULT_PERMITIR_ENCAIXE)

fun salvarPermitirEncaixe(context: Context, v: Boolean): Boolean =
    encaixePrefs(context).edit().putBoolean(KEY_PERMITIR_ENCAIXE, v).commit()

fun limparPermitirEncaixe(context: Context): Boolean =
    encaixePrefs(context).edit().clear().commit()

internal fun aplicarToggleEncaixe(
    context: Context,
    valorAtual: Boolean,
    novoValor: Boolean,
): Boolean = if (salvarPermitirEncaixe(context, novoValor)) {
    permitirEncaixe(context)
} else {
    valorAtual
}

private val toggleWriteMutex = Mutex()

private class EncaixeToggleSync {
    val latestSeq = AtomicLong(0L)
    val pendingWrites = AtomicInteger(0)
    val externalPrefChangeSeq = AtomicLong(0L)
}

@Composable
private fun rememberPermitirEncaixeMutableState(
    context: Context,
    sync: EncaixeToggleSync? = null,
): MutableState<Boolean> {
    val lifecycleOwner = LocalLifecycleOwner.current
    val state = remember(context) { mutableStateOf(permitirEncaixe(context)) }
    DisposableEffect(context, lifecycleOwner, sync) {
        val prefs = encaixePrefs(context)
        val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_PERMITIR_ENCAIXE) {
                if (sync == null || sync.pendingWrites.get() == 0) {
                    sync?.externalPrefChangeSeq?.incrementAndGet()
                    state.value = permitirEncaixe(context)
                }
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (sync == null || sync.pendingWrites.get() == 0) {
                    state.value = permitirEncaixe(context)
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        if (sync == null || sync.pendingWrites.get() == 0) {
            state.value = permitirEncaixe(context)
        }
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    return state
}

@Composable
internal fun rememberPermitirEncaixe(): State<Boolean> {
    val context = LocalContext.current
    return rememberPermitirEncaixeMutableState(context)
}

@Composable
internal fun rememberPermitirEncaixeControl(): Pair<Boolean, (Boolean) -> Unit> {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val sync = remember(appContext) { EncaixeToggleSync() }
    val scope = rememberCoroutineScope()
    val state = rememberPermitirEncaixeMutableState(appContext, sync)
    return state.value to { novoValor ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val seq = sync.latestSeq.incrementAndGet()
            sync.pendingWrites.incrementAndGet()
            // Resposta imediata ao toque para que alternâncias rápidas calculem o próximo estado corretamente.
            state.value = novoValor
            val (saved, seenExternalBeforeExit) = withContext(NonCancellable + Dispatchers.IO) {
                try {
                    val result = toggleWriteMutex.withLock {
                        if (seq != sync.latestSeq.get()) {
                            null
                        } else {
                            aplicarToggleEncaixe(appContext, permitirEncaixe(appContext), novoValor)
                        }
                    }
                    // Lê a versão externa ANTES de zerar pendingWrites: qualquer prefListener posterior
                    // incrementa externalPrefChangeSeq e impede que esta continuação sobrescreva o valor novo.
                    result to sync.externalPrefChangeSeq.get()
                } finally {
                    sync.pendingWrites.decrementAndGet()
                }
            }
            if (
                saved != null &&
                seq == sync.latestSeq.get() &&
                sync.pendingWrites.get() == 0 &&
                sync.externalPrefChangeSeq.get() == seenExternalBeforeExit
            ) {
                state.value = saved
            }
        }
    }
}
