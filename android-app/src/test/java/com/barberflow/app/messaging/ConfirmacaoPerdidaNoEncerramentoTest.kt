package com.barberflow.app.messaging

import androidx.room.RoomDatabase
import com.barberflow.app.data.AppDatabase
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 31/12/2026: o servico encerrado (`onDestroy`) na hora em que a confirmacao de um horario marcado e cancelada. O horario segue na
 * agenda e o cliente ficou sem a resposta: a dona precisa saber, uma vez so.
 */
class ConfirmacaoPerdidaNoEncerramentoTest : BarberWaitingTestBase() {
    private val service = CoroutineScope(Job() + Dispatchers.IO)
    private val reply = "reply:c1"

    /** Roda na hora em que o banco cancela UMA linha da fila, ainda dentro da gravacao. */
    @Volatile private var onRowCancelled: (() -> Unit)? = null

    override fun prepare(builder: RoomDatabase.Builder<AppDatabase>) {
        builder.setQueryCallback(
            RoomDatabase.QueryCallback { sql, _ ->
                if (sql.startsWith("UPDATE outbox SET state='CANCELLED' WHERE id=")) onRowCancelled?.also { onRowCancelled = null }?.invoke()
            },
            Executor { it.run() },
        )
    }

    private suspend fun goToReview() {
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1000
            proc().process(batch(event("pre$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
        t += 2_000L
    }

    private suspend fun processInService(processor: OperationalMessageProcessor, event: OperationalEvent) {
        service.launch { processor.process(batch(event)) }.join()
        // Uma transacao solta (sem o conserto ela termina depois) ja acabou quando esta, atras dela na fila do banco, roda.
        db.runCommittedTransaction<Unit>({ false }, {}) { }
    }

    private suspend fun assertOwnerWarnedOnce(state: String = "CANCELLED") {
        assertEquals(state, db.dao().outboxMessage(reply)?.state)
        assertEquals("o horario segue na agenda", 1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
        assertTrue(fake.sent.isEmpty())
        assertEquals("a dona precisa saber, uma vez so", 1, settings.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000)
    fun `servico encerrado enquanto a confirmacao vencida e cancelada ainda avisa a dona`() = runBlocking {
        goToReview()
        val choice = event("c1", "1", t)
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(choice))
        assertEquals("PENDING", db.dao().outboxMessage(reply)?.state)
        // A mensagem ja vista so vence depois de 30 minutos (a nova, depois de 5).
        t += 31 * 60_000L
        onRowCancelled = {
            service.cancel()
            // Segura a transacao: o cancelamento chega ao processador antes do COMMIT.
            Thread.sleep(300)
        }
        processInService(proc(), choice)
        assertOwnerWarnedOnce()
    }

    @Test(timeout = 30_000)
    fun `servico encerrado enquanto o robo desligado cancela a confirmacao ainda avisa a dona`() = runBlocking {
        goToReview()
        onRowCancelled = { service.cancel() }
        processInService(proc(pacing = ReplyPacing { settings.paused = true }), event("c1", "1", t))
        assertOwnerWarnedOnce()
        assertTrue(settings.isConfirmationWarningRecorded(reply))
    }

    @Test(timeout = 30_000)
    fun `servico encerrado na espera depois que a dona pausou a conversa ainda avisa a dona`() = runBlocking {
        goToReview()
        val pacing = ReplyPacing {
            bindings.pause(chat, now = t)
            service.cancel()
            awaitCancellation()
        }
        processInService(proc(pacing = pacing), event("c1", "1", t))
        assertOwnerWarnedOnce()
        assertTrue(settings.isConfirmationWarningRecorded(reply))
    }

    @Test(timeout = 30_000)
    fun `servico encerrado enquanto o envio da confirmacao falha ainda avisa a dona`() = runBlocking {
        goToReview()
        val failing = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                service.cancel()
                return SendResult.Failed("sem envio")
            }
        }
        processInService(proc(adapter = failing), event("c1", "1", t))
        assertOwnerWarnedOnce(state = "FAILED")
        assertTrue(settings.isConfirmationWarningRecorded(reply))
    }

    @Test(timeout = 30_000)
    fun `servico encerrado na espera com a confirmacao ainda na fila nao avisa nada`() = runBlocking {
        goToReview()
        val pacing = ReplyPacing {
            service.cancel()
            awaitCancellation()
        }
        processInService(proc(pacing = pacing), event("c1", "1", t))
        assertNotNull(db.dao().outboxMessage(reply))
        assertEquals("PENDING", db.dao().outboxMessage(reply)?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }
}
