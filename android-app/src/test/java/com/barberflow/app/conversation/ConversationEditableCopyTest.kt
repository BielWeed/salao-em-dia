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
 * Previously saved edits in `message_templates` remain in the database (no destructive migration),
 * but the robot always ignores them and sends the factory / chosen ready-made style copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationEditableCopyTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private suspend fun send(text: String) = PersistentConversationCoordinator(db).process("edit-${event++}", "chat", "client", text, now)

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
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = false))
    }

    @After fun cleanup() { db.close() }

    @Test fun `saved greeting and menu question edits are ignored while stored rows stay intact`() = runBlocking {
        db.templates().save(MessageTemplateEntity("greeting", "Oi editado do dono!"))
        db.templates().save(MessageTemplateEntity("menu_question", "Oi! O que vamos fazer?"))
        val reply = send("oi").reply!!
        assertFalse(reply.contains("Oi editado do dono!"))
        assertFalse(reply.contains("Oi! O que vamos fazer?"))
        assertTrue(reply.contains("*Olá, Maria!* Que bom ter você por aqui. ✨"))
        assertTrue(reply.contains("Como podemos ajudar?"))
        assertTrue(reply.contains("1️⃣ *Agendar horário*"))
        assertTrue(reply.contains("Responda com o *número* da opção."))
        assertEquals("Oi editado do dono!", db.templates().get("greeting")?.body)
    }

    @Test fun `saved service question edit is ignored while numbered list and zero footer stay`() = runBlocking {
        db.templates().save(MessageTemplateEntity("service_question", "Qual corte vai querer hoje?"))
        send("oi")
        val reply = send("1").reply!!
        assertFalse(reply.contains("Qual corte vai querer hoje?"))
        assertTrue(reply.contains("Qual serviço você deseja?"))
        assertTrue(reply.contains("1️⃣ Corte"))
        assertTrue(reply.contains("0️⃣ Menu principal"))
    }

    @Test fun `date instruction ignores saved edits and always uses numbers-only copy`() = runBlocking {
        db.templates().save(MessageTemplateEntity("date_instruction_menus", "Escolha o dia aí:"))
        db.templates().save(MessageTemplateEntity("date_instruction_hybrid", "Digite a data:"))
        send("oi"); send("1"); send("1")
        val reply = send("1").reply!!
        assertFalse(reply.contains("Escolha o dia aí:"))
        assertFalse(reply.contains("Digite a data:"))
        assertTrue(reply.contains("Responda com o *número* do dia."))
        assertTrue(reply.contains("0️⃣ Menu principal"))
    }

    @Test fun `confirmed and cancelled summaries ignore saved edits and use factory wording`() = runBlocking {
        db.templates().save(MessageTemplateEntity("confirmed_details", "{{service}} marcado com {{professional}}!"))
        db.templates().save(MessageTemplateEntity("cancelled_details", "Foi um prazer, {{client}}!"))
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
        val confirmed = send("1").reply!!
        assertTrue(confirmed.contains("✅ *Horário confirmado*"))
        assertTrue(confirmed.contains("📅 *Dia:* quarta, 16/09/2026"))
        assertFalse(confirmed.contains("Corte marcado com João!"))

        send("menu"); send("2"); send("1"); send("2")
        val cancelled = send("1").reply!!
        assertFalse(cancelled.contains("Foi um prazer, Maria!"))
        assertTrue(cancelled.endsWith("Para marcar outro horário, volte ao menu principal.\n0️⃣ Menu principal"))
        assertTrue(cancelled.contains("*Corte* com *João*, quarta, 16/09/2026 às 09:30."))
    }

    @Test fun `review and action ctas and occupied warnings ignore saved edits`() = runBlocking {
        db.templates().save(MessageTemplateEntity("review_cta_menus", "1 — Fechar\n2 — Mudar\n0 — Menu principal"))
        db.templates().save(MessageTemplateEntity("occupied_time_warning", "Alguém acabou de pegar esse horário!"))
        db.templates().save(MessageTemplateEntity("occupied_time_confirm", "Alguém foi mais rápido!"))
        db.templates().save(MessageTemplateEntity("action_cta_menus", "Escolha {{service}}:"))

        listOf("oi", "1", "1", "1", "1").forEach { send(it) }
        val taken = Instant.parse("2026-09-16T12:30:00Z").toEpochMilli()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("bk", "client", "barber", "cut", taken, taken + 30 * 60_000L, "CONFIRMED")))

        val occupiedMenu = send("1").reply!!
        assertFalse(occupiedMenu.contains("Alguém acabou de pegar esse horário!"))
        assertTrue(occupiedMenu.contains("Esse horário acabou de ser ocupado. Escolha outro:"))

        val review = send("1").reply!!
        assertFalse(review.contains("1 — Fechar"))
        assertTrue(review.contains("1️⃣ *Confirmar*"))
        assertTrue(review.contains("0️⃣ Menu principal"))

        val takenSecond = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("bk2", "client", "barber", "cut", takenSecond, takenSecond + 30 * 60_000L, "CONFIRMED")))
        val occupiedConfirm = send("1").reply!!
        assertFalse(occupiedConfirm.contains("Alguém foi mais rápido!"))
        assertTrue(occupiedConfirm.contains("Esse horário acabou de ser ocupado."))

        send("menu"); send("2")
        val actionReply = send("1").reply!!
        assertTrue(actionReply.contains("Responda com o *número*.\n3️⃣ Voltar\n0️⃣ Menu principal"))
        assertFalse(actionReply.contains("{{"))
    }
}
