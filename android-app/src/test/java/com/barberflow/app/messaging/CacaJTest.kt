package com.barberflow.app.messaging

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Caca J2 (20/12/2026): a confirmacao de horario cancelada DE PROPOSITO durante a espera do envio (a dona remarcou ou trocou o
 * cliente) nao avisa a dona que "nao saiu"; a cancelada junto com o proprio horario tambem nao (a agenda ja esta como o cliente pediu);
 * a PERDIDA (pausa, limite) com o horario intacto continua avisando (CacaHTest H7). O J1 (aviso de versao) mora em
 * `update/CacaJUpdateNoticeTest` e o J3 (pausa do limite por hora) em `CacaJ3Test`.
 *
 * Relogio `t` da base.
 */
class CacaJTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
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

    private suspend fun confirmedBookings(): List<AppointmentEntity> = db.dao().appointments().first().filter { it.status == "CONFIRMED" }

    // ---------- J2: aviso falso de "confirmacao nao enviada" ----------

    @Test fun `caca J2 - owner reschedules the booked slot during the wait - the cancelled old confirmation does not warn`() = runBlocking {
        goToReview()
        t += 2_000L
        val pacing = ReplyPacing {
            val booked = confirmedBookings().single()
            val length = booked.endsAtEpochMs - booked.startsAtEpochMs
            val newStart = booked.startsAtEpochMs + 30 * minute
            assertTrue("a dona remarcou", BookingStore(db).reschedule(booked.id, newStart, newStart + length))
        }
        assertNull(proc(pacing = pacing).process(batch(event("j2a-c1", "1", t))))
        assertEquals("o horario segue na agenda, agora remarcado", 1, confirmedBookings().size)
        assertTrue(fake.sent.isEmpty())
        assertEquals("a confirmacao do horario ANTIGO foi cancelada de proposito", "CANCELLED", db.dao().outboxMessage("reply:j2a-c1")?.state)
        assertTrue(
            "a dona remarcou: nao e confirmacao perdida, nao avisa: ${settings.dismissedConfirmationWarnings}",
            settings.dismissedConfirmationWarnings.isEmpty(),
        )
        assertFalse(settings.isConfirmationWarningRecorded("reply:j2a-c1"))
    }

    @Test fun `caca J2 - owner swaps the client of the booked slot during the wait - the cancelled confirmation does not warn`() = runBlocking {
        db.dao().saveClient(ClientEntity("other", "Maria Souza", ""))
        goToReview()
        t += 2_000L
        val pacing = ReplyPacing {
            val booked = confirmedBookings().single()
            assertTrue("a dona trocou o cliente", BookingStore(db).changeClient(booked.id, "other").changed)
        }
        assertNull(proc(pacing = pacing).process(batch(event("j2c-c1", "1", t))))
        assertEquals(1, confirmedBookings().size)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2c-c1")?.state)
        assertTrue(
            "o horario agora e de outro cliente: a confirmacao deste foi cancelada de proposito, nao avisa: ${settings.dismissedConfirmationWarnings}",
            settings.dismissedConfirmationWarnings.isEmpty(),
        )
    }

    @Test fun `caca J2 - a booked slot confirmation and the owner cancels the slot and pauses during the wait - nothing to warn about`() = runBlocking {
        // A confirmacao era de um horario MARCADO; a dona o cancelou durante a espera (cancelar o horario cancela a confirmacao) e
        // pausou. O que a confirmacao descrevia deixou de existir de proposito: nao e confirmacao perdida. (A confirmacao DE um
        // cancelamento perdida avisa: ver os testes "caca J2b" abaixo.)
        goToReview()
        t += 2_000L
        val pacing = ReplyPacing {
            val booked = confirmedBookings().single()
            assertTrue(BookingStore(db).cancel(booked.id))
            bindings.pause(chat, now = t)
        }
        assertNull(proc(pacing = pacing).process(batch(event("j2b-c1", "1", t))))
        assertTrue("o horario saiu da agenda", confirmedBookings().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2b-c1")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test fun `caca J2 control - owner pauses the chat during the wait and the slot is untouched - the lost confirmation still warns`() = runBlocking {
        goToReview()
        t += 2_000L
        assertNull(proc(pacing = ReplyPacing { bindings.pause(chat, now = t) }).process(batch(event("j2k-c1", "1", t))))
        assertEquals(1, confirmedBookings().size)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2k-c1")?.state)
        assertFalse("pausa nao muda o horario: a confirmacao perdida avisa", settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:j2k-c1"))
    }
    @Test fun `caca G6 - the owner reschedules between the commit of the booking and the start of the dispatch - the slot snapshot is the recorded one and nothing warns`() = runBlocking {
        goToReview()
        t += 2_000L
        var notices = 0
        // O aviso ao dono sai DEPOIS do commit e ANTES do despacho: e a janela em que a dona remarca. O retrato do horario tem que ser o
        // da transacao que gravou a confirmacao, nao o de depois.
        val processor = OperationalMessageProcessor(
            db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
            onOwnerNotice = {
                if (notices++ == 0) {
                    val booked = confirmedBookings().single()
                    val length = booked.endsAtEpochMs - booked.startsAtEpochMs
                    val newStart = booked.startsAtEpochMs + 30 * minute
                    assertTrue(BookingStore(db).reschedule(booked.id, newStart, newStart + length))
                }
            },
        )
        assertNull(processor.process(batch(event("g6-c1", "1", t))))
        assertTrue("o aviso ao dono saiu", notices > 0)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:g6-c1")?.state)
        assertTrue(fake.sent.isEmpty())
        assertTrue(
            "a dona remarcou: a confirmacao velha foi cancelada de proposito: ${settings.dismissedConfirmationWarnings}",
            settings.dismissedConfirmationWarnings.isEmpty(),
        )
    }

    // ---------- J2b: a confirmacao DE UM CANCELAMENTO que se perde avisa a dona (decisao da hub, revisao do J5) ----------

    /** Um horario futuro do cliente ligado a conversa, para ele cancelar pelo robo. */
    private suspend fun seedFutureBooking(): String {
        val start = clock + 25 * 60 * minute
        db.dao().insertAppointment(AppointmentEntity("bk-probe", "client", "barber", "cut", start, start + 30 * minute, "CONFIRMED"))
        return "bk-probe"
    }

    /** O cliente chega ate a tela de "confirma o cancelamento?" (menu 2, horario 1, cancelar 2). A proxima "1" confirma. */
    private suspend fun goToCancelReview() {
        for ((i, body) in listOf("oi", "2", "1", "2").withIndex()) {
            t += 1000
            proc().process(batch(event("cx$i", body, t)))
        }
        fake.sent.clear()
    }

    private fun cancelProcessor(pacing: ReplyPacing, valid: () -> Boolean = { true }, dismissed: Boolean = false) = OperationalMessageProcessor(
        db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = pacing, snapshotCurrent = { valid() }, notificationDismissed = { dismissed },
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
    )

    @Test fun `caca J2b - the client cancels by the robot and the owner pauses during the wait - the lost cancellation confirmation warns the owner`() = runBlocking {
        val id = seedFutureBooking()
        goToCancelReview()
        t += 1_000L
        assertNull(cancelProcessor(ReplyPacing { bindings.pause(chat, now = t) }).process(batch(event("j2b-c1", "1", t))))
        assertEquals("CANCELLED", db.dao().appointment(id)?.status)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2b-c1")?.state)
        assertTrue(fake.sent.isEmpty())
        assertEquals("o cliente acha que o pedido nao foi atendido: a dona precisa saber: ${settings.dismissedConfirmationWarnings}", 1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.isConfirmationWarningRecorded("reply:j2b-c1"))

        // Segundo turno: a conversa segue pausada. Nada sai e o aviso nao se repete.
        t += 2_000L
        assertNull(proc().process(batch(event("j2b-c1", "1", t - 2_000L), event("j2b-c2", "oi?", t))))
        assertTrue(fake.sent.isEmpty())
        assertEquals("o aviso nao se repete", 1, settings.dismissedConfirmationWarnings.size)
    }

    @Test fun `caca J2b - the client cancels by the robot and the notification is dismissed - the unsent cancellation confirmation warns the owner`() = runBlocking {
        val id = seedFutureBooking()
        goToCancelReview()
        t += 1_000L
        var valid = true
        // Sonda do revisor (88afabc): aviso emitido e linha cancelada (evita reenvio tardio ou aviso duplicado).
        assertNull(cancelProcessor(ReplyPacing { valid = false }, valid = { valid }, dismissed = true).process(batch(event("j2p-c1", "1", t))))
        assertEquals("CANCELLED", db.dao().appointment(id)?.status)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2p-c1")?.state)
        assertTrue(fake.sent.isEmpty())
        assertEquals(
            "a dona precisa saber que o cliente nao recebeu a confirmacao do cancelamento: ${settings.dismissedConfirmationWarnings}",
            1,
            settings.dismissedConfirmationWarnings.size,
        )
        t += 2_000L
        valid = false
        assertNull(cancelProcessor(ReplyPacing.None, valid = { valid }, dismissed = true).process(batch(event("j2p-c1", "1", t - 2_000L))))
        assertEquals("o aviso nao se repete no 2o turno", 1, settings.dismissedConfirmationWarnings.size)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `caca J2b - the client cancels by the robot and the quota runs out inside the dispatch - the lost cancellation confirmation warns the owner`() = runBlocking {
        val id = seedFutureBooking()
        goToCancelReview()
        t += 1_000L
        val generation = requireNotNull(db.dao().messagingBinding(chat)).automationSince
        val pacing = ReplyPacing {
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, generation) }
        }
        cancelProcessor(pacing).process(batch(event("j2q-c1", "1", t)))
        assertEquals("CANCELLED", db.dao().appointment(id)?.status)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j2q-c1")?.state)
        assertTrue(fake.sent.isEmpty())
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    // ---------- J4: cota estoura DENTRO do despacho e a confirmacao morre sem avisar ----------

    @Test fun `caca J4 - the conversation quota runs out inside the dispatch - the booked slot confirmation that is cancelled warns the owner`() = runBlocking {
        goToReview()
        t += 2_000L
        val generation = requireNotNull(db.dao().messagingBinding(chat)).automationSince
        // Durante a espera uma outra resposta gasta a cota do minuto da conversa: o portao ainda ve "pronto", mas ao reivindicar o
        // envio o despachante recebe o limite, cancela a linha e devolve `Unavailable`.
        val pacing = ReplyPacing {
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, generation) }
        }
        proc(pacing = pacing).process(batch(event("j4-c1", "1", t)))
        assertEquals("o horario esta na agenda", 1, confirmedBookings().size)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j4-c1")?.state)
        assertFalse("a dona precisa saber que a confirmacao nao saiu: ${settings.dismissedConfirmationWarnings}", settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:j4-c1"))
    }

    @Test fun `caca J2 - the owner reschedules during the wait while the conversation quota is also spent - the row dies at the gate and nothing warns`() = runBlocking {
        // Nao chega ao despacho: remarcar cancela a linha antes, e o portao a ve CANCELLED. Prova o J2 com a cota gasta junto.
        goToReview()
        t += 2_000L
        val generation = requireNotNull(db.dao().messagingBinding(chat)).automationSince
        val pacing = ReplyPacing {
            val booked = confirmedBookings().single()
            val length = booked.endsAtEpochMs - booked.startsAtEpochMs
            val newStart = booked.startsAtEpochMs + 30 * minute
            assertTrue(BookingStore(db).reschedule(booked.id, newStart, newStart + length))
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, generation) }
        }
        proc(pacing = pacing).process(batch(event("j4k-c1", "1", t)))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test fun `caca J4 - the conversation quota runs out inside the dispatch and the owner reschedules while it sends - nothing to warn`() = runBlocking {
        goToReview()
        t += 2_000L
        val generation = requireNotNull(db.dao().messagingBinding(chat)).automationSince
        val pacing = ReplyPacing {
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, generation) }
        }
        // A dona remarca no instante em que o despachante ja reivindicou o envio: a linha chega ao despacho e e cancelada pela cota.
        var reachedDispatch = false
        val rescheduleThenSend = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                reachedDispatch = true
                val booked = confirmedBookings().single()
                val length = booked.endsAtEpochMs - booked.startsAtEpochMs
                val newStart = booked.startsAtEpochMs + 30 * minute
                assertTrue(BookingStore(db).reschedule(booked.id, newStart, newStart + length))
                return gated.send(conversationId, body)
            }
        }
        proc(adapter = rescheduleThenSend, pacing = pacing).process(batch(event("j4r-c1", "1", t)))
        assertTrue("a linha chegou a OutboxDispatcher.dispatch", reachedDispatch)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:j4r-c1")?.state)
        assertTrue(fake.sent.isEmpty())
        assertTrue(
            "o horario mudou de proposito: nao e confirmacao perdida: ${settings.dismissedConfirmationWarnings}",
            settings.dismissedConfirmationWarnings.isEmpty(),
        )
    }

    @Test fun `caca J4 - two confirmations in the same batch and the quota pauses the conversation - both lost confirmations warn the owner`() = runBlocking {
        // `bindings.pause` (o limite da conversa) cancela TODAS as linhas PENDING da conversa, nao so a do despachante.
        // Uma sessao so reserva uma vez por lote, entao a 2a confirmacao do lote entra pronta: horario futuro do mesmo cliente e a linha
        // `confirm:` PENDING que o lote reconhece pelo id `reply:<evento>`.
        goToReview()
        t += 2 * minute
        val start = clock + 25 * 60 * minute
        db.dao().insertAppointment(AppointmentEntity("bk-j6", "client", "barber", "cut", start, start + 30 * minute, "CONFIRMED"))
        // O evento j6-e1 ja foi visto (duplicado: nao gera resposta nova), mas o lote o conhece e a linha `reply:j6-e1` e dele.
        db.dao().insertEvent(InboundEventEntity("j6-e1", t - 5 * minute))
        db.dao().enqueue(OutboxEntity("reply:j6-e1", chat, "Horario confirmado (2)", "confirm:j6-x|a:bk-j6"))
        val events = listOf(event("j6-e0", "1", t - 2_000L), event("j6-e1", "oi", t - 1_000L))
        val pacing = ReplyPacing {
            val gen = requireNotNull(db.dao().messagingBinding(chat)).automationSince
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, gen) }
        }
        proc(pacing = pacing).process(batch(*events.toTypedArray()))
        val rows = db.dao().outboxMessages().filter { it.conversationId == chat && it.deduplicationKey.startsWith("confirm:") }
        assertEquals("duas confirmacoes na fila: ${rows.map { it.id + ":" + it.state }}", 2, rows.size)
        assertTrue("todas morreram junto: ${rows.map { it.id + ":" + it.state }}", rows.all { it.state == "CANCELLED" })
        assertTrue(fake.sent.isEmpty())
        for (row in rows) {
            assertTrue("a confirmacao ${row.id} perdida avisa: ${settings.dismissedConfirmationWarnings}", settings.isConfirmationWarningRecorded(row.id))
        }
    }

    // ---------- J5: o aviso de "notificacao fechada" tambem so vale para horario que segue na agenda ----------

    @Test fun `caca J5 - the booking is cancelled just as the notification is found dismissed - no unsent warning for a slot that is gone`() = runBlocking {
        goToReview()
        t += 2_000L
        var valid = true
        // `notificationDismissed` e consultado logo depois de o portao ler a linha como PENDING: e a janela em que a dona cancela o
        // horario (BookingStore.cancel cancela tambem a confirmacao) antes de o aviso ser gravado.
        val cancelWhileChecking: suspend () -> Boolean = {
            confirmedBookings().singleOrNull()?.let { BookingStore(db).cancel(it.id) }
            true
        }
        val processor = OperationalMessageProcessor(
            db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
            replyPacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }, notificationDismissed = cancelWhileChecking,
            onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        )
        assertNull(processor.process(batch(event("j5-c1", "1", t))))
        assertTrue("o horario saiu da agenda", confirmedBookings().isEmpty())
        assertTrue(fake.sent.isEmpty())
        assertTrue(
            "a dona cancelou o horario: nao ha confirmacao perdida a avisar: ${settings.dismissedConfirmationWarnings}",
            settings.dismissedConfirmationWarnings.isEmpty(),
        )
    }

    @Test fun `caca J5 control - the notification is dismissed and the slot is still on the agenda - the owner is warned`() = runBlocking {
        goToReview()
        t += 2_000L
        var valid = true
        val processor = OperationalMessageProcessor(
            db, gated, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
            replyPacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }, notificationDismissed = { true },
            onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        )
        assertNull(processor.process(batch(event("j5k-c1", "1", t))))
        assertEquals(1, confirmedBookings().size)
        assertFalse(settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:j5k-c1"))
    }
}
