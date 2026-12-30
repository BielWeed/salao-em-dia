package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import com.barberflow.app.mensagens.exemploConversa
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
 * A moldura foi removida em 15/12/2026, mas aparelhos que já gravaram um estilo de moldura no banco
 * continuam existindo. O texto que o cliente recebe tem de ser EXATAMENTE o de quem nunca teve moldura.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RemovedFrameTest {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var event = 0
    private val oldFrames = listOf("CLASSICA", "ARREDONDADA", "DUPLA", "TRACEJADA", "PONTILHADA", "MINIMA", "ESTRELAS", "SETAS", "PESOS", "SOMBRITA")
    private val walks = listOf(
        listOf("oi", "1", "1", "1", "1", "1"),   // menu, serviços, profissionais, data, horário, revisão
        listOf("oi", "2"),                        // menu, meus agendamentos
        listOf("oi", "xyz"))                      // entrada inválida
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

    private suspend fun replies(preferences: ConversationPreferencesEntity, tag: String): List<String> {
        db.dao().saveConversationPreferences(preferences)
        return walks.flatMapIndexed { w, steps ->
            steps.map { PersistentConversationCoordinator(db).process("rm-${event++}", "chat-$tag-$w", "client", it, now).reply!! }
        }
    }

    @Test fun `any stored legacy frame yields the exact text of no frame`() = runBlocking {
        listOf(true, false).forEach { menusOnly ->
            listOf("FORMAL", "PADRAO").forEach { preset ->
                val baseline = replies(ConversationPreferencesEntity(menusOnly = menusOnly, stylePresetId = preset), "base-$menusOnly-$preset")
                assertTrue(baseline.isNotEmpty())
                oldFrames.forEach { frame ->
                    val legacy = replies(ConversationPreferencesEntity(menusOnly = menusOnly, stylePresetId = preset,
                        frameStyle = frame, frameTitle = "Barber do Gabriel"), "$frame-$menusOnly-$preset")
                    assertEquals("frame=$frame menusOnly=$menusOnly preset=$preset", baseline, legacy)
                    legacy.forEach { reply ->
                        assertFalse(reply.contains("```"))
                        assertFalse(reply.contains("───"))
                        assertFalse(reply.contains("Barber do Gabriel"))
                        assertFalse(reply.any { it in "┌┐└┘│├┤╭╮╯╰╔╗╚╝║╠╣┆┊▛▝▌▐" })
                    }
                }
            }
        }
    }

    @Test fun `bands are joined by a plain newline and blank bands are skipped`() {
        assertEquals("a\nb\nc", joinBands("a", "b", "c"))
        assertEquals("a\nb", joinBands("a", "", "b"))
        assertEquals("só uma faixa", joinBands("só uma faixa"))
    }

    @Test fun `preview carries no frame and no title even if the device still stores one`() {
        val bubbles = exemploConversa(ConversationStyles.PADRAO)
        bubbles.forEach {
            assertFalse(it.texto.contains("```"))
            assertFalse(it.texto.contains("───"))
        }
    }

    @Test fun `saving the service preset leaves the unused frame columns untouched`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(frameStyle = "DUPLA", frameTitle = "Antigo"))
        LocalConversationSettings(db).saveServicePreset(menusOnly = true, stylePresetId = "FORMAL", styleEmojis = false,
            styleFormal = true, styleConcise = false)
        val saved = db.dao().conversationPreferences()!!
        assertTrue(saved.menusOnly)
        assertEquals("FORMAL", saved.stylePresetId)
        assertEquals("DUPLA", saved.frameStyle)
        assertEquals("Antigo", saved.frameTitle)
    }
}
