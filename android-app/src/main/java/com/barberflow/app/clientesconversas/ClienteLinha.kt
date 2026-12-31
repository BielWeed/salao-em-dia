package com.barberflow.app.clientesconversas

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.EmojiPeople
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.barberflow.app.barbearia.hasSearchTextLetter
import com.barberflow.app.ui.estiloSemPartirPalavra
import com.barberflow.app.ui.rememberAvatarInitialsStyle
import com.barberflow.app.ui.theme.BarberColors

/** O desenho de cada ícone de estado (significado fixo, ver `ConversaIcone`). */
internal fun ConversaIcone.imageVector(): ImageVector = when (this) {
    ConversaIcone.RELOGIO -> Icons.Outlined.Schedule
    ConversaIcone.MAO -> Icons.Outlined.EmojiPeople
    ConversaIcone.INTERROGACAO -> Icons.Outlined.HelpOutline
    ConversaIcone.BALOES -> Icons.Outlined.Forum
    ConversaIcone.PROIBIDO -> Icons.Outlined.Block
    ConversaIcone.VISTO -> Icons.Outlined.Check
    ConversaIcone.ALERTA -> Icons.Outlined.WarningAmber
}

/** Acima desta escala de letra (2x é a maior do Android) a data desce para uma linha própria, para nunca cortar o nome. */
private const val ESCALA_DATA_EMBAIXO = 1.6f

/** Tudo que a linha gasta de largura fora da coluna do nome: margens 16 + 14, avatar 40, vãos 16 + 8 e a seta 18. */
private val FORA_DA_COLUNA = 112.dp

private val LINHA_NOME = 20.sp
private val LINHA_PEQUENA = 17.sp

/**
 * A linha única de todas as listas de Clientes (telas 01, 02, 03 e 12b): 72 dp, 80 dp quando tem terceira linha (Com você).
 * Avatar com iniciais, ou ícone de pessoa quando não há nome certo; nome com a data na MESMA linha (à direita); segunda
 * linha com o selo de estado; terceira linha só em Com você. Com letra muito grande a data desce e a linha cresce; também
 * desce quando, ao lado dela, um telefone (ou um nome que caiba inteiro sem ela, ou qualquer nome com letra aumentada)
 * sairia cortado. A linha inteira é um toque de 48 dp ou mais; o leitor de tela lê o conjunto ("Bruno Lima, Com você ·
 * volta 09:58, Veio 3 dez").
 *
 * [comDivisoria]: o filete de cima, que começa depois do avatar (a primeira linha de um cartão não tem).
 */
@Composable
internal fun ClienteLinha(
    linha: ClienteLinhaModelo,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    comDivisoria: Boolean = false,
    enabled: Boolean = true,
) {
    val cores = MaterialTheme.colorScheme
    val densidade = LocalDensity.current
    val estiloDoNome = MaterialTheme.typography.titleMedium.copy(lineHeight = LINHA_NOME)
    val estiloDaData = estiloDaData(linha)
    val medidor = rememberTextMeasurer()
    // Quem não é cliente é identificado só pelo telefone: ele nunca pode sair cortado.
    val ehTelefone = !hasSearchTextLetter(linha.nome)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val coluna = with(densidade) { (maxWidth - FORA_DA_COLUNA).roundToPx() }
        val folgaDataPx = with(densidade) { 12.dp.roundToPx() }
        val dataEmbaixo = remember(linha.nome, linha.data, estiloDoNome, estiloDaData, coluna, densidade.fontScale, ehTelefone, medidor) {
            linha.data != null && (
                densidade.fontScale >= ESCALA_DATA_EMBAIXO || run {
                    val larguraNome = medidor.measure(linha.nome, estiloDoNome).size.width
                    val larguraData = medidor.measure(linha.data, estiloDaData).size.width
                    val naoCabeAoLado = larguraNome + larguraData + folgaDataPx > coluna
                    if (densidade.fontScale > 1f || ehTelefone) {
                        naoCabeAoLado
                    } else {
                        // Em 1x, só desce a data para nomes comuns que cabem inteiros sem ela; nomes gigantes mantêm 1 linha com reticências.
                        naoCabeAoLado && larguraNome <= coluna
                    }
                }
                )
        }
        // Embaixo de "Volta sozinho às 10:06" uma hora solta confunde: ali ela diz o que é.
        val data = if (dataEmbaixo && linha.terceiraLinha != null) linha.data?.let(ClientesTextos::ultimaMensagem) else linha.data
        val descricao = listOfNotNull(linha.nome, linha.segundaLinha, linha.terceiraLinha, data).joinToString(", ")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (linha.terceiraLinha != null) 80.dp else 72.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = { if (enabled) onClick() })
                .semantics { contentDescription = descricao }
                .padding(start = 16.dp, end = 14.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(linha, medidor)
            Spacer(Modifier.width(16.dp))
            Column(
                // O contêiner limpa a árvore mesclada sem apagar os nós de texto da árvore sem mesclar (GetTextLayoutResult).
                modifier = Modifier
                    .weight(1f)
                    .clearAndSetSemantics {},
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val cortaEmUmaLinha = !dataEmbaixo && linha.data != null
                    Text(
                        text = linha.nome,
                        style = estiloDoNome,
                        color = cores.onSurface,
                        maxLines = when {
                            cortaEmUmaLinha -> 1
                            ehTelefone -> Int.MAX_VALUE
                            else -> if (densidade.fontScale > 1f) Int.MAX_VALUE else 2
                        },
                        overflow = if (ehTelefone || (!cortaEmUmaLinha && densidade.fontScale > 1f)) TextOverflow.Clip else TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!dataEmbaixo && data != null) {
                        Spacer(Modifier.width(12.dp))
                        Data(linha, data)
                    }
                }
                linha.segundaLinha?.let { Selo(it, linha.icone, medidor) }
                linha.terceiraLinha?.let { terceira ->
                    Text(
                        text = terceira,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = LINHA_PEQUENA, letterSpacing = 0.sp),
                        // "Só volta quando você devolver" é o único estado sem prazo: ganha o tom forte.
                        color = if (terceira == ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER) cores.onSurface else cores.onSurfaceVariant,
                    )
                }
                if (dataEmbaixo && data != null) Data(linha, data, Modifier.padding(top = 3.dp))
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = cores.outline,
                modifier = Modifier.size(18.dp),
            )
        }
        if (comDivisoria) {
            HorizontalDivider(modifier = Modifier.padding(start = 72.dp), thickness = 1.dp, color = cores.surfaceVariant)
        }
    }
}

