package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.SendResult
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
        dao.saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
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

    @Test(timeout = 30_000)
    fun `cancelling appointment A of a client keeps appointment B confirmation pending and still cancels legacy key`() = runBlocking {
        val dao = db.dao()
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a2", "client-x", "p1", "s1", 3_000, 4_000, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a10", "client-x", "p1", "s1", 5_000, 6_000, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a_1", "client-x", "p1", "s1", 7_000, 8_000, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a21", "client-x", "p1", "s1", 9_000, 10_000, "CONFIRMED"))

        dao.enqueue(OutboxEntity("reply:a1", "wa:x", "✅ Horário A", "confirm:ev-a1|a:a1"))
        dao.enqueue(OutboxEntity("reply:a2", "wa:x", "✅ Horário B", "confirm:ev-a2|a:a2"))
        dao.enqueue(OutboxEntity("reply:a10", "wa:x", "✅ Horário A10", "confirm:ev-a10|a:a10"))
        dao.enqueue(OutboxEntity("reply:a21", "wa:x", "✅ Horário A21", "confirm:ev-a21|a:a21"))
        dao.enqueue(OutboxEntity("reply:legacy", "wa:x", "✅ Horário legado", "confirm:ev-legacy"))

        assertTrue(BookingStore(db).cancel("a1"))

        assertEquals("CANCELLED", state("reply:a1"))
        assertEquals("CANCELLED", state("reply:legacy"))
        assertEquals("PENDING", state("reply:a2"))
        assertEquals("PENDING", state("reply:a10"))
        assertEquals("PENDING", state("reply:a21"))

        // ID com '_' não pode atuar como coringa de SQL LIKE e cancelar "a21".
        assertTrue(BookingStore(db).cancel("a_1"))
        assertEquals("PENDING", state("reply:a21"))
        assertEquals("PENDING", state("reply:a2"))
    }

    @Test(timeout = 30_000)
    fun `reschedule and changeClient of appointment A keep appointment B confirmation pending and cancel A uncertain`() = runBlocking {
        val dao = db.dao()
        val begins = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli() // quarta-feira 10:00 America/Sao_Paulo
        val duration = 30 * 60_000L
        dao.saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
        dao.saveProfessional(ProfessionalEntity("p1", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        dao.saveClient(ClientEntity("client-x", "Maria", "+5511999999999"))
        dao.saveClient(ClientEntity("client-y", "Carlos", "+5511988888888"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "p1", 3, 9 * 60, 18 * 60))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", begins, begins + duration, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a2", "client-x", "p1", "s1", begins + 2 * duration, begins + 3 * duration, "CONFIRMED"))

        dao.enqueue(OutboxEntity("reply:a1-p", "wa:x", "✅ A pendente", "confirm:ev-a1-p|a:a1", state = "PENDING"))
        dao.enqueue(OutboxEntity("reply:a1-u", "wa:x", "✅ A incerto", "confirm:ev-a1-u|a:a1", state = "UNCERTAIN", attempts = 1))
        dao.enqueue(OutboxEntity("reply:a2-p", "wa:x", "✅ B pendente", "confirm:ev-a2-p|a:a2", state = "PENDING"))

        val newStart = begins + 4 * duration
        assertTrue(BookingStore(db).reschedule("a1", newStart, newStart + duration))
        assertEquals("CANCELLED", state("reply:a1-p"))
        assertEquals("CANCELLED", state("reply:a1-u"))
        assertEquals("PENDING", state("reply:a2-p"))

        dao.enqueue(OutboxEntity("reply:a1-cc-p", "wa:x", "✅ A troca pendente", "confirm:ev-a1-cc-p|a:a1", state = "PENDING"))
        dao.enqueue(OutboxEntity("reply:a1-cc-u", "wa:x", "✅ A troca incerto", "confirm:ev-a1-cc-u|a:a1", state = "UNCERTAIN", attempts = 1))

        assertTrue(BookingStore(db).changeClient("a1", "client-y").changed)
        assertEquals("CANCELLED", state("reply:a1-cc-p"))
        assertEquals("CANCELLED", state("reply:a1-cc-u"))
        assertEquals("PENDING", state("reply:a2-p"))
    }

    @Test(timeout = 30_000)
    fun `coordinator tags two bookings of same client so cancelling A preserves B confirmation`() = runBlocking {
        val dao = db.dao()
        val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli() // quarta-feira 09:00 America/Sao_Paulo
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
        dao.saveProfessional(ProfessionalEntity("p1", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        dao.saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "s1"))
        dao.saveClient(ClientEntity("client-x", "Maria", "+5511999999999"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "p1", 3, 9 * 60, 18 * 60))
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "Maria", "client-x", paused = false, lastSeenAt = now))

        val coordinator = PersistentConversationCoordinator(db)
        var seq = 0
        suspend fun send(text: String) = coordinator.process("ev-${seq++}", "wa:x", "client-x", text, now)

        val first = listOf("oi", "1", "1", "1", "1", "1", "1").map { send(it) }.last()
        assertEquals(Step.COMPLETE, first.session.step)
        val bookingA = requireNotNull(first.bookingId)
        val outboxA = requireNotNull(first.outboxId)

        val second = listOf("menu", "1", "1", "1", "1", "1", "1").map { send(it) }.last()
        assertEquals(Step.COMPLETE, second.session.step)
        val bookingB = requireNotNull(second.bookingId)
        val outboxB = requireNotNull(second.outboxId)
        assertNotEquals(bookingA, bookingB)
        assertTrue(dao.outboxMessage(outboxA)!!.deduplicationKey.endsWith("|a:$bookingA"))
        assertTrue(dao.outboxMessage(outboxB)!!.deduplicationKey.endsWith("|a:$bookingB"))

        assertTrue(BookingStore(db).cancel(bookingA))

        assertEquals("CANCELLED", state(outboxA))
        assertEquals("PENDING", state(outboxB))
    }

    @Test(timeout = 30_000)
    fun `uncertain confirmation cancelled while send returns Unavailable stays cancelled and never retries`() = runBlocking {
        val dao = db.dao()
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a2", "client-x", "p1", "s1", 3_000, 4_000, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:a1", "wa:x", "✅ Horário confirmado", "confirm:ev-a1|a:a1"))
        dao.enqueue(OutboxEntity("reply:a2", "wa:x", "✅ Outro horário", "confirm:ev-a2|a:a2", state = "UNCERTAIN", attempts = 1))

        var clock = 1_000L
        var sendCalls = 0
        val racingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sendCalls++
                assertEquals("UNCERTAIN", state("reply:a1"))
                assertTrue(BookingStore(db).cancel("a1"))
                assertEquals("CANCELLED", state("reply:a1"))
                assertEquals("UNCERTAIN", state("reply:a2"))
                return SendResult.Unavailable("Notificação indisponível")
            }
        }
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = racingAdapter,
            pauseGate = { false },
            retryUnavailable = true,
            now = { clock },
        )

        assertTrue(dispatcher.dispatch("reply:a1") is SendResult.Unavailable)
        assertEquals("CANCELLED", state("reply:a1"))
        assertEquals("UNCERTAIN", state("reply:a2"))

        // Mesmo após o prazo de backoff, o retry não reenvia a confirmação cancelada.
        clock += 10_000L
        assertNull(dispatcher.dispatch("reply:a1"))
        assertEquals(1, sendCalls)
        assertEquals("CANCELLED", state("reply:a1"))
    }

    @Test(timeout = 30_000)
    fun `cancellation after claimOutbox and before adapter send prevents sending completely`() = runBlocking {
        val dao = db.dao()
        dao.saveMessagingBinding(MessagingBindingEntity("wa:x", "X", "client-x", paused = false, lastSeenAt = 1))
        dao.insertAppointment(AppointmentEntity("a1", "client-x", "p1", "s1", 1_000, 2_000, "CONFIRMED"))
        dao.enqueue(OutboxEntity("reply:a1", "wa:x", "✅ Horário confirmado", "confirm:ev-pre|a:a1"))

        val fake = FakeMessagingAdapter()
        var gateChecks = 0
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = fake,
            pauseGate = { false },
            retryUnavailable = true,
            deferGate = {
                if (++gateChecks == 2) {
                    assertEquals("UNCERTAIN", state("reply:a1"))
                    assertTrue(BookingStore(db).cancel("a1"))
                }
                false
            },
        )

        assertNull(dispatcher.dispatch("reply:a1"))
        assertEquals(2, gateChecks)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", state("reply:a1"))
    }
}
