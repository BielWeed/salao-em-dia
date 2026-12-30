package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
class ConversationMenusModeTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private suspend fun send(text: String, at: Long = now) = PersistentConversationCoordinator(db).process("menus-${event++}", "chat", "client", text, at)
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
    }
    @After fun cleanup() { db.close() }

    @Test fun `booking completes by numbers alone from greeting to confirmation`() = runBlocking {
        val greeting = send("oi").reply!!
        assertTrue(greeting.contains("1️⃣ *Agendar horário*"))
        assertTrue(send("1").reply!!.contains("1️⃣ Corte"))
        val professionals = send("1").reply!!
        assertTrue(professionals.contains("1️⃣ João"))
        assertTrue(professionals.contains("0️⃣ Menu principal"))
        val dates = send("1").reply!!
        assertTrue(dates.contains("Responda com o *número* do dia."))
        val times = send("1").reply!!
        assertTrue(times.contains("Responda com o *número* do horário."))
        val review = send("1").reply!!
        assertTrue(review.contains("1️⃣ *Confirmar*"))
        assertTrue(review.contains("2️⃣ *Corrigir*"))
        assertTrue(review.contains("0️⃣ Menu principal"))
        val result = send("1")
        assertEquals(Step.COMPLETE, result.session.step)
        assertNotNull(result.bookingId)
        val body = db.dao().outboxMessages().last().body
        assertTrue(body.contains("✅ *Horário confirmado*"))
    }
    @Test fun `two at review reopens the time menu and one still confirms`() = runBlocking {
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val corrected = send("2")
        assertTrue(corrected.reply!!.contains("Responda com o *número* do horário."))
        assertTrue(send("1").reply!!.contains("1️⃣ *Confirmar*"))
        val result = send("1")
        assertEquals(Step.COMPLETE, result.session.step)
    }
    @Test fun `zero returns to main menu from a numbered step`() = runBlocking {
        send("oi")
        send("1")
        val back = send("0").reply!!
        assertTrue(back.contains("1️⃣ *Agendar horário*"))
        assertTrue(back.contains("3️⃣ *Falar com atendente*"))
    }
    @Test fun `free text is refused with the numbered menu repeated`() = runBlocking {
        send("oi")
        send("1")
        val service = send("abc").reply!!
        assertTrue(service.contains("Escolha um serviço pelo *número* ou escreva o nome:"))
        assertTrue(service.contains("1️⃣ Corte"))
        send("1")
        send("1")
        val date = send("16/09").reply!!
        assertTrue(date.contains("Responda com o *número* do dia."))
        assertTrue(date.contains("1️⃣ Hoje 16/09"))
        send("1")
        val time = send("10:00").reply!!
        assertTrue(time.contains("Responda com o *número* do horário."))
    }
    @Test fun `atendente keyword still hands off in menus mode`() = runBlocking {
        send("oi")
        val result = send("3")
        assertNull(result.reply)
        assertEquals(Step.HUMAN, result.session.step)
    }
    @Test fun `cancel flow completes by numbers alone in menus mode`() = runBlocking {
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val booked = send("1")
        assertEquals(Step.COMPLETE, booked.session.step)
        send("menu")
        val list = send("2").reply!!
        assertTrue(list.contains("1️⃣ Corte com João"))
        val action = send("1").reply!!
        assertTrue(action.contains("1️⃣ *Reagendar*"))
        assertTrue(action.contains("2️⃣ *Cancelar*"))
        assertTrue(action.contains("0️⃣ Menu principal"))
        val review = send("2").reply!!
        assertTrue(review.contains("1️⃣ *Confirmar cancelamento*"))
        assertTrue(review.contains("2️⃣ *Voltar ao menu*"))
        val done = send("1")
        assertEquals(Step.COMPLETE, done.session.step)
        assertTrue(done.reply!!.contains("cancelado"))
    }
    @Test fun `reschedule flow reaches review by numbers alone in menus mode`() = runBlocking {
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        send("1")
        send("menu")
        send("2")
        send("1")
        val action = send("1").reply!!
        assertTrue(action.contains("Qual dia fica melhor para você?"))
        val review = listOf("1", "1").fold(action) { _, step -> send(step).reply!! }
        assertTrue(review.contains("1️⃣ *Confirmar*"))
    }
    @Test fun `expired conversation restarts with the numbered main menu`() = runBlocking {
        send("oi")
        send("1")
        val later = now + 31 * 60_000L
        val reply = send("oi", later).reply!!
        assertTrue(reply.contains("Faz um tempinho"))
        assertTrue(reply.contains("1️⃣ *Agendar horário*"))
    }
    @Test fun `stored menusOnly false still enforces numbers only refuses typed time and shows zero footer`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = false))
        send("oi")
        val services = send("1")
        assertTrue(services.reply!!.contains("0️⃣ Menu principal"))

        val freeTextService = send("abc")
        assertEquals(Step.SERVICE, freeTextService.session.step)
        assertTrue(freeTextService.reply!!.contains("Escolha um serviço pelo *número* ou escreva o nome:"))

        send("1")
        val dates = send("1")
        assertEquals(Step.DATE, dates.session.step)
        assertTrue(dates.reply!!.contains("0️⃣ Menu principal"))

        val times = send("1")
        assertEquals(Step.TIME, times.session.step)
        assertTrue(times.reply!!.contains("0️⃣ Menu principal"))

        val typedTime = send("14:30")
        assertEquals(Step.TIME, typedTime.session.step)
        assertTrue(typedTime.unrecognizedInput)
        assertTrue(typedTime.reply!!.contains("Responda com o *número* do horário."))
        assertTrue(typedTime.reply.contains("0️⃣ Menu principal"))
        assertTrue(db.dao().upcoming("client", now).isEmpty())

        val backToMenu = send("menu")
        assertEquals(Step.SERVICE, backToMenu.session.step)
        assertTrue(backToMenu.reply!!.contains("1️⃣ *Agendar horário*"))
    }
    @Test fun `new client name prompt still accepts free text while numbers only is enforced`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = false))
        db.dao().saveClient(ClientEntity("new-client", "Contato", "", source = "whatsapp", nameConfirmed = false))

        val ask = PersistentConversationCoordinator(db).process("name-1", "new-chat", "new-client", "oi", now)
        assertEquals(Step.ASK_NAME, ask.session.step)
        assertTrue(ask.reply!!.contains("qual é o seu *nome*?"))

        val named = PersistentConversationCoordinator(db).process("name-2", "new-chat", "new-client", "Carlos Silva", now)
        assertEquals(Step.SERVICE, named.session.step)
        assertFalse(named.unrecognizedInput)
        assertTrue(named.reply!!.contains("Prazer, *Carlos Silva*!"))
        assertTrue(named.reply.contains("1️⃣ *Agendar horário*"))
        val saved = db.dao().client("new-client")!!
        assertEquals("Carlos Silva", saved.name)
        assertTrue(saved.nameConfirmed)
    }

    @Test fun `menu with ten 300-character services keeps every option line at most 80 chars and reply under 4000`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = false))
        for (i in 1..10) {
            val code = "%02d".format(java.util.Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code " + "X".repeat(289), 30, 3500))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "svc-$code")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "svc-$code"))
        }
        send("oi")
        val services = send("1")
        assertEquals(Step.SERVICE, services.session.step)
        val reply = requireNotNull(services.reply)
        assertTrue("Menu inteiro precisa ficar bem abaixo de 4000 caracteres (${reply.length})", reply.length <= 4000)
        val optionLines = reply.lines().filter { line ->
            (1..10).any { n -> line.startsWith("${MenuCopy.numberPrefix(n)} ") }
        }
        assertEquals(10, optionLines.size)
        for (line in optionLines) {
            assertTrue("Linha passou de 80 caracteres (${line.length}): $line", line.length <= MAX_MENU_LINE_LENGTH)
            assertTrue("Linha longa precisa de reticências: $line", line.contains("…"))
        }
        val picked = send("1")
        assertEquals(Step.PROFESSIONAL, picked.session.step)
        assertEquals("svc-01", picked.session.service)
    }
}
