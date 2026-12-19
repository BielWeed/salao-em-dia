package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O aviso do pedido do barbeiro ficou adiado e saiu "de carona" no balão seguinte do cliente (que veio numa notificação
 * nova, sem o "atendente" de antes). Se essa tentativa encontra a notificação indisponível, ela tem de ser tentada de novo
 * como qualquer resposta: antes, o reenvio nunca era agendado e o cliente ficava sem aviso até escrever outra vez.
 */
class BarberCarriedNoticeRetryTest : BarberWaitingTestBase() {
    /** Recusa só o próximo envio, como uma notificação que sumiu por um instante (`Unavailable` = nenhum efeito externo). */
    private inner class UnavailableOnce : MessagingAdapter {
        var refuse = true
        override suspend fun send(conversationId: String, body: String): SendResult =
            if (refuse) {
                refuse = false
                SendResult.Unavailable("Sem ação de resposta compatível")
            } else gated.send(conversationId, body)
    }

    private suspend fun askDeferred() {
        t = clock
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("e1", "atendente", t)))
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:e1")?.state)
    }

    @Test fun `a carried notice refused once is scheduled for retry and goes out when the same notification is processed again`() = runBlocking {
        askDeferred()
        val adapter = UnavailableOnce()
        t = clock + 60_000L
        val second = batch(event("e2", "alô?", t))
        proc(adapter = adapter).process(second)
        val tried = requireNotNull(db.dao().outboxMessage("reply:e1"))
        assertEquals("PENDING", tried.state)
        assertEquals(1, tried.attempts)
        assertTrue(sent().isEmpty())
        assertEquals("o reenvio é agendado para a hora do backoff", tried.nextAttemptAt, findOperationalPendingRetryAt(db, second))
        // O temporizador de reenvio reprocessa a MESMA notificação (e2 já foi lido): o aviso sai.
        t += 1_000L
        proc(adapter = adapter).process(second)
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:e1")?.state)
        // E não sai duas vezes.
        proc(adapter = adapter).process(second)
        assertEquals(listOf(confirmation), sent())
    }

    @Test fun `a notice with zero attempts is not resurrected by an older notification and goes out when the current notification is reprocessed`() = runBlocking {
        askDeferred()
        t = clock + 60_000L
        var valid = true
        val second = batch(event("e2", "alô?", t))
        // Este lote também fica adiado: a linha continua PENDENTE sem nenhuma tentativa.
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(second)
        assertEquals(0, db.dao().outboxMessage("reply:e1")?.attempts)
        assertNull(findOperationalPendingRetryAt(db, second))
        t += 1_000L
        // Notificação anterior ao watermark atual não ressuscita o aviso.
        proc().process(batch(event("e1", "atendente", clock)))
        assertTrue("notificação antiga não ressuscita aviso pendente", sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:e1")?.state)
        // Reprocessar a notificação atual (ex.: reconexão durante a espera) entrega o aviso uma única vez.
        assertEquals(SendResult.Sent, proc().process(second))
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:e1")?.state)
        assertNull(proc().process(second))
        clientSays("e3", "alô", 2)
        assertEquals(listOf(confirmation), sent())
    }

    @Test fun `edited attendant request during pacing delivers pending notice with zero attempts once`() = runBlocking {
        askDeferred()
        assertEquals(0, db.dao().outboxMessage("reply:e1")?.attempts)
        t = clock + 1_000L
        // Edição no WhatsApp: mesmo timestamp da mensagem original com nova chave.
        val edited = batch(event("e1-edit", "atendente por favor", clock))
        assertEquals(SendResult.Sent, proc().process(edited))
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:e1")?.state)
        assertNull(db.dao().outboxMessage("reply:e1-edit"))
        // Reprocessar a notificação editada não duplica o aviso.
        assertNull(proc().process(edited))
        assertEquals(listOf(confirmation), sent())
    }

    @Test fun `a carried notice is not retried once the conversation went back to the robot`() = runBlocking {
        askDeferred()
        val adapter = UnavailableOnce()
        t = clock + 60_000L
        val second = batch(event("e2", "alô?", t))
        proc(adapter = adapter).process(second)
        assertNotNull(findOperationalPendingRetryAt(db, second))
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = t))
        assertNull("o dono devolveu: o aviso velho foi cancelado, nada a reenviar", findOperationalPendingRetryAt(db, second))
        t += 1_000L
        proc(adapter = adapter).process(second)
        assertTrue(sent().isEmpty())
    }
}
