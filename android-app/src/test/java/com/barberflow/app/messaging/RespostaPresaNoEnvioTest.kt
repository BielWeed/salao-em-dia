package com.barberflow.app.messaging

import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 31/12/2026: o serviço encerrado enquanto o robô reivindica a resposta. A transação gravava UNCERTAIN depois de o envio já ter
 * desistido, e a resposta nunca mais saía. Nada foi entregue, então a linha precisa voltar para a fila.
 */
class RespostaPresaNoEnvioTest : BarberWaitingTestBase() {
    private val askId = "reply:ask"

    private fun dispatcher(pauseGate: suspend (String) -> Boolean = { false }) =
        OutboxDispatcher(db, fake, pauseGate = pauseGate, now = { t })

    /** O pedido de barbeiro gravado com a resposta ainda na fila: a notificação mudou durante a espera do envio. */
    private suspend fun askStaysQueued() {
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("ask", "atendente", t)))
        assertEquals("PENDING", db.dao().outboxMessage(askId)?.state)
    }

    /** Encerra o serviço dentro da transação que reivindica e segura o fio, para o envio desistir antes do COMMIT. */
    private suspend fun dispatchWhileServiceStops(vararg confirmations: String) {
        val service = CoroutineScope(Job() + Dispatchers.IO)
        var held = false
        val stopping = dispatcher(pauseGate = {
            if (!held) {
                held = db.inTransaction()
                service.cancel()
                Thread.sleep(300)
            }
            false
        })
        service.launch { stopping.dispatch(askId, confirmations.toList()) }.join()
        assertTrue("o cancelamento precisa cair dentro da reivindicação", held)
        // Sem o conserto a transação solta termina depois: esta entra na fila do banco atrás dela.
        db.runCommittedTransaction<Unit>({ false }, {}) { }
        assertTrue(sent().isEmpty())
    }

    /** Encerra o serviço com a mensagem já entregue ao WhatsApp; depois o robô volta e tenta de novo. */
    private suspend fun assertSentOnceWhenStoppedAfterSend(state: String, afterSend: suspend () -> SendResult) {
        askStaysQueued()
        val service = CoroutineScope(Job() + Dispatchers.IO)
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                val active = currentCoroutineContext()[OutboxSend]!!
                active.tracksSendStart.set(true)
                active.sendStarted.set(true)
                fake.sent += conversationId to body
                service.cancel()
                return afterSend()
            }
        }
        service.launch { OutboxDispatcher(db, adapter, pauseGate = { false }, now = { t }).dispatch(askId) }.join()
        assertEquals(state, db.dao().outboxMessage(askId)?.state)
        dispatcher().dispatch(askId)
        proc().process(batch(event("ask", "atendente", t)))
        assertEquals("o cliente recebe uma vez só", listOf(confirmation), sent())
    }

    /**
     * Encerra o serviço na porta do envio: o withContext junta [OutboxSend] ao contexto, e é aí que este elemento é consultado, depois
     * da última leitura do banco e antes de o adaptador rodar. Depende de como a biblioteca junta contextos: o teste confere [fired].
     */
    private class StopAtSendEntry(private val stop: () -> Unit) : AbstractCoroutineContextElement(StopAtSendEntry) {
        companion object Key : CoroutineContext.Key<StopAtSendEntry>
        var fired = false
        override fun minusKey(key: CoroutineContext.Key<*>): CoroutineContext {
            if (key === OutboxSend.Key) {
                fired = true
                stop()
            }
            return super.minusKey(key)
        }
    }

    private suspend fun assertQueuedAgain(id: String) {
        val row = db.dao().outboxMessage(id)
        assertEquals("$id volta para a fila", "PENDING", row?.state)
        assertEquals("$id não gasta tentativa", 0, row?.attempts)
    }

    @Test(timeout = 30_000)
    fun `servico encerrado na reivindicacao devolve a resposta e ela sai quando o robo volta`() {
        runBlocking {
            askStaysQueued()
            dispatchWhileServiceStops()
            assertQueuedAgain(askId)
            proc().process(batch(event("ask", "atendente", t)))
            assertEquals(listOf(confirmation), sent())
            assertEquals("SENT", db.dao().outboxMessage(askId)?.state)
        }
    }

    @Test(timeout = 30_000)
    fun `servico encerrado bem na entrada do envio devolve a resposta e ela sai uma vez`() {
        runBlocking {
            askStaysQueued()
            val service = CoroutineScope(Job() + Dispatchers.IO)
            val entry = StopAtSendEntry { service.cancel() }
            var entered = 0
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    entered++
                    return fake.send(conversationId, body)
                }
            }
            service.launch(entry) { OutboxDispatcher(db, adapter, pauseGate = { false }, now = { t }).dispatch(askId) }.join()
            assertTrue("o cancelamento precisa cair na entrada do envio", entry.fired)
            assertEquals("o adaptador não pode ter rodado", 0, entered)
            assertQueuedAgain(askId)
            assertEquals(SendResult.Sent, dispatcher().dispatch(askId))
            proc().process(batch(event("ask", "atendente", t)))
            assertEquals(listOf(confirmation), sent())
        }
    }

    @Test(timeout = 30_000)
    fun `servico encerrado depois de entregar nao envia de novo`() {
        runBlocking { assertSentOnceWhenStoppedAfterSend("SENT") { SendResult.Sent } }
    }

    @Test(timeout = 30_000)
    fun `servico encerrado sem saber se entregou nao envia de novo`() {
        runBlocking { assertSentOnceWhenStoppedAfterSend("UNCERTAIN") { awaitCancellation() } }
    }

    @Test(timeout = 30_000)
    fun `servico encerrado na reivindicacao devolve tambem a confirmacao que ia junto`() {
        runBlocking {
            askStaysQueued()
            db.dao().enqueue(OutboxEntity("conf", chat, "Horário marcado!", "confirm:conf"))
            dispatchWhileServiceStops("conf")
            assertQueuedAgain(askId)
            assertQueuedAgain("conf")
            assertEquals(SendResult.Sent, dispatcher().dispatch(askId, listOf("conf")))
            assertEquals(listOf("Horário marcado!\n\n$confirmation"), sent())
        }
    }
}
