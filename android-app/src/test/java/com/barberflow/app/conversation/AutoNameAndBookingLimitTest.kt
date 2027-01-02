package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.salonServiceSuggestions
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
class AutoNameAndBookingLimitTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var seq = 0
    private val limitRefusalReply =
        "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.\n\n" +
            "2️⃣ *Consultar ou alterar agendamento*\n" +
            "3️⃣ *Falar com atendente*\n" +
            "0️⃣ Menu principal"
    private suspend fun send(chat: String, clientId: String, text: String, at: Long = now) =
        PersistentConversationCoordinator(db).process("auto-${seq++}", chat, clientId, text, at)

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 540, 1080))
        db.dao().saveClient(ClientEntity("wa-client", "Contato", "", source = "whatsapp", nameConfirmed = false))
        db.dao().saveClient(ClientEntity("manual-client", "Maria", "", source = null, nameConfirmed = true))
    }
    @After fun teardown() { db.close() }

    @Test fun `parseClientName trims collapses spaces capitalizes words and rejects invalid inputs`() {
        assertEquals("João Pedro", parseClientName("  joão   pedro  "))
        assertEquals("Ana Clara", parseClientName("ANA CLARA"))
        assertEquals("Jo", parseClientName("jo"))
        assertEquals("A" + "b".repeat(39), parseClientName("a" + "b".repeat(39)))

        assertNull(parseClientName(""))
        assertNull(parseClientName("   "))
        assertNull(parseClientName("a"))
        assertNull(parseClientName("123456"))
        assertNull(parseClientName("😀✂️"))
        assertNull(parseClientName("123 👍"))
        assertNull(parseClientName("a".repeat(41)))
        assertNull(parseClientName("João\nSilva"))
    }

    @Test fun `unconfirmed client is asked name rejects invalid and receives menu after valid name`() = runBlocking {
        val ask = send("wa-chat", "wa-client", "oi")
        assertEquals(Step.ASK_NAME, ask.session.step)
        assertFalse(ask.unrecognizedInput)
        assertTrue(ask.reply!!.contains("qual é o seu *nome*?"))

        val badDigits = send("wa-chat", "wa-client", "99999")
        assertEquals(Step.ASK_NAME, badDigits.session.step)
        assertTrue(badDigits.unrecognizedInput)
        assertFalse(db.dao().client("wa-client")!!.nameConfirmed)

        val badTooLong = send("wa-chat", "wa-client", "x".repeat(41))
        assertEquals(Step.ASK_NAME, badTooLong.session.step)
        assertTrue(badTooLong.unrecognizedInput)

        val ok = send("wa-chat", "wa-client", "  marcos   paulo ")
        assertEquals(Step.SERVICE, ok.session.step)
        assertFalse(ok.unrecognizedInput)
        assertTrue(ok.reply!!.contains("Prazer, *Marcos Paulo*!"))
        assertTrue(ok.reply.contains("1️⃣ *Agendar horário*"))
        val saved = db.dao().client("wa-client")!!
        assertEquals("Marcos Paulo", saved.name)
        assertTrue(saved.nameConfirmed)
    }

    @Test fun `manual client skips name prompt completely`() = runBlocking {
        val result = send("manual-chat", "manual-client", "oi")
        assertEquals(Step.SERVICE, result.session.step)
        assertFalse(result.reply!!.contains("qual é o seu *nome*?"))
        assertTrue(result.reply.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `whatsapp client can book two future slots reschedule them and book again after cancel`() = runBlocking {
        db.dao().saveClient(ClientEntity("wa-client", "Marcos", "", source = "whatsapp", nameConfirmed = true))
        suspend fun bookNext() = listOf("menu", "1", "1", "1", "1", "1", "1").map { send("wa-chat", "wa-client", it) }.last()

        val first = bookNext()
        assertEquals(Step.COMPLETE, first.session.step)
        val second = bookNext()
        assertEquals(Step.COMPLETE, second.session.step)
        assertEquals(2, db.dao().upcoming("wa-client", now).size)

        // 3º horário futuro é recusado logo ao escolher agendar no menu.
        send("wa-chat", "wa-client", "menu")
        val third = send("wa-chat", "wa-client", "1")
        assertEquals(Step.SERVICE, third.session.step)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        assertEquals(limitRefusalReply, third.reply)
        assertFalse(third.reply!!.contains("Corte"))
        assertFalse(third.reply!!.contains("1️⃣ *Agendar horário*"))
        assertEquals(2, db.dao().upcoming("wa-client", now).size)

        // Remarcar um dos 2 horários continua permitido.
        val rescheduled = listOf("menu", "2", "1", "1", "1", "1", "1").map { send("wa-chat", "wa-client", it) }.last()
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        assertEquals(2, db.dao().upcoming("wa-client", now).size)

        // Cancelar 1 libera vaga para marcar um novo horário.
        assertTrue(BookingStore(db).cancel(requireNotNull(first.bookingId)))
        assertEquals(1, db.dao().upcoming("wa-client", now).size)
        val afterCancel = bookNext()
        assertEquals(Step.COMPLETE, afterCancel.session.step)
        assertEquals(2, db.dao().upcoming("wa-client", now).size)
    }

    @Test fun `manual client has no future booking limit`() = runBlocking {
        suspend fun bookNext(chat: String, clientId: String) =
            listOf("menu", "1", "1", "1", "1", "1", "1").map { send(chat, clientId, it) }.last()

        assertEquals(Step.COMPLETE, bookNext("manual-chat", "manual-client").session.step)
        assertEquals(Step.COMPLETE, bookNext("manual-chat", "manual-client").session.step)

        send("manual-chat", "manual-client", "menu")
        val thirdServices = send("manual-chat", "manual-client", "1")
        assertEquals(Step.SERVICE, thirdServices.session.step)
        assertEquals("SERVICES", db.menus().get("manual-chat")?.kind)
        assertTrue(thirdServices.reply!!.contains("1️⃣ Corte"))
        assertFalse(thirdServices.reply.contains("Você já tem 2 horários"))
        assertEquals(Step.COMPLETE, listOf("1", "1", "1", "1", "1").map { send("manual-chat", "manual-client", it) }.last().session.step)
        assertEquals(3, db.dao().upcoming("manual-client", now).size)

        // Cliente criado pelo barbeiro com source explícito diferente de "whatsapp" também nunca é bloqueado.
        db.dao().saveClient(ClientEntity("app-client", "Pedro", "", source = "manual", nameConfirmed = true))
        val minute = 60_000L
        assertTrue(BookingStore(db).reserve(AppointmentEntity("app-1", "app-client", "barber", "cut", now + 180 * minute, now + 210 * minute, "CONFIRMED")))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("app-2", "app-client", "barber", "cut", now + 240 * minute, now + 270 * minute, "CONFIRMED")))
        send("app-chat", "app-client", "oi")
        val appServices = send("app-chat", "app-client", "1")
        assertEquals(Step.SERVICE, appServices.session.step)
        assertEquals("SERVICES", db.menus().get("app-chat")?.kind)
        assertTrue(appServices.reply!!.contains("1️⃣ Corte"))
        assertFalse(appServices.reply.contains("Você já tem 2 horários"))
    }

    @Test fun `whatsapp client with two upcoming bookings is refused right away at menu 1 and agendar`() = runBlocking {
        val minute = 60_000L
        db.dao().saveClient(ClientEntity("wa-client", "Marcos", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("up-1", "wa-client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED")))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("up-2", "wa-client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED")))

        val menu = send("wa-chat", "wa-client", "oi")
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        assertTrue(menu.reply!!.contains("1️⃣ *Agendar horário*"))

        val refused = send("wa-chat", "wa-client", "1")
        assertEquals(Step.SERVICE, refused.session.step)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        assertEquals(limitRefusalReply, refused.reply)
        assertFalse(refused.reply!!.contains("Corte"))
        assertFalse(refused.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(refused.reply.contains("Qual serviço"))
        assertEquals(2, db.dao().upcoming("wa-client", now).size)

        send("wa-chat", "wa-client", "menu")
        val refusedByWord = send("wa-chat", "wa-client", "agendar")
        assertEquals(Step.SERVICE, refusedByWord.session.step)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        assertEquals(limitRefusalReply, refusedByWord.reply)
        assertFalse(refusedByWord.reply!!.contains("Corte"))
        assertFalse(refusedByWord.reply!!.contains("1️⃣ *Agendar horário*"))
        assertEquals(2, db.dao().upcoming("wa-client", now).size)
    }

    @Test fun `whatsapp client at limit can open menu 2 cancel one booking and then option 1 shows services`() = runBlocking {
        val minute = 60_000L
        db.dao().saveClient(ClientEntity("wa-client", "Marcos", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("up-1", "wa-client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED")))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("up-2", "wa-client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED")))

        send("wa-chat", "wa-client", "oi")
        val refused = send("wa-chat", "wa-client", "1")
        assertEquals(Step.SERVICE, refused.session.step)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        assertEquals(limitRefusalReply, refused.reply)

        // Logo após a recusa, "2" abre os agendamentos direto (sem precisar mandar "oi" ou "menu").
        val bookings = send("wa-chat", "wa-client", "2")
        assertEquals("APPOINTMENTS", db.menus().get("wa-chat")?.kind)
        assertTrue(bookings.reply!!.contains("1️⃣ Corte com João"))
        assertTrue(send("wa-chat", "wa-client", "1").reply!!.contains("2️⃣ *Cancelar*"))
        assertEquals(Step.REVIEW, send("wa-chat", "wa-client", "2").session.step)
        val cancelled = send("wa-chat", "wa-client", "1")
        assertEquals(Step.COMPLETE, cancelled.session.step)
        assertEquals("CANCELLED", db.dao().appointment("up-1")!!.status)
        assertEquals(1, db.dao().upcoming("wa-client", now).size)

        // Depois de cancelar, "1" volta a mostrar a lista de serviços.
        send("wa-chat", "wa-client", "menu")
        val services = send("wa-chat", "wa-client", "1")
        assertEquals(Step.SERVICE, services.session.step)
        assertEquals("SERVICES", db.menus().get("wa-chat")?.kind)
        assertTrue(services.reply!!.contains("1️⃣ Corte"))
        assertFalse(services.reply.contains("Você já tem 2 horários"))
    }

    @Test fun `whatsapp client with two past confirmed bookings and zero upcoming can book normally`() = runBlocking {
        val minute = 60_000L
        db.dao().saveClient(ClientEntity("wa-client", "Marcos", "", source = "whatsapp", nameConfirmed = true))
        db.dao().insertAppointment(AppointmentEntity("past-1", "wa-client", "barber", "cut", now - 120 * minute, now - 90 * minute, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("past-2", "wa-client", "barber", "cut", now - 60 * minute, now - 30 * minute, "CONFIRMED"))
        assertEquals(0, db.dao().upcoming("wa-client", now).size)

        send("wa-chat", "wa-client", "oi")
        val services = send("wa-chat", "wa-client", "1")
        assertEquals(Step.SERVICE, services.session.step)
        assertEquals("SERVICES", db.menus().get("wa-chat")?.kind)
        assertTrue(services.reply!!.contains("1️⃣ Corte"))
        assertFalse(services.reply.contains("Você já tem 2 horários"))

        val booked = listOf("1", "1", "1", "1", "1").map { send("wa-chat", "wa-client", it) }.last()
        assertEquals(Step.COMPLETE, booked.session.step)
        assertEquals(1, db.dao().upcoming("wa-client", now).size)
    }

    @Test fun `whatsapp client with one upcoming booking can still book and confirm still blocks if second arrives mid flow`() = runBlocking {
        val minute = 60_000L
        db.dao().saveClient(ClientEntity("wa-one", "Marcos", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("one-1", "wa-one", "barber", "cut", now + 240 * minute, now + 270 * minute, "CONFIRMED")))

        send("wa-one-chat", "wa-one", "oi")
        val services = send("wa-one-chat", "wa-one", "1")
        assertEquals(Step.SERVICE, services.session.step)
        assertEquals("SERVICES", db.menus().get("wa-one-chat")?.kind)
        assertTrue(services.reply!!.contains("1️⃣ Corte"))
        val booked = listOf("1", "1", "1", "1", "1").map { send("wa-one-chat", "wa-one", it) }.last()
        assertEquals(Step.COMPLETE, booked.session.step)
        assertEquals(2, db.dao().upcoming("wa-one", now).size)

        // Última linha de defesa em confirm(...): começa com 1 agendamento, entra um 2º antes de confirmar.
        db.dao().saveClient(ClientEntity("wa-race", "Lucas", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("race-1", "wa-race", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED")))
        val review = listOf("oi", "1", "1", "1", "1", "1").map { send("wa-race-chat", "wa-race", it) }.last()
        assertEquals(Step.REVIEW, review.session.step)

        assertTrue(BookingStore(db).reserve(AppointmentEntity("race-2", "wa-race", "barber", "cut", now + 180 * minute, now + 210 * minute, "CONFIRMED")))
        val blockedAtConfirm = send("wa-race-chat", "wa-race", "1")
        assertEquals(Step.SERVICE, blockedAtConfirm.session.step)
        val raceMenu = MenuSnapshot.read(db.menus().get("wa-race-chat"))
        assertEquals("MAIN", raceMenu?.kind)
        assertEquals(blockedAtConfirm.outboxId, raceMenu?.rebuiltOutboxId)
        assertEquals(limitRefusalReply, blockedAtConfirm.reply)
        assertFalse(blockedAtConfirm.reply!!.contains("1️⃣ *Agendar horário*"))
        assertEquals(2, db.dao().upcoming("wa-race", now).size)
    }

    @Test fun `after booking limit refusal options 2 3 1 menu and 0 work immediately from both entry points`() = runBlocking {
        val minute = 60_000L
        db.dao().saveClient(ClientEntity("wa-menu", "Marcos", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("m-1", "wa-menu", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED")))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("m-2", "wa-menu", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED")))

        // Caminho do menu principal ("1"): recusa mantém MAIN com rebuiltOutboxId preenchido.
        send("wa-menu-chat", "wa-menu", "oi")
        val refused = send("wa-menu-chat", "wa-menu", "1")
        assertEquals(Step.SERVICE, refused.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get("wa-menu-chat"))?.kind)
        assertEquals(refused.outboxId, MenuSnapshot.read(db.menus().get("wa-menu-chat"))?.rebuiltOutboxId)
        assertEquals(limitRefusalReply, refused.reply)

        // "1" logo após a recusa recusa de novo sem abrir serviços nem criar 3º agendamento.
        val refusedAgain = send("wa-menu-chat", "wa-menu", "1")
        assertEquals(Step.SERVICE, refusedAgain.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get("wa-menu-chat"))?.kind)
        assertEquals(limitRefusalReply, refusedAgain.reply)
        assertFalse(refusedAgain.reply!!.contains("Corte"))
        assertEquals(2, db.dao().upcoming("wa-menu", now).size)

        // "2" abre diretamente a lista com os 2 agendamentos.
        val appts = send("wa-menu-chat", "wa-menu", "2")
        assertEquals("APPOINTMENTS", db.menus().get("wa-menu-chat")?.kind)
        assertTrue(appts.reply!!.contains("1️⃣ Corte com João"))
        assertTrue(appts.reply!!.contains("2️⃣ Corte com João"))

        // "menu" e "0" reabrem o menu principal completo (1, 2 e 3).
        send("wa-menu-chat", "wa-menu", "0")
        send("wa-menu-chat", "wa-menu", "1")
        val mainByWord = send("wa-menu-chat", "wa-menu", "menu")
        assertEquals(Step.SERVICE, mainByWord.session.step)
        assertTrue(mainByWord.reply!!.contains("1️⃣ *Agendar horário*"))
        assertTrue(mainByWord.reply!!.contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertTrue(mainByWord.reply!!.contains("3️⃣ *Falar com atendente*"))

        send("wa-menu-chat", "wa-menu", "1")
        val mainByZero = send("wa-menu-chat", "wa-menu", "0")
        assertEquals(Step.SERVICE, mainByZero.session.step)
        assertTrue(mainByZero.reply!!.contains("1️⃣ *Agendar horário*"))
        assertTrue(mainByZero.reply!!.contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertTrue(mainByZero.reply!!.contains("3️⃣ *Falar com atendente*"))

        // "3" transfere diretamente para atendimento humano.
        send("wa-menu-chat", "wa-menu", "1")
        val human = send("wa-menu-chat", "wa-menu", "3")
        assertEquals(Step.HUMAN, human.session.step)

        // Caminho de confirm() com corrida: opções 2 e 3 funcionam direto após a recusa.
        db.dao().saveClient(ClientEntity("wa-race-2", "Lucas", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("r2-1", "wa-race-2", "barber", "cut", now + 180 * minute, now + 210 * minute, "CONFIRMED")))
        listOf("oi", "1", "1", "1", "1", "1").forEach { send("wa-race-chat-2", "wa-race-2", it) }
        assertTrue(BookingStore(db).reserve(AppointmentEntity("r2-2", "wa-race-2", "barber", "cut", now + 240 * minute, now + 270 * minute, "CONFIRMED")))
        val blocked = send("wa-race-chat-2", "wa-race-2", "1")
        assertEquals(Step.SERVICE, blocked.session.step)
        assertEquals(limitRefusalReply, blocked.reply)
        val raceAppts = send("wa-race-chat-2", "wa-race-2", "2")
        assertEquals("APPOINTMENTS", db.menus().get("wa-race-chat-2")?.kind)
        assertTrue(raceAppts.reply!!.contains("1️⃣ Corte com João"))
        assertTrue(raceAppts.reply!!.contains("2️⃣ Corte com João"))

        db.dao().saveClient(ClientEntity("wa-race-3", "Paula", "", source = "whatsapp", nameConfirmed = true))
        assertTrue(BookingStore(db).reserve(AppointmentEntity("r3-1", "wa-race-3", "barber", "cut", now + 300 * minute, now + 330 * minute, "CONFIRMED")))
        listOf("oi", "1", "1", "1", "1", "1").forEach { send("wa-race-chat-3", "wa-race-3", it) }
        assertTrue(BookingStore(db).reserve(AppointmentEntity("r3-2", "wa-race-3", "barber", "cut", now + 360 * minute, now + 390 * minute, "CONFIRMED")))
        assertEquals(Step.SERVICE, send("wa-race-chat-3", "wa-race-3", "1").session.step)
        assertEquals(Step.HUMAN, send("wa-race-chat-3", "wa-race-3", "3").session.step)
    }

    @Test fun `saved greeting edit is ignored and never leaks provisional alias`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", "Fala, {{client}}!"))
        db.dao().saveClient(ClientEntity("alias-client", "Zé do Calote", "", source = "whatsapp", nameConfirmed = false))

        val provisionalReply = send("alias-chat", "alias-client", "oi").reply!!
        assertFalse("Apelido da agenda não pode ir para cliente provisório: $provisionalReply", provisionalReply.contains("Zé do Calote"))
        assertFalse("Texto editado antigo não pode aparecer: $provisionalReply", provisionalReply.contains("Fala,"))
        assertFalse("Placeholder não pode vazar: $provisionalReply", provisionalReply.contains("{{"))
        assertTrue(provisionalReply.contains(MessageTemplates.defaultBody("greeting")))
        assertTrue(provisionalReply.contains("qual é o seu *nome*?"))

        val confirmedReply = send("manual-chat", "manual-client", "oi").reply!!
        assertFalse("Texto editado em message_templates deve ser ignorado: $confirmedReply", confirmedReply.contains("Fala, Maria!"))
        assertTrue(confirmedReply.contains("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertFalse(confirmedReply.contains("{{"))
    }

    @Test fun `parseClientName rejects what the customer wants instead of a name`() {
        listOf(
            "Corte", "Corte e barba", "corte social", "Barba", "Cabelo e barba", "Sobrancelha", "Cortar o cabelo",
            "Unha", "As unhas", "Fazer as unhas", "Fazer a unha", "Só as unhas", "Pé e mão", "Mão e pé", "Pés e mãos", "As mãos", "Os pés", "Fazer o pé",
            "Fazer pé e mão", "Manicure e pedicure", "Francesinha", "Banho de gel", "Lavar o cabelo", "Extensão de cílios", "Designer de unhas",
            "Fazer o pé hoje", "Só pé", "Pé e a mão", "Manutenção", "Manutenção de unha", "Fibra de vidro", "Blindagem", "Make", "Fazer make",
            "Morena iluminada", "Reconstrução", "Cronograma capilar", "Design", "Design sobrancelha", "Lash lifting", "Volume brasileiro",
            "Escova", "Uma escova", "Fazer uma escova", "Escova progressiva", "Progressiva", "Sobrancelhas", "Mechas", "Luzes", "Pintar o cabelo",
            "Hidratação", "Depilação", "Fazer o buço", "Limpeza de pele", "Maquiagem", "Penteado", "Retoque de raiz",
            "Fazer a barba", "Só corte", "Só a barba", "Só um corte", "Fazer um corte", "Um corte", "Horários disponíveis", "Eu quero cortar", "Pra cortar", "Tem horário hoje", "Tem vaga", "Vaga pra hoje",
            "Pode ser hoje", "Dá pra marcar", "Hoje", "Hoje à tarde", "Amanhã", "Amanhã de manhã", "Agora", "Sábado", "Sábado de manhã",
            "Terça-feira", "sexta feira", "Na terça", "No domingo", "Pra hoje", "De manhã", "À tarde", "Mais tarde", "Quanto custa",
            "Quanto é o corte", "Qual o valor", "Onde fica", "Que horas abre", "Aceita pix", "Sou cliente", "Eu já sou cliente", "Já corto aí",
            "Sou eu", "Fala mano", "Fala aí", "Salve", "Tudo certo", "Beleza", "Blz", "Oiii", "Kkkk", "Tá bom", "Vlw",
        ).forEach { assertNull("resposta que não é nome: '$it'", parseClientName(it)) }
    }

    @Test fun `every service the app suggests is refused as a client name`() {
        salonServiceSuggestions().forEach { assertNull("serviço não é nome: '${it.name}'", parseClientName(it.name)) }
    }

    @Test fun `parseClientName rejects an affectionate way of calling the salon`() {
        for (text in listOf(
            "oi minha linda", "Oi, meu amor", "minha querida", "olá minha flor", "bom dia meu bem", "oi minha linda tudo bem", "meu anjo", "oi minha amiga",
        )) assertNull("não é nome: '$text'", parseClientName(text))
        for (name in listOf("Linda", "Flor", "Linda Maria", "Flor Amorim", "Angela")) assertEquals(name, parseClientName(name))
        assertEquals("Linda", parseClientName("oi, meu nome é Linda"))
    }

    @Test fun `parseClientName keeps real names that look like salon words`() {
        listOf(
            "Ana Penteado", "Cunha", "Luz", "Luzia", "Luzinete", "Escobar", "Pérola", "Pê", "Pê Silva", "Henrique", "Henna", "Morena", "Manhães", "Heloísa", "Lavínia", "Peter", "Pietra", "Maomé", "Manuela", "Umbelina Luzes",
            "Minho", "Meury", "Asafe", "Osmar", "Uma", "João Barba", "Bárbara", "Barbosa", "Maria Beleza", "Pedro Corte Real", "Corte Real", "Nô Souza", "Ná Ozzetti", "Sô Zé", "Só Pedro", "Cortez", "Domingos", "Domingo Silva",
            "João Da Quinta", "Quinta", "Terça", "Salvador", "Salvina", "Bento", "Horácio", "Manhães", "Temer", "Temístocles", "Falabella",
            "Fala", "Pedro Sabino", "Eunice", "Euclides", "Jairo", "Jandira", "Dalva", "Dayane", "Noel", "Noah", "Natan", "Nadir", "Paraíso",
            "Quênia", "Quésia", "Umberto", "Umbelina", "Sofia", "Soraia", "Tales", "Tainá", "Kaká", "De Paula", "Da Silva", "Do Carmo", "Ondina", "Agostinho", "Pilar",
        ).forEach { assertEquals(it, parseClientName(it)) }
        assertEquals("Corte-real", parseClientName("Corte-Real"))
    }

    @Test fun `parseClientName accepts the curly apostrophe of the iPhone and the name after pode chamar de`() {
        assertEquals("D'ávila", parseClientName("D\u2019Ávila"))
        assertEquals("Joana Sant'ana", parseClientName("Joana Sant\u2019Ana"))
        assertEquals(parseClientName("D'Ávila"), parseClientName("D\u2018Ávila"))
        assertEquals(parseClientName("D'Ávila"), parseClientName("D\u00B4Ávila"))
        assertEquals(parseClientName("D'Ávila"), parseClientName("D`Ávila"))
        assertEquals("Bia", parseClientName("Pode chamar de Bia"))
        assertEquals("Maria", parseClientName("Eu chamo Maria"))
        assertEquals("Maria Clara", parseClientName("Chamo Maria Clara"))
        assertNull(parseClientName("Pode chamar de"))
        assertNull(parseClientName("Pode chamar de manhã"))
        assertNull(parseClientName("Eu chamo depois"))
        assertNull(parseClientName("Pode ser sexta"))
    }

    @Test fun `parseClientName rejects more openings that are not a name`() {
        listOf(
            "Oie", "Oiee", "Oii", "Valores", "Preços", "Tabela de preços", "Segunda", "Quarta", "Sexta à tarde", "Agendamento", "Encaixe",
            "Posso marcar",
        ).forEach { assertNull("resposta que não é nome: '$it'", parseClientName(it)) }
        listOf("Oier", "Valoria", "Terça", "Quinta", "Sextílio", "Possidônio", "Segundo").forEach { assertEquals(it, parseClientName(it)) }
    }

    @Test fun `parseClientName rejects commands intents digits and more than four words while accepting real names`() {
        assertEquals("Carlos", parseClientName("Carlos"))
        assertEquals("Ana Paula", parseClientName("Ana Paula"))
        assertEquals("João Da Silva", parseClientName("João da Silva"))
        assertEquals("Simone", parseClientName("Simone"))
        assertEquals("Olavo", parseClientName("Olavo"))
        assertEquals("Naomi", parseClientName("Naomi"))

        listOf(
            "Quero marcar um corte",
            "menu",
            "Menu!",
            "agendar",
            "voltar",
            "sair",
            "cancelar",
            "marcar horario",
            "remarcar",
            "mudar meu horário",
            "trocar minha escova",
            "muda meu horário",
            "horário",
            "queria cortar",
            "gostaria de agendar",
            "preciso cortar",
            "oi",
            "Olá!",
            "opa tudo bem",
            "eai",
            "e aí",
            "Bom dia!",
            "Boa tarde",
            "Boa noite",
            "tudo bem?",
            "obrigado",
            "obrigada",
            "valeu",
            "sim",
            "não",
            "ok",
            "Carlos 2",
            "João Pedro da Silva Santos",
        ).forEach { rejected ->
            assertNull("Entrada não deve ser aceita como nome: '$rejected'", parseClientName(rejected))
        }
    }

    @Test fun `parseClientName rejects holiday wishes and keeps names that look like them`() {
        listOf(
            "Feliz ano novo!", "FELIZ ANO NOVO", "🎉 Feliz ano novo 🎉", "Um feliz ano novo", "Te desejo feliz natal",
            "Feliz Natal", "Boas festas!", "Bom ano novo", "Ótimo ano novo", "Próspero ano novo", "Boa virada", "Boas entradas",
            "Feliz novo ano", "Feliz virada", "Ótimas festas", "Bom Natal", "Um abençoado Natal",
        ).forEach { assertNull("voto de festa não é nome: '$it'", parseClientName(it)) }

        listOf("Feliz", "Maria Feliz", "Feliz Santos", "Natália", "Anoar", "Natal Silva", "Bom Jesus").forEach {
            assertEquals(it, parseClientName(it))
        }
    }

    @Test fun `a holiday wish answered to the name question asks the name again and never becomes the client name`() = runBlocking {
        assertEquals(Step.ASK_NAME, send("wa-chat", "wa-client", "oi").session.step)

        val wish = send("wa-chat", "wa-client", "Feliz ano novo!")
        assertEquals(Step.ASK_NAME, wish.session.step)
        assertTrue(wish.reply!!.contains("nome", ignoreCase = true))
        assertFalse(db.dao().client("wa-client")!!.nameConfirmed)

        assertEquals(Step.SERVICE, send("wa-chat", "wa-client", "Carla").session.step)
        assertEquals("Carla", db.dao().client("wa-client")!!.name)
    }

    @Test fun `name prompt rejects commands and intents and accepts valid names`() = runBlocking {
        assertEquals(Step.ASK_NAME, send("wa-chat", "wa-client", "oi").session.step)

        val intent = send("wa-chat", "wa-client", "Quero marcar um corte")
        assertEquals(Step.ASK_NAME, intent.session.step)
        assertTrue(intent.unrecognizedInput)
        assertTrue(intent.reply!!.contains("nome", ignoreCase = true))
        assertFalse(db.dao().client("wa-client")!!.nameConfirmed)

        val cmd = send("wa-chat", "wa-client", "menu")
        assertEquals(Step.ASK_NAME, cmd.session.step)
        assertTrue(cmd.unrecognizedInput)
        assertTrue(cmd.reply!!.contains("nome", ignoreCase = true))
        assertFalse(db.dao().client("wa-client")!!.nameConfirmed)

        val accepted = send("wa-chat", "wa-client", "Carlos")
        assertEquals(Step.SERVICE, accepted.session.step)
        assertFalse(accepted.unrecognizedInput)
        assertEquals("Carlos", db.dao().client("wa-client")!!.name)
        assertTrue(db.dao().client("wa-client")!!.nameConfirmed)

        db.dao().saveClient(ClientEntity("wa-client-2", "Contato 2", "", source = "whatsapp", nameConfirmed = false))
        assertEquals(Step.ASK_NAME, send("wa-chat-2", "wa-client-2", "oi").session.step)
        val compound = send("wa-chat-2", "wa-client-2", "Ana Paula")
        assertEquals(Step.SERVICE, compound.session.step)
        assertFalse(compound.unrecognizedInput)
        assertEquals("Ana Paula", db.dao().client("wa-client-2")!!.name)
        assertTrue(db.dao().client("wa-client-2")!!.nameConfirmed)
    }

    @Test fun `ask name rejects all robot commands and hands off atendente with punctuation article or accent`() = runBlocking {
        listOf(
            "Atendente",
            "Atendente!",
            "Falar com atendente",
            "Falar com o atendente",
            "Reagendar",
            "Reiniciar",
            "Agendamentos",
            "Meus agendamentos",
            "Consultar",
            "Confirmar",
            "Início",
            "inicio",
        ).forEach { rejected ->
            assertNull("Comando do robô não deve ser aceito como nome: '$rejected'", parseClientName(rejected))
        }
        assertEquals("Reinaldo", parseClientName("Reinaldo"))
        assertEquals("Inácio", parseClientName("Inácio"))
        assertEquals("Fábio", parseClientName("Fábio"))

        listOf("Atendente!", "Atendente.", "Falar com atendente!", "Falar com o atendente", "atêndente").forEachIndexed { idx, phrase ->
            val clientId = "wa-human-$idx"
            val chat = "wa-chat-human-$idx"
            db.dao().saveClient(ClientEntity(clientId, "Contato $idx", "", source = "whatsapp", nameConfirmed = false))
            assertEquals(Step.ASK_NAME, send(chat, clientId, "oi").session.step)
            val handoff = send(chat, clientId, phrase)
            assertEquals("[$phrase] deve transferir para HUMAN", Step.HUMAN, handoff.session.step)
            val saved = db.dao().client(clientId)!!
            assertFalse("[$phrase] não pode confirmar o nome", saved.nameConfirmed)
            assertEquals("Contato $idx", saved.name)
        }

        listOf("Reagendar", "Reiniciar", "Agendamentos", "Meus agendamentos", "Consultar", "Confirmar", "Início").forEachIndexed { idx, command ->
            val clientId = "wa-cmd-$idx"
            val chat = "wa-chat-cmd-$idx"
            db.dao().saveClient(ClientEntity(clientId, "Contato cmd $idx", "", source = "whatsapp", nameConfirmed = false))
            assertEquals(Step.ASK_NAME, send(chat, clientId, "oi").session.step)
            val rejected = send(chat, clientId, command)
            assertEquals("[$command] deve permanecer em ASK_NAME", Step.ASK_NAME, rejected.session.step)
            assertTrue("[$command] deve contar como entrada não reconhecida", rejected.unrecognizedInput)
            assertFalse("[$command] não pode confirmar o nome", db.dao().client(clientId)!!.nameConfirmed)
        }
    }

    @Test fun `voltar with confirmed name and session in ask name shows main menu and moves to service`() = runBlocking {
        assertEquals(Step.ASK_NAME, send("wa-chat", "wa-client", "oi").session.step)
        db.dao().saveClient(ClientEntity("wa-client", "Marcos", "", source = "whatsapp", nameConfirmed = true))

        val back = send("wa-chat", "wa-client", "voltar")
        assertEquals(Step.SERVICE, back.session.step)
        assertEquals("SERVICE", db.dao().conversation("wa-chat")?.step)
        assertFalse(back.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        val reply = requireNotNull(back.reply)
        assertTrue(reply, reply.contains("1️⃣ *Agendar horário*"))
        assertFalse(reply, reply.contains("Voltamos uma etapa"))
    }
}
