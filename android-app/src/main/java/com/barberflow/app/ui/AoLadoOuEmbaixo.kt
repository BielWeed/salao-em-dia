package com.barberflow.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * [principal] à esquerda e [lateral] à direita, centrados na altura, como uma Row em que o principal tem o peso. Quando o que
 * sobra ao lado obrigaria o principal a partir uma palavra (ou ficar mais estreito que [larguraMinima], em pixels), o
 * [lateral] desce para a linha de baixo. Cada um tem um nó raiz; o [lateral] pode não ter nenhum. [vao] separa os dois quando
 * ficam lado a lado; [recuoEmbaixo] alinha o [lateral] que desceu (negativo tira o respiro interno de um botão de texto).
 */
@Composable
internal fun AoLadoOuEmbaixo(
    principal: @Composable () -> Unit,
    lateral: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    larguraMinima: Int = 0,
    sempreAoLado: Boolean = false,
    vaoEmbaixo: Dp = 0.dp,
    vao: Dp = 0.dp,
    recuoEmbaixo: Dp = 0.dp,
    alinhamento: Alignment.Vertical = Alignment.CenterVertically,
) {
    Layout(contents = listOf(principal, lateral), modifier = modifier) { (principais, laterais), limites ->
        val solto = limites.copy(minWidth = 0, minHeight = 0)
        val lado = laterais.firstOrNull()?.measure(solto)
        val meio = principais.first()
        val largura = limites.maxWidth
        val sobra = (largura - (lado?.let { it.width + vao.roundToPx() } ?: 0)).coerceAtLeast(0)
        if (lado == null || sempreAoLado || maxOf(meio.minIntrinsicWidth(Constraints.Infinity), larguraMinima) <= sobra) {
            val corpo = meio.measure(solto.copy(minWidth = sobra, maxWidth = sobra))
            val altura = maxOf(corpo.height, lado?.height ?: 0)
            layout(largura, altura) {
                corpo.placeRelative(0, alinhamento.align(corpo.height, altura))
                lado?.placeRelative(largura - lado.width, alinhamento.align(lado.height, altura))
            }
        } else {
            val corpo = meio.measure(solto.copy(minWidth = largura, maxWidth = largura))
            val espaco = vaoEmbaixo.roundToPx()
            layout(largura, corpo.height + espaco + lado.height) {
                corpo.placeRelative(0, 0)
                lado.placeRelative(recuoEmbaixo.roundToPx(), corpo.height + espaco)
            }
        }
    }
}
