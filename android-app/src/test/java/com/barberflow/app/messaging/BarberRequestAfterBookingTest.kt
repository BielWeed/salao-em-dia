package com.barberflow.app.messaging

import android.app.Notification
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.MenuSnapshot
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ConversationSessionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O cliente confirma o horario e pede o barbeiro logo em seguida (mesmo lote, ou o lote seguinte). O horario ja esta gravado
 * na agenda: o cliente TEM de saber, e o aviso "Ja avisei o barbeiro" tambem. Numa notificacao real o WhatsApp troca ou fecha a
 * notificacao logo apos a PRIMEIRA resposta, entao duas respostas em seguida perdem a segunda: tem de sair UMA mensagem so,
 * com a confirmacao e o aviso. O adaptador destes testes reproduz isso: depois do primeiro envio a notificacao deixa de ser a
 * atual (o adaptador falso das outras suites nunca muda a notificacao e por isso nao enxerga esse defeito).
 */
class BarberRequestAfterBookingTest : BarberWaitingTestBase() {
    /** Falso ate o primeiro envio: depois dele a notificacao do lote ja nao e a atual. */
    private var notificationCurrent = true

    private val realistic = object : MessagingAdapter {
        override suspend fun send(conversationId: String, body: String): SendResult = deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = conversationId,
            now = { t },
            extraPermitted = { true },
            effect = {
                fake.sent += conversationId to body
                notificationCurrent = false
                SendResult.Sent
            },
        )
    }

    /** Uma notificacao NOVA chega: ela e a atual ate o primeiro envio. */
    private suspend fun deliver(vararg events: OperationalEvent, pacing: ReplyPacing = ReplyPacing.None) {
        notificationCurrent = true
        proc(adapter = realistic, pacing = pacing, snapshotCurrent = { notificationCurrent }).process(batch(*events))
    }

    /** Leva a conversa ate a tela de revisao ("1" confirma), um segundo entre cada mensagem. */
    private suspend fun goToReview() {
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1000
            proc().process(batch(event("pre$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
    }

    private suspend fun booked(): AppointmentEntity = db.dao().appointments().first().single { it.status == "CONFIRMED" }

    /** O texto da confirmacao do horario, como o robo o redigiu. */
    private suspend fun confirmationText(): String = requireNotNull(db.dao().outboxMessage("reply:c1")).body

    private suspend fun assertOneMessageWithBoth() {
        val row = requireNotNull(db.dao().outboxMessage("reply:c1"))
        assertEquals("confirm:c1|a:${booked().id}", row.deduplicationKey)
        assertTrue("a confirmacao do horario diz o servico, nao e o aviso do barbeiro", row.body != confirmation && row.body.contains("Corte"))
        assertEquals("UMA mensagem so, com a confirmacao e o aviso", listOf(row.body + "\n\n" + confirmation), sent())
        assertEquals("SENT", row.state)
        val handoff = requireNotNull(db.dao().outboxMessage("reply:c2"))
        assertEquals("o aviso conta como enviado: abre a espera", "SENT", handoff.state)
        assertTrue(handoff.deduplicationKey.startsWith("handoff:"))
    }

    @Test fun `confirming the booking and asking for the barber in the same batch sends ONE message with both even if the notification changes after the first send`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        assertTrue(confirmationText().isNotBlank())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull("o dono continua sabendo que o cliente pediu o barbeiro", posted())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test fun `the combined send opens the wait window, no reminder after 1 minute and one after 10`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        val sentAt = t
        clientSays("m1", "alo?", atMinutes = (sentAt - clock) / 60_000L + 1)
        assertEquals("1 min depois nao ha lembrete", 1, sent().size)
        clientSays("m2", "alo??", atMinutes = (sentAt - clock) / 60_000L + 11)
        assertEquals("10 min depois sai o lembrete", listOf(reminder), sent().drop(1))
    }

    @Test fun `a confirmation that was deferred goes out in ONE message with the notice when the client asks for the barber in the next batch`() = runBlocking {
        goToReview()
        t += 2000
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("c1", "1", t)))
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)
        // A notificacao nova traz o "1" de antes e o pedido do barbeiro.
        t += 2000
        deliver(event("c1", "1", t - 2000), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        val sentAt = t
        clientSays("m1", "alo?", atMinutes = (sentAt - clock) / 60_000L + 1)
        assertEquals("sem lembrete 1 min depois", 1, sent().size)
    }

    @Test fun `the echo of the combined text is the robot's own and does not pause the conversation`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        val combined = sent().single()
        t += 1000
        proc().process(batch(event("echo", combined, t, own = true)))
        assertFalse("o eco do proprio robo nao e o dono falando", bindings.get(chat)?.paused == true)
        assertFalse(db.dao().conversation(chat)?.paused == true)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        // Controle: uma fala do dono de verdade, no mesmo ponto, PAUSA (o teste enxerga a diferenca).
        t += 1000
        proc().process(batch(event("human", "Oi, ja te respondo", t, own = true)))
        assertTrue(bindings.get(chat)?.paused == true || db.dao().conversation(chat)?.paused == true)
    }

    @Test fun `the echo with the markers WhatsApp strips still matches the combined text`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        val withMarkdown = "*" + sent().single().replace("Corte", "_Corte_") + "*"
        t += 1000
        proc().process(batch(event("echo", withMarkdown, t, own = true)))
        assertFalse(bindings.get(chat)?.paused == true)
    }

    @Test fun `bubbles that follow the request in the same batch add neither a reminder nor a second message`() = runBlocking {
        goToReview()
        t += 3000
        deliver(event("c1", "1", t - 2), event("c2", "atendente", t - 1), event("c3", "alo?", t))
        assertOneMessageWithBoth()
        assertNull(db.dao().outboxMessage("reply:c3"))
    }

    @Test fun `the owner's pause while the reply waits for pacing silences both the confirmation and the notice`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t), pacing = ReplyPacing { bindings.pause(chat) })
        assertTrue(sent().isEmpty())
        assertEquals("CONFIRMED", booked().status)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertTrue(db.dao().outboxMessage("reply:c1")?.state != "SENT")
        assertTrue(db.dao().outboxMessage("reply:c2")?.state != "SENT")
    }

    @Test fun `the owner already paused before the batch arrives, nothing goes out`() = runBlocking {
        goToReview()
        bindings.pause(chat)
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertTrue(sent().isEmpty())
    }

    @Test fun `replaying the same batch never sends the confirmation or the notice twice`() = runBlocking {
        goToReview()
        t += 2000
        val events = arrayOf(event("c1", "1", t - 1), event("c2", "atendente", t))
        deliver(*events)
        deliver(*events)
        assertOneMessageWithBoth()
    }

    @Test fun `replaying a batch whose combined send was deferred sends ONE message when it is finally delivered`() = runBlocking {
        goToReview()
        t += 2000
        val events = arrayOf(event("c1", "1", t - 1), event("c2", "atendente", t))
        // A notificacao deixa de ser a atual antes do primeiro envio: nada sai, as duas linhas ficam pendentes.
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(*events))
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:c2")?.state)
        // A mesma notificacao volta (sem mensagem nova): sai UMA mensagem so.
        t += 5000
        deliver(*events)
        assertOneMessageWithBoth()
    }

    @Test fun `asking for the barber alone still sends only the notice`() = runBlocking {
        goToReview()
        // sai da revisao sem confirmar: nao ha confirmacao nenhuma pendente
        t += 2000
        deliver(event("c2", "atendente", t))
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:c2")?.state)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNull(db.dao().appointments().first().firstOrNull { it.status == "CONFIRMED" })
    }

    @Test fun `an old confirmation left in a waiting conversation is dropped, not sent when the client writes again`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 3_600_000L, "legacy"))
        db.dao().enqueue(OutboxEntity("reply:old", chat, "Horario confirmado (velho)", "confirm:old|a:x"))
        clientSays("m1", "oi", 0)
        assertEquals("so o lembrete sai: a confirmacao velha nao esta neste lote", listOf(reminder), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:old")?.state)
    }

    @Test fun `if the owner cancels the appointment while the reply waits, the stale confirmation is not sent, only the notice`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t), pacing = ReplyPacing { assertTrue(BookingStore(db).cancel(booked().id)) })
        assertEquals("o horario foi cancelado: ninguem recebe a confirmacao dele", listOf(confirmation), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:c2")?.state)
    }

    @Test fun `after the combined message the barber's own answer silences the robot and zero returns to the menu`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        val after = sent().size
        // "0" volta ao menu do robo.
        clientSays("z1", "0", atMinutes = (t - clock) / 60_000L + 1)
        assertFalse(db.dao().conversation(chat)?.step == "HUMAN")
        assertTrue("o menu saiu", sent().size > after)
    }

    @Test fun `the barber answering after the combined message keeps the robot silent`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "atendente", t))
        assertOneMessageWithBoth()
        val after = sent().size
        t += 60_000
        proc().process(batch(event("barber", "Oi, ja vou te atender", t, own = true)))
        clientSays("m1", "ok", atMinutes = (t - clock) / 60_000L + 30)
        assertEquals(after, sent().size)
    }

    @Test fun `confirming, asking for the barber and returning with zero in the same batch still delivers the confirmation once`() = runBlocking {
        goToReview()
        t += 3000
        val events = arrayOf(event("c1", "1", t - 2), event("c2", "atendente", t - 1), event("c3", "0", t))
        deliver(*events)
        assertEquals("CONFIRMED", booked().status)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c2")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c3")?.state)
        assertEquals("so a confirmacao sai quando a notificacao fecha apos o primeiro envio", 1, sent().size)
        assertTrue(sent().single(), sent().single().contains("Horário confirmado") && sent().single().contains("09:30"))
        assertNull("o cliente desistiu no mesmo lote: nao ha aviso de espera", posted())
        deliver(*events)
        assertEquals("reenvio do lote nao duplica a confirmacao", 1, sent().size)
    }

    @Test fun `confirming, asking for the barber and returning with zero via proc sends confirmation once before the menu`() = runBlocking {
        goToReview()
        t += 3000
        val same = batch(event("c1", "1", t - 2), event("c2", "atendente", t - 1), event("c3", "0", t))
        proc().process(same)
        assertEquals("CONFIRMED", booked().status)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c2")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:c3")?.state)
        assertEquals(2, sent().size)
        assertEquals(1, sent().count { it.contains("Horário confirmado") && it.contains("09:30") })
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
        assertNull(posted())
        proc().process(same)
        assertEquals("reenvio do lote nao duplica a confirmacao nem o menu", 2, sent().size)
    }

    // --- o despachante, direto: a mesma mensagem leva varias confirmacoes e o aviso ---

    private suspend fun seedPair(vararg confirmIds: String) {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk"))
        for (id in confirmIds) db.dao().enqueue(OutboxEntity("reply:$id", chat, "Horario $id confirmado", "confirm:$id|a:$id"))
        db.dao().enqueue(OutboxEntity("reply:n", chat, confirmation, HumanWaiting.handoffKey(chat, clock, "n")))
    }

    @Test fun `the dispatcher sends several confirmations and the notice as one message and finishes every row`() = runBlocking {
        seedPair("a", "b")
        val result = OutboxDispatcher(db, fake, pauseGate = { false }, now = { t }).dispatch("reply:n", listOf("reply:a", "reply:b"))
        assertEquals(SendResult.Sent, result)
        assertEquals(listOf("Horario a confirmado\n\nHorario b confirmado\n\n$confirmation"), sent())
        for (id in listOf("a", "b", "n")) assertEquals("SENT", db.dao().outboxMessage("reply:$id")?.state)
        assertEquals("o corpo gravado e o que foi entregue (o eco casa com ele)", sent().single(), db.dao().outboxMessage("reply:n")?.body)
    }

    @Test fun `the dispatcher cancels the whole group when the owner pauses after the claim`() = runBlocking {
        seedPair("a")
        var checks = 0
        val result = OutboxDispatcher(db, fake, pauseGate = { ++checks > 1 }, now = { t }).dispatch("reply:n", listOf("reply:a"))
        assertNull(result)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:n")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:a")?.state)
    }

    @Test fun `when the send is unavailable the group is retried together, with the original text, and never doubled`() = runBlocking {
        seedPair("a")
        var attempts = 0
        val flaky = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                attempts++
                if (attempts == 1) return SendResult.Unavailable("sem notificacao")
                fake.sent += conversationId to body
                return SendResult.Sent
            }
        }
        val dispatcher = { OutboxDispatcher(db, flaky, pauseGate = { false }, retryUnavailable = true, now = { t }) }
        assertTrue(dispatcher().dispatch("reply:n", listOf("reply:a")) is SendResult.Unavailable)
        assertEquals("PENDING", db.dao().outboxMessage("reply:n")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:a")?.state)
        assertEquals("a tentativa falha nao deixa o texto combinado gravado", confirmation, db.dao().outboxMessage("reply:n")?.body)
        t += 10_000
        assertEquals(SendResult.Sent, dispatcher().dispatch("reply:n", listOf("reply:a")))
        assertEquals(listOf("Horario a confirmado\n\n$confirmation"), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:a")?.state)
    }

    @Test fun `when combined confirmation and notice exceeds 4000 chars the dispatcher sends only the notice and keeps confirmation pending`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk"))
        val bigConfirmation = "C".repeat(MAX_OUTBOUND_BODY_LENGTH - confirmation.length - 1)
        assertEquals(MAX_OUTBOUND_BODY_LENGTH + 1, bigConfirmation.length + 2 + confirmation.length)
        db.dao().enqueue(OutboxEntity("reply:big", chat, bigConfirmation, "confirm:big|a:big"))
        db.dao().enqueue(OutboxEntity("reply:n", chat, confirmation, HumanWaiting.handoffKey(chat, clock, "n")))

        val result = OutboxDispatcher(db, fake, pauseGate = { false }, now = { t }).dispatch("reply:n", listOf("reply:big"))
        assertEquals(SendResult.Sent, result)
        assertEquals("passou de 4000: sai SÓ o aviso", listOf(confirmation), sent())
        val noticeRow = requireNotNull(db.dao().outboxMessage("reply:n"))
        assertEquals("SENT", noticeRow.state)
        assertEquals("o corpo gravado no aviso continua sendo só o aviso", confirmation, noticeRow.body)
        val confirmRow = requireNotNull(db.dao().outboxMessage("reply:big"))
        assertEquals("a confirmação permanece como linha própria pendente", "PENDING", confirmRow.state)
        assertEquals(0, confirmRow.attempts)
        assertEquals(bigConfirmation, confirmRow.body)
    }

    @Test fun `when combined confirmation and notice is exactly 4000 chars it still sends as one combined message`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk"))
        val exactConfirmation = "C".repeat(MAX_OUTBOUND_BODY_LENGTH - confirmation.length - 2)
        assertEquals(MAX_OUTBOUND_BODY_LENGTH, exactConfirmation.length + 2 + confirmation.length)
        db.dao().enqueue(OutboxEntity("reply:fit", chat, exactConfirmation, "confirm:fit|a:fit"))
        db.dao().enqueue(OutboxEntity("reply:n", chat, confirmation, HumanWaiting.handoffKey(chat, clock, "n")))

        val result = OutboxDispatcher(db, fake, pauseGate = { false }, now = { t }).dispatch("reply:n", listOf("reply:fit"))
        assertEquals(SendResult.Sent, result)
        assertEquals(listOf("$exactConfirmation\n\n$confirmation"), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:n")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:fit")?.state)
    }

    @Test fun `end to end E1 over 4000 chars sends only the notice, cancels uncombinable confirmation with warning, and replay never duplicates`() = runBlocking {
        goToReview()
        t += 2000
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("c1", "1", t)))
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)

        // Simula confirmação de horário cujo texto somado ao aviso passaria de 4000 caracteres.
        val bigConfirmation = "C".repeat(3950)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox SET body = ? WHERE id = ?",
            arrayOf<Any>(bigConfirmation, "reply:c1"),
        )

        t += 2000
        val events = arrayOf(event("c1", "1", t - 2000), event("c2", "atendente", t))
        deliver(*events)

        assertEquals("E1 > 4000: envia SÓ o aviso", listOf(confirmation), sent())
        val noticeRow = requireNotNull(db.dao().outboxMessage("reply:c2"))
        assertEquals("SENT", noticeRow.state)
        assertEquals(confirmation, noticeRow.body)
        val confirmRow = requireNotNull(db.dao().outboxMessage("reply:c1"))
        assertEquals("confirmação não combinável em HUMAN é cancelada (não fica presa em PENDING)", "CANCELLED", confirmRow.state)
        assertEquals(0, confirmRow.attempts)
        assertEquals(bigConfirmation, confirmRow.body)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue("dono precisa ser avisado da confirmação cancelada", settings.isConfirmationWarningRecorded("reply:c1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Reenvio da mesma notificação não duplica o aviso nem ressuscita a confirmação.
        t += 5000
        deliver(*events)
        assertEquals(listOf(confirmation), sent())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test fun `replaying a deferred E1 batch over 4000 chars sends only the notice and cancels uncombinable confirmation with warning`() = runBlocking {
        goToReview()
        t += 2000
        val events = arrayOf(event("c1", "1", t - 1), event("c2", "atendente", t))
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(*events))
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:c2")?.state)

        val bigConfirmation = "C".repeat(3950)
        db.openHelper.writableDatabase.execSQL(
            "UPDATE outbox SET body = ? WHERE id = ?",
            arrayOf<Any>(bigConfirmation, "reply:c1"),
        )

        // Reprocessa o mesmo lote já com os eventos lidos (caminho confirmationsInsideNotice).
        t += 5000
        deliver(*events)
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:c2")?.state)
        assertEquals(confirmation, db.dao().outboxMessage("reply:c2")?.body)
        val confirmRow = requireNotNull(db.dao().outboxMessage("reply:c1"))
        assertEquals("CANCELLED", confirmRow.state)
        assertEquals(0, confirmRow.attempts)
        assertEquals(bigConfirmation, confirmRow.body)
        assertTrue("dono precisa ser avisado da confirmação cancelada", settings.isConfirmationWarningRecorded("reply:c1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test fun `confirming and asking agendamentos in the same batch when notification closes after confirmation does not let next 1 select blindly`() = runBlocking {
        goToReview()
        t += 2000
        deliver(event("c1", "1", t - 1), event("c2", "agendamentos", t))
        assertEquals("CONFIRMED", booked().status)
        assertEquals("SENT", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c2")?.state)
        assertEquals("so a confirmacao saiu antes de a notificacao fechar", 1, sent().size)
        assertTrue(sent().single(), sent().single().contains("Horário confirmado"))
        val unsentMenu = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("APPOINTMENTS", unsentMenu.kind)
        assertEquals("reply:c2", unsentMenu.outboxId)

        // A lista de agendamentos foi CANCELLED; o proximo "1" nao pode abrir ACTION as cegas.
        t += 2000
        deliver(event("c3", "1", t))
        assertEquals("CONFIRMED", booked().status)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals("reply:c3", MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)
        assertEquals("reply:c3", MenuSnapshot.read(db.menus().get(chat))?.outboxId)
        assertEquals("SENT", db.dao().outboxMessage("reply:c3")?.state)
        assertEquals(0, bindings.get(chat)?.invalidStreak)
        assertEquals(2, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ Corte com João") && sent().last().contains("09:30"))
        assertFalse("nao pode abrir Reagendar/Cancelar sem o cliente ter visto a lista", sent().last().contains("1️⃣ *Reagendar*"))

        // Depois que a lista saiu, o proximo "1" abre o agendamento normalmente.
        t += 2000
        deliver(event("c4", "1", t))
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertEquals(3, sent().size)
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Reagendar*"))
        assertTrue(sent().last(), sent().last().contains("2️⃣ *Cancelar*"))
    }

    @Test fun `third unrecognized message in the same batch as a pending booking confirmation delivers ONE message with both`() = runBlocking {
        BarberRequestThrottle(context).clear()
        goToReview()
        t += 2000
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("c1", "1", t)))
        assertTrue(sent().isEmpty())
        assertEquals("CONFIRMED", booked().status)
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)

        // Estado com menu e 2 inválidas acumuladas enquanto a confirmação de c1 ainda está pendente no lote.
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "SERVICE", null, null, null, null, false, t, "bk-g"))
        db.menus().save(MenuSnapshot("MAIN").entity(chat, t))
        db.dao().saveMessagingBinding(bindings.get(chat)!!.copy(invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT - 1))

        t += 2000
        val thirdAt = t
        deliver(event("c1", "1", t - 2000), event("c2", "texto sem sentido 3", t))

        assertOneMessageWithBoth()
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        val b = requireNotNull(bindings.get(chat))
        assertFalse(b.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, b.invalidStreak)
        assertEquals(thirdAt, b.pausedAt)
        val notice = requireNotNull(posted())
        assertTrue(notice.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().startsWith("O robô não entendeu as últimas mensagens e parou."))
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }
}
