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
import kotlinx.coroutines.flow.first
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
import java.util.Locale

/**
 * T43 — Covers customer-name personalization across all 4 styles and every defect fixed in items a..k.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BotCommunicationPolishTest {
    private lateinit var db: AppDatabase
    // Wednesday 2026-09-16 at 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var seq = 0

    private data class StyleCase(
        val id: String,
        val emojis: Boolean,
        val formal: Boolean,
        val concise: Boolean,
    )

    private val allStyles = listOf(
        StyleCase(ConversationStyles.PADRAO, emojis = true, formal = false, concise = false),
        StyleCase(ConversationStyles.FORMAL, emojis = false, formal = true, concise = false),
        StyleCase(ConversationStyles.DESCONTRAIDO, emojis = true, formal = false, concise = false),
        StyleCase(ConversationStyles.ENXUTO, emojis = false, formal = false, concise = true),
    )

    private val decorativeEmojiRegex = Regex(
        "[\\x{1F000}-\\x{1FAFF}\\x{1F1E6}-\\x{1F1FF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{2300}-\\x{23FF}\\x{2139}\\x{FE00}-\\x{FE0F}\\x{200D}]",
    )

    private suspend fun setStyle(style: StyleCase) {
        db.dao().saveConversationPreferences(
            ConversationPreferencesEntity(
                timeoutMinutes = 30,
                menusOnly = true,
                stylePresetId = style.id,
                styleEmojis = style.emojis,
                styleFormal = style.formal,
                styleConcise = style.concise,
            ),
        )
    }

    private suspend fun send(
        text: String,
        chat: String = "chat",
        clientId: String = "client",
        at: Long = now,
    ): ProcessResult = PersistentConversationCoordinator(db).process("t43-${seq++}", chat, clientId, text, at)

    private fun assertNoDecorativeEmojis(context: String, reply: String) {
        val strippedKeycaps = (0..10).fold(reply) { acc, n -> acc.replace(MenuCopy.numberPrefix(n), "") }
        assertFalse("$context não pode conter emoji decorativo:\n$reply", decorativeEmojiRegex.containsMatchIn(strippedKeycaps))
    }

    private fun assertNoLeaksOrDanglingComma(context: String, reply: String) {
        assertFalse("$context não pode conter 'null':\n$reply", reply.contains("null", ignoreCase = true))
        assertFalse("$context não pode conter '{':\n$reply", reply.contains("{"))
        assertFalse("$context não pode conter '}':\n$reply", reply.contains("}"))
        assertFalse("$context não pode ter vírgula sobrando antes de pontuação:\n$reply", Regex(",\\s*[!.?]").containsMatchIn(reply))
        assertFalse("$context não pode começar com vírgula:\n$reply", reply.trimStart().startsWith(","))
    }

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 4000))
        db.dao().saveProfessional(ProfessionalEntity("rafa", "Rafa"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("rafa", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "rafa", 3, 9 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "rafa", 4, 9 * 60, 18 * 60))
        db.dao().saveClient(ClientEntity("client", "carlos eduardo", "", source = null, nameConfirmed = true))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `extractFirstName capitalizes first word and rejects phones technical ids and non names`() {
        assertEquals("Carlos", extractFirstName("carlos eduardo"))
        assertEquals("Ana", extractFirstName("  ANA   CLARA  "))
        assertEquals("Élder", extractFirstName("élder silva"))
        assertEquals("Jo", extractFirstName("jo"))

        assertNull(extractFirstName(""))
        assertNull(extractFirstName("   "))
        assertNull(extractFirstName("A"))
        assertNull(extractFirstName("+55 11 99999-8888"))
        assertNull(extractFirstName("11988887777"))
        assertNull(extractFirstName("(11) 98765-4321"))
        assertNull(extractFirstName("Contato 99999-1234"))
        assertNull(extractFirstName("wa:0123456789abcdef"))
        assertNull(extractFirstName("😀 Carlos"))
        assertNull(extractFirstName("Carlos\nSilva"))
    }

    @Test
    fun `extractFirstName and parseClientName normalize NFD accents and trim edge hyphens and apostrophes`() {
        assertEquals("João", extractFirstName("Joa\u0303o Silva"))
        assertEquals("João", extractFirstName("Joa\u200B\u0303o Silva"))
        assertEquals("Maria", extractFirstName("Maria\u2007Silva"))
        assertEquals("Élder", extractFirstName("E\u0301lder Silva"))
        assertEquals("Carlos", extractFirstName("-Carlos Silva"))
        assertEquals("Carlos", extractFirstName("Carlos-"))
        assertEquals("Ana", extractFirstName("'Ana' Paula"))
        assertEquals("Ana-clara", extractFirstName("Ana-Clara"))
        assertEquals("D'ávila", extractFirstName("D'Ávila"))
        assertNull(extractFirstName("---a---"))
        assertNull(extractFirstName("---"))

        assertEquals("João", parseClientName("Joa\u0303o"))
        assertEquals("João", parseClientName("Joa\u200B\u0303o"))
        assertEquals("Maria Silva", parseClientName("Maria\u2007Silva"))
        assertEquals("Carlos", parseClientName("-Carlos"))
        assertEquals("Carlos", parseClientName("Carlos-"))
        assertEquals("Ana", parseClientName("'Ana'"))
        assertEquals("Ana Clara", parseClientName("Ana -Clara"))
        assertEquals("Ana-clara D'ávila", parseClientName("Ana-Clara D'Ávila"))
        assertNull(parseClientName("---a---"))
        assertNull(parseClientName("Carlos - Silva"))
    }

    @Test
    fun `extractFirstName accepts curly apostrophes and still rejects leading emoji`() {
        assertEquals("D'ávila", extractFirstName("D\u2019\u00C1vila Maria"))
        assertEquals("D'ávila", extractFirstName("D\u2018\u00C1vila Maria"))
        assertEquals("D'ávila", extractFirstName("D\u00B4\u00C1vila Maria"))
        assertEquals("D'ávila", extractFirstName("D`\u00C1vila Maria"))
        assertEquals("D'ávila", extractFirstName("D\u2019A\u0301vila Maria"))
        assertNull(extractFirstName("😀 Carlos"))
        assertNull(extractFirstName("\u2019\u2018"))
    }

    @Test
    fun `returning client is greeted and confirmed by first name in each style voice and not in middle menus`() = runBlocking {
        val expectedGreetingPrefix = mapOf(
            ConversationStyles.PADRAO to "*Olá, Carlos!*",
            ConversationStyles.FORMAL to "*Olá, Carlos.*",
            ConversationStyles.DESCONTRAIDO to "*Oi, Carlos!*",
            ConversationStyles.ENXUTO to "*Carlos*, olá!",
        )
        val expectedConfirmedSnippet = mapOf(
            ConversationStyles.PADRAO to "*Horário confirmado*, *Carlos*!",
            ConversationStyles.FORMAL to "*Horário confirmado, Carlos.*",
            ConversationStyles.DESCONTRAIDO to "*Fechou, Carlos!*",
            ConversationStyles.ENXUTO to "*Carlos*, confirmado!",
        )
        val expectedRescheduledSnippet = mapOf(
            ConversationStyles.PADRAO to "*Agendamento reagendado*, *Carlos*!",
            ConversationStyles.FORMAL to "*Agendamento atualizado com sucesso, Carlos.*",
            ConversationStyles.DESCONTRAIDO to "*Remarcado, Carlos!*",
            ConversationStyles.ENXUTO to "*Carlos*, remarcado.",
        )
        val expectedCancelledSnippet = mapOf(
            ConversationStyles.PADRAO to "*Agendamento cancelado*, *Carlos*.",
            ConversationStyles.FORMAL to "*Agendamento cancelado, Carlos.*",
            ConversationStyles.DESCONTRAIDO to "*Tudo certo, Carlos, horário cancelado!*",
            ConversationStyles.ENXUTO to "*Carlos*, cancelado.",
        )

        for (style in allStyles) {
            setStyle(style)
            val chat = "chat-name-${style.id.lowercase(Locale.ROOT)}"

            val greeting = send("oi", chat = chat).reply!!
            assertNoLeaksOrDanglingComma("${style.id} greeting", greeting)
            assertTrue("${style.id} greeting:\n$greeting", greeting.contains(expectedGreetingPrefix.getValue(style.id)))
            assertFalse("${style.id} deve usar só o primeiro nome:\n$greeting", greeting.contains("Eduardo", ignoreCase = true))

            // Middle menus must NOT repeat the client's name.
            val services = send("1", chat = chat).reply!!
            val professionals = send("1", chat = chat).reply!!
            val dates = send("1", chat = chat).reply!!
            val times = send("1", chat = chat).reply!!
            val review = send("1", chat = chat).reply!!
            for ((stepName, reply) in listOf("services" to services, "professionals" to professionals, "dates" to dates, "times" to times, "review" to review)) {
                assertFalse("${style.id} $stepName não deve repetir o nome do cliente:\n$reply", reply.contains("Carlos", ignoreCase = true))
            }

            val confirmed = send("1", chat = chat).reply!!
            assertNoLeaksOrDanglingComma("${style.id} confirmed", confirmed)
            assertTrue("${style.id} confirmed:\n$confirmed", confirmed.contains(expectedConfirmedSnippet.getValue(style.id)))

            // Reschedule calls the client by first name.
            send("menu", chat = chat)
            send("2", chat = chat)
            send("1", chat = chat)
            send("1", chat = chat) // Reagendar
            send("2", chat = chat) // Amanhã 17/09
            send("1", chat = chat) // 09:00
            val rescheduled = send("1", chat = chat).reply!!
            assertNoLeaksOrDanglingComma("${style.id} rescheduled", rescheduled)
            assertTrue("${style.id} rescheduled:\n$rescheduled", rescheduled.contains(expectedRescheduledSnippet.getValue(style.id)))

            // Cancel calls the client by first name.
            send("menu", chat = chat)
            send("2", chat = chat)
            send("1", chat = chat)
            send("2", chat = chat) // Cancelar
            val cancelled = send("1", chat = chat).reply!!
            assertNoLeaksOrDanglingComma("${style.id} cancelled", cancelled)
            assertTrue("${style.id} cancelled:\n$cancelled", cancelled.contains(expectedCancelledSnippet.getValue(style.id)))

            // Timeout return calls the client by first name.
            val expired = send("oi", chat = chat, at = now + 31 * minute).reply!!
            assertNoLeaksOrDanglingComma("${style.id} expired", expired)
            assertTrue("${style.id} expired deve chamar pelo primeiro nome:\n$expired", expired.contains("Carlos"))
        }
    }

    @Test
    fun `unconfirmed client and phone shaped name never leak alias phone null or dangling comma`() = runBlocking {
        db.dao().saveClient(ClientEntity("unconfirmed", "Contato Notificação", "+5511999998888", source = "whatsapp", nameConfirmed = false))
        db.dao().saveClient(ClientEntity("phone-name", "+55 11 99999-8888", "+5511999998888", source = null, nameConfirmed = true))

        for (style in allStyles) {
            setStyle(style)

            val unconfirmedReply = send("oi", chat = "unconf-${style.id}", clientId = "unconfirmed").reply!!
            assertNoLeaksOrDanglingComma("${style.id} unconfirmed", unconfirmedReply)
            assertFalse("${style.id} não pode vazar rótulo provisório:\n$unconfirmedReply", unconfirmedReply.contains("Contato Notificação"))
            assertFalse("${style.id} não pode vazar telefone:\n$unconfirmedReply", unconfirmedReply.contains("99999"))

            val phoneNameReply = send("oi", chat = "phone-${style.id}", clientId = "phone-name").reply!!
            assertNoLeaksOrDanglingComma("${style.id} phone-name", phoneNameReply)
            assertFalse("${style.id} não pode chamar cliente pelo telefone:\n$phoneNameReply", phoneNameReply.contains("99999"))
            assertFalse("${style.id} não pode usar +55 como nome:\n$phoneNameReply", phoneNameReply.contains("+55"))
        }
    }

    @Test
    fun `item a - expired conversation never repeats the help question in formal or any other style`() = runBlocking {
        for (style in allStyles) {
            setStyle(style)
            val chat = "exp-${style.id}"
            send("oi", chat = chat)
            send("1", chat = chat)

            val expired = send("1", chat = chat, at = now + 31 * minute).reply!!
            assertNoLeaksOrDanglingComma("${style.id} expired", expired)
            assertEquals(
                "${style.id} não pode repetir pergunta na conversa expirada:\n$expired",
                1,
                expired.count { it == '?' },
            )
            assertEquals(
                "${style.id} 'Como podemos ajudar?' deve aparecer exatamente uma vez:\n$expired",
                1,
                Regex(Regex.escape("Como podemos ajudar?")).findAll(expired).count(),
            )
            assertFalse(
                "${style.id} não pode conter 'Como podemos ajudá-lo?' junto do menu:\n$expired",
                expired.contains("Como podemos ajudá-lo?"),
            )
            assertTrue("${style.id} deve chamar pelo primeiro nome:\n$expired", expired.contains("Carlos"))
        }
    }

    @Test
    fun `item b - name registered and invalid name use style specific copy without emojis in formal and enxuto`() = runBlocking {
        val registeredReplies = mutableListOf<String>()
        val invalidReplies = mutableListOf<String>()

        for (style in allStyles) {
            setStyle(style)
            val clientId = "new-${style.id}"
            val chat = "chat-new-${style.id}"
            db.dao().saveClient(ClientEntity(clientId, "Contato Zap", "", source = "whatsapp", nameConfirmed = false))

            val ask = send("oi", chat = chat, clientId = clientId).reply!!
            assertTrue(ask.contains("nome", ignoreCase = true))

            val invalid = send("12345", chat = chat, clientId = clientId)
            assertEquals(Step.ASK_NAME, invalid.session.step)
            assertTrue(invalid.unrecognizedInput)
            val invalidReply = requireNotNull(invalid.reply)
            assertTrue("${style.id} erro de nome deve pedir o nome:\n$invalidReply", invalidReply.contains("nome", ignoreCase = true))
            invalidReplies += invalidReply

            val registered = send("Carlos Silva", chat = chat, clientId = clientId)
            assertEquals(Step.SERVICE, registered.session.step)
            assertFalse(registered.unrecognizedInput)
            val registeredReply = requireNotNull(registered.reply)
            assertTrue("${style.id} deve cumprimentar Carlos Silva:\n$registeredReply", registeredReply.contains("Carlos Silva"))
            assertTrue("${style.id} deve mostrar menu principal:\n$registeredReply", registeredReply.contains("1️⃣ *Agendar horário*"))
            registeredReplies += registeredReply

            if (!style.emojis) {
                assertNoDecorativeEmojis("${style.id} name_invalid", invalidReply)
                assertNoDecorativeEmojis("${style.id} name_registered", registeredReply)
            }
        }

        assertEquals("Os 4 estilos devem ter falas diferentes para nome inválido", 4, invalidReplies.toSet().size)
        assertEquals("Os 4 estilos devem ter falas diferentes após cadastro do nome", 4, registeredReplies.toSet().size)
    }

    @Test
    fun `item c - invalid service and professional inputs resend list with zero main menu footer`() = runBlocking {
        setStyle(allStyles.first())
        send("oi")
        send("1") // Services

        val invalidService = send("99")
        assertEquals(Step.SERVICE, invalidService.session.step)
        assertTrue(invalidService.unrecognizedInput)
        val serviceReply = requireNotNull(invalidService.reply)
        assertTrue("Erro de serviço deve reenviar a lista:\n$serviceReply", serviceReply.contains("1️⃣ Corte"))
        assertTrue("Erro de serviço deve manter '0️⃣ Menu principal':\n$serviceReply", serviceReply.contains("0️⃣ Menu principal"))

        send("1") // Corte -> Professionals
        val invalidProf = send("abc")
        assertEquals(Step.PROFESSIONAL, invalidProf.session.step)
        assertTrue(invalidProf.unrecognizedInput)
        val profReply = requireNotNull(invalidProf.reply)
        assertTrue("Erro de profissional deve reenviar a lista:\n$profReply", profReply.contains("1️⃣ Rafa"))
        assertTrue("Erro de profissional deve manter '0️⃣ Menu principal':\n$profReply", profReply.contains("0️⃣ Menu principal"))
    }

    @Test
    fun `item d - invalid input in main menu re-shows main menu instead of falling into service list`() = runBlocking {
        setStyle(allStyles.first())
        send("oi")
        assertEquals("MAIN", db.menus().get("chat")?.kind)

        val invalidMain = send("9")
        assertEquals(Step.SERVICE, invalidMain.session.step)
        assertTrue(invalidMain.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat")?.kind)

        val reply = requireNotNull(invalidMain.reply)
        assertTrue("Deve avisar que não entendeu:\n$reply", reply.contains(MessageTemplates.defaultBody("invalid")))
        assertTrue("Deve reexibir o menu principal:\n$reply", reply.contains("1️⃣ *Agendar horário*"))
        assertTrue("Deve reexibir opção 2 do menu principal:\n$reply", reply.contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertTrue("Deve reexibir opção 3 do menu principal:\n$reply", reply.contains("3️⃣ *Falar com atendente*"))
        assertFalse("Não pode cair na mensagem de escolher serviço:\n$reply", reply.contains("Escolha um serviço pelo *número*"))

        // Next valid option "1" still opens the services menu cleanly.
        val services = send("1")
        assertFalse(services.unrecognizedInput)
        assertTrue(services.reply!!.contains("1️⃣ Corte"))
        assertEquals("SERVICES", db.menus().get("chat")?.kind)
    }

    @Test
    fun `item e - invalid date and time inputs do not duplicate the numbered instruction`() = runBlocking {
        setStyle(allStyles.first())
        listOf("oi", "1", "1", "1").forEach { send(it) }

        val invalidDate = send("abc")
        assertEquals(Step.DATE, invalidDate.session.step)
        assertTrue(invalidDate.unrecognizedInput)
        val dateReply = requireNotNull(invalidDate.reply)
        assertEquals(
            "Instrução do dia não pode duplicar:\n$dateReply",
            1,
            Regex(Regex.escape("Responda com o *número* do dia.")).findAll(dateReply).count(),
        )
        assertTrue(dateReply.contains("1️⃣ Hoje 16/09"))
        assertTrue(dateReply.contains("0️⃣ Menu principal"))

        send("1") // Hoje 16/09 -> TIME
        val invalidTime = send("99")
        assertEquals(Step.TIME, invalidTime.session.step)
        assertTrue(invalidTime.unrecognizedInput)
        val timeReply = requireNotNull(invalidTime.reply)
        assertEquals(
            "Instrução do horário não pode duplicar:\n$timeReply",
            1,
            Regex(Regex.escape("Responda com o *número* do horário.")).findAll(timeReply).count(),
        )
        assertTrue(timeReply.contains("1️⃣ 09:30"))
        assertTrue(timeReply.contains("0️⃣ Menu principal"))
    }

    @Test
    fun `item f - formal and enxuto suppress decorative emojis in details and time headers while keeping option keycaps`() = runBlocking {
        for (style in allStyles.filter { !it.emojis }) {
            setStyle(style)
            val chat = "no-emoji-${style.id}"

            val menu = send("oi", chat = chat).reply!!
            val services = send("1", chat = chat).reply!!
            val profs = send("1", chat = chat).reply!!
            val dates = send("1", chat = chat).reply!!
            val times = send("1", chat = chat).reply!!
            assertTrue("${style.id} deve usar cabeçalho *Manhã* sem emoji:\n$times", times.contains("*Manhã*"))
            assertTrue("${style.id} deve usar cabeçalho *Tarde* sem emoji:\n$times", times.contains("*Tarde*"))
            assertFalse("${style.id} não pode conter 🌅:\n$times", times.contains("🌅"))
            assertFalse("${style.id} não pode conter ☀️:\n$times", times.contains("☀️"))
            assertTrue("${style.id} deve manter números-emoji 1️⃣..0️⃣:\n$times", times.contains("1️⃣ 09:30") && times.contains("0️⃣ Menu principal"))

            val review = send("1", chat = chat).reply!!
            val confirmed = send("1", chat = chat).reply!!
            assertTrue(confirmed.contains("*Dia:* quarta, 16/09/2026"))
            assertTrue(confirmed.contains("*Hora:* 09:30"))

            // Reschedule
            send("menu", chat = chat)
            send("2", chat = chat)
            send("1", chat = chat)
            send("1", chat = chat)
            send("2", chat = chat)
            send("1", chat = chat)
            val rescheduled = send("1", chat = chat).reply!!

            // Cancel
            send("menu", chat = chat)
            send("2", chat = chat)
            send("1", chat = chat)
            send("2", chat = chat)
            val cancelled = send("1", chat = chat).reply!!

            for ((label, reply) in listOf(
                "menu" to menu,
                "services" to services,
                "profs" to profs,
                "dates" to dates,
                "times" to times,
                "review" to review,
                "confirmed" to confirmed,
                "rescheduled" to rescheduled,
                "cancelled" to cancelled,
            )) {
                assertNoDecorativeEmojis("${style.id} $label", reply)
            }
        }
    }

    @Test
    fun `item g - cancellation puts summary before menu cta and rescheduling shows date and time once`() = runBlocking {
        setStyle(allStyles.first())
        listOf("oi", "1", "1", "1", "1", "1", "1").forEach { send(it) }

        // Reschedule to tomorrow 09:00
        listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
        val rescheduled = send("1").reply!!
        assertEquals("Data na remarcação deve aparecer uma única vez:\n$rescheduled", 1, Regex("17/09/2026").findAll(rescheduled).count())
        assertEquals("Hora na remarcação deve aparecer uma única vez:\n$rescheduled", 1, Regex("09:00").findAll(rescheduled).count())
        assertTrue("Remarcação deve incluir o serviço:\n$rescheduled", rescheduled.contains("Corte"))
        assertTrue("Remarcação deve incluir o profissional:\n$rescheduled", rescheduled.contains("Rafa"))

        // Cancel
        listOf("menu", "2", "1", "2").forEach { send(it) }
        val cancelled = send("1").reply!!
        val summaryIndex = cancelled.indexOf("*Corte* com *Rafa*, quinta, 17/09/2026 às 09:00.")
        val ctaIndex = cancelled.indexOf("Para marcar outro horário, volte ao menu principal.")
        assertTrue("Cancelamento deve conter o resumo:\n$cancelled", summaryIndex >= 0)
        assertTrue("Cancelamento deve conter orientação de novo agendamento:\n$cancelled", ctaIndex >= 0)
        assertTrue("Resumo deve vir ANTES de 'Para marcar outro horário, volte ao menu principal.':\n$cancelled", summaryIndex < ctaIndex)
    }

    @Test
    fun `item h - menus do not repeat free text menu or voltar commands above zero main menu`() = runBlocking {
        setStyle(allStyles.first())
        // Book once so appointments list is non-empty too.
        listOf("oi", "1", "1", "1", "1", "1", "1").forEach { send(it) }

        send("menu")
        val services = send("1").reply!!
        assertTrue(services.contains("0️⃣ Menu principal"))
        assertFalse("Menu de serviços não deve dizer 'ou digite *menu* para voltar':\n$services", services.contains("ou digite *menu*"))

        val professionals = send("1").reply!!
        assertTrue(professionals.contains("0️⃣ Menu principal"))
        assertFalse("Menu de profissionais não deve dizer 'ou digite *voltar*':\n$professionals", professionals.contains("ou digite *voltar*"))

        send("menu")
        val appointments = send("2").reply!!
        assertTrue(appointments.contains("0️⃣ Menu principal"))
        assertFalse("Menu de agendamentos não deve dizer 'ou digite *menu* para voltar':\n$appointments", appointments.contains("ou digite *menu*"))
    }

    @Test
    fun `item i - enxuto style label is Curto e direto`() {
        assertEquals("Curto e direto", ConversationStyles.label(ConversationStyles.ENXUTO))
    }

    @Test
    fun `item j - loser of last free slot of the day receives numbered day list and DATE snapshot to pick another day`() = runBlocking {
        setStyle(allStyles.first())
        // Narrow Wednesday to a single 30-min slot (09:30..10:00); Thursday keeps full 09:00..18:00.
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-last", "rafa", 3, 9 * 60 + 30, 10 * 60))
        db.dao().saveClient(ClientEntity("client-b", "Bruno Costa", "", source = null, nameConfirmed = true))

        // Both clients reach REVIEW for the ONLY remaining Wednesday slot (09:30).
        for (input in listOf("oi", "1", "1", "1", "1", "1")) {
            send(input, chat = "chat-a", clientId = "client")
            send(input, chat = "chat-b", clientId = "client-b")
        }
        assertEquals("REVIEW", db.dao().conversation("chat-a")?.step)
        assertEquals("REVIEW", db.dao().conversation("chat-b")?.step)

        // Client A wins the last slot.
        val winner = send("1", chat = "chat-a", clientId = "client")
        assertEquals(Step.COMPLETE, winner.session.step)

        // Client B loses the last slot and must get Step.DATE + numbered list of days + MenuSnapshot("DATE").
        val loser = send("1", chat = "chat-b", clientId = "client-b")
        assertEquals(Step.DATE, loser.session.step)
        val loserReply = requireNotNull(loser.reply)
        assertTrue("Deve avisar que o horário foi ocupado:\n$loserReply", loserReply.contains("Esse horário acabou de ser ocupado."))
        assertTrue("Deve avisar que não há horários livres nesse dia:\n$loserReply", loserReply.contains("Sem horários livres nesse dia. Escolha outro dia:"))
        assertTrue("Deve mostrar a lista numerada de dias:\n$loserReply", loserReply.contains("1️⃣ Amanhã 17/09") && !loserReply.contains("Hoje"))
        assertTrue("Deve incluir instrução do dia e 0 Menu principal:\n$loserReply", loserReply.contains("Responda com o *número* do dia.") && loserReply.contains("0️⃣ Menu principal"))
        assertEquals("DATE", db.menus().get("chat-b")?.kind)

        // Today is full, so it is no longer offered: option 1 is Amanhã 17/09.
        val tomorrowSlots = send("1", chat = "chat-b", clientId = "client-b")
        assertEquals(Step.TIME, tomorrowSlots.session.step)
        assertTrue("Deve listar horários de amanhã:\n${tomorrowSlots.reply}", tomorrowSlots.reply!!.contains("1️⃣ 09:00"))
        val reviewB = send("1", chat = "chat-b", clientId = "client-b")
        assertEquals(Step.REVIEW, reviewB.session.step)
        assertTrue(reviewB.reply!!.contains("*Dia:* quinta, 17/09/2026"))
        val doneB = send("1", chat = "chat-b", clientId = "client-b")
        assertEquals(Step.COMPLETE, doneB.session.step)
        assertEquals(2, db.dao().appointments().first().size)
    }

    @Test
    fun `item k - services professionals and appointments with more than 10 items paginate cleanly without 11`() = runBlocking {
        setStyle(allStyles.first())

        // Seed 12 active services (replace the single default one).
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 4000, active = false))
        for (i in 1..12) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000))
        }
        // Seed 11 active professionals (+ "Qualquer disponível" = 12 options).
        db.dao().saveProfessional(ProfessionalEntity("rafa", "Rafa", active = false))
        for (i in 1..11) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveProfessional(ProfessionalEntity("prof-$code", "Barbeiro $code", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("wh-$code", "prof-$code", 3, 9 * 60, 18 * 60))
            for (j in 1..12) {
                val svcCode = "%02d".format(Locale.ROOT, j)
                db.dao().saveProfessionalService(ProfessionalServiceEntity("prof-$code", "svc-$svcCode"))
            }
        }

        // 1) SERVICES pagination (12 items => 9 + Ver mais, then 3 + Anteriores).
        send("oi", chat = "chat-pag")
        val svcPage1 = send("1", chat = "chat-pag").reply!!
        assertTrue(svcPage1.contains("1️⃣ Serviço 01"))
        assertTrue(svcPage1.contains("9️⃣ Serviço 09"))
        assertTrue(svcPage1.contains("🔟 Ver mais"))
        assertFalse(svcPage1.contains("Anteriores"))
        assertFalse(svcPage1.contains("*11.*"))

        val svcPage2 = send("10", chat = "chat-pag").reply!!
        assertTrue(svcPage2.contains("1️⃣ Serviço 10"))
        assertTrue(svcPage2.contains("2️⃣ Serviço 11"))
        assertTrue(svcPage2.contains("3️⃣ Serviço 12"))
        assertTrue(svcPage2.contains("4️⃣ Anteriores"))
        assertFalse(svcPage2.contains("Ver mais"))
        assertFalse(svcPage2.contains("*11.*"))

        // Back to page 1 and forward to page 2 again.
        val svcBack = send("4", chat = "chat-pag").reply!!
        assertEquals(svcPage1, svcBack)
        send("10", chat = "chat-pag")

        // Select option 2 on page 2 => Serviço 11 -> opens PROFESSIONALS page 1.
        val profResult = send("2", chat = "chat-pag")
        assertEquals(Step.PROFESSIONAL, profResult.session.step)
        assertEquals("svc-11", profResult.session.service)
        val profPage1 = requireNotNull(profResult.reply)
        assertTrue(profPage1.contains("1️⃣ Barbeiro 01"))
        assertTrue(profPage1.contains("8️⃣ Barbeiro 08"))
        assertTrue(profPage1.contains("9️⃣ Ver mais"))
        assertFalse(profPage1.contains("*11.*"))

        // 2) PROFESSIONALS pagination (11 + Qualquer disponível = 12 options).
        val profPage2 = send("9", chat = "chat-pag").reply!!
        assertTrue(profPage2.contains("1️⃣ Barbeiro 09"))
        assertTrue(profPage2.contains("3️⃣ Barbeiro 11"))
        assertTrue(profPage2.contains("4️⃣ Qualquer disponível"))
        assertTrue(profPage2.contains("5️⃣ Anteriores"))
        assertFalse(profPage2.contains("*11.*"))

        val dateResult = send("3", chat = "chat-pag")
        assertEquals(Step.DATE, dateResult.session.step)
        assertEquals("prof-11", dateResult.session.professional)

        // 3) APPOINTMENTS pagination (12 upcoming appointments).
        for (i in 1..12) {
            val code = "%02d".format(Locale.ROOT, i)
            val start = now + i * 60 * minute
            db.dao().insertAppointment(
                AppointmentEntity("bk-$code", "client", "prof-01", "svc-01", start, start + 30 * minute, "CONFIRMED"),
            )
        }
        send("menu", chat = "chat-appt")
        val apptPage1 = send("2", chat = "chat-appt").reply!!
        assertTrue(apptPage1.contains("1️⃣ Serviço 01 com Barbeiro 01"))
        assertTrue(apptPage1.contains("🔟 Ver mais"))
        assertFalse(apptPage1.contains("Anteriores"))
        assertFalse(apptPage1.contains("*11.*"))

        val apptPage2 = send("10", chat = "chat-appt").reply!!
        assertTrue(apptPage2.contains("1️⃣ Serviço 01 com Barbeiro 01, quarta, 16/09/2026 às 19:00"))
        assertTrue(apptPage2.contains("2️⃣ Serviço 01 com Barbeiro 01, quarta, 16/09/2026 às 20:00"))
        assertTrue(apptPage2.contains("3️⃣ Serviço 01 com Barbeiro 01, quarta, 16/09/2026 às 21:00"))
        assertTrue(apptPage2.contains("4️⃣ Anteriores"))
        assertFalse(apptPage2.contains("10:00"))
        assertFalse(apptPage2.contains("Ver mais"))
        assertFalse(apptPage2.contains("*11.*"))

        val apptBack = send("4", chat = "chat-appt").reply!!
        assertEquals(apptPage1, apptBack)
        send("10", chat = "chat-appt")

        // Option 2 on page 2 corresponds to the 11th appointment (bk-11).
        val actionMenu = send("2", chat = "chat-appt").reply!!
        assertTrue(actionMenu.contains("1️⃣ *Reagendar*"))
        assertTrue(actionMenu.contains("2️⃣ *Cancelar*"))
        val cancelReview = send("2", chat = "chat-appt")
        assertEquals(Step.REVIEW, cancelReview.session.step)
        assertEquals("bk-11", cancelReview.session.targetAppointmentId)
    }

    @Test
    fun `reply after completed action never duplicates completion sentence or menu hint across all styles`() = runBlocking {
        for (style in allStyles) {
            setStyle(style)
            val chat = "complete-${style.id.lowercase(Locale.ROOT)}"
            val completed = listOf("oi", "1", "1", "1", "1", "1", "1").map { send(it, chat = chat) }.last()
            assertEquals(Step.COMPLETE, completed.session.step)

            val followUp = send("Obrigado", chat = chat)
            assertEquals(Step.COMPLETE, followUp.session.step)
            assertFalse(followUp.unrecognizedInput)
            val reply = requireNotNull(followUp.reply)
            assertNoLeaksOrDanglingComma("${style.id} complete", reply)
            assertFalse(
                "${style.id} não pode repetir 'Esta ação já foi concluída.':\n$reply",
                reply.contains("Esta ação já foi concluída."),
            )
            // Só números: a introdução do estilo e a opção "0️⃣ Menu principal"; nenhuma palavra para digitar.
            val expectedIntro = ConversationStyles.body("complete_menus", style.id, style.emojis, style.formal, style.concise)
            assertTrue("${style.id} deve manter a introdução do estilo:\n$reply", reply.startsWith(expectedIntro))
            assertEquals("${style.id} resposta inteira:\n$reply", "$expectedIntro\n\n0️⃣ Menu principal", reply)
            assertFalse("${style.id} não pode pedir a palavra menu:\n$reply", reply.contains("*menu*"))
            assertFalse("${style.id} não pode pedir a palavra agendamentos:\n$reply", reply.contains("*agendamentos*"))
            if (!style.emojis) {
                assertNoDecorativeEmojis("${style.id} complete", reply)
            }
        }
    }
}
