package com.barberflow.app.mensagens

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.barberflow.app.conversation.ConversationStyles
import java.util.Locale

data class EstiloOption(
    val id: String,
    val title: String,
    val example: String,
)

data class StylePresetSelection(
    val stylePresetId: String,
    val styleEmojis: Boolean,
    val styleFormal: Boolean,
    val styleConcise: Boolean,
)

/** Opções prontas do cartão "Jeito de falar" com nome simples e uma linha real de exemplo. */
fun stylePresetOptions(): List<EstiloOption> = listOf(
    EstiloOption(
        id = ConversationStyles.PADRAO,
        title = "Padrão",
        example = parseWhatsAppMarkdown(
            ConversationStyles.body("greeting", ConversationStyles.PADRAO, emojis = true, formal = false, concise = false),
        ).text,
    ),
    EstiloOption(
        id = ConversationStyles.FORMAL,
        title = "Formal",
        example = parseWhatsAppMarkdown(
            ConversationStyles.body("greeting", ConversationStyles.FORMAL, emojis = false, formal = true, concise = false),
        ).text,
    ),
    EstiloOption(
        id = ConversationStyles.DESCONTRAIDO,
        title = "Descontraído",
        example = parseWhatsAppMarkdown(
            ConversationStyles.body("greeting", ConversationStyles.DESCONTRAIDO, emojis = true, formal = false, concise = false),
        ).text,
    ),
    EstiloOption(
        id = ConversationStyles.ENXUTO,
        title = "Curto e direto",
        example = "${
            parseWhatsAppMarkdown(
                ConversationStyles.body("greeting", ConversationStyles.ENXUTO, emojis = false, formal = false, concise = true),
            ).text
        } ${
            parseWhatsAppMarkdown(
                ConversationStyles.body("choose_service", ConversationStyles.ENXUTO, emojis = false, formal = false, concise = true),
            ).text
        }",
    ),
)

/** Converte um preset escolhido na combinação exata de flags gravada pelo app (`PERSONALIZADO` cai em `PADRAO`). */
fun presetSelectionFor(presetId: String): StylePresetSelection = when (presetId.trim().uppercase(Locale.ROOT)) {
    ConversationStyles.FORMAL -> StylePresetSelection(
        stylePresetId = ConversationStyles.FORMAL,
        styleEmojis = false,
        styleFormal = true,
        styleConcise = false,
    )
    ConversationStyles.ENXUTO -> StylePresetSelection(
        stylePresetId = ConversationStyles.ENXUTO,
        styleEmojis = false,
        styleFormal = false,
        styleConcise = true,
    )
    ConversationStyles.DESCONTRAIDO -> StylePresetSelection(
        stylePresetId = ConversationStyles.DESCONTRAIDO,
        styleEmojis = true,
        styleFormal = false,
        styleConcise = false,
    )
    else -> StylePresetSelection(
        stylePresetId = ConversationStyles.PADRAO,
        styleEmojis = true,
        styleFormal = false,
        styleConcise = false,
    )
}

/**
 * Converte formatação do WhatsApp (`*negrito*` e `_itálico_`, incluindo combinações como `*_texto_*`)
 * em [AnnotatedString]. Marcadores soltos, vazios ou no meio de palavras ficam como texto normal.
 */
fun parseWhatsAppMarkdown(text: String): AnnotatedString =
    parseWhatsAppMarkdown(text, emptyList())

/**
 * Variante interna que preserva literalmente os intervalos em [literalRanges] (índices inclusivos
 * sobre [text]), impedindo que `*` e `_` dentro de valores crus como chave Pix virem markdown.
 */
