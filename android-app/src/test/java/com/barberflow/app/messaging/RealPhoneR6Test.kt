package com.barberflow.app.messaging

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Condicoes reais de aparelho (r6): processo morto durante espera de envio (J2), servico desconectado no instante
 * do despacho (J3) e reenvio de prompt/lista reconstruida carregado por outro balao (J6/K6).
 */
class RealPhoneR6Test : BarberWaitingTestBase() {
    private suspend fun goToReview() {
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1_000L
            proc().process(batch(event("pre$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
    }

    private inner class UnavailableOnce : MessagingAdapter {
        var refuse = true
        override suspend fun send(conversationId: String, body: String): SendResult =
            if (refuse) {
                refuse = false
                SendResult.Unavailable("Sem ação de resposta compatível")
            } else {
                gated.send(conversationId, body)
            }
    }

    // ---------- J2: processo morto durante ReplyPacing ----------

    @Test(timeout = 30_000)
    fun `J2 - fresh process re-reading confirmation 10 minutes after kill during pacing still sends it`() = runBlocking {
        goToReview()
        t += 1_000L
        val confirmTs = t
        val confirmEvent = event("j2-confirm", "1", confirmTs)

        // Processo #1: grava o agendamento, inbound_events (receivedAt=confirmTs) e reply:j2-confirm PENDING,
        // e morre durante ReplyPacing antes de enviar.
        var snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(confirmEvent)),
        )
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
        assertEquals("PENDING", db.dao().outboxMessage("reply:j2-confirm")?.state)
        assertTrue(sent().isEmpty())

        // Processo #2: 10 minutos depois, dispatcher novo (memoria firstSeenAt vazia) re-le a notificacao.
        t = confirmTs + 10 * 60_000L
        val taken = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val freshDispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { t },
            processAttempt = { work ->
                taken.complete(work)
                null
            },
        )
        try {
            assertTrue(freshDispatcher.enqueue(batch(confirmEvent), "key-after-restart"))
            val work = withTimeout(10_000) { taken.await() }
            // Confirma que a memoria nova marcou a chegada como agora (+10 min).
            assertEquals(t, work.receivedAt[confirmEvent.eventKey])
            val effective = resolveOperationalReceivedAt(db, work.batch.events, work.receivedAt)
            assertEquals("adaptador e processador devem enxergar o receivedAt gravado", confirmTs, effective[confirmEvent.eventKey])

            val result = proc().process(work.batch, work.receivedAt, work.carriedOwnEvents)
            assertEquals(SendResult.Sent, result)
            assertEquals("SENT", db.dao().outboxMessage("reply:j2-confirm")?.state)
            assertEquals(1, sent().size)
            assertTrue("confirmacao deve sair dentro da janela de 30 min: ${sent()}", sent().single().contains("Horário confirmado"))
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        } finally {
            freshDispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test fun `J2 - confirmation still pending past 30-minute window warns barber instead of disappearing silently`() = runBlocking {
        goToReview()
        t += 1_000L
        val confirmTs = t
        val confirmEvent = event("j2-expired", "1", confirmTs)

        var snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(confirmEvent)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:j2-expired")?.state)
        assertTrue(sent().isEmpty())

        // 31 minutos depois (> ANSWER_LIMIT_MS): nao envia, cancela a linha expirada e avisa o barbeiro.
        t = confirmTs + 31 * 60_000L
        assertNull(proc().process(batch(confirmEvent), receivedAt = mapOf(confirmEvent.eventKey to t)))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2-expired")?.state)
        val expectedWarning =
            "A resposta para João Silva já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(
            listOf(DismissedConfirmationWarning(expectedWarning, t)),
            settings.dismissedConfirmationWarnings,
        )
        assertEquals(expectedWarning, settings.lastDiagnostic)

        // Releitura posterior nao dispara erro nem duplica o aviso.
        t += 60_000L
        assertNull(proc().process(batch(confirmEvent), receivedAt = mapOf(confirmEvent.eventKey to t)))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    // ---------- J3: servico desconectado no instante do despacho ----------

    @Test fun `J3 - listener disconnect right after outbox claim unclaims back to PENDING and sends on reconnect`() = runBlocking {
        goToReview()
        t += 1_000L
        val confirmEvent = event("j3-disconnect", "1", t)

        // Simula o ouvinte desconectando exatamente apos claimOutbox (quando a linha vira UNCERTAIN).
        val racingProc = OperationalMessageProcessor(
            db = db,
            adapter = gated,
            enabled = {
                if (db.dao().outboxMessage("reply:j3-disconnect")?.state == "UNCERTAIN") {
                    settings.setListenerConnected(false)
                }
                settings.operationalEnabled && !settings.paused && settings.listenerConnected
            },
            now = { t },
            onDispatch = { expected = it },
            settings = settings,
        )
        assertNull(racingProc.process(batch(confirmEvent)))
        assertTrue("nada deve sair com o ouvinte desconectado", sent().isEmpty())
        val unclaimed = requireNotNull(db.dao().outboxMessage("reply:j3-disconnect"))
        assertEquals("queda temporaria do ouvinte deve devolver a linha para PENDING, nao CANCELLED", "PENDING", unclaimed.state)
        assertEquals(0, unclaimed.attempts)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Ouvinte reconecta: reprocessar a notificacao envia a confirmacao normalmente.
        settings.setListenerConnected(true)
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(confirmEvent)))
        assertEquals("SENT", db.dao().outboxMessage("reply:j3-disconnect")?.state)
        assertEquals(1, sent().size)
        assertTrue(sent().single().contains("Horário confirmado"))

        // Controle: pausa real da dona continua cancelando a resposta.
        t += 2_000L
        val ownerPausedEvent = event("j3-owner-paused", "oi", t)
        assertNull(
            proc(pacing = ReplyPacing { settings.paused = true }).process(batch(ownerPausedEvent)),
        )
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j3-owner-paused")?.state)
        assertEquals(1, sent().size)
    }

