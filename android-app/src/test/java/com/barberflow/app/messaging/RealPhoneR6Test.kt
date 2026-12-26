package com.barberflow.app.messaging

import com.barberflow.app.data.BookingStore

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
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertFalse(settings.lastDiagnostic.contains("João"))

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

    // ---------- B2: confirmacao pendente descartada por lote novo / editado / apagado ----------

    @Test fun `pending confirmation missing from the new batch warns the barber`() = runBlocking {
        goToReview()
        t += 1_000L
        val confirmEvent = event("b2-confirm", "1", t)
        var snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(confirmEvent)),
        )
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
        assertEquals("PENDING", db.dao().outboxMessage("reply:b2-confirm")?.state)
        assertTrue(sent().isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Novo lote traz apenas "valeu" (sem o "1"): a confirmacao pendente morre e o barbeiro precisa ser avisado.
        t += 1_000L
        val thanksEvent = event("b2-valeu", "valeu", t)
        assertEquals(SendResult.Sent, proc().process(batch(thanksEvent)))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b2-confirm")?.state)
        val expectedWarning =
            "A resposta para João Silva já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(
            listOf(DismissedConfirmationWarning(expectedWarning, t)),
            settings.dismissedConfirmationWarnings,
        )

        // Controle 1: se a confirmacao ja gerou aviso de notificacao dispensada, cancelar depois nao avisa de novo.
        settings.clearDismissedConfirmationWarnings()
        val chatDismissed = "wa:" + "c".repeat(64)
        db.dao().saveClient(ClientEntity("client-b2-dismissed", "Carlos Lima", ""))
        bindings.observe(chatDismissed, "Carlos Lima", t)
        assertTrue(bindings.link(chatDismissed, "client-b2-dismissed"))
        assertTrue(bindings.resume(chatDismissed, 0))
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "2").withIndex()) {
            t += 1_000L
            proc().process(batch(event("b2-d-pre$i", body, t), chatId = chatDismissed))
        }
        assertEquals("REVIEW", db.dao().conversation(chatDismissed)?.step)

        t += 1_000L
        val dismissedConfirm = event("b2-d-confirm", "1", t)
        var snapshotValidD = true
        var dismissedD = false
        val dismissedProc = OperationalMessageProcessor(
            db = db,
            adapter = gated,
            enabled = { !settings.paused },
            now = { t },
            onDispatch = { expected = it },
            settings = settings,
            replyPacing = ReplyPacing {
                snapshotValidD = false
                dismissedD = true
            },
            snapshotCurrent = { snapshotValidD },
            notificationDismissed = { dismissedD },
        )
        assertNull(dismissedProc.process(batch(dismissedConfirm, chatId = chatDismissed)))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b2-d-confirm")?.state)
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Barbeiro tocou "Ja conferi": quando o lote novo sem o "1" cancela a linha, nao reabre o aviso.
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("b2-d-valeu", "valeu", t), chatId = chatDismissed)))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b2-d-confirm")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Controle 2: o cliente tenta cancelar o proprio horario numa rajada logo depois do "1". O cancelamento nao
        // vale sem o resumo "Cancelar ...?" ter chegado a ele, entao o horario continua marcado e o ✅ nunca saiu:
        // aqui o aviso ao barbeiro e verdadeiro.
        val chatSelfCancel = "wa:" + "d".repeat(64)
        db.dao().saveClient(ClientEntity("client-b2-cancel", "Pedro Alves", ""))
        bindings.observe(chatSelfCancel, "Pedro Alves", t)
        assertTrue(bindings.link(chatSelfCancel, "client-b2-cancel"))
        assertTrue(bindings.resume(chatSelfCancel, 0))
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "3").withIndex()) {
            t += 1_000L
            proc().process(batch(event("b2-c-pre$i", body, t), chatId = chatSelfCancel))
        }
        assertEquals("REVIEW", db.dao().conversation(chatSelfCancel)?.step)

        t += 1_000L
        var snapshotValidC = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValidC = false },
                snapshotCurrent = { snapshotValidC },
            ).process(batch(event("b2-c-confirm", "1", t), chatId = chatSelfCancel)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:b2-c-confirm")?.state)

        val cancelEvents = listOf("menu", "2", "1", "2", "1").mapIndexed { idx, body ->
            t += 1_000L
            event("b2-c-cancel-$idx", body, t)
        }
        assertEquals(SendResult.Sent, proc().process(batch(*cancelEvents.toTypedArray(), chatId = chatSelfCancel)))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b2-c-confirm")?.state)
        assertEquals(
            "a rajada nao cancela o horario antes de o resumo chegar ao cliente",
            "CONFIRMED",
            db.dao().appointments().first().single { it.clientId == "client-b2-cancel" }.status,
        )
        assertEquals("REVIEW", db.dao().conversation(chatSelfCancel)?.step)
        assertEquals(
            "horario de pe e ✅ nao enviado: o barbeiro e avisado",
            1,
            settings.dismissedConfirmationWarnings.size,
        )

        // Controle 3: o barbeiro cancela o horario na agenda enquanto o ✅ ainda espera; o lote seguinte sem o "1"
        // nao pode avisar "confirmacao nao enviada", porque o horario ja nao existe.
        settings.clearDismissedConfirmationWarnings()
        val chatAgenda = "wa:" + "e".repeat(64)
        db.dao().saveClient(ClientEntity("client-b2-agenda", "Rita Souza", ""))
        bindings.observe(chatAgenda, "Rita Souza", t)
        assertTrue(bindings.link(chatAgenda, "client-b2-agenda"))
        assertTrue(bindings.resume(chatAgenda, 0))
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "4").withIndex()) {
            t += 1_000L
            proc().process(batch(event("b2-a-pre$i", body, t), chatId = chatAgenda))
        }
        assertEquals("REVIEW", db.dao().conversation(chatAgenda)?.step)
        t += 1_000L
        var snapshotValidA = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValidA = false },
                snapshotCurrent = { snapshotValidA },
            ).process(batch(event("b2-a-confirm", "1", t), chatId = chatAgenda)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:b2-a-confirm")?.state)
        val agendaBooking = db.dao().appointments().first().single { it.clientId == "client-b2-agenda" && it.status == "CONFIRMED" }
        assertTrue(BookingStore(db).cancel(agendaBooking.id))
        t += 1_000L
        proc().process(batch(event("b2-a-valeu", "valeu", t), chatId = chatAgenda))
        assertTrue(
            "horario cancelado pelo barbeiro na agenda nao gera aviso de confirmacao nao enviada",
            settings.dismissedConfirmationWarnings.isEmpty(),
        )
    }

    @Test fun `edited or deleted confirmation during pacing cancels pending row and warns the barber`() = runBlocking {
        // Parte A: cliente edita o "1" durante a espera (mesmo timestamp, nova chave).
        goToReview()
        t += 1_000L
        val editTs = t
        var snapshotValid = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(event("b2-edit-1", "1", editTs))),
        )
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
        assertEquals("PENDING", db.dao().outboxMessage("reply:b2-edit-1")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        assertNull(proc().process(batch(event("b2-edit-replaced", "opa", editTs))))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b2-edit-1")?.state)
        assertTrue(sent().isEmpty())
        val expectedEditWarning =
            "A resposta para João Silva já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(
            listOf(DismissedConfirmationWarning(expectedEditWarning, editTs)),
            settings.dismissedConfirmationWarnings,
        )

        // Parte B: cliente apaga o "1" durante a espera (mesmo timestamp, marcador de mensagem apagada/midia).
        settings.clearDismissedConfirmationWarnings()
        val chatDel = "wa:" + "e".repeat(64)
        db.dao().saveClient(ClientEntity("client-b2-del", "Maria Souza", ""))
        bindings.observe(chatDel, "Maria Souza", t)
        assertTrue(bindings.link(chatDel, "client-b2-del"))
        assertTrue(bindings.resume(chatDel, 0))
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "2").withIndex()) {
            t += 1_000L
            proc().process(batch(event("b2-del-pre$i", body, t), chatId = chatDel))
        }
        assertEquals("REVIEW", db.dao().conversation(chatDel)?.step)

        t += 1_000L
        val delTs = t
        var snapshotValidDel = true
        assertNull(
            proc(
                pacing = ReplyPacing { snapshotValidDel = false },
                snapshotCurrent = { snapshotValidDel },
            ).process(batch(event("b2-del-1", "1", delTs), chatId = chatDel)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:b2-del-1")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        val deletedEvent = OperationalEvent(
            eventKey = "b2-del-gone",
            body = "🚫 Mensagem apagada",
            timestamp = delTs,
            own = false,
            media = true,
            mediaFromBodyOnly = true,
        )
        assertNull(proc().process(batch(deletedEvent, chatId = chatDel)))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:b2-del-1")?.state)
        val expectedDelWarning =
            "A resposta para Maria Souza já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(
            listOf(DismissedConfirmationWarning(expectedDelWarning, delTs)),
            settings.dismissedConfirmationWarnings,
        )
    }

    // ---------- Caca A, achado 1: balao apagado durante a espera nao pode prender a confirmacao do primeiro ----------

    @Test fun `caca A1 - second balloon deleted during the wait still sends the confirmation of the first`() = runBlocking {
        goToReview()
        t += 1_000L
        val firstTs = t
        val first = event("a1-m1", "1", firstTs)

        // Balao 1 ("1" = confirmar): grava o horario e a confirmacao fica PENDING (a bandeja mudou durante a espera).
        var valid = true
        assertNull(
            proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(first)),
        )
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
        assertEquals("PENDING", db.dao().outboxMessage("reply:a1-m1")?.state)

        // Balao 2 (toque duplo): repetido, nao gera 2a resposta, mas avanca a marca de leitura da conversa.
        t = firstTs + 2_000L
        val secondTs = t
        valid = true
        assertNull(
            proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(
                batch(first, event("a1-m2", "1", secondTs)),
            ),
        )
        assertEquals(secondTs, db.dao().messagingBinding(chat)?.lastProcessedAt)
        assertEquals("PENDING", db.dao().outboxMessage("reply:a1-m1")?.state)
        assertTrue(sent().isEmpty())

        // O cliente apaga o balao 2 para todos: o 1 segue intacto na notificacao e a confirmacao ainda vale.
        t = secondTs + 1_000L
        val deleted = OperationalEvent("a1-m2-gone", "🚫 Mensagem apagada", secondTs, own = false, media = true, mediaFromBodyOnly = true)
        assertEquals(SendResult.Sent, proc().process(batch(first, deleted)))
        assertEquals("SENT", db.dao().outboxMessage("reply:a1-m1")?.state)
        assertEquals(1, sent().size)
        assertTrue(sent().single(), sent().single().contains("Horário confirmado"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Nunca sai duas vezes: reler a mesma notificacao nao reenvia.
        t += 1_000L
        assertNull(proc().process(batch(first, deleted)))
        assertEquals(1, sent().size)
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
    }

    @Test fun `caca A1 - control - the first balloon deleted too still cancels the confirmation and warns`() = runBlocking {
        goToReview()
        t += 1_000L
        val firstTs = t
        val first = event("a1c-m1", "1", firstTs)
        var valid = true
        assertNull(proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(first)))
        t = firstTs + 2_000L
        val secondTs = t
        valid = true
        assertNull(
            proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(
                batch(first, event("a1c-m2", "1", secondTs)),
            ),
        )
        // Os dois baloes viram "apagada": nada da confirmacao pode sair, e a dona e avisada.
        t = secondTs + 1_000L
        val gone1 = OperationalEvent("a1c-m1-gone", "🚫 Mensagem apagada", firstTs, own = false, media = true, mediaFromBodyOnly = true)
        val gone2 = OperationalEvent("a1c-m2-gone", "🚫 Mensagem apagada", secondTs, own = false, media = true, mediaFromBodyOnly = true)
        assertNull(proc().process(batch(gone1, gone2)))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:a1c-m1")?.state)
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    // ---------- Caca A, achado 5: queda do ouvinte DENTRO da transacao nao pode queimar a mensagem do cliente ----------

    private fun eventRecorded(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            androidx.sqlite.db.SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { it.moveToFirst() }

    @Test fun `caca A5 - listener dropping inside the transaction leaves the message to be answered on reconnect`() = runBlocking {
        t += 1_000L
        val message = event("a5-m1", "oi", t)
        var enabledCalls = 0
        val racing = OperationalMessageProcessor(
            db = db,
            adapter = gated,
            enabled = {
                // 1a chamada: antes da transacao; 2a: dentro dela. O Android derruba o ouvinte neste instante.
                if (++enabledCalls == 2) settings.setListenerConnected(false)
                settings.operationalEnabled && !settings.paused && settings.listenerConnected
            },
            now = { t },
            onDispatch = { expected = it },
            settings = settings,
        )
        assertNull(racing.process(batch(message)))
        assertTrue("nada sai com o ouvinte caido", sent().isEmpty())
        assertFalse("a mensagem do cliente nao pode ser queimada em inbound_events", eventRecorded("a5-m1"))

        // O ouvinte volta, a bandeja e relida e a mesma mensagem chega de novo: agora responde.
        settings.setListenerConnected(true)
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(message)))
        assertEquals(1, sent().size)

        // Nunca sai duas vezes.
        t += 1_000L
        assertNull(proc().process(batch(message)))
        assertEquals(1, sent().size)
    }

    @Test fun `caca A5 - control - robot paused by the owner inside the transaction still burns the message`() = runBlocking {
        t += 1_000L
        val message = event("a5c-m1", "oi", t)
        var enabledCalls = 0
        val racing = OperationalMessageProcessor(
            db = db,
            adapter = gated,
            enabled = {
                if (++enabledCalls == 2) settings.paused = true
                settings.operationalEnabled && !settings.paused && settings.listenerConnected
            },
            now = { t },
            onDispatch = { expected = it },
            settings = settings,
        )
        assertNull(racing.process(batch(message)))
        assertTrue(sent().isEmpty())
        assertTrue("pausa da dona e definitiva: o que chegou pausado nao ressuscita", eventRecorded("a5c-m1"))
        settings.paused = false
        t += 2_000L
        assertNull(proc().process(batch(message)))
        assertTrue(sent().isEmpty())
    }

    @Test fun `caca A5 - listener dropping before the transaction does not burn the message either`() = runBlocking {
        t += 1_000L
        val message = event("a5b-m1", "oi", t)
        val racing = OperationalMessageProcessor(
            db = db,
            adapter = gated,
            enabled = {
                settings.setListenerConnected(false)
                false
            },
            now = { t },
            onDispatch = { expected = it },
            settings = settings,
        )
        assertNull(racing.process(batch(message)))
        assertTrue(sent().isEmpty())
        assertFalse(eventRecorded("a5b-m1"))
        settings.setListenerConnected(true)
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(message)))
        assertEquals(1, sent().size)
    }
}
