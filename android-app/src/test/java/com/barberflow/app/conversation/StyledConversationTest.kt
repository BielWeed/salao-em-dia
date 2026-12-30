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
class StyledConversationTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private suspend fun send(text: String) = PersistentConversationCoordinator(db).process("styled-${event++}", "chat", "client", text, now)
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
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = "FORMAL"))
    }
    @After fun cleanup() { db.close() }

    @Test fun `formal style reaches the real reply`() = runBlocking {
        val reply = send("oi").reply!!
        assertTrue(reply.startsWith("*Olá, Maria.* Que bom ter você no nosso salão"))
        assertFalse(reply.contains("Que bom ter você por aqui"))
        assertTrue(reply.contains("1️⃣ *Agendar horário*"))
        assertFalse(reply.any { it in '\uE000'..'\uF8FF' })
    }
    @Test fun `style beats any previously saved template edit and keeps stored row untouched`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", "Bem-vinda, {{client}}!"))
        val reply = send("oi").reply!!
        assertTrue(reply.contains("Que bom ter você no nosso salão"))
        assertFalse(reply.contains("Bem-vinda, Maria!"))
        assertTrue(reply.contains("1️⃣ *Agendar horário*"))
        assertEquals("Bem-vinda, {{client}}!", db.templates().get("greeting")?.body)
    }
    @Test fun `legacy personalizado preset behaves as padrao in coordinator replies`() = runBlocking {
        db.dao().saveConversationPreferences(
            ConversationPreferencesEntity(
                stylePresetId = ConversationStyles.PERSONALIZADO,
                styleEmojis = false,
                styleFormal = true,
                styleConcise = true,
            ),
        )
        val reply = send("oi").reply!!
        assertTrue(reply.startsWith("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertFalse(reply.contains("Que bom ter você no nosso salão"))
    }
    @Test fun `saved row equal to factory body is a restore and still receives the style`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", MessageTemplates.defaultBody("greeting")))
        val reply = send("oi").reply!!
        assertTrue(reply.contains("Que bom ter você no nosso salão"))
    }
    @Test fun `factory defaults keep replies exactly as before presets`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity())
        val reply = send("oi").reply!!
        assertTrue(reply.startsWith("*Olá, Maria!* Que bom ter você por aqui. ✨"))
    }
    @Test fun `style intros never duplicate the fixed question the coordinator appends`() = runBlocking {
        val walk = mapOf(
            "greeting" to emptyList(),
            "choose_service" to listOf("1"),
            "choose_professional" to listOf("1", "1"),
            "choose_time" to listOf("1", "1", "1", "1"),
            "review" to listOf("1", "1", "1", "1", "1"))
        var conversation = 0
        ConversationStyles.presetIds.forEach { preset ->
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(stylePresetId = preset))
            for ((key, steps) in walk) {
                val chat = "anti-dup-$preset-$key"
                var n = 0
                suspend fun send(text: String) = PersistentConversationCoordinator(db).process("ad-$preset-$key-${n++}", chat, "client", text, now)
                var reply = send("oi").reply!!
                steps.forEach { step -> reply = send(step).reply!! }
                val rawIntro = ConversationStyles.body(key, preset, true, false, false, withClientName = true)
                val intro = MessageTemplates.render(key, null, mapOf("name" to "Maria", "client" to "Maria"), styleBody = rawIntro)
                assertEquals("preset=$preset key=$key reply=$reply", 1, Regex(Regex.escape(intro)).findAll(reply).count())
                if (key == "greeting") assertEquals(1, Regex(Regex.escape("Como podemos ajudar?")).findAll(reply).count())
                if (key == "choose_service") assertEquals(1, Regex(Regex.escape("Qual serviço você deseja?")).findAll(reply).count())
                if (key == "choose_professional") assertEquals(1, Regex(Regex.escape("Com quem você quer agendar?")).findAll(reply).count())
            }
        }
    }
    @Test fun `global pause still blocks styled replies`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        assertNull(send("oi").reply)
    }
}
