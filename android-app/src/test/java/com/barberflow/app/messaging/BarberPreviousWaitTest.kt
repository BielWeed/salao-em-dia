package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regra 2 do dono (18/12/2026), a borda do relogio: o aparelho esteve com a hora adiantada numa espera antiga, o relogio
 * voltou, e o cliente pediu o barbeiro de novo. Os lembretes da espera NOVA contam so da espera nova.
 */
class BarberPreviousWaitTest : BarberWaitingTestBase() {
    @Test fun `a previous wait recorded while the clock was ahead does not silence the reminders of the new wait`() = runBlocking {
        // Primeira espera com o relógio do aparelho 2 h adiantado.
        t = clock + 2 * 3_600_000L
        proc().process(batch(event("ask1", "atendente", t)))
        assertEquals(listOf(confirmation), sent())
        // O relógio volta, o dono devolve ao robô e o cliente pede o barbeiro de novo.
        t = clock
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = t))
        clientSays("ask2", "atendente", 1)
        assertEquals(listOf(confirmation, confirmation), sent())
        clientSays("m5", "oi", 5)
        assertEquals("dentro dos 10 min da NOVA espera segue calado", 2, sent().size)
        clientSays("m15", "tem alguém aí?", 15)
        assertEquals("14 min depois do aviso da nova espera: lembrete", listOf(confirmation, confirmation, reminder), sent())
    }
}
