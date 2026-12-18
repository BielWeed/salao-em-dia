package com.barberflow.app.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicePriceMessagingTest {

    @Test
    fun `service menu shows price and duration`() {
        assertEquals("R$ 35", formatServicePrice(3500L))
        assertEquals("R$ 35,50", formatServicePrice(3550L))
        assertEquals("R$ 1.250", formatServicePrice(125000L))
        assertNull(formatServicePrice(0L))
        assertNull(formatServicePrice(-100L))

        val menu = MenuSnapshot(
            kind = "SERVICES",
            items = listOf(
                MenuChoice("cut", "Corte", "r1", formatServiceDetail(3500L, 30)),
                MenuChoice("beard", "Barba", "r2", formatServiceDetail(3550L, 45)),
                MenuChoice("pack", "Pacote", "r3", formatServiceDetail(125000L, 60)),
                MenuChoice("free", "Retoque", "r4", formatServiceDetail(0L, 30)),
                MenuChoice("nodur", "Produto", "r5", formatServiceDetail(3500L, 0)),
                MenuChoice("plain", "Cortesia", "r6", formatServiceDetail(0L, 0)),
            ),
        )
        val rendered = menu.lines()
        val lines = rendered.split('\n')
        assertEquals("1️⃣ Corte — R$ 35 · 30 min", lines[0])
        assertEquals("2️⃣ Barba — R$ 35,50 · 45 min", lines[1])
        assertEquals("3️⃣ Pacote — R$ 1.250 · 60 min", lines[2])
        assertEquals("4️⃣ Retoque · 30 min", lines[3])
        assertEquals("5️⃣ Produto — R$ 35", lines[4])
        assertEquals("6️⃣ Cortesia", lines[5])
        assertFalse(rendered.contains("R$ 0"))
    }

    @Test
    fun `menu with 300-character names keeps every line at most 80 chars with ellipsis and intact surrogates`() {
        val longService = "S".repeat(300)
        val longProfessional = "P".repeat(300)
        val longEmojiName = "A".repeat(74) + "😀" + "B".repeat(224)

        val servicesMenu = MenuSnapshot(
            kind = "SERVICES",
            items = listOf(
                MenuChoice("s1", longService, "r1", formatServiceDetail(3500L, 30)),
                MenuChoice("s2", longEmojiName, "r2"),
            ),
        )
        val serviceLines = servicesMenu.lines().split('\n')
        assertEquals(2, serviceLines.size)
        for (line in serviceLines) {
            assertTrue("Linha passou de 80 caracteres (${line.length}): $line", line.length <= MAX_MENU_LINE_LENGTH)
            assertTrue("Nome longo precisa de reticências: $line", line.contains("…"))
        }
        assertTrue("Serviço mantém prefixo numérico", serviceLines[0].startsWith("1️⃣ "))
        assertTrue("Serviço mantém preço e duração", serviceLines[0].endsWith("— R$ 35 · 30 min"))
        assertTrue("Emoji no corte não deixa surrogate órfão", serviceLines[1].none { it.isSurrogate() })

        val professionalsMenu = MenuSnapshot(
            kind = "PROFESSIONALS",
            items = listOf(MenuChoice("p1", longProfessional, "r1")),
        )
        val profLine = professionalsMenu.lines()
        assertTrue("Linha de profissional passou de 80 caracteres (${profLine.length}): $profLine", profLine.length <= MAX_MENU_LINE_LENGTH)
        assertTrue(profLine.startsWith("1️⃣ "))
        assertTrue(profLine.endsWith("…"))
    }

    @Test
    fun `menu choice equality ignores detail`() {
        val withDetail = MenuChoice("cut", "Corte", "rev1", detail = "— R$ 35 · 30 min")
        val legacy = MenuChoice("cut", "Corte", "rev1")
        assertEquals(withDetail, legacy)
        assertEquals(withDetail.hashCode(), legacy.hashCode())
        assertNotEquals(withDetail, MenuChoice("cut", "Corte", "rev2", detail = "— R$ 35 · 30 min"))
        assertNotEquals(withDetail, MenuChoice("cut", "Corte Novo", "rev1", detail = "— R$ 35 · 30 min"))
    }

    @Test
    fun `confirmed details renders price across styles`() {
        val values = mapOf(
            "date" to "16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "price" to "R$ 35",
            "professional" to "João",
        )
        for (key in listOf("confirmed_details", "rescheduled_details")) {
            for (preset in ConversationStyles.presetIds) {
                val styleBody = ConversationStyles.body(key, preset, true, false, false)
                val rendered = MessageTemplates.render(key, null, values, styleBody = styleBody)
                if (ConversationStyles.usesDecorativeEmojis(preset)) {
                    assertTrue(
                        "$preset/$key:\n$rendered",
                        rendered.contains("✨ *Serviço:* Corte\n💰 *Valor total:* R$ 35\n👤 *Profissional:* João"),
                    )
                } else {
                    assertTrue(
                        "$preset/$key:\n$rendered",
                        rendered.contains("*Serviço:* Corte\n*Valor total:* R$ 35\n*Profissional:* João"),
                    )
                    assertFalse("$preset/$key não deve ter emoji:\n$rendered", rendered.contains("💰"))
                }
            }
        }
    }

    @Test
    fun `missing price removes total line across styles`() {
        val baseValues = mapOf(
            "date" to "16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "professional" to "João",
        )
        val cases = listOf(baseValues, baseValues + ("price" to ""), baseValues + ("price" to "   "))
        for (values in cases) {
            for (key in listOf("confirmed_details", "rescheduled_details")) {
                for (preset in ConversationStyles.presetIds) {
                    val styleBody = ConversationStyles.body(key, preset, true, false, false)
                    val rendered = MessageTemplates.render(key, null, values, styleBody = styleBody)
                    assertFalse("$preset/$key não deve conter Valor total:\n$rendered", rendered.contains("Valor total"))
                    assertFalse("$preset/$key não deve conter emoji de valor:\n$rendered", rendered.contains("💰"))
                    assertFalse("$preset/$key não deve vazar marcador:\n$rendered", rendered.contains("{{"))
                    if (ConversationStyles.usesDecorativeEmojis(preset)) {
                        assertTrue(
                            "$preset/$key:\n$rendered",
                            rendered.contains("✨ *Serviço:* Corte\n👤 *Profissional:* João"),
                        )
                    } else {
                        assertTrue(
                            "$preset/$key:\n$rendered",
                            rendered.contains("*Serviço:* Corte\n*Profissional:* João"),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `custom template without price stays unchanged`() {
        val custom = "Fechado! {{service}} com {{professional}} dia {{date}} às {{time}}."
        val baseValues = mapOf(
            "service" to "Corte",
            "professional" to "João",
            "date" to "16/09/2026",
            "time" to "09:30",
        )
        val expected = "Fechado! Corte com João dia 16/09/2026 às 09:30."
        assertEquals(expected, MessageTemplates.render("confirmed_details", custom, baseValues + ("price" to "R$ 35")))
        assertEquals(expected, MessageTemplates.render("confirmed_details", custom, baseValues))
    }

    @Test
    fun `custom template with missing price keeps safety`() {
        val baseValues = mapOf(
            "date" to "16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "professional" to "João",
        )
        val spaced = "*Serviço:* {{service}}\n\n*Valor:* {{price}}\n\nAté lá!"
        assertEquals(
            "*Serviço:* Corte\n\nAté lá!",
            MessageTemplates.render("confirmed_details", spaced, baseValues),
        )

        // Linha única com {{price}} ausente cai para o padrão (também sem a linha de preço).
        val onlyPrice = "*Valor total:* {{price}}"
        val fallback = MessageTemplates.render("confirmed_details", onlyPrice, baseValues)
        assertTrue(fallback.contains("✨ *Serviço:* Corte"))
        assertFalse(fallback.contains("Valor total"))

        // Tag inválida na mesma linha de {{price}} continua rejeitada.
        val invalidOnPriceLine = "*Serviço:* {{service}}\n{{price}} {{secret}}"
        val rejected = MessageTemplates.render("confirmed_details", invalidOnPriceLine, baseValues)
        assertTrue(rejected.contains("📅 *Dia:* 16/09/2026"))

        // Valor vindo do cliente contendo "{{price}}" nunca é interpretado ou removido.
        assertEquals(
            "Oi {{price}}!",
            MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "{{price}}")),
        )
    }

    @Test
    fun `price tag label and codec round trip`() {
        assertEquals("Valor", MessageTemplates.tagLabels["price"])
        val raw = "Total: {{price}}"
        val encoded = MessageEditorCodec.toEditor(raw)
        assertFalse(encoded.contains("{{"))
        assertEquals("Total: [Valor]", MessageEditorCodec.display(encoded))
        assertEquals(raw, MessageEditorCodec.toBody(encoded))
    }
}
