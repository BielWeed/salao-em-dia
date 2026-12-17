package com.barberflow.app.conversation

import org.junit.Assert.*
import org.junit.Test

class ConversationEngineTest {
    private val engine = ConversationEngine()
    @Test fun `happy path emits booking command once`() {
        var state = engine.handle(Session(), "oi").session
        state = engine.handle(state, "Corte").session
        state = engine.handle(state, "qualquer").session
        state = engine.handle(state, "20/09").session
        state = engine.handle(state, "14:30").session
        val result = engine.handle(state, "confirmar")
        assertEquals(Step.CONFIRMING, result.session.step)
        assertTrue(result.command is Command.ConfirmBooking)
        assertNull(engine.handle(result.session, "confirmar").command)
    }
    @Test fun `invalid date preserves state`() { assertEquals(Step.DATE, engine.handle(Session(Step.DATE), "amanhã").session.step) }
    @Test fun `human handoff suspends automation`() { assertEquals(Step.HUMAN, engine.handle(Session(), "atendente").session.step) }
    @Test fun `paused session never advances`() { assertEquals(Step.START, engine.handle(Session(paused=true), "oi").session.step) }
    @Test fun `back after completed action does not offer to edit a committed operation`() {
        ConversationMode.entries.forEach { mode ->
            val session = Session(step = Step.COMPLETE, mode = mode, targetAppointmentId = "booked")
            val result = engine.handle(session, "voltar")
            val complete = engine.handle(session, "obrigado")
            assertEquals(session, result.session)
            assertNull(result.command)
            assertEquals("complete", result.messageKey)
            assertEquals(complete, result)
            assertTrue(result.reply.contains("já foi concluída"))
            assertTrue(result.reply.contains("*menu*"))
            assertTrue(result.reply.contains("*agendamentos*"))
        }
    }
    @Test fun `messages after completed action are not marked as unrecognized input`() {
        val session = Session(step = Step.COMPLETE, mode = ConversationMode.BOOK, targetAppointmentId = "booked")
        for (thanks in listOf("Obrigado", "Valeu", "👍")) {
            val result = engine.handle(session, thanks)
            assertEquals(Step.COMPLETE, result.session.step)
            assertFalse("Agradecimento após conclusão não deve contar como entrada inválida: $thanks", result.unrecognizedInput)
        }
    }
    @Test fun `back from review to time clears selected time in booking and reschedule modes`() {
        val bookingReview = Session(
            step = Step.REVIEW,
            service = "cut",
            professional = "barber",
            date = "2026-09-16",
            time = "09:30",
            mode = ConversationMode.BOOK,
        )
        val bookingTime = engine.handle(bookingReview, "voltar").session
        assertEquals(Step.TIME, bookingTime.step)
        assertEquals("cut", bookingTime.service)
        assertEquals("barber", bookingTime.professional)
        assertEquals("2026-09-16", bookingTime.date)
        assertNull(bookingTime.time)

        val bookingDate = engine.handle(bookingTime, "voltar").session
        assertEquals(Step.DATE, bookingDate.step)
        assertEquals("cut", bookingDate.service)
        assertEquals("barber", bookingDate.professional)
        assertNull(bookingDate.date)
        assertNull(bookingDate.time)

        val rescheduleReview = Session(
            step = Step.REVIEW,
            service = "cut",
            professional = "barber",
            date = "2026-09-16",
            time = "09:30",
            mode = ConversationMode.RESCHEDULE,
            targetAppointmentId = "bk-1",
        )
        val rescheduleTime = engine.handle(rescheduleReview, "voltar").session
        assertEquals(Step.TIME, rescheduleTime.step)
        assertEquals("cut", rescheduleTime.service)
        assertEquals("barber", rescheduleTime.professional)
        assertEquals("2026-09-16", rescheduleTime.date)
        assertNull(rescheduleTime.time)
        assertEquals(ConversationMode.RESCHEDULE, rescheduleTime.mode)
        assertEquals("bk-1", rescheduleTime.targetAppointmentId)

        val rescheduleDate = engine.handle(rescheduleTime, "voltar").session
        assertEquals(Step.DATE, rescheduleDate.step)
        assertEquals("cut", rescheduleDate.service)
        assertEquals("barber", rescheduleDate.professional)
        assertNull(rescheduleDate.date)
        assertNull(rescheduleDate.time)
        assertEquals(ConversationMode.RESCHEDULE, rescheduleDate.mode)
        assertEquals("bk-1", rescheduleDate.targetAppointmentId)
    }
}
