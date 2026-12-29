package com.barberflow.app.clientesconversas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.barberflow.app.ui.estiloSemPartirPalavra

/** A partir daqui os dois botões vão um embaixo do outro (o desenho empilha quando o texto não cabe lado a lado). */
internal const val ESCALA_BOTOES_EMPILHADOS = 1.3f

/**
 * A confirmação das folhas da tela Clientes, como no desenho (05, 04h): título, explicação e dois botões em pílula,
 * "Cancelar" com contorno e a ação com fundo cheio. [destrutiva]: vermelho (bloquear, remover); senão a cor do app
 * (desbloquear, separar). Só cores que o tema já tem.
 *
 * É própria da tela Clientes de propósito: não reaproveita as confirmações do painel antigo de Conversas, que saiu.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfirmacaoPilula(
    titulo: String,
    mensagem: String,
    confirmar: String,
    destrutiva: Boolean,
    ocupado: Boolean,
    onConfirmar: () -> Unit,
    onCancelar: () -> Unit,
    confirmarHabilitado: Boolean = !ocupado,
) {
    val cores = MaterialTheme.colorScheme
    val medidor = rememberTextMeasurer()
    val estiloBotao = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
    val empilhaPorLetra = LocalDensity.current.fontScale >= ESCALA_BOTOES_EMPILHADOS
    // Largura nossa (24 dp de cada lado, como no desenho) em vez da do sistema, que varia de aparelho para aparelho.
    BasicAlertDialog(
        onDismissRequest = { if (!ocupado) onCancelar() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = cores.surface,
            tonalElevation = 0.dp,
            modifier = Modifier.padding(horizontal = 24.dp).widthIn(max = 560.dp).fillMaxWidth(),
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 24.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val larguraPx = constraints.maxWidth
                    val densidade = LocalDensity.current
                    val estiloBase = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp)
                    val estiloTitulo = remember(titulo, estiloBase, larguraPx, densidade, medidor) {
                        estiloSemPartirPalavra(titulo, estiloBase, larguraPx, medidor)
                    }
                    Text(
                        text = titulo,
                        style = estiloTitulo,
                        color = cores.onSurface,
                        maxLines = Int.MAX_VALUE,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 24.dp)) {
                    val larguraPx = constraints.maxWidth
                    val densidade = LocalDensity.current
                    val estiloBase = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp)
                    val estiloMensagem = remember(mensagem, estiloBase, larguraPx, densidade, medidor) {
                        estiloSemPartirPalavra(mensagem, estiloBase, larguraPx, medidor)
                    }
                    Text(
                        text = mensagem,
                        style = estiloMensagem,
                        color = cores.onSurfaceVariant,
                        maxLines = Int.MAX_VALUE,
                    )
                }
                val cancelar: @Composable (Modifier) -> Unit = { modificador ->
                    Pilula(ClientesTextos.CANCELAR, !ocupado, modificador, onCancelar, cores.surface, cores.onSurface, BorderStroke(1.dp, cores.outline))
                }
                val acao: @Composable (Modifier) -> Unit = { modificador ->
                    Pilula(
                        rotulo = confirmar,
                        habilitado = confirmarHabilitado,
                        modificador = modificador,
                        onClick = onConfirmar,
                        fundo = if (destrutiva) cores.error else cores.primary,
                        tom = if (destrutiva) cores.onError else cores.onPrimary,
                        borda = null,
                    )
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val metade = (maxWidth - 12.dp) / 2
                    val maiorRotulo = listOf(ClientesTextos.CANCELAR, confirmar).maxOf {
                        with(LocalDensity.current) { medidor.measure(it, estiloBotao).size.width.toDp() }
                    }
                    // 32 dp desconta o respiro horizontal (16 dp de cada lado) dentro da pílula.
                    val empilha = empilhaPorLetra || maiorRotulo > metade - 32.dp
                    if (empilha) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            cancelar(Modifier.fillMaxWidth())
                            acao(Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            cancelar(Modifier.weight(1f))
                            acao(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Pilula(
    rotulo: String,
    habilitado: Boolean,
    modificador: Modifier,
    onClick: () -> Unit,
    fundo: Color,
    tom: Color,
    borda: BorderStroke?,
) {
    Surface(
        onClick = onClick,
        enabled = habilitado,
        modifier = modificador.heightIn(min = 48.dp).semantics { role = Role.Button },
        shape = RoundedCornerShape(24.dp),
        color = fundo,
        contentColor = tom,
        border = borda,
    ) {
        Box(
            modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            BoxWithConstraints {
                val medidorRotulo = rememberTextMeasurer()
                val densidade = LocalDensity.current
                val larguraPx = constraints.maxWidth
                val estiloBase = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium)
                val estiloRotulo = remember(rotulo, estiloBase, larguraPx, densidade, medidorRotulo) {
                    estiloSemPartirPalavra(rotulo, estiloBase, larguraPx, medidorRotulo)
                }
                Text(
                    text = rotulo,
                    style = estiloRotulo,
                    color = tom,
                    textAlign = TextAlign.Center,
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
    }
}
