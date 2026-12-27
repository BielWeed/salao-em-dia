package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BookingStoreTest {
    private lateinit var db: AppDatabase
    private lateinit var store: BookingStore
    private val begins = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
    private val duration = 30 * 60_000L
    private fun booking(id: String = "a", start: Long = begins, end: Long = start + duration) =
        AppointmentEntity(id, "client", "barber", "cut", start, end, "CONFIRMED")

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        store = BookingStore(db)
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveClient(ClientEntity("client", "Maria", "+5511999999999"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }
    @After fun tearDown() { db.close() }

    @Test fun `repeated reservation succeeds without another row`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertTrue(store.reserve(booking()))
        assertEquals(1, db.dao().overlapCount("barber", begins, begins + duration))
    }
    @Test fun `invalid interval rejected`() = runBlocking {
        assertFalse(store.reserve(booking(end = 500)))
    }
    @Test fun `concurrent overlaps allow only one reservation`() = runBlocking {
        val results = (1..12).map { async { store.reserve(booking(id = it.toString())) } }.awaitAll()
        assertEquals(1, results.count { it })
    }
    @Test fun `adjacent intervals are allowed`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertTrue(store.reserve(booking("b", begins + duration)))
    }

    @Test fun `changeClient updates only clientId and preserves other bookings and old client`() = runBlocking {
        val oldClient = ClientEntity("client", "Maria", "+5511999999999")
        val newClient = ClientEntity("client-2", "Carlos", "+5511988888888")
        db.dao().saveClient(newClient)
        val first = booking("a", begins)
        val second = booking("b", begins + duration)
        assertTrue(store.reserve(first))
        assertTrue(store.reserve(second))

        assertTrue(store.changeClient("a", "client-2").changed)

        val updated = db.dao().appointment("a")
        assertEquals(first.copy(clientId = "client-2", priceCents = 1990L, priceFrozen = true), updated)
        assertEquals("a", updated?.id)
        assertEquals("client-2", updated?.clientId)
        assertEquals("barber", updated?.professionalId)
        assertEquals("cut", updated?.serviceId)
        assertEquals(begins, updated?.startsAtEpochMs)
        assertEquals(begins + duration, updated?.endsAtEpochMs)
        assertEquals("CONFIRMED", updated?.status)
        assertEquals(second.copy(priceCents = 1990L, priceFrozen = true), db.dao().appointment("b"))
        assertEquals(oldClient, db.dao().client("client"))
        assertEquals(newClient, db.dao().client("client-2"))
    }

    @Test fun `changeClient refuses missing appointment, cancelled appointment, and missing new client`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))

        assertFalse(store.changeClient("missing", "client-2").changed)

        val confirmed = booking("a", begins)
        assertTrue(store.reserve(confirmed))
        assertFalse(store.changeClient("a", "unknown-client").changed)
        assertFalse(store.changeClient("a", " ").changed)
        assertFalse(store.changeClient(" ", "client-2").changed)
        assertEquals(confirmed.copy(priceCents = 1990L, priceFrozen = true), db.dao().appointment("a"))

        assertTrue(store.cancel("a"))
        val cancelled = db.dao().appointment("a")!!
        assertFalse(store.changeClient("a", "client-2").changed)
        assertFalse(store.changeClient("a", "client").changed)
        assertEquals(cancelled, db.dao().appointment("a"))
    }

    @Test fun `changeClient with same client returns true without changing anything`() = runBlocking {
        val original = booking("a", begins)
        assertTrue(store.reserve(original))

        assertTrue(store.changeClient("a", "client").changed)

        val expectedOriginal = original.copy(priceCents = 1990L, priceFrozen = true)
        assertEquals(expectedOriginal, db.dao().appointment("a"))
        assertEquals(listOf(expectedOriginal), db.dao().appointments().first())
    }

    @Test fun `changeClient moves appointment from old client upcoming to new client upcoming`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        val original = booking("a", begins)
        assertTrue(store.reserve(original))
        val now = begins - 60_000L

        assertEquals(listOf("a"), db.dao().upcoming("client", now).map { it.id })
        assertTrue(db.dao().upcoming("client-2", now).isEmpty())

        assertTrue(store.changeClient("a", "client-2").changed)

        assertTrue(db.dao().upcoming("client", now).isEmpty())
        assertEquals(listOf("a"), db.dao().upcoming("client-2", now).map { it.id })
    }

    @Test fun `changeClient allows transferring to a client who already has two bookings`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reserve(booking("b1", begins + duration).copy(clientId = "client-2")))
        assertTrue(store.reserve(booking("b2", begins + 2 * duration).copy(clientId = "client-2")))

        assertTrue(store.changeClient("a", "client-2").changed)

        assertEquals(listOf("a", "b1", "b2"), db.dao().upcoming("client-2", begins - 60_000L).map { it.id })
    }

    @Test fun `reserve and reschedule accept appointment crossing contiguous working hour windows`() = runBlocking {
        val zone = ZoneId.of("America/Sao_Paulo")
        val fortyFiveMin = 45 * 60_000L
        db.dao().saveService(ServiceEntity("combo", "Escova + hidratação", 45, 5500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "combo"))
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-pm", "barber", 3, 12 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-am", "barber", 3, 9 * 60, 12 * 60))

        val crossStart = LocalDateTime.of(2026, 9, 16, 11, 30).atZone(zone).toInstant().toEpochMilli()
        assertTrue(
            store.reserve(
                AppointmentEntity("cross", "client", "barber", "combo", crossStart, crossStart + fortyFiveMin, "CONFIRMED"),
            ),
        )

        val rescheduledStart = LocalDateTime.of(2026, 9, 16, 11, 45).atZone(zone).toInstant().toEpochMilli()
        assertTrue(
            store.reschedule("cross", rescheduledStart, rescheduledStart + fortyFiveMin, operationId = "op-cross-seam"),
        )

        assertTrue(store.cancel("cross"))
        db.dao().deleteWorkingHours("wed-pm")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-pm-gap", "barber", 3, 12 * 60 + 30, 18 * 60))
        assertFalse(
            store.reserve(
                AppointmentEntity("cross-gap", "client", "barber", "combo", crossStart, crossStart + fortyFiveMin, "CONFIRMED"),
            ),
        )
    }

    @Test fun `changeClient cancels pending reminders in same transaction, preserves done and other bookings, and reports count`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        val reminders = ReminderStore(db)
        val now = begins - 3_600_000L
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reserve(booking("b", begins + duration)))

        val pendingA = reminders.create("a", begins - 1_800_000L, "req-pending-a", now)!!
        val doneA = reminders.create("a", begins - 900_000L, "req-done-a", now)!!
        assertTrue(reminders.markDone(doneA.id))
        val pendingB = reminders.create("b", begins + duration - 1_800_000L, "req-pending-b", now)!!

        // Trocar para o mesmo cliente (no-op) não cancela lembrete pendente.
        val sameClient = store.changeClient("a", "client")
        assertTrue(sameClient.changed)
        assertFalse(sameClient.cancelledPendingReminder)
        assertEquals(0, sameClient.cancelledPendingReminders)
        assertEquals("PENDING", db.dao().reminder(pendingA.id)?.status)

        // Trocar para outro cliente cancela só o pendente desse agendamento e preserva DONE e outros agendamentos.
        val transferred = store.changeClient("a", "client-2")
        assertTrue(transferred.changed)
        assertTrue(transferred.cancelledPendingReminder)
        assertEquals(1, transferred.cancelledPendingReminders)
        assertEquals("client-2", db.dao().appointment("a")?.clientId)
        assertEquals("CANCELLED", db.dao().reminder(pendingA.id)?.status)
        assertEquals("DONE", db.dao().reminder(doneA.id)?.status)
        assertEquals("PENDING", db.dao().reminder(pendingB.id)?.status)

        // Trocar novamente sem lembrete pendente devolve cancelledPendingReminder = false.
        val withoutPending = store.changeClient("a", "client")
        assertTrue(withoutPending.changed)
        assertFalse(withoutPending.cancelledPendingReminder)
        assertEquals(0, withoutPending.cancelledPendingReminders)

        // Falha ao cancelar lembrete desfaz a troca do cliente na mesma transação.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_reminder_update BEFORE UPDATE ON reminders BEGIN SELECT RAISE(ABORT, 'test reminder failure'); END",
        )
        try {
            store.changeClient("b", "client-2")
            fail("Expected transaction rollback when reminder update fails")
        } catch (_: android.database.sqlite.SQLiteException) {
            // esperado
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_reminder_update")
        }
        assertEquals("client", db.dao().appointment("b")?.clientId)
        assertEquals("PENDING", db.dao().reminder(pendingB.id)?.status)
    }

    @Test fun `reserve snapshots service price and reschedule or changeClient preserves it while new bookings use updated price`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L))

        val first = booking("a", begins)
        assertTrue(store.reserve(first))
        assertEquals(3500L, db.dao().appointment("a")?.priceCents)

        // Reajuste do serviço para R$ 50 não altera o preço guardado do agendamento já marcado.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 5000L))

        // Retry idempotente com priceCents = 0 continua aceito e não sobrescreve o preço original.
        assertTrue(store.reserve(first))
        assertEquals(3500L, db.dao().appointment("a")?.priceCents)

        // Remarcar mantém o preço guardado.
        val rescheduledStart = begins + duration
        assertTrue(store.reschedule("a", rescheduledStart, rescheduledStart + duration, "op-keep-price"))
        assertEquals(3500L, db.dao().appointment("a")?.priceCents)

        // Trocar cliente mantém o preço guardado.
        assertTrue(store.changeClient("a", "client-2").changed)
        assertEquals(3500L, db.dao().appointment("a")?.priceCents)

        // Nova marcação depois do reajuste grava o preço novo.
        val second = booking("b", begins + 2 * duration)
        assertTrue(store.reserve(second))
        assertEquals(5000L, db.dao().appointment("b")?.priceCents)

        // Agendamento com priceCents = 0 cai no preço atual do serviço via effectivePriceCents.
        val currentService = db.dao().service("cut")
        val legacyZero = booking("legacy", begins + 3 * duration)
        assertEquals(3500L, effectivePriceCents(db.dao().appointment("a")!!, currentService))
        assertEquals(5000L, effectivePriceCents(legacyZero, currentService))
        assertEquals(3500L, effectivePriceCents(db.dao().appointment("a")!!, null))
        assertEquals(0L, effectivePriceCents(legacyZero, null))

        // Preço negativo é recusado.
        assertFalse(store.reserve(booking("neg", begins + 4 * duration).copy(priceCents = -100L)))
    }

    @Test fun `rescheduling to the very same time changes nothing and returns false`() = runBlocking {
        assertTrue(store.reserve(booking("a")))
        db.dao().saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client", paused = false, lastSeenAt = 1))
        db.dao().enqueue(OutboxEntity("reply:confirm-a", "wa:x", "Horário confirmado", "confirm:ev1|a:a"))
        db.dao().insertReminder(ReminderEntity("r1", "a", begins - 30 * 60_000L, "PENDING", "reminder-a", begins))
        val auditBefore = db.dao().auditEvents().first().size

        assertFalse(store.reschedule("a", begins, begins + duration, "op-same-time"))

        assertEquals("a confirmação em espera segue indo ao cliente", "PENDING", db.dao().outboxMessage("reply:confirm-a")?.state)
        assertEquals("o lembrete segue valendo", "PENDING", db.dao().reminder("r1")?.status)
        assertEquals("o histórico não ganha uma remarcação que não houve", auditBefore, db.dao().auditEvents().first().size)
        assertNull("a operação não fica registrada", db.dao().bookingOperation("op-same-time"))
        assertEquals(begins, db.dao().appointment("a")?.startsAtEpochMs)

        // O limite do outro lado: remarcar de verdade continua valendo, repetir a mesma operação continua sendo aceito,
        // e voltar ao horário em que ele JÁ está (agora o novo) é que vira "nada a fazer".
        val moved = begins + duration
        assertTrue(store.reschedule("a", moved, moved + duration, "op-move"))
        assertTrue("repetição da mesma operação (queda do app) segue idempotente", store.reschedule("a", moved, moved + duration, "op-move"))
        assertFalse(store.reschedule("a", moved, moved + duration, "op-move-again"))
        assertEquals(1, db.dao().auditEvents().first().count { it.kind == "RESCHEDULED" })
    }

    @Test fun `cancel respects expectedStartsAtEpochMs on mismatch, match, and null`() = runBlocking {
        db.dao().saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client", paused = false, lastSeenAt = 1))
        val moved = begins + 2 * duration
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reschedule("a", moved, moved + duration, "op-robot-cancel"))
        db.dao().enqueue(OutboxEntity("reply:confirm-a", "wa:x", "Horário confirmado", "confirm:ev-c1|a:a", state = "PENDING"))
        db.dao().enqueue(OutboxEntity("reply:confirm-a-u", "wa:x", "Horário confirmado", "confirm:ev-c2|a:a", state = "UNCERTAIN", attempts = 1))
        db.dao().insertReminder(ReminderEntity("r-cancel", "a", moved - 15 * 60_000L, "PENDING", "rem-cancel", moved))
        val auditBefore = db.dao().auditEvents().first()

        // Mismatch recusa sem tocar em status, horário, cliente, confirmação, lembrete nem auditoria.
        assertFalse(store.cancel("a", expectedStartsAtEpochMs = begins))
        val afterMismatch = db.dao().appointment("a")
        assertEquals("CONFIRMED", afterMismatch?.status)
        assertEquals(moved, afterMismatch?.startsAtEpochMs)
        assertEquals(moved + duration, afterMismatch?.endsAtEpochMs)
        assertEquals("client", afterMismatch?.clientId)
        assertEquals("PENDING", db.dao().outboxMessage("reply:confirm-a")?.state)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:confirm-a-u")?.state)
        assertEquals("PENDING", db.dao().reminder("r-cancel")?.status)
        assertEquals(auditBefore, db.dao().auditEvents().first())

        // Match funciona como hoje.
        assertTrue(store.cancel("a", expectedStartsAtEpochMs = moved))
        assertEquals("CANCELLED", db.dao().appointment("a")?.status)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:confirm-a")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:confirm-a-u")?.state)
        assertEquals("CANCELLED", db.dao().reminder("r-cancel")?.status)

        // Null comporta-se como hoje.
        assertTrue(store.reserve(booking("b", begins)))
        assertTrue(store.cancel("b", expectedStartsAtEpochMs = null))
        assertEquals("CANCELLED", db.dao().appointment("b")?.status)
    }

    @Test fun `reschedule respects expectedStartsAtEpochMs on mismatch, match, null, and idempotent repeat`() = runBlocking {
        db.dao().saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client", paused = false, lastSeenAt = 1))
        val robotStart = begins + 2 * duration
        val barberStart = begins + 4 * duration
        val finalStart = begins + 6 * duration
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reschedule("a", robotStart, robotStart + duration, "op-robot-move"))
        db.dao().enqueue(OutboxEntity("reply:confirm-r", "wa:x", "Horário confirmado", "confirm:ev-r1|a:a", state = "PENDING"))
        db.dao().enqueue(OutboxEntity("reply:confirm-r-u", "wa:x", "Horário confirmado", "confirm:ev-r2|a:a", state = "UNCERTAIN", attempts = 1))
        db.dao().insertReminder(ReminderEntity("r-reschedule", "a", robotStart - 15 * 60_000L, "PENDING", "rem-reschedule", robotStart))
        val auditBefore = db.dao().auditEvents().first()

        // Mismatch recusa e não altera nada.
        assertFalse(
            store.reschedule(
                id = "a",
                start = barberStart,
                end = barberStart + duration,
                operationId = "op-barber-stale",
                expectedStartsAtEpochMs = begins,
            ),
        )
        val afterMismatch = db.dao().appointment("a")
        assertEquals("CONFIRMED", afterMismatch?.status)
        assertEquals(robotStart, afterMismatch?.startsAtEpochMs)
        assertEquals(robotStart + duration, afterMismatch?.endsAtEpochMs)
        assertEquals("client", afterMismatch?.clientId)
        assertEquals("PENDING", db.dao().outboxMessage("reply:confirm-r")?.state)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:confirm-r-u")?.state)
        assertEquals("PENDING", db.dao().reminder("r-reschedule")?.status)
        assertNull(db.dao().bookingOperation("op-barber-stale"))
        assertEquals(auditBefore, db.dao().auditEvents().first())

        // Match funciona como hoje.
        assertTrue(
            store.reschedule(
                id = "a",
                start = barberStart,
                end = barberStart + duration,
                operationId = "op-barber-fresh",
                expectedStartsAtEpochMs = robotStart,
            ),
        )
        assertEquals(barberStart, db.dao().appointment("a")?.startsAtEpochMs)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:confirm-r")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:confirm-r-u")?.state)
        assertEquals("CANCELLED", db.dao().reminder("r-reschedule")?.status)
        val auditAfterApply = db.dao().auditEvents().first()

        // Retry idempotente com o mesmo operationId após aplicado continua devolvendo true mesmo com expectedStartsAtEpochMs antigo.
        assertTrue(
            store.reschedule(
                id = "a",
                start = barberStart,
                end = barberStart + duration,
                operationId = "op-barber-fresh",
                expectedStartsAtEpochMs = robotStart,
            ),
        )
        assertEquals(barberStart, db.dao().appointment("a")?.startsAtEpochMs)
        assertEquals(auditAfterApply, db.dao().auditEvents().first())

        // Null comporta-se como hoje.
        assertTrue(
            store.reschedule(
                id = "a",
                start = finalStart,
                end = finalStart + duration,
                operationId = "op-null-expected",
                expectedStartsAtEpochMs = null,
            ),
        )
        assertEquals(finalStart, db.dao().appointment("a")?.startsAtEpochMs)
    }

    @Test fun `changeClient respects expectedStartsAtEpochMs on mismatch, match, and null`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        db.dao().saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client", paused = false, lastSeenAt = 1))
        val moved = begins + 2 * duration
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reschedule("a", moved, moved + duration, "op-robot-cc"))
        db.dao().enqueue(OutboxEntity("reply:confirm-cc", "wa:x", "Horário confirmado", "confirm:ev-cc1|a:a", state = "PENDING"))
        db.dao().enqueue(OutboxEntity("reply:confirm-cc-u", "wa:x", "Horário confirmado", "confirm:ev-cc2|a:a", state = "UNCERTAIN", attempts = 1))
        db.dao().insertReminder(ReminderEntity("r-cc", "a", moved - 15 * 60_000L, "PENDING", "rem-cc", moved))
        val auditBefore = db.dao().auditEvents().first()

        // Mismatch recusa com appointmentTimeChanged = true e não altera nada.
        val mismatch = store.changeClient("a", "client-2", expectedStartsAtEpochMs = begins)
        assertFalse(mismatch.changed)
        assertTrue(mismatch.appointmentTimeChanged)
        assertEquals(0, mismatch.cancelledPendingReminders)
        val afterMismatch = db.dao().appointment("a")
        assertEquals("CONFIRMED", afterMismatch?.status)
        assertEquals(moved, afterMismatch?.startsAtEpochMs)
        assertEquals(moved + duration, afterMismatch?.endsAtEpochMs)
        assertEquals("client", afterMismatch?.clientId)
        assertEquals("PENDING", db.dao().outboxMessage("reply:confirm-cc")?.state)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:confirm-cc-u")?.state)
        assertEquals("PENDING", db.dao().reminder("r-cc")?.status)
        assertEquals(auditBefore, db.dao().auditEvents().first())

        // Match funciona como hoje.
        val matched = store.changeClient("a", "client-2", expectedStartsAtEpochMs = moved)
        assertTrue(matched.changed)
        assertFalse(matched.appointmentTimeChanged)
        assertEquals(1, matched.cancelledPendingReminders)
        assertEquals("client-2", db.dao().appointment("a")?.clientId)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:confirm-cc")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:confirm-cc-u")?.state)
        assertEquals("CANCELLED", db.dao().reminder("r-cc")?.status)

        // Null comporta-se como hoje.
        val withNull = store.changeClient("a", "client", expectedStartsAtEpochMs = null)
        assertTrue(withNull.changed)
        assertFalse(withNull.appointmentTimeChanged)
        assertEquals("client", db.dao().appointment("a")?.clientId)
    }

    @Test fun `reserve freezes zero price across service reprice and keeps idempotent retry strict`() = runBlocking {
        db.dao().saveService(ServiceEntity("free", "Avaliação", 30, 0L))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "free"))
        val freeBooking = AppointmentEntity("free-1", "client", "barber", "free", begins, begins + duration, "CONFIRMED")

        assertTrue(store.reserve(freeBooking))
        val stored = requireNotNull(db.dao().appointment("free-1"))
        assertEquals(0L, stored.priceCents)
        assertTrue(stored.priceFrozen)

        // Mesmo após o serviço subir para R$ 50, o horário R$ 0 congelado continua R$ 0.
        val repriced = ServiceEntity("free", "Avaliação", 30, 5000L)
        db.dao().saveService(repriced)
        assertEquals(0L, effectivePriceCents(stored, repriced))
        assertEquals(5000L, effectivePriceCents(freeBooking, repriced))
        assertEquals(0L, effectivePriceCents(stored, null))

        // Retry idempotente com priceCents=0 e priceFrozen=false segue aceito; divergência explícita é recusada.
        assertTrue(store.reserve(freeBooking))
        assertTrue(store.reserve(freeBooking.copy(priceFrozen = true)))
        assertFalse(store.reserve(freeBooking.copy(priceCents = 5000L)))
        assertFalse(store.reserve(freeBooking.copy(priceCents = 5000L, priceFrozen = true)))
    }

    @Test fun `audit events persist clientId across lifecycle and rollback changeClient on audit failure`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "Carlos", "+5511988888888"))
        val moved = begins + duration
        assertTrue(store.reserve(booking("a", begins)))
        assertTrue(store.reschedule("a", moved, moved + duration, "op-resched"))
        assertTrue(store.changeClient("a", "client").changed) // no-op não emite evento
        assertTrue(store.changeClient("a", "client-2").changed)
        assertTrue(store.changeClient("a", "client").changed)
        assertTrue(store.cancel("a"))

        val events = db.dao().auditEvents().first()
        assertEquals("client", events.single { it.kind == "BOOKED" }.clientId)
        assertEquals("client", events.single { it.kind == "RESCHEDULED" }.clientId)
        assertEquals("client", events.single { it.kind == "CANCELLED" }.clientId)
        val swaps = events.filter { it.kind == "CLIENT_CHANGED" }
        assertEquals(2, swaps.size)
        assertNotEquals(swaps[0].id, swaps[1].id)
        assertEquals(setOf("client-2", "client"), swaps.map { it.clientId }.toSet())

        // Validações de AuditEventEntity.
        try {
            AuditEventEntity("bad-blank", "CLIENT_CHANGED", "a", 1L, clientId = "   ")
            fail("Expected blank clientId to fail")
        } catch (_: IllegalArgumentException) {
            // esperado
        }
        assertNull(AuditEventEntity("legacy-null", "CLIENT_CHANGED", "a", 1L, clientId = null).clientId)

        // Rollback de changeClient (e cancelamento de lembrete) quando inserção de auditoria falha.
        assertTrue(store.reserve(booking("b", begins)))
        val pending = ReminderStore(db).create("b", begins - 60_000L, "rem-b", begins - 120_000L)!!
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_audit_on_swap BEFORE INSERT ON local_audit_events BEGIN SELECT RAISE(ABORT, 'audit fail'); END",
        )
        try {
            store.changeClient("b", "client-2")
            fail("Expected rollback on audit failure")
        } catch (_: android.database.sqlite.SQLiteException) {
            // esperado
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_audit_on_swap")
        }
        assertEquals("client", db.dao().appointment("b")?.clientId)
        assertEquals("PENDING", db.dao().reminder(pending.id)?.status)
    }

    @Test fun `eligible falls back to Sao Paulo when timezone is empty or blank and rejects invalid non-blank zone`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = ""))
        assertTrue(store.reserve(booking("empty-tz", begins)))

        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "   "))
        assertTrue(store.reserve(booking("blank-tz", begins + duration)))

        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        assertFalse(store.reserve(booking("invalid-tz", begins + 2 * duration)))
    }

    @Test fun `reschedule with default operationId allows round-trip and returns false after cancellation`() = runBlocking {
        val t1 = begins + duration
        val t2 = begins + 2 * duration
        assertTrue(store.reserve(booking("a", begins)))

        // Ida e volta sem informar operationId: 11:00 -> 11:30 -> 12:00 -> 11:30 -> 11:00.
        assertTrue(store.reschedule("a", t1, t1 + duration))
        assertEquals(t1, db.dao().appointment("a")?.startsAtEpochMs)
        assertTrue(store.reschedule("a", t2, t2 + duration))
        assertEquals(t2, db.dao().appointment("a")?.startsAtEpochMs)
        assertTrue(store.reschedule("a", t1, t1 + duration))
        assertEquals(t1, db.dao().appointment("a")?.startsAtEpochMs)
        assertFalse("mesmo horário sem operationId explícito não faz nada", store.reschedule("a", t1, t1 + duration))
        assertTrue(store.reschedule("a", begins, begins + duration))
        assertEquals(begins, db.dao().appointment("a")?.startsAtEpochMs)

        // Após cancelamento, remarcar sem operationId para um horário já visitado deve retornar false.
        assertTrue(store.cancel("a"))
        assertFalse(store.reschedule("a", t1, t1 + duration))
        assertEquals("CANCELLED", db.dao().appointment("a")?.status)
        assertEquals(begins, db.dao().appointment("a")?.startsAtEpochMs)

        val rescheduledEvents = db.dao().auditEvents().first().filter { it.kind == "RESCHEDULED" }
        assertEquals(4, rescheduledEvents.size)
        assertEquals(4, rescheduledEvents.map { it.id }.toSet().size)

        // Idempotência explícita segue preservada quando o chamador informa operationId.
        assertTrue(store.reserve(booking("b", begins)))
        assertTrue(store.reschedule("b", t1, t1 + duration, "explicit-op"))
        assertTrue(store.reschedule("b", t1, t1 + duration, "explicit-op"))
        assertEquals(1, db.dao().auditEvents().first().count { it.kind == "RESCHEDULED" && it.appointmentId == "b" })
    }

    @Test fun `reserve and reschedule accept 23_30 to 00_30 across sunday to monday and year rollover`() = runBlocking {
        val zone = ZoneId.of("America/Sao_Paulo")
        val sixtyMin = 60 * 60_000L
        db.dao().saveService(ServiceEntity("night", "Atendimento Noturno", 60, 8000))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "night"))

        val sunday = LocalDate.of(2026, 12, 20)
        val monday = LocalDate.of(2026, 12, 21)
        assertEquals(7, sunday.dayOfWeek.value)
        assertEquals(1, monday.dayOfWeek.value)
        db.dao().saveWorkingHours(WorkingHoursEntity("sun-late", "barber", 7, 22 * 60, 24 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("mon-early", "barber", 1, 0, 2 * 60))

        val sun2330 = LocalDateTime.of(sunday, LocalTime.of(23, 30)).atZone(zone).toInstant().toEpochMilli()
        val sun2230 = LocalDateTime.of(sunday, LocalTime.of(22, 30)).atZone(zone).toInstant().toEpochMilli()
        val appt = AppointmentEntity("sun-mon", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")
        assertTrue(store.reserve(appt))
        assertTrue("retry idempotente noturno", store.reserve(appt))
        assertEquals(1, db.dao().overlapCount("barber", sun2330, sun2330 + sixtyMin))

        // Concorrência no mesmo horário cruzando a meia-noite aceita só um.
        val concurrentStart = LocalDateTime.of(sunday, LocalTime.of(23, 45)).atZone(zone).toInstant().toEpochMilli()
        val sunBase = LocalDateTime.of(sunday, LocalTime.of(23, 30)).atZone(zone).toInstant().toEpochMilli()
        assertTrue(store.cancel("sun-mon"))
        val race = (1..6).map { idx ->
            async {
                store.reserve(
                    AppointmentEntity("race-$idx", "client", "barber", "night", sunBase, sunBase + sixtyMin, "CONFIRMED"),
                )
            }
        }.awaitAll()
        assertEquals(1, race.count { it })
        val winnerId = race.indexOfFirst { it } + 1
        assertTrue(store.cancel("race-$winnerId"))

        // Remarcar de 22:30 para 23:30-00:30 (dom -> seg) funciona.
        assertTrue(store.reserve(AppointmentEntity("move-night", "client", "barber", "night", sun2230, sun2230 + sixtyMin, "CONFIRMED")))
        assertTrue(store.reschedule("move-night", concurrentStart, concurrentStart + sixtyMin, operationId = "op-sun-mon"))
        assertEquals(concurrentStart, db.dao().appointment("move-night")?.startsAtEpochMs)

        // Exceder o fim da janela de D+1 é recusado.
        val mon0130 = LocalDateTime.of(monday, LocalTime.of(1, 30)).atZone(zone).toInstant().toEpochMilli()
        assertFalse(store.reserve(AppointmentEntity("past-end", "client", "barber", "night", mon0130, mon0130 + sixtyMin, "CONFIRMED")))

        // Virada de ano (31/12/2026 quinta -> 01/01/2027 sexta).
        val nye = LocalDate.of(2026, 12, 31)
        val nyd = LocalDate.of(2027, 1, 1)
        db.dao().saveWorkingHours(WorkingHoursEntity("nye-late", "barber", nye.dayOfWeek.value, 23 * 60 + 30, 24 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("nyd-early", "barber", nyd.dayOfWeek.value, 0, 30))
        val nye2330 = LocalDateTime.of(nye, LocalTime.of(23, 30)).atZone(zone).toInstant().toEpochMilli()
        assertTrue(store.reserve(AppointmentEntity("nye-ok", "client", "barber", "night", nye2330, nye2330 + sixtyMin, "CONFIRMED")))
        assertTrue(store.cancel("nye-ok"))
        // 23:30-00:30 cabe exato; 23:45-00:45 passa de 00:30 e deve ser recusado.
        val nye2345 = LocalDateTime.of(nye, LocalTime.of(23, 45)).atZone(zone).toInstant().toEpochMilli()
        assertFalse(store.reserve(AppointmentEntity("nye-over", "client", "barber", "night", nye2345, nye2345 + sixtyMin, "CONFIRMED")))
    }

    @Test fun `reserve and reschedule reject overnight crossing when next day has block, confirmed booking, or gap`() = runBlocking {
        val zone = ZoneId.of("America/Sao_Paulo")
        val sixtyMin = 60 * 60_000L
        db.dao().saveService(ServiceEntity("night", "Atendimento Noturno", 60, 8000))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "night"))

        val sunday = LocalDate.of(2026, 12, 20)
        val monday = LocalDate.of(2026, 12, 21)
        db.dao().saveWorkingHours(WorkingHoursEntity("sun-late", "barber", 7, 22 * 60, 24 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("mon-early", "barber", 1, 0, 2 * 60))

        val sun2200 = LocalDateTime.of(sunday, LocalTime.of(22, 0)).atZone(zone).toInstant().toEpochMilli()
        val sun2330 = LocalDateTime.of(sunday, LocalTime.of(23, 30)).atZone(zone).toInstant().toEpochMilli()
        val mon0000 = LocalDateTime.of(monday, LocalTime.of(0, 0)).atZone(zone).toInstant().toEpochMilli()
        val mon0015 = LocalDateTime.of(monday, LocalTime.of(0, 15)).atZone(zone).toInstant().toEpochMilli()
        val mon0030 = LocalDateTime.of(monday, LocalTime.of(0, 30)).atZone(zone).toInstant().toEpochMilli()
        val mon0100 = LocalDateTime.of(monday, LocalTime.of(1, 0)).atZone(zone).toInstant().toEpochMilli()
        val mon0115 = LocalDateTime.of(monday, LocalTime.of(1, 15)).atZone(zone).toInstant().toEpochMilli()

        assertTrue(store.reserve(AppointmentEntity("daytime-seed", "client", "barber", "night", sun2200, sun2200 + sixtyMin, "CONFIRMED")))

        // Bloqueio em D+1 (00:15-01:00) recusa reserve e reschedule para 23:30-00:30.
        db.dao().saveTimeBlock(TimeBlockEntity("mon-blk", "barber", mon0015, mon0100, "Manutenção"))
        assertFalse(store.reserve(AppointmentEntity("hit-blk", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
        assertFalse(store.reschedule("daytime-seed", sun2330, sun2330 + sixtyMin, operationId = "op-hit-blk"))
        db.dao().deleteTimeBlock("mon-blk")

        // CONFIRMED em D+1 (00:15-01:15) recusa reserve e reschedule para 23:30-00:30.
        db.dao().insertAppointment(AppointmentEntity("mon-conf", "client", "barber", "night", mon0015, mon0115, "CONFIRMED"))
        assertFalse(store.reserve(AppointmentEntity("hit-conf", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
        assertFalse(store.reschedule("daytime-seed", sun2330, sun2330 + sixtyMin, operationId = "op-hit-conf"))

        // CANCELLED em D+1 não bloqueia; adjacente (00:30-01:30) também não bloqueia.
        assertTrue(store.cancel("mon-conf"))
        db.dao().saveTimeBlock(TimeBlockEntity("mon-adj-blk", "barber", mon0030, mon0100, "Depois"))
        assertTrue(store.reserve(AppointmentEntity("ok-after-cancel", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
        assertTrue(store.cancel("ok-after-cancel"))
        db.dao().deleteTimeBlock("mon-adj-blk")

        // Bloqueio 00:00-00:30 em D+1 também recusa.
        db.dao().saveTimeBlock(TimeBlockEntity("mon-head-blk", "barber", mon0000, mon0030, "Fechado"))
        assertFalse(store.reserve(AppointmentEntity("hit-head-blk", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
        db.dao().deleteTimeBlock("mon-head-blk")

        // Lacuna antes da meia-noite (22:00-23:45 + 00:00-02:00) recusa.
        db.dao().deleteWorkingHours("sun-late")
        db.dao().saveWorkingHours(WorkingHoursEntity("sun-gap", "barber", 7, 22 * 60, 23 * 60 + 45))
        assertFalse(store.reserve(AppointmentEntity("gap-before", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
        assertFalse(store.reschedule("daytime-seed", sun2330, sun2330 + sixtyMin, operationId = "op-gap-before"))

        // Lacuna depois da meia-noite (22:00-24:00 + 00:15-02:00) recusa.
        db.dao().deleteWorkingHours("sun-gap")
        db.dao().saveWorkingHours(WorkingHoursEntity("sun-late", "barber", 7, 22 * 60, 24 * 60))
        db.dao().deleteWorkingHours("mon-early")
        db.dao().saveWorkingHours(WorkingHoursEntity("mon-gap", "barber", 1, 15, 2 * 60))
        assertFalse(store.reserve(AppointmentEntity("gap-after", "client", "barber", "night", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
        assertFalse(store.reschedule("daytime-seed", sun2330, sun2330 + sixtyMin, operationId = "op-gap-after"))
    }

    @Test fun `reserve ending exactly at midnight needs no next day hours and rejects missing day D hours`() = runBlocking {
        val zone = ZoneId.of("America/Sao_Paulo")
        val thirtyMin = 30 * 60_000L
        val sixtyMin = 60 * 60_000L
        db.dao().saveService(ServiceEntity("night60", "Corte + Barba", 60, 7000))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "night60"))

        val sunday = LocalDate.of(2026, 12, 20)
        db.dao().saveWorkingHours(WorkingHoursEntity("sun-only", "barber", 7, 23 * 60 + 30, 24 * 60))
        val sun2330 = LocalDateTime.of(sunday, LocalTime.of(23, 30)).atZone(zone).toInstant().toEpochMilli()
        assertTrue(store.reserve(AppointmentEntity("ends-midnight", "client", "barber", "cut", sun2330, sun2330 + thirtyMin, "CONFIRMED")))
        assertFalse(store.reserve(AppointmentEntity("cross-no-d1", "client", "barber", "night60", sun2330, sun2330 + sixtyMin, "CONFIRMED")))

        // Sem expediente em D (só D+1) também recusa mesmo cruzando para D+1.
        db.dao().deleteWorkingHours("sun-only")
        db.dao().saveWorkingHours(WorkingHoursEntity("mon-only", "barber", 1, 0, 2 * 60))
        assertFalse(store.reserve(AppointmentEntity("no-d", "client", "barber", "night60", sun2330, sun2330 + sixtyMin, "CONFIRMED")))
    }
}
