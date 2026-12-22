package com.barberflow.app.agenda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class TrocarClienteLogicTest {
    private val zone = ZoneId.of("America/Sao_Paulo")

    @Test fun `shouldShowClientSearch only enables search when there are more than 8 clients`() {
        assertFalse(shouldShowClientSearch(0))
        assertFalse(shouldShowClientSearch(1))
        assertFalse(shouldShowClientSearch(8))
        assertTrue(shouldShowClientSearch(9))
        assertTrue(shouldShowClientSearch(25))
    }

    @Test fun `formatChangeClientConfirmMessage uses dd-MM and HH-mm in the schedule timezone`() {
        val epochMs = LocalDateTime.of(2026, 3, 5, 9, 5).atZone(zone).toInstant().toEpochMilli()
        assertEquals(
            "Passar o horário de 05/03 às 09:05 de Maria para João?",
            formatChangeClientConfirmMessage(
                startsAtEpochMs = epochMs,
                zone = zone,
                currentClientName = "Maria",
                newClientName = "João",
            ),
        )
    }

    @Test fun `success and failure messages keep plain Portuguese wording`() {
        assertEquals(
            "Horário passado para Carlos.",
            formatChangeClientSuccessMessage("Carlos"),
        )
        assertEquals(
            "Não foi possível trocar o cliente. O horário continua com Maria.",
            formatChangeClientFailureMessage("Maria"),
        )
    }

    @Test fun `success message announces cancelled reminder for previous client when needed`() {
        assertEquals(
            "Horário passado para João. O lembrete marcado para Maria foi cancelado.",
            formatChangeClientSuccessMessage(
                newClientName = "João",
                previousClientName = "Maria",
                cancelledPendingReminder = true,
            ),
        )
        assertEquals(
            "Horário passado para João.",
            formatChangeClientSuccessMessage(
                newClientName = "João",
                previousClientName = "Maria",
                cancelledPendingReminder = false,
            ),
        )
        assertEquals(
            "Horário passado para João. O lembrete marcado para Cliente foi cancelado.",
            formatChangeClientSuccessMessage(
                newClientName = "João",
                previousClientName = "   ",
                cancelledPendingReminder = true,
            ),
        )
    }

    @Test fun `formatChangeClientConfirmMessage includes year only when appointment year differs from now in schedule timezone`() {
        val dec28 = LocalDateTime.of(2026, 12, 28, 10, 0).atZone(zone).toInstant().toEpochMilli()
        val jan5Next = LocalDateTime.of(2027, 1, 5, 9, 5).atZone(zone).toInstant().toEpochMilli()
        val dec30Same = LocalDateTime.of(2026, 12, 30, 16, 30).atZone(zone).toInstant().toEpochMilli()

        assertEquals(
            "Passar o horário de 05/01/2027 às 09:05 de Maria para João?",
            formatChangeClientConfirmMessage(
                startsAtEpochMs = jan5Next,
                zone = zone,
                currentClientName = "Maria",
                newClientName = "João",
                nowEpochMs = dec28,
            ),
        )
        assertEquals(
            "Passar o horário de 30/12 às 16:30 de Maria para João?",
            formatChangeClientConfirmMessage(
                startsAtEpochMs = dec30Same,
                zone = zone,
                currentClientName = "Maria",
                newClientName = "João",
                nowEpochMs = dec28,
            ),
        )

        val edge = java.time.Instant.parse("2027-01-01T01:30:00Z").toEpochMilli()
        val jan5Utc = LocalDateTime.of(2027, 1, 5, 15, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals(
            "Passar o horário de 05/01/2027 às 12:00 de Maria para João?",
            formatChangeClientConfirmMessage(jan5Utc, zone, "Maria", "João", edge),
        )
        assertEquals(
            "Passar o horário de 05/01 às 15:00 de Maria para João?",
            formatChangeClientConfirmMessage(jan5Utc, ZoneId.of("UTC"), "Maria", "João", edge),
        )
    }
}
