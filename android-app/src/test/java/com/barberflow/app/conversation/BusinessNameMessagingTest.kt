package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.LocalConversationSettings
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.businessNameOf
import com.barberflow.app.data.encodeBusinessName
import com.barberflow.app.data.normalizeBusinessName
import com.barberflow.app.mensagens.exemploConversa
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BusinessNameMessagingTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L

    private suspend fun withSeededDb(
        preferences: ConversationPreferencesEntity = ConversationPreferencesEntity(),
        block: suspend (AppDatabase) -> Unit,
    ) {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            db.dao().saveClient(ClientEntity("client", "Maria", ""))
            db.dao().saveClient(ClientEntity("new-client", "Contato", "", source = "whatsapp", nameConfirmed = false))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990L))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(preferences)
            block(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun `normalization removes whatsapp formatting collapses whitespace and line breaks trims and caps at 60`() = runBlocking {
        assertEquals("Zé Barber", normalizeBusinessName("*Zé*\nBarber  "))
        assertEquals("a".repeat(59), normalizeBusinessName("a".repeat(61)))
        assertEquals("Zé", normalizeBusinessName("\u2063\u2063Zé"))
        assertEquals("a".repeat(58), normalizeBusinessName("a".repeat(58) + "\uD83D\uDC88"))
        assertEquals("Barbearia do Zé", normalizeBusinessName("  _Barbearia_  ~do~\r\n\t`Zé`  "))
        assertEquals("Zé", normalizeBusinessName(" * Zé * "))
        assertEquals("a".repeat(59), normalizeBusinessName("a".repeat(59) + " b"))
        assertEquals("", normalizeBusinessName(""))
        assertEquals("", normalizeBusinessName("   \n\t  "))
        assertEquals("", normalizeBusinessName("* _ ~ `"))

        withSeededDb(
            ConversationPreferencesEntity(
                timeoutMinutes = 45,
                stylePresetId = ConversationStyles.FORMAL,
                styleEmojis = false,
                styleFormal = true,
                metricsConsent = true,
                paymentMode = "PIX",
                pixKey = "loja@exemplo.com",
            ),
        ) { db ->
            val settings = LocalConversationSettings(db)
            assertEquals("Zé Barber", settings.saveBusinessName("*Zé*\nBarber  "))
            val saved = requireNotNull(db.dao().conversationPreferences())
            assertEquals("Zé Barber", businessNameOf(saved.frameTitle))
            assertEquals(45, saved.timeoutMinutes)
            assertEquals(ConversationStyles.FORMAL, saved.stylePresetId)
            assertEquals(true, saved.metricsConsent)
            assertEquals("PIX", saved.paymentMode)
            assertEquals("loja@exemplo.com", saved.pixKey)

            assertEquals("a".repeat(59), settings.saveBusinessName("a".repeat(61)))
            assertEquals("a".repeat(59), businessNameOf(db.dao().conversationPreferences()!!.frameTitle))
            assertEquals(60, db.dao().conversationPreferences()!!.frameTitle.length)

            assertEquals("", settings.saveBusinessName("   "))
            assertEquals("", db.dao().conversationPreferences()?.frameTitle)
        }
    }

    @Test
    fun `greeting with business name in padrao and all presets starts with bold business name`() = runBlocking {
        withSeededDb(
            ConversationPreferencesEntity(
                stylePresetId = ConversationStyles.PADRAO,
                frameTitle = encodeBusinessName("Salão da Ana"),
            ),
        ) { db ->
            val coordinator = PersistentConversationCoordinator(db)

            val namedReply = requireNotNull(coordinator.process("ev-named", "chat-named", "client", "oi", now).reply)
            assertTrue(namedReply.startsWith("*Salão da Ana*\n"))
            assertEquals(
                "*Salão da Ana*\n*Olá, Maria!* Que bom ter você por aqui. ✨\n\nComo podemos ajudar?\n\n1️⃣ *Agendar horário*\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n\nResponda com o *número* da opção.",
                namedReply,
            )

            val unnamedReply = requireNotNull(coordinator.process("ev-unnamed", "chat-unnamed", "new-client", "oi", now).reply)
            assertTrue(unnamedReply.startsWith("*Salão da Ana*\n"))
            assertEquals(
                "*Salão da Ana*\n*Olá!* Que bom ter você por aqui. ✨\n\nAntes de começarmos, qual é o seu *nome*?",
                unnamedReply,
            )
        }

        for (preset in ConversationStyles.presetIds) {
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = preset,
                    frameTitle = encodeBusinessName("Salão da Ana"),
                ),
            ) { db ->
                val coordinator = PersistentConversationCoordinator(db)
                val named = requireNotNull(coordinator.process("n-$preset", "chat-n-$preset", "client", "oi", now).reply)
                val unnamed = requireNotNull(coordinator.process("u-$preset", "chat-u-$preset", "new-client", "oi", now).reply)
                assertTrue("preset=$preset named:\n$named", named.startsWith("*Salão da Ana*\n"))
                assertTrue("preset=$preset unnamed:\n$unnamed", unnamed.startsWith("*Salão da Ana*\n"))
            }
        }

        assertEquals("*Salão da Ana*\nBem-vindo à nossa casa!", prependBusinessName("Bem-vindo à nossa casa!", "Salão da Ana"))

        val preview = exemploConversa(ConversationStyles.PADRAO, nomeBarbearia = "Salão da Ana")
        assertTrue(preview[1].texto.startsWith("*Salão da Ana*\n"))
        preview.forEachIndexed { index, balao ->
            if (index != 1) {
                assertFalse("Apenas a saudação da prévia deve mostrar o nome (balão $index): ${balao.texto}", balao.texto.contains("Salão da Ana"))
            }
        }
    }

    @Test
    fun `greeting with empty business name is identical to today`() = runBlocking {
        withSeededDb(ConversationPreferencesEntity(frameTitle = "")) { db ->
            val coordinator = PersistentConversationCoordinator(db)

            val namedReply = requireNotNull(coordinator.process("empty-named", "chat-named", "client", "oi", now).reply)
            assertEquals(
                "*Olá, Maria!* Que bom ter você por aqui. ✨\n\nComo podemos ajudar?\n\n1️⃣ *Agendar horário*\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n\nResponda com o *número* da opção.",
                namedReply,
            )

            val unnamedReply = requireNotNull(coordinator.process("empty-unnamed", "chat-unnamed", "new-client", "oi", now).reply)
            assertEquals(
                "*Olá!* Que bom ter você por aqui. ✨\n\nAntes de começarmos, qual é o seu *nome*?",
                unnamedReply,
            )
        }
    }

    @Test
    fun `rest of conversation is unchanged when business name is set`() = runBlocking {
        suspend fun runConversation(businessName: String): Map<String, String> {
            val replies = linkedMapOf<String, String>()
            withSeededDb(ConversationPreferencesEntity(frameTitle = encodeBusinessName(businessName))) { db ->
                val coordinator = PersistentConversationCoordinator(db)
                var seq = 0
                suspend fun send(label: String, text: String, chat: String = "book", at: Long = now) {
                    val result = coordinator.process("step-${seq++}", chat, "client", text, at)
                    replies[label] = requireNotNull(result.reply) { "Sem resposta em $label" }
                }

                send("greeting", "oi")
                send("choose_service", "1")
                send("choose_professional", "1")
                send("choose_date", "1")
                send("choose_time", "1")
                send("review", "1")
                send("confirmed", "1")

                send("menu_again", "menu")
                send("appointments", "2")
                send("action", "1")
                send("cancel_review", "2")
                send("cancelled", "1")

                send("invalid_greeting", "oi", chat = "inv")
                send("invalid_choice", "xyz", chat = "inv")

                send("exp_greeting", "oi", chat = "exp", at = now)
                send("exp_services", "1", chat = "exp", at = now)
                send("expired", "1", chat = "exp", at = now + 31 * minute)
            }
            return replies
        }

        val baseline = runConversation("")
        val withName = runConversation("Salão da Ana")

        val greetingKeys = setOf("greeting", "menu_again", "invalid_greeting", "exp_greeting")
        assertEquals(baseline.keys, withName.keys)
        for ((step, baseReply) in baseline) {
            val namedReply = withName.getValue(step)
            if (step in greetingKeys) {
                assertEquals("Passo $step deve apenas prefixar o nome", "*Salão da Ana*\n$baseReply", namedReply)
            } else {
                assertEquals("Passo $step não pode mudar com nome configurado", baseReply, namedReply)
                assertFalse("Passo $step não pode citar o nome do salão:\n$namedReply", namedReply.contains("Salão da Ana"))
            }
        }
    }

    @Test
    fun `old frame title from before the name field never becomes the business name, also after backup restore`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveClient(ClientEntity("client", "Maria", "+5511999999999"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            // Título da moldura antiga gravado do jeito velho (sem a marca do nome).
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(frameTitle = "Promoção de dezembro"))
            assertEquals("", businessNameOf(db.dao().conversationPreferences()!!.frameTitle))

            val first = requireNotNull(PersistentConversationCoordinator(db).process("legacy-1", "chat-legacy", "client", "oi", now).reply)
            assertFalse(first.contains("Promoção de dezembro"))

            val transfer = LocalDataTransfer(db)
            val backup = transfer.exportJson()
            transfer.erase()
            transfer.restoreJson(backup)
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            assertEquals("", businessNameOf(requireNotNull(db.dao().conversationPreferences()).frameTitle))
            val afterRestore = requireNotNull(PersistentConversationCoordinator(db).process("legacy-2", "chat-legacy-2", "client", "oi", now).reply)
            assertFalse(afterRestore.contains("Promoção de dezembro"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `backup and restore preserves business name`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990L, active = true))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveClient(ClientEntity("client", "Maria", "+5511999999999"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveTimeBlock(TimeBlockEntity("block", "barber", 5000L, 8000L, "Folga"))
            db.dao().insertAppointment(AppointmentEntity("booking", "client", "barber", "cut", 1000L, 2701000L, "CONFIRMED"))
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            LocalConversationSettings(db).saveBusinessName("Salão da Ana")

            val transfer = LocalDataTransfer(db)
            val backup = transfer.exportJson()
            transfer.erase()
            assertNull(db.dao().conversationPreferences())

            transfer.restoreJson(backup)

            val restored = requireNotNull(db.dao().conversationPreferences())
            assertEquals("Salão da Ana", businessNameOf(restored.frameTitle))

            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            val reply = requireNotNull(
                PersistentConversationCoordinator(db).process("after-restore", "chat-restored", "client", "oi", now).reply,
            )
            assertTrue(reply.startsWith("*Salão da Ana*\n"))
        } finally {
            db.close()
        }
    }
}
