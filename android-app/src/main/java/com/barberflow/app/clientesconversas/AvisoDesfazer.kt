package com.barberflow.app.clientesconversas

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.ui.estiloSemPartirPalavra
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Quanto a faixa fica no ar, no mínimo (um toque de dedo hesitante e um leitor de tela precisam de tempo). */
internal const val AVISO_DESFAZER_MS = 10_000L

/** Opacidade do rótulo "Desfazer" quando ocupado: mantém aspecto suave e garante contraste >= 4.5:1 sobre secondary. */
internal const val AVISO_DESFAZER_OCUPADO_ALPHA = 0.6f

/**
 * O lugar do botão flutuante "Novo cliente": mostra o botão, ou, enquanto houver [aviso], a faixa "Bruno Lima bloqueado.
 * Desfazer" NO LUGAR dele (tela 03d), para nada cobrir a última pessoa da lista. Quem usa decide quando o aviso entra e sai:
 * [onSumir] vem depois de [AVISO_DESFAZER_MS], [onDesfazer] vem do toque, e depois de qualquer um dos dois o dono do aviso
 * o troca ou o apaga (a faixa não se apaga sozinha ao desfazer). [avisoId] muda a cada bloqueio: um segundo bloqueio com o
 * MESMO texto reinicia os 10 s em vez de herdar o cronômetro do primeiro. [ocupado] (há outra gravação em andamento)
 * desliga o Desfazer: tocar nele agora não faria nada e o dono perderia a chance.
 */
@Composable
internal fun FabOuAvisoDesfazer(
    aviso: String?,
    onDesfazer: () -> Unit,
    onSumir: () -> Unit,
    fab: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    avisoId: Int = 0,
    ocupado: Boolean = false,
    reabilitarDesfazer: Int = 0,
    esperar: suspend (Long) -> Unit = { withContext(Dispatchers.Main.immediate) { delay(it) } },
) {
    Box(modifier) {
        if (aviso != null) {
            key(avisoId) {
                AvisoDesfazer(
                    mensagem = aviso,
                    onDesfazer = onDesfazer,
                    onSumir = onSumir,
                    modifier = Modifier.fillMaxWidth(),
                    ocupado = ocupado,
                    reabilitarDesfazer = reabilitarDesfazer,
                    esperar = esperar,
                )
            }
        } else {
            Box(Modifier.align(Alignment.CenterEnd)) { fab() }
        }
    }
}

/**
 * A faixa escura com a mensagem e o Desfazer. O leitor de tela anuncia a mensagem quando ela aparece (liveRegion). Uma
 * mensagem nova reinicia a contagem: quem foi bloqueado por último ganha os seus 10 s inteiros. Com o serviço de acessibilidade
 * ligado o tempo cresce, como no Snackbar do Material. [esperar] é o relógio (só o teste troca). O Desfazer tem 48 dp de toque e só vale uma vez por aviso: duas batidas
 * seguidas não desfazem duas vezes. Com [ocupado] ele fica desligado; se a gravação que ocupava terminar e a faixa ainda
 * estiver aí (o toque foi recusado), ele volta a valer.
 */
@Composable
internal fun AvisoDesfazer(
    mensagem: String,
    onDesfazer: () -> Unit,
    onSumir: () -> Unit,
    modifier: Modifier = Modifier,
    ocupado: Boolean = false,
    reabilitarDesfazer: Int = 0,
    esperar: suspend (Long) -> Unit = { withContext(Dispatchers.Main.immediate) { delay(it) } },
) {
    val cores = MaterialTheme.colorScheme
    val sumir by rememberUpdatedState(onSumir)
    val acessibilidade = LocalAccessibilityManager.current
    var usado by remember(mensagem) { mutableStateOf(false) }
    var expirado by remember(mensagem, ocupado) { mutableStateOf(false) }
    // Um toque que o host recusou (ou que falhou na escrita do banco) deixa a faixa no ar: quando a fila esvazia ou
    // reabilitarDesfazer muda, o botão volta a valer sem reiniciar os 10 s da faixa.
    LaunchedEffect(ocupado, reabilitarDesfazer) { if (!ocupado) usado = false }
    LaunchedEffect(mensagem, ocupado) {
        expirado = false
        if (!ocupado) {
            val espera = acessibilidade?.calculateRecommendedTimeoutMillis(
                AVISO_DESFAZER_MS,
                containsIcons = false,
                containsText = true,
                containsControls = true,
            ) ?: AVISO_DESFAZER_MS
            esperar(espera)
            expirado = true
            sumir()
        }
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = cores.secondary,
        contentColor = cores.onSecondary,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 52.dp).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val estiloBase = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp)
            val densidade = LocalDensity.current
            val medidor = rememberTextMeasurer()
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 16.dp),
            ) {
                val larguraPx = constraints.maxWidth
                val estilo = remember(mensagem, estiloBase, larguraPx, densidade, medidor) {
                    estiloSemPartirPalavra(mensagem, estiloBase, larguraPx, medidor)
                }
                Text(
                    text = mensagem,
                    style = estilo,
                    color = cores.onSecondary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Box(
                modifier = Modifier
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clickable(enabled = !usado && !ocupado && !expirado, role = Role.Button) {
                        // Também aqui, não só no enabled: duas batidas no mesmo quadro ou um toque logo após o tempo vencer
                        // chegam antes de a tela recompor.
                        if (!usado && !ocupado && !expirado) {
                            usado = true
                            onDesfazer()
                        }
                    }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = ClientesTextos.DESFAZER,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                    color = cores.primaryContainer.copy(alpha = if (ocupado) AVISO_DESFAZER_OCUPADO_ALPHA else 1f),
                )
            }
        }
    }
}
