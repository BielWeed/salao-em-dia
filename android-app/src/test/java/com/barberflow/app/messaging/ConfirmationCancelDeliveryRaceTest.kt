package com.barberflow.app.messaging

import android.content.Context
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private suspend fun goToReview() {
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1_000L
            proc().process(batch(event("pre$i", body, t)))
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

        assertEquals(1, sendCalls)
        assertTrue("1ª tentativa barrada com Unavailable: $firstResult", firstResult is SendResult.Unavailable)
        assertTrue("nada saiu com a confirmação cancelada: ${sent()}", sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        val noticeAfterFirst = requireNotNull(db.dao().outboxMessage("reply:c2"))
        assertEquals("o aviso principal volta para PENDING", "PENDING", noticeAfterFirst.state)
        assertEquals("o aviso principal volta com o próprio texto", confirmation, noticeAfterFirst.body)
        assertEquals("não gastou tentativa à toa", 0, noticeAfterFirst.attempts)
        assertEquals("tentativa barrada não consome cota global", hourBefore, hourQuotaCount())
        assertEquals("tentativa barrada não consome cota da conversa", minuteBefore, chatMinuteQuotaCount())
        assertNotNull("o serviço consegue agendar a próxima tentativa", findOperationalPendingRetryAt(db, batch(*events)))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

        // Próxima tentativa: monta sem o parceiro cancelado e envia só o aviso.
        val secondResult = proc(adapter = racingAdapter).process(batch(*events))

        assertEquals(2, sendCalls)
        assertEquals(SendResult.Sent, secondResult)
        assertEquals("sai só o aviso, sem a confirmação cancelada", listOf(confirmation), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        val noticeAfterSecond = requireNotNull(db.dao().outboxMessage("reply:c2"))
        assertEquals("SENT", noticeAfterSecond.state)
        assertEquals(confirmation, noticeAfterSecond.body)
        assertEquals(1, noticeAfterSecond.attempts)
        assertEquals("cota consumida apenas no envio efetivo", hourBefore + 1, hourQuotaCount())
        assertEquals(minuteBefore + 1, chatMinuteQuotaCount())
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
            assertTrue("${scenario.label}: 1ª tentativa barrada: $first", first is SendResult.Unavailable)
            assertTrue("${scenario.label}: nada saiu na 1ª tentativa", sent().isEmpty())
            assertEquals("${scenario.label}: parceiro continua CANCELLED", "CANCELLED", db.dao().outboxMessage(scenario.confirmId)?.state)
            val noticeAfterFirst = requireNotNull(db.dao().outboxMessage(scenario.noticeId))
            assertEquals("${scenario.label}: aviso não pode se perder", "PENDING", noticeAfterFirst.state)
            assertEquals("${scenario.label}: aviso volta com o próprio texto", confirmation, noticeAfterFirst.body)
            assertEquals("${scenario.label}: tentativa não é gasta à toa", scenario.initialAttempts, noticeAfterFirst.attempts)
            assertEquals("${scenario.label}: tentativa barrada não consome cota", hourBefore, hourQuotaCount())

            val second = dispatcher.dispatch(scenario.noticeId, listOf(scenario.confirmId))
            assertEquals("${scenario.label}: próxima tentativa envia só o aviso", SendResult.Sent, second)
            assertEquals("${scenario.label}: texto enviado sem a confirmação", listOf(confirmation), sent())
            assertEquals("SENT", db.dao().outboxMessage(scenario.noticeId)?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage(scenario.confirmId)?.state)
            assertEquals(hourBefore + 1, hourQuotaCount())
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

        assertTrue(dispatcher.dispatch("reply:n-pair", listOf("reply:p1", "reply:p2")) is SendResult.Unavailable)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:p2")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p2")?.attempts)
        assertEquals("PENDING", db.dao().outboxMessage("reply:n-pair")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:n-pair")?.attempts)
        assertEquals(confirmation, db.dao().outboxMessage("reply:n-pair")?.body)

        assertEquals(SendResult.Sent, dispatcher.dispatch("reply:n-pair", listOf("reply:p1", "reply:p2")))
        assertEquals(listOf("Horário 2 confirmado\n\n$confirmation"), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:p2")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:n-pair")?.state)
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
}
