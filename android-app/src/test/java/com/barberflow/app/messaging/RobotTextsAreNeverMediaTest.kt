package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.MenuCopy
import com.barberflow.app.conversation.MessageTemplates
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier
import java.time.Instant

/**
 * Camada 1 da defesa contra o eco que cala o robo: NENHUM texto que o robo envia pode ser lido como midia pelo analisador
 * REAL. Se algum comecar com marcador do WhatsApp (📷 🎥 📍 ...), o eco dele chega ao processador como "midia" e a camada 2
 * (comparar com a fila) vira a unica barreira. A lista de textos nasce das fontes da verdade, nunca de uma copia manual:
 * - `MessageTemplates.definitions` (todo texto padrao e todo `key`), com e sem valores de etiqueta preenchidos;
 * - `ConversationStyles.body(...)` para CADA preset de `presetIds`, com e sem nome do cliente;
 * - toda constante de texto de `HumanWaiting` (CONFIRMATION, REMINDER, ...) e de `MenuCopy`, achadas por reflexao;
 * - as respostas REAIS do coordenador numa jornada completa, em cada preset (pega texto escrito dentro do codigo).
 * Texto novo entra sozinho: quem adicionar uma definicao, um preset ou uma constante cai aqui sem editar este arquivo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RobotTextsAreNeverMediaTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val you: Person = Person.Builder().setName("Você").build()
    private val client: Person = Person.Builder().setName("Cliente").setKey("peer").build()

    /** O texto, visto pelo analisador REAL como o eco do robo ("Você") que o WhatsApp devolve. */
    private fun parsedAsEcho(text: String): OperationalEvent {
        val style = Notification.MessagingStyle(you).setGroupConversation(false)
        style.addMessage(Notification.MessagingStyle.Message("oi", 1_000L, client))
        style.addMessage(Notification.MessagingStyle.Message(text, 2_000L, you))
        val notification = Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("guarda-textos").setStyle(style).build()
        val batch = OperationalNotificationParser.parse("com.whatsapp.w4b", 7, notification)
        requireNotNull(batch) { "analisador recusou o texto (tamanho/formato): $text" }
        return batch.events.single { it.own }
    }

    private fun assertNoneIsMedia(origin: String, texts: Collection<String>) {
        assertTrue("$origin: nenhuma fonte de texto foi achada", texts.isNotEmpty())
        val offenders = texts.filter { it.isNotBlank() }.distinct().filter { parsedAsEcho(it).media }
        assertTrue(
            "$origin: texto do robo lido como midia pelo analisador (o eco dele calaria a conversa): " +
                offenders.joinToString(" | ") { it.take(60).replace("\n", "\\n") },
            offenders.isEmpty(),
        )
    }

    private fun sampleValues(tags: Set<String>): Map<String, String> = tags.associateWith { tag ->
        when (tag) {
            "client" -> "Carlos Souza"
            "name" -> "Carlos"
            "service" -> "Corte"
            "professional" -> "João"
            "date" -> "quarta, 16/09"
            "time" -> "10:00"
            "price" -> "R$ 19,90"
            "duration" -> "30 min"
            "pix" -> "chave@pix.com"
            else -> "valor"
        }
    }

    /** Constantes de texto publicas ou internas de um `object`, achadas por reflexao (campo estatico String). */
    private fun stringConstantsOf(type: Class<*>): Map<String, String> = type.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
        .associate { field -> field.isAccessible = true; field.name to field.get(null) as String }

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
    }

    @After fun cleanup() { db.close() }

    @Test fun `the corpus cannot silently shrink`() {
        // Se alguem trocar a fonte de verdade por algo vazio, o guarda nao pode passar em branco.
        assertTrue(MessageTemplates.definitions.size >= 30)
        assertTrue(ConversationStyles.presetIds.size >= 4)
        val waiting = stringConstantsOf(HumanWaiting::class.java)
        assertTrue("CONFIRMATION achada por reflexao", "CONFIRMATION" in waiting && "REMINDER" in waiting)
        assertEquals(HumanWaiting.CONFIRMATION, waiting.getValue("CONFIRMATION"))
        assertTrue("MAIN_LINES achada por reflexao", "MAIN_LINES" in stringConstantsOf(MenuCopy::class.java))
    }

    @Test fun `no factory template body is read as media`() {
        assertNoneIsMedia("MessageTemplates.definitions", MessageTemplates.definitions.map { it.body })
        // Renderizado como sai de verdade (etiquetas trocadas pelo valor, linhas opcionais vazias removidas).
        val rendered = MessageTemplates.definitions.map { MessageTemplates.render(it.key, null, sampleValues(it.tags)) }
        assertNoneIsMedia("MessageTemplates.render", rendered)
    }

    @Test fun `no ready-made style text is read as media, with or without the client name, in every preset`() {
        val texts = mutableListOf<String>()
        for (preset in ConversationStyles.presetIds) {
            val emojis = ConversationStyles.usesDecorativeEmojis(preset)
            for (definition in MessageTemplates.definitions) {
                for (withName in listOf(false, true)) {
                    val body = ConversationStyles.body(
                        definition.key, preset, emojis = emojis, formal = preset == ConversationStyles.FORMAL,
                        concise = preset == ConversationStyles.ENXUTO, withClientName = withName,
                    )
                    texts += body
                    texts += MessageTemplates.render(definition.key, null, sampleValues(definition.tags), styleBody = body)
                    texts += ConversationStyles.stripEmojis(body)
                }
            }
        }
        assertNoneIsMedia("ConversationStyles.body", texts)
    }

    @Test fun `no fixed robot constant (waiting notices, menu copy) is read as media`() {
        val fixed = stringConstantsOf(HumanWaiting::class.java) + stringConstantsOf(MenuCopy::class.java)
        assertNoneIsMedia("constantes de HumanWaiting/MenuCopy", fixed.values)
        // O texto que o robo manda NA ESPERA do barbeiro, citado pelo nome: se for renomeado, o guarda acusa.
        assertNoneIsMedia("HumanWaiting", listOf(HumanWaiting.CONFIRMATION, HumanWaiting.REMINDER))
    }

    @Test fun `no real reply of a full journey is read as media, in every preset and for a named and an unnamed client`() = runBlocking {
        db.dao().saveClient(ClientEntity("fresh", "Visitante", ""))
        val replies = mutableListOf<String>()
        var event = 0
        for (preset in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = false, stylePresetId = preset))
            for (clientId in listOf("client", "fresh")) {
                val chat = "chat-$preset-$clientId"
                val coordinator = PersistentConversationCoordinator(db)
                // Agendar ate confirmar, consultar, entrada invalida, voltar ao menu e pedir o barbeiro.
                val journey = listOf(
                    "oi", "Carlos", "1", "1", "1", "1", "2", "1", "menu", "2", "xyz", "menu", "1", "1", "voltar", "menu", "atendente",
                )
                for (text in journey) {
                    coordinator.process("guarda-${event++}", chat, clientId, text, clock).reply?.let { replies += it }
                }
            }
        }
        assertTrue("a jornada precisa ter gerado respostas reais", replies.size > 40)
        assertNoneIsMedia("jornada real do coordenador", replies)
    }
}
