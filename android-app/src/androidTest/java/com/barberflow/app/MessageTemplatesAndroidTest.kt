package com.barberflow.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.barberflow.app.conversation.MessageEditorCodec
import com.barberflow.app.conversation.MessageTemplates
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on ART/Android ICU: host-JVM regex tests do not cover this runtime. */
@RunWith(AndroidJUnit4::class)
class MessageTemplatesAndroidTest {
    @Test fun templateInitializationAndRenderingUseAndroidRegex() {
        assertEquals(39, MessageTemplates.definitions.size)
        MessageTemplates.definitions.forEach { assertTrue(it.key, MessageTemplates.validate(it.key, it.body)) }
        assertEquals("Olá, Maria!", MessageTemplates.render("greeting", "Olá, {{client}}!", mapOf("client" to "Maria")))
        assertEquals("17/09/2026 às 10:00", MessageTemplates.render("confirmed", "{{date}} às {{time}}", mapOf("date" to "17/09/2026", "time" to "10:00")))
        assertFalse(MessageTemplates.validate("greeting", "{{client}"))
        assertFalse(MessageTemplates.validate("greeting", "{{unknown}}"))
        assertFalse(MessageTemplates.validate("greeting", "{{date}}"))
        val body = "Oi {{client}}! ✂️"
        assertEquals(body, MessageEditorCodec.toBody(MessageEditorCodec.toEditor(body)))
    }
}
