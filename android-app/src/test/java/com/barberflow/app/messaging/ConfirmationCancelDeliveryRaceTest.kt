package com.barberflow.app.messaging

import android.content.Context
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Corrida entre a checagem de estado no despachante e a transação final de `deliverIfCurrent`:
 * cancelar ou remarcar o horário nesse intervalo barra a saída da confirmação (isolada ou combinada),
 * não consome cota e, no envio combinado, preserva o aviso principal sem gastar tentativa à toa.
 */
class ConfirmationCancelDeliveryRaceTest : BarberWaitingTestBase() {
    private data class CombinedPartnerScenario(
        val label: String,
        val noticeId: String,
        val confirmId: String,
        val appointmentId: String,
        val initialAttempts: Int,
        val retryUnavailable: Boolean,
        val cancelOnUnavailable: Boolean,
    )

    private val safetyPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

    private fun hourQuotaCount(): Int = safetyPrefs.getInt("op_hour_count", 0)

    private fun chatMinuteQuotaCount(): Int =
        safetyPrefs.getInt("op_count_${NotificationParser.digest(chat)}", 0)

    private suspend fun goToReview(prefix: String = "pre") {
        // Testes de várias partes: a conversa concluída da parte anterior não pode encurtar o caminho até a revisão.
        db.dao().deleteConversation(chat)
        db.menus().delete(chat)
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1_000L
            proc().process(batch(event("$prefix$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
    }

    private suspend fun booked(): AppointmentEntity =
        db.dao().appointments().first().single { it.status == "CONFIRMED" }

    @Test(timeout = 30_000)
    fun `cancelling booking between dispatcher check and deliverIfCurrent sends nothing, keeps row CANCELLED and does not spend quota`() = runBlocking {
        goToReview()
        t += 2_000L
        val hourBefore = hourQuotaCount()
        val minuteBefore = chatMinuteQuotaCount()
        var cancelledBeforeDeliver = false
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:c1")?.state)
                assertTrue(BookingStore(db).cancel(booked().id))
                cancelledBeforeDeliver = true
                return gated.send(conversationId, body)
            }
        }

        val result = proc(adapter = racingAdapter).process(batch(event("c1", "1", t)))

        assertTrue("o cancelamento ocorreu antes de deliverIfCurrent", cancelledBeforeDeliver)
        assertTrue("deliverIfCurrent deve recusar com Unavailable: $result", result is SendResult.Unavailable)
        assertTrue("nenhuma confirmação de horário cancelado pode sair: ${sent()}", sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("tentativa barrada não consome cota global", hourBefore, hourQuotaCount())
        assertEquals("tentativa barrada não consome cota da conversa", minuteBefore, chatMinuteQuotaCount())
        assertEquals("corrida não conta como falha operacional", 0, safetyPrefs.getInt("op_failures", 0))
        assertTrue("horário cancelado de propósito não gera aviso falso", settings.dismissedConfirmationWarnings.isEmpty())

        // Reprocessar o mesmo lote depois nunca ressuscita nem envia a confirmação cancelada.
        t += 10_000L
        proc().process(batch(event("c1", "1", t - 10_000L)))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
    }

    @Test(timeout = 30_000)
    fun `rescheduling booking between dispatcher check and deliverIfCurrent sends nothing, keeps row CANCELLED and does not spend quota`() = runBlocking {
        goToReview()
        t += 2_000L
        val hourBefore = hourQuotaCount()
        val minuteBefore = chatMinuteQuotaCount()
        var rescheduledBeforeDeliver = false
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:r1")?.state)
                val slot = booked()
                val duration = slot.endsAtEpochMs - slot.startsAtEpochMs
                val newStart = slot.startsAtEpochMs + 30 * 60_000L
                assertTrue(BookingStore(db).reschedule(slot.id, newStart, newStart + duration))
                rescheduledBeforeDeliver = true
                return gated.send(conversationId, body)
            }
        }

        val result = proc(adapter = racingAdapter).process(batch(event("r1", "1", t)))

        assertTrue(rescheduledBeforeDeliver)
        assertTrue("deliverIfCurrent deve recusar com Unavailable: $result", result is SendResult.Unavailable)
        assertTrue("confirmação do horário antigo não pode sair: ${sent()}", sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:r1")?.state)
        assertEquals(hourBefore, hourQuotaCount())
        assertEquals(minuteBefore, chatMinuteQuotaCount())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `combined send with partner cancelled before deliverIfCurrent blocks stale text, preserves notice without spending attempt or quota, and next attempt sends only notice`() = runBlocking {
        goToReview()
        t += 2_000L
        val events = arrayOf(event("c1", "1", t - 1L), event("c2", "atendente", t))
        val hourBefore = hourQuotaCount()
        val minuteBefore = chatMinuteQuotaCount()
        var sendCalls = 0
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sendCalls++
                if (sendCalls == 1) {
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:c1")?.state)
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:c2")?.state)
                    assertTrue("a 1ª tentativa trazia o texto combinado", body.contains("Corte") && body.contains(confirmation))
                    assertTrue(BookingStore(db).cancel(booked().id))
                }
                return gated.send(conversationId, body)
            }
        }

        val firstResult = proc(adapter = racingAdapter).process(batch(*events))

        assertEquals(2, sendCalls)
        assertEquals("após parceiro cancelado, o despachante reenvia já só o aviso", SendResult.Sent, firstResult)
        assertEquals("sai só o aviso, sem a confirmação cancelada", listOf(confirmation), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        val noticeAfterFirst = requireNotNull(db.dao().outboxMessage("reply:c2"))
        assertEquals("SENT", noticeAfterFirst.state)
        assertEquals("o aviso principal guarda o próprio texto", confirmation, noticeAfterFirst.body)
        assertEquals("não gastou tentativa à toa na volta barrada", 1, noticeAfterFirst.attempts)
        assertEquals("cota consumida apenas no envio efetivo", hourBefore + 1, hourQuotaCount())
        assertEquals(minuteBefore + 1, chatMinuteQuotaCount())
        assertNull(findOperationalPendingRetryAt(db, batch(*events)))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Reprocessar o mesmo lote depois nunca duplica o aviso.
        val secondResult = proc(adapter = racingAdapter).process(batch(*events))
        assertNull(secondResult)
        assertEquals(2, sendCalls)
        assertEquals(listOf(confirmation), sent())
    }

    @Test(timeout = 30_000)
    fun `combined send with partner cancelled preserves notice even with retryUnavailable false, cancelOnUnavailable true, or attempts already at 2`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-direct"))
        expected = requireNotNull(bindings.get(chat))

        val scenarios = listOf(
            CombinedPartnerScenario("retryUnavailable=false", "reply:n-no-retry", "reply:a-no-retry", "apt-no-retry", 0, retryUnavailable = false, cancelOnUnavailable = false),
            CombinedPartnerScenario("cancelOnUnavailable=true", "reply:n-cancel", "reply:a-cancel", "apt-cancel", 0, retryUnavailable = false, cancelOnUnavailable = true),
            CombinedPartnerScenario("attempts=2", "reply:n-last-try", "reply:a-last-try", "apt-last-try", 2, retryUnavailable = true, cancelOnUnavailable = false),
        )

        for (scenario in scenarios) {
            t += 1_000L
            fake.sent.clear()
            db.dao().insertAppointment(
                AppointmentEntity(scenario.appointmentId, "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity(
                    scenario.confirmId,
                    chat,
                    "Horário ${scenario.appointmentId} confirmado",
                    "confirm:${scenario.appointmentId}|a:${scenario.appointmentId}",
                ),
            )
            db.dao().enqueue(
                OutboxEntity(
                    scenario.noticeId,
                    chat,
                    confirmation,
                    HumanWaiting.handoffKey(chat, t, scenario.noticeId),
                    attempts = scenario.initialAttempts,
                ),
            )
            val hourBefore = hourQuotaCount()
            var calls = 0
            val racingAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    calls++
                    if (calls == 1) assertTrue(BookingStore(db).cancel(scenario.appointmentId))
                    return gated.send(conversationId, body)
                }
            }
            val dispatcher = OutboxDispatcher(
                db = db,
                adapter = racingAdapter,
                pauseGate = { false },
                retryUnavailable = scenario.retryUnavailable,
                now = { t },
                cancelOnUnavailable = scenario.cancelOnUnavailable,
            )

