package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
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
        assertEquals(booking(), db.dao().appointment("booking"))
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
        assertEquals(13, document.getInt("databaseVersion"))
        assertEquals(1, document.getJSONObject("tables").getJSONArray("reminders").length())
        assertEquals(1, document.getJSONObject("tables").getJSONArray("local_audit_events").length())
        LocalDataTransfer(db).restoreJson(backup)
        assertNotNull(db.dao().appointment("booking"))
        assertTrue(db.dao().reminders().first().isEmpty())
        assertTrue(db.dao().auditEvents().first().isEmpty())
    }

    @Test fun `display reminders prioritizes pending work and bounds loaded rows`() = runBlocking {
        bookings.reserve(booking())
        repeat(120) { index ->
            db.dao().insertReminder(ReminderEntity("done-$index", "booking", now + index + 1, "DONE", "done-$index"))
        }
        db.dao().insertReminder(ReminderEntity("pending-later", "booking", start - 1, "PENDING", "later"))
        db.dao().insertReminder(ReminderEntity("pending-first", "booking", start - 2, "PENDING", "first"))
        val displayed = db.dao().displayReminders().first()
        assertEquals(101, displayed.size)
        assertEquals(listOf("pending-first", "pending-later"), displayed.take(2).map { it.id })
        assertEquals("done-0", displayed[2].id)
        assertEquals(122, db.dao().reminders().first().size)
    }
}
