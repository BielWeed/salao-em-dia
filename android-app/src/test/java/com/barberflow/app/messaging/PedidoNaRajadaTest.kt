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

    /** "Opa" e o pedido com a resposta esperando os segundos antes do envio; [deleted]: o balão que a cliente apaga nessa espera. */
    private suspend fun answersOnceAfterWaiting(key: String, oneByOne: Boolean, deleted: Int? = null) {
        openServices()
        val before = sent().size
        var valid = true
        val events = listOf(event("$key-1", "opa", t + 1_000L), event("$key-2", "quero cortar o cabelo", t + 2_000L))
        for (seen in if (oneByOne) listOf(events.take(1), events) else listOf(events)) {
            t = seen.last().timestamp
            valid = true
            proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(*seen.toTypedArray()))
        }
        assertEquals("nada saiu ainda", before, sent().size)
        t += 1_000L
        val left = events.mapIndexed { i, sent ->
            if (i != deleted) sent
            else OperationalEvent("$key-$i-del", "🚫 Mensagem apagada", sent.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        }
        proc().process(batch(*left.toTypedArray()))
        assertEquals("$key: uma resposta", before + 1, sent().size)
        assertTrue(sent().last(), sent().last().startsWith("Você quis dizer *Corte*"))
        t += 5_000L
        proc().process(batch(*left.toTypedArray(), event("$key-3", "corte", t)))
        assertEquals("$key: o próximo pedido é ouvido", "cut", db.dao().conversation(chat)?.service)
    }

    @Test fun `request deleted before the send still gets one answer, same batch`() = runBlocking {
        answersOnceAfterWaiting("d1", oneByOne = false, deleted = 1)
    }

    @Test fun `request deleted before the send still gets one answer, two batches`() = runBlocking {
        answersOnceAfterWaiting("d2", oneByOne = true, deleted = 1)
    }

    @Test fun `greeting deleted before the send still answers the request, same batch`() = runBlocking {
        answersOnceAfterWaiting("g1", oneByOne = false, deleted = 0)
    }

    @Test fun `greeting deleted before the send still answers the request, two batches`() = runBlocking {
        answersOnceAfterWaiting("g2", oneByOne = true, deleted = 0)
    }

    @Test fun `request kept during the wait gets one answer, same batch`() = runBlocking {
        answersOnceAfterWaiting("k1", oneByOne = false)
    }

    @Test fun `request kept during the wait gets one answer, two batches`() = runBlocking {
        answersOnceAfterWaiting("k2", oneByOne = true)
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