            val first = dispatcher.dispatch(scenario.noticeId, listOf(scenario.confirmId))
            assertEquals("${scenario.label}: reenvia já só o aviso sem perder a linha", SendResult.Sent, first)
            assertEquals("${scenario.label}: 1ª barrada + 2ª entregue", 2, calls)
            assertEquals("${scenario.label}: texto enviado sem a confirmação", listOf(confirmation), sent())
            assertEquals("${scenario.label}: parceiro continua CANCELLED", "CANCELLED", db.dao().outboxMessage(scenario.confirmId)?.state)
            val noticeAfterFirst = requireNotNull(db.dao().outboxMessage(scenario.noticeId))
            assertEquals("SENT", noticeAfterFirst.state)
            assertEquals("${scenario.label}: aviso guarda o próprio texto", confirmation, noticeAfterFirst.body)
            assertEquals("${scenario.label}: tentativa da volta barrada não é gasta", scenario.initialAttempts + 1, noticeAfterFirst.attempts)
            assertEquals("${scenario.label}: cota consumida só uma vez", hourBefore + 1, hourQuotaCount())

            assertNull("${scenario.label}: chamada repetida não duplica", dispatcher.dispatch(scenario.noticeId, listOf(scenario.confirmId)))
            assertEquals(2, calls)
        }
    }

    @Test(timeout = 30_000)
    fun `combined send with two partners where only one is cancelled retries with the surviving partner and without the cancelled one`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-pair"))
        expected = requireNotNull(bindings.get(chat))
        db.dao().insertAppointment(AppointmentEntity("apt-1", "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("apt-2", "client", "barber", "cut", clock + 7_200_000L, clock + 9_000_000L, "CONFIRMED"))
        db.dao().enqueue(OutboxEntity("reply:p1", chat, "Horário 1 confirmado", "confirm:p1|a:apt-1"))
        db.dao().enqueue(OutboxEntity("reply:p2", chat, "Horário 2 confirmado", "confirm:p2|a:apt-2"))
        db.dao().enqueue(OutboxEntity("reply:n-pair", chat, confirmation, HumanWaiting.handoffKey(chat, t, "n-pair")))

        var calls = 0
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                calls++
                if (calls == 1) assertTrue(BookingStore(db).cancel("apt-1"))
                return gated.send(conversationId, body)
            }
        }
        val dispatcher = OutboxDispatcher(db, racingAdapter, pauseGate = { false }, retryUnavailable = true, now = { t })

        assertEquals(SendResult.Sent, dispatcher.dispatch("reply:n-pair", listOf("reply:p1", "reply:p2")))
        assertEquals(2, calls)
        assertEquals(listOf("Horário 2 confirmado\n\n$confirmation"), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:p2")?.state)
        assertEquals(1, db.dao().outboxMessage("reply:p2")?.attempts)
        assertEquals("SENT", db.dao().outboxMessage("reply:n-pair")?.state)
        assertEquals(1, db.dao().outboxMessage("reply:n-pair")?.attempts)
        assertEquals("Horário 2 confirmado\n\n$confirmation", db.dao().outboxMessage("reply:n-pair")?.body)

        assertNull(dispatcher.dispatch("reply:n-pair", listOf("reply:p1", "reply:p2")))
        assertEquals(2, calls)
    }

    @Test(timeout = 30_000)
    fun `normal booking confirmation path still sends identically and spends one quota unit`() = runBlocking {
        goToReview()
        t += 2_000L
        val hourBefore = hourQuotaCount()
        val minuteBefore = chatMinuteQuotaCount()

        val result = proc().process(batch(event("ok1", "1", t)))

        assertEquals(SendResult.Sent, result)
        assertEquals(1, sent().size)
        assertTrue("confirmação normal saiu com o serviço: ${sent().single()}", sent().single().contains("Corte"))
        assertEquals("SENT", db.dao().outboxMessage("reply:ok1")?.state)
        assertEquals(hourBefore + 1, hourQuotaCount())
        assertEquals(minuteBefore + 1, chatMinuteQuotaCount())
    }

    @Test(timeout = 30_000)
    fun `barber request in HUMAN still sends normally alone and combined when booking stays confirmed`() = runBlocking {
        // Pedido de barbeiro isolado em HUMAN continua saindo.
        clientSays("ask-only", "atendente", 0)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:ask-only")?.state)

        // Devolve ao robô e faz confirmação + pedido de barbeiro no mesmo lote sem cancelamento.
        t += 2_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = t))
        fake.sent.clear()
        goToReview()
        t += 2_000L
        val result = proc().process(batch(event("c-ok", "1", t - 1L), event("h-ok", "atendente", t)))

        assertEquals(SendResult.Sent, result)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        val confirmRow = requireNotNull(db.dao().outboxMessage("reply:c-ok"))
        val noticeRow = requireNotNull(db.dao().outboxMessage("reply:h-ok"))
        assertEquals("SENT", confirmRow.state)
        assertEquals("SENT", noticeRow.state)
        assertEquals(listOf("${confirmRow.body}\n\n$confirmation"), sent())
    }

    @Test(timeout = 30_000)
    fun `deliverIfCurrent without OutboxSend keeps previous behavior while with OutboxSend rejects cancelled row or partner before calling permitted`() = runBlocking {
        val currentBinding = requireNotNull(bindings.get(chat))
        var permittedCalls = 0
        var effectCalls = 0

        // Sem OutboxSend no contexto: nada muda.
        val withoutContext = bindings.deliverIfCurrent(
            expected = currentBinding,
            permitted = { permittedCalls++; true },
            effect = { effectCalls++; SendResult.Sent },
        )
        assertEquals(SendResult.Sent, withoutContext)
        assertEquals(1, permittedCalls)
        assertEquals(1, effectCalls)

        // Com OutboxSend apontando para linha CANCELLED: barra antes de permitted() e effect().
        db.dao().enqueue(OutboxEntity("reply:cancelled", chat, "Horário confirmado", "confirm:cancelled|a:x", state = "CANCELLED", attempts = 1))
        val cancelledMain = withContext(OutboxSend("reply:cancelled")) {
            bindings.deliverIfCurrent(
                expected = currentBinding,
                permitted = { permittedCalls++; true },
                effect = { effectCalls++; SendResult.Sent },
            )
        }
        assertTrue(cancelledMain is SendResult.Unavailable)
        assertEquals("permitted não pode ser chamado para linha CANCELLED", 1, permittedCalls)
        assertEquals(1, effectCalls)

        // Em HUMAN com OutboxSend combinando aviso UNCERTAIN e parceiro CANCELLED: barra antes de permitted() e effect().
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-h"))
        db.dao().enqueue(OutboxEntity("reply:notice", chat, confirmation, HumanWaiting.handoffKey(chat, clock, "notice"), state = "UNCERTAIN", attempts = 1))
        val cancelledPartner = withContext(OutboxSend("reply:notice", listOf("reply:cancelled"))) {
            bindings.deliverIfCurrent(
                expected = currentBinding,
                permitted = { permittedCalls++; true },
                effect = { effectCalls++; SendResult.Sent },
            )
        }
        assertTrue(cancelledPartner is SendResult.Unavailable)
        assertEquals("permitted não pode ser chamado com parceiro CANCELLED", 1, permittedCalls)
        assertEquals(1, effectCalls)

        // Com aviso e parceiro ambos UNCERTAIN em HUMAN: passa e chama permitted() e effect().
        db.dao().enqueue(OutboxEntity("reply:partner-ok", chat, "Horário confirmado", "confirm:partner-ok|a:y", state = "UNCERTAIN", attempts = 1))
        val bothClaimed = withContext(OutboxSend("reply:notice", listOf("reply:partner-ok"))) {
            bindings.deliverIfCurrent(
                expected = currentBinding,
                permitted = { permittedCalls++; true },
                effect = { effectCalls++; SendResult.Sent },
            )
        }
        assertEquals(SendResult.Sent, bothClaimed)
        assertEquals(2, permittedCalls)
        assertEquals(2, effectCalls)
        assertFalse(settings.paused)
    }

    @Test(timeout = 30_000)
    fun `cancelling first booking during send skips cancelled confirmation and sends second still valid confirmation once`() = runBlocking {
        goToReview()
        t += 5_000L
        val firstSlotStart = clock + 25 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-alfa", "client", "barber", "cut", firstSlotStart, firstSlotStart + 30 * 60_000L, "CONFIRMED"),
        )
        // Evento antigo já visto com confirmação PENDING na fila (rowid menor -> entra 1º no lote).
        db.dao().insertEvent(InboundEventEntity("ev-alfa", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-alfa", chat, "Horário Alfa confirmado", "confirm:ev-alfa|a:apt-alfa"))
        val twoConfirmBatch = batch(event("ev-alfa", "confirmar", t - 1_000L), event("ev-beta", "1", t))

        val hourBefore = hourQuotaCount()
        val minuteBefore = chatMinuteQuotaCount()
        var sendCalls = 0
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sendCalls++
                if (sendCalls == 1) {
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:ev-alfa")?.state)
                    assertEquals("PENDING", db.dao().outboxMessage("reply:ev-beta")?.state)
                    assertTrue(BookingStore(db).cancel("apt-alfa"))
                }
                return gated.send(conversationId, body)
            }
        }

        val result = proc(adapter = racingAdapter).process(twoConfirmBatch)

        assertEquals("segunda confirmação ainda válida deve sair no mesmo lote", SendResult.Sent, result)
        assertEquals(2, sendCalls)
        assertEquals("só a confirmação ainda válida deve sair: ${sent()}", 1, sent().size)
        assertTrue("confirmação do segundo horário deve sair: ${sent()}", sent().single().contains("09:30"))
        assertFalse("confirmação cancelada não pode sair: ${sent()}", sent().single().contains("Horário Alfa"))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-alfa")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:ev-beta")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertNull(findOperationalPendingRetryAt(db, twoConfirmBatch))
        assertEquals("cota gasta apenas no envio efetivo", hourBefore + 1, hourQuotaCount())
        assertEquals(minuteBefore + 1, chatMinuteQuotaCount())
        assertTrue("horário cancelado de propósito não gera aviso falso", settings.dismissedConfirmationWarnings.isEmpty())

        // Reprocessar o mesmo lote nunca envia a segunda confirmação duas vezes.
        t += 5_000L
        assertNull(proc().process(twoConfirmBatch))
        assertEquals(1, sent().size)
    }

    @Test(timeout = 30_000)
    fun `cancelling booking during send cancels trailing conversation prompt so customer gets neither false info nor stuck pending row`() = runBlocking {
        goToReview()
        t += 2_000L
        val combinedBatch = batch(event("p1", "1", t - 1L), event("p2", "obrigado", t))
        val hourBefore = hourQuotaCount()
        val minuteBefore = chatMinuteQuotaCount()
        var sendCalls = 0
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sendCalls++
                if (sendCalls == 1) {
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:p1")?.state)
                    assertEquals("PENDING", db.dao().outboxMessage("reply:p2")?.state)
                    assertTrue(BookingStore(db).cancel(booked().id))
                }
                return gated.send(conversationId, body)
            }
        }

        val result = proc(adapter = racingAdapter).process(combinedBatch)

        assertEquals(1, sendCalls)
        assertTrue("corrida devolve Unavailable: $result", result is SendResult.Unavailable)
        assertTrue("nem a confirmação cancelada nem o texto de ação concluída podem sair: ${sent()}", sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p1")?.state)
        assertEquals("linha seguinte da conversa não pode ficar presa em PENDING", "CANCELLED", db.dao().outboxMessage("reply:p2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertEquals(hourBefore, hourQuotaCount())
        assertEquals(minuteBefore, chatMinuteQuotaCount())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Próxima mensagem do cliente funciona normalmente sem ressuscitar o prompt cancelado.
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("p3", "0", t))))
        assertEquals(1, sent().size)
        assertTrue("menu principal sai normalmente: ${sent()}", sent().single().contains("1️⃣ *Agendar horário*"))
        assertFalse(sent().single().contains("concluída", ignoreCase = true))
    }

    @Test(timeout = 30_000)
    fun `quota exhaustion, owner pause, block, robot off and dismissed notification still stop batch before second confirmation`() = runBlocking {
        suspend fun prepareTwoConfirmations(prefix: String, slotOffsetHours: Long): Triple<OperationalBatch, String, String> {
            t += 2_000L
            assertTrue(bindings.resume(chat, t))
            fake.sent.clear()
            settings.clearDismissedConfirmationWarnings()
            goToReview("$prefix-pre")
            t += 5_000L
            val firstId = "apt-$prefix"
            val firstEventId = "$prefix-a"
            val secondEventId = "$prefix-b"
            val start = clock + slotOffsetHours * 60 * 60_000L
            db.dao().insertAppointment(AppointmentEntity(firstId, "client", "barber", "cut", start, start + 30 * 60_000L, "CONFIRMED"))
            db.dao().insertEvent(InboundEventEntity(firstEventId, t - 1_000L))
            db.dao().enqueue(OutboxEntity("reply:$firstEventId", chat, "Horário $prefix confirmado", "confirm:$firstEventId|a:$firstId"))
            return Triple(batch(event(firstEventId, "confirmar", t - 1_000L), event(secondEventId, "1", t)), firstId, secondEventId)
        }

        // 1) Cota da conversa estourada no despacho: para o lote inteiro e não envia a 2ª confirmação.
        run {
            val (b, _, secondEventId) = prepareTwoConfirmations("quota", 26L)
            val generation = requireNotNull(bindings.get(chat)).automationSince
            val pacing = ReplyPacing {
                repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, generation) }
            }
            val result = proc(pacing = pacing).process(b)
            assertTrue("cota estourada devolve Unavailable: $result", result is SendResult.Unavailable)
            assertTrue("nenhuma confirmação pode sair após cota estourada: ${sent()}", sent().isEmpty())
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$secondEventId")?.state)
        }

        // 2) Pausa do dono junto do cancelamento do 1º horário: 2ª confirmação não sai e avisa o dono.
        run {
            val (b, firstId, secondEventId) = prepareTwoConfirmations("pause", 28L)
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    assertTrue(BookingStore(db).cancel(firstId))
                    assertTrue(bindings.pause(chat, now = t))
                    return gated.send(conversationId, body)
                }
            }
            assertNull(proc(adapter = adapter).process(b))
            assertTrue("pausa do dono deve barrar a 2ª confirmação: ${sent()}", sent().isEmpty())
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$secondEventId")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:$secondEventId"))
        }

        // 3) Bloqueio da conversa junto do cancelamento do 1º horário: 2ª confirmação não sai.
        run {
            val (b, firstId, secondEventId) = prepareTwoConfirmations("block", 30L)
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    assertTrue(BookingStore(db).cancel(firstId))
                    assertTrue(bindings.block(chat))
                    return gated.send(conversationId, body)
                }
            }
            assertNull(proc(adapter = adapter).process(b))
            assertTrue("bloqueio deve barrar a 2ª confirmação: ${sent()}", sent().isEmpty())
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$secondEventId")?.state)
            t += 1_000L
            assertTrue(bindings.unblock(chat, t))
        }

        // 4) Robô desligado junto do cancelamento do 1º horário: 2ª confirmação não sai.
        run {
            val (b, firstId, secondEventId) = prepareTwoConfirmations("off", 32L)
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    assertTrue(BookingStore(db).cancel(firstId))
                    settings.operationalEnabled = false
                    return gated.send(conversationId, body)
                }
            }
            assertNull(proc(adapter = adapter).process(b))
            assertTrue("robô desligado deve barrar a 2ª confirmação: ${sent()}", sent().isEmpty())
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$secondEventId")?.state)
            settings.operationalEnabled = true
            settings.paused = false
        }

        // 5) Notificação dispensada junto do cancelamento do 1º horário: 2ª confirmação não sai e avisa o dono.
        run {
            val (b, firstId, secondEventId) = prepareTwoConfirmations("dismiss", 34L)
            var snapshotValid = true
            var dismissed = false
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    assertTrue(BookingStore(db).cancel(firstId))
                    snapshotValid = false
                    dismissed = true
                    return gated.send(conversationId, body)
                }
            }
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = adapter,
                enabled = { !settings.paused },
                now = { t },
                onDispatch = { expected = it },
                settings = settings,
                snapshotCurrent = { snapshotValid },
                notificationDismissed = { dismissed },
            )
            assertNull(processor.process(b))
            assertTrue("notificação dispensada deve barrar a 2ª confirmação: ${sent()}", sent().isEmpty())
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$secondEventId")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:$secondEventId"))
        }
    }

    @Test(timeout = 30_000)
    fun `cancelling booking during send returns race unavailable that never increments op_failures or triggers three-failure pause`() = runBlocking {
        goToReview()
        repeat(2) { settings.recordOperationalResult(SendResult.Failed("falha-previa-$it")) }
        assertEquals(2, safetyPrefs.getInt("op_failures", 0))
        assertFalse(settings.paused)

        t += 2_000L
        val ev = event("race-strike", "1", t)
        val singleBatch = batch(ev)
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                assertTrue(BookingStore(db).cancel(booked().id))
                return gated.send(conversationId, body)
            }
        }

        val result = requireNotNull(proc(adapter = racingAdapter).process(singleBatch))
        assertTrue("deliverIfCurrent devolve Unavailable: $result", result is SendResult.Unavailable)
        assertTrue("o motivo precisa estar em RACE_UNAVAILABLE_REASONS", MessagingSettings.isRaceUnavailable(result))

        val retry = finalizeOperationalAttempt(
            result = result,
            work = QueuedOperationalWork(singleBatch, "key-race-strike", attempt = 0),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, singleBatch) },
        )
        assertNull(retry)
        assertEquals("cancelar horário não soma para a 3ª falha", 2, safetyPrefs.getInt("op_failures", 0))
        assertFalse("cancelar horário não pode disparar pausa automática por 3 falhas", settings.paused)

        repeat(3) { settings.recordOperationalResult(result) }
        assertEquals(2, safetyPrefs.getInt("op_failures", 0))
        assertFalse(settings.paused)
    }

    @Test(timeout = 30_000)
    fun `partner cancelled on last service attempt MAX_RETRIES still delivers notice instead of leaving it pending forever`() = runBlocking {
        goToReview()
        t += 2_000L
        val combinedBatch = batch(event("last-c1", "1", t - 1L), event("last-c2", "atendente", t))
        var phase = 0
        var lastAttemptCalls = 0
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult = when (phase) {
                0, 1 -> SendResult.Unavailable("Notificação indisponível")
                else -> {
                    lastAttemptCalls++
                    if (lastAttemptCalls == 1) {
                        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:last-c1")?.state)
                        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:last-c2")?.state)
                        assertTrue(BookingStore(db).cancel(booked().id))
                    }
                    gated.send(conversationId, body)
                }
            }
        }

        // Tentativa 0 (work.attempt = 0): Unavailable normal -> attempts = 1, backoff 1 s.
        val r0 = proc(adapter = adapter).process(combinedBatch)
        assertTrue(r0 is SendResult.Unavailable)
        assertEquals(1, db.dao().outboxMessage("reply:last-c2")?.attempts)
        val d0 = finalizeOperationalAttempt(
            result = r0,
            work = QueuedOperationalWork(combinedBatch, "key-last", attempt = 0),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, combinedBatch) },
        )
        assertEquals(RetryDirective(t + 1_000L), d0)

        // Tentativa 1 (work.attempt = 1): segundo Unavailable normal -> attempts = 2, backoff 5 s.
        t += 1_000L
        phase = 1
        val r1 = proc(adapter = adapter).process(combinedBatch)
        assertTrue(r1 is SendResult.Unavailable)
        assertEquals(2, db.dao().outboxMessage("reply:last-c2")?.attempts)
        val d1 = finalizeOperationalAttempt(
            result = r1,
            work = QueuedOperationalWork(combinedBatch, "key-last", attempt = 1),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, combinedBatch) },
        )
        assertEquals(RetryDirective(t + 5_000L), d1)

        // Tentativa 2 (work.attempt == MAX_RETRIES): dono cancela o horário durante o envio -> aviso sai na hora.
        t += 5_000L
        phase = 2
        val r2 = proc(adapter = adapter).process(combinedBatch)
        val d2 = finalizeOperationalAttempt(
            result = r2,
            work = QueuedOperationalWork(combinedBatch, "key-last", attempt = OperationalEventDispatcher.MAX_RETRIES),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { findOperationalPendingRetryAt(db, combinedBatch) },
        )

        assertNull(d2)
        assertEquals(SendResult.Sent, r2)
        assertEquals(2, lastAttemptCalls)
        assertEquals("o aviso tem de sair mesmo caindo em MAX_RETRIES", listOf(confirmation), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:last-c1")?.state)
        val notice = requireNotNull(db.dao().outboxMessage("reply:last-c2"))
        assertEquals("SENT", notice.state)
        assertEquals(3, notice.attempts)
        assertEquals(confirmation, notice.body)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertEquals(0, safetyPrefs.getInt("op_failures", 0))
    }

    @Test(timeout = 30_000)
    fun `partnerDropped retries at most once per dropped partner and stops cleanly without infinite loop when notice itself is unavailable`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-loop"))
        expected = requireNotNull(bindings.get(chat))

        // Parte A: 2 parceiros cancelados um por volta -> 3 chamadas no total (1 por parceiro derrubado + envio final do aviso).
        db.dao().insertAppointment(AppointmentEntity("apt-k1", "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("apt-k2", "client", "barber", "cut", clock + 7_200_000L, clock + 9_000_000L, "CONFIRMED"))
        db.dao().enqueue(OutboxEntity("reply:k1", chat, "Horário K1 confirmado", "confirm:k1|a:apt-k1"))
        db.dao().enqueue(OutboxEntity("reply:k2", chat, "Horário K2 confirmado", "confirm:k2|a:apt-k2"))
        db.dao().enqueue(OutboxEntity("reply:n-casc", chat, confirmation, HumanWaiting.handoffKey(chat, t, "n-casc")))

        var cascadeCalls = 0
        val cascadeAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                cascadeCalls++
                when (cascadeCalls) {
                    1 -> assertTrue(BookingStore(db).cancel("apt-k1"))
                    2 -> assertTrue(BookingStore(db).cancel("apt-k2"))
                }
                return gated.send(conversationId, body)
            }
        }
        val cascadeResult = OutboxDispatcher(db, cascadeAdapter, pauseGate = { false }, retryUnavailable = true, now = { t })
            .dispatch("reply:n-casc", listOf("reply:k1", "reply:k2"))

        assertEquals(SendResult.Sent, cascadeResult)
        assertEquals(3, cascadeCalls)
        assertEquals(listOf(confirmation), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:k1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:k2")?.state)
        val noticeCascade = requireNotNull(db.dao().outboxMessage("reply:n-casc"))
        assertEquals("SENT", noticeCascade.state)
        assertEquals(1, noticeCascade.attempts)
        assertEquals(confirmation, noticeCascade.body)

        // Parte B: após derrubar o único parceiro, se o próprio aviso continuar indisponível na 3ª tentativa, encerra em FAILED sem laço.
        t += 1_000L
        fake.sent.clear()
        db.dao().insertAppointment(AppointmentEntity("apt-k3", "client", "barber", "cut", clock + 10_800_000L, clock + 12_600_000L, "CONFIRMED"))
        db.dao().enqueue(OutboxEntity("reply:k3", chat, "Horário K3 confirmado", "confirm:k3|a:apt-k3", attempts = 2))
        db.dao().enqueue(OutboxEntity("reply:n-unavail", chat, confirmation, HumanWaiting.handoffKey(chat, t, "n-unavail"), attempts = 2))

        var unavailCalls = 0
        val unavailAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                unavailCalls++
                if (unavailCalls == 1) {
                    assertTrue(BookingStore(db).cancel("apt-k3"))
                    return gated.send(conversationId, body)
                }
                return SendResult.Unavailable("Sem ação de resposta compatível")
            }
        }
        val unavailResult = OutboxDispatcher(db, unavailAdapter, pauseGate = { false }, retryUnavailable = true, now = { t })
            .dispatch("reply:n-unavail", listOf("reply:k3"))

        assertEquals(SendResult.Unavailable("Sem ação de resposta compatível"), unavailResult)
        assertEquals("sem laço infinito: apenas 1 volta para o parceiro cancelado + 1 tentativa do aviso", 2, unavailCalls)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:k3")?.state)
        val noticeFailed = requireNotNull(db.dao().outboxMessage("reply:n-unavail"))
        assertEquals("FAILED", noticeFailed.state)
        assertEquals(3, noticeFailed.attempts)
        assertEquals(confirmation, noticeFailed.body)
    }

    @Test(timeout = 30_000)
    fun `pausing robot or owner taking over chat during second confirmation in two-pass batch cancels leftover and warns owner`() = runBlocking {
        // Parte A: pausa global do robô durante o envio da 2ª confirmação (já reivindicada como UNCERTAIN).
        goToReview("p2a")
        t += 5_000L
        val firstStartA = clock + 25 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-p2a", "client", "barber", "cut", firstStartA, firstStartA + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity("ev-p2a-1", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-p2a-1", chat, "Horário Alfa confirmado", "confirm:ev-p2a-1|a:apt-p2a"))
        val batchA = batch(event("ev-p2a-1", "confirmar", t - 1_000L), event("ev-p2a-2", "1", t))

        var callsA = 0
        val adapterA = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                callsA++
                if (callsA == 2) {
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:ev-p2a-2")?.state)
                    settings.paused = true
                }
                return gated.send(conversationId, body)
            }
        }
        val resultA = proc(adapter = adapterA).process(batchA)
        assertTrue("2ª volta bloqueada por pausa devolve Unavailable: $resultA", resultA is SendResult.Unavailable)
        assertEquals(2, callsA)
        assertEquals("só a 1ª confirmação saiu: ${sent()}", 1, sent().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:ev-p2a-1")?.state)
        assertEquals("2ª confirmação não pode ficar PENDING", "CANCELLED", db.dao().outboxMessage("reply:ev-p2a-2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertNull(findOperationalPendingRetryAt(db, batchA))
        assertTrue("dono precisa ser avisado da confirmação não enviada", settings.isConfirmationWarningRecorded("reply:ev-p2a-2"))
        assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("já foi gravada na agenda, mas não foi enviada") })
        assertEquals(0, safetyPrefs.getInt("op_failures", 0))

        // Parte B: dono assume a conversa (bindings.pause) durante o envio da 2ª confirmação (já em UNCERTAIN).
        settings.paused = false
        t += 2_000L
        assertTrue(bindings.resume(chat, t))
        fake.sent.clear()
        settings.clearDismissedConfirmationWarnings()
        goToReview("p2b")
        t += 5_000L
        val firstStartB = clock + 28 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-p2b", "client", "barber", "cut", firstStartB, firstStartB + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity("ev-p2b-1", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-p2b-1", chat, "Horário Gama confirmado", "confirm:ev-p2b-1|a:apt-p2b"))
        val batchB = batch(event("ev-p2b-1", "confirmar", t - 1_000L), event("ev-p2b-2", "1", t))

        var callsB = 0
        val adapterB = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                callsB++
                if (callsB == 2) {
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:ev-p2b-2")?.state)
                    assertTrue(bindings.pause(chat, now = t))
                }
                return gated.send(conversationId, body)
            }
        }
        val resultB = proc(adapter = adapterB).process(batchB)
        assertTrue("2ª volta bloqueada por pausa da conversa devolve Unavailable: $resultB", resultB is SendResult.Unavailable)
        assertEquals(2, callsB)
        assertEquals("só a 1ª confirmação saiu: ${sent()}", 1, sent().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:ev-p2b-1")?.state)
        assertEquals("2ª confirmação não pode ficar PENDING após pausa da conversa", "CANCELLED", db.dao().outboxMessage("reply:ev-p2b-2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertNull(findOperationalPendingRetryAt(db, batchB))
        assertTrue("dono precisa ser avisado da confirmação não enviada", settings.isConfirmationWarningRecorded("reply:ev-p2b-2"))
        assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("já foi gravada na agenda, mas não foi enviada") })
    }

    @Test(timeout = 30_000)
    fun `pausing robot between dispatch gate and claim of second confirmation cancels leftover and warns owner`() = runBlocking {
        goToReview("gate2")
        t += 5_000L
        val firstStart = clock + 25 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-gate2", "client", "barber", "cut", firstStart, firstStart + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity("ev-gate2-1", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-gate2-1", chat, "Horário Delta confirmado", "confirm:ev-gate2-1|a:apt-gate2"))
        val twoConfirmBatch = batch(event("ev-gate2-1", "confirmar", t - 1_000L), event("ev-gate2-2", "1", t))

        var firstSent = false
        var pausedAfterGate = false
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                val res = gated.send(conversationId, body)
                if (res == SendResult.Sent) firstSent = true
                return res
            }
        }
        val snapshot: suspend () -> Boolean = {
            if (firstSent && !pausedAfterGate) {
                // Simula o dono pausando logo após o portão aprovar a 2ª volta e antes de OutboxDispatcher reivindicar.
                pausedAfterGate = true
                settings.paused = true
            }
            true
        }

        val result = proc(adapter = adapter, snapshotCurrent = snapshot).process(twoConfirmBatch)

        assertTrue(pausedAfterGate)
        assertEquals(SendResult.Sent, result)
        assertEquals("só a 1ª confirmação saiu: ${sent()}", 1, sent().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:ev-gate2-1")?.state)
        assertEquals("2ª confirmação não pode ficar PENDING", "CANCELLED", db.dao().outboxMessage("reply:ev-gate2-2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertTrue("dono precisa ser avisado da confirmação não enviada", settings.isConfirmationWarningRecorded("reply:ev-gate2-2"))
        assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("já foi gravada na agenda, mas não foi enviada") })
    }

    private fun procWithLicense(
        licenseValid: () -> Boolean,
        adapter: MessagingAdapter = gated,
        pacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
    ) = OperationalMessageProcessor(
        db = db,
        adapter = adapter,
        enabled = { !settings.paused && settings.operationalEnabled && settings.listenerConnected && licenseValid() },
        now = { t },
        onDispatch = { expected = it },
        settings = settings,
        replyPacing = pacing,
        snapshotCurrent = snapshotCurrent,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
    )

    @Test(timeout = 30_000)
    fun `license expiring during replyPacing or second confirmation cancels leftover and warns owner while listener drop still defers`() = runBlocking {
        // Parte A: licença vence durante o ReplyPacing antes do envio -> encerra confirmação e avisa o dono.
        goToReview("a2a")
        t += 2_000L
        var licensedA = true
        val resultA = procWithLicense(
            licenseValid = { licensedA },
            pacing = ReplyPacing { licensedA = false },
        ).process(batch(event("a2a-c", "1", t)))
        assertNull(resultA)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:a2a-c")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:a2a-c"))
        assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("já foi gravada na agenda, mas não foi enviada") })

        // Parte B: lote com 2 confirmações e licença vence durante o envio da 2ª (já em UNCERTAIN).
        db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
        fake.sent.clear()
        settings.clearDismissedConfirmationWarnings()
        t += 61_000L // outro minuto: o limite é de 12 respostas por minuto na conversa
        goToReview("a2b")
        t += 5_000L
        val firstStartB = clock + 26 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-a2b", "client", "barber", "cut", firstStartB, firstStartB + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity("ev-a2b-1", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-a2b-1", chat, "Horário Alfa confirmado", "confirm:ev-a2b-1|a:apt-a2b"))
        val batchB = batch(event("ev-a2b-1", "confirmar", t - 1_000L), event("ev-a2b-2", "1", t))

        var licensedB = true
        var callsB = 0
        val adapterB = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                callsB++
                if (callsB == 2) {
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:ev-a2b-2")?.state)
                    licensedB = false
                }
                return deliverOperationalReply(
                    bindings = bindings,
                    settings = settings,
                    expected = expected,
                    conversationId = conversationId,
                    now = { t },
                    extraPermitted = { licensedB },
                    effect = {
                        fake.sent += conversationId to body
                        SendResult.Sent
                    },
                )
            }
        }
        val resultB = procWithLicense(licenseValid = { licensedB }, adapter = adapterB).process(batchB)
        assertTrue(resultB is SendResult.Unavailable)
        assertEquals(2, callsB)
        assertEquals(1, sent().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:ev-a2b-1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-a2b-2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-a2b-2"))

        // Parte C (controle): queda temporária do ouvinte (listenerConnected = false) mantém PENDING para sair na reconexão.
        db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
        fake.sent.clear()
        settings.clearDismissedConfirmationWarnings()
        t += 61_000L // outro minuto: o limite é de 12 respostas por minuto na conversa
        goToReview("a2c")
        t += 2_000L
        val resultC = procWithLicense(
            licenseValid = { true },
            pacing = ReplyPacing { settings.setListenerConnected(false) },
        ).process(batch(event("a2c-c", "1", t)))
        assertNull(resultC)
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:a2c-c")?.state)
        assertTrue("queda do ouvinte não gera aviso prematuro", settings.dismissedConfirmationWarnings.isEmpty())
        settings.setListenerConnected(true)
    }

    @Test(timeout = 30_000)
    fun `first confirmation ending in SendResult Failed or UNCERTAIN in two-confirmation batch cancels second confirmation and warns owner`() = runBlocking {
        // Parte A: 1ª confirmação termina em SendResult.Failed -> 2ª vira CANCELLED e dono é avisado pelas duas.
        goToReview("a3a")
        t += 5_000L
        val firstStartA = clock + 25 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-a3a", "client", "barber", "cut", firstStartA, firstStartA + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity("ev-a3a-1", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-a3a-1", chat, "Horário Ômega confirmado", "confirm:ev-a3a-1|a:apt-a3a"))
        val batchA = batch(event("ev-a3a-1", "confirmar", t - 1_000L), event("ev-a3a-2", "1", t))

        var callsA = 0
        val failAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                callsA++
                return SendResult.Failed("falha no envio")
            }
        }
        val resultA = proc(adapter = failAdapter).process(batchA)
        assertTrue(resultA is SendResult.Failed)
        assertEquals(1, callsA)
        assertEquals("FAILED", db.dao().outboxMessage("reply:ev-a3a-1")?.state)
        assertEquals("2ª confirmação não pode ficar PENDING", "CANCELLED", db.dao().outboxMessage("reply:ev-a3a-2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertNull(findOperationalPendingRetryAt(db, batchA))
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-a3a-1"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-a3a-2"))
        assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("já foi gravada na agenda, mas não foi enviada") })

        // Parte B: 1ª confirmação lança exceção em voo -> fica UNCERTAIN (resultado incerto continua incerto),
        // e a 2ª confirmação nunca enviada vira CANCELLED com aviso ao dono.
        db.openHelper.writableDatabase.execSQL("DELETE FROM appointments")
        fake.sent.clear()
        settings.clearDismissedConfirmationWarnings()
        t += 61_000L // outro minuto: o limite é de 12 respostas por minuto na conversa
        goToReview("a3b")
        t += 5_000L
        val firstStartB = clock + 28 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-a3b", "client", "barber", "cut", firstStartB, firstStartB + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity("ev-a3b-1", t - 1_000L))
        db.dao().enqueue(OutboxEntity("reply:ev-a3b-1", chat, "Horário Sigma confirmado", "confirm:ev-a3b-1|a:apt-a3b"))
        val batchB = batch(event("ev-a3b-1", "confirmar", t - 1_000L), event("ev-a3b-2", "1", t))

        var callsB = 0
        val throwingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                callsB++
                throw IllegalStateException("falha durante envio")
            }
        }
        val resultB = proc(adapter = throwingAdapter).process(batchB)
        assertTrue(resultB is SendResult.Failed)
        assertEquals(1, callsB)
        assertEquals("resultado incerto continua incerto", "UNCERTAIN", db.dao().outboxMessage("reply:ev-a3b-1")?.state)
        assertEquals("2ª confirmação nunca enviada é encerrada", "CANCELLED", db.dao().outboxMessage("reply:ev-a3b-2")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertFalse("1ª confirmação UNCERTAIN não entra no aviso de não enviada", settings.isConfirmationWarningRecorded("reply:ev-a3b-1"))
        assertTrue("2ª confirmação cancelada avisa o dono", settings.isConfirmationWarningRecorded("reply:ev-a3b-2"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }
}
