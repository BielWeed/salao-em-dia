package com.barberflow.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified

/**
 * [principal] à esquerda e [lateral] à direita, centrados na altura, como uma Row em que o principal tem o peso. Quando o que
 * sobra ao lado obrigaria o principal a partir uma palavra (ou ficar mais estreito que [larguraMinima], em pixels), o
 * [lateral] desce para a linha de baixo. Cada um tem um nó raiz; o [lateral] pode não ter nenhum. [vao] separa os dois quando
 * ficam lado a lado; [recuoEmbaixo] alinha o [lateral] que desceu (negativo tira o respiro interno de um botão de texto).
 * Quando [recuoEmbaixo] é positivo e o [lateral] desce, ele é medido com `largura - recuoEmbaixo` para não vazar à direita.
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
        val lateralNode = laterais.firstOrNull()
        val meio = principais.first()
        val vaoPx = vao.roundToPx()
        if (!limites.hasBoundedWidth) {
            val lado = lateralNode?.measure(solto)
            val meioMedido = meio.measure(solto)
            val larguraUsada = (meioMedido.width + (lado?.let { it.width + vaoPx } ?: 0))
                .coerceIn(limites.minWidth, limites.maxWidth)
            val altura = maxOf(meioMedido.height, lado?.height ?: 0)
                .coerceIn(limites.minHeight, limites.maxHeight)
            layout(larguraUsada, altura) {
                meioMedido.placeRelative(0, alinhamento.align(meioMedido.height, altura))
                lado?.placeRelative(larguraUsada - lado.width, alinhamento.align(lado.height, altura))
            }
        } else {
            val largura = limites.maxWidth
            val recuoPx = recuoEmbaixo.roundToPx().coerceAtLeast(0)
            if (lateralNode == null || sempreAoLado || recuoPx == 0) {
                val lado = lateralNode?.measure(solto)
                val sobra = (largura - (lado?.let { it.width + vaoPx } ?: 0)).coerceAtLeast(0)
                if (lado == null || sempreAoLado || maxOf(meio.minIntrinsicWidth(Constraints.Infinity), larguraMinima) <= sobra) {
                    val corpo = meio.measure(solto.copy(minWidth = sobra, maxWidth = sobra))
                    val altura = maxOf(corpo.height, lado?.height ?: 0)
                        .coerceIn(limites.minHeight, limites.maxHeight)
                    layout(largura, altura) {
                        corpo.placeRelative(0, alinhamento.align(corpo.height, altura))
                        lado?.placeRelative(largura - lado.width, alinhamento.align(lado.height, altura))
                    }
                } else {
                    val corpo = meio.measure(solto.copy(minWidth = largura, maxWidth = largura))
                    val espaco = vaoEmbaixo.roundToPx()
                    val altura = (corpo.height + espaco + lado.height)
                        .coerceIn(limites.minHeight, limites.maxHeight)
                    layout(largura, altura) {
                        corpo.placeRelative(0, 0)
                        lado.placeRelative(recuoEmbaixo.roundToPx(), corpo.height + espaco)
                    }
                }
            } else {
                val larguraLadoNatural = lateralNode.maxIntrinsicWidth(solto.maxHeight)
                val sobra = (largura - larguraLadoNatural - vaoPx).coerceAtLeast(0)
                if (maxOf(meio.minIntrinsicWidth(Constraints.Infinity), larguraMinima) <= sobra) {
                    val lado = lateralNode.measure(solto)
                    val sobraReal = (largura - lado.width - vaoPx).coerceAtLeast(0)
                    val corpo = meio.measure(solto.copy(minWidth = sobraReal, maxWidth = sobraReal))
                    val altura = maxOf(corpo.height, lado.height)
                        .coerceIn(limites.minHeight, limites.maxHeight)
                    layout(largura, altura) {
                        corpo.placeRelative(0, alinhamento.align(corpo.height, altura))
                        lado.placeRelative(largura - lado.width, alinhamento.align(lado.height, altura))
                    }
                } else {
                    val maxLateralEmbaixo = (largura - recuoPx).coerceAtLeast(0)
                    val lado = lateralNode.measure(solto.copy(maxWidth = maxLateralEmbaixo))
                    val corpo = meio.measure(solto.copy(minWidth = largura, maxWidth = largura))
                    val espaco = vaoEmbaixo.roundToPx()
                    val recuoX = recuoPx.coerceIn(0, largura)
                    val altura = (corpo.height + espaco + lado.height)
                        .coerceIn(limites.minHeight, limites.maxHeight)
                    layout(largura, altura) {
                        corpo.placeRelative(0, 0)
                        lado.placeRelative(recuoX, corpo.height + espaco)
                    }
                }
            }
        }
    }
}

private fun palavrasDe(texto: String): List<String> =
    texto.split(' ', '\n', '\r', '\t').filter { it.isNotEmpty() }

/**
 * Largura em pixels da maior palavra (sem quebrar em espaço, quebra de linha ou tabulação) de [texto] no [estilo].
 * Útil como [AoLadoOuEmbaixo] `larguraMinima` quando um número com hífen (ex.: telefone) não pode partir ao lado de um botão.
 */
