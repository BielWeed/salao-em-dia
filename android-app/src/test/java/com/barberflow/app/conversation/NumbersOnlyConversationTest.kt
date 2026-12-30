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

/**
 * Regra do dono (20/12/2026): no robô só existe escolha por número. Nenhuma mensagem pode pedir ao cliente que
 * digite uma palavra ("menu", "voltar", "atendente", "agendamentos", "confirmar"), e o "0" volta ao menu principal
 * em qualquer ponto, inclusive depois de concluir ou cancelar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NumbersOnlyConversationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var event = 0
    private val zero = "0️⃣ Menu principal"

    /** Todo trecho que manda o cliente escrever uma palavra em vez de um número. */
    private val typedWordInstruction = Regex(
        "(?i:digit(e|ar|a)\\b|escreva|escrever|mande a palavra|envie a palavra)|" +
            "[Rr]esponda\\s+\\*?(menu|voltar|atendente|agendamentos|confirmar)|" +
            // Em minúsculas: "*Confirmar*" com maiúscula é rótulo de opção numerada, não instrução.
            "\\*(menu|voltar|atendente|agendamentos|confirmar)\\*",
    )

    /** Única exceção (dono, 29/12/2026): na lista de serviços e na de profissionais dá para escrever o nome. */
    private val nameInvitation = Regex(" Ou só escreva o que você quer, que a gente verifica\\.| Ou só escreva o nome\\.| ou escreva o nome:")

    private val seen = mutableListOf<String>()
    private val steps = mutableSetOf<Step>()

    private suspend fun send(text: String, chat: String = "chat", client: String = "client"): ProcessResult {
        val result = PersistentConversationCoordinator(db).process("n${event++}", chat, client, text, now)
        result.reply?.let { seen += it }
        steps += result.session.step
        return result
    }

    private suspend fun sendAll(vararg inputs: String, chat: String = "chat", client: String = "client") =
        inputs.forEach { send(it, chat, client) }

    private fun assertNoTypedWord(replies: List<String>, where: String) {
        val bad = replies.filter { typedWordInstruction.containsMatchIn(it.replace(nameInvitation, "")) }
        assertTrue("$where: mensagem pede para digitar palavra:\n${bad.joinToString("\n---\n")}", bad.isEmpty())
    }

    private fun booking(id: String, client: String = "client", start: Long = now + 60 * minute) =
        AppointmentEntity(id, client, "barber", "cut", start, start + 30 * minute, "CONFIRMED")

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }
    @After fun tearDown() { db.close() }

    // --- Roteiro exato visto pelo dono no celular: cancelar só com números ---------------------------------------

    @Test fun `cancelling with numbers ends on the zero option and never asks to type menu`() = runBlocking {
        assertTrue(BookingStore(db).reserve(booking("mine")))
        send("0")
        val list = send("2")
        assertTrue(list.reply!!.contains("Responda com o *número* para reagendar ou cancelar."))
        val action = send("1")
        assertTrue(action.reply!!.contains("1️⃣ *Reagendar*\n2️⃣ *Cancelar*"))
        val review = send("2")
        assertTrue(review.reply!!.contains("1️⃣ *Confirmar cancelamento*\n2️⃣ *Voltar ao menu*"))
        val cancelled = send("1")
        assertEquals(Step.COMPLETE, cancelled.session.step)
        assertEquals("CANCELLED", db.dao().appointment("mine")!!.status)
        val reply = cancelled.reply!!
        assertTrue(reply, reply.startsWith("*Agendamento cancelado*, *Maria*."))
        assertFalse(reply, reply.contains("responda", ignoreCase = true))
        assertFalse(reply, reply.contains("*menu*"))
        assertTrue(reply, reply.endsWith("Para marcar outro horário, volte ao menu principal.\n$zero"))
    }

    @Test fun `zero after cancelling opens the main menu`() = runBlocking {
        assertTrue(BookingStore(db).reserve(booking("mine")))
        sendAll("0", "2", "1", "2", "1")
        assertEquals("CANCELLED", db.dao().appointment("mine")!!.status)
        val back = send("0")
        assertEquals(Step.SERVICE, back.session.step)
        assertTrue(back.reply!!, back.reply!!.contains("1️⃣ *Agendar horário*\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*"))
        assertFalse(back.reply!!, back.reply!!.contains("Não consegui entender"))
        // E o menu aberto pelo "0" funciona de verdade: "1" abre a lista de serviços.
        assertTrue(send("1").reply!!.contains("Qual serviço você deseja?"))
    }

    @Test fun `zero also works as an emoji keycap after cancelling`() = runBlocking {
        assertTrue(BookingStore(db).reserve(booking("mine")))
        sendAll("0", "2", "1", "2", "1")
        assertTrue(send("0️⃣").reply!!.contains("1️⃣ *Agendar horário*"))
    }

    // --- Concluído: agendamento confirmado e "ação já concluída" ------------------------------------------------

    private suspend fun bookFirstSlot(chat: String = "chat"): ProcessResult {
        sendAll("oi", "1", "1", "1", "1", "1", chat = chat)
        return send("1", chat = chat)
    }

    @Test fun `confirmed booking ends on the zero option and never asks to type menu`() = runBlocking {
        sendAll("oi", "1", "1", "1", "1", "1", "1")
        val confirmed = seen.last()
        assertTrue(confirmed, confirmed.startsWith("✅ *Horário confirmado*, *Maria*!"))
        assertFalse(confirmed, confirmed.contains("*menu*"))
        assertFalse(confirmed, confirmed.contains("responda", ignoreCase = true))
        assertTrue(confirmed, confirmed.endsWith("Se precisar mudar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n$zero"))
    }

    @Test fun `numbers with punctuation or with the word opcao book like the plain number`() = runBlocking {
        listOf("oi", "opção 1", "1.", "1)", "Opcao 1", "número 1", "1!").forEach { text ->
            assertFalse("'$text' precisa ser entendido", send(text).unrecognizedInput)
        }
        assertTrue(seen.last(), seen.last().startsWith("✅ *Horário confirmado*, *Maria*!"))
        assertTrue(send("0.").reply!!.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `zero after a confirmed booking opens the main menu`() = runBlocking {
        sendAll("oi", "1", "1", "1", "1", "1", "1")
        val back = send("0")
        assertEquals(Step.SERVICE, back.session.step)
        assertTrue(back.reply!!, back.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(back.reply!!, back.reply!!.contains("Não consegui entender"))
    }

    @Test fun `typing after a finished action answers with the zero option and not with a word to type`() = runBlocking {
        sendAll("oi", "1", "1", "1", "1", "1", "1")
        val again = send("oi")
        assertEquals(Step.COMPLETE, again.session.step)
        val reply = again.reply!!
        assertTrue(reply, reply.contains("*Tudo certo por aqui!*"))
        assertFalse(reply, reply.contains("*menu*"))
        assertFalse(reply, reply.contains("*agendamentos*"))
        assertTrue(reply, reply.endsWith(zero))
        assertEquals(Step.SERVICE, send("0").session.step)
    }

    @Test fun `every text style ends finished conversations on the zero option`() = runBlocking {
        for (preset in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = preset))
            val chat = "chat-$preset"
            seen.clear()
            bookFirstSlot(chat)
            val confirmed = seen.last()
            assertTrue("$preset: $confirmed", confirmed.endsWith("\n$zero"))
            assertFalse("$preset: $confirmed", confirmed.contains("menu*"))
            assertTrue("$preset: $confirmed", confirmed.contains("escolha *2*") || confirmed.contains("escolhe *2*"))
            val complete = send("oi", chat = chat).reply!!
            assertTrue("$preset: $complete", complete.endsWith(zero))
            assertNoTypedWord(seen, preset)
            assertEquals("$preset", Step.SERVICE, send("0", chat = chat).session.step)
        }
    }

    // --- Varredura: nenhuma mensagem do robô pede palavra --------------------------------------------------------

    @Test fun `sweep of the main journeys never asks to type a word`() = runBlocking {
        assertTrue(BookingStore(db).reserve(booking("mine")))
        // Reserva no salão: agenda, erra a cada passo (palavras e números fora da lista), volta e conclui.
        sendAll(
            "oi", "abc", "1", "banana", "9", "1", "ola", "99", "1", "amanha", "10:00", "1", "dez horas", "99",
            "confirmar", "voltar", "2", "voltar", "1", "1", "confirmar", "1",
        )
        // Depois de concluir: palavras soltas e o "0".
        sendAll("oi", "menu", "voltar", "agendamentos", "confirmar", "0")
        // Consulta, cancelamento e remarcação.
        sendAll("2", "x", "1", "x", "2", "x", "1", "oi", "agendamentos", "voltar", "confirmar", "0")
        assertTrue(BookingStore(db).reserve(booking("second", start = now + 300 * minute)))
        sendAll("0", "2", "1", "1", "x", "1", "x", "1", "voltar", "voltar", "1", "1", "confirmar", "1", "oi", "0")
        // Pedido de atendente: o robô avisa e sai de cena.
        sendAll("0", "3")
        assertTrue("o roteiro precisa passar por revisão, conclusão, datas e horários: $steps",
            steps.containsAll(listOf(Step.SERVICE, Step.PROFESSIONAL, Step.DATE, Step.TIME, Step.REVIEW, Step.COMPLETE)))
        assertTrue("a varredura precisa ter lido muitas respostas (${seen.size})", seen.size > 40)
        assertNoTypedWord(seen, "jornadas principais")
    }

    @Test fun `sweep of empty and stale states never asks to type a word`() = runBlocking {
        // Sem agendamentos.
        sendAll("0", "2", "x", "0")
        // Sem serviço, sem profissional, sem dia livre.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = false))
        sendAll("0", "1", "x", "0")
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        sendAll("0", "1", "1", "x", "0")
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 540 + 30))
        sendAll("0", "1", "1", "1", "x", "0")
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
        // Fuso inválido.
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        sendAll("0", "2", "0")
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        // Agendamento que mudou depois da lista.
        assertTrue(BookingStore(db).reserve(booking("mine")))
        sendAll("0", "2", "1")
        db.dao().updateAppointment(db.dao().appointment("mine")!!.copy(status = "CANCELLED"))
        sendAll("2", "0")
        // Remarcar com o profissional desativado depois da lista.
        assertTrue(BookingStore(db).reserve(booking("again", start = now + 120 * minute)))
        sendAll("0", "2", "1")
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        sendAll("1", "0")
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Mais de 20 agendamentos.
        for (i in 0 until 21) db.dao().insertAppointment(booking("many$i", start = now + (400 + i * 40L) * minute))
        sendAll("0", "2", "0")
        assertNoTypedWord(seen, "estados vazios e desatualizados")
        assertTrue("aviso dos 20 primeiros não apareceu", seen.any { it.contains("Exibindo os primeiros 20") })
    }

    @Test fun `limit of two bookings and a pending name never ask to type a word`() = runBlocking {
        db.dao().saveClient(ClientEntity("wa", "Ana", "", source = "whatsapp"))
        assertTrue(BookingStore(db).reserve(booking("a1", "wa", now + 60 * minute)))
        assertTrue(BookingStore(db).reserve(booking("a2", "wa", now + 120 * minute)))
        send("oi", client = "wa", chat = "wa-chat")
        val refusal = send("1", client = "wa", chat = "wa-chat")
        assertEquals(Step.SERVICE, refusal.session.step)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        val refusalReply = requireNotNull(refusal.reply)
        assertTrue(refusalReply, refusalReply.contains("2 horários marcados"))
        assertTrue(refusalReply, refusalReply.contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertTrue(refusalReply, refusalReply.contains("3️⃣ *Falar com atendente*"))
        assertTrue(refusalReply, refusalReply.contains(zero))
        assertFalse(refusalReply, refusalReply.contains("1️⃣ *Agendar horário*"))

        val appts = send("2", client = "wa", chat = "wa-chat")
        assertEquals("APPOINTMENTS", db.menus().get("wa-chat")?.kind)
        assertTrue(appts.reply!!.contains("1️⃣ Corte com João"))
        val main = send("0", client = "wa", chat = "wa-chat")
        assertEquals(Step.SERVICE, main.session.step)
        assertTrue(main.reply!!.contains("1️⃣ *Agendar horário*"))
        send("1", client = "wa", chat = "wa-chat")
        assertEquals(Step.HUMAN, send("3", client = "wa", chat = "wa-chat").session.step)

        db.dao().saveClient(ClientEntity("new", "Contato", "", source = "whatsapp", nameConfirmed = false))
        sendAll("oi", "123", "Carlos", "0", client = "new", chat = "new-chat")
        assertNoTypedWord(seen, "limite e nome")
        assertTrue("recusa do limite não apareceu", seen.any { it.contains("2 horários marcados") })
    }

    @Test fun `list of more than 20 bookings tells the way to the attendant that really works inside the list`() = runBlocking {
        for (i in 0 until 21) db.dao().insertAppointment(booking("many$i", start = now + (400 + i * 40L) * minute))
        send("0")
        val list = send("2")
        val reply = list.reply!!
        assertTrue(reply, reply.contains("Exibindo os primeiros 20"))
        assertFalse("dentro da lista o 3 abre o 3º agendamento, não o atendente:\n$reply", reply.contains("escolha *3* no menu principal"))
        assertTrue(reply, reply.contains("*0*") && reply.contains("*3*"))

        // O que a mensagem antiga mandava fazer não levava ao atendente...
        val inside = send("3")
        assertNotEquals(Step.HUMAN, inside.session.step)
        // ...e o que a nova manda fazer leva.
        send("0")
        assertEquals(Step.HUMAN, send("3").session.step)
    }

    // --- Texto de fábrica e motor puro ---------------------------------------------------------------------------

    @Test fun `numbers-only copy has no typed word in any style and the hybrid wording stays as it was`() {
        for (key in MessageTemplates.definitions.map { it.key }.filter { it.endsWith("_menus") }) {
            for (preset in ConversationStyles.presetIds) {
                for (named in listOf(false, true)) {
                    val body = ConversationStyles.body(key, preset, true, false, false, withClientName = named)
                    assertFalse("$key/$preset: $body", typedWordInstruction.containsMatchIn(body))
                }
            }
        }
        // O modo híbrido continua exatamente como era.
        assertEquals("Para marcar outro horário, responda *menu*.", MessageTemplates.defaultBody("cancelled_details"))
        assertTrue(MessageTemplates.defaultBody("confirmed_details").endsWith("Se precisar mudar, responda *menu* e escolha *2* para remarcar ou cancelar."))
        assertEquals("Digite *atendente* para pedir ajuda.", MenuCopy.helpHint(false))
        assertEquals("Para falar com um atendente, escolha *3* no menu principal.", MenuCopy.helpHint(true))
        val hybrid = ConversationEngine().handle(Session(step = Step.COMPLETE), "oi")
        assertEquals("complete", hybrid.messageKey)
        assertEquals("Esta ação já foi concluída. Responda *menu* para começar novamente ou *agendamentos* para consultar.", hybrid.reply)
        assertEquals("Não entendi. Tente novamente, digite *voltar* ou *atendente*.", ConversationEngine().invalid(Session()).reply)
    }

    @Test fun `the engine in numbers-only mode never hands out a typed word`() {
        val engine = ConversationEngine(menusOnly = true)
        val complete = engine.handle(Session(step = Step.COMPLETE), "oi")
        assertEquals("complete_menus", complete.messageKey)
        assertEquals("Esta ação já foi concluída.\n$zero", complete.reply)
        assertEquals(Step.COMPLETE, complete.session.step)
        val invalid = engine.invalid(Session(step = Step.TIME))
        assertEquals("Não entendi. Responda com o *número* da opção.\n$zero", invalid.reply)
        val blank = engine.handle(Session(step = Step.REVIEW), "   ")
        assertFalse(blank.reply, typedWordInstruction.containsMatchIn(blank.reply))
        val reschedule = Session(step = Step.TIME, mode = ConversationMode.RESCHEDULE, date = "2026-09-17", time = "09:00", targetAppointmentId = "x")
        val back = engine.handle(reschedule, "voltar")
        assertEquals(Step.DATE, back.session.step)
        assertEquals("Escolha a nova data pelo *número*.\n$zero", back.reply)
        for (step in Step.values()) {
            for (input in listOf("voltar", "menu", "oi", "x")) {
                val reply = engine.handle(Session(step = step, mode = ConversationMode.RESCHEDULE), input).reply
                // As etapas de agendamento do motor puro só são alcançadas por trás do coordenador, que troca o texto pelo menu numerado.
                if (step in setOf(Step.COMPLETE, Step.START, Step.ASK_NAME)) assertFalse("$step/$input: $reply", typedWordInstruction.containsMatchIn(reply))
            }
        }
    }

    @Test fun `the example conversation shown to the owner matches what the robot sends`() {
        for (preset in ConversationStyles.presetIds) {
            val replies = com.barberflow.app.mensagens.exemploConversa(preset)
                .filter { it.autor == com.barberflow.app.mensagens.AutorBalao.ROBO }.map { it.texto }
            assertNoTypedWord(replies, "exemplo $preset")
            assertTrue("$preset: ${replies.last()}", replies.last().endsWith(zero))
        }
    }
}
