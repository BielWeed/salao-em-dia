package com.barberflow.app.clientesconversas

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.ui.ladosLivres

// =====================================================================================================================
// O CONTEÚDO DE "CORRIGIR CONVERSA" (06b) E DA ESCOLHA DE CLIENTE
//
// Não é uma folha à parte: a [ClienteDetalheSheet] troca o conteúdo dela por estes (o desenho 06b diz "o MESMO painel troca
// de conteúdo"). Aqui só se desenha; quem grava é a folha de detalhe.
// =====================================================================================================================

/** Voltar + título, a linha de cima das duas telas. */
@Composable
private fun CabecalhoComVoltar(titulo: String, ocupado: Boolean, onVoltar: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Box(
            modifier = Modifier
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(enabled = !ocupado, role = Role.Button, onClick = onVoltar)
                .semantics { contentDescription = ClientesTextos.VOLTAR },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        }
        Text(
            text = titulo,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
        )
    }
}

/**
 * Corrigir conversa (06b). [duasConversas]: a explicação "tem 2 conversas" só aparece quando é verdade (a pessoa tem mesmo
 * duas ativas). "Separar" some para conversa bloqueada: separar é para quem o robô responde, e a bloqueada já não responde.
 */
@Composable
internal fun CorrigirConversaConteudo(
    nomeDoCliente: String,
    item: BlocoWhatsApp.Item,
    duasConversas: Boolean,
    ocupado: Boolean,
    erro: String?,
    onVoltar: () -> Unit,
    onOutroCliente: () -> Unit,
    onSeparar: () -> Unit,
) {
    val cores = MaterialTheme.colorScheme
    CabecalhoComVoltar(ClientesTextos.CORRIGIR_TITULO, ocupado, onVoltar)
    if (duasConversas) {
        Text(
            text = ClientesTextos.corrigirIntro(nomeDoCliente),
            style = MaterialTheme.typography.bodyMedium,
            color = cores.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
    Text(
        text = ClientesTextos.corrigirEstaConversa(item.nomeNoWhatsApp),
        style = MaterialTheme.typography.labelMedium,
        color = cores.onSurfaceVariant,
        modifier = Modifier.padding(top = 24.dp, bottom = 8.dp).semantics { heading() },
    )
    OpcaoCorrigir(Icons.Outlined.SwapHoriz, ClientesTextos.OUTRO_CLIENTE, ClientesTextos.OUTRO_CLIENTE_SUB, !ocupado, onOutroCliente)
    if (!item.bloqueada) {
        // A linha começa depois do círculo (como no desenho): 44 do círculo + 16 de vão.
        HorizontalDivider(modifier = Modifier.padding(start = 60.dp), color = cores.surfaceVariant)
        OpcaoCorrigir(Icons.Outlined.LinkOff, ClientesTextos.separarDe(nomeDoCliente), ClientesTextos.SEPARAR_SUB, !ocupado, onSeparar)
    }
    ErroDaFolha(erro)
}

@Composable
private fun OpcaoCorrigir(icone: ImageVector, titulo: String, sub: String, habilitado: Boolean, onClick: () -> Unit) {
    val cores = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(enabled = habilitado, role = Role.Button, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Círculo bege (o do avatar da lista), não o rosado dos botões: é o do desenho 06b.
        Surface(shape = CircleShape, color = cores.surfaceVariant, modifier = Modifier.size(44.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icone, contentDescription = null, tint = cores.onSurfaceVariant, modifier = Modifier.size(22.dp))
            }
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(text = titulo, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = cores.onSurface)
            Text(text = sub, style = MaterialTheme.typography.bodySmall, color = cores.onSurfaceVariant)
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = cores.outline, modifier = Modifier.size(18.dp))
    }
}

/**
 * A lista de clientes cadastrados para escolher (a que o painel antigo abria em outra janela, agora na mesma folha). Uma
 * lista que ROLA (nada de cortar a 40ª pessoa: um salão tem centenas) e Confirmar só liga com alguém escolhido.
 */
private const val SEM_OUTRO_CLIENTE = "Não há outros clientes cadastrados para ligar esta conversa."

@Composable
internal fun EscolherClienteConteudo(
    titulo: String,
    candidatos: List<ClientEntity>,
    escolhido: String?,
    ocupado: Boolean,
    erro: String?,
    onEscolher: (String) -> Unit,
    onVoltar: () -> Unit,
    onConfirmar: () -> Unit,
    dadosCarregados: Boolean = true,
) {
    val cores = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val confirmarHabilitado = remember(ocupado, dadosCarregados, escolhido, candidatos) {
        !ocupado && dadosCarregados && escolhido != null && candidatos.any { it.id == escolhido }
    }
    val textoAvisoVazio = if (dadosCarregados) SEM_OUTRO_CLIENTE else "Carregando…"
    BoxWithConstraints(Modifier.fillMaxWidth().ladosLivres().navigationBarsPadding()) {
        val alturaDisponivel = maxHeight
        val alturaFinita = alturaDisponivel != Dp.Infinity
        val titleStyle = MaterialTheme.typography.titleLarge
        val bodyStyle = MaterialTheme.typography.bodyMedium
        val candidatosVazios = candidatos.isEmpty()
        // Só rola a folha inteira quando os elementos fixos (cabeçalho, instrução, erro e botões) não deixam ao menos
        // 44 dp úteis para a lista na altura disponível; assim em paisagem normal Confirmar/Voltar/erro ficam à vista sem
        // rolar e, quando o conteúdo passa da altura, a folha toda rola sem esmagar a lista a 0 dp.
        val rolarFolhaToda = remember(
            alturaDisponivel,
            maxWidth,
            density,
            layoutDirection,
            textMeasurer,
            titulo,
            erro,
            candidatosVazios,
            textoAvisoVazio,
            titleStyle,
            bodyStyle,
        ) {
            if (!alturaFinita) {
                false
            } else {
                val larguraTextoPx = with(density) { (maxWidth - 48.dp).coerceAtLeast(0.dp).roundToPx() }
                val larguraTituloPx = with(density) { (maxWidth - 100.dp).coerceAtLeast(0.dp).roundToPx() }
                val alturaTitulo = with(density) {
                    textMeasurer.measure(
                        text = titulo,
                        style = titleStyle,
                        constraints = Constraints(maxWidth = larguraTituloPx),
                    ).size.height.toDp()
                }
                val alturaInstrucao = with(density) {
                    textMeasurer.measure(
                        text = ClientesTextos.ESCOLHER_CLIENTE_TEXTO,
                        style = bodyStyle,
                        constraints = Constraints(maxWidth = larguraTextoPx),
                    ).size.height.toDp()
                }
                val alturaErro = if (erro.isNullOrBlank()) {
                    0.dp
                } else {
                    12.dp + with(density) {
                        textMeasurer.measure(
                            text = erro,
                            style = bodyStyle,
                            constraints = Constraints(maxWidth = larguraTextoPx),
                        ).size.height.toDp()
                    }
                }
                val alturaCabecalho = 4.dp + maxOf(48.dp, alturaTitulo)
                val alturaRodape = 12.dp + 56.dp + 48.dp + 24.dp
                val alturaFixa = alturaCabecalho + 16.dp + alturaInstrucao + alturaErro + alturaRodape
                val alturaMinimaLista = if (candidatosVazios) {
                    val larguraAvisoPx = with(density) { (maxWidth - 80.dp).coerceAtLeast(0.dp).roundToPx() }
                    val alturaAviso = with(density) {
                        textMeasurer.measure(
                            text = textoAvisoVazio,
                            style = bodyStyle,
                            constraints = Constraints(maxWidth = larguraAvisoPx),
                        ).size.height.toDp()
                    }
                    // 8 dp de respiro vertical externo (4 + 4) + 24 dp internos do cartão (12 + 12).
                    32.dp + alturaAviso
                } else {
                    44.dp
                }
                alturaDisponivel < alturaFixa + alturaMinimaLista
            }
        }
        val colunaModifier = Modifier
            .fillMaxWidth()
            .then(if (rolarFolhaToda) Modifier.verticalScroll(scrollState) else Modifier)
            .padding(start = 24.dp, end = 24.dp, bottom = 24.dp)
        Column(colunaModifier) {
            CabecalhoComVoltar(titulo, ocupado, onVoltar)
            Text(
                text = ClientesTextos.ESCOLHER_CLIENTE_TEXTO,
                style = MaterialTheme.typography.bodyMedium,
                color = cores.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
            )
            if (candidatos.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = cores.surfaceVariant,
                ) {
                    Text(
                        text = textoAvisoVazio,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cores.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .let { base -> if (!dadosCarregados) base.semantics { liveRegion = LiveRegionMode.Polite } else base },
                    )
                }
            } else {
                val listaModifier = if (alturaFinita && !rolarFolhaToda) {
                    Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp)
                } else {
                    Modifier.fillMaxWidth().heightIn(max = if (rolarFolhaToda) 220.dp else 320.dp)
                }
                LazyColumn(modifier = listaModifier.selectableGroup()) {
                    items(candidatos, key = { it.id }) { cliente ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .selectable(
                                    selected = escolhido == cliente.id,
                                    enabled = !ocupado && dadosCarregados,
                                    role = Role.RadioButton,
                                ) { onEscolher(cliente.id) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = escolhido == cliente.id, onClick = null, enabled = !ocupado && dadosCarregados)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(text = cliente.name, style = MaterialTheme.typography.bodyLarge, color = cores.onSurface)
                                if (cliente.phone.isNotBlank()) {
                                    Text(text = formatPhone(cliente.phone), style = MaterialTheme.typography.bodySmall, color = cores.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
            ErroDaFolha(erro)
            Surface(
                onClick = onConfirmar,
                enabled = confirmarHabilitado,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 12.dp).semantics { role = Role.Button },
                shape = RoundedCornerShape(16.dp),
                color = if (confirmarHabilitado) cores.primary else cores.surfaceVariant,
                contentColor = if (confirmarHabilitado) cores.onPrimary else cores.onSurfaceVariant.copy(alpha = 0.8f),
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.heightIn(min = 56.dp)) {
                    Text(text = ClientesTextos.CONFIRMAR, style = MaterialTheme.typography.titleMedium)
                }
            }
            TextButton(
                onClick = onVoltar,
                enabled = !ocupado,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(ClientesTextos.VOLTAR, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** O erro de uma ação, no pé da folha (as ações da folha mostram o motivo aqui em vez de sumir). */
@Composable
internal fun ErroDaFolha(erro: String?) {
    if (erro.isNullOrBlank()) return
    Text(
        text = erro,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Assertive },
    )
}
