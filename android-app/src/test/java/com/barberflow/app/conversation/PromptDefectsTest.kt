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
 * Defeitos observados pelo dono em 16/09/2026 e registrados no PROXIMO-PASSO.md (pendencia 4):
 * a mensagem de selecao de servico chegava duplicada e a orientacao numerica aparecia sem
 * opcoes quando o catalogo estava vazio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PromptDefectsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "prompt-defects.db").build()
    private suspend fun send(text: String, at: Long = now) = PersistentConversationCoordinator(db).process("d${event++}", "chat", "client", text, at)
    @Before fun setup() = runBlocking {
        context.deleteDatabase("prompt-defects.db")
        db = open()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("service-private", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber-private", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber-private", "service-private"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "service-private"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber-private", 3, 540, 1080))
    }
    @After fun cleanup() { db.close(); context.deleteDatabase("prompt-defects.db") }

    @Test fun `servico e perguntado uma unica vez na mensagem formatada`() = runBlocking {
        send("oi")
        val menu = send("1")
        val reply = menu.reply.orEmpty()
        assertTrue(reply.contains("Qual serviço"))
        assertTrue("a pergunta do servico so pode aparecer uma vez:\n$reply", Regex("Qual serviço").findAll(reply).count() == 1)
    }

    @Test fun `profissional e perguntado uma unica vez na mensagem formatada`() = runBlocking {
        send("oi"); send("1")
        val menu = send("1")
        val reply = menu.reply.orEmpty()
        assertTrue(reply.contains("Com quem"))
        assertTrue("a pergunta do profissional so pode aparecer uma vez:\n$reply", Regex("Com quem").findAll(reply).count() == 1)
    }

    @Test fun `catalogo de servicos vazio nao pede resposta numerica`() = runBlocking {
        db.dao().saveService(ServiceEntity("service-private", "Corte", 30, 1990).copy(active = false))
        send("oi")
        val menu = send("1")
        val reply = menu.reply.orEmpty()
        assertTrue(reply.contains("enhum serviço disponível"))
        assertTrue("deve oferecer o atendente:\n$reply", reply.contains("atendente"))
        assertFalse("nao pode pedir numero sem opcoes:\n$reply", reply.contains("Responda com o número"))
    }

    @Test fun `catalogo de profissionais vazio nao pede resposta numerica`() = runBlocking {
        send("oi"); send("1"); send("1")
        db.dao().saveProfessional(ProfessionalEntity("barber-private", "João").copy(active = false))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        val reply = send("qualquer").reply.orEmpty()
        assertTrue(reply.contains("enhum profissional disponível"))
        assertTrue("deve oferecer o atendente:\n$reply", reply.contains("atendente"))
        assertFalse("nao pode pedir numero sem opcoes:\n$reply", reply.contains("Responda com o número"))
    }
}
