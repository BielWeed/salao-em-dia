package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O pedido no segundo balão passando pelo robô de verdade, com o freio contra robô falando com robô. */
class PedidoNaRajadaTest : BarberWaitingTestBase() {
    private suspend fun step() = db.dao().conversation(chat)?.step

    private suspend fun burst(name: String, atMinutes: Long, vararg texts: String) {
        t = clock + atMinutes * 60_000L
        proc().process(batch(*texts.mapIndexed { i, text -> event("$name-$i", text, t - texts.size + i) }.toTypedArray()))
    }

    private suspend fun openServices() {
        clientSays("oi", "oi", 0)
        clientSays("um", "1", 1)
        assertEquals("SERVICE", step())
    }

    @Test fun `greeting and request in two balloons get one answer and the number waits for it`() = runBlocking {
        openServices()
        val before = sent().size
        burst("a", 2, "Opa", "quero cortar o cabelo", "1")
        assertEquals("uma resposta só", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().startsWith("Você quis dizer *Corte*"))
        assertNull(db.dao().conversation(chat)?.service)
        clientSays("sim", "1", 3)
        assertEquals("cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `one message sent counts once so the request is served and the limit stays`() = runBlocking {
        openServices()
        clientSays("b1", "opa", 2)
        burst("b2", 3, "tudo bem?", "quero cortar o cabelo")
        assertEquals("SERVICE", step())
        assertTrue(sent().last(), sent().last().startsWith("Você quis dizer *Corte*"))
        clientSays("b3", "opa", 4)
        assertEquals("a terceira chama a equipe, como antes", "HUMAN", step())
        assertEquals(confirmation, sent().last())
    }

    @Test fun `another robot answering in two balloons still stops at the third`() = runBlocking {
        openServices()
        val before = sent().size
        for (i in 1..6) burst("c$i", 1L + i, "opa", "quero cortar o cabelo")
        assertEquals("HUMAN", step())
        assertTrue("saíram ${sent().size - before}", sent().size - before <= 4)
        assertTrue(confirmation in sent())
    }
}
