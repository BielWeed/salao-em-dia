package com.barberflow.app.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * As folhas do app NÃO deixam o voltar com a biblioteca: quem trata é [VoltarDaFolha]. Trocar `shouldDismissOnBackPress` com a folha
 * aberta não funciona: o `equals` de [ModalBottomSheetProperties] (material3 1.3.1) ignora esse campo, o Compose acha que nada mudou e a
 * folha segue com o valor de quando abriu. Com o valor fixo em falso não há o que atualizar.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal val FolhaSemVoltarProprio = ModalBottomSheetProperties(shouldDismissOnBackPress = false)

/**
 * Garante ícones e pílula escuros nas barras do sistema sobre o fundo claro das folhas do app, mesmo quando o tema escuro do
 * sistema está ativado. Na material3 1.3.1, `ModalBottomSheetDialogWrapper` aplica `!isSystemInDarkTheme()` ao abrir a janela
 * da folha, deixando a barra de gestos e os ícones de status brancos sobre a folha branca.
 */
@Composable
internal fun ForcarBarrasClarasDaFolha() {
    val janela = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    SideEffect {
        val controle = WindowCompat.getInsetsController(janela, janela.decorView)
        controle.isAppearanceLightStatusBars = true
        controle.isAppearanceLightNavigationBars = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            janela.isNavigationBarContrastEnforced = false
        }
    }
}

/**
 * Impede o topo da folha de subir sob `statusBars` e `displayCutout` (edge-to-edge obrigatório no Android 15+) e mantém as barras
 * do sistema em modo claro via [ForcarBarrasClarasDaFolha].
 * Vai no `modifier` externo de [androidx.compose.material3.ModalBottomSheet], e não em `contentWindowInsets`:
 * na material3 1.3.1, `BottomSheetDefaults.windowInsets` é só `safeDrawing.only(Bottom)` e `contentWindowInsets`
 * é aplicado dentro do `Surface` acima do `DragHandle`, abrindo um vão em branco mesmo em folha baixa.
 * No `modifier` externo, `InsetsPaddingModifier` reduz apenas `constraints.maxHeight` e desloca o quadro em `top`:
 * a folha baixa permanece no mesmo `y` (`top + (H - top - h) = H - h`) e a folha alta para abaixo do recorte/barra.
 */
internal fun Modifier.topoLivreDaFolha(): Modifier = composed {
    ForcarBarrasClarasDaFolha()
    windowInsetsPadding(
        WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top),
    )
}

/**
 * Coordena o fechamento de uma folha (tocar fora, arrastar e voltar do celular) com gravações em andamento.
 *
 * Resolve três corridas da material3 1.3.1:
 * 1. Tocar fora/arrastar e salvar enquanto a folha desce: a biblioteca termina `hide()` (chamando `onDismissRequest` ou deixando a folha
 *    deslizada para fora) sem chamar `show()`. Ao recusar o fechamento ou ver uma gravação começar durante a descida, a folha volta.
 * 2. Voltar/tocar fora e salvar com a gravação falhando antes de `hide()` acabar: `podeFechar` já voltou a verdadeiro, mas como uma
 *    gravação começou durante a descida, a folha volta para mostrar o erro (se deu certo, a própria tela tira a folha da composição e
 *    cancela o escopo).
 * 3. Corrida de 1 quadro entre `sheetState.hide()`/`aoDispensar` e o início de uma gravação antes do `SideEffect` rodar: [podeFecharAoVivo]
 *    permite consultar o estado vivo (ex.: `State` de `busy`) imediatamente, inclusive dentro do `snapshotFlow` de [vigiar].
 */
