package com.barberflow.app.mensagens

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.barberflow.app.conversation.ConversationStyles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MensagensPresentationTest {

    @Test
    fun `stylePresetOptions exposes only the four ready-made styles with clean examples`() {
        val styles = stylePresetOptions()
        assertEquals(ConversationStyles.presetIds, styles.map { it.id })
        assertEquals(listOf("Padrão", "Formal", "Descontraído", "Curto e direto"), styles.map { it.title })
        styles.forEach { option ->
            assertTrue(option.title.isNotBlank())
            assertTrue(option.example.isNotBlank())
            assertFalse("Exemplo não deve vazar asterisco cru: ${option.example}", option.example.contains('*'))
        }
    }

    @Test
    fun `presetSelectionFor maps the four presets and turns legacy personalizado into padrao`() {
        val padrao = StylePresetSelection(ConversationStyles.PADRAO, styleEmojis = true, styleFormal = false, styleConcise = false)
        assertEquals(padrao, presetSelectionFor(ConversationStyles.PADRAO))
        assertEquals(
            StylePresetSelection(ConversationStyles.FORMAL, styleEmojis = false, styleFormal = true, styleConcise = false),
            presetSelectionFor(ConversationStyles.FORMAL),
        )
        assertEquals(
            StylePresetSelection(ConversationStyles.DESCONTRAIDO, styleEmojis = true, styleFormal = false, styleConcise = false),
            presetSelectionFor(ConversationStyles.DESCONTRAIDO),
        )
        assertEquals(
            StylePresetSelection(ConversationStyles.ENXUTO, styleEmojis = false, styleFormal = false, styleConcise = true),
            presetSelectionFor(ConversationStyles.ENXUTO),
        )
        assertEquals(padrao, presetSelectionFor(ConversationStyles.PERSONALIZADO))
        assertEquals(padrao, presetSelectionFor("DESCONHECIDO"))
    }

    @Test
    fun `parseWhatsAppMarkdown renders bold italic and nested formatting`() {
        val bold = parseWhatsAppMarkdown("*Olá!* Que bom ter você por aqui. ✂️")
        assertEquals("Olá! Que bom ter você por aqui. ✂️", bold.text)
        assertEquals(1, bold.spanStyles.size)
        assertEquals(0, bold.spanStyles[0].start)
        assertEquals(4, bold.spanStyles[0].end)
        assertEquals(FontWeight.Bold, bold.spanStyles[0].item.fontWeight)

        val italic = parseWhatsAppMarkdown("Responda _agora_ se puder.")
        assertEquals("Responda agora se puder.", italic.text)
        assertEquals(1, italic.spanStyles.size)
        assertEquals(9, italic.spanStyles[0].start)
        assertEquals(14, italic.spanStyles[0].end)
        assertEquals(FontStyle.Italic, italic.spanStyles[0].item.fontStyle)

        val nested = parseWhatsAppMarkdown("*_Muito importante_*")
        assertEquals("Muito importante", nested.text)
        assertTrue(nested.spanStyles.any { it.start == 0 && it.end == 16 && it.item.fontWeight == FontWeight.Bold })
        assertTrue(nested.spanStyles.any { it.start == 0 && it.end == 16 && it.item.fontStyle == FontStyle.Italic })
    }

    @Test
    fun `parseWhatsAppMarkdown handles punctuation multiline menus and ignores stray markers`() {
        val menu = parseWhatsAppMarkdown("1️⃣ *Agendar horário*\n📅 *Dia:* 17/09/2026\nDigite (*DD/MM*).")
        assertEquals("1️⃣ Agendar horário\n📅 Dia: 17/09/2026\nDigite (DD/MM).", menu.text)
        val boldTexts = menu.spanStyles
            .filter { it.item.fontWeight == FontWeight.Bold }
            .map { menu.text.substring(it.start, it.end) }
        assertEquals(listOf("Agendar horário", "Dia:", "DD/MM"), boldTexts)

        val stray = parseWhatsAppMarkdown("2 * 3 = 6 e *sem fechar e a_b_c e ** e __")
        assertEquals("2 * 3 = 6 e *sem fechar e a_b_c e ** e __", stray.text)
        assertTrue("Marcadores soltos ou no meio de palavras não criam estilo", stray.spanStyles.isEmpty())

        assertEquals("", parseWhatsAppMarkdown("").text)
    }

    @Test
    fun `parseWhatsAppMarkdown does not cross a new opening delimiter of the same type`() {
        val bold = parseWhatsAppMarkdown("*VIP hoje *Agendar*")
        assertEquals("*VIP hoje Agendar", bold.text)
        assertEquals(1, bold.spanStyles.size)
        assertEquals("Agendar", bold.text.substring(bold.spanStyles[0].start, bold.spanStyles[0].end))
        assertEquals(FontWeight.Bold, bold.spanStyles[0].item.fontWeight)

        val paren = parseWhatsAppMarkdown("*VIP hoje (*Agendar*)")
        assertEquals("*VIP hoje (Agendar)", paren.text)
        assertEquals(1, paren.spanStyles.size)
        assertEquals("Agendar", paren.text.substring(paren.spanStyles[0].start, paren.spanStyles[0].end))
        assertEquals(FontWeight.Bold, paren.spanStyles[0].item.fontWeight)

        val nbsp = parseWhatsAppMarkdown("*VIP hoje\u00A0*Agendar*")
        assertEquals("*VIP hoje\u00A0Agendar", nbsp.text)
        assertEquals(1, nbsp.spanStyles.size)
        assertEquals("Agendar", nbsp.text.substring(nbsp.spanStyles[0].start, nbsp.spanStyles[0].end))
        assertEquals(FontWeight.Bold, nbsp.spanStyles[0].item.fontWeight)

        val italic = parseWhatsAppMarkdown("_VIP hoje _Agendar_")
        assertEquals("_VIP hoje Agendar", italic.text)
        assertEquals(1, italic.spanStyles.size)
        assertEquals("Agendar", italic.text.substring(italic.spanStyles[0].start, italic.spanStyles[0].end))
        assertEquals(FontStyle.Italic, italic.spanStyles[0].item.fontStyle)

        val chain = parseWhatsAppMarkdown("*a *b *c*")
        assertEquals("*a *b c", chain.text)
        assertEquals(1, chain.spanStyles.size)
        assertEquals("c", chain.text.substring(chain.spanStyles[0].start, chain.spanStyles[0].end))

        val spaced = parseWhatsAppMarkdown("*a * b*")
        assertEquals("a * b", spaced.text)
        assertEquals(1, spaced.spanStyles.size)
        assertEquals("a * b", spaced.text.substring(spaced.spanStyles[0].start, spaced.spanStyles[0].end))

        val doubleStar = parseWhatsAppMarkdown("*a **b*")
        assertEquals("a **b", doubleStar.text)
        assertEquals(1, doubleStar.spanStyles.size)
        assertEquals("a **b", doubleStar.text.substring(doubleStar.spanStyles[0].start, doubleStar.spanStyles[0].end))

        val consecutive = parseWhatsAppMarkdown("*a* *b*")
        assertEquals("a b", consecutive.text)
        assertEquals(
            listOf("a", "b"),
            consecutive.spanStyles.map { consecutive.text.substring(it.start, it.end) },
        )

        val crossed = parseWhatsAppMarkdown("*_texto*_")
        assertEquals("_texto_", crossed.text)
        assertEquals(1, crossed.spanStyles.size)
        assertEquals("_texto", crossed.text.substring(crossed.spanStyles[0].start, crossed.spanStyles[0].end))
        assertEquals(FontWeight.Bold, crossed.spanStyles[0].item.fontWeight)
    }

    @Test
    fun `parseWhatsAppMarkdown preserves literalRanges without interpreting underscores or asterisks`() {
        val emailUnderscore = "Chave Pix: salao._vip_@x.com"
        val parsedUnderscore = parseWhatsAppMarkdown(emailUnderscore, listOf(11..27))
        assertEquals(emailUnderscore, parsedUnderscore.text)
        assertTrue(parsedUnderscore.spanStyles.isEmpty())

        val emailAsterisk = "Chave Pix: a.*b*@x.com"
        val parsedAsterisk = parseWhatsAppMarkdown(emailAsterisk, listOf(11..21))
        assertEquals(emailAsterisk, parsedAsterisk.text)
        assertTrue(parsedAsterisk.spanStyles.isEmpty())

        val mixed = "*Pagamento por Pix:* salao._vip_@x.com e *pronto*"
        val parsedMixed = parseWhatsAppMarkdown(
            mixed,
            listOf(IntRange.EMPTY, -5..-1, 21..37, 100..200),
        )
        assertEquals("Pagamento por Pix: salao._vip_@x.com e pronto", parsedMixed.text)
        val boldTexts = parsedMixed.spanStyles
            .filter { it.item.fontWeight == FontWeight.Bold }
            .map { parsedMixed.text.substring(it.start, it.end) }
        assertEquals(listOf("Pagamento por Pix:", "pronto"), boldTexts)

        val insideBold = "*Chave: a.*b*@x.com*"
        val parsedInsideBold = parseWhatsAppMarkdown(insideBold, listOf(8..18))
        assertEquals("Chave: a.*b*@x.com", parsedInsideBold.text)
        assertEquals(1, parsedInsideBold.spanStyles.size)
        assertEquals("Chave: a.*b*@x.com", parsedInsideBold.text.substring(parsedInsideBold.spanStyles[0].start, parsedInsideBold.spanStyles[0].end))

        val multiline = "*A:*\nsalao._vip_@x.com\n*B:*"
        val parsedMultiline = parseWhatsAppMarkdown(multiline, listOf(4..22))
        assertEquals("A:\nsalao._vip_@x.com\nB:", parsedMultiline.text)
        assertEquals(
            listOf("A:", "B:"),
            parsedMultiline.spanStyles.map { parsedMultiline.text.substring(it.start, it.end) },
        )
    }
}
