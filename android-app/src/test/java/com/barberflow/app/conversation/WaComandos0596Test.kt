package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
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
import org.junit.Assert.assertNotEquals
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
class WaComandos0596Test {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var seq = 0

    @Before
    fun setUp() = runBlocking<Unit> {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 30, menusOnly = true))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveClient(ClientEntity("unconfirmed", "Cliente", "", nameConfirmed = false))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
        dao.insertAppointment(
            AppointmentEntity(
                id = "bk-1",
                clientId = "client",
                professionalId = "barber",
                serviceId = "cut",
                startsAtEpochMs = now + 4 * 3_600_000L,
                endsAtEpochMs = now + 4 * 3_600_000L + 1_800_000L,
                status = "CONFIRMED",
            ),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun send(
        text: String,
        chat: String,
        clientId: String = "client",
        at: Long = now,
        preservePendingPrompt: Boolean = false,
        handoffOnUnrecognized: Boolean = false,
    ): ProcessResult = PersistentConversationCoordinator(db, operational = true).process(
        eventId = "wa0596-${seq++}",
        conversationId = chat,
        clientId = clientId,
        text = text,
        now = at,
        preservePendingPrompt = preservePendingPrompt,
        handoffOnUnrecognized = handoffOnUnrecognized,
    )

    private suspend fun advanceToStep(chat: String, target: Step): ProcessResult {
        var last = send("oi", chat)
        if (target == Step.SERVICE) {
            last = send("1", chat)
            assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
            return last
        }
        send("1", chat)
        last = send("1", chat)
        if (target == Step.PROFESSIONAL) {
            assertEquals(Step.PROFESSIONAL, last.session.step)
            return last
        }
        last = send("1", chat)
        if (target == Step.DATE) {
            assertEquals(Step.DATE, last.session.step)
            return last
        }
        last = send("1", chat)
        if (target == Step.TIME) {
            assertEquals(Step.TIME, last.session.step)
            return last
        }
        last = send("1", chat)
        assertEquals(Step.REVIEW, last.session.step)
        return last
    }

    @Test
    fun `trimCommandFormatting reutiliza delimitadores de comando e preserva interrogacao`() {
        assertEquals("*_~` ", ENGINE_COMMAND_START_TRIM)
        assertEquals("*_~`.,)! ", ENGINE_COMMAND_END_TRIM)
        assertEquals("menu", trimCommandFormatting("*menu*"))
        assertEquals("menu", trimCommandFormatting("*menu!*"))
        assertEquals("voltar", trimCommandFormatting("voltar."))
        assertEquals("reiniciar", trimCommandFormatting(" _reiniciar!)_ "))
        assertEquals("agendamentos", trimCommandFormatting("`agendamentos,`"))
        assertEquals("menu?", trimCommandFormatting("menu?"))
        assertEquals("menu?", trimCommandFormatting("*menu?*"))
        assertEquals("menu?", trimCommandFormatting("menu?!"))
        assertEquals("menu!?", trimCommandFormatting("menu!?"))
        assertEquals("atendente?", trimCommandFormatting("atendente?"))
        assertEquals("falar com o atendente?", trimCommandFormatting("falar com o atendente?"))
        assertEquals("!menu", trimCommandFormatting("!menu"))
        assertEquals(".voltar", trimCommandFormatting(".voltar"))
        assertEquals(",menu", trimCommandFormatting(",menu"))
    }

    @Test
    fun `ConversationEngine normaliza NNBSP e figure space em comandos e recusa perguntas`() {
        val engine = ConversationEngine()
        assertEquals(Step.HUMAN, engine.handle(Session(step = Step.SERVICE), "falar\u202Fcom\u202Fatendente").session.step)
        assertEquals(Step.HUMAN, engine.handle(Session(step = Step.DATE), "\u2007atendente\u2007").session.step)
        assertEquals(Step.PROFESSIONAL, engine.handle(Session(step = Step.DATE), "\u2007voltar\u2007").session.step)
        assertEquals(Step.SERVICE, engine.handle(Session(step = Step.DATE), "\u2007*menu*\u202F").session.step)
        assertEquals("greeting", engine.handle(Session(step = Step.DATE), "*\u202Fmenu\u202F*").messageKey)

        val review = Session(
            step = Step.REVIEW,
            service = "cut",
            professional = "barber",
            date = "20/09",
            time = "14:30",
        )
        val confirmed = engine.handle(review, "\u202Fconfirmar\u202F")
        assertEquals(Step.CONFIRMING, confirmed.session.step)
        assertTrue(confirmed.command is Command.ConfirmBooking)

        for (raw in listOf("confirmar\u202F?", "confirmar\u2007?", "\u202Fconfirmar?\u202F")) {
            val denied = engine.handle(review, raw)
            assertEquals("'$raw' nao deve confirmar", review, denied.session)
            assertNull(denied.command)
            assertTrue(denied.unrecognizedInput)
        }
        val dateSession = Session(step = Step.DATE, service = "cut", professional = "barber")
        for (raw in listOf("atendente\u202F?", "falar\u202Fcom\u202Fatendente?", "\u202F\u2007\u00A0")) {
            val denied = engine.handle(dateSession, raw)
            assertEquals("'$raw' nao deve mudar etapa", dateSession, denied.session)
            assertNull(denied.command)
            assertTrue(denied.unrecognizedInput)
        }
    }

    @Test
    fun `comandos formatados funcionam em SERVICE PROFESSIONAL DATE TIME REVIEW sem erro`() = runBlocking<Unit> {
        val steps = listOf(Step.SERVICE, Step.PROFESSIONAL, Step.DATE, Step.TIME, Step.REVIEW)
        val expectedBackKind = mapOf(
            Step.SERVICE to "MAIN",
            Step.PROFESSIONAL to "SERVICES",
            Step.DATE to "PROFESSIONALS",
            Step.TIME to "DATE",
            Step.REVIEW to "TIME",
        )
        val expectedBackStep = mapOf(
            Step.SERVICE to Step.SERVICE,
            Step.PROFESSIONAL to Step.SERVICE,
            Step.DATE to Step.PROFESSIONAL,
            Step.TIME to Step.DATE,
            Step.REVIEW to Step.TIME,
        )
        for (step in steps) {
            for (cmd in listOf("*menu*", "menu!", "reiniciar!")) {
                val chat = "fmt-$step-${seq++}"
                advanceToStep(chat, step)
                val res = send(cmd, chat)
                assertEquals("$cmd em $step deve ir para SERVICE", Step.SERVICE, res.session.step)
                assertEquals("$cmd em $step deve abrir MAIN", "MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
                assertFalse("$cmd em $step nao pode ser invalido", res.unrecognizedInput)
                assertFalse("$cmd em $step nao pode pedir humano", res.humanRequested)
                assertFalse("$cmd em $step nao pode desistir", res.robotGaveUp)
            }
            val chatAg = "fmt-ag-$step-${seq++}"
            advanceToStep(chatAg, step)
            val ag = send("agendamentos!", chatAg)
            assertEquals("agendamentos! em $step deve ir para SERVICE", Step.SERVICE, ag.session.step)
            assertEquals("agendamentos! em $step deve abrir APPOINTMENTS", "APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatAg))?.kind)
            assertFalse("agendamentos! em $step nao pode ser invalido", ag.unrecognizedInput)
            assertFalse("agendamentos! em $step nao pode pedir humano", ag.humanRequested)

            val chatBack = "fmt-back-$step-${seq++}"
            advanceToStep(chatBack, step)
            val back = send("voltar.", chatBack)
            assertEquals("voltar. em $step deve voltar etapa", expectedBackStep[step], back.session.step)
            assertEquals("voltar. em $step deve abrir menu anterior", expectedBackKind[step], MenuSnapshot.read(db.menus().get(chatBack))?.kind)
            assertFalse("voltar. em $step nao pode ser invalido", back.unrecognizedInput)
            assertFalse("voltar. em $step nao pode pedir humano", back.humanRequested)
        }
        val chatAliases = "fmt-aliases-${seq++}"
        advanceToStep(chatAliases, Step.DATE)
        val meus = send("meus\u202Fagendamentos!", chatAliases)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatAliases))?.kind)
        assertFalse(meus.unrecognizedInput)

        val chatConsult = "fmt-consult-${seq++}"
        advanceToStep(chatConsult, Step.DATE)
        val consult = send("*consultar!*", chatConsult)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatConsult))?.kind)
        assertFalse(consult.unrecognizedInput)
    }

    @Test
    fun `comandos formatados funcionam com pendingPrompt ativo sem serem engolidos`() = runBlocking<Unit> {
        val steps = listOf(Step.SERVICE, Step.PROFESSIONAL, Step.DATE, Step.TIME, Step.REVIEW)
        val expectedBackKind = mapOf(
            Step.SERVICE to "MAIN",
            Step.PROFESSIONAL to "SERVICES",
            Step.DATE to "PROFESSIONALS",
            Step.TIME to "DATE",
            Step.REVIEW to "TIME",
        )
        val expectedBackStep = mapOf(
            Step.SERVICE to Step.SERVICE,
            Step.PROFESSIONAL to Step.SERVICE,
            Step.DATE to Step.PROFESSIONAL,
            Step.TIME to Step.DATE,
            Step.REVIEW to Step.TIME,
        )
        for (step in steps) {
            for (cmd in listOf("*menu*", "menu!", "reiniciar!")) {
                val chat = "pend-$step-${seq++}"
                val before = advanceToStep(chat, step)
                val pendingId = checkNotNull(before.outboxId)
                assertEquals("PENDING", db.dao().outboxMessage(pendingId)?.state)
                val res = send(cmd, chat, preservePendingPrompt = true)
                assertNotNull("$cmd em $step com pendingPrompt deve responder", res.reply)
                assertNotEquals(pendingId, res.outboxId)
                assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
                assertEquals(Step.SERVICE, res.session.step)
                assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
                assertFalse(res.unrecognizedInput)
                assertFalse(res.humanRequested)
            }
            val chatAg = "pend-ag-$step-${seq++}"
            val beforeAg = advanceToStep(chatAg, step)
            val pendingAgId = checkNotNull(beforeAg.outboxId)
            val ag = send("agendamentos!", chatAg, preservePendingPrompt = true)
            assertNotNull(ag.reply)
            assertNotEquals(pendingAgId, ag.outboxId)
            assertEquals("CANCELLED", db.dao().outboxMessage(pendingAgId)?.state)
            assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatAg))?.kind)
            assertFalse(ag.unrecognizedInput)

            val chatBack = "pend-back-$step-${seq++}"
            val beforeBack = advanceToStep(chatBack, step)
            val pendingBackId = checkNotNull(beforeBack.outboxId)
            val back = send("voltar.", chatBack, preservePendingPrompt = true)
            assertNotNull(back.reply)
            assertNotEquals(pendingBackId, back.outboxId)
            assertEquals("CANCELLED", db.dao().outboxMessage(pendingBackId)?.state)
            assertEquals(expectedBackStep[step], back.session.step)
            assertEquals(expectedBackKind[step], MenuSnapshot.read(db.menus().get(chatBack))?.kind)
            assertFalse(back.unrecognizedInput)
        }
    }

    @Test
    fun `voltar formatado funciona em APPOINTMENTS e ACTION mesmo com pendingPrompt`() = runBlocking<Unit> {
        val chatAppt = "appt-back-${seq++}"
        send("oi", chatAppt)
        val appt = send("2", chatAppt)
        val pendingApptId = checkNotNull(appt.outboxId)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatAppt))?.kind)
        val backFromAppt = send("voltar.", chatAppt, preservePendingPrompt = true)
        assertNotNull(backFromAppt.reply)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingApptId)?.state)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatAppt))?.kind)
        assertFalse(backFromAppt.unrecognizedInput)

        val chatAction = "action-back-${seq++}"
        send("oi", chatAction)
        send("2", chatAction)
        val action = send("1", chatAction)
        val pendingActionId = checkNotNull(action.outboxId)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatAction))?.kind)
        val backFromAction = send("voltar.", chatAction, preservePendingPrompt = true)
        assertNotNull(backFromAction.reply)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingActionId)?.state)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatAction))?.kind)
        assertFalse(backFromAction.unrecognizedInput)
    }

    @Test
    fun `comandos com interrogacao sao recusados sem transicao nem handoff`() = runBlocking<Unit> {
        val rejected = listOf(
            "menu?",
            "*menu?*",
            "voltar?",
            "reiniciar?",
            "agendamentos?",
            "atendente?",
            "falar com o atendente?",
            "*atendente?*",
            "atendente?!",
            "atendente!?",
            "atendente\u202F?",
            "!menu",
            ".voltar",
        )
        val steps = listOf(Step.SERVICE, Step.PROFESSIONAL, Step.DATE, Step.TIME, Step.REVIEW)
        for (step in steps) {
            val chat = "q-$step-${seq++}"
            val before = advanceToStep(chat, step)
            val beforeKind = MenuSnapshot.read(db.menus().get(chat))?.kind
            for (raw in rejected) {
                val res = send(raw, chat)
                assertEquals("'$raw' em $step nao pode mudar sessao", before.session, res.session)
                assertEquals("'$raw' em $step nao pode mudar menu", beforeKind, MenuSnapshot.read(db.menus().get(chat))?.kind)
                assertTrue("'$raw' em $step deve ser invalido", res.unrecognizedInput)
                assertFalse("'$raw' em $step nao pode pedir humano", res.humanRequested)
                assertFalse("'$raw' em $step nao pode desistir", res.robotGaveUp)
            }
        }
        val chatMain = "q-main-${seq++}"
        val main = send("oi", chatMain)
        for (raw in rejected) {
            val res = send(raw, chatMain)
            assertEquals("'$raw' em MAIN nao pode mudar sessao", main.session, res.session)
            assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatMain))?.kind)
            assertTrue(res.unrecognizedInput)
            assertFalse(res.humanRequested)
            assertFalse(res.robotGaveUp)
        }
        val chatAppt = "q-appt-${seq++}"
        send("oi", chatAppt)
        val appt = send("2", chatAppt)
        for (raw in listOf("menu?", "voltar?", "agendamentos?", "atendente?", "falar com o atendente?")) {
            val res = send(raw, chatAppt)
            assertEquals(appt.session, res.session)
            assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatAppt))?.kind)
            assertTrue(res.unrecognizedInput)
            assertFalse(res.humanRequested)
            assertFalse(res.robotGaveUp)
        }
        val chatAction = "q-action-${seq++}"
        send("oi", chatAction)
        send("2", chatAction)
        val action = send("1", chatAction)
        for (raw in listOf("menu?", "voltar?", "agendamentos?", "atendente?", "falar com o atendente?")) {
            val res = send(raw, chatAction)
            assertEquals(action.session, res.session)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatAction))?.kind)
            assertTrue(res.unrecognizedInput)
            assertFalse(res.humanRequested)
            assertFalse(res.robotGaveUp)
        }
    }

    @Test
    fun `comandos com interrogacao com pendingPrompt ativo nao disparam comando nem handoff`() = runBlocking<Unit> {
        val rejected = listOf(
            "menu?",
            "voltar?",
            "reiniciar?",
            "agendamentos?",
            "atendente?",
            "falar com o atendente?",
        )
        for (step in listOf(Step.SERVICE, Step.PROFESSIONAL, Step.DATE, Step.TIME, Step.REVIEW)) {
            val chat = "qpend-$step-${seq++}"
            val before = advanceToStep(chat, step)
            val pendingId = checkNotNull(before.outboxId)
            val beforeKind = MenuSnapshot.read(db.menus().get(chat))?.kind
            for (raw in rejected) {
                val res = send(raw, chat, preservePendingPrompt = true)
                assertEquals("'$raw' em $step deve manter sessao", before.session, res.session)
                assertEquals("'$raw' em $step deve manter menu", beforeKind, MenuSnapshot.read(db.menus().get(chat))?.kind)
                assertNull("'$raw' em $step nao deve responder", res.reply)
                assertEquals(pendingId, res.outboxId)
                assertEquals("PENDING", db.dao().outboxMessage(pendingId)?.state)
                assertFalse(res.unrecognizedInput)
                assertFalse(res.humanRequested)
                assertFalse(res.robotGaveUp)
            }
        }
    }

    @Test
    fun `ASK_NAME recusa atendente com interrogacao e aceita formatado ou com NNBSP`() = runBlocking<Unit> {
        val chatDenied = "ask-denied-${seq++}"
        val ask = send("oi", chatDenied, clientId = "unconfirmed")
        val pendingId = checkNotNull(ask.outboxId)
        assertEquals(Step.ASK_NAME, ask.session.step)

        for (raw in listOf("atendente?", "falar com o atendente?", "*atendente?*")) {
            val swallowed = send(raw, chatDenied, clientId = "unconfirmed", preservePendingPrompt = true)
            assertEquals(Step.ASK_NAME, swallowed.session.step)
            assertNull(swallowed.reply)
            assertEquals(pendingId, swallowed.outboxId)
            assertEquals("PENDING", db.dao().outboxMessage(pendingId)?.state)
            assertFalse(swallowed.humanRequested)
            assertFalse(swallowed.robotGaveUp)
        }
        for (raw in listOf("atendente?", "falar com o atendente?", "*atendente?*")) {
            val denied = send(raw, chatDenied, clientId = "unconfirmed")
            assertEquals(Step.ASK_NAME, denied.session.step)
            assertTrue(denied.unrecognizedInput)
            assertFalse(denied.humanRequested)
            assertFalse(denied.robotGaveUp)
        }

        val chatExclaim = "ask-ok-1-${seq++}"
        send("oi", chatExclaim, clientId = "unconfirmed")
        val ok1 = send("*atendente!*", chatExclaim, clientId = "unconfirmed", preservePendingPrompt = true)
        assertEquals(Step.HUMAN, ok1.session.step)
        assertTrue(ok1.humanRequested)
        assertFalse(ok1.robotGaveUp)

        val chatNnbsp = "ask-ok-2-${seq++}"
        send("oi", chatNnbsp, clientId = "unconfirmed")
        val ok2 = send("falar\u202Fcom\u202Fatendente", chatNnbsp, clientId = "unconfirmed", preservePendingPrompt = true)
        assertEquals(Step.HUMAN, ok2.session.step)
        assertTrue(ok2.humanRequested)
        assertFalse(ok2.robotGaveUp)
    }

    @Test
    fun `timedOut aceita agendamentos formatado e recusa agendamentos com interrogacao`() = runBlocking<Unit> {
        val later = now + 31 * 60_000L
        val chatOk = "to-ok-${seq++}"
        advanceToStep(chatOk, Step.DATE)
        val ok = send("agendamentos!", chatOk, at = later)
        assertEquals(Step.SERVICE, ok.session.step)
        assertEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatOk))?.kind)
        assertFalse(ok.unrecognizedInput)

        val chatDenied = "to-denied-${seq++}"
        advanceToStep(chatDenied, Step.DATE)
        val denied = send("agendamentos?", chatDenied, at = later)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatDenied))?.kind)
        assertNotEquals("APPOINTMENTS", MenuSnapshot.read(db.menus().get(chatDenied))?.kind)
        assertNotNull(denied.reply)
        assertFalse(denied.humanRequested)
        assertFalse(denied.robotGaveUp)
    }

    @Test
    fun `inputs numericos e texto livre preservam comportamento existente`() = runBlocking<Unit> {
        assertEquals(1, menuOptionNumber("1!"))
        assertNull(menuOptionNumber("1?"))
        assertEquals("Maria Silva", parseClientName("Maria Silva."))
        assertNull(parseClientName("Maria?"))
        assertEquals("*Corte VIP*", ConversationEngine().handle(Session(step = Step.SERVICE), "*Corte VIP*").session.service)

        val chat = "num-${seq++}"
        send("oi", chat)
        val denied = send("1?", chat)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertTrue(denied.unrecognizedInput)

        val accepted = send("1!", chat)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertFalse(accepted.unrecognizedInput)
    }
}
