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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NumberedConversationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "numbered.db").build()
    private suspend fun send(text: String, at: Long = now) = PersistentConversationCoordinator(db).process("n${event++}", "chat", "client", text, at)
    private fun booking(id: String, hour: Int) = AppointmentEntity(id, "client", "barber-private", "service-private", now + hour * 3600000, now + hour * 3600000 + 1800000, "CONFIRMED")
    @Before fun setup() = runBlocking {
        context.deleteDatabase("numbered.db")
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
    @After fun cleanup() { db.close(); context.deleteDatabase("numbered.db") }

    @Test fun `numbered happy path never exposes internal identifiers`() = runBlocking {
        val hello = send("oi")
        assertTrue(hello.reply!!.contains("1️⃣ *Agendar"))
        assertTrue(hello.reply.contains("2️⃣"))
        val replies = mutableListOf(hello.reply)
        for (input in listOf("1", "1", "1", "1", "1", "1")) replies += send(input).reply.orEmpty()
        assertEquals("COMPLETE", db.dao().conversation("chat")!!.step)
        assertTrue(replies.last().contains("16/09/2026"))
        assertFalse(replies.joinToString().contains("service-private"))
        assertFalse(replies.joinToString().contains("barber-private"))
    }
    @Test fun `service number keeps displayed identity after reorder and process restart`() = runBlocking {
        send("oi"); send("1")
        db.dao().saveService(ServiceEntity("new", "Barba", 15, 1000))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber-private", "new"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "new"))
        db.close(); db = open()
        assertEquals("service-private", send("1").session.service)
    }
    @Test fun `changed service price cannot be accepted using old menu`() = runBlocking {
        send("oi"); send("1")
        db.dao().saveService(ServiceEntity("service-private", "Corte", 30, 2990))
        val result = send("1")
        assertEquals(Step.SERVICE, result.session.step)
        assertNull(result.session.service)
        assertTrue(result.reply!!.contains("mudou"))
    }
    @Test fun `appointment number survives earlier insertion and restart`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        send("agendamentos")
        db.dao().insertAppointment(booking("earlier-private", 1))
        db.close(); db = open()
        assertTrue(send("1").reply!!.contains("1️⃣ *Reagendar*"))
        assertEquals("original-private", send("2").session.targetAppointmentId)
        val cancelled = send("1")
        assertEquals(Step.COMPLETE, cancelled.session.step)
        assertFalse(cancelled.reply!!.contains("private"))
        assertEquals("CANCELLED", db.dao().appointment("original-private")!!.status)
        assertEquals("CONFIRMED", db.dao().appointment("earlier-private")!!.status)
    }
    @Test fun `stale appointment before selection or confirmation never cancels changed booking`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        send("agendamentos")
        db.dao().updateAppointment(booking("original-private", 3))
        assertNotEquals(Step.REVIEW, send("1").session.step)
        send("agendamentos"); send("1"); send("2")
        db.dao().updateAppointment(booking("original-private", 4))
        assertNotEquals(Step.COMPLETE, send("1").session.step)
        assertEquals("CONFIRMED", db.dao().appointment("original-private")!!.status)
    }
    @Test fun `invalid number does not refresh existing appointment positions`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        send("agendamentos")
        db.dao().insertAppointment(booking("earlier-private", 1))
        send("99"); send("")
        send("1")
        assertEquals("original-private", send("2").session.targetAppointmentId)
    }
    @Test fun `expiration and menu abandon appointment choices`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        send("agendamentos")
        assertTrue(send("1", now + 31 * 60000).reply!!.contains("Vamos começar novamente"))
        assertEquals(Step.SERVICE, send("1", now + 31 * 60000).session.step)
        send("menu", now + 31 * 60000)
        assertNull(send("1", now + 31 * 60000).session.targetAppointmentId)
        assertEquals("CONFIRMED", db.dao().appointment("original-private")!!.status)
    }
    @Test fun `back presents fresh professional and service choices and human cannot self resume`() = runBlocking {
        send("oi"); send("1"); send("1"); send("1")
        val professionals = send("voltar")
        assertTrue(professionals.reply!!.contains("1️⃣ João"))
        val services = send("voltar")
        assertTrue(services.reply!!.contains("1️⃣ Corte"))
        send("menu")
        assertEquals(Step.HUMAN, send("3").session.step)
        assertNull(send("1").reply)
    }
    @Test fun `legacy or corrupt action snapshot requires new selection before confirmation`() = runBlocking {
        db.dao().insertAppointment(booking("original-private", 2))
        for (corrupt in listOf(false, true)) {
            send("agendamentos"); send("1"); send("2")
            if (corrupt) db.menus().save(ConversationMenuEntity("chat", "ACTIVE", "broken-json", now))
            else db.menus().delete("chat")
            assertNotEquals(Step.COMPLETE, send("1").session.step)
            assertEquals("CONFIRMED", db.dao().appointment("original-private")!!.status)
        }
    }
    @Test fun `legacy booking review cannot confirm without selected catalog snapshot`() = runBlocking {
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        db.menus().delete("chat")
        assertNotEquals(Step.COMPLETE, send("1").session.step)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
    }
    @Test fun `changed catalog during review requires selection again`() = runBlocking {
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        db.dao().saveService(ServiceEntity("service-private", "Corte", 45, 2990))
        assertEquals(Step.SERVICE, send("1").session.step)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
    }
    @Test fun `menu and inbound event roll back together if outbox write fails`() = runBlocking {
        send("oi")
        val before = db.menus().get("chat")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_menu_reply BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'rollback'); END")
        try { PersistentConversationCoordinator(db).process("menu-retry", "chat", "client", "1", now); fail("Expected rollback") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals(before, db.menus().get("chat"))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_menu_reply")
        assertTrue(PersistentConversationCoordinator(db).process("menu-retry", "chat", "client", "1", now).reply!!.contains("1️⃣ Corte"))
    }
    @Test fun `emoji keycap 1 picks first service and 00 or 1 hora are refused`() = runBlocking {
        send("oi")
        val services = send("1️⃣")
        assertEquals(Step.SERVICE, services.session.step)
        assertEquals("SERVICES", db.menus().get("chat")?.kind)

        val refusedDoubleZero = send("00")
        assertEquals(Step.SERVICE, refusedDoubleZero.session.step)
        assertNull(refusedDoubleZero.session.service)
        assertTrue(refusedDoubleZero.unrecognizedInput)

        val refusedEmojiText = send("1️⃣ hora")
        assertEquals(Step.SERVICE, refusedEmojiText.session.step)
        assertNull(refusedEmojiText.session.service)
        assertTrue(refusedEmojiText.unrecognizedInput)

        val refusedPlainText = send("1 hora")
        assertEquals(Step.SERVICE, refusedPlainText.session.step)
        assertNull(refusedPlainText.session.service)
        assertTrue(refusedPlainText.unrecognizedInput)

        val pickedService = send("1️⃣")
        assertEquals(Step.PROFESSIONAL, pickedService.session.step)
        assertEquals("service-private", pickedService.session.service)
        assertFalse(pickedService.unrecognizedInput)

        val pickedProfessional = send("1\u20E3")
        assertEquals(Step.DATE, pickedProfessional.session.step)
        assertEquals("barber-private", pickedProfessional.session.professional)
        assertEquals(Step.TIME, send("1️⃣").session.step)
        assertEquals(Step.REVIEW, send("1️⃣").session.step)
        assertEquals(Step.COMPLETE, send("1️⃣").session.step)
    }
}
