package com.barberflow.app.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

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

    @Test fun `zone-aware formatServiceDuration handles DST transitions and day rollover`() {
        val nyZone = ZoneId.of("America/New_York")
        val spZone = ZoneId.of("America/Sao_Paulo")
        val springForward = LocalDate.of(2026, 3, 8)
        val fallBack = LocalDate.of(2026, 11, 1)

        assertEquals(
            "cerca de 1 h (termina por volta de 03:30)",
            formatServiceDuration(60, "01:30", nyZone, springForward),
        )
        assertEquals(
            "cerca de 1 h 30 min (termina por volta de 01:00)",
            formatServiceDuration(90, "00:30", nyZone, fallBack),
        )
        assertEquals(
            "cerca de 24 h (termina por volta de 23:00)",
            formatServiceDuration(1440, "00:00", nyZone, fallBack),
        )
        assertEquals(
            "cerca de 24 h (termina por volta de 01:00 do dia seguinte)",
            formatServiceDuration(1440, "00:00", nyZone, springForward),
        )
        assertEquals(
            "cerca de 1 h (termina por volta de 00:30 do dia seguinte)",
            formatServiceDuration(60, "23:30", spZone, LocalDate.of(2026, 12, 16)),
        )
        assertEquals(
            "cerca de 48 h (termina por volta de 14:00 (+2 dias))",
            formatServiceDuration(2880, "14:00", spZone, LocalDate.of(2026, 12, 16)),
        )
        assertEquals("cerca de 1 h", formatServiceDuration(60, "xx", spZone, LocalDate.of(2026, 12, 16)))
        assertNull(formatServiceDuration(0, "14:00", spZone, LocalDate.of(2026, 12, 16)))
    }

    @Test fun `durations of 1440 minutes or more indicate day rollover even without zone while short midnight wrap stays unchanged`() {
        assertEquals("cerca de 24 h (termina por volta de 14:00 do dia seguinte)", formatServiceDuration(1440, "14:00"))
        assertEquals("cerca de 25 h (termina por volta de 15:00 do dia seguinte)", formatServiceDuration(1500, "14:00"))
        assertEquals("cerca de 48 h (termina por volta de 14:00 (+2 dias))", formatServiceDuration(2880, "14:00"))
        assertEquals("cerca de 1 h (termina por volta de 00:30)", formatServiceDuration(60, "23:30"))
    }

    @Test fun `clamped extreme and negative durations behave safely with zone and date`() {
        val spZone = ZoneId.of("America/Sao_Paulo")
        val refDate = LocalDate.of(2026, 12, 16)
        assertNull(formatServiceDuration(-5, "14:00", spZone, refDate))
        val maxFormatted = requireNotNull(formatServiceDuration(Int.MAX_VALUE, "14:00", spZone, refDate))
        assertTrue(maxFormatted, maxFormatted.startsWith("cerca de 35791394 h 7 min (termina por volta de "))
        assertTrue(maxFormatted, maxFormatted.endsWith(" dias))"))
    }
}
