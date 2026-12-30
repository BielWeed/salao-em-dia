package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** "Voltar" aparece com número, logo acima do "0 Menu principal", em toda etapa em que voltar não é o próprio menu. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VoltarPorNumeroTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli() // quarta, 09:00 em São Paulo
    private var event = 0
    private suspend fun send(text: String) = PersistentConversationCoordinator(db).process("volta-${event++}", "chat", "client", text, now)
    private suspend fun sendAll(vararg texts: String) = texts.map { send(it) }.last()

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 720)) // 09:30 a 11:30: cinco horários
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
    }
    @After fun cleanup() { db.close() }

    private fun assertFooter(reply: String?, number: String) =
        assertTrue("Faltou o Voltar no $number:\n$reply", reply!!.endsWith("\n$number Voltar\n0️⃣ Menu principal"))

    @Test fun `every step after the first list goes back one step by its number`() = runBlocking {
        val services = sendAll("oi", "1")
        assertFalse("na primeira lista, voltar seria o 0", services.reply!!.contains("Voltar"))

        val professionals = send("1")
        assertFooter(professionals.reply, "4️⃣")
        val backToServices = send("4")
        assertEquals(Step.SERVICE, backToServices.session.step)
        assertTrue(backToServices.reply!!.contains("1️⃣ Corte"))

        val dates = sendAll("1", "1")
        assertEquals(Step.DATE, dates.session.step)
        assertFooter(dates.reply, "2️⃣")
        val backToProfessionals = send("2")
        assertEquals(Step.PROFESSIONAL, backToProfessionals.session.step)
        assertEquals("cut", backToProfessionals.session.service)
        assertTrue(backToProfessionals.reply!!.startsWith("Com quem você quer agendar?"))
        assertFalse("voltar não é uma escolha nova", backToProfessionals.reply.contains("escolha!"))
        assertFooter(backToProfessionals.reply, "4️⃣")

        val times = sendAll("1", "1")
        assertEquals(Step.TIME, times.session.step)
        assertFooter(times.reply, "6️⃣")
        val backToDates = send("6")
        assertEquals(Step.DATE, backToDates.session.step)
        assertFooter(backToDates.reply, "2️⃣")

        val review = sendAll("1", "1")
        assertEquals(Step.REVIEW, review.session.step)
        assertEquals("o número de voltar da lista de horários não vale no resumo", Step.REVIEW, send("6").session.step)
        assertEquals(Step.COMPLETE, send("1").session.step)
        assertEquals(1, db.dao().upcoming("client", now).size)
    }

    @Test fun `a full list keeps ten options with back as the last one`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1170)) // vinte horários
        val page1 = sendAll("oi", "1", "1", "1", "1")
        assertTrue(page1.reply!!.contains("8️⃣ 13:00\n\n9️⃣ Ver mais horários"))
        assertFooter(page1.reply, "🔟")
        val page2 = send("9")
        assertTrue(page2.reply!!.contains("1️⃣ 13:30"))
        assertTrue(page2.reply.contains("7️⃣ 16:30\n\n8️⃣ Ver mais horários\n9️⃣ Horários anteriores"))
        assertFooter(page2.reply, "🔟")
        val page3 = send("8")
        assertTrue(page3.reply!!.contains("1️⃣ 17:00"))
        assertTrue(page3.reply.contains("5️⃣ 19:00\n\n6️⃣ Horários anteriores"))
        assertFooter(page3.reply, "7️⃣")
        assertTrue(send("6").reply!!.contains("1️⃣ 13:30"))
        assertEquals(Step.DATE, send("10").session.step)
    }

    @Test fun `ten professionals split the list instead of showing an eleventh option`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        for (i in 1..9) {
            db.dao().saveProfessional(ProfessionalEntity("p$i", "Prof $i"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p$i", "cut")) // Salão: profissional só atende o serviço vinculado
        }
        val page1 = sendAll("oi", "1", "1")
        assertTrue(page1.reply!!.contains("9️⃣ Ver mais"))
        assertFooter(page1.reply, "🔟")
        val page2 = send("9")
        assertTrue(page2.reply!!.contains("3️⃣ Qualquer disponível\n\n4️⃣ Anteriores"))
        assertFooter(page2.reply, "5️⃣")
        assertEquals(Step.SERVICE, send("5").session.step)
    }

    @Test fun `Salao - the back number counts only who does the chosen service, also after an unknown number`() = runBlocking {
        // Nove pessoas a mais que não fazem o serviço: nem aparecem, nem empurram o número de Voltar, nem criam outra página.
        for (i in 1..9) db.dao().saveProfessional(ProfessionalEntity("p$i", "Prof $i"))
        val list = sendAll("oi", "1", "1")
        assertTrue(list.reply!!.contains("1️⃣ João\n2️⃣ Pedro\n3️⃣ Qualquer disponível"))
        assertFalse(list.reply.contains("Ver mais"))
        assertFooter(list.reply, "4️⃣")
        val again = send("8")
        assertFalse(again.reply!!.contains("Prof 1"))
        assertFooter(again.reply, "4️⃣")
        assertEquals(Step.SERVICE, send("4").session.step)
    }

    @Test fun `appointment card and reschedule steps go back by number`() = runBlocking {
        assertTrue(BookingStore(db).reserve(AppointmentEntity("mine", "client", "barber", "cut", now + 3_600_000, now + 5_400_000, "CONFIRMED")))
        val list = sendAll("oi", "2")
        assertFalse("na primeira lista, voltar seria o 0", list.reply!!.contains("Voltar"))
        val card = send("1")
        assertFooter(card.reply, "3️⃣")
        val repeated = send("9")
        assertTrue(repeated.reply!!.contains("*3* para voltar"))
        assertTrue("volta à lista de horários marcados", send("3").reply!!.contains("1️⃣ Corte com João"))

        val dates = sendAll("1", "1")
        assertEquals(ConversationMode.RESCHEDULE, dates.session.mode)
        assertFooter(dates.reply, "2️⃣")
        val times = send("1")
        assertFooter(times.reply, "5️⃣")
        val backToDates = send("5")
        assertEquals(Step.DATE, backToDates.session.step)
        assertEquals("mine", backToDates.session.targetAppointmentId)
        val backToCard = send("2")
        assertTrue(backToCard.reply!!.contains("1️⃣ *Reagendar*\n2️⃣ *Cancelar*"))
        assertFooter(backToCard.reply, "3️⃣")
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)

        val moved = sendAll("1", "1", "1", "1")
        assertEquals(Step.COMPLETE, moved.session.step)
        assertEquals(now + 1_800_000, db.dao().appointment("mine")!!.startsAtEpochMs)
    }

    @Test fun `an unknown number repeats the list with the same back number`() = runBlocking {
        val again = sendAll("oi", "1", "1", "8")
        assertEquals(Step.PROFESSIONAL, again.session.step)
        assertFooter(again.reply, "4️⃣")
        assertEquals(Step.SERVICE, send("4").session.step)
    }

    @Test fun `a list saved before the update has no back number until it is shown again`() = runBlocking {
        sendAll("oi", "1", "1")
        val old = MenuSnapshot.read(db.menus().get("chat"))!!.copy(hasBack = false)
        assertNull(old.backOptionNumber())
        db.menus().save(old.entity("chat", now))
        assertEquals("o cliente não viu esse número", Step.PROFESSIONAL, send("4").session.step)
        assertEquals(Step.DATE, send("1").session.step)
    }

    @Test fun `the word voltar still works`() = runBlocking {
        sendAll("oi", "1", "1", "1")
        assertEquals(Step.PROFESSIONAL, send("voltar").session.step)
        assertEquals(Step.SERVICE, send("voltar").session.step)
    }
}
