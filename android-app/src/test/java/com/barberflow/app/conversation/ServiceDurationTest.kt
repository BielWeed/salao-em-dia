package com.barberflow.app.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceDurationTest {
    @Test fun `one hour shows end time`() =
        assertEquals("cerca de 1 h (termina por volta de 15:00)", formatServiceDuration(60, "14:00"))

    @Test fun `minutes only and mixed hours`() {
        assertEquals("cerca de 30 min (termina por volta de 14:30)", formatServiceDuration(30, "14:00"))
        assertEquals("cerca de 1 h 30 min (termina por volta de 15:30)", formatServiceDuration(90, "14:00"))
    }

    @Test fun `crosses midnight without crashing`() =
        assertEquals("cerca de 1 h (termina por volta de 00:30)", formatServiceDuration(60, "23:30"))

    @Test fun `no start time shows only the span`() {
        assertEquals("cerca de 45 min", formatServiceDuration(45, null))
        assertEquals("cerca de 45 min", formatServiceDuration(45, "xx"))
    }

    @Test fun `zero duration hides the line`() = assertNull(formatServiceDuration(0, "14:00"))

    @Test fun `summary shows duration line when known`() {
        val text = MessageTemplates.render("confirmed_details", null, mapOf(
            "service" to "Corte", "price" to "R$ 35", "duration" to "cerca de 1 h (termina por volta de 15:00)",
            "professional" to "Ana", "date" to "18/12/2026", "time" to "14:00"))
        assertTrue(text, text.contains("Duração:* cerca de 1 h (termina por volta de 15:00)"))
    }

    @Test fun `summary drops duration line when missing`() {
        val text = MessageTemplates.render("confirmed_details", null, mapOf(
            "service" to "Corte", "professional" to "Ana", "date" to "18/12/2026", "time" to "14:00"))
        assertFalse(text, text.contains("Duração"))
        assertFalse(text, text.contains("Valor total"))
        assertFalse(text, text.contains("{{"))
        assertTrue(text, text.contains("Corte"))
    }
}
