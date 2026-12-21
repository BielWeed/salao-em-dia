package com.barberflow.app.messaging

import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.ResultadoRemocao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Depois de "Remover cliente" (tela Clientes), a PRÓXIMA mensagem da pessoa tem de cair no caminho de sempre: o robô
 * cria um cliente provisório, pergunta o nome e ninguém fica com o horário de outro. Roda o robô de verdade.
 */
class ClientesRemoverFluxoTest : BarberWaitingTestBase() {
    @Test fun `after removing a client the next message makes the robot ask the name again`() = runBlocking {
        // A base já liga esta conversa ao cliente "João Silva" (cadastrado à mão, sem horário).
        clientSays("old-1", "oi", 0, chat)
        assertEquals(1, sent().size)
        val antigo = requireNotNull(bindings.get(chat)?.clientId)
        assertEquals("client", antigo)

        val saiu = mutableListOf<String>()
        val acoes = ClientesAcoes(db, onLeftWaiting = { saiu += it })
        t = clock + 10 * 60_000L
        assertEquals(ResultadoRemocao.Removido, acoes.removerCliente(antigo, t))
        assertNull(db.dao().client(antigo))
        assertNull(bindings.get(chat)?.clientId)
        assertFalse(requireNotNull(bindings.get(chat)).blocked)
        assertEquals(listOf(chat), saiu)

        val enviadasAntes = sent().size
        t = clock + 12 * 60_000L
        proc().process(batch(event("new-1", "Oi", t), chatId = chat))

        val novo = requireNotNull(db.dao().client(requireNotNull(bindings.get(chat)?.clientId)))
        assertNotEquals(antigo, novo.id)
        assertFalse("o nome volta a ser perguntado", novo.nameConfirmed)
        assertEquals("whatsapp", novo.source)
        assertEquals("ASK_NAME", db.dao().conversation(chat)?.step)
        assertEquals(enviadasAntes + 1, sent().size)
        assertTrue(sent().last().contains("qual é o seu *nome*"))
        assertNotNull(db.dao().client(novo.id))
    }

    private fun assertNotEquals(a: Any?, b: Any?) = org.junit.Assert.assertNotEquals(a, b)
}
