package com.barberflow.app

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.barberflow.app.ui.FeedbackKind
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Estado da gravação em andamento no host (`busy`, `inFlight` e erro entregue após descarte da tela).
 * Vive num [ViewModel] da [ComponentActivity] para sobreviver ao giro e morrer com a Activity de verdade.
 */
internal class OperationalExecutionState {
    val inFlight: AtomicBoolean = AtomicBoolean(false)
    var busy: Boolean by mutableStateOf(false)
        private set
    var pendingFeedback: Pair<String, FeedbackKind>? by mutableStateOf(null)
        private set

    /** Sobe quando uma gravação falha ou cancela antes de gravar, sem confundir com atraso do Flow após sucesso. */
    var failureSeq: Int by mutableIntStateOf(0)
        private set

    /** Erro que a folha ou o diálogo aberto assumiu: o aviso geral fica atrás dele e não deve repeti-lo. */
    var claimedFailure: String? by mutableStateOf(null)
        private set

    /** Falha da última gravação que não achou a tela que a pediu (giro no meio); ver [claimFailure]. */
    private var lastUndeliveredFailure: String? = null
    private var currentRunCommitted = false
    private var currentRunFailed = false
    private val lock = Any()
    private var activeToken: Any? = null
    private var activeFeedbackSink: ((String, FeedbackKind) -> Unit)? = null

    fun attach(token: Any, onFeedback: (String, FeedbackKind) -> Unit) {
        synchronized(lock) {
            activeToken = token
            activeFeedbackSink = onFeedback
        }
    }

    fun detach(token: Any) {
        synchronized(lock) {
            if (activeToken === token) {
                activeToken = null
                activeFeedbackSink = null
            }
        }
    }

    fun onBusyChange(active: Boolean) {
        synchronized(lock) {
            if (active) {
                currentRunCommitted = false
                currentRunFailed = false
                lastUndeliveredFailure = null
                claimedFailure = null
                busy = true
            } else {
                if (!currentRunCommitted && !currentRunFailed) {
                    // Cancelada antes de gravar no banco: solta marcadores armados sem acusar erro.
                    failureSeq += 1
                }
                busy = false
            }
        }
    }

    /** Marca que a gravação já concluiu no banco, para o giro não soltar o marcador antes de o Flow chegar. */
    fun markCommitted() {
        synchronized(lock) {
            currentRunCommitted = true
        }
    }

    fun deliverFeedback(originToken: Any, message: String, kind: FeedbackKind) {
        val sink = synchronized(lock) {
            if (kind != FeedbackKind.SUCCESS) {
                if (!currentRunFailed) {
                    currentRunFailed = true
                    failureSeq += 1
                }
            } else {
                currentRunCommitted = true
            }
            val currentSink = if (activeToken === originToken) activeFeedbackSink else null
            if (currentSink == null) {
                // Sucesso também espera a tela voltar: confirma o que foi feito e tira da frente um erro antigo (vazio só limpa).
                pendingFeedback = message to kind
                if (kind != FeedbackKind.SUCCESS) lastUndeliveredFailure = message.ifEmpty { null }
            }
            currentSink
        }
        sink?.invoke(message, kind)
    }

    /**
     * A folha ou o diálogo que pediu a gravação foi recriado pelo giro e ela falhou: devolve a mensagem para aparecer dentro
     * dele e a tira do aviso geral, que ficaria escondido atrás. Uma vez só; nulo quando não há falha a mostrar.
     *
     * Quando [shouldClaim] devolve `false` (ex.: aviso terminal de agendamento cancelado ou apagado que deve sobreviver no
     * host quando a folha fecha), limpa [lastUndeliveredFailure] sem mexer em [pendingFeedback] nem [claimedFailure].
     */
    fun claimFailure(shouldClaim: (String) -> Boolean = { true }): String? = synchronized(lock) {
        val message = lastUndeliveredFailure ?: return null
        lastUndeliveredFailure = null
        if (!shouldClaim(message)) return null
        pendingFeedback = null
        claimedFailure = message
        message
    }

    fun consumePendingFeedback(): Pair<String, FeedbackKind>? = synchronized(lock) {
        val pending = pendingFeedback ?: return null
        pendingFeedback = null
        pending
    }

    fun clearPendingFeedback() {
        synchronized(lock) {
            pendingFeedback = null
        }
    }
}

internal class OperationalExecutionViewModel : ViewModel() {
    val state: OperationalExecutionState = OperationalExecutionState()
}

private val operationalExecutionViewModelFactory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass == OperationalExecutionViewModel::class.java) {
            return OperationalExecutionViewModel() as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: $modelClass")
    }
}

private fun Context.findComponentActivity(): ComponentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        val base = current.baseContext
        if (base === current) break
        current = base
    }
    return current as? ComponentActivity
}

@Composable
internal fun rememberOperationalExecutionState(): OperationalExecutionState {
    val context = LocalContext.current
    val activity = remember(context) { context.findComponentActivity() }
    return remember(activity) {
        if (activity != null) {
            ViewModelProvider(activity, operationalExecutionViewModelFactory)[OperationalExecutionViewModel::class.java].state
        } else {
            OperationalExecutionState()
        }
    }
}

internal val LocalOperationalExecutionState = staticCompositionLocalOf<OperationalExecutionState?> { null }

/** `false` apenas no host antes de o Flow de configurações (`bot_settings`) emitir o fuso da barbearia pela primeira vez. */
internal val LocalStoreZoneLoaded = compositionLocalOf { true }
