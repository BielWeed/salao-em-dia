package com.barberflow.app.messaging

import com.barberflow.app.data.ClientEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Depois de "Separar do cliente", trocar para um cliente provisório (`nameConfirmed = false`) ou expirar a pergunta do nome,
 * envios antigos (`SENT`) continuam na fila (`outbox`). Dois balões seguidos no mesmo lote (`"Oi"` + `"Corte"`) precisam
 * perguntar o nome, nunca gravar `"Corte"` como nome confirmado.
 */
class NameQuestionAfterSeparateTest : BarberWaitingTestBase() {
    private suspend fun clientOf(chatId: String) =
        requireNotNull(db.dao().client(requireNotNull(bindings.get(chatId)?.clientId)))

    @Test fun `two messages in the same batch after separate ask the name instead of saving Corte as the name`() = runBlocking {
        clientSays("old-1", "oi", 0, chat)
        assertEquals(1, sent().size)

        t = clock + 60_000L
        assertTrue(bindings.separate(chat, t))

        t = clock + 2 * 60_000L
        proc().process(batch(event("sep-1", "Oi", t - 1), event("sep-2", "Corte", t), chatId = chat))

        val client = clientOf(chat)
        assertFalse("a palavra não pode virar o nome após separar", client.nameConfirmed)
        assertNotEquals("Corte", client.name)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(2, sent().size)
        assertTrue("a pergunta do nome precisa sair", sent().last().contains("qual é o seu *nome*"))
        assertFalse(sent().any { it.contains("Prazer") })

        // Depois que a pergunta do nome realmente chegou ao cliente, a próxima palavra vira o nome dele.
        clientSays("sep-3", "Maria", 3, chat)
        val confirmed = clientOf(chat)
        assertTrue(confirmed.nameConfirmed)
        assertEquals("Maria", confirmed.name)
    }

    @Test fun `two messages in the same batch after relink to a provisional client ask the name instead of saving Corte`() = runBlocking {
        clientSays("old-rel", "oi", 0, chat)
        assertEquals(1, sent().size)

        db.dao().saveClient(ClientEntity("prov", "Contato Novo", "", source = "whatsapp", nameConfirmed = false))
        t = clock + 60_000L
        assertTrue(bindings.relink(chat, "prov", t))

        t = clock + 2 * 60_000L
        proc().process(batch(event("rel-1", "Oi", t - 1), event("rel-2", "Corte", t), chatId = chat))

        val provisional = requireNotNull(db.dao().client("prov"))
        assertFalse("a palavra não pode virar o nome após trocar para provisório", provisional.nameConfirmed)
        assertNotEquals("Corte", provisional.name)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(2, sent().size)
        assertTrue("a pergunta do nome precisa sair", sent().last().contains("qual é o seu *nome*"))
        assertFalse(sent().any { it.contains("Prazer") })
    }

    @Test fun `two messages in the same batch after ask-name timeout ask the name instead of saving Corte`() = runBlocking {
        val fresh = "wa:" + "e".repeat(64)
        bindings.observe(fresh, "Visitante", clock)
        clientSays("to-1", "Oi", 0, fresh)
        assertEquals(1, sent().size)
        assertTrue(sent().last().contains("qual é o seu *nome*"))

        t = clock + 31 * 60_000L
        proc().process(batch(event("to-2", "Oi", t - 1), event("to-3", "Corte", t), chatId = fresh))

        val client = clientOf(fresh)
        assertFalse("a palavra não pode virar o nome após expirar", client.nameConfirmed)
        assertNotEquals("Corte", client.name)
        assertEquals("ASK_NAME", db.dao().conversation(fresh)?.step)
        assertEquals(2, sent().size)
        assertTrue("a pergunta do nome precisa sair novamente", sent().last().contains("qual é o seu *nome*"))
        assertFalse(sent().any { it.contains("Prazer") })
    }
}
