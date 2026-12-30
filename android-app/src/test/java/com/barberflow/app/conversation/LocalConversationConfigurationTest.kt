package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class LocalConversationConfigurationTest {
    private lateinit var db: AppDatabase
    private lateinit var settings: LocalConversationSettings
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private fun coordinator(real: Boolean = false) = PersistentConversationCoordinator(db, operational = real)
    private suspend fun send(id: String, text: String = "oi", chat: String = "chat", at: Long = now, real: Boolean = false) =
        coordinator(real).process(id, chat, "client", text, at)
    private suspend fun review(chat: String = "chat", real: Boolean = false) {
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { i, text -> send("$chat-$i", text, chat, real = real) }
    }
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        settings = LocalConversationSettings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Cliente", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }
    @After fun teardown() { db.close() }

    @Test fun `legacy greeting and invalid texts remain persisted but robot uses style copy`() = runBlocking {
        settings.save(30, "Bem-vindo à nossa barbearia!", "Confira sua resposta.")
        val first = send("first")
        assertFalse(first.reply!!.contains("Bem-vindo à nossa barbearia!"))
        assertTrue(first.reply.contains("*Olá, Cliente!* Que bom ter você por aqui. ✨"))
        assertTrue(first.reply.contains("1️⃣ *Agendar"))
        assertFalse(first.reply.contains("cut"))
        send("services", "1")
        val invalid = send("invalid", "quero")
        assertFalse(invalid.reply!!.contains("Confira sua resposta."))
        assertTrue(invalid.reply.contains(MessageTemplates.defaultBody("invalid")))
        assertTrue(invalid.reply.contains("Escolha um serviço pelo *número* ou escreva o nome:"))
        settings.save(30, "Nova saudação", "Resposta incorreta")
        assertFalse(send("restart", "menu").reply!!.contains("Nova saudação"))
        assertTrue(send("other", chat = "other").reply!!.contains("*Olá, Cliente!* Que bom ter você por aqui. ✨"))
        assertEquals("Nova saudação", db.dao().conversationPreferences()!!.greeting)
    }

    @Test fun `configured timeout expires persisted selection without creating a reservation`() = runBlocking {
        settings.save(1, "Olá!", "Não entendi.")
        review()
        assertEquals(Step.REVIEW, db.dao().conversation("chat")!!.let { Step.valueOf(it.step) })
        val result = send("expired-confirm", "1", at = now + 60001)
        assertEquals(Step.SERVICE, result.session.step)
        assertNull(result.bookingId)
        assertTrue(result.reply!!.contains("Vamos começar novamente"))
    }

    @Test fun `invalid settings are rejected without replacing prior values`() = runBlocking {
        settings.save(120, "Oi", "Entrada inválida")
        for (timeout in listOf(0, 121)) {
            try { settings.save(timeout, "Oi", "Erro"); fail("Expected timeout validation") }
            catch (_: IllegalArgumentException) { }
        }
        for (text in listOf(" ", "x".repeat(241))) {
            try { settings.save(30, text, "Erro"); fail("Expected greeting validation") }
            catch (_: IllegalArgumentException) { }
            try { settings.save(30, "Oi", text); fail("Expected invalid-input validation") }
            catch (_: IllegalArgumentException) { }
        }
        assertEquals(120, db.dao().conversationPreferences()!!.timeoutMinutes)
        settings.resetDefaults()
        assertEquals(ConversationPreferencesEntity(), db.dao().conversationPreferences())
    }

    @Test fun `metrics require consent and never count deduplication or global pause`() = runBlocking {
        send("off")
        assertNull(db.dao().conversationMetrics("simulator"))
        settings.setMetricsConsent(true)
        send("start", chat = "counted")
        send("start", chat = "counted")
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        send("paused", chat = "paused")
        assertEquals(ConversationMetricsEntity("simulator", started = 1), db.dao().conversationMetrics("simulator"))
    }

    @Test fun `booking success failure and human handoff counted once and separated by source`() = runBlocking {
        settings.setMetricsConsent(true)
        review(real = true)
        review("conflict", real = true)
        send("confirm", "1", real = true)
        send("confirm", "1", real = true)
        send("conflict-confirm", "1", "conflict", real = true)
        send("conflict-confirm", "1", "conflict", real = true)
        send("human", "atendente", "handoff", real = true)
        send("human", "atendente", "handoff", real = true)
        send("sim-start", chat = "sim")
        assertEquals(ConversationMetricsEntity("operational", started = 2, completed = 1, failed = 1, human = 1), db.dao().conversationMetrics("operational"))
        assertEquals(ConversationMetricsEntity("simulator", started = 1), db.dao().conversationMetrics("simulator"))
    }

    @Test fun `outbox failure rolls back counters together with booking and inbound claim`() = runBlocking {
        settings.setMetricsConsent(true)
        review()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_metric_reply BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT,'test rollback'); END")
        try { send("confirm", "1"); fail("Expected rollback") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals(ConversationMetricsEntity("simulator", started = 1), db.dao().conversationMetrics("simulator"))
        assertNull(db.dao().outboxMessage("reply:confirm"))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_metric_reply")
        send("confirm", "1")
        assertEquals(ConversationMetricsEntity("simulator", started = 1, completed = 1), db.dao().conversationMetrics("simulator"))
    }

    @Test fun `revoking consent deletes both sources and reenable starts at zero`() = runBlocking {
        settings.setMetricsConsent(true)
        send("sim")
        send("real", chat = "real", real = true)
        settings.setMetricsConsent(false)
        assertFalse(db.dao().conversationPreferences()!!.metricsConsent)
        assertNull(db.dao().conversationMetrics("simulator"))
        assertNull(db.dao().conversationMetrics("operational"))
        settings.setMetricsConsent(true)
        assertNull(db.dao().conversationMetrics("simulator"))
        send("new", chat = "new")
        assertEquals(1L, db.dao().conversationMetrics("simulator")!!.started)
    }

    @Test fun `restore accepts version seven restores timeout but never metrics consent or configured messages`() = runBlocking {
        settings.save(5, "Saudação privada", "Entrada privada")
        settings.setMetricsConsent(true)
        send("count")
        val exported = JSONObject(LocalDataTransfer(db).exportJson()).put("databaseVersion", 7)
        val prefRow = exported.getJSONObject("tables").getJSONArray("conversation_preferences").getJSONObject(0)
        listOf("menusOnly", "stylePresetId", "styleEmojis", "styleFormal", "styleConcise", "frameStyle", "frameTitle", "paymentMode", "pixKey")
            .forEach { prefRow.remove(it) }
        val backup = exported.toString()
        assertEquals(7, JSONObject(backup).getInt("databaseVersion"))
        LocalDataTransfer(db).restoreJson(backup)
        assertEquals(
            // Timeout comes back; consent and the private legacy texts are never imported.
            ConversationPreferencesEntity(timeoutMinutes = 5),
            db.dao().conversationPreferences(),
        )
        assertNull(db.dao().conversationMetrics("simulator"))
        assertNull(db.dao().conversationMetrics("operational"))
        assertNotNull(db.dao().client("client"))
    }

    @Test fun `new whatsapp client increments started metric when confirming name before completing booking`() = runBlocking {
        settings.setMetricsConsent(true)
        db.dao().saveClient(ClientEntity("wa-new", "Contato", "", source = "whatsapp", nameConfirmed = false))
        val op = coordinator(real = true)

        val ask = op.process("wa-1", "wa-chat", "wa-new", "Oi", now)
        assertEquals(Step.ASK_NAME, ask.session.step)
        assertNull(db.dao().conversationMetrics("operational"))

        val invalidName = op.process("wa-2", "wa-chat", "wa-new", "12345", now)
        assertEquals(Step.ASK_NAME, invalidName.session.step)
        assertNull(db.dao().conversationMetrics("operational"))

        val named = op.process("wa-3", "wa-chat", "wa-new", "Carlos", now)
        assertEquals(Step.SERVICE, named.session.step)
        assertEquals(ConversationMetricsEntity("operational", started = 1), db.dao().conversationMetrics("operational"))

        assertTrue(op.process("wa-3", "wa-chat", "wa-new", "Carlos", now).duplicate)
        assertEquals(ConversationMetricsEntity("operational", started = 1), db.dao().conversationMetrics("operational"))

        val completed = listOf("1", "1", "1", "1", "1", "1").mapIndexed { index, input ->
            op.process("wa-book-$index", "wa-chat", "wa-new", input, now)
        }.last()
        assertEquals(Step.COMPLETE, completed.session.step)
        assertEquals(
            ConversationMetricsEntity("operational", started = 1, completed = 1),
            db.dao().conversationMetrics("operational"),
        )
    }
}
