package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.history.reminderRequestKey
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalHistoryTest {
    private lateinit var db: AppDatabase
    private lateinit var bookings: BookingStore
    private lateinit var reminders: ReminderStore
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val start = now + 3600000
    private fun booking(id: String = "booking") = AppointmentEntity(id, "client", "barber", "cut", start, start + 1800000, "CONFIRMED")
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bookings = BookingStore(db) { now }
        reminders = ReminderStore(db)
        db.dao().saveClient(ClientEntity("client", "Private Name", "+5511999999999"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }
    @After fun teardown() { db.close() }

    @Test fun `booking cancellation and rescheduling audit are stable and idempotent`() = runBlocking {
        assertTrue(bookings.reserve(booking()))
        assertTrue(bookings.reserve(booking()))
        assertTrue(bookings.reschedule("booking", start + 1800000, start + 3600000, "change"))
        assertTrue(bookings.reschedule("booking", start + 1800000, start + 3600000, "change"))
        assertTrue(bookings.cancel("booking"))
        assertTrue(bookings.cancel("booking"))
        val audit = db.dao().auditEvents().first()
        assertEquals(3, audit.size)
        assertEquals(setOf("BOOKED", "CANCELLED", "RESCHEDULED"), audit.map { it.kind }.toSet())
        assertTrue(audit.all { it.appointmentId == "booking" && it.occurredAt == now })
        assertEquals(3, audit.map { it.id }.toSet().size)
        assertFalse(audit.toString().contains("Private Name"))
        assertFalse(audit.toString().contains("5511999999999"))
    }

    @Test fun `reminder creation is idempotent and changed payload never reuses key`() = runBlocking {
        bookings.reserve(booking())
        val first = reminders.create("booking", start - 60000, "request", now)
        assertNotNull(first)
        assertEquals(first, reminders.create("booking", start - 60000, "request", now))
        assertNull(reminders.create("booking", start - 120000, "request", now))
        assertNull(reminders.create("other", start - 60000, "request", now))
        assertEquals(1, db.dao().reminders().first().size)
    }

    @Test fun `reminder bounds reject orphan past due and cancelled bookings`() = runBlocking {
        bookings.reserve(booking())
        assertNull(reminders.create("missing", start - 1, "missing", now))
        assertNull(reminders.create("booking", now, "now", now))
        assertNull(reminders.create("booking", start + 1, "late", now))
        assertNull(reminders.create("booking", start - 1, "past-booking", start + 1))
        assertNull(reminders.create("booking", start - 1, " ", now))
        assertNull(reminders.create("booking", start - 1, "x".repeat(129), now))
        assertNotNull(reminders.create("booking", start, "boundary", now))
        bookings.cancel("booking")
        assertNull(reminders.create("booking", start - 1, "cancelled", now))
    }

    @Test fun `terminal reminder transitions are idempotent and never revive`() = runBlocking {
        bookings.reserve(booking())
        val done = reminders.create("booking", start - 60000, "done", now)
        assertNotNull(done)
        assertTrue(reminders.markDone(done!!.id))
        assertTrue(reminders.markDone(done.id))
        assertFalse(reminders.cancel(done.id))
        assertEquals("DONE", reminders.create("booking", start - 60000, "done", now)!!.status)
        val cancelled = reminders.create("booking", start - 120000, "cancel", now)!!
        assertTrue(reminders.cancel(cancelled.id))
        assertTrue(reminders.cancel(cancelled.id))
        assertFalse(reminders.markDone(cancelled.id))
        assertEquals("CANCELLED", reminders.create("booking", start - 120000, "cancel", now)!!.status)
        assertFalse(reminders.markDone("missing"))
    }

    @Test fun `booking changes cancel pending reminders while preserving completed evidence`() = runBlocking {
        bookings.reserve(booking())
        val done = reminders.create("booking", start - 60000, "done", now)!!
        reminders.markDone(done.id)
        val pending = reminders.create("booking", start - 120000, "pending", now)!!
        assertTrue(bookings.reschedule("booking", start + 1800000, start + 3600000, "change"))
        assertEquals("CANCELLED", db.dao().reminder(pending.id)!!.status)
        assertEquals("DONE", db.dao().reminder(done.id)!!.status)
        val next = reminders.create("booking", start + 60000, "next", now)!!
        assertTrue(bookings.cancel("booking"))
        assertEquals("CANCELLED", db.dao().reminder(next.id)!!.status)
        assertEquals("DONE", db.dao().reminder(done.id)!!.status)
    }

    @Test fun `audit failure rolls back booking changes reminder cancellations and operation key`() = runBlocking {
        fun rejectAudit() = db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_audit BEFORE INSERT ON local_audit_events BEGIN SELECT RAISE(ABORT,'test audit failure'); END")
        rejectAudit()
        try { bookings.reserve(booking()); fail("Expected reserve rollback") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertNull(db.dao().appointment("booking"))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_audit")
        bookings.reserve(booking())
        val pending = reminders.create("booking", start - 1, "pending", now)!!
        rejectAudit()
        try { bookings.cancel("booking"); fail("Expected cancel rollback") }
        catch (_: android.database.sqlite.SQLiteException) { }
        try { bookings.reschedule("booking", start + 1800000, start + 3600000, "change"); fail("Expected reschedule rollback") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals(booking().copy(priceCents = 1990L), db.dao().appointment("booking"))
        assertEquals("PENDING", db.dao().reminder(pending.id)!!.status)
        assertNull(db.dao().bookingOperation("change"))
        assertEquals(1, db.dao().auditEvents().first().size)
    }

    @Test fun `concurrent requests create one reminder and foreign key rejects orphan records`() = runBlocking {
        bookings.reserve(booking())
        val values = (1..10).map { async { reminders.create("booking", start - 1, "same", now) } }.awaitAll()
        assertTrue(values.all { it != null })
        assertEquals(1, values.map { it!!.id }.toSet().size)
        assertEquals(1, db.dao().reminders().first().size)
        try {
            db.dao().insertReminder(ReminderEntity("orphan", "missing", start - 1, "PENDING", "orphan"))
            fail("Expected real SQLite foreign key enforcement")
        } catch (_: android.database.sqlite.SQLiteConstraintException) { }
    }

    @Test fun `backup exports history but restore does not reactivate reminders or import audit`() = runBlocking {
        bookings.reserve(booking())
        assertNotNull(reminders.create("booking", start - 1, "pending", now))
        val backup = LocalDataTransfer(db).exportJson()
        val document = JSONObject(backup)
        assertEquals(15, document.getInt("databaseVersion"))
        val reminderRows = document.getJSONObject("tables").getJSONArray("reminders")
        assertEquals(1, reminderRows.length())
        assertEquals(start, reminderRows.getJSONObject(0).getLong("appointmentStartsAtEpochMs"))
        assertTrue(document.getJSONObject("tables").has("local_audit_events"))
        assertEquals(0, document.getJSONObject("tables").getJSONArray("local_audit_events").length())
        LocalDataTransfer(db).restoreJson(backup)
        assertNotNull(db.dao().appointment("booking"))
        assertTrue(db.dao().reminders().first().isEmpty())
        assertTrue(db.dao().auditEvents().first().isEmpty())
    }

    @Test fun `display reminders prioritizes pending work and bounds loaded rows`() = runBlocking {
        bookings.reserve(booking())
        repeat(120) { index ->
            val status = if (index % 2 == 0) "DONE" else "CANCELLED"
            db.dao().insertReminder(ReminderEntity("finished-$index", "booking", now + index + 1, status, "finished-$index"))
        }
        db.dao().insertReminder(ReminderEntity("pending-later", "booking", start - 1, "PENDING", "later"))
        db.dao().insertReminder(ReminderEntity("pending-first", "booking", start - 2, "PENDING", "first"))
        val displayed = db.dao().displayReminders().first()
        assertEquals(101, displayed.size)
        assertEquals(listOf("pending-first", "pending-later"), displayed.take(2).map { it.id })
        val finishedDisplayed = displayed.drop(2)
        assertEquals(listOf("finished-119", "finished-118", "finished-117"), finishedDisplayed.take(3).map { it.id })
        assertEquals("finished-21", finishedDisplayed.last().id)
        assertTrue(finishedDisplayed.none { it.id == "finished-0" })
        assertEquals(122, db.dao().reminders().first().size)
    }

    @Test fun `changing client cancels pending reminder and allows creating same due reminder for new client without rewriting old keys`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-2", "João", "+5511988888888"))
        assertTrue(bookings.reserve(booking("a1")))
        assertTrue(
            bookings.reserve(
                AppointmentEntity("a2", "client", "barber", "cut", start + 1_800_000L, start + 3_600_000L, "CONFIRMED"),
            ),
        )

        // 1) Lembretes novos criados via ReminderStore (chave escopada por cliente):
        val dueDone = start - 60_000L
        val duePending = start - 120_000L
        val keyDone = reminderRequestKey("a1", dueDone)
        val keyPending = reminderRequestKey("a1", duePending)

        val mariaDone = reminders.create("a1", dueDone, keyDone, now)!!
        assertTrue(reminders.markDone(mariaDone.id))
        val mariaPending = reminders.create("a1", duePending, keyPending, now)!!

        assertEquals("client", reminderClientIdFromRequestKey(mariaDone.requestKey))
        assertEquals("client", reminderClientIdFromRequestKey(mariaPending.requestKey))

        val transfer = bookings.changeClient("a1", "client-2")
        assertTrue(transfer.changed)
        assertTrue(transfer.cancelledPendingReminder)
        assertEquals(1, transfer.cancelledPendingReminders)

        val storedMariaDone = db.dao().reminder(mariaDone.id)!!
        val storedMariaPending = db.dao().reminder(mariaPending.id)!!
        assertEquals("DONE", storedMariaDone.status)
        assertEquals("CANCELLED", storedMariaPending.status)
        assertEquals(mariaDone.requestKey, storedMariaDone.requestKey)
        assertEquals(mariaPending.requestKey, storedMariaPending.requestKey)

        // Mesmo horário/chave lógica agora funciona para João sem colidir no índice único.
        val joaoForDoneDue = reminders.create("a1", dueDone, keyDone, now)!!
        val joaoForPendingDue = reminders.create("a1", duePending, keyPending, now)!!
        assertEquals("PENDING", joaoForDoneDue.status)
        assertEquals("PENDING", joaoForPendingDue.status)
        assertNotEquals(mariaDone.id, joaoForDoneDue.id)
        assertNotEquals(mariaPending.id, joaoForPendingDue.id)
        assertNotEquals(mariaDone.requestKey, joaoForDoneDue.requestKey)
        assertNotEquals(mariaPending.requestKey, joaoForPendingDue.requestKey)
        assertEquals("client-2", reminderClientIdFromRequestKey(joaoForDoneDue.requestKey))
        assertEquals("client-2", reminderClientIdFromRequestKey(joaoForPendingDue.requestKey))
        // Idempotência mantida para João.
        assertEquals(joaoForDoneDue, reminders.create("a1", dueDone, keyDone, now))

        // 2) Lembretes legados (chave antiga sem clientId) não são reescritos e não bloqueiam o novo cliente.
        val a2Start = start + 1_800_000L
        val a2DueDone = a2Start - 60_000L
        val a2DuePending = a2Start - 120_000L
        val legacyKeyDone = reminderRequestKey("a2", a2DueDone)
        val legacyKeyPending = reminderRequestKey("a2", a2DuePending)
        db.dao().insertReminder(ReminderEntity("legacy-done", "a2", a2DueDone, "DONE", legacyKeyDone))
        db.dao().insertReminder(ReminderEntity("legacy-pending", "a2", a2DuePending, "PENDING", legacyKeyPending))

        // Enquanto ainda pertence a Maria, o legado pendente evita duplicata.
        assertEquals("legacy-pending", reminders.create("a2", a2DuePending, legacyKeyPending, now)?.id)

        val transferA2 = bookings.changeClient("a2", "client-2")
        assertTrue(transferA2.changed)
        assertEquals(1, transferA2.cancelledPendingReminders)
        assertEquals("CANCELLED", db.dao().reminder("legacy-pending")?.status)
        assertEquals(legacyKeyDone, db.dao().reminder("legacy-done")?.requestKey)
        assertEquals(legacyKeyPending, db.dao().reminder("legacy-pending")?.requestKey)

        val joaoAfterLegacyDone = reminders.create("a2", a2DueDone, legacyKeyDone, now)!!
        val joaoAfterLegacyPending = reminders.create("a2", a2DuePending, legacyKeyPending, now)!!
        assertEquals("PENDING", joaoAfterLegacyDone.status)
        assertEquals("PENDING", joaoAfterLegacyPending.status)
        assertEquals("client-2", reminderClientIdFromRequestKey(joaoAfterLegacyDone.requestKey))
        assertEquals("client-2", reminderClientIdFromRequestKey(joaoAfterLegacyPending.requestKey))
        assertEquals(legacyKeyDone, db.dao().reminder("legacy-done")?.requestKey)
        assertEquals(legacyKeyPending, db.dao().reminder("legacy-pending")?.requestKey)
    }

    @Test fun `rescheduling cancels pending reminder and allows recreating at same due time without duplicating`() = runBlocking {
        // Quarta-feira: expediente 09:00..18:00 em America/Sao_Paulo; now = 09:00.
        val start15 = now + 6 * 3_600_000L
        val start1430 = start15 - 1_800_000L
        val due14 = start15 - 3_600_000L // 1h antes de 15:00 e 30 min antes de 14:30
        val keyA1 = reminderRequestKey("a1", due14)

        assertTrue(
            bookings.reserve(
                AppointmentEntity("a1", "client", "barber", "cut", start15, start15 + 1_800_000L, "CONFIRMED"),
            ),
        )
        val original = reminders.create("a1", due14, keyA1, now)!!
        assertEquals("PENDING", original.status)
        assertTrue(original.requestKey.length <= 128)
        assertEquals("client", reminderClientIdFromRequestKey(original.requestKey))

        // Remarca de 15:00 para 14:30: lembrete anterior vira CANCELLED.
        assertTrue(bookings.reschedule("a1", start1430, start1430 + 1_800_000L, "reschedule-1430"))
        assertEquals("CANCELLED", db.dao().reminder(original.id)?.status)

        // Recriar "30 min antes" (mesmo vencimento 14:00) cria um lembrete PENDING novo com chave distinta.
        val recreated = reminders.create("a1", due14, keyA1, now)!!
        assertEquals("PENDING", recreated.status)
        assertNotEquals(original.id, recreated.id)
        assertNotEquals(original.requestKey, recreated.requestKey)
        assertTrue(recreated.requestKey.length <= 128)
        assertEquals("client", reminderClientIdFromRequestKey(recreated.requestKey))

        // Repetir o mesmo pedido pendente não duplica.
        assertEquals(recreated, reminders.create("a1", due14, keyA1, now))
        assertEquals(2, db.dao().reminders().first().size)

        // Compatibilidade com chave legada sem startsAtEpochMs (v1): pendente ainda deduplica; após remarcar, permite recriar.
        val start16 = now + 7 * 3_600_000L
        val start1530 = start16 - 1_800_000L
        val due15 = start16 - 3_600_000L
        val keyA2 = reminderRequestKey("a2", due15)
        val legacyClientScopedKey = scopedReminderRequestKey(keyA2, "client")
        assertTrue(
            bookings.reserve(
                AppointmentEntity("a2", "client", "barber", "cut", start16, start16 + 1_800_000L, "CONFIRMED"),
            ),
        )
        db.dao().insertReminder(ReminderEntity("legacy-v1", "a2", due15, "PENDING", legacyClientScopedKey))
        assertEquals("legacy-v1", reminders.create("a2", due15, keyA2, now)?.id)

        assertTrue(bookings.reschedule("a2", start1530, start1530 + 1_800_000L, "reschedule-1530"))
        assertEquals("CANCELLED", db.dao().reminder("legacy-v1")?.status)
        assertEquals(legacyClientScopedKey, db.dao().reminder("legacy-v1")?.requestKey)

        val recreatedFromLegacy = reminders.create("a2", due15, keyA2, now)!!
        assertEquals("PENDING", recreatedFromLegacy.status)
        assertNotEquals("legacy-v1", recreatedFromLegacy.id)
        assertTrue(recreatedFromLegacy.requestKey.length <= 128)
        assertEquals("client", reminderClientIdFromRequestKey(recreatedFromLegacy.requestKey))
        assertEquals(recreatedFromLegacy, reminders.create("a2", due15, keyA2, now))

        // clientId longo continua respeitando o teto de 128 caracteres após remarcar.
        val longClientId = "cli-" + "x".repeat(95)
        db.dao().saveClient(ClientEntity(longClientId, "Cliente Longo", ""))
        val start17 = now + 8 * 3_600_000L
        val start1630 = start17 - 1_800_000L
        val due16 = start17 - 3_600_000L
        val keyA3 = reminderRequestKey("a3", due16)
        assertTrue(
            bookings.reserve(
                AppointmentEntity("a3", longClientId, "barber", "cut", start17, start17 + 1_800_000L, "CONFIRMED"),
            ),
        )
        val longOriginal = reminders.create("a3", due16, keyA3, now)!!
        assertTrue(longOriginal.requestKey.length <= 128)
        assertTrue(bookings.reschedule("a3", start1630, start1630 + 1_800_000L, "reschedule-1630"))
        val longRecreated = reminders.create("a3", due16, keyA3, now)!!
        assertEquals("PENDING", longRecreated.status)
        assertNotEquals(longOriginal.id, longRecreated.id)
        assertTrue(longRecreated.requestKey.length <= 128)
        assertEquals(longRecreated, reminders.create("a3", due16, keyA3, now))
    }

    @Test fun `reminder stores original appointment start time and preserves it on done and cancelled reminders after reschedule`() = runBlocking {
        val originalStart = now + 4 * 3_600_000L
        val rescheduledStart = now + 6 * 3_600_000L
        assertTrue(
            bookings.reserve(
                AppointmentEntity("apt-rem", "client", "barber", "cut", originalStart, originalStart + 1_800_000L, "CONFIRMED"),
            ),
        )

        val doneReminder = reminders.create("apt-rem", originalStart - 3_600_000L, "rem-done", now)!!
        assertEquals(originalStart, doneReminder.appointmentStartsAtEpochMs)
        assertTrue(reminders.markDone(doneReminder.id))

        val cancelledReminder = reminders.create("apt-rem", originalStart - 1_800_000L, "rem-cancel", now)!!
        assertEquals(originalStart, cancelledReminder.appointmentStartsAtEpochMs)

        assertTrue(bookings.reschedule("apt-rem", rescheduledStart, rescheduledStart + 1_800_000L, "resched-rem"))

        val storedDone = requireNotNull(db.dao().reminder(doneReminder.id))
        val storedCancelled = requireNotNull(db.dao().reminder(cancelledReminder.id))
        assertEquals("DONE", storedDone.status)
        assertEquals(originalStart, storedDone.appointmentStartsAtEpochMs)
        assertEquals("CANCELLED", storedCancelled.status)
        assertEquals(originalStart, storedCancelled.appointmentStartsAtEpochMs)

        // Novo lembrete criado depois da remarcação guarda o horário novo.
        val newReminder = reminders.create("apt-rem", rescheduledStart - 1_800_000L, "rem-new", now)!!
        assertEquals(rescheduledStart, newReminder.appointmentStartsAtEpochMs)
    }

    @Test fun `reminder asked for a start time the robot already moved is not created, and the right start still is`() = runBlocking {
        assertTrue(bookings.reserve(booking()))
        val dueFor10 = start - 1_800_000L // "30 min antes" do horário que a tela mostrava
        val key = reminderRequestKey("booking", dueFor10)
        // O robô remarca para mais tarde um instante antes do toque do dono.
        val later = start + 3 * 3_600_000L
        assertTrue(bookings.reschedule("booking", later, later + 1_800_000L, "robot-moved-it"))

        assertNull(reminders.create("booking", dueFor10, key, now, expectedStartsAtEpochMs = start))
        assertTrue("nenhum lembrete com vencimento velho foi gravado", db.dao().reminders().first().isEmpty())

        // Com o horário certo, o lembrete nasce guardando o horário novo.
        val right = reminders.create("booking", later - 1_800_000L, reminderRequestKey("booking", later - 1_800_000L), now, expectedStartsAtEpochMs = later)!!
        assertEquals("PENDING", right.status)
        assertEquals(later, right.appointmentStartsAtEpochMs)
        // Repetir o mesmo toque (mesmo horário esperado) devolve o mesmo lembrete, sem duplicar.
        assertEquals(right, reminders.create("booking", later - 1_800_000L, reminderRequestKey("booking", later - 1_800_000L), now, expectedStartsAtEpochMs = later))
        assertEquals(1, db.dao().reminders().first().size)
        // Agendamento que já foi cancelado também não ganha lembrete, com ou sem horário esperado.
        assertTrue(bookings.cancel("booking"))
        assertNull(reminders.create("booking", later - 600_000L, "after-cancel", now, expectedStartsAtEpochMs = later))
    }
}
