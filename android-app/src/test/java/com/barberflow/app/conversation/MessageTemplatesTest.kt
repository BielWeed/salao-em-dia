package com.barberflow.app.conversation

import org.junit.Assert.*
import org.junit.Test

class MessageTemplatesTest {
    @Test fun `legacy literals are not parsed as new template syntax`() {
        assertEquals("Olá {amigo} {{client}}!", MessageTemplates.render("greeting", null, mapOf("client" to "Maria"), "Olá {amigo} {{client}}!"))
    }
    @Test fun `context tags render once and never interpret customer values as templates`() {
        assertEquals("Oi {{date}}!", MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "{{date}}", "date" to "amanhã")))
    }
    @Test fun `invalid unavailable and unknown tags are refused`() {
        assertFalse(MessageTemplates.validate("greeting", "Oi {{date}}"))
        assertFalse(MessageTemplates.validate("review", "{{secret}}"))
        assertFalse(MessageTemplates.validate("review", "{{client}"))
        assertFalse(MessageTemplates.validate("review", " "))
        assertFalse(MessageTemplates.validate("review", "a".repeat(1001)))
    }
    @Test fun `missing context safely falls back and never exposes tag syntax`() {
        val reply = MessageTemplates.render("confirmed", "Até {{date}}!", emptyMap())
        assertEquals(MessageTemplates.defaultBody("confirmed"), reply)
        assertFalse(reply.contains("{{"))
    }
    @Test fun `tag bearing factory body with a missing value never leaks braces`() {
        val reply = MessageTemplates.render("rescheduled_details", null, emptyMap())
        assertFalse(reply.contains("{{"))
        assertFalse(reply.contains("{{time}}"))
    }
    @Test fun `saved edit wins over style and factory for promoted copy`() {
        val rendered = MessageTemplates.render("confirmed_details", "Fechado {{time}}!",
            mapOf("time" to "10:00"), styleBody = null)
        assertEquals("Fechado 10:00!", rendered)
    }
    @Test fun `all defaults validate and legacy greeting is preserved`() {
        assertEquals(42, MessageTemplates.definitions.size)
        MessageTemplates.definitions.forEach { assertTrue(it.key, MessageTemplates.validate(it.key, it.body)) }
        assertEquals("Oi da casa", MessageTemplates.render("greeting", null, emptyMap(), "Oi da casa"))
    }
    @Test fun `premium defaults use whatsapp bold structured confirmation and keep all placeholders within limits`() {
        val greeting = MessageTemplates.defaultBody("greeting")
        assertTrue(greeting.contains("*Olá!*"))
        assertTrue(MenuCopy.MAIN_LINES.contains("1️⃣"))
        assertTrue(MenuCopy.MAIN_LINES.contains("2️⃣"))
        assertTrue(MenuCopy.MAIN_LINES.contains("3️⃣"))

        val confirmed = MessageTemplates.defaultBody("confirmed")
        assertEquals("✅ *Horário confirmado*", confirmed)
        val details = MessageTemplates.defaultBody("confirmed_details")
        assertTrue(details.contains("📅 *Dia:* {{date}}"))
        assertTrue(details.contains("⏰ *Hora:* {{time}}"))
        assertTrue(details.contains("✨ *Serviço:* {{service}}"))
        assertTrue(details.contains("👤 *Profissional:* {{professional}}"))

        val rescheduled = MessageTemplates.defaultBody("rescheduled_details")
        assertTrue(rescheduled.contains("{{date}}"))
        assertTrue(rescheduled.contains("{{time}}"))

        MessageTemplates.definitions.forEach { def ->
            assertTrue("${def.key} must fit max template length", def.body.length <= 1000)
        }
    }
    @Test fun `missing optional tag never strips a line that also carries required booking tags`() {
        val values = mapOf(
            "service" to "Corte",
            "date" to "16/09/2026",
            "time" to "10:00",
            "professional" to "João",
        )
        val mixed = "Confirmado: {{service}} ({{price}}) dia {{date}} às {{time}}\nEsperamos você!"
        assertTrue(MessageTemplates.validate("confirmed_details", mixed))
        val rendered = MessageTemplates.render("confirmed_details", mixed, values)
        assertEquals(MessageTemplates.render("confirmed_details", null, values), rendered)
        assertNotEquals("Esperamos você!", rendered)
        assertTrue(rendered.contains("Corte"))
        assertTrue(rendered.contains("16/09/2026"))
        assertTrue(rendered.contains("10:00"))
        assertTrue(rendered.contains("João"))
        assertFalse(rendered.contains("{{"))

        val mixedOptional = "Valor: {{price}} · Duração: {{duration}}\nAté lá!"
        val withDuration = MessageTemplates.render("confirmed_details", mixedOptional, values + ("duration" to "30 min"))
        assertEquals(MessageTemplates.render("confirmed_details", null, values + ("duration" to "30 min")), withDuration)
        assertTrue(withDuration.contains("30 min"))
        assertFalse(withDuration.contains("{{"))
    }
    @Test fun `stripping missing optional line trims surrounding horizontal whitespace`() {
        val values = mapOf(
            "service" to "Corte",
            "date" to "16/09/2026",
            "time" to "10:00",
            "professional" to "João",
        )
        val withLeadingSpaces = "   \n💰 *Valor:* {{price}}\n*Serviço:* {{service}}"
        assertEquals("*Serviço:* Corte", MessageTemplates.render("confirmed_details", withLeadingSpaces, values))

        val withTrailingSpaces = "*Serviço:* {{service}}\n💰 *Valor:* {{price}}\n   "
        assertEquals("*Serviço:* Corte", MessageTemplates.render("confirmed_details", withTrailingSpaces, values))
    }
    @Test fun `validate rejects formatting-only and invisible-only bodies`() {
        val rejected = listOf(
            "*", "***", "_", "___", "~", "~~~", "`", "```", "* _ ~ `",
            "\uFE0F", "\u200B", "\u200C", "\u200D", "\u2060", "\u200B\uFE0F\u2060", "*\u200B*",
        )
        for (body in rejected) {
            assertFalse("Corpo só de formatação/invisível deve ser recusado: '$body'", MessageTemplates.validate("name_invalid", body))
        }
        val values = mapOf("service" to "Corte", "date" to "16/09/2026", "time" to "10:00", "professional" to "João")
        val strippedToFormatting = MessageTemplates.render("confirmed_details", "***\n{{price}}", values)
        assertNotEquals("***", strippedToFormatting)
        assertTrue(strippedToFormatting.contains("Corte"))
    }
    @Test fun `validate rejects media placeholders after trimming while allowing normal marker texts`() {
        val placeholders = listOf(
            "📷 Foto",
            "  📷 Foto  ",
            "📷\uFE0F Foto",
            "GIF",
            " gif ",
            "🎤 Áudio",
            "📄 Documento",
            "🎥 Vídeo",
            "Figurinha",
            "  Figurinha  ",
            "📍 Localização",
            "Esta mensagem foi apagada",
        )
        for (body in placeholders) {
            assertFalse("Placeholder de mídia deve ser recusado: '$body'", MessageTemplates.validate("greeting", body))
        }
        assertTrue(MessageTemplates.validate("greeting", "📍 Endereço: Rua das Flores, 123"))
        assertTrue(MessageTemplates.validate("greeting", "Olá! *Bem-vindo* ✂️"))
    }
    @Test fun `render never splits surrogate pairs at the 240 char limit`() {
        val cutBeforeEmoji = MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "a".repeat(239) + "😎"))
        assertEquals("Oi ${"a".repeat(239)}!", cutBeforeEmoji)
        assertFalse(cutBeforeEmoji.any { it.isHighSurrogate() || it.isLowSurrogate() })

        val keepsFullEmoji = MessageTemplates.render("greeting", "Oi {{client}}!", mapOf("client" to "a".repeat(238) + "😎"))
        assertEquals("Oi ${"a".repeat(238)}😎!", keepsFullEmoji)
    }
    @Test fun `unknown template key never throws in defaultBody editedBody or render`() {
        for (unknownKey in listOf("chave_desconhecida", "")) {
            assertEquals("", MessageTemplates.defaultBody(unknownKey))
            assertNull(MessageTemplates.editedBody(unknownKey, null))
            assertNull(MessageTemplates.editedBody(unknownKey, ""))
            assertEquals("Oi", MessageTemplates.editedBody(unknownKey, "Oi"))
            assertEquals("", MessageTemplates.render(unknownKey, null, emptyMap()))
            assertEquals("Texto seguro", MessageTemplates.render(unknownKey, null, mapOf("client" to "Ana"), fallback = "Texto seguro"))
            assertEquals("", MessageTemplates.render(unknownKey, "Oi {{client}}", mapOf("client" to "Ana")))
            assertEquals("", MessageTemplates.render(unknownKey, null, mapOf("client" to "Ana"), styleBody = "Oi {{client}}"))
            assertEquals("", ConversationStyles.body(unknownKey, ConversationStyles.PADRAO, true, false, false))
        }
        assertEquals("*Olá!* Que bom ter você por aqui. ✨", MessageTemplates.defaultBody("greeting"))
    }
}
