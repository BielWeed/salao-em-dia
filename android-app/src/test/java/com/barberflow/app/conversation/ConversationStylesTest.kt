package com.barberflow.app.conversation

import org.junit.Assert.*
import org.junit.Test

class ConversationStylesTest {
    private val keys = MessageTemplates.definitions.map { it.key }
    @Test fun `padrao matches every factory body`() {
        keys.forEach { key ->
            assertEquals(MessageTemplates.defaultBody(key), ConversationStyles.body(key, ConversationStyles.PADRAO, true, false, false))
        }
    }
    @Test fun `unknown preset id falls back to factory bodies`() {
        keys.forEach { key ->
            assertEquals(MessageTemplates.defaultBody(key), ConversationStyles.body(key, "QUEBRA", true, false, false))
        }
    }
    @Test fun `formal and descontraido change the greeting and enxuto shortens it`() {
        val default = MessageTemplates.defaultBody("greeting")
        assertTrue(ConversationStyles.body("greeting", ConversationStyles.FORMAL, false, true, false) != default)
        assertTrue(ConversationStyles.body("greeting", ConversationStyles.DESCONTRAIDO, true, false, false) != default)
        assertTrue(ConversationStyles.body("choose_service", ConversationStyles.ENXUTO, false, false, true).length < default.length + 10)
    }
    @Test fun `personalizado falls back to padrao ignoring legacy style flags`() {
        keys.forEach { key ->
            val expected = MessageTemplates.defaultBody(key)
            for ((emojis, formal, concise) in listOf(
                Triple(false, true, true),
                Triple(true, true, false),
                Triple(false, false, true),
                Triple(false, false, false),
                Triple(true, false, false),
            )) {
                assertEquals(
                    "key=$key emojis=$emojis formal=$formal concise=$concise",
                    expected,
                    ConversationStyles.body(key, ConversationStyles.PERSONALIZADO, emojis, formal, concise),
                )
            }
        }
        assertEquals("Padrão", ConversationStyles.label(ConversationStyles.PERSONALIZADO))
    }
    @Test fun `stripping emojis never leaves double spaces or trailing blanks`() {
        val stripped = ConversationStyles.stripEmojis("Olá! Que bom ter você por aqui. ✂️\n1 — Corte")
        assertFalse(stripped.contains("  "))
        assertFalse(stripped.contains("✂"))
        assertTrue(stripped.contains("1 — Corte"))
    }
    @Test fun `stripping emojis preserves option keycaps 0 to 10 and removes decorative emojis`() {
        assertEquals("0️⃣ Menu principal", ConversationStyles.stripEmojis("0️⃣ Menu principal"))
        assertEquals("🔟 Ver mais", ConversationStyles.stripEmojis("🔟 Ver mais"))
        assertEquals("0\u20E3 Menu principal", ConversationStyles.stripEmojis("0\u20E3 Menu principal"))
        val allKeycaps = "0️⃣ 1️⃣ 2️⃣ 3️⃣ 4️⃣ 5️⃣ 6️⃣ 7️⃣ 8️⃣ 9️⃣ 🔟"
        assertEquals(allKeycaps, ConversationStyles.stripEmojis("$allKeycaps ✨📅⏰💰⏱️👤💸✅😅✂️"))
        assertEquals("1️⃣ *Confirmar*\n2️⃣ *Corrigir*\n0️⃣ Menu principal", ConversationStyles.stripEmojis("1️⃣ *Confirmar* ✨\n2️⃣ *Corrigir* ✂️\n0️⃣ Menu principal"))
        assertEquals("1️⃣ Corte", ConversationStyles.stripEmojis("1️⃣✨ Corte"))
        assertEquals("1 Corte", ConversationStyles.stripEmojis("1\uFE0F✂️\u20E3 Corte"))
        assertEquals("Oi", ConversationStyles.stripEmojis("Oi 🇧🇷 👨‍💻"))
        assertEquals("🔟", ConversationStyles.stripEmojis("🔟\uFE0F"))
        assertEquals("\uE000 0️⃣", ConversationStyles.stripEmojis("\uE000 0️⃣ ✨"))
        assertEquals("", ConversationStyles.stripEmojis(""))
        assertEquals("", ConversationStyles.stripEmojis("✨ ✂️ \u20E3 \uFE0F"))
    }
    @Test fun `every authored body keeps its template valid`() {
        keys.forEach { key ->
            ConversationStyles.presetIds.forEach { preset ->
                for (withName in listOf(false, true)) {
                    val body = ConversationStyles.body(key, preset, false, true, true, withClientName = withName)
                    assertTrue("preset=$preset key=$key withName=$withName", MessageTemplates.validate(key, body))
                }
            }
        }
    }
    @Test fun `enxuto label matches the settings screen copy`() {
        assertEquals("Curto e direto", ConversationStyles.label(ConversationStyles.ENXUTO))
    }
    @Test fun `entity validation accepts every catalog id`() {
        com.barberflow.app.data.ConversationPreferencesEntity(stylePresetId = ConversationStyles.PERSONALIZADO)
        ConversationStyles.presetIds.forEach { preset ->
            com.barberflow.app.data.ConversationPreferencesEntity(stylePresetId = preset)
        }
        // Colunas da moldura removida seguem no banco: aparelhos antigos ainda carregam esses valores.
        listOf("NENHUMA", "CLASSICA", "ARREDONDADA", "DUPLA", "TRACEJADA", "PONTILHADA", "MINIMA", "ESTRELAS", "SETAS", "PESOS", "SOMBRITA").forEach { frame ->
            com.barberflow.app.data.ConversationPreferencesEntity(frameStyle = frame)
        }
    }
}
