package com.barberflow.app.messaging

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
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

    @Test fun `caca J2 - the client cancels the slot and the owner pauses during the wait - nothing is on the agenda to warn about`() = runBlocking {
        // Decisao: horario cancelado nao avisa (H7). O cliente quis cancelar e a agenda ja esta como ele pediu; quem pausou a conversa
        // e a propria dona, que esta falando com ele. "Confirmacao nao enviada" so ajuda quando a agenda tem um horario que o cliente
        // nao sabe que foi marcado.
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

    @Test fun `caca J4 - the conversation quota runs out inside the dispatch and the slot was remarked meanwhile - nothing to warn`() = runBlocking {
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
