package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.Clock
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BookingCatalogTest {
    private lateinit var db: AppDatabase
    private lateinit var store: BookingStore
    private val start = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
    private val halfHour = 30 * 60_000L
    private fun booking(id: String = "a", at: Long = start) = AppointmentEntity(id, "client", "barber", "cut", at, at + halfHour, "CONFIRMED")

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

    @Test fun `missing catalog fails closed`() = runBlocking {
        assertFalse(store.reserve(booking().copy(serviceId = "unknown")))
        assertFalse(store.reserve(booking().copy(professionalId = "unknown")))
        assertFalse(store.reserve(booking().copy(clientId = "unknown")))
    }
    @Test fun `duration must match configured service`() = runBlocking {
        assertFalse(store.reserve(booking().copy(endsAtEpochMs = start + 1)))
    }
    @Test fun `reschedule preserves booked duration after catalog edit`() = runBlocking {
        assertTrue(store.reserve(booking()))
        db.dao().saveService(ServiceEntity("cut", "Corte", 60, 2990))
        assertTrue(store.reschedule("a", start + halfHour, start + 2 * halfHour))
        assertEquals(halfHour, db.dao().appointment("a")!!.let { it.endsAtEpochMs - it.startsAtEpochMs })
        assertFalse(store.reschedule("a", start + 2 * halfHour, start + 4 * halfHour))
    }
    @Test fun `outside working hours rejected`() = runBlocking {
        assertFalse(store.reserve(booking(at = Instant.parse("2026-09-16T10:00:00Z").toEpochMilli())))
    }
    @Test fun `blocked period and inactive professional rejected`() = runBlocking {
        db.dao().saveTimeBlock(TimeBlockEntity("lunch", "barber", start, start + halfHour, "Intervalo"))
        assertFalse(store.reserve(booking()))
        db.dao().deleteTimeBlock("lunch")
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        assertFalse(store.reserve(booking()))
    }
    @Test fun `cancel releases interval and repeat cancellation succeeds`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertTrue(store.cancel("a"))
        assertTrue(store.cancel("a"))
        assertTrue(store.reserve(booking("b")))
        assertFalse(store.reserve(booking()))
    }
    @Test fun `failed reschedule preserves original appointment`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertTrue(store.reserve(booking("b", start + halfHour)))
        assertFalse(store.reschedule("a", start + halfHour, start + 2 * halfHour))
        assertEquals(start, db.dao().appointment("a")!!.startsAtEpochMs)
    }
    @Test fun `reschedule is atomic and identical retry succeeds`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertTrue(store.reschedule("a", start + halfHour, start + 2 * halfHour, "op-retry"))
        assertTrue(store.reschedule("a", start + halfHour, start + 2 * halfHour, "op-retry"))
        assertTrue(store.reserve(booking("b")))
        assertEquals(2, db.dao().appointments().first().size)
    }
    @Test fun `same id with another booking is refused`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertFalse(store.reserve(booking(at = start + halfHour)))
    }
    @Test fun `delayed retry cannot undo a later reschedule`() = runBlocking {
        assertTrue(store.reserve(booking()))
        assertTrue(store.reschedule("a", start + halfHour, start + 2 * halfHour, "first"))
        assertTrue(store.reschedule("a", start + 2 * halfHour, start + 3 * halfHour, "second"))
        assertTrue(store.reschedule("a", start + halfHour, start + 2 * halfHour, "first"))
        assertEquals(start + 2 * halfHour, db.dao().appointment("a")!!.startsAtEpochMs)
        assertFalse(store.reschedule("a", start, start + halfHour, "first"))
    }
    @Test fun `repository lists future bookings for only requested client`() = runBlocking {
        val repo = RoomAppointmentRepository(db, Clock.fixed(Instant.ofEpochMilli(start), ZoneOffset.UTC))
        assertTrue(repo.reserve(com.barberflow.app.domain.Appointment("a", "client", "barber", "cut", Instant.ofEpochMilli(start), Instant.ofEpochMilli(start + halfHour))))
        assertEquals(listOf("a"), repo.upcoming("client").map { it.id })
        assertTrue(repo.upcoming("another").isEmpty())
        assertTrue(repo.cancel("a"))
        assertTrue(repo.upcoming("client").isEmpty())
    }
    @Test fun `reserve refuses unlinked professional-service pair while reschedule stays allowed after unlinking`() = runBlocking {
        db.dao().saveService(ServiceEntity("color", "Coloração", 30, 8990))
        assertFalse(store.reserve(booking("unlinked").copy(serviceId = "color")))
        assertNull(db.dao().appointment("unlinked"))

        assertTrue(store.reserve(booking("existing")))
        replaceServicesForProfessional(db, "barber", emptyList())
        assertFalse(store.reserve(booking("after-unlink", start + halfHour)))
        assertTrue(store.reschedule("existing", start + 2 * halfHour, start + 3 * halfHour, "keep-reschedulable"))
        assertEquals(start + 2 * halfHour, db.dao().appointment("existing")!!.startsAtEpochMs)
    }
}
