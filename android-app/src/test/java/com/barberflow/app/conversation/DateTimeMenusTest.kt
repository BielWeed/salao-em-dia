package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** RED first: numbered day and slot menus replace typed date/time prompts; deduplicated texts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DateTimeMenusTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "dtmenus.db").build()
    private suspend fun send(text: String, at: Long = now) = PersistentConversationCoordinator(db).process("d${event++}", "chat", "client", text, at)
    private fun booking(id: String, hour: Int) = AppointmentEntity(id, "client", "barber-private", "service-private", now + hour * 3600000, now + hour * 3600000 + 1800000, "CONFIRMED")
    @Before fun setup() = runBlocking {
        context.deleteDatabase("dtmenus.db")
        db = open()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("service-private", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber-private", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber-private", "service-private"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "service-private"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber-private", 3, 540, 1080))
    }
    @After fun cleanup() { db.close(); context.deleteDatabase("dtmenus.db") }
    private suspend fun reachDateMenu(): ProcessResult {
        send("oi"); send("1"); send("1")
        return send("1")
    }

    @Test fun `date step offers numbered working days only and completes by numbers`() = runBlocking {
        val dateMenu = reachDateMenu()
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
        assertTrue(dateMenu.reply!!.contains("Responda com o *número* do dia."))
        assertTrue(dateMenu.reply!!.contains("0️⃣ Menu principal"))
        assertFalse(dateMenu.reply!!.contains("Informe a data (DD/MM"))
        assertFalse(dateMenu.reply!!.contains("17/09"))
        assertFalse(dateMenu.reply!!.contains("23/09"))
        val slots = send("1")
        assertTrue(slots.reply!!.contains("*🌅 Manhã*"))
        assertTrue(slots.reply!!.contains("1️⃣ 09:30"))
        assertTrue(slots.reply!!.contains("2️⃣ 10:00"))
        assertTrue(slots.reply!!.contains("*☀️ Tarde*"))
        assertTrue(slots.reply!!.contains("8️⃣ 13:00"))
        assertTrue(slots.reply!!.contains("9️⃣ Ver mais horários"))
        assertTrue(slots.reply!!.contains("🔟 Voltar"))
        assertFalse(slots.reply!!.contains("*11.*"))
        assertFalse(slots.reply!!.contains("1️⃣ 09:00"))
        assertFalse(slots.reply!!.contains("13:30"))
        val review = send("1")
        assertTrue(review.reply!!.contains("*Serviço:* Corte"))
        assertTrue(review.reply!!.contains("09:30"))
        val done = send("1")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals(now + 1800000, db.dao().upcoming("client", now).first().startsAtEpochMs)
    }

    @Test fun `typed date and time are refused and numbered options complete the booking`() = runBlocking {
        reachDateMenu()
        val refusedDate = send("16/09")
        assertEquals(Step.DATE, refusedDate.session.step)
        assertTrue(refusedDate.unrecognizedInput)
        assertTrue(refusedDate.reply!!.contains("0️⃣ Menu principal"))
        send("1")
        val refusedTime = send("10:00")
        assertEquals(Step.TIME, refusedTime.session.step)
        assertTrue(refusedTime.unrecognizedInput)
        assertTrue(refusedTime.reply!!.contains("0️⃣ Menu principal"))
        val review = send("2")
        assertTrue(review.reply!!.contains("*Serviço:* Corte"))
        assertTrue(review.reply!!.contains("10:00"))
        assertEquals(Step.COMPLETE, send("1").session.step)
    }

    @Test fun `slot occupied between menu and selection is refused with refreshed menu`() = runBlocking {
        reachDateMenu(); send("1")
        db.dao().insertAppointment(AppointmentEntity("sneaky", "client", "barber-private", "service-private", now + 1800000, now + 3600000, "CONFIRMED"))
        val refused = send("1")
        assertTrue(refused.reply!!.contains("acabou de ser ocupado"))
        assertTrue(refused.reply!!.contains("1️⃣ 10:00"))
        assertEquals(Step.TIME, refused.session.step)
        val review = send("1")
        assertTrue(review.reply!!.contains("10:00"))
        assertEquals(Step.COMPLETE, send("1").session.step)
        assertTrue(db.dao().upcoming("client", now).any { it.startsAtEpochMs == now + 3600000L })
    }

    @Test fun `unavailable confirmation shows slot menu without duplicated sentence`() = runBlocking {
        reachDateMenu(); send("1"); send("2")
        db.dao().insertAppointment(booking("sneaky", 1))
        val unavailable = send("1")
        assertEquals(Step.TIME, unavailable.session.step)
        assertTrue(unavailable.reply!!.contains("1️⃣ 09:30"))
        assertFalse(unavailable.reply!!.contains("Esse horário está indisponível"))
    }

    @Test fun `expired greeting does not repeat the restart sentence`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        send("agendamentos")
        val expired = send("1", now + 31 * 60000)
        assertTrue(expired.reply!!.contains("Vamos começar novamente"))
        assertTrue(expired.reply!!.contains("1️⃣ *Agendar"))
        assertFalse(expired.reply!!.contains("A sessão expirou"))
    }

    @Test fun `reschedule uses numbered day and slot menus keeping original until confirm`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        send("agendamentos"); send("1")
        val dateMenu = send("1")
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
        assertFalse(dateMenu.reply!!.contains("Informe a nova data"))
        val slots = send("1")
        assertTrue(slots.reply!!.contains("1️⃣ 09:30"))
        assertFalse(slots.reply!!.contains("11:00"))
        val review = send("1")
        assertTrue(review.reply!!.contains("*Novo horário:*"))
        assertEquals(Step.COMPLETE, send("1").session.step)
        val moved = db.dao().appointment("original-private")!!
        assertEquals(now + 1800000, moved.startsAtEpochMs)
        assertEquals("CONFIRMED", moved.status)
    }
}
