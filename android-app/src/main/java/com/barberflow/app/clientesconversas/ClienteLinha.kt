package com.barberflow.app.clientesconversas

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

private val LINHA_NOME = 20.sp
private val LINHA_PEQUENA = 17.sp

/**
 * A linha única de todas as listas de Clientes (telas 01, 02, 03 e 12b): 72 dp, 80 dp quando tem terceira linha (Com você).
 * Avatar com iniciais, ou ícone de pessoa quando não há nome certo; nome com a data na MESMA linha (à direita); segunda
 * linha com o selo de estado; terceira linha só em Com você. Com letra muito grande a data desce e a linha cresce. A linha
 * inteira é um toque de 48 dp ou mais; o leitor de tela lê o conjunto ("Bruno Lima, Com você · volta 09:58, Veio 3 dez").
 *
 * [comDivisoria]: o filete de cima, que começa depois do avatar (a primeira linha de um cartão não tem).
 */
@Composable
internal fun ClienteLinha(
    linha: ClienteLinhaModelo,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    comDivisoria: Boolean = false,
) {
    val cores = MaterialTheme.colorScheme
    val dataEmbaixo = LocalDensity.current.fontScale >= ESCALA_DATA_EMBAIXO && linha.data != null
    val descricao = remember(linha) {
        listOfNotNull(linha.nome, linha.segundaLinha, linha.terceiraLinha, linha.data).joinToString(", ")
    }
    Box(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (linha.terceiraLinha != null) 80.dp else 72.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = descricao }
                .padding(start = 16.dp, end = 14.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(linha)
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = linha.nome,
                        style = MaterialTheme.typography.titleMedium.copy(lineHeight = LINHA_NOME),
                        color = cores.onSurface,
                        maxLines = if (dataEmbaixo) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!dataEmbaixo && linha.data != null) {
                        Spacer(Modifier.width(12.dp))
                        Data(linha)
                    }
                }
                linha.segundaLinha?.let { Selo(it, linha.icone) }
                linha.terceiraLinha?.let { terceira ->
                    Text(
                        text = terceira,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = LINHA_PEQUENA, letterSpacing = 0.sp),
                        // "Só volta quando você devolver" é o único estado sem prazo: ganha o tom forte.
                        color = if (terceira == ClientesTextos.SO_VOLTA_QUANDO_DEVOLVER) cores.onSurface else cores.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (dataEmbaixo) Data(linha, Modifier.padding(top = 3.dp))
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
private fun Data(linha: ClienteLinhaModelo, modifier: Modifier = Modifier) {
    val cores = MaterialTheme.colorScheme
    Text(
        text = linha.data.orEmpty(),
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = 13.sp,
            lineHeight = LINHA_PEQUENA,
            letterSpacing = 0.sp,
            fontWeight = if (linha.dataDeHoje) FontWeight.Medium else FontWeight.Normal,
        ),
        color = if (linha.dataDeHoje) cores.primary else cores.onSurfaceVariant,
        maxLines = 1,
        modifier = modifier,
    )
}

/** Segunda linha: o selo de estado (ícone com significado fixo + texto) ou, sem ícone, só o texto em cinza. */
@Composable
private fun Selo(texto: String, icone: ConversaIcone?) {
    val cores = MaterialTheme.colorScheme
    val (corIcone, corTexto, peso) = when (icone) {
        ConversaIcone.MAO, ConversaIcone.INTERROGACAO, ConversaIcone.BALOES, ConversaIcone.ALERTA ->
            Triple(BarberColors.WaitingDot, BarberColors.WaitingText, FontWeight.Medium)
        ConversaIcone.RELOGIO -> Triple(cores.onSurfaceVariant, cores.onSurface, FontWeight.Medium)
        ConversaIcone.PROIBIDO -> Triple(cores.onSurfaceVariant, cores.onSurfaceVariant, FontWeight.Medium)
        ConversaIcone.VISTO -> Triple(BarberColors.Ok, BarberColors.OkText, FontWeight.Medium)
        null -> Triple(cores.onSurfaceVariant, cores.onSurfaceVariant, FontWeight.Normal)
    }
    // O ícone acompanha o tamanho da letra (16 sp): com letra grande ele não fica miúdo ao lado do texto.
    val lado = with(LocalDensity.current) { 16.sp.toDp() }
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
        Text(
            text = texto,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = LINHA_PEQUENA, letterSpacing = 0.sp, fontWeight = peso),
            color = corTexto,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Avatar(linha: ClienteLinhaModelo) {
    val cores = MaterialTheme.colorScheme
    val fundo: Color = if (linha.dataDeHoje) cores.primaryContainer else cores.surfaceVariant
    val tom: Color = when {
        linha.dataDeHoje -> cores.onPrimaryContainer
        linha.bloqueado -> cores.outline
        else -> cores.onSurfaceVariant
    }
    Box(
        modifier = Modifier.size(40.dp).clip(CircleShape).background(fundo),
        contentAlignment = Alignment.Center,
    ) {
        if (linha.iniciais != null) {
            Text(
                text = linha.iniciais,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                color = tom,
                maxLines = 1,
                softWrap = false,
            )
        } else {
            Icon(imageVector = Icons.Outlined.PersonOutline, contentDescription = null, tint = tom, modifier = Modifier.size(20.dp))
        }
    }
}