@OptIn(ExperimentalMaterial3Api::class)
internal class FechamentoDaFolha internal constructor(
    private val sheetState: SheetState,
    private val escopo: CoroutineScope,
    podeFecharInicial: Boolean,
    onFecharInicial: () -> Unit,
    podeFecharAoVivoInicial: (() -> Boolean)? = null,
) {
    internal var podeFecharAgora by mutableStateOf(podeFecharInicial)
    internal var gravacoesIniciadas by mutableIntStateOf(0)
    internal var podeFecharAoVivo: (() -> Boolean)? = podeFecharAoVivoInicial
    internal var fecharAgora: () -> Unit = onFecharInicial

    // Só passa a vigiar a folha depois que a animação inicial de abertura saiu de Hidden (abrir já ocupado não muda nada).
    private var jaAbriu = false
    private var gravacoesNaDescida: Int? = null
    private var descidaRecusada = false
    private var fechou = false
    private var voltarJob: Job? = null
    private var reabrirJob: Job? = null
    private var descartado = false

    private fun podeFecharEfetivo(): Boolean =
        podeFecharAgora && (podeFecharAoVivo?.invoke() ?: true)

    val aoDispensar: () -> Unit = {
        if (!descartado) {
            val interrompida = descidaRecusada || (gravacoesNaDescida != null && gravacoesNaDescida != gravacoesIniciadas)
            if (!podeFecharEfetivo() || interrompida) {
                descidaRecusada = true
                reabrir()
            } else {
                fecharUmaVez()
            }
        }
    }

    internal fun voltar(passoAnterior: (() -> Unit)?) {
        when {
            descartado || !podeFecharEfetivo() -> Unit
            passoAnterior != null -> passoAnterior()
            else -> {
                val base = gravacoesIniciadas
                voltarJob = escopo.launch {
                    if (descartado || !podeFecharEfetivo() || gravacoesIniciadas != base) return@launch
                    gravacoesNaDescida = base
                    sheetState.hide()
                    if (descartado) return@launch
                    if (!podeFecharEfetivo() || descidaRecusada || gravacoesIniciadas != base) {
                        descidaRecusada = true
                        reabrir()
                    } else if (!sheetState.isVisible) {
                        fecharUmaVez()
                    }
                }
            }
        }
    }

    internal suspend fun vigiar() {
        snapshotFlow {
            EstadoDescida(
                indoEsconder = sheetState.targetValue == SheetValue.Hidden,
                podeFechar = podeFecharEfetivo(),
                gravacoes = gravacoesIniciadas,
            )
        }.collect { estado ->
            if (descartado) return@collect
            if (!estado.indoEsconder) {
                jaAbriu = true
                gravacoesNaDescida = null
                descidaRecusada = false
                fechou = false
                return@collect
            }
            if (!jaAbriu) return@collect
            val base = gravacoesNaDescida ?: estado.gravacoes.also { gravacoesNaDescida = it }
            if (!estado.podeFechar || estado.gravacoes != base) {
                descidaRecusada = true
                reabrir()
            }
        }
    }

    internal fun descartar() {
        descartado = true
        voltarJob?.cancel()
        reabrirJob?.cancel()
    }

    private fun reabrir() {
        if (descartado || reabrirJob?.isActive == true) return
        reabrirJob = escopo.launch { sheetState.show() }
    }

    private fun fecharUmaVez() {
        if (descartado || fechou) return
        fechou = true
        fecharAgora()
    }

    private data class EstadoDescida(
        val indoEsconder: Boolean,
        val podeFechar: Boolean,
        val gravacoes: Int,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberFechamentoDaFolha(
    sheetState: SheetState,
    podeFechar: Boolean,
    onFechar: () -> Unit,
    podeFecharAoVivo: (() -> Boolean)? = null,
): FechamentoDaFolha {
    val escopo = rememberCoroutineScope()
    val fechamento = remember(sheetState, escopo) {
        FechamentoDaFolha(sheetState, escopo, podeFechar, onFechar, podeFecharAoVivo)
    }
    SideEffect {
        if (fechamento.podeFecharAgora && !podeFechar) {
            fechamento.gravacoesIniciadas++
        }
        fechamento.podeFecharAgora = podeFechar
        fechamento.podeFecharAoVivo = podeFecharAoVivo
        fechamento.fecharAgora = onFechar
    }
    LaunchedEffect(fechamento) { fechamento.vigiar() }
    DisposableEffect(fechamento) { onDispose { fechamento.descartar() } }
    return fechamento
}

/**
 * O voltar do celular numa folha aberta com [FolhaSemVoltarProprio]. Chamar DENTRO do conteúdo da folha: é a janela dela que recebe o
 * voltar, e um BackHandler do lado de fora nunca é chamado. Enquanto `podeFechar` é falso o voltar é engolido. Com [passoAnterior] a
 * folha só volta um passo; sem ele, desliza para fora e fecha via [fechamento].
 */
@Composable
internal fun VoltarDaFolha(
    fechamento: FechamentoDaFolha,
    passoAnterior: (() -> Unit)? = null,
) {
    BackHandler { fechamento.voltar(passoAnterior) }
}
