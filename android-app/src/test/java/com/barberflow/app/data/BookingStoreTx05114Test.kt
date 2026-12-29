package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.agenda.PendingDbAcknowledgeRead
import com.barberflow.app.agenda.readConfirmedStartForTimeChangeAcknowledge
import com.barberflow.app.ui.FeedbackKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BookingStoreTx05114Test {
    private lateinit var db: AppDatabase
    private lateinit var store: BookingStore
    private lateinit var reminders: ReminderStore
    private val begins = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
    private val duration = 30 * 60_000L

    private fun booking(id: String = "a", start: Long = begins, end: Long = start + duration) =
        AppointmentEntity(id, "client", "barber", "cut", start, end, "CONFIRMED")

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        store = BookingStore(db)
        reminders = ReminderStore(db)
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveClient(ClientEntity("client", "Maria", "+5511999999999"))
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `rescheduleWithResult reports real cancelledPendingReminders count across insert and done races and retry`() = runBlocking {
        val now = begins - 3_600_000L
        val slot1 = begins + duration
        val slot2 = begins + 2 * duration
        val slot3 = begins + 3 * duration
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reserve(booking("other", slot3)))
        val otherPending = reminders.create("other", slot3 - 1_800_000L, "req-other", now)!!

        // A) Leitura prévia viu 0 pendentes, mas lembrete foi inserido antes da transação.
        assertEquals(0, db.dao().pendingReminderCount("a"))
        val racePending = reminders.create("a", begins - 1_800_000L, "req-race-1", now)!!
        val extraPending = reminders.create("a", begins - 1_200_000L, "req-race-2", now)!!
        val doneReminder = reminders.create("a", begins - 600_000L, "req-done", now)!!
        assertTrue(reminders.markDone(doneReminder.id))

        val firstRes = store.rescheduleWithResult("a", slot1, slot1 + duration, operationId = "op-1")
        assertTrue(firstRes.success)
        assertTrue(firstRes.cancelledPendingReminder)
        assertEquals(2, firstRes.cancelledPendingReminders)
        assertEquals("CONFIRMED", firstRes.currentStatus)
        assertEquals(slot1, firstRes.currentStartsAtEpochMs)
        assertEquals("CANCELLED", db.dao().reminder(racePending.id)?.status)
        assertEquals("CANCELLED", db.dao().reminder(extraPending.id)?.status)
        assertEquals("DONE", db.dao().reminder(doneReminder.id)?.status)
        assertEquals("PENDING", db.dao().reminder(otherPending.id)?.status)

        // Retry idempotente não reporta cancelamento falso mesmo se existir novo lembrete PENDING
        // e devolve snapshot nulo de propósito (outra operação pode ter alterado depois).
        val newSlotPending = reminders.create("a", slot1 - 1_500_000L, "req-new-slot", now)!!
        val retryRes = store.rescheduleWithResult("a", slot1, slot1 + duration, operationId = "op-1")
        assertTrue(retryRes.success)
        assertFalse(retryRes.cancelledPendingReminder)
        assertEquals(0, retryRes.cancelledPendingReminders)
        assertNull(retryRes.currentStatus)
        assertNull(retryRes.currentStartsAtEpochMs)
        assertEquals("PENDING", db.dao().reminder(newSlotPending.id)?.status)

        // B) Leitura prévia viu 1 pendente, mas ele foi concluído (DONE) antes da transação.
        assertEquals(1, db.dao().pendingReminderCount("a"))
        assertTrue(reminders.markDone(newSlotPending.id))

        val secondRes = store.rescheduleWithResult("a", slot2, slot2 + duration, operationId = "op-2")
        assertTrue(secondRes.success)
        assertFalse(secondRes.cancelledPendingReminder)
        assertEquals(0, secondRes.cancelledPendingReminders)
        assertEquals("CONFIRMED", secondRes.currentStatus)
        assertEquals(slot2, secondRes.currentStartsAtEpochMs)
        assertEquals("DONE", db.dao().reminder(newSlotPending.id)?.status)

        // C) Wrapper legado reschedule segue compatível.
        assertTrue(store.reschedule("a", begins, begins + duration, operationId = "op-legacy"))
        assertEquals(begins, db.dao().appointment("a")?.startsAtEpochMs)
    }

    @Test
    fun `rescheduleWithResult returns snapshot on all failure paths and rolls back when reminder update fails`() = runBlocking {
        val now = begins - 3_600_000L
        val slot1 = begins + duration
        val slot2 = begins + 2 * duration

        // Agendamento inexistente -> currentStatus = null.
        val missingRes = store.rescheduleWithResult("missing", slot1, slot1 + duration, operationId = "op-missing")
        assertFalse(missingRes.success)
        assertEquals(0, missingRes.cancelledPendingReminders)
        assertNull(missingRes.currentStatus)
        assertNull(missingRes.currentStartsAtEpochMs)

        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reserve(booking("busy", slot2)))
        val pendingA = reminders.create("a", begins - 1_800_000L, "req-rollback", now)!!

        // Conflito -> CONFIRMED no horário atual.
        val conflictRes = store.rescheduleWithResult("a", slot2, slot2 + duration, operationId = "op-conflict")
        assertFalse(conflictRes.success)
        assertEquals(0, conflictRes.cancelledPendingReminders)
        assertEquals("CONFIRMED", conflictRes.currentStatus)
        assertEquals(begins, conflictRes.currentStartsAtEpochMs)

        // Mesmo horário -> CONFIRMED no horário atual.
        val sameTimeRes = store.rescheduleWithResult("a", begins, begins + duration, operationId = "op-same")
        assertFalse(sameTimeRes.success)
        assertEquals("CONFIRMED", sameTimeRes.currentStatus)
        assertEquals(begins, sameTimeRes.currentStartsAtEpochMs)

        // Mismatch de expectedStartsAtEpochMs -> CONFIRMED no horário real.
        val mismatchRes = store.rescheduleWithResult(
            id = "a",
            start = slot1,
            end = slot1 + duration,
            operationId = "op-mismatch",
            expectedStartsAtEpochMs = slot1,
        )
        assertFalse(mismatchRes.success)
        assertEquals("CONFIRMED", mismatchRes.currentStatus)
        assertEquals(begins, mismatchRes.currentStartsAtEpochMs)

        // Rollback quando atualização de reminders falha.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_rem_reschedule BEFORE UPDATE ON reminders BEGIN SELECT RAISE(ABORT, 'rem fail'); END",
        )
        try {
            store.rescheduleWithResult("a", slot1, slot1 + duration, operationId = "op-rollback")
            fail("Esperava SQLiteException e rollback da transação")
        } catch (_: SQLiteException) {
            // esperado
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_rem_reschedule")
        }
        assertEquals(begins, db.dao().appointment("a")?.startsAtEpochMs)
        assertEquals("PENDING", db.dao().reminder(pendingA.id)?.status)
        assertNull(db.dao().bookingOperation("op-rollback"))
        assertEquals(0, db.dao().auditEvents().first().count { it.id == "reschedule:op-rollback" })

        // Sucesso grava operação e permite testar colisão de operationId devolvendo snapshot real.
        val movedRes = store.rescheduleWithResult("a", slot1, slot1 + duration, operationId = "op-collision")
        assertTrue(movedRes.success)
        assertEquals(1, movedRes.cancelledPendingReminders)

        val collisionRes = store.rescheduleWithResult("a", begins, begins + duration, operationId = "op-collision")
        assertFalse(collisionRes.success)
        assertEquals(0, collisionRes.cancelledPendingReminders)
        assertEquals("CONFIRMED", collisionRes.currentStatus)
        assertEquals(slot1, collisionRes.currentStartsAtEpochMs)

        // Cancelado -> currentStatus = CANCELLED.
        assertTrue(store.cancel("a"))
        val cancelledRes = store.rescheduleWithResult("a", begins, begins + duration, operationId = "op-after-cancel")
        assertFalse(cancelledRes.success)
        assertEquals(0, cancelledRes.cancelledPendingReminders)
        assertEquals("CANCELLED", cancelledRes.currentStatus)
        assertEquals(slot1, cancelledRes.currentStartsAtEpochMs)
    }

    @Test
    fun `cancelWithResult distinguishes Cancelled, NotFoundOrNotConfirmed, and TimeChanged atomically`() = runBlocking {
        db.dao().saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client", paused = false, lastSeenAt = 1))
        val moved = begins + 2 * duration

        assertEquals(CancelResult.NotFoundOrNotConfirmed, store.cancelWithResult("missing"))
        assertFalse(store.cancel("missing"))

        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reschedule("a", moved, moved + duration, operationId = "op-moved"))
        db.dao().enqueue(OutboxEntity("reply:c1", "wa:x", "Confirmado", "confirm:c1|a:a", state = "PENDING"))
        val rem = reminders.create("a", moved - 15 * 60_000L, "req-c1", begins - 3_600_000L)!!
        val auditBefore = db.dao().auditEvents().first()

        assertEquals(
            CancelResult.TimeChanged(moved),
            store.cancelWithResult("a", expectedStartsAtEpochMs = begins),
        )
        assertFalse(store.cancel("a", expectedStartsAtEpochMs = begins))
        assertEquals("CONFIRMED", db.dao().appointment("a")?.status)
        assertEquals(moved, db.dao().appointment("a")?.startsAtEpochMs)
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("PENDING", db.dao().reminder(rem.id)?.status)
        assertEquals(auditBefore, db.dao().auditEvents().first())

        assertEquals(
            CancelResult.Cancelled,
            store.cancelWithResult("a", expectedStartsAtEpochMs = moved),
        )
        assertEquals("CANCELLED", db.dao().appointment("a")?.status)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("CANCELLED", db.dao().reminder(rem.id)?.status)

        // Idempotente mesmo com expectedStartsAtEpochMs antigo.
        assertEquals(
            CancelResult.Cancelled,
            store.cancelWithResult("a", expectedStartsAtEpochMs = begins),
        )
        assertTrue(store.cancel("a", expectedStartsAtEpochMs = begins))

        // Status diferente de CONFIRMED/CANCELLED devolve NotFoundOrNotConfirmed.
        db.dao().insertAppointment(booking("other-status", begins).copy(status = "NO_SHOW"))
        assertEquals(CancelResult.NotFoundOrNotConfirmed, store.cancelWithResult("other-status"))
        assertFalse(store.cancel("other-status"))
    }

    @Test
    fun `changeClient returns currentStartsAtEpochMs when appointmentTimeChanged and keeps positional compatibility`() = runBlocking {
        val moved = begins + 2 * duration
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reschedule("a", moved, moved + duration, operationId = "op-cc"))

        val positional = ChangeClientResult(false, 0, true)
        assertNull(positional.currentStartsAtEpochMs)

        val mismatch = store.changeClient("a", "client-2", expectedStartsAtEpochMs = begins)
        assertFalse(mismatch.changed)
        assertTrue(mismatch.appointmentTimeChanged)
        assertEquals(moved, mismatch.currentStartsAtEpochMs)
        assertEquals(0, mismatch.cancelledPendingReminders)
        assertEquals("client", db.dao().appointment("a")?.clientId)

        val matched = store.changeClient("a", "client-2", expectedStartsAtEpochMs = moved)
        assertTrue(matched.changed)
        assertFalse(matched.appointmentTimeChanged)
        assertNull(matched.currentStartsAtEpochMs)
        assertEquals("client-2", db.dao().appointment("a")?.clientId)

        val missing = store.changeClient("missing", "client-2", expectedStartsAtEpochMs = moved)
        assertFalse(missing.changed)
        assertFalse(missing.appointmentTimeChanged)
        assertNull(missing.currentStartsAtEpochMs)
    }

    @Test
    fun `readConfirmedStartForTimeChangeAcknowledge separates transient error, missing, confirmed, and rethrows cancel`() = runBlocking {
        val appt = booking("a", begins)
        assertEquals(
            PendingDbAcknowledgeRead.Confirmed(begins),
            readConfirmedStartForTimeChangeAcknowledge { appt },
        )
        assertEquals(
            PendingDbAcknowledgeRead.NotConfirmedOrMissing,
            readConfirmedStartForTimeChangeAcknowledge { appt.copy(status = "CANCELLED") },
        )
        assertEquals(
            PendingDbAcknowledgeRead.NotConfirmedOrMissing,
            readConfirmedStartForTimeChangeAcknowledge { null },
        )
        assertEquals(
            PendingDbAcknowledgeRead.TransientError,
            readConfirmedStartForTimeChangeAcknowledge { throw SQLiteException("busy") },
        )
        var cancelledRethrown = false
        try {
            readConfirmedStartForTimeChangeAcknowledge { throw CancellationException("cancelado") }
        } catch (_: CancellationException) {
            cancelledRethrown = true
        }
        assertTrue("CancellationException deve ser relançada", cancelledRethrown)
    }

    @Test
    fun `claimFailure preserves pendingFeedback and clears lastUndeliveredFailure when shouldClaim returns false`() {
        val state = OperationalExecutionState()
        val oldToken = Any()
        val terminalMessage = "Este agendamento foi cancelado ou não existe mais. Confira a agenda."

        state.onBusyChange(true)
        state.deliverFeedback(oldToken, terminalMessage, FeedbackKind.WARNING)
        state.onBusyChange(false)

        val claimed = state.claimFailure { false }
        assertNull(claimed)
        assertNull(state.claimedFailure)
        assertEquals(terminalMessage to FeedbackKind.WARNING, state.pendingFeedback)
        assertNull("segunda chamada não pode consumir falha já recusada", state.claimFailure())
        assertEquals(terminalMessage to FeedbackKind.WARNING, state.pendingFeedback)
    }
}
