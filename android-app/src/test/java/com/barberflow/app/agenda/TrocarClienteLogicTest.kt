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
}