internal fun parseWhatsAppMarkdown(
    text: String,
    literalRanges: List<IntRange>,
): AnnotatedString {
    if (text.isEmpty()) return AnnotatedString("")
    val hasLiterals = literalRanges.any { !it.isEmpty() && it.first < text.length && it.last >= 0 }
    return buildAnnotatedString {
        var lineStart = 0
        while (lineStart <= text.length) {
            val newlineIndex = text.indexOf('\n', lineStart)
            val lineEnd = if (newlineIndex == -1) text.length else newlineIndex
            if (lineStart > 0) append('\n')
            val line = text.substring(lineStart, lineEnd)
            val lineLiterals = if (hasLiterals) {
                buildLineLiteralMask(lineStart, line.length, literalRanges)
            } else {
                null
            }
            appendFormattedLine(
                line = line,
                bold = false,
                italic = false,
                literalMask = lineLiterals,
                offset = 0,
            )
            if (newlineIndex == -1) break
            lineStart = newlineIndex + 1
        }
    }
}

private fun buildLineLiteralMask(
    lineStart: Int,
    lineLength: Int,
    literalRanges: List<IntRange>,
): BooleanArray? {
    if (lineLength == 0) return null
    val lineEndExclusive = lineStart + lineLength
    var mask: BooleanArray? = null
    for (range in literalRanges) {
        if (range.isEmpty()) continue
        val overlapStart = maxOf(range.first, lineStart)
        val overlapEndInclusive = minOf(range.last, lineEndExclusive - 1)
        if (overlapStart <= overlapEndInclusive) {
            val target = mask ?: BooleanArray(lineLength).also { mask = it }
            target.fill(true, overlapStart - lineStart, overlapEndInclusive - lineStart + 1)
        }
    }
    return mask
}

private fun AnnotatedString.Builder.appendFormattedLine(
    line: String,
    bold: Boolean,
    italic: Boolean,
    literalMask: BooleanArray?,
    offset: Int,
) {
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        val isLiteral = literalMask != null && literalMask[offset + i]
        if (!isLiteral && ((ch == '*' && !bold) || (ch == '_' && !italic))) {
            val closeIndex = findClosingDelimiter(line, i, ch, literalMask, offset)
            if (closeIndex != null) {
                val style = if (ch == '*') {
                    SpanStyle(fontWeight = FontWeight.Bold)
                } else {
                    SpanStyle(fontStyle = FontStyle.Italic)
                }
                val inner = line.substring(i + 1, closeIndex)
                withStyle(style) {
                    appendFormattedLine(
                        line = inner,
                        bold = bold || ch == '*',
                        italic = italic || ch == '_',
                        literalMask = literalMask,
                        offset = offset + i + 1,
                    )
                }
                i = closeIndex + 1
                continue
            }
        }
        append(ch)
        i++
    }
}

private fun findClosingDelimiter(
    line: String,
    openIndex: Int,
    delim: Char,
    literalMask: BooleanArray?,
    offset: Int,
): Int? {
    if (literalMask != null && literalMask[offset + openIndex]) return null
    // O marcador de abertura não pode ficar colado no meio de uma palavra nem seguido de espaço ou do mesmo marcador.
    if (openIndex > 0 && line[openIndex - 1].isLetterOrDigit()) return null
    val nextIndex = openIndex + 1
    if (nextIndex >= line.length) return null
    val nextChar = line[nextIndex]
    if (nextChar.isWhitespace() || nextChar == delim) return null

    var candidate = nextIndex + 1
    while (candidate < line.length) {
        val candidateLiteral = literalMask != null && literalMask[offset + candidate]
        if (!candidateLiteral && line[candidate] == delim) {
            val prevChar = line[candidate - 1]
            val afterOk = candidate + 1 == line.length || !line[candidate + 1].isLetterOrDigit()
            // "**" logo após um espaço não fecha: o fechamento precisa vir colado em texto de verdade.
            if (!prevChar.isWhitespace() && prevChar != delim && afterOk) {
                return candidate
            }
            // Não atravessa outra abertura do mesmo delimitador antes do fechamento.
            if (!prevChar.isLetterOrDigit() && prevChar != delim && candidate + 1 < line.length) {
                val nextAfterCandidate = line[candidate + 1]
                if (!nextAfterCandidate.isWhitespace() && nextAfterCandidate != delim) {
                    return null
                }
            }
        }
        candidate++
    }
    return null
}
