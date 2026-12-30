package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.conversation.MenuCopy
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.friendlyRobotDiagnostic
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TextosPtBr05101Test {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var seq = 0

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 4000))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 18 * 60))
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun send(chat: String, text: String) =
        PersistentConversationCoordinator(db, operational = true).process(
            eventId = "txt-${seq++}",
            conversationId = chat,
            clientId = "client",
            text = text,
            now = now,
        )

    @Test(timeout = 30_000)
    fun `friendlyRobotDiagnostic translates technical service diagnostics to plain PT-BR with guidance`() {
        val pausedQueueExpected =
            "O robô parou por uma falha interna ao ler as mensagens. Confira as conversas no WhatsApp e ligue o robô de novo."
        assertEquals(
            pausedQueueExpected,
            friendlyRobotDiagnostic("Pausado: fila operacional indisponível."),
        )
        assertEquals(
            pausedQueueExpected,
            friendlyRobotDiagnostic("  Pausado: fila de eventos indisponível ou cheia.  "),
        )
        assertEquals(
            "Muitas mensagens ao mesmo tempo; o robô vai avaliar as novas em instantes.",
            friendlyRobotDiagnostic("Fila operacional momentaneamente cheia; novas mensagens serão reavaliadas."),
        )
        assertEquals(
            "O Android não entregou as notificações agora. Confira se o acesso às notificações continua ligado.",
            friendlyRobotDiagnostic("Notificações do Android indisponíveis no momento."),
        )
        assertEquals(
            "Chegou uma notificação fora do padrão do WhatsApp e o robô ignorou por segurança.",
            friendlyRobotDiagnostic("Notificação inválida; conteúdo ignorado."),
        )
    }

    @Test(timeout = 30_000)
    fun `ClientesTextos error notices include next-step guidance and waiting help uses standard PT-BR`() {
        assertEquals("Não foi possível devolver ao robô. Tente de novo.", ClientesTextos.DEVOLVER_FALHOU)
        assertEquals("Conversa não encontrada. Feche e confira a lista.", ClientesTextos.CONVERSA_NAO_ENCONTRADA)
        assertEquals("Não foi possível trocar o cliente. Tente de novo.", ClientesTextos.TROCAR_FALHOU)
        assertEquals("Não foi possível separar do cliente. Tente de novo.", ClientesTextos.SEPARAR_FALHOU)
        assertEquals(
            "Pediram para falar com uma pessoa. O robô não responde a essas pessoas até você devolver.",
            ClientesTextos.ESPERANDO_AJUDA,
        )
        assertEquals(ClientesTextos.ESPERANDO_AJUDA, ClientesTextos.esperandoAjuda(respondidos = 0, total = 2))
        assertFalse(ClientesTextos.ESPERANDO_AJUDA.contains("responde eles"))
    }

    @Test(timeout = 30_000)
    fun `invalid timezone replies to client without exposing technical timezone wording across all flows`() = runBlocking {
        val expected = "Não consegui consultar os horários agora. ${MenuCopy.helpHint(true)}${MenuCopy.menusFooter(true)}"

        // 1) appointmentsMenu
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        val apptReply = requireNotNull(send("chat-tz-appt", "agendamentos").reply)
        assertEquals(expected, apptReply)
        assertFalse(apptReply.contains("fuso horário", ignoreCase = true))

        // 2) dateMenu
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        assertEquals(Step.PROFESSIONAL, listOf("oi", "1", "1").map { send("chat-tz-date-menu", it) }.last().session.step)
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        val dateMenuReply = requireNotNull(send("chat-tz-date-menu", "1").reply)
        assertEquals(expected, dateMenuReply)
        assertFalse(dateMenuReply.contains("fuso horário", ignoreCase = true))

        // 3) Step.DATE
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        assertEquals(Step.DATE, listOf("oi", "1", "1", "1").map { send("chat-tz-step-date", it) }.last().session.step)
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        val stepDateReply = requireNotNull(send("chat-tz-step-date", "1").reply)
        assertEquals(expected, stepDateReply)
        assertFalse(stepDateReply.contains("fuso horário", ignoreCase = true))

        // 4) timeMenu (via voltar a partir de Step.REVIEW)
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        assertEquals(Step.REVIEW, listOf("oi", "1", "1", "1", "1", "1").map { send("chat-tz-time-menu", it) }.last().session.step)
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
        val timeMenuReply = requireNotNull(send("chat-tz-time-menu", "voltar").reply)
        assertEquals(expected, timeMenuReply)
        assertFalse(timeMenuReply.contains("fuso horário", ignoreCase = true))
    }

    @Test(timeout = 30_000)
    fun `paused conversation diagnostic addresses the owner as voce instead of o dono`() = runBlocking {
        val chat = "wa:" + "b".repeat(64)
        val bindings = ConversationBindings(db)
        bindings.observe(chat, "Maria", now)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
        assertTrue(bindings.pause(chat, now = now))

        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                now = { now },
                settings = settings,
            )
            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Maria",
                events = listOf(OperationalEvent("paused-ptbr-1", "oi", now - 5L, own = false)),
            )
            assertNull(processor.process(batch))
            assertEquals(
                "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver",
                settings.lastDiagnostic,
            )
            assertFalse(settings.lastDiagnostic.contains("Conversa com o dono"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