internal fun maiorPalavraPx(
    texto: String,
    estilo: TextStyle,
    medidor: TextMeasurer,
): Int = palavrasDe(texto)
    .maxOfOrNull { medidor.measure(it, estilo, softWrap = false, maxLines = 1).size.width } ?: 0

/**
 * Reduz o tamanho da fonte de [estilo] só quando alguma palavra de [texto] não cabe inteira em [larguraPx],
 * conferindo a medição real com [medidor] após cada passo para compensar arredondamento de fonte.
 */
internal fun estiloSemPartirPalavra(
    texto: String,
    estilo: TextStyle,
    larguraPx: Int,
    medidor: TextMeasurer,
): TextStyle {
    if (larguraPx <= 0 || larguraPx == Constraints.Infinity || !estilo.fontSize.isSpecified) return estilo
    val palavras = palavrasDe(texto)
    if (palavras.isEmpty()) return estilo
    val limites = Constraints(maxWidth = larguraPx)
    fun cabe(candidato: TextStyle): Boolean =
        palavras.all {
            val medido = medidor.measure(it, candidato, constraints = limites)
            medido.lineCount <= 1 && !medido.didOverflowWidth && medido.size.width <= larguraPx
        }
    if (cabe(estilo)) return estilo
    val maiorPx = palavras.maxOf { medidor.measure(it, estilo, softWrap = false, maxLines = 1).size.width }
    if (maiorPx <= 0) return estilo
    fun escalaEstilo(fator: Float): TextStyle = estilo.copy(
        fontSize = estilo.fontSize * fator,
        lineHeight = if (estilo.lineHeight.isSpecified) estilo.lineHeight * fator else estilo.lineHeight,
    )
    var escala = ((larguraPx.toFloat() / maiorPx.toFloat()) * 0.98f).coerceIn(0.35f, 0.98f)
    var candidato = escalaEstilo(escala)
    var passos = 0
    while (passos++ < 12 && escala > 0.35f && !cabe(candidato)) {
        escala *= 0.96f
        candidato = escalaEstilo(escala)
    }
    return candidato
}

/**
 * Ajusta [estiloBase] para iniciais dentro de um avatar circular de [diametro] sem cortar letras em fonte grande (ex.: 2.0x).
 * Limita a ampliação suave no círculo pequeno e reduz ainda mais com medição real quando pares largos como "MW"
 * passariam da largura útil interna (`diametro - 8.dp`) ou da altura interna (`diametro - 4.dp`).
 */
@Composable
internal fun rememberAvatarInitialsStyle(
    iniciais: String,
    estiloBase: TextStyle,
    diametro: Dp,
    maxFontScale: Float = 1.2f,
    medidor: TextMeasurer = rememberTextMeasurer(),
): TextStyle {
    val densidade = LocalDensity.current
    val larguraUtilPx = with(densidade) { (diametro - 8.dp).coerceAtLeast(16.dp).roundToPx() }
    val alturaMaxPx = with(densidade) { (diametro - 4.dp).coerceAtLeast(16.dp).roundToPx() }
    return remember(iniciais, estiloBase, larguraUtilPx, alturaMaxPx, densidade, medidor, maxFontScale) {
        if (iniciais.isEmpty() || !estiloBase.fontSize.isSpecified) return@remember estiloBase
        val fatorEscala = if (densidade.fontScale > maxFontScale && maxFontScale > 0f) {
            maxFontScale / densidade.fontScale
        } else {
            1f
        }
        fun escalar(estilo: TextStyle, fator: Float): TextStyle = estilo.copy(
            fontSize = estilo.fontSize * fator,
            lineHeight = if (estilo.lineHeight.isSpecified) estilo.lineHeight * fator else estilo.lineHeight,
        )
        var candidato = if (fatorEscala < 1f) escalar(estiloBase, fatorEscala) else estiloBase
        var passos = 0
        while (passos++ < 12) {
            val medido = medidor.measure(
                text = iniciais,
                style = candidato,
                softWrap = false,
                maxLines = 1,
                density = densidade,
            )
            val cabeLargura = !medido.didOverflowWidth && medido.size.width <= larguraUtilPx
            val cabeAltura = !medido.didOverflowHeight && medido.size.height <= alturaMaxPx
            if (cabeLargura && cabeAltura) break
            val razaoLargura = if (medido.size.width > larguraUtilPx && medido.size.width > 0) {
                larguraUtilPx.toFloat() / medido.size.width.toFloat()
            } else {
                1f
            }
            val razaoAltura = if (medido.size.height > alturaMaxPx && medido.size.height > 0) {
                alturaMaxPx.toFloat() / medido.size.height.toFloat()
            } else {
                1f
            }
            val fator = (minOf(razaoLargura, razaoAltura) * 0.96f).coerceIn(0.35f, 0.96f)
            candidato = escalar(candidato, fator)
        }
        candidato
    }
}
