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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MenuDigitsAndMarks0592Test {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var seq = 0

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(text: String, chat: String = "chat"): ProcessResult =
        PersistentConversationCoordinator(db).process("m0592-${seq++}", chat, "client", text, now)

    @Test fun `menuOptionNumber accepts full-width digits whatsapp wrappers and expanded invisible marks`() {
        assertEquals(1, menuOptionNumber("１"))
        assertEquals(2, menuOptionNumber("２"))
        assertEquals(0, menuOptionNumber("０"))
        assertEquals(1, menuOptionNumber("０１"))
        assertEquals(10, menuOptionNumber("１０"))
        assertEquals(1, menuOptionNumber("１️⃣"))
        assertEquals(1, menuOptionNumber("opção １."))
        assertEquals(1, menuOptionNumber("*１*"))

        assertEquals(1, menuOptionNumber("*1*"))
        assertEquals(0, menuOptionNumber("*0*"))
        assertEquals(2, menuOptionNumber("_2_"))
        assertEquals(1, menuOptionNumber("~1~"))
        assertEquals(1, menuOptionNumber("`1`"))
        assertEquals(1, menuOptionNumber("*_1_*"))
        assertEquals(1, menuOptionNumber("*1*."))
        assertEquals(1, menuOptionNumber("*1.*"))
        assertEquals(1, menuOptionNumber("opção *1*"))
        assertEquals(1, menuOptionNumber("*opção 1*"))

        assertEquals(1, menuOptionNumber("\u20601"))
        assertEquals(1, menuOptionNumber("\u200D1"))
        assertEquals(1, menuOptionNumber("\u20631"))
        assertEquals(1, menuOptionNumber("\u061C1"))
        assertEquals(1, menuOptionNumber("\u00AD1"))
        assertEquals(0, menuOptionNumber("\u2060*0*\u200D"))
        assertEquals(1, menuOptionNumber("\u200B*1*\u2063"))
    }

    @Test fun `menuOptionNumber rejects unbalanced wrappers internal asterisks negative overflow and words`() {
        listOf(
            "1*2",
            "-1",
            "99999999999999999999",
            "sim!",
            "**",
            "__",
            "~~",
            "``",
            "*1",
            "1*",
            "*1_",
            "*_1*",
            "*1_*",
            "*1*2*",
            "*-1*",
            "\u2060",
            "\u200D",
            "\u061C",
            "\u00AD",
            "\u2063",
            "00",
            "+1",
            "1?",
            "1.5",
            "1 hora",
        ).forEach { rejected ->
            assertNull("Deve recusar '$rejected'", menuOptionNumber(rejected))
        }
    }

    @Test fun `ConversationEngine strips invisible format marks and NBSP without changing REVIEW word behavior`() {
        val engine = ConversationEngine()
        listOf(
            "\u200Emenu",
            "\u2060menu",
            "\u200Dmenu",
            "\u061Cmenu",
            "\u00ADmenu",
            "\u2063menu",
            "\u00A0menu\u00A0",
        ).forEach { raw ->
            val transition = engine.handle(Session(step = Step.DATE), raw)
            assertEquals("'$raw' deve abrir o menu", Step.SERVICE, transition.session.step)
            assertEquals("greeting", transition.messageKey)
        }

        val back = engine.handle(Session(step = Step.DATE), "\u00A0voltar\u2060")
        assertEquals(Step.PROFESSIONAL, back.session.step)

        val human = engine.handle(Session(step = Step.SERVICE), "falar\u00A0com \u200Datendente\u2060")
        assertEquals(Step.HUMAN, human.session.step)

        val blank = engine.handle(Session(step = Step.DATE), "  \u200E\u00A0\u2060\u200D  ")
        assertTrue(blank.unrecognizedInput)
        assertEquals(Step.DATE, blank.session.step)

        val reviewSession = Session(
            step = Step.REVIEW,
            service = "cut",
            professional = "barber",
            date = "20/09",
            time = "14:30",
        )
        listOf("sim", "sim!", "nao", "ok", "cancela").forEach { word ->
            val denied = engine.handle(reviewSession, word)
            assertEquals("'$word' não deve confirmar REVIEW", Step.REVIEW, denied.session.step)
            assertNull(denied.command)
            assertTrue(denied.unrecognizedInput)
        }
        val confirmed = engine.handle(reviewSession, "\u200Econfirmar\u00A0")
        assertEquals(Step.CONFIRMING, confirmed.session.step)
        assertTrue(confirmed.command is Command.ConfirmBooking)
    }

    @Test fun `PersistentConversationCoordinator handles full-width wrappers invisible marks and only a number or a clear yes leaves REVIEW`() = runBlocking {
        val main = send("oi")
        assertEquals(Step.SERVICE, main.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get("chat"))?.kind)

        val services = send("１")
        assertEquals(Step.SERVICE, services.session.step)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get("chat"))?.kind)
        assertFalse(services.unrecognizedInput)

        val prof = send("*1*")
        assertEquals(Step.PROFESSIONAL, prof.session.step)
        assertEquals("cut", prof.session.service)

        val date = send("\u20601")
        assertEquals(Step.DATE, date.session.step)
        assertEquals("barber", date.session.professional)

        val time = send("~1~")
        assertEquals(Step.TIME, time.session.step)
        assertNotNull(time.session.date)

        val review = send("`1`")
        assertEquals(Step.REVIEW, review.session.step)
        assertNotNull(review.session.time)

        listOf(
            "pode ser",
            "acho que sim",
            "sim?",
            "nao",
            "não confirma",
            "cancela",
            "1*2",
            "-1",
            "99999999999999999999",
        ).forEach { invalidReviewInput ->
            val denied = send(invalidReviewInput)
            assertEquals("'$invalidReviewInput' deve manter REVIEW", Step.REVIEW, denied.session.step)
            assertTrue("'$invalidReviewInput' deve ser inválido", denied.unrecognizedInput)
            assertNull("'$invalidReviewInput' não pode confirmar", denied.bookingId)
        }

        val confirmed = send("\u200D1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertNotNull(confirmed.bookingId)

        val backToMain = send("*0*")
        assertEquals(Step.SERVICE, backToMain.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get("chat"))?.kind)
        assertFalse(backToMain.unrecognizedInput)

        val appointments = send("_2_")
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get("chat"))?.kind)
        assertFalse(appointments.unrecognizedInput)

        val action = send("\u20631")
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get("chat"))?.kind)
        assertFalse(action.unrecognizedInput)

        val zeroFullWidth = send("０")
        assertEquals(Step.SERVICE, zeroFullWidth.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get("chat"))?.kind)
        assertFalse(zeroFullWidth.unrecognizedInput)
    }

    @Test fun `parseClientName and coordinator global commands strip expanded invisible marks`() = runBlocking {
        assertEquals("Ana Maria", parseClientName("\u2060Ana \u200DMaria\u2063"))
        assertEquals("João", parseClientName("\u061C\u00ADJoão\u2060"))
        assertNull(parseClientName("\u2060\u200D\u061C\u00AD\u2063"))

        val main = send("\u2060menu", chat = "chat-cmd")
        assertEquals(Step.SERVICE, main.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get("chat-cmd"))?.kind)

        send("１", chat = "chat-cmd")
        val prof = send("\u00AD1", chat = "chat-cmd")
        assertEquals(Step.PROFESSIONAL, prof.session.step)

        val back = send("\u200Dvoltar", chat = "chat-cmd")
        assertEquals(Step.SERVICE, back.session.step)

        val human = send("\u061C\u00ADatendente\u2063", chat = "chat-cmd")
        assertEquals(Step.HUMAN, human.session.step)
    }
}
