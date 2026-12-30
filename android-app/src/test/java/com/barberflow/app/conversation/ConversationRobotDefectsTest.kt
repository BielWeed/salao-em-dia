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
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.mensagens.parseWhatsAppMarkdown
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.flow.first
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

/**
 * Testes de regressão (TDD) para os 4 defeitos D1..D4 do robô de conversa.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationRobotDefectsTest {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var seq = 0

    private suspend fun send(
        text: String,
        chat: String = "chat",
        clientId: String = "client",
        at: Long = now,
    ): ProcessResult = PersistentConversationCoordinator(db).process("def-${seq++}", chat, clientId, text, at)

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        // No salão cada profissional só atende os serviços vinculados a ela.
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        db.dao().saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
        db.dao().saveClient(ClientEntity("other", "Carlos", "", source = null, nameConfirmed = true))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `d1 - parseClientName strips intro phrases edge emojis and punctuation while rejecting questions and mid-word emojis`() {
        assertEquals("João", parseClientName("Meu nome é João"))
        assertEquals("João", parseClientName("Meu nome e João"))
        assertEquals("João Silva", parseClientName("O meu nome é João Silva"))
        assertEquals("Pedro Henrique", parseClientName("me chamo pedro henrique"))
        assertEquals("Carlos", parseClientName("Eu me chamo Carlos"))
        assertEquals("Zé", parseClientName("Pode me chamar de Zé"))
        assertEquals("Rafael", parseClientName("Eu sou o Rafael"))
        assertEquals("Fernanda", parseClientName("Eu sou a Fernanda"))
        assertEquals("Marcos", parseClientName("Eu sou Marcos"))
        assertEquals("Lucas", parseClientName("Sou o Lucas"))
        assertEquals("Beatriz", parseClientName("Sou a Beatriz"))
        assertEquals("Thiago", parseClientName("Sou Thiago"))
        assertEquals("Bruno", parseClientName("Aqui é o Bruno"))
        assertEquals("Maria", parseClientName("Aqui é a Maria"))
        assertEquals("Daniel", parseClientName("Aqui é Daniel"))
        assertEquals("Bruno", parseClientName("Aqui e o Bruno"))
        assertEquals("Paula", parseClientName("Aqui e a Paula"))
        assertEquals("Diego", parseClientName("Aqui e Diego"))
        assertEquals("Mateus", parseClientName("É o Mateus"))
        assertEquals("Júlia", parseClientName("É a Júlia"))
        assertEquals("Gustavo", parseClientName("E o Gustavo"))
        assertEquals("Camila", parseClientName("E a Camila"))

        assertEquals("Lucas", parseClientName("Lucas!"))
        assertEquals("Lucas", parseClientName("😎 Lucas"))
        assertEquals("João", parseClientName("*João*"))
        assertEquals("Pedro", parseClientName("_Pedro_"))
        assertEquals("Ana", parseClientName("~Ana~"))
        assertEquals("Lucas", parseClientName("Lucas..."))
        assertEquals("Souza", parseClientName("Souza"))
        // A capitalização atual aplica lowercase na palavra inteira e titlecase só no 1º caractere.
        assertEquals("Ana-clara D'ávila", parseClientName("Ana-Clara D'Ávila"))

        assertEquals("Lucas", extractFirstName(requireNotNull(parseClientName("😎 Lucas"))))
        assertEquals("João", extractFirstName(requireNotNull(parseClientName("Meu nome é João"))))
        assertEquals("Ana-clara", extractFirstName(requireNotNull(parseClientName("Ana-Clara D'Ávila"))))

        listOf(
            "Quanto custa o corte?",
            "Tem vaga hoje?",
            "Lucas?",
            "Lu😎cas",
            "Lucas 😎 Silva",
            "Meu nome é",
            "Sou o",
            "É o",
            "E a",
            "Sou o menu",
            "Meu nome é quero cortar",
            "Meu nome é 123",
        ).forEach { rejected ->
            assertNull("Entrada não deve ser aceita como nome: '$rejected'", parseClientName(rejected))
        }
    }

    @Test
    fun `d1 - ask name flow rejects question and saves clean name from intro phrase with emoji`() = runBlocking {
        db.dao().saveClient(ClientEntity("wa-new", "Contato", "", source = "whatsapp", nameConfirmed = false))

        assertEquals(Step.ASK_NAME, send("oi", chat = "chat-d1", clientId = "wa-new").session.step)

        val question = send("Quanto custa o corte?", chat = "chat-d1", clientId = "wa-new")
        assertEquals(Step.ASK_NAME, question.session.step)
        assertTrue(question.unrecognizedInput)
        assertFalse(db.dao().client("wa-new")!!.nameConfirmed)

        val intro = send("😎 Meu nome é João!", chat = "chat-d1", clientId = "wa-new")
        assertEquals(Step.SERVICE, intro.session.step)
        assertFalse(intro.unrecognizedInput)
        val saved = db.dao().client("wa-new")!!
        assertTrue(saved.nameConfirmed)
        assertEquals("João", saved.name)
        assertTrue(intro.reply!!.contains("Prazer, *João*!"))
        assertFalse(intro.reply!!.contains("Meu"))
        assertFalse(intro.reply!!.contains("😎"))

        val greeting = send("menu", chat = "chat-d1", clientId = "wa-new").reply!!
        assertTrue("Cliente deve ser chamado de João após cadastro:\n$greeting", greeting.contains("*Olá, João!*"))
    }

    @Test
    fun `d2 - reschedule of off-grid encaixe appointment offers 09 00 and 10 00 and keeps day visible`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-short", "barber", 3, 9 * 60, 11 * 60))
        db.dao().saveService(ServiceEntity("cut", "Corte", 60, 4000))
        val earlyNow = Instant.parse("2026-09-16T11:00:00Z").toEpochMilli() // 08:00 America/Sao_Paulo
        val encaixeStart = earlyNow + 90 * minute // 09:30
        val encaixeEnd = earlyNow + 150 * minute // 10:30
        db.dao().insertAppointment(
            AppointmentEntity("encaixe", "client", "barber", "cut", encaixeStart, encaixeEnd, "CONFIRMED"),
        )

        send("agendamentos", chat = "chat-d2-encaixe", at = earlyNow)
        send("1", chat = "chat-d2-encaixe", at = earlyNow)
        val dates = send("1", chat = "chat-d2-encaixe", at = earlyNow)
        assertEquals(Step.DATE, dates.session.step)
        assertTrue("Dia não pode sumir por causa do próprio encaixe:\n${dates.reply}", dates.reply!!.contains("1️⃣ Hoje 16/09"))

        val times = send("1", chat = "chat-d2-encaixe", at = earlyNow)
        assertEquals(Step.TIME, times.session.step)
        assertTrue("09:00 deve aparecer ao remarcar encaixe 09:30-10:30:\n${times.reply}", times.reply!!.contains("1️⃣ 09:00"))
        assertTrue("10:00 deve aparecer ao remarcar encaixe 09:30-10:30:\n${times.reply}", times.reply!!.contains("2️⃣ 10:00"))

        val review = send("1", chat = "chat-d2-encaixe", at = earlyNow)
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 09:00"))
        val done = send("1", chat = "chat-d2-encaixe", at = earlyNow)
        assertEquals(Step.COMPLETE, done.session.step)
        val moved = db.dao().appointment("encaixe")!!
        assertEquals(earlyNow + 60 * minute, moved.startsAtEpochMs)
        assertEquals(earlyNow + 120 * minute, moved.endsAtEpochMs)
    }

    @Test
    fun `d2 - reschedule of on-grid appointment at 10 00 hides 10 00 and offers 09 00`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-short", "barber", 3, 9 * 60, 11 * 60))
        db.dao().saveService(ServiceEntity("cut", "Corte", 60, 4000))
        val earlyNow = Instant.parse("2026-09-16T11:00:00Z").toEpochMilli() // 08:00 America/Sao_Paulo
        val alignedStart = earlyNow + 120 * minute // 10:00
        val alignedEnd = earlyNow + 180 * minute // 11:00
        db.dao().insertAppointment(
            AppointmentEntity("aligned", "client", "barber", "cut", alignedStart, alignedEnd, "CONFIRMED"),
        )

        send("agendamentos", chat = "chat-d2-aligned", at = earlyNow)
        send("1", chat = "chat-d2-aligned", at = earlyNow)
        val dates = send("1", chat = "chat-d2-aligned", at = earlyNow)
        assertEquals(Step.DATE, dates.session.step)
        assertTrue(dates.reply!!.contains("1️⃣ Hoje 16/09"))

        val times = send("1", chat = "chat-d2-aligned", at = earlyNow)
        assertEquals(Step.TIME, times.session.step)
        assertTrue("09:00 deve aparecer:\n${times.reply}", times.reply!!.contains("1️⃣ 09:00"))
        assertFalse("10:00 (horário original do alvo) não pode ser oferecido:\n${times.reply}", times.reply!!.contains("10:00"))
    }

    @Test
    fun `d3 - deactivated professional at review warns clearly without boa escolha or show`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        for (style in ConversationStyles.presetIds) {
            db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-d3-$style"

            listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = chat) }
            val review = send("1", chat = chat)
            assertEquals(Step.REVIEW, review.session.step)

            db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
            val refused = send("1", chat = chat)
            assertEquals("[$style] Deve voltar para escolha de profissional", Step.PROFESSIONAL, refused.session.step)
            assertEquals("PROFESSIONALS", db.menus().get(chat)?.kind)
            val reply = requireNotNull(refused.reply)
            assertTrue(
                "[$style] Deve avisar que o profissional mudou ou não está mais disponível:\n$reply",
                reply.contains("O profissional mudou ou não está mais disponível. Escolha novamente antes de confirmar."),
            )
            assertFalse("[$style] Não pode conter 'Boa escolha':\n$reply", reply.contains("Boa escolha", ignoreCase = true))
            assertFalse("[$style] Não pode conter 'Show':\n$reply", reply.contains("Show", ignoreCase = true))
            assertFalse("[$style] Não pode conter 'Excelente escolha':\n$reply", reply.contains("Excelente escolha", ignoreCase = true))
            assertTrue("[$style] Deve oferecer o profissional ativo restante:\n$reply", reply.contains("1️⃣ Pedro"))
            assertTrue("[$style] Não pode gravar agendamento ao recusar", db.dao().upcoming("client", now).isEmpty())
        }
    }

    @Test
    fun `d4 - choosing a time that already passed warns past time instead of occupied`() = runBlocking {
        val offerAt = now + 10 * minute // 09:10 America/Sao_Paulo
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "chat-d4-past", at = offerAt) }
        val offered = send("1", chat = "chat-d4-past", at = offerAt)
        assertEquals(Step.TIME, offered.session.step)
        assertTrue(offered.reply!!.contains("1️⃣ 09:30"))

        // 25 minutos depois (09:35, dentro do timeout de 30 min): 09:30 já passou.
        val pickAt = now + 35 * minute
        val refused = send("1", chat = "chat-d4-past", at = pickAt)
        assertEquals(Step.TIME, refused.session.step)
        val reply = requireNotNull(refused.reply)
        assertTrue("Deve avisar que o horário já passou:\n$reply", reply.contains("Esse horário já passou. Escolha outro:"))
        assertFalse("Não pode mentir dizendo que foi ocupado:\n$reply", reply.contains("acabou de ser ocupado"))
        assertFalse("Horário passado 09:30 não deve mais aparecer:\n$reply", reply.contains("09:30"))
        assertTrue("Próximo horário livre (10:00) deve aparecer:\n$reply", reply.contains("1️⃣ 10:00"))

        val review = send("1", chat = "chat-d4-past", at = pickAt)
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 10:00"))
        assertEquals(Step.COMPLETE, send("1", chat = "chat-d4-past", at = pickAt).session.step)
    }

    @Test
    fun `d4 - professional deactivated in TIME warns and returns to professionalsMenu without stacked warnings`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        // 1=Agendar, 1=Corte, 1=João, 1=Hoje 16/09 -> Step.TIME
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "chat-d4-prof") }
        val offered = send("1", chat = "chat-d4-prof")
        assertEquals(Step.TIME, offered.session.step)
        assertTrue(offered.reply!!.contains("1️⃣ 09:30"))

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        val picked = send("1", chat = "chat-d4-prof")
        assertEquals(Step.PROFESSIONAL, picked.session.step)
        assertEquals("PROFESSIONALS", db.menus().get("chat-d4-prof")?.kind)
        val reply = requireNotNull(picked.reply)
        assertTrue(
            "Deve avisar que o profissional não está mais disponível:\n$reply",
            reply.contains("Esse profissional não está mais disponível. Escolha outro:"),
        )
        assertTrue("Deve oferecer Pedro na lista de profissionais:\n$reply", reply.contains("1️⃣ Pedro"))
        assertFalse("Não pode dizer que o horário foi ocupado:\n$reply", reply.contains("acabou de ser ocupado"))
        assertFalse("Não pode empilhar aviso de dia sem horários:\n$reply", reply.contains("Sem horários livres"))
        assertFalse("Não pode empilhar aviso de 7 dias indisponíveis:\n$reply", reply.contains("Nenhum dia disponível"))
        assertFalse("Não pode exibir introdução 'Boa escolha':\n$reply", reply.contains("Boa escolha", ignoreCase = true))
        assertFalse("Não pode exibir introdução 'Show':\n$reply", reply.contains("Show", ignoreCase = true))

        // Cliente consegue concluir escolhendo Pedro.
        assertEquals(Step.DATE, send("1", chat = "chat-d4-prof").session.step)
        assertEquals(Step.TIME, send("1", chat = "chat-d4-prof").session.step)
        assertEquals(Step.REVIEW, send("1", chat = "chat-d4-prof").session.step)
        val done = send("1", chat = "chat-d4-prof")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals("barber2", db.dao().appointment(requireNotNull(done.bookingId))!!.professionalId)
    }

    @Test
    fun `d4 - truly occupied slot in TIME still reports occupied time warning`() = runBlocking {
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "chat-d4-occ") }
        assertEquals(Step.TIME, send("1", chat = "chat-d4-occ").session.step)
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("taken", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )

        val picked = send("1", chat = "chat-d4-occ")
        assertEquals(Step.TIME, picked.session.step)
        val reply = requireNotNull(picked.reply)
        assertTrue(reply.contains("Esse horário acabou de ser ocupado. Escolha outro:"))
        assertFalse(reply.contains("já passou"))
        assertFalse(reply.contains("profissional não está mais disponível"))
    }

    @Test
    fun `r1 - professional deactivated in DATE warns and returns to professionalsMenu in BOOK`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        // 1=Agendar, 1=Corte, 1=João -> Step.DATE
        listOf("oi", "1", "1").forEach { send(it, chat = "chat-r1-book") }
        val dateMenu = send("1", chat = "chat-r1-book")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        val picked = send("1", chat = "chat-r1-book")
        assertEquals(Step.PROFESSIONAL, picked.session.step)
        assertEquals("PROFESSIONALS", db.menus().get("chat-r1-book")?.kind)
        val reply = requireNotNull(picked.reply)
        assertTrue(
            "Deve avisar que o profissional não está mais disponível:\n$reply",
            reply.contains("Esse profissional não está mais disponível. Escolha outro:"),
        )
        assertTrue("Deve listar o profissional ativo restante (Pedro):\n$reply", reply.contains("1️⃣ Pedro"))
        assertFalse("Não pode responder 'dia indisponível':\n$reply", reply.contains("Esse dia não está mais disponível"))
        assertFalse("Não pode responder 'Nenhum dia disponível':\n$reply", reply.contains("Nenhum dia disponível"))
        assertFalse("Não pode exibir introdução 'Boa escolha':\n$reply", reply.contains("Boa escolha", ignoreCase = true))
        assertFalse("Não pode exibir introdução 'Show':\n$reply", reply.contains("Show", ignoreCase = true))

        // Cliente consegue concluir escolhendo Pedro.
        assertEquals(Step.DATE, send("1", chat = "chat-r1-book").session.step)
        assertEquals(Step.TIME, send("1", chat = "chat-r1-book").session.step)
        assertEquals(Step.REVIEW, send("1", chat = "chat-r1-book").session.step)
        val done = send("1", chat = "chat-r1-book")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals("barber2", db.dao().appointment(requireNotNull(done.bookingId))!!.professionalId)
    }

    @Test
    fun `r1 - professional deactivated in DATE refuses reschedule cleanly and allows reopening main menu`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-r1", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )

        send("agendamentos", chat = "chat-r1-resched")
        send("1", chat = "chat-r1-resched")
        val dateMenu = send("1", chat = "chat-r1-resched")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        val refused = send("1", chat = "chat-r1-resched")
        assertEquals(Step.START, refused.session.step)
        assertNull(db.menus().get("chat-r1-resched"))
        val reply = requireNotNull(refused.reply)
        assertTrue(
            "Deve usar a recusa de remarcação por profissional indisponível:\n$reply",
            reply.contains("Não é possível remarcar este agendamento porque o profissional não está mais disponível."),
        )
        assertTrue(reply.contains("*3* para falar com o salão"))
        assertTrue(reply.contains("0️⃣ Menu principal"))
        assertFalse("Não pode responder 'dia indisponível':\n$reply", reply.contains("Esse dia não está mais disponível"))
        assertFalse("Não pode responder 'Nenhum dia disponível':\n$reply", reply.contains("Nenhum dia disponível"))

        val original = db.dao().appointment("bk-r1")!!
        assertEquals("CONFIRMED", original.status)
        assertEquals(now + 60 * minute, original.startsAtEpochMs)

        val next = send("ok", chat = "chat-r1-resched")
        assertEquals(Step.SERVICE, next.session.step)
        assertFalse(next.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat-r1-resched")?.kind)
        assertTrue(next.reply!!.contains("1️⃣ *Agendar horário*"))
    }

    @Test
    fun `r2 - empty dateMenu returns to START without choose_date or empty menu and next message reopens main menu`() = runBlocking {
        for (style in ConversationStyles.presetIds) {
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-r2-date-$style"

            listOf("oi", "1", "1").forEach { send(it, chat = chat) }
            db.dao().deleteWorkingHours("wed")
            val empty = send("1", chat = chat)
            assertEquals("[$style] Deve voltar para Step.START sem dias livres", Step.START, empty.session.step)
            assertEquals("[$style] Não pode salvar menu DATE vazio", "NO_AVAILABILITY", db.menus().get(chat)?.kind)
            val reply = requireNotNull(empty.reply)
            assertEquals(
                "[$style] Deve enviar só o aviso de 7 dias indisponíveis sem choose_date",
                "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
                reply,
            )
            assertFalse("[$style] Não pode conter pergunta choose_date:\n$reply", reply.contains("Qual dia", ignoreCase = true))
            assertFalse("[$style] Não pode conter pergunta formal choose_date:\n$reply", reply.contains("Qual data", ignoreCase = true))
            assertFalse("[$style] Não pode conter emoji de calendário:\n$reply", reply.contains("📅"))

            val next = send("ok", chat = chat)
            assertEquals("[$style] Próxima mensagem deve reabrir o menu principal", Step.SERVICE, next.session.step)
            assertFalse("[$style] Próxima mensagem não pode contar como inválida", next.unrecognizedInput)
            assertEquals("[$style] Menu salvo deve ser MAIN", "MAIN", db.menus().get(chat)?.kind)
            assertTrue("[$style] Deve exibir o menu principal:\n${next.reply}", next.reply!!.contains("1️⃣ *Agendar horário*"))
            assertFalse("[$style] Não pode responder 'não entendi':\n${next.reply}", next.reply!!.contains("entend", ignoreCase = true))
            assertFalse("[$style] Não pode responder 'compreender':\n${next.reply}", next.reply!!.contains("compreender", ignoreCase = true))
        }
    }

    @Test
    fun `r2 - timeMenu falling back to empty dateMenu returns to START and next message reopens main menu`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        // Único horário livre nos próximos 7 dias: quarta 09:30..10:00.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-one", "barber", 3, 9 * 60 + 30, 10 * 60))

        // Caso A: o único horário some entre Step.DATE e a escolha do dia -> timeMenu cai em dateMenu vazio.
        listOf("oi", "1", "1").forEach { send(it, chat = "chat-r2-from-date") }
        val dates = send("1", chat = "chat-r2-from-date")
        assertEquals(Step.DATE, dates.session.step)
        assertTrue(dates.reply!!.contains("1️⃣ Hoje 16/09"))

        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("last-slot", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        val emptyFromDate = send("1", chat = "chat-r2-from-date")
        assertEquals(Step.START, emptyFromDate.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat-r2-from-date")?.kind)
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            emptyFromDate.reply,
        )

        val reopenFromDate = send("oi", chat = "chat-r2-from-date")
        assertEquals(Step.SERVICE, reopenFromDate.session.step)
        assertFalse(reopenFromDate.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat-r2-from-date")?.kind)
        assertTrue(reopenFromDate.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(reopenFromDate.reply!!.contains("entend", ignoreCase = true))

        // Caso B: o único horário some com o cliente já em Step.TIME -> timeMenu cai em dateMenu vazio.
        assertTrue(BookingStore(db).cancel("last-slot"))
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "chat-r2-from-time") }
        val times = send("1", chat = "chat-r2-from-time")
        assertEquals(Step.TIME, times.session.step)
        assertTrue(times.reply!!.contains("1️⃣ 09:30"))

        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("last-slot-2", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        val emptyFromTime = send("1", chat = "chat-r2-from-time")
        assertEquals(Step.START, emptyFromTime.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat-r2-from-time")?.kind)
        assertEquals(
            "Esse horário acabou de ser ocupado.\n\nNenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            emptyFromTime.reply,
        )

        val reopenFromTime = send("ok", chat = "chat-r2-from-time")
        assertEquals(Step.SERVICE, reopenFromTime.session.step)
        assertFalse(reopenFromTime.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat-r2-from-time")?.kind)
        assertTrue(reopenFromTime.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(reopenFromTime.reply!!.contains("entend", ignoreCase = true))
    }

    @Test
    fun `m2 - appointments commands after inactivity timeout open appointments list instead of main menu`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-m2", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )

        listOf("agendamentos", "meus agendamentos", "consultar").forEachIndexed { index, command ->
            val chat = "chat-m2-$index"
            send("oi", chat = chat, at = now)
            send("1", chat = chat, at = now)
            val atProf = send("1", chat = chat, at = now)
            assertEquals(Step.PROFESSIONAL, atProf.session.step)
            assertEquals("cut", atProf.session.service)

            val afterTimeout = now + 40 * minute
            val result = send(command, chat = chat, at = afterTimeout)
            assertEquals("[$command] Deve abrir lista de agendamentos", Step.SERVICE, result.session.step)
            assertNull("[$command] Sessão expirada deve ser limpa", result.session.service)
            assertEquals("[$command] Menu salvo deve ser APPOINTMENTS", "APPOINTMENTS", db.menus().get(chat)?.kind)
            val reply = requireNotNull(result.reply)
            assertTrue(
                "[$command] Deve listar o agendamento futuro do cliente:\n$reply",
                reply.contains("1️⃣ Corte com João, quarta, 16/09/2026 às 11:00"),
            )
            assertFalse("[$command] Não pode enviar aviso de conversa expirada:\n$reply", reply.contains("Faz um tempinho"))
            assertFalse("[$command] Não pode enviar texto de recomeçar:\n$reply", reply.contains("Vamos começar novamente"))
            assertFalse("[$command] Não pode abrir o menu principal:\n$reply", reply.contains("1️⃣ *Agendar horário*"))

            val actions = send("1", chat = chat, at = afterTimeout)
            assertEquals("ACTION", db.menus().get(chat)?.kind)
            assertTrue(actions.reply!!.contains("1️⃣ *Reagendar*"))
            assertTrue(actions.reply!!.contains("2️⃣ *Cancelar*"))
        }

        // Sem agendamentos futuros, após timeout também segue o caminho normal de agendamentos.
        send("oi", chat = "chat-m2-empty", clientId = "other", at = now)
        send("1", chat = "chat-m2-empty", clientId = "other", at = now)
        val emptyAfterTimeout = send("agendamentos", chat = "chat-m2-empty", clientId = "other", at = now + 40 * minute)
        assertEquals(Step.START, emptyAfterTimeout.session.step)
        assertEquals("NO_APPOINTMENTS", db.menus().get("chat-m2-empty")?.kind)
        assertTrue(emptyAfterTimeout.reply!!.contains("Você ainda não tem próximos horários marcados."))
        assertFalse(emptyAfterTimeout.reply!!.contains("Faz um tempinho"))
    }

    @Test
    fun `m3 - changed service or professional warnings start directly with warning without praise intro`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = ConversationStyles.PADRAO))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        // 1) Serviço alterado antes da seleção em Step.SERVICE.
        send("oi", chat = "chat-m3-svc")
        send("1", chat = "chat-m3-svc")
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 2990))
        val changedService = send("1", chat = "chat-m3-svc")
        assertEquals(Step.SERVICE, changedService.session.step)
        val svcReply = requireNotNull(changedService.reply)
        assertTrue(
            "Resposta deve começar diretamente pelo aviso de serviço:\n$svcReply",
            svcReply.startsWith("Esse serviço mudou ou não está disponível. Confira a lista atualizada.\n\n"),
        )
        assertFalse("Não pode antepor introdução choose_service:\n$svcReply", svcReply.contains("Vamos agendar seu horário"))
        assertTrue(svcReply.contains("1️⃣ Corte"))

        // 2) Profissional desativado antes da seleção em Step.PROFESSIONAL.
        send("oi", chat = "chat-m3-prof")
        send("1", chat = "chat-m3-prof")
        send("1", chat = "chat-m3-prof")
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        val changedProf = send("1", chat = "chat-m3-prof")
        assertEquals(Step.PROFESSIONAL, changedProf.session.step)
        val profReply = requireNotNull(changedProf.reply)
        assertTrue(
            "Resposta deve começar diretamente pelo aviso de profissional:\n$profReply",
            profReply.startsWith("Esse profissional mudou ou não está disponível.\n\n"),
        )
        assertFalse("Não pode antepor 'Boa escolha':\n$profReply", profReply.contains("Boa escolha", ignoreCase = true))
        assertFalse("Não pode antepor 'Show':\n$profReply", profReply.contains("Show", ignoreCase = true))
        assertTrue(profReply.contains("1️⃣ Pedro"))

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))

        // 3) Snapshot ausente na confirmação: aviso separado por linha em branco e sem introdução.
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it, chat = "chat-m3-snap") }
        assertEquals("REVIEW", db.dao().conversation("chat-m3-snap")?.step)
        db.menus().delete("chat-m3-snap")
        val missingSnapshot = send("1", chat = "chat-m3-snap")
        assertEquals(Step.SERVICE, missingSnapshot.session.step)
        val snapReply = requireNotNull(missingSnapshot.reply)
        assertTrue(
            "Resposta deve começar pelo aviso seguido de linha em branco:\n$snapReply",
            snapReply.startsWith("Vamos conferir suas escolhas novamente antes de confirmar.\n\nQual serviço você deseja?"),
        )
        assertFalse("Não pode antepor introdução choose_service:\n$snapReply", snapReply.contains("Vamos agendar seu horário"))
        assertTrue(db.dao().upcoming("client", now).isEmpty())

        // 4) Serviço alterado durante a revisão: aviso separado por linha em branco e sem introdução.
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it, chat = "chat-m3-rev-svc") }
        assertEquals("REVIEW", db.dao().conversation("chat-m3-rev-svc")?.step)
        db.dao().saveService(ServiceEntity("cut", "Corte", 45, 3500))
        val changedAtReview = send("1", chat = "chat-m3-rev-svc")
        assertEquals(Step.SERVICE, changedAtReview.session.step)
        val revSvcReply = requireNotNull(changedAtReview.reply)
        assertTrue(
            "Resposta deve começar pelo aviso de serviço alterado seguido de linha em branco:\n$revSvcReply",
            revSvcReply.startsWith("O serviço mudou. Confira novamente antes de confirmar.\n\nQual serviço você deseja?"),
        )
        assertFalse("Não pode antepor introdução choose_service:\n$revSvcReply", revSvcReply.contains("Vamos agendar seu horário"))
        assertTrue(db.dao().upcoming("client", now).isEmpty())
    }

    @Test
    fun `m4 - message after completed booking and inactivity timeout greets normally instead of expired`() = runBlocking {
        val completed = listOf("oi", "1", "1", "1", "1", "1", "1")
            .map { send(it, chat = "chat-m4-obrigado", at = now) }
            .last()
        assertEquals(Step.COMPLETE, completed.session.step)
        val firstBookingId = requireNotNull(completed.bookingId)

        val after40Min = now + 40 * minute
        val afterThanks = send("obrigado", chat = "chat-m4-obrigado", at = after40Min)
        assertEquals(Step.SERVICE, afterThanks.session.step)
        assertFalse(afterThanks.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat-m4-obrigado")?.kind)
        assertNotEquals(firstBookingId, db.dao().conversation("chat-m4-obrigado")!!.bookingKey)
        val thanksReply = requireNotNull(afterThanks.reply)
        assertTrue("Deve usar a saudação normal (greeting):\n$thanksReply", thanksReply.startsWith("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertTrue("Deve abrir o menu principal:\n$thanksReply", thanksReply.contains("1️⃣ *Agendar horário*"))
        assertFalse("Não pode enviar texto de expired ('Faz um tempinho'):\n$thanksReply", thanksReply.contains("Faz um tempinho"))
        assertFalse("Não pode enviar texto de expired ('Vamos começar novamente'):\n$thanksReply", thanksReply.contains("Vamos começar novamente"))
        assertFalse("Não pode enviar texto de ação já concluída:\n$thanksReply", thanksReply.contains("já foi concluída"))

        val completedOk = listOf("oi", "1", "1", "1", "1", "1", "1")
            .map { send(it, chat = "chat-m4-ok", at = now) }
            .last()
        assertEquals(Step.COMPLETE, completedOk.session.step)
        val afterOk = send("ok", chat = "chat-m4-ok", at = after40Min)
        assertEquals(Step.SERVICE, afterOk.session.step)
        assertEquals("MAIN", db.menus().get("chat-m4-ok")?.kind)
        val okReply = requireNotNull(afterOk.reply)
        assertTrue(okReply.startsWith("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertTrue(okReply.contains("1️⃣ *Agendar horário*"))
        assertFalse(okReply.contains("Faz um tempinho"))
        assertFalse(okReply.contains("Vamos começar novamente"))

        // Controle: conversa abandonada no meio + 40 min continua enviando texto de expired.
        listOf("oi", "1", "1").forEach { send(it, chat = "chat-m4-abandoned", at = now) }
        assertEquals("PROFESSIONAL", db.dao().conversation("chat-m4-abandoned")?.step)
        val abandoned = send("obrigado", chat = "chat-m4-abandoned", at = after40Min)
        assertEquals(Step.SERVICE, abandoned.session.step)
        assertTrue("Conversa abandonada deve manter texto de expired:\n${abandoned.reply}", abandoned.reply!!.contains("Faz um tempinho"))
        assertTrue(abandoned.reply!!.contains("Vamos começar novamente"))
    }

    @Test
    fun `t2 - empty servicesMenu and professionalsMenu reset to START with zero footer and no style prompt`() = runBlocking {
        // Parte A: catálogo de serviços vazio em todos os 4 estilos.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = false))
        for (style in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-t2-svc-$style"

            send("oi", chat = chat)
            val empty = send("1", chat = chat)
            assertEquals("[$style] Sem serviços deve voltar a Step.START", Step.START, empty.session.step)
            assertFalse("[$style] Sem serviços não deve marcar erro", empty.unrecognizedInput)
            assertEquals("[$style] Não pode salvar menu SERVICES vazio", "NO_AVAILABILITY", db.menus().get(chat)?.kind)
            val reply = requireNotNull(empty.reply)
            assertEquals(
                "[$style] Deve enviar só aviso de serviços vazios + rodapé 0",
                "Nenhum serviço disponível no momento.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
                reply,
            )
            assertFalse("[$style] Não pode incluir introdução/pergunta choose_service:\n$reply", reply.contains("Qual serviço", ignoreCase = true))
            assertFalse("[$style] Não pode incluir 'Bora agendar':\n$reply", reply.contains("Bora agendar", ignoreCase = true))
            assertFalse("[$style] Não pode incluir 'Vamos agendar':\n$reply", reply.contains("Vamos agendar", ignoreCase = true))

            val next = send("ok", chat = chat)
            assertEquals("[$style] Próxima mensagem deve reabrir menu principal", Step.SERVICE, next.session.step)
            assertFalse("[$style] Próxima mensagem não pode contar erro", next.unrecognizedInput)
            assertEquals("MAIN", db.menus().get(chat)?.kind)
            assertTrue(next.reply!!.contains("1️⃣ *Agendar horário*"))
        }

        // Parte B: catálogo de profissionais vazio em todos os 4 estilos.
        // Salão: serviço sem profissional ativo nem aparece no menu; o menu de profissionais só
        // fica vazio se a profissional sai com o menu de PROFISSIONAIS já aberto (escolha velha recusada).
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        for (style in ConversationStyles.presetIds) {
            db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-t2-prof-$style"

            db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
            send("oi", chat = chat)
            send("1", chat = chat)
            send("1", chat = chat)
            db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
            db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
            val empty = send("1", chat = chat)
            assertEquals("[$style] Sem profissionais deve voltar a Step.START", Step.START, empty.session.step)
            assertFalse("[$style] Sem profissionais não deve marcar erro", empty.unrecognizedInput)
            assertEquals("[$style] Não pode salvar menu PROFESSIONALS vazio", "NO_AVAILABILITY", db.menus().get(chat)?.kind)
            val reply = requireNotNull(empty.reply)
            assertEquals(
                "[$style] Deve enviar só aviso de profissionais vazios + rodapé 0",
                "Esse profissional mudou ou não está disponível.\n\nNenhum profissional disponível no momento.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
                reply,
            )
            assertFalse("[$style] Não pode incluir pergunta de profissional:\n$reply", reply.contains("Com quem", ignoreCase = true))
            assertFalse("[$style] Não pode incluir elogio 'Boa escolha':\n$reply", reply.contains("Boa escolha", ignoreCase = true))
            assertFalse("[$style] Não pode incluir elogio 'Show':\n$reply", reply.contains("Show", ignoreCase = true))
            assertFalse("[$style] Não pode incluir elogio 'Excelente escolha':\n$reply", reply.contains("Excelente escolha", ignoreCase = true))

            val next = send("ok", chat = chat)
            assertEquals("[$style] Próxima mensagem deve reabrir menu principal", Step.SERVICE, next.session.step)
            assertFalse("[$style] Próxima mensagem não pode contar erro", next.unrecognizedInput)
            assertEquals("MAIN", db.menus().get(chat)?.kind)
            assertTrue(next.reply!!.contains("1️⃣ *Agendar horário*"))
        }
    }

    @Test
    fun `t4 - new booking confirmation after chosen slot passed warns without informe`() = runBlocking {
        val offerAt = now + 10 * minute // 09:10
        val confirmAt = now + 35 * minute // 09:35 (dentro do timeout de 30 min; 09:30 já passou)

        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-t4-book", at = offerAt) }
        val review = send("1", chat = "chat-t4-book", at = offerAt)
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 09:30"))

        val refused = send("1", chat = "chat-t4-book", at = confirmAt)
        assertEquals(Step.TIME, refused.session.step)
        assertTrue(db.dao().upcoming("client", confirmAt).isEmpty())
        val reply = requireNotNull(refused.reply)
        assertTrue("Deve avisar que o horário já passou:\n$reply", reply.contains("Esse horário já passou."))
        assertFalse("Não pode usar 'Informe' no modo só-menus:\n$reply", reply.contains("Informe"))
        assertFalse("Não pode dizer 'inválido' para opção do próprio menu:\n$reply", reply.contains("inválido"))
        assertTrue("Deve oferecer o próximo horário livre:\n$reply", reply.contains("1️⃣ 10:00"))
    }

    @Test
    fun `t5 - empty appointments menu omits appointments title across all styles`() = runBlocking {
        for (style in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-t5-$style"
            send("oi", chat = chat)
            val empty = send("2", chat = chat)
            assertEquals(Step.START, empty.session.step)
            assertEquals("NO_APPOINTMENTS", db.menus().get(chat)?.kind)
            val reply = requireNotNull(empty.reply)
            assertEquals(
                "[$style] Menu de agendamentos vazio não deve ter cabeçalho de lista",
                "Você ainda não tem próximos horários marcados.\n\n1️⃣ *Agendar horário*\n0️⃣ Menu principal",
                reply,
            )
            assertFalse("[$style] Não pode anunciar 'Seus próximos horários':\n$reply", reply.contains("Seus próximos horários"))
            assertFalse("[$style] Não pode anunciar 'Seus horários':\n$reply", reply.contains("Seus horários"))
            assertFalse("[$style] Não pode anunciar 'Olha seus próximos horários':\n$reply", reply.contains("Olha seus próximos horários"))
            assertFalse("[$style] Não pode conter emoji de calendário:\n$reply", reply.contains("📅"))
        }
    }

    @Test
    fun `t6 - voltar after completed booking uses styled complete template without raw text`() = runBlocking {
        for (style in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chatBack = "chat-t6-back-$style"
            val chatThanks = "chat-t6-thanks-$style"

            val doneBack = listOf("oi", "1", "1", "1", "1", "1", "1").map { send(it, chat = chatBack) }.last()
            assertEquals(Step.COMPLETE, doneBack.session.step)
            val doneThanks = listOf("oi", "1", "1", "1", "1", "1", "1").map { send(it, chat = chatThanks) }.last()
            assertEquals(Step.COMPLETE, doneThanks.session.step)

            val afterVoltar = send("voltar", chat = chatBack)
            val afterThanks = send("obrigado", chat = chatThanks)
            assertEquals(Step.COMPLETE, afterVoltar.session.step)
            assertFalse(afterVoltar.unrecognizedInput)
            assertEquals("[$style] 'voltar' em COMPLETE deve produzir a mesma resposta estilizada", afterThanks.reply, afterVoltar.reply)
            assertFalse("[$style] Não pode devolver frase crua 'Digite menu':\n${afterVoltar.reply}", afterVoltar.reply!!.contains("Digite menu"))
        }
    }

    @Test(timeout = 30_000)
    fun `voltar after completed cancel keeps complete state until 0 while review voltar still returns to main menu`() = runBlocking {
        for (style in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val appointmentId = if (style == ConversationStyles.PADRAO) "mine" else "mine-$style"
            assertTrue(
                BookingStore(db).reserve(
                    AppointmentEntity(appointmentId, "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
                ),
            )
            val chatBack = "chat-cancel-back-$style"
            val chatThanks = "chat-cancel-thanks-$style"

            // Controle de não-regressão: em Step.REVIEW + CANCEL, "voltar" volta para o menu principal sem cancelar.
            send("agendamentos", chat = chatBack)
            send("1", chat = chatBack)
            val reviewControl = send("2", chat = chatBack)
            assertEquals(Step.REVIEW, reviewControl.session.step)
            assertEquals(ConversationMode.CANCEL, reviewControl.session.mode)
            assertEquals(appointmentId, reviewControl.session.targetAppointmentId)

            val backFromReview = send("voltar", chat = chatBack)
            assertEquals(Step.SERVICE, backFromReview.session.step)
            assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatBack))?.kind)
            assertEquals("CONFIRMED", db.dao().appointment(appointmentId)?.status)

            // Conclui o cancelamento e confirma que "voltar" em COMPLETE + CANCEL permanece em COMPLETE estilizado.
            send("2", chat = chatBack)
            send("1", chat = chatBack)
            val reviewCancel = send("2", chat = chatBack)
            assertEquals(Step.REVIEW, reviewCancel.session.step)
            assertEquals(ConversationMode.CANCEL, reviewCancel.session.mode)
            val cancelled = send("1", chat = chatBack)
            assertEquals(Step.COMPLETE, cancelled.session.step)
            assertEquals(ConversationMode.CANCEL, cancelled.session.mode)
            assertEquals(appointmentId, cancelled.session.targetAppointmentId)
            assertEquals("CANCELLED", db.dao().appointment(appointmentId)?.status)

            val afterVoltar = send("voltar", chat = chatBack)
            assertEquals(Step.COMPLETE, afterVoltar.session.step)
            assertEquals(ConversationMode.CANCEL, afterVoltar.session.mode)
            assertEquals(appointmentId, afterVoltar.session.targetAppointmentId)
            assertFalse(afterVoltar.unrecognizedInput)
            assertNull(db.menus().get(chatBack))
            val voltarReply = requireNotNull(afterVoltar.reply)
            assertTrue("[$style] Resposta deve conter '0️⃣ Menu principal':\n$voltarReply", voltarReply.contains("0️⃣ Menu principal"))
            assertFalse("[$style] Não pode devolver frase crua 'Digite menu':\n$voltarReply", voltarReply.contains("Digite menu"))

            assertTrue(
                BookingStore(db).reserve(
                    AppointmentEntity("thanks-$style", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
                ),
            )
            val doneThanks = listOf("agendamentos", "1", "2", "1").map { send(it, chat = chatThanks) }.last()
            assertEquals(Step.COMPLETE, doneThanks.session.step)
            assertEquals(ConversationMode.CANCEL, doneThanks.session.mode)
            val afterThanks = send("obrigado", chat = chatThanks)
            assertEquals("[$style] 'voltar' após cancelar em COMPLETE deve produzir a mesma resposta estilizada", afterThanks.reply, voltarReply)

            val backToMain = send("0", chat = chatBack)
            assertEquals(Step.SERVICE, backToMain.session.step)
            assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatBack))?.kind)
        }
    }

    @Test
    fun `t7 - service and professional names with asterisks do not break bold in action review and cancelled summary`() = runBlocking {
        db.dao().saveService(ServiceEntity("vip", "Corte *VIP*", 30, 5000))
        db.dao().saveProfessional(ProfessionalEntity("master", "João *Master*"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("master", "vip"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-master", "master", 3, 9 * 60, 18 * 60))
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-star", "client", "master", "vip", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )

        assertEquals("*Corte VIP*", whatsappBold("Corte *VIP*", "Serviço"))
        assertEquals("*Serviço*", whatsappBold("***", "Serviço"))

        send("agendamentos", chat = "chat-t7")

        val action = send("1", chat = "chat-t7")
        val actionReply = requireNotNull(action.reply)
        val actionHeader = actionReply.lineSequence().first()
        assertEquals("*Corte VIP com João Master, quarta, 16/09/2026 às 10:00*", actionHeader)
        val parsedActionHeader = parseWhatsAppMarkdown(actionHeader)
        assertFalse("Cabeçalho ACTION não pode vazar '*': ${parsedActionHeader.text}", parsedActionHeader.text.contains('*'))
        assertEquals(1, parsedActionHeader.spanStyles.size)

        val cancelReview = send("2", chat = "chat-t7")
        assertEquals(Step.REVIEW, cancelReview.session.step)
        val reviewReply = requireNotNull(cancelReview.reply)
        val cancelPromptLine = reviewReply.lineSequence().first { it.startsWith("Cancelar ") }
        assertEquals("Cancelar *Corte VIP com João Master, quarta, 16/09/2026 às 10:00*?", cancelPromptLine)
        val parsedCancelPrompt = parseWhatsAppMarkdown(cancelPromptLine)
        assertFalse("Pergunta de cancelamento não pode vazar '*': ${parsedCancelPrompt.text}", parsedCancelPrompt.text.contains('*'))
        assertEquals(1, parsedCancelPrompt.spanStyles.size)

        val cancelled = send("1", chat = "chat-t7")
        assertEquals(Step.COMPLETE, cancelled.session.step)
        val cancelledReply = requireNotNull(cancelled.reply)
        val summaryLine = cancelledReply.lineSequence().first { it.contains("16/09/2026 às 10:00.") }
        assertEquals("*Corte VIP* com *João Master*, quarta, 16/09/2026 às 10:00.", summaryLine)
        val parsedSummary = parseWhatsAppMarkdown(summaryLine)
        assertFalse("Resumo de cancelamento não pode vazar '*': ${parsedSummary.text}", parsedSummary.text.contains('*'))
        assertEquals(2, parsedSummary.spanStyles.size)
    }

    @Test
    fun `specific professional without free days returns to professional menu keeping the service`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o serviço vinculado
        val dayMs = 24 * 60 * minute
        db.dao().saveTimeBlock(TimeBlockEntity("vac-joao", "barber", now - dayMs, now + 8 * dayMs, "Férias"))

        send("oi", chat = "chat-blocked-prof")
        send("1", chat = "chat-blocked-prof")
        val profMenu = send("1", chat = "chat-blocked-prof")
        assertEquals(Step.PROFESSIONAL, profMenu.session.step)
        assertEquals("cut", profMenu.session.service)

        val blocked = send("1", chat = "chat-blocked-prof")
        assertEquals(Step.PROFESSIONAL, blocked.session.step)
        assertEquals("cut", blocked.session.service)
        assertNull(blocked.session.professional)
        assertFalse(blocked.unrecognizedInput)
        val savedMenu = MenuSnapshot.read(db.menus().get("chat-blocked-prof"))
        assertEquals("PROFESSIONALS", savedMenu?.kind)
        assertEquals("cut", savedMenu?.service?.id)
        assertNotNull("a lista refeita fica presa ao envio dela (menuRebuilt)", savedMenu?.rebuiltOutboxId)
        val reply = requireNotNull(blocked.reply)
        assertTrue(
            "Deve avisar que João não tem horário livre nos próximos 7 dias:\n$reply",
            reply.contains("*João* não tem horário livre nos próximos 7 dias. Escolha outro profissional:"),
        )
        assertTrue(
            "Deve listar o outro profissional (Pedro) sem repetir João:\n$reply",
            reply.contains("1️⃣ Pedro"),
        )
        assertEquals(listOf("barber2", "qualquer"), savedMenu?.items?.map { it.id })
        assertFalse("Não pode usar aviso de ninguém disponível:\n$reply", reply.contains("Nenhum dia disponível nos próximos 7 dias"))
        assertFalse("Não pode repetir pergunta padrão de profissional:\n$reply", reply.contains("Com quem você quer agendar?"))
        assertFalse("Não pode incluir elogio choose_professional:\n$reply", reply.contains("Boa escolha", ignoreCase = true))
        assertTrue(db.dao().appointments().first().isEmpty())

        val dateMenu = send("1", chat = "chat-blocked-prof")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("cut", dateMenu.session.service)
        assertEquals("barber2", dateMenu.session.professional)
        assertEquals("DATE", db.menus().get("chat-blocked-prof")?.kind)
        val dateReply = requireNotNull(dateMenu.reply)
        assertTrue("Deve exibir a lista de dias de Pedro:\n$dateReply", dateReply.contains("1️⃣ Hoje 16/09"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test
    fun `Salao - free professional who does not do the service is not offered when the chosen one has no days`() = runBlocking {
        // Caio tem horário livre, mas NÃO faz o corte: sem vínculo, o robô não pode mandar o cliente escolher outro profissional.
        db.dao().saveProfessional(ProfessionalEntity("barber3", "Caio", active = true))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber3", 3, 9 * 60, 18 * 60))
        val dayMs = 24 * 60 * minute
        db.dao().saveTimeBlock(TimeBlockEntity("vac-joao", "barber", now - dayMs, now + 8 * dayMs, "Férias"))

        send("oi", chat = "chat-unlinked-prof")
        send("1", chat = "chat-unlinked-prof")
        val profMenu = send("1", chat = "chat-unlinked-prof")
        assertEquals(Step.PROFESSIONAL, profMenu.session.step)
        val profReply = requireNotNull(profMenu.reply)
        assertFalse("Caio não faz o corte e não pode ser listado:\n$profReply", profReply.contains("Caio"))

        val blocked = send("1", chat = "chat-unlinked-prof")
        assertEquals(Step.START, blocked.session.step)
        val reply = requireNotNull(blocked.reply)
        assertTrue("Sem ninguém que faça o serviço, é o aviso de nenhum dia:\n$reply", reply.contains("Nenhum dia disponível nos próximos 7 dias"))
        assertFalse("Não pode oferecer outro profissional:\n$reply", reply.contains("Escolha outro profissional"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test
    fun `all professionals blocked and reschedule with blocked professional still return to START`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o serviço vinculado
        val dayMs = 24 * 60 * minute
        db.dao().saveTimeBlock(TimeBlockEntity("vac-joao", "barber", now - dayMs, now + 8 * dayMs, "Férias"))
        db.dao().saveTimeBlock(TimeBlockEntity("vac-pedro", "barber2", now - dayMs, now + 8 * dayMs, "Férias"))

        listOf("oi", "1", "1").forEach { send(it, chat = "chat-all-blocked") }
        val allBlocked = send("1", chat = "chat-all-blocked")
        assertEquals(Step.START, allBlocked.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat-all-blocked")?.kind)
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            allBlocked.reply,
        )

        db.dao().deleteTimeBlock("vac-pedro")
        val futureStart = now + 14 * dayMs + 30 * minute
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-resched-blocked", "client", "barber", "cut", futureStart, futureStart + 30 * minute, "CONFIRMED"),
            ),
        )
        send("agendamentos", chat = "chat-resched-blocked")
        send("1", chat = "chat-resched-blocked")
        val reschedBlocked = send("1", chat = "chat-resched-blocked")
        assertEquals(Step.START, reschedBlocked.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat-resched-blocked")?.kind)
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            reschedBlocked.reply,
        )
    }

    @Test
    fun `closed day block or shortened hours in TIME uses unavailable notice without choose_date or duplicate order`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))

        // Caso A: dono fecha quarta removendo o expediente, em todos os 4 estilos.
        for (style in ConversationStyles.presetIds) {
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-closed-wed-$style"

            listOf("oi", "1", "1", "1").forEach { send(it, chat = chat) }
            val times = send("1", chat = chat)
            assertEquals(Step.TIME, times.session.step)
            assertTrue(times.reply!!.contains("1️⃣ 09:30"))

            db.dao().deleteWorkingHours("wed")
            val picked = send("1", chat = chat)
            assertEquals("[$style] Deve cair na lista de dias", Step.DATE, picked.session.step)
            assertEquals("[$style] Menu salvo deve ser DATE", "DATE", db.menus().get(chat)?.kind)
            assertNotNull("[$style] Lista de dias refeita deve marcar menuRebuilt", MenuSnapshot.read(db.menus().get(chat))?.rebuiltOutboxId)
            val reply = requireNotNull(picked.reply)
            assertTrue(
                "[$style] Deve começar com indisponível e ir direto para a lista de dias:\n$reply",
                reply.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
            )
            assertFalse("[$style] Não pode acusar ocupação:\n$reply", reply.contains("ocupado", ignoreCase = true))
            assertFalse("[$style] Não pode repetir 'Escolha outro:' antes de 'Escolha outro dia:':\n$reply", reply.contains("Escolha outro:"))
            assertFalse(
                "[$style] Não pode antepor título choose_date ao aviso:\n$reply",
                reply.contains("Qual dia", ignoreCase = true) || reply.contains("Qual data", ignoreCase = true) || reply.contains("📅"),
            )
        }

        // Caso B: bloqueio de dia inteiro em Hoje 16/09 (cliente conclui escolhendo Amanhã 17/09).
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = ConversationStyles.PADRAO))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-block-day") }
        db.dao().saveTimeBlock(TimeBlockEntity("folga-hoje", "barber", now - 9 * 60 * minute, now + 15 * 60 * minute, "Folga"))
        val blockedDay = send("1", chat = "chat-block-day")
        assertEquals(Step.DATE, blockedDay.session.step)
        val blockReply = requireNotNull(blockedDay.reply)
        assertTrue(
            blockReply,
            blockReply.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(blockReply, blockReply.contains("ocupado", ignoreCase = true))
        assertFalse(blockReply, blockReply.contains("Escolha outro:"))
        assertFalse(blockReply, blockReply.contains("Qual dia", ignoreCase = true) || blockReply.contains("📅"))

        assertEquals(Step.TIME, send("1", chat = "chat-block-day").session.step)
        assertEquals(Step.REVIEW, send("1", chat = "chat-block-day").session.step)
        val done = send("1", chat = "chat-block-day")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals(now + 24 * 60 * minute, db.dao().appointment(requireNotNull(done.bookingId))!!.startsAtEpochMs)
        db.dao().deleteTimeBlock("folga-hoje")

        // Caso C: expediente encurtado para antes de agora (sem horários restantes no dia).
        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-short-empty") }
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 8 * 60, 9 * 60))
        val shortened = send("1", chat = "chat-short-empty")
        assertEquals(Step.DATE, shortened.session.step)
        val shortReply = requireNotNull(shortened.reply)
        assertTrue(
            shortReply,
            shortReply.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(shortReply, shortReply.contains("ocupado", ignoreCase = true))
        assertFalse(shortReply, shortReply.contains("Escolha outro:"))
        assertFalse(shortReply, shortReply.contains("Qual dia", ignoreCase = true) || shortReply.contains("📅"))
    }

    @Test
    fun `partial block or shortened hours in TIME stays in TIME with unavailable notice and omits choose_time while booking conflict stays occupied`() = runBlocking {
        // Caso A: bloqueio parcial 09:00..11:00 em todos os 4 estilos mantém Step.TIME sem choose_time.
        for (style in ConversationStyles.presetIds) {
            db.dao().deleteTimeBlock("blk-partial")
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-partial-$style"
            listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = chat) }
            db.dao().saveTimeBlock(TimeBlockEntity("blk-partial", "barber", now, now + 120 * minute, "Compromisso"))

            val picked = send("1", chat = chat)
            assertEquals("[$style]", Step.TIME, picked.session.step)
            val reply = requireNotNull(picked.reply)
            assertTrue("[$style]:\n$reply", reply.startsWith("Esse horário não está mais disponível. Escolha outro:\n\n"))
            assertFalse("[$style]:\n$reply", reply.contains("ocupado", ignoreCase = true))
            assertFalse(
                "[$style] Não pode antepor título choose_time:\n$reply",
                reply.contains("Escolha o melhor horário") || reply.contains("Qual horário") || reply.contains("Que horas") || reply.contains("⏰"),
            )
            assertTrue("[$style]:\n$reply", reply.contains("1️⃣ 11:00"))
            assertFalse("[$style]:\n$reply", reply.contains("09:30"))
        }

        // Caso B: expediente encurtado de 09:00..18:00 para 09:00..12:00 ao escolher 13:00 (opção 8).
        db.dao().deleteTimeBlock("blk-partial")
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = ConversationStyles.PADRAO))
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "chat-short-partial") }
        val offered = send("1", chat = "chat-short-partial")
        assertTrue(offered.reply!!.contains("8️⃣ 13:00"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 12 * 60))

        val pickedShort = send("8", chat = "chat-short-partial")
        assertEquals(Step.TIME, pickedShort.session.step)
        val shortReply = requireNotNull(pickedShort.reply)
        assertTrue(shortReply, shortReply.startsWith("Esse horário não está mais disponível. Escolha outro:\n\n"))
        assertFalse(shortReply, shortReply.contains("ocupado", ignoreCase = true))
        assertFalse(shortReply, shortReply.contains("Escolha o melhor horário") || shortReply.contains("⏰"))
        assertTrue(shortReply, shortReply.contains("1️⃣ 09:30"))
        assertFalse(shortReply, shortReply.contains("13:00"))

        // Caso C: outro agendamento ocupa o único horário do dia -> mantém "acabou de ser ocupado" sem "Escolha outro:" nem choose_date.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60 + 30, 10 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-occ-last") }
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("taken-last-wed", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        val pickedOcc = send("1", chat = "chat-occ-last")
        assertEquals(Step.DATE, pickedOcc.session.step)
        val occReply = requireNotNull(pickedOcc.reply)
        assertTrue(
            occReply,
            occReply.startsWith("Esse horário acabou de ser ocupado.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(occReply, occReply.contains("Escolha outro:"))
        assertFalse(occReply, occReply.contains("Qual dia", ignoreCase = true) || occReply.contains("📅"))
    }

    @Test
    fun `confirm in REVIEW distinguishes block or closed day from booking conflict and omits question titles`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))

        // Caso A: bloqueio parcial antes da confirmação volta para Step.TIME sem acusar ocupação nem choose_time.
        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-cf-blk") }
        assertEquals(Step.REVIEW, send("1", chat = "chat-cf-blk").session.step)
        db.dao().saveTimeBlock(TimeBlockEntity("blk-cf-1", "barber", now + 30 * minute, now + 60 * minute, "Pausa"))

        val refusedBlock = send("1", chat = "chat-cf-blk")
        assertEquals(Step.TIME, refusedBlock.session.step)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val blockReply = requireNotNull(refusedBlock.reply)
        assertTrue(blockReply, blockReply.startsWith("Esse horário não está mais disponível.\n\n"))
        assertFalse(blockReply, blockReply.contains("ocupado", ignoreCase = true))
        assertFalse(blockReply, blockReply.contains("Escolha o melhor horário") || blockReply.contains("⏰"))
        assertTrue(blockReply, blockReply.contains("1️⃣ 10:00"))
        db.dao().deleteTimeBlock("blk-cf-1")

        // Caso B: dia fechado antes da confirmação (em PADRAO e FORMAL) cai na lista de dias sem choose_date.
        for (style in listOf(ConversationStyles.PADRAO, ConversationStyles.FORMAL)) {
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-cf-closed-$style"
            listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = chat) }
            assertEquals(Step.REVIEW, send("1", chat = chat).session.step)
            db.dao().deleteWorkingHours("wed")

            val refused = send("1", chat = chat)
            assertEquals("[$style]", Step.DATE, refused.session.step)
            assertTrue(db.dao().upcoming("client", now).isEmpty())
            val reply = requireNotNull(refused.reply)
            assertTrue(
                "[$style]:\n$reply",
                reply.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
            )
            assertFalse("[$style]:\n$reply", reply.contains("ocupado", ignoreCase = true))
            assertFalse("[$style]:\n$reply", reply.contains("Escolha outro:"))
            assertFalse(
                "[$style]:\n$reply",
                reply.contains("Qual dia", ignoreCase = true) || reply.contains("Qual data", ignoreCase = true) || reply.contains("📅"),
            )
        }

        // Caso C: expediente encurtado antes da confirmação zera o dia e vai para lista de dias.
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = ConversationStyles.PADRAO))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it, chat = "chat-cf-short") }
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 8 * 60, 9 * 60))
        val refusedShort = send("1", chat = "chat-cf-short")
        assertEquals(Step.DATE, refusedShort.session.step)
        assertTrue(
            refusedShort.reply!!,
            refusedShort.reply!!.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(refusedShort.reply!!.contains("ocupado", ignoreCase = true))

        // Caso D: outro agendamento ocupa o horário antes da confirmação -> mantém "acabou de ser ocupado." sem choose_time.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it, chat = "chat-cf-occ") }
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("taken-cf", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        val refusedOcc = send("1", chat = "chat-cf-occ")
        assertEquals(Step.TIME, refusedOcc.session.step)
        val occReply = requireNotNull(refusedOcc.reply)
        assertTrue(occReply, occReply.startsWith("Esse horário acabou de ser ocupado.\n\n"))
        assertFalse(occReply, occReply.contains("Escolha o melhor horário") || occReply.contains("⏰"))
        assertTrue(occReply, occReply.contains("1️⃣ 10:00"))
    }

    @Test
    fun `undelivered review in REVIEW uses unavailable notice without choose_date or choose_time when blocked or day closed`() = runBlocking {
        suspend fun sendOp(text: String, chat: String): ProcessResult =
            PersistentConversationCoordinator(db).process("def-${seq++}", chat, "client", text, now, preservePendingPrompt = true)

        suspend fun deliver(outboxId: String?) {
            assertEquals(
                SendResult.Sent,
                OutboxDispatcher(db, FakeMessagingAdapter(), pauseGate = { false }).dispatch(requireNotNull(outboxId)),
            )
        }

        suspend fun failDelivery(outboxId: String?) {
            assertTrue(
                OutboxDispatcher(db, FakeMessagingAdapter(fail = true), pauseGate = { false }).dispatch(requireNotNull(outboxId)) is SendResult.Failed,
            )
        }

        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))

        // Caso A: resumo falhou no envio e o dono fechou o dia inteiro -> lista de dias sem acusar ocupação nem "Escolha outro:".
        listOf("oi", "1", "1", "1", "1").forEach { deliver(sendOp(it, "chat-undel-day").outboxId) }
        val reviewA = sendOp("1", "chat-undel-day")
        assertEquals(Step.REVIEW, reviewA.session.step)
        failDelivery(reviewA.outboxId)

        db.dao().saveTimeBlock(TimeBlockEntity("blk-undel-day", "barber", now - 9 * 60 * minute, now + 15 * 60 * minute, "Folga"))
        val retryA = sendOp("1", "chat-undel-day")
        assertEquals(Step.DATE, retryA.session.step)
        assertFalse(retryA.unrecognizedInput)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val replyA = requireNotNull(retryA.reply)
        assertTrue(
            replyA,
            replyA.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(replyA, replyA.contains("ocupado", ignoreCase = true))
        assertFalse(replyA, replyA.contains("Escolha outro:"))
        assertFalse(replyA, replyA.contains("Qual dia", ignoreCase = true) || replyA.contains("📅"))
        db.dao().deleteTimeBlock("blk-undel-day")

        // Caso B: resumo falhou e bloqueio parcial cobriu só 09:30 -> lista de horários sem choose_time nem ocupação.
        listOf("oi", "1", "1", "1", "1").forEach { deliver(sendOp(it, "chat-undel-part").outboxId) }
        val reviewB = sendOp("1", "chat-undel-part")
        assertEquals(Step.REVIEW, reviewB.session.step)
        failDelivery(reviewB.outboxId)

        db.dao().saveTimeBlock(TimeBlockEntity("blk-undel-part", "barber", now + 30 * minute, now + 60 * minute, "Pausa"))
        val retryB = sendOp("1", "chat-undel-part")
        assertEquals(Step.TIME, retryB.session.step)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val replyB = requireNotNull(retryB.reply)
        assertTrue(replyB, replyB.startsWith("Esse horário não está mais disponível. Escolha outro:\n\n"))
        assertFalse(replyB, replyB.contains("ocupado", ignoreCase = true))
        assertFalse(replyB, replyB.contains("Escolha o melhor horário") || replyB.contains("⏰"))
        assertTrue(replyB, replyB.contains("1️⃣ 10:00"))
        db.dao().deleteTimeBlock("blk-undel-part")

        // Caso C: resumo falhou e outro cliente ocupou o único horário do dia -> ocupado + lista de dias sem "Escolha outro:".
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60 + 30, 10 * 60))
        listOf("oi", "1", "1", "1", "1").forEach { deliver(sendOp(it, "chat-undel-occ").outboxId) }
        val reviewC = sendOp("1", "chat-undel-occ")
        assertEquals(Step.REVIEW, reviewC.session.step)
        failDelivery(reviewC.outboxId)

        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("taken-undel", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        val retryC = sendOp("1", "chat-undel-occ")
        assertEquals(Step.DATE, retryC.session.step)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val replyC = requireNotNull(retryC.reply)
        assertTrue(
            replyC,
            replyC.startsWith("Esse horário acabou de ser ocupado.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(replyC, replyC.contains("Escolha outro:"))
        assertFalse(replyC, replyC.contains("Qual dia", ignoreCase = true) || replyC.contains("📅"))
    }

    @Test
    fun `day turned into day off in DATE omits choose_date and avoids Escolha outro when no days remain`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))

        // Caso A: expediente da quarta removido enquanto cliente está em Step.DATE (todos os 4 estilos).
        for (style in ConversationStyles.presetIds) {
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-date-off-$style"
            listOf("oi", "1", "1").forEach { send(it, chat = chat) }
            val dates = send("1", chat = chat)
            assertEquals(Step.DATE, dates.session.step)
            assertTrue(dates.reply!!.contains("1️⃣ Hoje 16/09"))

            db.dao().deleteWorkingHours("wed")
            val picked = send("1", chat = chat)
            assertEquals("[$style]", Step.DATE, picked.session.step)
            val reply = requireNotNull(picked.reply)
            assertTrue("[$style]:\n$reply", reply.startsWith("Esse dia não está mais disponível. Escolha outro:\n\n1️⃣ Amanhã 17/09"))
            assertFalse(
                "[$style] Não pode antepor título choose_date:\n$reply",
                reply.contains("Qual dia", ignoreCase = true) || reply.contains("Qual data", ignoreCase = true) || reply.contains("📅"),
            )
            assertFalse("[$style]:\n$reply", reply.contains("ocupado", ignoreCase = true))
        }

        // Caso B: folga de dia inteiro via TimeBlockEntity enquanto cliente está em Step.DATE (todos os 4 estilos).
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        for (style in ConversationStyles.presetIds) {
            db.dao().deleteTimeBlock("blk-date-off")
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-date-blk-$style"
            listOf("oi", "1", "1", "1").forEach { send(it, chat = chat) }
            db.dao().saveTimeBlock(TimeBlockEntity("blk-date-off", "barber", now - 9 * 60 * minute, now + 15 * 60 * minute, "Folga"))

            val picked = send("1", chat = chat)
            assertEquals("[$style]", Step.DATE, picked.session.step)
            val reply = requireNotNull(picked.reply)
            assertTrue("[$style]:\n$reply", reply.startsWith("Sem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"))
            assertFalse(
                "[$style] Não pode antepor título choose_date:\n$reply",
                reply.contains("Qual dia", ignoreCase = true) || reply.contains("Qual data", ignoreCase = true) || reply.contains("📅"),
            )
            assertFalse("[$style]:\n$reply", reply.contains("ocupado", ignoreCase = true))
        }

        // Caso C: único dia dos próximos 7 dias vira folga em Step.DATE -> volta para START sem "Escolha outro:".
        db.dao().deleteTimeBlock("blk-date-off")
        db.dao().deleteWorkingHours("thu")
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = ConversationStyles.PADRAO))
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "chat-date-none") }
        db.dao().deleteWorkingHours("wed")
        val noDays = send("1", chat = "chat-date-none")
        assertEquals(Step.START, noDays.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat-date-none")?.kind)
        assertEquals(
            "Esse dia não está mais disponível.\n\nNenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            noDays.reply,
        )
    }

    @Test
    fun `past last slot in TIME and blocked day in reschedule TIME avoid duplicate orders and question titles`() = runBlocking {
        // Caso A: último horário do dia passa do horário em Step.TIME -> lista de dias sem "Escolha outro:" nem choose_date.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60 + 30, 10 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        val offerAt = now + 10 * minute // 09:10
        val pickAt = now + 35 * minute // 09:35 (dentro do timeout de 30 min; 09:30 já passou)

        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-past-last", at = offerAt) }
        val pastDay = send("1", chat = "chat-past-last", at = pickAt)
        assertEquals(Step.DATE, pastDay.session.step)
        val pastReply = requireNotNull(pastDay.reply)
        assertTrue(
            pastReply,
            pastReply.startsWith("Esse horário já passou.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(pastReply, pastReply.contains("Escolha outro:"))
        assertFalse(pastReply, pastReply.contains("Qual dia", ignoreCase = true) || pastReply.contains("📅"))
        assertFalse(pastReply, pastReply.contains("ocupado", ignoreCase = true))

        // Caso B: remarcação em Step.TIME quando o dono bloqueia o dia inteiro -> lista de dias sem acusar ocupação.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        val originalStart = now + 25 * 60 * minute // quinta 17/09 às 10:00
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-resched-blk", "client", "barber", "cut", originalStart, originalStart + 30 * minute, "CONFIRMED"),
            ),
        )
        send("agendamentos", chat = "chat-resched-blk")
        send("1", chat = "chat-resched-blk")
        assertEquals(Step.DATE, send("1", chat = "chat-resched-blk").session.step)
        assertEquals(Step.TIME, send("1", chat = "chat-resched-blk").session.step)

        db.dao().saveTimeBlock(TimeBlockEntity("blk-resched-wed", "barber", now - 9 * 60 * minute, now + 15 * 60 * minute, "Folga"))
        val reschedPicked = send("1", chat = "chat-resched-blk")
        assertEquals(Step.DATE, reschedPicked.session.step)
        assertEquals(ConversationMode.RESCHEDULE, reschedPicked.session.mode)
        assertEquals(originalStart, db.dao().appointment("bk-resched-blk")?.startsAtEpochMs)
        val reschedReply = requireNotNull(reschedPicked.reply)
        assertTrue(
            reschedReply,
            reschedReply.startsWith("Esse horário não está mais disponível.\n\nSem horários livres nesse dia. Escolha outro dia:\n\n1️⃣ Amanhã 17/09"),
        )
        assertFalse(reschedReply, reschedReply.contains("ocupado", ignoreCase = true))
        assertFalse(reschedReply, reschedReply.contains("Escolha outro:"))
        assertFalse(reschedReply, reschedReply.contains("Qual dia", ignoreCase = true) || reschedReply.contains("📅"))
    }

    @Test
    fun `any professional blocked by owner reports unavailable and fallback to other professional keeps single order`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o que está marcado.

        // Caso A: "Qualquer disponível" com bloqueio nos dois profissionais não acusa ocupação nem mostra choose_time.
        listOf("oi", "1", "1", "3", "1").forEach { send(it, chat = "chat-any-blk") }
        db.dao().saveTimeBlock(TimeBlockEntity("blk-any-1", "barber", now + 30 * minute, now + 60 * minute, "Reunião"))
        db.dao().saveTimeBlock(TimeBlockEntity("blk-any-2", "barber2", now + 30 * minute, now + 60 * minute, "Reunião"))

        val anyPicked = send("1", chat = "chat-any-blk")
        assertEquals(Step.TIME, anyPicked.session.step)
        val anyReply = requireNotNull(anyPicked.reply)
        assertTrue(anyReply, anyReply.startsWith("Esse horário não está mais disponível. Escolha outro:\n\n"))
        assertFalse(anyReply, anyReply.contains("ocupado", ignoreCase = true))
        assertFalse(anyReply, anyReply.contains("Escolha o melhor horário") || anyReply.contains("⏰"))
        assertTrue(anyReply, anyReply.contains("1️⃣ 10:00"))
        db.dao().deleteTimeBlock("blk-any-1")
        db.dao().deleteTimeBlock("blk-any-2")

        // Caso B: profissional específico fecha único dia e cai na lista de outros profissionais com só uma ordem.
        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "chat-prof-fallback") }
        db.dao().saveTimeBlock(TimeBlockEntity("blk-joao-all", "barber", now - 9 * 60 * minute, now + 15 * 60 * minute, "Folga"))

        val profFallback = send("1", chat = "chat-prof-fallback")
        assertEquals(Step.PROFESSIONAL, profFallback.session.step)
        val profReply = requireNotNull(profFallback.reply)
        assertTrue(
            profReply,
            profReply.startsWith("Esse horário não está mais disponível.\n\n*João* não tem horário livre nos próximos 7 dias. Escolha outro profissional:\n\n"),
        )
        assertFalse(profReply, profReply.contains("Escolha outro:"))
        assertFalse(profReply, profReply.contains("ocupado", ignoreCase = true))
        assertFalse(profReply, profReply.contains("Boa escolha", ignoreCase = true))
        assertTrue(profReply, profReply.contains("1️⃣ Pedro"))
        assertEquals(
            listOf("barber2", "qualquer"),
            MenuSnapshot.read(db.menus().get("chat-prof-fallback"))?.items?.map { it.id },
        )
    }
}
