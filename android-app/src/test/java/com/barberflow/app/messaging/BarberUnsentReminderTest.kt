package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regra 2 do dono (18/12/2026), a borda da tentativa: um lembrete que a fila recusou ANTES de sair (cota, notificacao
 * indisponivel) nunca foi dito ao cliente, entao nao gasta um dos 3 lembretes nem abre 10 minutos de silencio. Um envio que
 * estourou NO MEIO (UNCERTAIN) pode ter saido e continua contando.
 */
class BarberUnsentReminderTest : BarberWaitingTestBase() {
    /** Adaptador que recusa o PRÓXIMO envio como a cota de envio faria (`Unavailable` = nenhum efeito externo). */
    private inner class QuotaOnce : MessagingAdapter {
        var refuse = false
        override suspend fun send(conversationId: String, body: String): SendResult =
            if (refuse) {
                refuse = false
                SendResult.Unavailable(MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON)
            } else gated.send(conversationId, body)
    }

    @Test fun `a reminder refused before leaving does not burn the quota nor start the 10 minute silence`() = runBlocking {
        val adapter = QuotaOnce()
        clientSays("ask", "atendente", 0)
        t = clock + 11 * 60_000L
        adapter.refuse = true
        proc(adapter = adapter).process(batch(event("m11", "oi", t)))
        val refused = requireNotNull(db.dao().outboxMessage("reply:m11"))
        assertEquals("CANCELLED", refused.state)
        assertEquals("a tentativa foi gravada, mas nada saiu", 1, refused.attempts)
        assertEquals(listOf(confirmation), sent())
        // O cliente insiste um minuto depois: o lembrete que não saiu sai agora.
        clientSays("m12", "oi?", 12)
        assertEquals(listOf(confirmation, reminder), sent())
        // E os 3 lembretes da espera continuam todos disponíveis (o recusado não gastou nenhum).
        clientSays("m23", "oi", 23)
        clientSays("m34", "oi", 34)
        clientSays("m45", "oi", 45)
        assertEquals(listOf(confirmation, reminder, reminder, reminder), sent())
    }

    /** O processo morreu (ou o envio estourou) com a linha em voo: ela fica UNCERTAIN, pode ter saído, e CONTA. */
    @Test fun `a reminder whose send blew up in flight stays uncertain and still counts as sent`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 11 * 60_000L
        val boom = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult = throw IllegalStateException("morreu no meio do envio")
        }
        proc(adapter = boom).process(batch(event("m11", "oi", t)))
        val row = requireNotNull(db.dao().outboxMessage("reply:m11"))
        assertEquals("UNCERTAIN", row.state)
        assertEquals(1, row.attempts)
        clientSays("m12", "oi?", 12)
        assertEquals("na dúvida se saiu, o robô não repete em 1 minuto", listOf(confirmation), sent())
    }
}
