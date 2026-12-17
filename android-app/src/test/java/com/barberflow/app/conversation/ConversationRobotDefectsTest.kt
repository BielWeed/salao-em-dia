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
        // No salão cada profissional só atende os serviços vinculados a ela.
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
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
        assertTrue(reply.contains("*atendente*"))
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
        db.dao().deleteWorkingHours("wed")

        for (style in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = style))
            val chat = "chat-r2-date-$style"

            listOf("oi", "1", "1").forEach { send(it, chat = chat) }
            val empty = send("1", chat = chat)
            assertEquals("[$style] Deve voltar para Step.START sem dias livres", Step.START, empty.session.step)
            assertNull("[$style] Não pode salvar menu DATE vazio", db.menus().get(chat))
            val reply = requireNotNull(empty.reply)
            assertEquals(
                "[$style] Deve enviar só o aviso de 7 dias indisponíveis sem choose_date",
                "Nenhum dia disponível nos próximos 7 dias. Digite *atendente* para pedir ajuda.\n0️⃣ Menu principal",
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
        assertNull(db.menus().get("chat-r2-from-date"))
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias. Digite *atendente* para pedir ajuda.\n0️⃣ Menu principal",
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
        assertNull(db.menus().get("chat-r2-from-time"))
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias. Digite *atendente* para pedir ajuda.\n0️⃣ Menu principal",
            emptyFromTime.reply,
        )

        val reopenFromTime = send("ok", chat = "chat-r2-from-time")
        assertEquals(Step.SERVICE, reopenFromTime.session.step)
        assertFalse(reopenFromTime.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat-r2-from-time")?.kind)
        assertTrue(reopenFromTime.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(reopenFromTime.reply!!.contains("entend", ignoreCase = true))
    }
}
