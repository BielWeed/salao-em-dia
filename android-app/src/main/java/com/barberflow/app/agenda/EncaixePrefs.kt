package com.barberflow.app.agenda

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.data.AppDatabase
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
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
    @Suppress("UNUSED_PARAMETER") valorAtual: Boolean,
    novoValor: Boolean,
): Boolean = if (salvarPermitirEncaixe(context, novoValor)) {
    permitirEncaixe(context)
} else {
    // Relê o valor salvo em vez de devolver valorAtual: outro escritor pode ter mudado o disco
    // enquanto este commit() estava em andamento.
    permitirEncaixe(context)
}

private val toggleWriteMutex = Mutex()

private class EncaixeToggleSync {
    val latestSeq = AtomicLong(0L)
    val pendingWrites = AtomicInteger(0)
    val zeroEpoch = MutableStateFlow(0L)
}

private val encaixeToggleSyncs = ConcurrentHashMap<String, EncaixeToggleSync>()

private fun encaixeToggleSync(prefsName: String = PREFS_NAME): EncaixeToggleSync =
    encaixeToggleSyncs.computeIfAbsent(prefsName) { EncaixeToggleSync() }

/** Gancho mínimo para testes determinísticos de corrida; em produção fica `null`. */
@Volatile
internal var beforeToggleWriteLockForTest: (suspend (Boolean) -> Unit)? = null

internal fun pendingEncaixeToggleWritesForTest(prefsName: String = PREFS_NAME): Int =
    encaixeToggleSyncs[prefsName]?.pendingWrites?.get() ?: 0

internal fun resetEncaixeToggleSyncForTest() {
    encaixeToggleSyncs.clear()
}

private suspend fun syncEncaixeFromDisk(
    context: Context,
    sync: EncaixeToggleSync?,
    readEpoch: AtomicLong,
    state: MutableState<Boolean>,
) {
    if (sync != null && sync.pendingWrites.get() != 0) return
    val epoch = readEpoch.incrementAndGet()
    val seqBefore = sync?.latestSeq?.get() ?: 0L
    val salvo = withContext(Dispatchers.IO) { permitirEncaixe(context) }
    val stale = sync != null && (sync.pendingWrites.get() != 0 || sync.latestSeq.get() != seqBefore)
    if (readEpoch.get() == epoch && !stale) state.value = salvo
}

@Composable
private fun rememberPermitirEncaixeMutableState(
    context: Context,
    sync: EncaixeToggleSync? = null,
    localReadEpoch: AtomicLong? = null,
): MutableState<Boolean> {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val state = remember(context) { mutableStateOf(permitirEncaixe(context)) }
    val fallbackEpoch = remember(context) { AtomicLong(0L) }
    val readEpoch = localReadEpoch ?: fallbackEpoch
    DisposableEffect(context, lifecycleOwner, sync) {
        val prefs = encaixePrefs(context)
        val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_PERMITIR_ENCAIXE) {
                if (sync == null || sync.pendingWrites.get() == 0) {
                    readEpoch.incrementAndGet()
                    state.value = permitirEncaixe(context)
                }
            }
        }
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (sync == null || sync.pendingWrites.get() == 0) {
                    scope.launch { syncEncaixeFromDisk(context, sync, readEpoch, state) }
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            readEpoch.incrementAndGet()
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        }
    }
    if (sync != null) {
        LaunchedEffect(context, sync) {
            sync.zeroEpoch.collect { syncEncaixeFromDisk(context, sync, readEpoch, state) }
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
internal fun rememberPermitirEncaixeControl(db: AppDatabase? = null): Pair<Boolean, (Boolean) -> Unit> {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext ?: context }
    val sync = remember { encaixeToggleSync(PREFS_NAME) }
    val scope = rememberCoroutineScope()
    val localReadEpoch = remember(appContext) { AtomicLong(0L) }
    val state = rememberPermitirEncaixeMutableState(appContext, sync, localReadEpoch)
    return state.value to { novoValor ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val seq = sync.latestSeq.incrementAndGet()
            sync.pendingWrites.incrementAndGet()
            // Resposta imediata ao toque para que alternâncias rápidas calculem o próximo estado corretamente.
            state.value = novoValor
            val resultado = withContext(NonCancellable + Dispatchers.IO) {
                try {
                    beforeToggleWriteLockForTest?.invoke(novoValor)
                    toggleWriteMutex.withLock {
                        if (seq == sync.latestSeq.get()) {
                            CopiaLimpezaPendente.dispensarPendenciaEncaixeSe(
                                db = db ?: AppDatabase.openInstanceOrNull(),
                            ) {
                                salvarPermitirEncaixe(appContext, novoValor)
                            }
                        }
                    }
                } finally {
                    if (sync.pendingWrites.decrementAndGet() == 0) {
                        sync.zeroEpoch.update { it + 1L }
                    }
                }
                if (seq == sync.latestSeq.get()) {
                    localReadEpoch.get() to permitirEncaixe(appContext)
                } else {
                    null
                }
            }
            // Reconcilia sempre com o disco ao concluir a escrita mais recente (se a tela não foi cancelada),
            // cobrindo gravações externas e falhas de commit mesmo com escrita obsoleta ainda pendente.
            if (resultado != null && seq == sync.latestSeq.get() && localReadEpoch.get() == resultado.first) {
                state.value = resultado.second
            }
        }
    }
}
