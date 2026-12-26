package com.barberflow.app.messaging

import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoteDDefectsTest : BarberWaitingTestBase() {
    private suspend fun goToReview(prefix: String = "pre") {
        db.dao().deleteConversation(chat)
        db.menus().delete(chat)
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1_000L
            proc().process(batch(event("$prefix$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
    }

    @Test fun `confirmation stuck in HUMAN with no pending notice is cancelled and warned once`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-h"))
        db.dao().insertAppointment(AppointmentEntity("apt-h1", "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"))
        db.dao().insertEvent(InboundEventEntity("h-c1", clock))
        db.dao().enqueue(OutboxEntity("reply:h-c1", chat, "Horário confirmado", "confirm:h-c1|a:apt-h1"))
        db.dao().saveMessagingBinding(requireNotNull(bindings.get(chat)).copy(lastProcessedAt = clock))

        // Sem notice pendente e sem evento elegível novo (replay de h-c1).
        val replay = batch(event("h-c1", "1", clock))
        assertNull(proc().process(replay))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:h-c1")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:h-c1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Repetir o mesmo lote não duplica o aviso nem envia nada.
        t += 1_000L
        assertNull(proc().process(replay))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test fun `uncombinable confirmation over 4000 chars in HUMAN replay path sends only notice, cancels confirmation and records warning id`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-h2"))
        db.dao().insertAppointment(AppointmentEntity("apt-h2", "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"))
        db.dao().insertEvent(InboundEventEntity("h-big", clock))
        db.dao().insertEvent(InboundEventEntity("h-notice", clock + 1L))
        val bigBody = "C".repeat(3950)
        db.dao().enqueue(OutboxEntity("reply:h-big", chat, bigBody, "confirm:h-big|a:apt-h2"))
        db.dao().enqueue(OutboxEntity("reply:h-notice", chat, confirmation, HumanWaiting.handoffKey(chat, clock + 1L, "h-notice")))
        db.dao().saveMessagingBinding(requireNotNull(bindings.get(chat)).copy(lastProcessedAt = clock + 1L))

        // Avança o relógio do teste até o timestamp de h-notice (não pode ficar 1 ms no futuro).
        t = clock + 1L
        val replay = batch(event("h-big", "1", clock), event("h-notice", "atendente", clock + 1L))
        assertEquals(SendResult.Sent, proc().process(replay))
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:h-notice")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:h-big")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:h-big"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test fun `recordDismissedConfirmationIfNeeded cancels pending row so later batch neither resends nor warns twice`() = runBlocking {
        goToReview("dism")
        t += 2_000L
        var valid = true
        val dismissedProc = OperationalMessageProcessor(
            db = db,
            adapter = gated,
            enabled = { !settings.paused },
            now = { t },
            onDispatch = { expected = it },
            settings = settings,
            replyPacing = ReplyPacing { valid = false },
            snapshotCurrent = { valid },
            notificationDismissed = { true },
        )
        val confirmBatch = batch(event("dism-c1", "1", t))
        assertNull(dismissedProc.process(confirmBatch))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:dism-c1")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:dism-c1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Mesmo se a notificação voltar depois e o aviso for limpo, não há reenvio tardio nem aviso duplicado.
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        t += 5_000L
        assertNull(proc().process(confirmBatch))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:dism-c1")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test fun `cancelExpiredPendingConfirmations records warned outbox ids`() = runBlocking {
        val oldAt = clock - OperationalEventAge.ARRIVAL_LIMIT_MS - 60_000L
        db.dao().insertAppointment(AppointmentEntity("apt-exp1", "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"))
        db.dao().enqueue(OutboxEntity("reply:exp-only", chat, "Horário expirado", "confirm:exp-only|a:apt-exp1"))

        assertNull(proc().process(batch(event("exp-only", "1", oldAt))))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:exp-only")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:exp-only"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test fun `expired and dropped confirmations in the same transaction both record their warned outbox ids`() = runBlocking {
        val oldAt = clock - OperationalEventAge.ARRIVAL_LIMIT_MS - 60_000L
        db.dao().insertAppointment(AppointmentEntity("apt-exp2", "client", "barber", "cut", clock + 3_600_000L, clock + 5_400_000L, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("apt-drop2", "client", "barber", "cut", clock + 7_200_000L, clock + 9_000_000L, "CONFIRMED"))
        db.dao().enqueue(OutboxEntity("reply:exp-mix", chat, "Confirmação expirada", "confirm:exp-mix|a:apt-exp2"))
        db.dao().enqueue(OutboxEntity("reply:drop-mix", chat, "Confirmação descartada", "confirm:drop-mix|a:apt-drop2"))

        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("exp-mix", "1", oldAt), event("fresh-mix", "oi", t))))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:exp-mix")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:drop-mix")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:exp-mix"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:drop-mix"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Depois de limpar, reprocessar um lote sem as antigas não reabre aviso.
        assertEquals(1, settings.clearDismissedConfirmationWarnings())
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("after-mix", "0", t))))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test fun `isRobotEcho normalizes NBSP and narrow NBSP without pausing chat`() = runBlocking {
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("echo-hi", "oi", t))))
        val robotText = sent().single()
        val withNbsp = "\u00A0" + robotText.replace(" ", "\u00A0") + "\u202F"

        t += 1_000L
        proc().process(batch(event("echo-nbsp", withNbsp, t, own = true)))
        assertFalse("eco com NBSP/NNBSP não pode pausar a conversa", bindings.get(chat)?.paused == true)

        // Controle: fala real do dono ainda pausa.
        t += 1_000L
        proc().process(batch(event("real-own", "Oi, já te atendo", t, own = true)))
        assertTrue(bindings.get(chat)?.paused == true)
    }

    @Test fun `safeTake avoids splitting surrogate pairs in provisionalName and ConversationBindings observe`() = runBlocking {
        val chat40 = "wa:" + "4".repeat(64)
        val label40 = "a".repeat(39) + "😎"
        val res = proc().process(OperationalBatch(chat40, OperationalIdentitySource.SHORTCUT, label40, listOf(event("p40", "oi", t))))
        assertEquals(SendResult.Sent, res)
        val binding40 = requireNotNull(bindings.get(chat40))
        val client40 = requireNotNull(db.dao().client(requireNotNull(binding40.clientId)))
        assertEquals("a".repeat(39), client40.name)
        assertFalse(client40.name.last().isHighSurrogate())

        val chat120 = "wa:" + "2".repeat(64)
        val label120 = "b".repeat(119) + "😎"
        bindings.observe(chat120, label120, t)
        val binding120 = requireNotNull(bindings.get(chat120))
        assertEquals("b".repeat(119), binding120.displayLabel)
        assertFalse(binding120.displayLabel.last().isHighSurrogate())
    }
}
