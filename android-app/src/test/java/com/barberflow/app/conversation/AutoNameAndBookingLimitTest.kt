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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AutoNameAndBookingLimitTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var seq = 0
    private suspend fun send(chat: String, clientId: String, text: String, at: Long = now) =
        PersistentConversationCoordinator(db).process("auto-${seq++}", chat, clientId, text, at)

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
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

        // 3º horário futuro é recusado.
        val third = bookNext()
        assertEquals(Step.START, third.session.step)
        assertEquals(
            "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.",
            third.reply,
        )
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
        suspend fun bookNext() = listOf("menu", "1", "1", "1", "1", "1", "1").map { send("manual-chat", "manual-client", it) }.last()

        assertEquals(Step.COMPLETE, bookNext().session.step)
        assertEquals(Step.COMPLETE, bookNext().session.step)
        assertEquals(Step.COMPLETE, bookNext().session.step)
        assertEquals(3, db.dao().upcoming("manual-client", now).size)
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
}
