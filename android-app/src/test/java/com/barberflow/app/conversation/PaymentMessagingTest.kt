package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.LocalConversationSettings
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PaymentMessagingTest {

    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()

    private suspend fun withSeededDb(
        preferences: ConversationPreferencesEntity,
        block: suspend (AppDatabase) -> Unit,
    ) {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
            db.dao().saveClient(ClientEntity("client", "Maria", ""))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            // No salão cada profissional só atende os serviços vinculados a ela.
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
            db.dao().saveConversationPreferences(preferences)
            block(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun `barbearia mode keeps confirmed details byte identical across all presets`() = runBlocking {
        val expectedDetails = mapOf(
            ConversationStyles.PADRAO to
                "📅 *Dia:* quarta, 16/09/2026\n⏰ *Hora:* 09:30\n✨ *Serviço:* Corte\n💰 *Valor total:* R$ 35\n⏱️ *Duração:* cerca de 30 min (termina por volta de 10:00)\n👤 *Profissional:* João\n\nSe precisar mudar, responda *menu* e escolha *2* para remarcar ou cancelar.",
            ConversationStyles.FORMAL to
                "*Dia:* quarta, 16/09/2026\n*Hora:* 09:30\n*Serviço:* Corte\n*Valor total:* R$ 35\n*Duração:* cerca de 30 min (termina por volta de 10:00)\n*Profissional:* João\n\nCaso precise alterar, responda *menu* e escolha *2* para remarcar ou cancelar.",
            ConversationStyles.DESCONTRAIDO to
                "📅 *Dia:* quarta, 16/09/2026\n⏰ *Hora:* 09:30\n✨ *Serviço:* Corte\n💰 *Valor total:* R$ 35\n⏱️ *Duração:* cerca de 30 min (termina por volta de 10:00)\n👤 *Profissional:* João\n\nSe precisar mudar, manda *menu* e escolhe *2* pra remarcar ou cancelar.",
            ConversationStyles.ENXUTO to
                "*Dia:* quarta, 16/09/2026\n*Hora:* 09:30\n*Serviço:* Corte\n*Valor total:* R$ 35\n*Duração:* cerca de 30 min (termina por volta de 10:00)\n*Profissional:* João\n\nPara mudar, responda *menu* e escolha *2*.",
        )

        // O robô só fala por números: a mesma confirmação, com o fecho que aponta o menu principal e a opção 0.
        val menusClosing = mapOf(
            ConversationStyles.PADRAO to "Se precisar mudar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n0️⃣ Menu principal",
            ConversationStyles.FORMAL to "Caso precise alterar, volte ao menu principal e escolha *2* para remarcar ou cancelar.\n0️⃣ Menu principal",
            ConversationStyles.DESCONTRAIDO to "Se precisar mudar, volta pro menu principal e escolhe *2* pra remarcar ou cancelar.\n0️⃣ Menu principal",
            ConversationStyles.ENXUTO to "Para mudar, volte ao menu principal e escolha *2*.\n0️⃣ Menu principal",
        )
        val expectedMenusDetails = expectedDetails.mapValues { (preset, hybrid) -> hybrid.substringBeforeLast("\n\n") + "\n\n" + menusClosing.getValue(preset) }

        val baseValues = mapOf(
            "date" to "quarta, 16/09/2026",
            "time" to "09:30",
            "service" to "Corte",
            "price" to "R$ 35",
            "duration" to "cerca de 30 min (termina por volta de 10:00)",
            "professional" to "João",
        )

        for (preset in ConversationStyles.presetIds) {
            val styleBody = ConversationStyles.body("confirmed_details", preset, true, false, false)
            val rendered = MessageTemplates.render("confirmed_details", null, baseValues, styleBody = styleBody)
            assertEquals("preset=$preset", expectedDetails.getValue(preset), rendered)
            assertFalse(rendered.contains("Pix"))
            assertFalse(rendered.contains("💸"))
            assertFalse(rendered.contains("{{"))

            // Mesmo com uma chave Pix guardada, o modo BARBEARIA não exibe a linha Pix na confirmação.
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = preset,
                    paymentMode = "BARBEARIA",
                    pixKey = "chave@x.com",
                ),
            ) { db ->
                val coordinator = PersistentConversationCoordinator(db)
                var event = 0
                suspend fun send(text: String) = coordinator.process("barb-$preset-${event++}", "chat", "client", text, now)
                listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
                val confirmed = send("1")
                assertEquals(Step.COMPLETE, confirmed.session.step)
                val reply = requireNotNull(confirmed.reply)
                assertTrue("preset=$preset:\n$reply", reply.endsWith(expectedMenusDetails.getValue(preset)))
                assertFalse("preset=$preset não pode mostrar Pix:\n$reply", reply.contains("Pix"))
                assertFalse("preset=$preset não pode mostrar chave:\n$reply", reply.contains("chave@x.com"))
            }
        }
    }

    @Test
    fun `pix mode with key adds pix line right after professional respecting emoji setting`() = runBlocking {
        for (preset in ConversationStyles.presetIds) {
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = preset,
                    paymentMode = "PIX",
                    pixKey = "chave@x.com",
                ),
            ) { db ->
                val coordinator = PersistentConversationCoordinator(db)
                var event = 0
                suspend fun send(text: String) = coordinator.process("pix-$preset-${event++}", "chat", "client", text, now)
                listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
                val confirmed = send("1")
                assertEquals(Step.COMPLETE, confirmed.session.step)
                val reply = requireNotNull(confirmed.reply)

                if (ConversationStyles.usesDecorativeEmojis(preset)) {
                    assertTrue(
                        "preset=$preset:\n$reply",
                        reply.contains("👤 *Profissional:* João\n💸 *Pagamento por Pix:* chave@x.com\n\n"),
                    )
                } else {
                    assertTrue(
                        "preset=$preset:\n$reply",
                        reply.contains("*Profissional:* João\n*Pagamento por Pix:* chave@x.com\n\n"),
                    )
                    assertFalse("preset=$preset não deve ter emoji:\n$reply", reply.contains("💸"))
                }
                assertFalse(reply.contains("{{"))
            }
        }
    }

    @Test
    fun `pix mode with blank key omits pix line`() = runBlocking {
        for (blankKey in listOf("", "   ")) {
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = ConversationStyles.PADRAO,
                    paymentMode = "PIX",
                    pixKey = blankKey,
                ),
            ) { db ->
                val coordinator = PersistentConversationCoordinator(db)
                var event = 0
                suspend fun send(text: String) = coordinator.process("blank-${blankKey.length}-${event++}", "chat", "client", text, now)
                listOf("oi", "1", "1", "1", "1", "1").forEach { send(it) }
                val confirmed = send("1")
                assertEquals(Step.COMPLETE, confirmed.session.step)
                val reply = requireNotNull(confirmed.reply)
                assertFalse("Chave vazia não pode exibir linha Pix:\n$reply", reply.contains("Pagamento por Pix"))
                assertFalse(reply.contains("💸"))
                assertFalse(reply.contains("{{"))
                assertTrue(reply.contains("👤 *Profissional:* João\n\nSe precisar mudar"))
            }
        }
    }

    @Test
    fun `rescheduled details never includes pix line even when pix mode is active`() = runBlocking {
        for (preset in ConversationStyles.presetIds) {
            withSeededDb(
                ConversationPreferencesEntity(
                    stylePresetId = preset,
                    paymentMode = "PIX",
                    pixKey = "chave@x.com",
                ),
            ) { db ->
                val coordinator = PersistentConversationCoordinator(db)
                var event = 0
                suspend fun send(text: String) = coordinator.process("resched-$preset-${event++}", "chat", "client", text, now)
                listOf("oi", "1", "1", "1", "1", "1", "1").forEach { send(it) }
                listOf("menu", "2", "1", "1", "2", "1").forEach { send(it) }
                val rescheduled = send("1")
                assertEquals(Step.COMPLETE, rescheduled.session.step)
                val reply = requireNotNull(rescheduled.reply)
                assertFalse("Remarcação em $preset não pode exibir Pix:\n$reply", reply.contains("Pagamento por Pix"))
                assertFalse("Remarcação em $preset não pode exibir chave:\n$reply", reply.contains("chave@x.com"))
                assertFalse("Remarcação em $preset não pode exibir 💸:\n$reply", reply.contains("💸"))
                assertFalse(reply.contains("{{"))
            }
        }
    }

    @Test
    fun `pix tag is allowed only in confirmed details`() {
        assertEquals("Chave Pix", MessageTemplates.tagLabels["pix"])
        assertTrue(MessageTemplates.validate("confirmed_details", "Pix: {{pix}}"))
        assertFalse(MessageTemplates.validate("rescheduled_details", "Pix: {{pix}}"))
        assertFalse(MessageTemplates.validate("confirmed", "Pix: {{pix}}"))
        assertFalse(MessageTemplates.validate("review", "Pix: {{pix}}"))
        assertFalse(MessageTemplates.validate("cancelled", "Pix: {{pix}}"))
        assertFalse(MessageTemplates.validate("rescheduled", "Pix: {{pix}}"))
        assertFalse(MessageTemplates.validate("greeting", "Pix: {{pix}}"))
    }

    @Test
    fun `savePayment preserves pix key when switching to barbearia and resetDefaults preserves payment settings`() = runBlocking {
        withSeededDb(ConversationPreferencesEntity()) { db ->
            val settings = LocalConversationSettings(db)
            settings.savePayment("PIX", "  chave@x.com  ")
            var prefs = requireNotNull(db.dao().conversationPreferences())
            assertEquals("PIX", prefs.paymentMode)
            assertEquals("chave@x.com", prefs.pixKey)

            settings.savePayment("BARBEARIA", "")
            prefs = requireNotNull(db.dao().conversationPreferences())
            assertEquals("BARBEARIA", prefs.paymentMode)
            assertEquals("chave@x.com", prefs.pixKey)

            settings.savePayment("PIX", "chave@x.com")
            settings.saveServicePreset(menusOnly = true, stylePresetId = ConversationStyles.FORMAL, styleEmojis = false, styleFormal = true, styleConcise = false)
            settings.resetDefaults()
            prefs = requireNotNull(db.dao().conversationPreferences())
            assertEquals(ConversationStyles.PADRAO, prefs.stylePresetId)
            assertEquals("PIX", prefs.paymentMode)
            assertEquals("chave@x.com", prefs.pixKey)
        }
    }
}