    // ---------- J6/K6: prompt/lista reconstruida carregado por outro balao ----------

    @Test fun `J6-K6 - reprinted time list carried by a new number schedules retry after Unavailable and sends on retry`() = runBlocking {
        clientSays("k1", "oi", 0)
        clientSays("k2", "1", 1)
        clientSays("k3", "1", 2)
        clientSays("k4", "1", 3)
        clientSays("k5", "1", 4)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 09:30"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ 10:00"))

        db.dao().saveClient(ClientEntity("other", "Outro Cliente", ""))
        db.dao().insertAppointment(
            AppointmentEntity("taken-j6", "other", "barber", "cut", clock + 30 * 60_000L, clock + 60 * 60_000L, "CONFIRMED"),
        )
        val before = sent().size
        var snapshotValid = true
        t = clock + 5 * 60_000L
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("k6", "abc", t))),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:k6")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:k6")?.attempts)

        // Notificacao nova traz apenas o "1" (sem k6): carrega a lista reconstruida reply:k6, que falha 1 vez com Unavailable.
        val adapter = UnavailableOnce()
        t = clock + 5 * 60_000L + 1_000L
        val second = batch(event("k7", "1", t))
        val firstProc = proc(adapter = adapter)
        val firstResult = firstProc.process(second)
        assertTrue(firstResult is SendResult.Unavailable)
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        assertNull("1 da lista velha nao pode escolher 10:00", db.dao().conversation(chat)?.time)
        assertEquals("reply:k6", firstProc.lastCarriedOutboxId)
        val tried = requireNotNull(db.dao().outboxMessage("reply:k6"))
        assertEquals("PENDING", tried.state)
        assertEquals(1, tried.attempts)
        assertEquals(before, sent().size)

        assertEquals(tried.nextAttemptAt, findOperationalPendingRetryAt(db, second, firstProc.lastCarriedOutboxId))
        assertEquals(tried.nextAttemptAt, findOperationalPendingRetryAt(db, second))
        val directive = finalizeOperationalAttempt(
            result = firstResult,
            work = QueuedOperationalWork(second, "key-j6", attempt = 0),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, second, firstProc.lastCarriedOutboxId) },
        )
        assertEquals(RetryDirective(tried.nextAttemptAt), directive)

        // Temporizador de reenvio reprocessa a mesma notificacao (k7 ja foi lido): a lista reconstruida sai.
        t += 1_000L
        assertEquals(SendResult.Sent, proc(adapter = adapter).process(second))
        assertEquals("SENT", db.dao().outboxMessage("reply:k6")?.state)
        assertEquals(before + 1, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ 10:00"))
        assertFalse(sent().last(), sent().last().contains("09:30"))

        // Reprocessar de novo nao duplica o envio.
        assertNull(proc(adapter = adapter).process(second))
        assertEquals(before + 1, sent().size)
    }

    @Test fun `J6-K6 - ASK_NAME prompt carried by a follow-up balloon schedules retry after Unavailable and sends on retry`() = runBlocking {
        val newChat = "wa:" + "b".repeat(64)
        var snapshotValid = true
        t = clock
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("a1", "Oi", t), chatId = newChat)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:a1")?.state)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)

        val adapter = UnavailableOnce()
        t += 1_000L
        val second = batch(event("a2", "Quero cortar", t), chatId = newChat)
        val firstProc = proc(adapter = adapter)
        val firstResult = firstProc.process(second)
        assertTrue(firstResult is SendResult.Unavailable)
        assertEquals("reply:a1", firstProc.lastCarriedOutboxId)
        val tried = requireNotNull(db.dao().outboxMessage("reply:a1"))
        assertEquals("PENDING", tried.state)
        assertEquals(1, tried.attempts)
        assertEquals(tried.nextAttemptAt, findOperationalPendingRetryAt(db, second, firstProc.lastCarriedOutboxId))
        assertEquals(tried.nextAttemptAt, findOperationalPendingRetryAt(db, second))

        t += 1_000L
        assertEquals(SendResult.Sent, proc(adapter = adapter).process(second))
        assertEquals("SENT", db.dao().outboxMessage("reply:a1")?.state)
        assertEquals(1, sent().size)
        assertTrue(sent().single().contains("nome", ignoreCase = true))
    }
}
