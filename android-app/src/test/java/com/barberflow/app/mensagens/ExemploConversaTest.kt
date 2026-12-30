package com.barberflow.app.mensagens

import androidx.compose.ui.text.font.FontWeight
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ExemploConversaTest {

    @Test
    fun `default style produces 14 alternating bubbles in numbers-only mode from Oi to Horario confirmado`() {
        val baloes = exemploConversa(ConversationStyles.PADRAO)

        assertEquals(14, baloes.size)
        baloes.forEachIndexed { index, balao ->
            val expectedAuthor = if (index % 2 == 0) AutorBalao.CLIENTE else AutorBalao.ROBO
            assertEquals("Balão $index deveria ser $expectedAuthor", expectedAuthor, balao.autor)
            assertEquals(expectedAuthor == AutorBalao.ROBO, balao.doRobo)
            assertEquals(expectedAuthor == AutorBalao.CLIENTE, balao.doCliente)
            assertTrue("Texto do balão $index não pode ficar vazio", balao.texto.isNotBlank())
            assertTrue("Hora do balão $index não pode ficar vazia", balao.hora.isNotBlank())
            assertFalse("Não pode vazar placeholder no balão $index: ${balao.texto}", balao.texto.contains("{{"))
            assertFalse("Não pode vazar chave de placeholder no balão $index: ${balao.texto}", balao.texto.contains("}}"))
        }

        assertEquals("Oi", baloes[0].texto)
        assertTrue("Balão 2 deve perguntar o nome do cliente novo", baloes[1].texto.contains("nome"))
        assertEquals("Carla", baloes[2].texto)
        assertTrue("Balão 4 deve saudar Carla e mostrar menu principal", baloes[3].texto.contains("Carla"))
        assertTrue("Balão 4 deve trazer menu numerado", baloes[3].texto.contains("1️⃣ *Agendar horário*"))
        assertEquals("1", baloes[4].texto)
        assertTrue("Balão 6 deve listar serviços com Escova", baloes[5].texto.contains("1️⃣ Escova"))
        assertTrue("Balão 6 deve listar serviços com Manicure", baloes[5].texto.contains("2️⃣ Manicure"))
        assertTrue("Balão 6 deve listar serviços com Coloração", baloes[5].texto.contains("3️⃣ Coloração"))
        assertTrue("Balão 6 deve trazer 0 Menu principal", baloes[5].texto.contains("0️⃣ Menu principal"))
        assertEquals("1", baloes[6].texto)
        assertTrue("Balão 8 deve oferecer Amanhã na escolha do dia", baloes[7].texto.contains("1️⃣ Amanhã"))
        assertTrue("Balão 8 deve instruir resposta só por número", baloes[7].texto.contains("Responda com o *número* do dia."))
        assertTrue("Balão 8 deve trazer 0 Menu principal", baloes[7].texto.contains("0️⃣ Menu principal"))
        assertEquals("1", baloes[8].texto)
        assertTrue("Balão 10 deve agrupar horários por Manhã", baloes[9].texto.contains("*🌅 Manhã*"))
        assertTrue("Balão 10 deve agrupar horários por Tarde", baloes[9].texto.contains("*☀️ Tarde*"))
        assertTrue("Balão 10 deve instruir resposta só por número", baloes[9].texto.contains("Responda com o *número* do horário."))
        assertTrue("Balão 10 deve trazer 0 Menu principal", baloes[9].texto.contains("0️⃣ Menu principal"))
        assertEquals("3", baloes[10].texto)
        assertTrue("Balão 12 deve resumir serviço e profissional", baloes[11].texto.contains("*Serviço:* Escova"))
        assertTrue("Balão 12 deve trazer a profissional Juliana", baloes[11].texto.contains("*Profissional:* Juliana"))
        assertTrue("Balão 12 deve trazer a hora escolhida (opção 3)", baloes[11].texto.contains("*Hora:* 10:30"))
        assertTrue("Balão 12 deve oferecer confirmação numérica", baloes[11].texto.contains("1️⃣ *Confirmar*"))
        assertTrue("Balão 12 deve trazer 0 Menu principal", baloes[11].texto.contains("0️⃣ Menu principal"))
        assertFalse("Balão 12 não deve pedir texto livre confirmar", baloes[11].texto.contains("Digite *confirmar*"))
        assertEquals("1", baloes[12].texto)

        val ultimo = baloes.last().texto
        assertTrue("Último balão deve conter Horário confirmado: $ultimo", ultimo.contains("Horário confirmado"))
        assertTrue("Último balão deve conter o bloco visual de confirmação: $ultimo", ultimo.contains("✅ *Horário confirmado*"))
        assertTrue("Último balão deve conter o dia: $ultimo", ultimo.contains("17/09/2026"))
        assertTrue("Último balão deve conter a hora: $ultimo", ultimo.contains("10:30"))
        assertTrue("Último balão deve conter o serviço: $ultimo", ultimo.contains("Escova"))
        assertTrue("Último balão deve conter a profissional: $ultimo", ultimo.contains("Juliana"))
    }

    @Test
    fun `conversation changes across the four presets and legacy personalizado falls back to padrao`() {
        val byStyle = ConversationStyles.presetIds.associateWith { style ->
            exemploConversa(style)
        }

        byStyle.forEach { (style, baloes) ->
            assertEquals("Estilo $style deve ter 14 balões", 14, baloes.size)
            assertEquals("Estilo $style deve começar com Oi", "Oi", baloes.first().texto)
            assertEquals("1", baloes[12].texto)
            assertEquals(AutorBalao.ROBO, baloes.last().autor)
        }

        val botTranscripts = byStyle.values.map { list -> list.filter { it.doRobo }.map { it.texto } }
        assertEquals("Cada estilo deve gerar uma conversa diferente", ConversationStyles.presetIds.size, botTranscripts.toSet().size)

        val formal = byStyle.getValue(ConversationStyles.FORMAL)
        assertTrue(formal[1].texto.contains("Que bom ter você no nosso salão."))
        assertTrue(formal.last().texto.contains("Horário confirmado, Carla."))
        assertFalse("Formal não deve exibir emojis decorativos nos cabeçalhos: ${formal[9].texto}", formal[9].texto.contains("🌅"))
        assertFalse("Formal não deve exibir emojis decorativos na confirmação: ${formal.last().texto}", formal.last().texto.contains("📅"))

        val descontraido = byStyle.getValue(ConversationStyles.DESCONTRAIDO)
        assertTrue(descontraido[1].texto.contains("Oi, tudo bem?"))
        assertTrue(descontraido.last().texto.contains("Fechou, Carla!* Horário reservado, te esperamos!"))

        val enxuto = byStyle.getValue(ConversationStyles.ENXUTO)
        assertTrue(enxuto[7].texto.contains("Qual dia?"))
        assertTrue(enxuto.last().texto.contains("*Carla*, confirmado! Até lá."))
        assertFalse("Curto e direto não deve exibir emojis decorativos nos cabeçalhos: ${enxuto[9].texto}", enxuto[9].texto.contains("🌅"))
        assertFalse("Curto e direto não deve exibir emojis decorativos na confirmação: ${enxuto.last().texto}", enxuto.last().texto.contains("📅"))

        val personalizado = exemploConversa(ConversationStyles.PERSONALIZADO)
        assertEquals(byStyle.getValue(ConversationStyles.PADRAO), personalizado)
    }

    @Test
    fun `reference date controls Amanha and formatted booking date`() {
        val baloes = exemploConversa(
            estilo = ConversationStyles.PADRAO,
            hoje = LocalDate.of(2026, 12, 16),
        )
        assertTrue(baloes[7].texto.contains("1️⃣ Amanhã 17/12"))
        assertTrue(baloes[11].texto.contains("*Dia:* quinta, 17/12/2026"))
        assertTrue(baloes.last().texto.contains("📅 *Dia:* quinta, 17/12/2026"))
    }

    @Test
    fun `preview shows service price and total value`() {
        val padrao = exemploConversa(ConversationStyles.PADRAO)
        assertTrue(padrao[5].texto.contains("1️⃣ Escova — R$ 60 · 45 min"))
        assertTrue(padrao[5].texto.contains("2️⃣ Manicure — R$ 40 · 40 min"))
        assertTrue(padrao.last().texto.contains("💰 *Valor total:* R$ 60"))

        val formal = exemploConversa(ConversationStyles.FORMAL)
        assertTrue(formal[5].texto.contains("1️⃣ Escova — R$ 60 · 45 min"))
        assertTrue(formal.last().texto.contains("*Valor total:* R$ 60"))
        assertFalse(formal.last().texto.contains("💰"))
    }

    @Test
    fun `pix key adds payment line only to confirmation details across all four presets`() {
        val chave = "caixa@salaodajuliana.com"
        for (style in ConversationStyles.presetIds) {
            val baloes = exemploConversa(style, chavePix = "  $chave  ")
            assertEquals("Estilo $style deve ter 14 balões", 14, baloes.size)
            baloes.dropLast(1).forEachIndexed { index, balao ->
                assertFalse("Balão $index em $style não pode citar Pix: ${balao.texto}", balao.texto.contains("Pix"))
                assertFalse("Balão $index em $style não pode citar a chave: ${balao.texto}", balao.texto.contains(chave))
                assertFalse("Balão $index em $style não pode ter emoji de Pix: ${balao.texto}", balao.texto.contains("💸"))
            }

            val confirmacao = baloes.last().texto
            assertFalse("Não pode vazar placeholder em $style: $confirmacao", confirmacao.contains("{{"))
            assertFalse("Não pode vazar placeholder em $style: $confirmacao", confirmacao.contains("}}"))
            if (ConversationStyles.usesDecorativeEmojis(style)) {
                assertTrue(
                    "Estilo $style deve mostrar linha do Pix com emoji após o profissional:\n$confirmacao",
                    confirmacao.contains("👤 *Profissional:* Juliana\n💸 *Pagamento por Pix:* $chave\n\n"),
                )
            } else {
                assertTrue(
                    "Estilo $style deve mostrar linha do Pix sem emoji após o profissional:\n$confirmacao",
                    confirmacao.contains("*Profissional:* Juliana\n*Pagamento por Pix:* $chave\n\n"),
                )
                assertFalse("Estilo $style não deve exibir emoji de Pix:\n$confirmacao", confirmacao.contains("💸"))
            }
        }
    }

    @Test
    fun `empty or blank pix key omits payment line across all four presets`() {
        for (style in ConversationStyles.presetIds) {
            val semPix = exemploConversa(style)
            for (vazia in listOf("", "   ")) {
                val baloes = exemploConversa(style, chavePix = vazia)
                assertEquals("Estilo $style com chave '$vazia' deve ser igual ao padrão sem Pix", semPix, baloes)
                baloes.forEachIndexed { index, balao ->
                    assertFalse("Balão $index em $style não pode citar Pix: ${balao.texto}", balao.texto.contains("Pagamento por Pix"))
                    assertFalse("Balão $index em $style não pode ter emoji de Pix: ${balao.texto}", balao.texto.contains("💸"))
                    assertFalse("Balão $index em $style não pode vazar placeholder: ${balao.texto}", balao.texto.contains("{{"))
                }
            }
        }
    }

    @Test
    fun `zone parameter accepts explicit timezone and preserves duration line without leaking placeholders`() {
        val dstDate = LocalDate.of(2026, 3, 7)
        val defaultZonePreview = exemploConversa(
            estilo = ConversationStyles.PADRAO,
            hoje = dstDate,
        )
        val explicitDefaultPreview = exemploConversa(
            estilo = ConversationStyles.PADRAO,
            hoje = dstDate,
            zone = DEFAULT_STORE_ZONE,
        )
        assertEquals(defaultZonePreview, explicitDefaultPreview)

        val nyPreview = exemploConversa(
            estilo = ConversationStyles.PADRAO,
            hoje = dstDate,
            zone = ZoneId.of("America/New_York"),
        )
        assertEquals(14, nyPreview.size)
        val confirmacao = nyPreview.last().texto
        assertTrue(confirmacao, confirmacao.contains("⏱️ *Duração:* cerca de 45 min (termina por volta de 11:15)"))
        assertFalse(confirmacao, confirmacao.contains("{{"))
    }

    @Test
    fun `pix key with markdown characters stays literal when rendering confirmation bubble across all presets`() {
        val longKey = "a".repeat(232) + "._vip_@x.com"
        val cases = listOf(
            "salao._vip_@x.com" to "salao._vip_@x.com",
            "a.*b*@x.com" to "a.*b*@x.com",
            "_vip_@x.com" to "_vip_@x.com",
            "*Dia:*" to "*Dia:*",
            longKey to longKey.take(240),
        )
        for (style in ConversationStyles.presetIds) {
            for ((chavePix, expectedPix) in cases) {
                val ultimo = exemploConversa(style, chavePix = chavePix).last()
                assertTrue(
                    "BalaoExemplo.texto em $style deve manter a chave crua $expectedPix:\n${ultimo.texto}",
                    ultimo.texto.contains("Pagamento por Pix:* $expectedPix\n\n"),
                )
                assertEquals(
                    "Estilo $style deve marcar exatamente um trecho literal para $expectedPix",
                    1,
                    ultimo.trechosLiterais.size,
                )
                val range = ultimo.trechosLiterais.single()
                assertEquals(expectedPix, ultimo.texto.substring(range.first, range.last + 1))

                val formatted = parseWhatsAppMarkdown(ultimo.texto, ultimo.trechosLiterais)
                val pixPrefix = "Pagamento por Pix: "
                val pixLineStart = formatted.text.indexOf(pixPrefix)
                assertTrue("Linha de Pix ausente em $style:\n${formatted.text}", pixLineStart >= 0)
                val pixStart = pixLineStart + pixPrefix.length
                val pixEnd = pixStart + expectedPix.length
                assertEquals(expectedPix, formatted.text.substring(pixStart, pixEnd))
                assertTrue(
                    "Chave Pix em $style não deve receber span de formatação: ${formatted.spanStyles}",
                    formatted.spanStyles.none { it.start < pixEnd && it.end > pixStart },
                )

                val boldTexts = formatted.spanStyles
                    .filter { it.item.fontWeight == FontWeight.Bold }
                    .map { formatted.text.substring(it.start, it.end) }
                assertTrue("Rótulo Dia: deve continuar em negrito em $style: $boldTexts", "Dia:" in boldTexts)
                assertTrue(
                    "Rótulo Pagamento por Pix: deve continuar em negrito em $style: $boldTexts",
                    "Pagamento por Pix:" in boldTexts,
                )
                assertTrue("Opção 2 deve continuar em negrito em $style: $boldTexts", "2" in boldTexts)
            }
        }
    }
}
