package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cliente novo (nome ainda não confirmado) pediu o barbeiro na primeira mensagem, então NUNCA viu "qual é o seu nome?".
 * Se ele manda "0" e uma palavra no mesmo lote, a palavra não é a resposta de uma pergunta que ele não viu: antes, o aviso
 * do pedido (já enviado) fazia o robô achar que a pergunta tinha chegado e gravava "Corte" como o nome dele.
 */
class NameQuestionAfterBarberRequestTest : BarberWaitingTestBase() {
    private val fresh = "wa:" + "d".repeat(64)

    private suspend fun clientOf(chatId: String) = requireNotNull(db.dao().client(requireNotNull(bindings.get(chatId)?.clientId)))

    private suspend fun newContactAsksForTheBarber() {
        bindings.observe(fresh, "Visitante", clock)
        clientSays("n1", "atendente", 0, fresh)
        assertEquals("HUMAN", db.dao().conversation(fresh)?.step)
        assertEquals(listOf(confirmation), sent())
    }

    @Test fun `zero plus a word in the same batch asks the name instead of saving the word as the name`() = runBlocking {
        newContactAsksForTheBarber()
        t = clock + 2 * 60_000L
        proc().process(batch(event("z", "0", t - 1), event("w", "Corte", t), chatId = fresh))
        val client = clientOf(fresh)
        assertFalse("a palavra não pode virar o nome", client.nameConfirmed)
        assertTrue(client.name != "Corte")
        assertEquals("ASK_NAME", db.dao().conversation(fresh)?.step)
        assertEquals(2, sent().size)
        assertTrue("a pergunta do nome sai", sent().last().contains("qual é o seu *nome*"))
        assertFalse(sent().any { it.contains("Prazer") })
    }

    @Test fun `the same holds after a reminder was sent during the wait`() = runBlocking {
        newContactAsksForTheBarber()
        clientSays("n2", "oi", 11, fresh)
        assertEquals(listOf(confirmation, reminder), sent())
        t = clock + 12 * 60_000L
        proc().process(batch(event("z", "0", t - 1), event("w", "Barba", t), chatId = fresh))
        assertFalse(clientOf(fresh).nameConfirmed)
        assertEquals("ASK_NAME", db.dao().conversation(fresh)?.step)
        assertTrue(sent().last().contains("qual é o seu *nome*"))
    }

    @Test fun `once the name question really reached the client, the next word is his name`() = runBlocking {
        newContactAsksForTheBarber()
        clientSays("z", "0", 2, fresh)
        assertTrue("a pergunta chegou ao cliente", sent().last().contains("qual é o seu *nome*"))
        clientSays("w", "Maria", 3, fresh)
        val client = clientOf(fresh)
        assertTrue(client.nameConfirmed)
        assertEquals("Maria", client.name)
    }

    @Test fun `a name question still waiting to be sent swallows the first word, as before`() = runBlocking {
        bindings.observe(fresh, "Visitante", clock)
        t = clock
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("g", "oi", t), chatId = fresh))
        assertTrue(sent().isEmpty())
        clientSays("w", "Corte", 1, fresh)
        assertFalse(clientOf(fresh).nameConfirmed)
        assertTrue(sent().last().contains("qual é o seu *nome*"))
    }
}