@Composable
private fun estiloDaData(linha: ClienteLinhaModelo): TextStyle = MaterialTheme.typography.bodySmall.copy(
    fontSize = 13.sp,
    lineHeight = LINHA_PEQUENA,
    letterSpacing = 0.sp,
    fontWeight = if (linha.dataDeHoje) FontWeight.Medium else FontWeight.Normal,
)

@Composable
private fun Data(linha: ClienteLinhaModelo, texto: String, modifier: Modifier = Modifier) {
    val cores = MaterialTheme.colorScheme
    Text(
        text = texto,
        style = estiloDaData(linha),
        color = if (linha.dataDeHoje) cores.primary else cores.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * Segunda linha: o selo de estado (ícone com significado fixo + texto) ou, sem ícone, só o texto em cinza.
 *
 * [ajustaPalavra] falso: o texto só quebra de linha, sem encolher para a maior palavra caber. É obrigatório dentro de
 * [com.barberflow.app.ui.AoLadoOuEmbaixo], que pergunta a largura mínima do conteúdo: o BoxWithConstraints do ajuste não
 * responde a essa pergunta e derruba a tela com letra grande.
 */
@Composable
internal fun Selo(texto: String, icone: ConversaIcone?, medidor: TextMeasurer, ajustaPalavra: Boolean = true) {
    val cores = MaterialTheme.colorScheme
    val (corIcone, corTexto, peso) = when (icone) {
        ConversaIcone.MAO, ConversaIcone.INTERROGACAO, ConversaIcone.BALOES, ConversaIcone.ALERTA ->
            Triple(BarberColors.WaitingDot, BarberColors.WaitingText, FontWeight.Medium)
        ConversaIcone.RELOGIO -> Triple(cores.onSurfaceVariant, cores.onSurface, FontWeight.Medium)
        ConversaIcone.PROIBIDO -> Triple(cores.onSurfaceVariant, cores.onSurfaceVariant, FontWeight.Medium)
        ConversaIcone.VISTO -> Triple(BarberColors.Ok, BarberColors.OkText, FontWeight.Medium)
        null -> Triple(cores.onSurfaceVariant, cores.onSurfaceVariant, FontWeight.Normal)
    }
    val densidade = LocalDensity.current
    // O ícone acompanha o tamanho da letra (16 sp): com letra grande ele não fica miúdo ao lado do texto.
    val lado = with(densidade) { 16.sp.toDp() }
    val estiloBase = MaterialTheme.typography.bodySmall.copy(
        fontSize = 13.sp,
        lineHeight = LINHA_PEQUENA,
        letterSpacing = 0.sp,
        fontWeight = peso,
    )
    Row(verticalAlignment = Alignment.Top) {
        if (icone != null) {
            Icon(
                imageVector = icone.imageVector(),
                contentDescription = null,
                tint = corIcone,
                modifier = Modifier.size(lado).padding(top = 0.5.dp),
            )
            Spacer(Modifier.width(4.dp))
        }
        if (ajustaPalavra && densidade.fontScale > 1f) {
            BoxWithConstraints(Modifier.weight(1f)) {
                val larguraPx = constraints.maxWidth
                val estilo = remember(texto, estiloBase, larguraPx, densidade, medidor) {
                    estiloSemPartirPalavra(texto, estiloBase, larguraPx, medidor)
                }
                Text(
                    text = texto,
                    style = estilo,
                    color = corTexto,
                    maxLines = Int.MAX_VALUE,
                    overflow = TextOverflow.Clip,
                )
            }
        } else {
            Text(
                text = texto,
                style = estiloBase,
                color = corTexto,
                maxLines = if (ajustaPalavra) 3 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Avatar(linha: ClienteLinhaModelo, medidor: TextMeasurer) {
    val cores = MaterialTheme.colorScheme
    val fundo: Color = if (linha.dataDeHoje) cores.primaryContainer else cores.surfaceVariant
    val tom: Color = when {
        linha.dataDeHoje -> cores.onPrimaryContainer
        linha.bloqueado -> cores.onSurfaceVariant
        else -> cores.onSurfaceVariant
    }
    Box(
        modifier = Modifier.size(40.dp).clip(CircleShape).background(fundo),
        contentAlignment = Alignment.Center,
    ) {
        if (linha.iniciais != null) {
            val estilo = rememberAvatarInitialsStyle(
                iniciais = linha.iniciais,
                estiloBase = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                diametro = 40.dp,
                medidor = medidor,
            )
            Box(Modifier.clearAndSetSemantics {}) {
                Text(
                    text = linha.iniciais,
                    style = estilo,
                    color = tom,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        } else {
            Icon(imageVector = Icons.Outlined.PersonOutline, contentDescription = null, tint = tom, modifier = Modifier.size(20.dp))
        }
    }
}
