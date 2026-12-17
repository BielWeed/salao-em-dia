package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A confirmation still waiting to go out must not describe a slot the barber already cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BookingCancelDropsConfirmationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private suspend fun state(id: String) = db.dao().outboxMessage(id)!!.state

    @Test(timeout = 30_000)
    fun `barber cancelling an appointment cancels only that client's pending confirmations`() = runBlocking {
        val dao = db.dao()
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:y", "Y", "client-y", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:x-confirm", "wa:x", "✅ Horário confirmado", "confirm:x-confirm"))
        dao.enqueue(OutboxEntity("reply:x-menu", "wa:x", "menu", "reply:x-menu"))
        dao.enqueue(OutboxEntity("reply:y-confirm", "wa:y", "✅ Horário confirmado", "confirm:y-confirm"))

        assertTrue(BookingStore(db).cancel("a1"))

        assertEquals("CANCELLED", state("reply:x-confirm"))
        assertEquals("PENDING", state("reply:x-menu"))
        assertEquals("PENDING", state("reply:y-confirm"))
    }

    @Test(timeout = 30_000)
    fun `already sent confirmation is left untouched`() = runBlocking {
        val dao = db.dao()
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:x-confirm", "wa:x", "✅ Horário confirmado", "confirm:x-confirm", state = "SENT"))

        assertTrue(BookingStore(db).cancel("a1"))

        assertEquals("SENT", state("reply:x-confirm"))
    }

    @Test(timeout = 30_000)
    fun `barber rescheduling an appointment cancels pending confirmations for that client`() = runBlocking {
        val dao = db.dao()
        val begins = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli() // quarta-feira 10:00 America/Sao_Paulo
        val duration = 30 * 60_000L
        dao.saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
        dao.saveProfessional(ProfessionalEntity("p1", "João"))
        dao.saveClient(ClientEntity("client-x", "Maria", "+5511999999999"))
        dao.saveClient(ClientEntity("client-y", "Carlos", "+5511988888888"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "p1", 3, 9 * 60, 18 * 60))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:y", "Y", "client-y", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", begins, begins + duration, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:x-confirm", "wa:x", "✅ Horário confirmado", "confirm:x-confirm"))
        dao.enqueue(OutboxEntity("reply:x-menu", "wa:x", "menu", "reply:x-menu"))
        dao.enqueue(OutboxEntity("reply:y-confirm", "wa:y", "✅ Horário confirmado", "confirm:y-confirm"))

        val newStart = begins + 60 * 60_000L
        assertTrue(BookingStore(db).reschedule("a1", newStart, newStart + duration))

        assertEquals("CANCELLED", state("reply:x-confirm"))
        assertEquals("PENDING", state("reply:x-menu"))
        assertEquals("PENDING", state("reply:y-confirm"))
    }

    @Test(timeout = 30_000)
    fun `confirmation linked only by conversation_sessions without messaging_bindings is cancelled`() = runBlocking {
        val dao = db.dao()
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = "session:x",
                clientId = "client-x",
                step = "IDLE",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1L,
                bookingKey = "bk-x",
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = "session:y",
                clientId = "client-y",
                step = "IDLE",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1L,
                bookingKey = "bk-y",
            ),
        )
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:x-confirm", "session:x", "✅ Horário confirmado", "confirm:x-confirm"))
        dao.enqueue(OutboxEntity("reply:x-menu", "session:x", "menu", "reply:x-menu"))
        dao.enqueue(OutboxEntity("reply:y-confirm", "session:y", "✅ Horário confirmado", "confirm:y-confirm"))

        assertTrue(BookingStore(db).cancel("a1"))

        assertEquals("CANCELLED", state("reply:x-confirm"))
        assertEquals("PENDING", state("reply:x-menu"))
        assertEquals("PENDING", state("reply:y-confirm"))
    }

    @Test(timeout = 30_000)
    fun `changeClient cancels pending confirmations of the old client and leaves new client untouched`() = runBlocking {
        val dao = db.dao()
        dao.saveClient(ClientEntity("client-old", "Maria", "+5511999999999"))
        dao.saveClient(ClientEntity("client-new", "Carlos", "+5511988888888"))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:old", "Old", "client-old", paused = false, lastSeenAt = 1))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:new", "New", "client-new", paused = false, lastSeenAt = 1))
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = "session:old",
                clientId = "client-old",
                step = "IDLE",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1L,
                bookingKey = "bk-old",
            ),
        )
        dao.insertAppointment(AppointmentEntity("a1", "client-old", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:old-wa-confirm", "wa:old", "✅ Horário confirmado", "confirm:old-wa"))
        dao.enqueue(OutboxEntity("reply:old-session-confirm", "session:old", "✅ Horário confirmado", "confirm:old-session"))
        dao.enqueue(OutboxEntity("reply:old-menu", "wa:old", "menu", "reply:old-menu"))
        dao.enqueue(OutboxEntity("reply:new-wa-confirm", "wa:new", "✅ Horário confirmado", "confirm:new-wa"))

        assertTrue(BookingStore(db).changeClient("a1", "client-new").changed)

        assertEquals("CANCELLED", state("reply:old-wa-confirm"))
        assertEquals("CANCELLED", state("reply:old-session-confirm"))
        assertEquals("PENDING", state("reply:old-menu"))
        assertEquals("PENDING", state("reply:new-wa-confirm"))

        // Trocar para o mesmo cliente (no-op) não cancela confirmação pendente do cliente atual.
        assertTrue(BookingStore(db).changeClient("a1", "client-new").changed)
        assertEquals("PENDING", state("reply:new-wa-confirm"))
    }
}
