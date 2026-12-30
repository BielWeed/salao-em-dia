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
class TemplateConversationTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private suspend fun send(text: String) = PersistentConversationCoordinator(db).process("custom-${event++}", "chat", "client", text, now)

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }

    @After fun cleanup() { db.close() }

    private suspend fun review() {
        // 1=Agendar, 1=Corte, 1=João, 1=Hoje 16/09, 2=10:00
        listOf("oi", "1", "1", "1", "1", "2").forEach { send(it) }
    }

    @Test fun `saved custom greeting is ignored in favor of style copy while keeping menu and stored row`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", "Bem-vinda, {{client}}! ✂️"))
        val reply = send("oi").reply!!
        assertFalse(reply.contains("Bem-vinda, Maria!"))
        assertTrue(reply.contains("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertTrue(reply.contains("1️⃣ *Agendar"))
        assertFalse(reply.contains("{{"))
        assertEquals("Bem-vinda, {{client}}! ✂️", db.templates().get("greeting")?.body)
    }

    @Test fun `legacy greeting preference is ignored in favor of style copy`() = runBlocking {
        LocalConversationSettings(db).save(30, "Olá {amigo} {{client}}!", "Confira {resposta}")
        val reply = send("oi").reply!!
        assertFalse(reply.contains("Olá {amigo}"))
        assertTrue(reply.contains("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertTrue(reply.contains("1️⃣ *Agendar"))
    }

    @Test fun `review remains explicit by numbers and confirmation uses style copy instead of saved edits`() = runBlocking {
        db.templates().save(MessageTemplateEntity("review", "Confira com carinho, {{client}}."))
        db.templates().save(MessageTemplateEntity("confirmed", "Te esperamos, {{client}}, no dia {{date}} às {{time}}!"))
        review()
        val reviewBody = db.dao().outboxMessages().last().body
        assertFalse(reviewBody.contains("Confira com carinho"))
        assertTrue(reviewBody.contains(MessageTemplates.defaultBody("review")))
        assertTrue(reviewBody.contains("1️⃣ *Confirmar*"))
        assertTrue(reviewBody.contains("Corte"))
        val result = send("1")
        assertEquals(Step.COMPLETE, result.session.step)
        assertFalse(result.reply!!.contains("Te esperamos, Maria"))
        assertTrue(result.reply.contains(MessageTemplates.defaultBody("confirmed")))
        assertTrue(result.reply.contains("Corte"))
        assertTrue(result.reply.contains("João"))
        assertEquals(result.reply, db.dao().outboxMessage(result.outboxId!!)!!.body)
    }

    @Test fun `invalid persisted template never leaks markers or loses instructions`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", "Oi {{unsupported}}"))
        val reply = send("oi").reply!!
        assertFalse(reply.contains("{{"))
        assertTrue(reply.contains("1️⃣ *Agendar"))
    }

    @Test fun `robot never sends while globally paused or after handoff`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", "Olá, {{client}}"))
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        assertNull(send("oi").reply)
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        send("menu")
        assertNull(send("3").reply)
        assertNull(send("menu").reply)
    }
}
