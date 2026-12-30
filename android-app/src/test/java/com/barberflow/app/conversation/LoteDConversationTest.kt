package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.AppDatabase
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
class LoteDConversationTest {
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
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 4000))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(chat: String, text: String, preservePendingPrompt: Boolean = false): ProcessResult =
        PersistentConversationCoordinator(db, operational = true).process(
            eventId = "ld-${seq++}",
            conversationId = chat,
            clientId = "client",
            text = text,
            now = now,
            preservePendingPrompt = preservePendingPrompt,
        )

    @Test fun `empty or blank timezone falls back to America Sao Paulo in coordinator and formatter while invalid stays refused`() = runBlocking {
        val dao = db.dao()
        val aptStart = now + 3_600_000L
        dao.insertAppointment(AppointmentEntity("apt-tz", "client", "ana", "cut", aptStart, aptStart + 1_800_000L, "CONFIRMED"))

        for ((idx, tz) in listOf("", "   ").withIndex()) {
            dao.saveSettings(BotSettingsEntity(paused = false, timezone = tz))
            val chat = "chat-tz-$idx"
            val result = send(chat, "agendamentos")
            assertEquals(Step.SERVICE, result.session.step)
            assertTrue("fuso vazio/espaço deve cair em America/Sao_Paulo: ${result.reply}", result.reply!!.contains("16/09/2026"))
            assertFalse(result.reply!!.contains("Não consegui consultar os horários agora."))
            assertFalse(result.reply!!.contains("fuso horário"))

            val formatted = ConversationReplyFormatter(db).format(
                Transition(Session(step = Step.COMPLETE, targetAppointmentId = "apt-tz"), "Cancelado.", messageKey = "cancelled"),
                "client",
                ConversationPreferencesEntity(),
            )
            assertTrue("formatter deve formatar data em America/Sao_Paulo: $formatted", formatted.contains("16/09/2026"))
        }

        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        val invalid = send("chat-tz-invalid", "agendamentos")
        assertTrue(invalid.reply!!.contains("Não consegui consultar os horários agora."))
        assertFalse(invalid.reply!!.contains("fuso horário"))
    }

    @Test fun `undelivered menu resends current menu without unrecognizedInput for non-global text in all 6 menus`() = runBlocking {
        val dao = db.dao()
        val serviceChoice = MenuChoice(
            "cut",
            "Corte",
            org.json.JSONArray(listOf("cut", "Corte", 30, 4000L, true)).toString(),
            formatServiceDetail(4000L, 30),
        )
        val profChoice = MenuChoice(
            "ana",
            "Ana",
            org.json.JSONArray(listOf("ana", "Ana", true)).toString(),
        )
        val dayChoice = MenuChoice("2026-09-16", "Hoje 16/09", "2026-09-16")
        val timeChoice = MenuChoice("10:00", "10:00", "2026-09-16")
        // Agenda às 13:00 para deixar o horário 10:00 livre no teste do menu TIME.
        val aptStart = now + 4 * 3_600_000L
        val apt = AppointmentEntity("apt-u", "client", "ana", "cut", aptStart, aptStart + 1_800_000L, "CONFIRMED")
        dao.insertAppointment(apt)
        val aptChoice = MenuChoice(
            apt.id,
            "Corte com Ana, quarta, 16/09/2026 às 13:00",
            org.json.JSONArray(listOf(apt.id, apt.clientId, apt.serviceId, apt.professionalId, apt.startsAtEpochMs, apt.endsAtEpochMs, apt.status)).toString(),
        )

        data class MenuCase(val name: String, val session: Session, val snapshot: MenuSnapshot, val expectedText: String)
        val cases = listOf(
            MenuCase("SERVICES", Session(step = Step.SERVICE), MenuSnapshot("SERVICES", listOf(serviceChoice), outboxId = "reply:u-services"), "Corte"),
            MenuCase("PROFESSIONALS", Session(step = Step.PROFESSIONAL, service = "cut"), MenuSnapshot("PROFESSIONALS", listOf(profChoice, MenuChoice("qualquer", "Qualquer disponível", "any")), service = serviceChoice, hasBack = true, outboxId = "reply:u-pros"), "Ana"),
            MenuCase("DATE", Session(step = Step.DATE, service = "cut", professional = "ana"), MenuSnapshot("DATE", listOf(dayChoice), service = serviceChoice, professional = profChoice, hasBack = true, outboxId = "reply:u-date"), "Hoje 16/09"),
            MenuCase("TIME", Session(step = Step.TIME, service = "cut", professional = "ana", date = "2026-09-16"), MenuSnapshot("TIME", listOf(timeChoice), service = serviceChoice, professional = profChoice, hasBack = true, outboxId = "reply:u-time"), "10:00"),
            MenuCase("APPOINTMENTS", Session(step = Step.SERVICE), MenuSnapshot("APPOINTMENTS", listOf(aptChoice), outboxId = "reply:u-apts"), "Corte com Ana"),
            MenuCase("ACTION", Session(step = Step.SERVICE), MenuSnapshot("ACTION", target = aptChoice, hasBack = true, outboxId = "reply:u-action"), "Reagendar"),
        )

        for (case in cases) {
            val chat = "chat-undel-${case.name.lowercase()}"
            val outboxId = requireNotNull(case.snapshot.outboxId)
            dao.enqueue(OutboxEntity(outboxId, chat, "menu", outboxId, state = "FAILED", attempts = 1))
            dao.saveConversation(
                ConversationSessionEntity(
                    chat,
                    "client",
                    case.session.step.name,
                    case.session.service,
                    case.session.professional,
                    case.session.date,
                    case.session.time,
                    false,
                    now,
                    "bk-${case.name}",
                    case.session.mode.name,
                    case.session.targetAppointmentId,
                ),
            )
            db.menus().save(case.snapshot.entity(chat, now))

            val result = send(chat, "oi?", preservePendingPrompt = true)
            assertFalse("${case.name}: não pode marcar como não entendida", result.unrecognizedInput)
            assertTrue("${case.name}: deve reenviar o menu atual (${result.reply})", result.reply!!.contains(case.expectedText))
            assertNotNull("${case.name}: deve vincular rebuiltOutboxId", MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)
        }
    }

    @Test fun `parseClientName accepts NBSP figure space narrow NBSP and bidi invisible marks`() {
        assertEquals("João Silva", parseClientName("João\u00A0Silva"))
        assertEquals("Maria Silva", parseClientName("Maria\u2007Silva"))
        assertEquals("João", parseClientName("Joa\u200B\u0303o"))
        assertEquals("João Silva", parseClientName("\u202AJoão\u200E\u202F\u200BSilva\u202C"))
        assertEquals("Maria Clara", parseClientName("\uFEFFMeu nome é\u00A0Maria\u00A0Clara\u200F"))
        assertEquals("Ana", parseClientName("\u2066Ana\u2069"))
    }

    @Test fun `extractFirstName strips NBSP figure space and bidi marks and keeps rejecting leading emojis`() {
        assertEquals("João", extractFirstName("\u200EJoão\u00A0\u202FSilva\u200B"))
        assertEquals("João", extractFirstName("Joa\u200B\u0303o Silva"))
        assertEquals("Maria", extractFirstName("Maria\u2007Silva"))
        assertEquals("Maria", extractFirstName("\u2066Maria\u2069 Silva"))
        assertNull(extractFirstName("😎 João"))
        assertNull(extractFirstName("\u200E🔥\u00A0\u202FMaria\u200B Silva"))
        assertNull(extractFirstName("👩\u200D💻 Ana"))
        assertNull(extractFirstName("123 João"))
        assertNull(extractFirstName("😎😎"))
    }

    @Test fun `menuOptionNumber accepts NBSP narrow NBSP and bidi marks around option words and keycaps`() {
        assertEquals(2, menuOptionNumber("opção\u00A02"))
        assertEquals(1, menuOptionNumber("opção\u20071"))
        assertEquals(3, menuOptionNumber("número\u202F3."))
        assertEquals(1, menuOptionNumber("\u200E1️⃣\u200F"))
        assertEquals(1, menuOptionNumber("\u200B\u00A01\u202F"))
        assertNull(menuOptionNumber("1\u00A0hora"))
    }

    @Test fun `menuOptionNumber accepts NFD uppercase and invisible marks in option and number prefixes`() {
        assertEquals(1, menuOptionNumber("OPÇÃO 1"))
        assertEquals(2, menuOptionNumber("NÚMERO 2"))
        assertEquals(1, menuOptionNumber("OPC\u0327A\u0303O 1"))
        assertEquals(1, menuOptionNumber("opc\u200B\u0327a\u0303o 1"))
        assertEquals(1, menuOptionNumber("opc\u0327a\u0303o 1"))
        assertEquals(2, menuOptionNumber("nu\u0301mero 2"))
        assertEquals(1, menuOptionNumber("opc\u0327a\u0303o\u00A01."))
        assertEquals(2, menuOptionNumber("nu\u0301mero\u202F2!"))
        assertNull(menuOptionNumber("opc\u0327a\u0303o 1 hora"))
    }

    @Test fun `normalize handles NBSP narrow NBSP and bidi marks in global commands`() = runBlocking {
        val chat = "chat-norm"
        val main = send(chat, "\u200Emenu\u00A0")
        assertEquals(Step.SERVICE, main.session.step)
        assertTrue(main.reply!!.contains("Agendar horário"))

        val human = send(chat, "falar\u00A0com\u202Fatendente\u200B")
        assertEquals(Step.HUMAN, human.session.step)
    }
}
