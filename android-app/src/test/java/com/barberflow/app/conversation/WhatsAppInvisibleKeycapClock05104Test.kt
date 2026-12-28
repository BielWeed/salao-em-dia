package com.barberflow.app.conversation

import android.app.Notification
import android.app.Person
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.rotuloVisivelDoWhatsApp
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FUTURE_GENERATION_TOLERANCE_MS
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.OperationalNotificationParser
import com.barberflow.app.messaging.SendResult
import com.barberflow.app.messaging.TestReplyProcessor
import com.barberflow.app.messaging.sanitizeClientDisplayNameOrNull
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões TDD do lote 0.5.104-whatsapp-invisible-keycap-clock:
 * 1. OperationalNotificationParser.hasVisibleBody rejeita fillers/tags/VS15 e preserva emojis ZWJ/bandeiras e reações keycap.
 * 2. ConversationEngine trata fillers invisíveis como vazio e reconhece comandos cercados por fillers.
 * 3. parseClientName, extractFirstName e TestReplyProcessor.isTestCommand aplicam stripIgnoredNameProbeCodePoints preservando ZWJ/VS16 em templates.
 * 4. menuOptionNumber e PersistentConversationCoordinator aceitam keycaps com VS-15 (U+FE0E).
 * 5. PersistentConversationCoordinator.timedOut expira sessões presas no futuro acima de FUTURE_GENERATION_TOLERANCE_MS mantendo HUMAN e now < 0L intactos.
 * 6. rotuloVisivelDoWhatsApp, ConversationBindings.observe e OperationalMessageProcessor.process (provisionalName) unificam a sonda em isReadableDisplayName.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WhatsAppInvisibleKeycapClock05104Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val familyEmoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
    private val coupleKissEmoji = "\uD83D\uDC69\u200D\u2764\uFE0F\u200D\uD83D\uDC8B\u200D\uD83D\uDC68"
    private val womanTechEmoji = "\uD83D\uDC69\u200D\uD83D\uDCBB"
    private val brazilFlagEmoji = "\uD83C\uDDE7\uD83C\uDDF7"
    private val scotlandFlagEmoji =
        "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC73\uDB40\uDC63\uDB40\uDC74\uDB40\uDC7F"

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun chatId(hexDigit: Char): String = "wa:" + hexDigit.toString().repeat(64)

    private fun at(hhmm: String, day: String = "2026-12-20"): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    private fun buildNotification(
        shortcut: String,
        body: String,
        timestamp: Long = 10_000L,
        senderName: String = "Cliente",
        senderKey: String = "peer-$shortcut",
        selfName: String = "Loja",
        selfKey: String = "self",
        ownMessage: Boolean = false,
    ): Notification {
        val self = Person.Builder().setName(selfName).setKey(selfKey).build()
        val sender = if (ownMessage) self else Person.Builder().setName(senderName).setKey(senderKey).build()
        val style = Notification.MessagingStyle(self)
            .addMessage(Notification.MessagingStyle.Message(body, timestamp, sender))
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    private suspend fun seedAskName(
        conversationId: String,
        clientId: String,
        updatedAt: Long,
        bookingKey: String = "bk-keep",
        step: String = "ASK_NAME",
    ) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveClient(ClientEntity(id = clientId, name = "Cliente", phone = "", nameConfirmed = false))
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = conversationId,
                clientId = clientId,
                step = step,
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = updatedAt,
                bookingKey = bookingKey,
            ),
        )
    }

    // ---- 1. OperationalNotificationParser.hasVisibleBody e isNonTextBody ----

    @Test(timeout = 30_000)
    fun `hasVisibleBody rejects invisible fillers unicode tags and VS15 and preserves ZWJ flags and text`() {
        val invisibleBodies = listOf(
            "\u3164",
            "\u3164\u3164",
            "\uFFA0",
            "\u115F\u1160",
            "\u2800",
            "\u034F",
            "\u17B4\u17B5",
            "\u180E",
            "\uFE0E",
            "\uFE0F",
            "\u200D",
            "\u20E3",
            "\uDB40\uDC20\uDB40\uDC67",
            "\u3164\uFE0E\u200D\u00A0",
        )
        for ((idx, body) in invisibleBodies.withIndex()) {
            val peerNotification = buildNotification("chat-invis-$idx", body)
            assertNull(
                "corpo invisivel indice=$idx deve ser ignorado",
                OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, peerNotification),
            )
            val ownNotification = buildNotification("chat-invis-own-$idx", body, ownMessage = true)
            assertNull(
                "fala propria invisivel indice=$idx deve falhar fechado",
                OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ownNotification),
            )
        }

        val invisibleSenderLabel = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            buildNotification("chat-invis-label", "Oi", senderName = "\u3164\uFFA0\uFE0E"),
        )
        assertNotNull(invisibleSenderLabel)
        assertEquals("Conversa", invisibleSenderLabel!!.displayLabel)

        val visibleBodies = listOf(
            familyEmoji,
            coupleKissEmoji,
            brazilFlagEmoji,
            scotlandFlagEmoji,
            "\u3164Oi\uFE0E",
            "\uFFA0Quero agendar\u2800",
        )
        for ((idx, body) in visibleBodies.withIndex()) {
            val batch = OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                buildNotification("chat-vis-$idx", body),
            )
            assertNotNull("corpo visivel indice=$idx deve ser preservado", batch)
            assertEquals(body, batch!!.events.single().body)
        }

        // Regressao da armadilha: isNonTextBody precisa preservar U+20E3 para reconhecer reacao keycap.
        val keycapReaction = OperationalNotificationParser.parse(
            "com.whatsapp.w4b",
            7L,
            buildNotification("chat-keycap-react", "Reagiu com 1\uFE0F\u20E3 a uma foto"),
        )
        assertNotNull(keycapReaction)
        val reactionEvent = keycapReaction!!.events.single()
        assertTrue(reactionEvent.media)
        assertTrue(reactionEvent.mediaFromBodyOnly)
    }

    // ---- 2. ConversationEngine ----

    @Test(timeout = 30_000)
    fun `ConversationEngine treats invisible fillers as blank and recognizes filler-wrapped commands`() {
        val engine = ConversationEngine()
        val serviceSession = Session(step = Step.SERVICE)

        for (blankLike in listOf("\u3164\u3164", "\uFFA0", "\u115F\u1160", "\u2800", "\uFE0E", "\uDB40\uDC20")) {
            val transition = engine.handle(serviceSession, blankLike)
            assertTrue("entrada invisivel deve ser invalida", transition.unrecognizedInput)
            assertEquals(Step.SERVICE, transition.session.step)
        }

        val menuTransition = engine.handle(Session(step = Step.DATE), "\u3164menu\u3164")
        assertEquals(Step.SERVICE, menuTransition.session.step)
        assertEquals("greeting", menuTransition.messageKey)
        assertFalse(menuTransition.unrecognizedInput)

        val humanTransition = engine.handle(serviceSession, "\uFFA0atendente\uFE0E")
        assertEquals(Step.HUMAN, humanTransition.session.step)
        assertFalse(humanTransition.unrecognizedInput)

        val backTransition = engine.handle(
            Session(step = Step.PROFESSIONAL, service = "Corte"),
            "\u2800voltar\u115F",
        )
        assertEquals(Step.SERVICE, backTransition.session.step)
        assertNull(backTransition.session.service)

        val confirmTransition = engine.handle(
            Session(step = Step.REVIEW, service = "Corte", professional = "João", date = "20/12", time = "14:00"),
            "\u3164confirmar\uDB40\uDC20",
        )
        assertEquals(Step.CONFIRMING, confirmTransition.session.step)
        assertEquals(
            Command.ConfirmBooking("Corte", "João", "20/12", "14:00"),
            confirmTransition.command,
        )
    }

    // ---- 3. parseClientName, extractFirstName, templates e TestReplyProcessor ----

    @Test(timeout = 30_000)
    fun `parseClientName and extractFirstName reject fillers and masked wa prefix while keeping valid names and ZWJ templates`() {
        val rejected = listOf(
            "\u3164\u3164",
            "\uFFA0",
            "\u115F\u1160",
            "\u2800",
            "\uFE0E\uFE0F",
            "\uDB40\uDC20\uDB40\uDC67",
            "\u3164wa:123",
            "\uFFA0WA:abc",
        )
        for (sample in rejected) {
            assertNull("parseClientName deve rejeitar amostra invisivel/tecnica", parseClientName(sample))
            assertNull("extractFirstName deve rejeitar amostra invisivel/tecnica", extractFirstName(sample))
        }

        assertNull(parseClientName("\u3164oi\u3164"))
        assertNull(parseClientName("\uFFA0menu\uFE0E"))
        assertNull(extractFirstName("\uD83D\uDE00 Carlos"))

        assertEquals("Ana", parseClientName("\u3164Ana\u3164"))
        assertEquals("João Silva", parseClientName("\uFFA0João\u2800 Silva\uFE0E"))
        assertEquals("Maria Clara", parseClientName("\u115FMaria\u1160 Clara"))

        assertEquals("Ana", extractFirstName("\u3164Ana\u3164 Silva"))
        assertEquals("Maria", extractFirstName("\uFFA0maria\uFE0E"))
        assertEquals("João", extractFirstName("\u2800João\u1160"))

        val rendered = sanitizeInlineTemplateValue("Ana $coupleKissEmoji")
        assertEquals("Ana $coupleKissEmoji", rendered)
        assertTrue(rendered.contains('\u200D'))
        assertTrue(rendered.contains('\uFE0F'))

        assertTrue(TestReplyProcessor.isTestCommand("\u3164teste salão em dia\u3164"))
        assertTrue(TestReplyProcessor.isTestCommand("\uFFA0*teste salao em dia*\uFE0E"))
        assertFalse(TestReplyProcessor.isTestCommand("\u3164\u3164"))
        assertNull(sanitizeClientDisplayNameOrNull("\u3164\uFFA0\uFE0E"))
        assertNull(sanitizeClientDisplayNameOrNull("\u3164wa:123"))
    }

    // ---- 4. menuOptionNumber e fluxo PersistentConversationCoordinator com keycap VS-15 ----

    @Test(timeout = 30_000)
    fun `menuOptionNumber and coordinator accept VS15 keycap digits fullwidth and whatsapp bold`() {
        assertEquals(1, menuOptionNumber("1\uFE0E\u20E3"))
        assertEquals(0, menuOptionNumber("0\uFE0E\u20E3"))
        assertEquals(1, menuOptionNumber("１\uFE0E\u20E3"))
        assertEquals(1, menuOptionNumber("*1\uFE0E\u20E3*"))
        assertEquals(1, menuOptionNumber("\u31641\uFE0E\u20E3\uFFA0"))
        assertEquals(9, menuOptionNumber("opção 9\uFE0E\u20E3!"))
        assertEquals(10, menuOptionNumber("\u3164\uD83D\uDD1F\uFE0E"))
        assertNull(menuOptionNumber("\u3164\uFE0E\u20E3"))
        assertNull(menuOptionNumber("1\uFE0E\u20E3 hora"))
        assertTrue(HumanWaiting.isReturnCommand("0\uFE0E\u20E3"))

        runBlocking {
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = false))
            dao.saveClient(ClientEntity(id = "c-keycap", name = "Maria", phone = "", nameConfirmed = true))
            dao.saveService(ServiceEntity(id = "s-corte", name = "Corte", durationMinutes = 30, priceCents = 4_000L))
            dao.saveService(ServiceEntity(id = "s-barba", name = "Barba", durationMinutes = 30, priceCents = 3_000L))
            dao.saveProfessional(ProfessionalEntity(id = "p-joao", name = "João"))
            dao.saveProfessional(ProfessionalEntity(id = "p-pedro", name = "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("p-joao", "s-corte"))
            dao.saveProfessionalService(ProfessionalServiceEntity("p-joao", "s-barba"))
            dao.saveProfessionalService(ProfessionalServiceEntity("p-pedro", "s-corte"))
            dao.saveProfessionalService(ProfessionalServiceEntity("p-pedro", "s-barba"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("wh-j-$day", "p-joao", day, 9 * 60, 18 * 60))
                dao.saveWorkingHours(WorkingHoursEntity("wh-p-$day", "p-pedro", day, 9 * 60, 18 * 60))
            }

            val chat = chatId('1')
            val coordinator = PersistentConversationCoordinator(db, pauseGate = { false })
            val t0 = at("10:00")

            val greet = coordinator.process("ev-kc-1", chat, "c-keycap", "oi", t0)
            assertEquals(Step.SERVICE, greet.session.step)
            assertEquals("MAIN", db.menus().get(chat)?.kind)

            val chooseBook = coordinator.process("ev-kc-2", chat, "c-keycap", "1\uFE0E\u20E3", t0 + 1_000L)
            assertFalse(chooseBook.unrecognizedInput)
            assertEquals(Step.SERVICE, chooseBook.session.step)
            assertEquals("SERVICES", db.menus().get(chat)?.kind)

            val chooseService = coordinator.process("ev-kc-3", chat, "c-keycap", "１\uFE0E\u20E3", t0 + 2_000L)
            assertFalse(chooseService.unrecognizedInput)
            assertEquals(Step.PROFESSIONAL, chooseService.session.step)
            assertNotNull(chooseService.session.service)
            assertEquals("PROFESSIONALS", db.menus().get(chat)?.kind)

            val choosePro = coordinator.process("ev-kc-4", chat, "c-keycap", "*1\uFE0E\u20E3*", t0 + 3_000L)
            assertFalse(choosePro.unrecognizedInput)
            assertEquals(Step.DATE, choosePro.session.step)
            assertNotNull(choosePro.session.professional)
            assertEquals("DATE", db.menus().get(chat)?.kind)

            val resetMain = coordinator.process("ev-kc-5", chat, "c-keycap", "0\uFE0E\u20E3", t0 + 4_000L)
            assertFalse(resetMain.unrecognizedInput)
            assertEquals(Step.SERVICE, resetMain.session.step)
            assertNull(resetMain.session.service)
            assertNull(resetMain.session.professional)
            assertEquals("MAIN", db.menus().get(chat)?.kind)
        }
    }

    // ---- 5. PersistentConversationCoordinator.timedOut com updatedAt no futuro ----

    @Test(timeout = 30_000)
    fun `coordinator timedOut keeps session within future tolerance and expires beyond tolerance without overflowing or resetting HUMAN or negative now`() {
        runBlocking {
            val coordinator = PersistentConversationCoordinator(db, pauseGate = { false })
            val baseNow = 10_000_000L

            // Borda exata (stored.updatedAt - now == FUTURE_GENERATION_TOLERANCE_MS): mantem sessao.
            val chatBoundary = chatId('2')
            seedAskName(chatBoundary, "c-fut-bound", updatedAt = baseNow + FUTURE_GENERATION_TOLERANCE_MS)
            val atBoundary = coordinator.process("ev-fut-bound", chatBoundary, "c-fut-bound", "Maria Silva", baseNow)
            assertEquals(Step.SERVICE, atBoundary.session.step)
            assertTrue(requireNotNull(db.dao().client("c-fut-bound")).nameConfirmed)
            assertEquals("bk-keep", db.dao().conversation(chatBoundary)?.bookingKey)

            // Borda + 1ms: expira sessao.
            val chatPlusOne = chatId('3')
            seedAskName(chatPlusOne, "c-fut-plus1", updatedAt = baseNow + FUTURE_GENERATION_TOLERANCE_MS + 1L)
            val beyondOne = coordinator.process("ev-fut-plus1", chatPlusOne, "c-fut-plus1", "Maria Silva", baseNow)
            assertEquals(Step.ASK_NAME, beyondOne.session.step)
            assertFalse(requireNotNull(db.dao().client("c-fut-plus1")).nameConfirmed)
            assertNotEquals("bk-keep", db.dao().conversation(chatPlusOne)?.bookingKey)

            // +3h no futuro: expira sessao.
            val chatThreeHours = chatId('4')
            seedAskName(chatThreeHours, "c-fut-3h", updatedAt = baseNow + 3L * 3_600_000L)
            val beyondThreeHours = coordinator.process("ev-fut-3h", chatThreeHours, "c-fut-3h", "Maria Silva", baseNow)
            assertEquals(Step.ASK_NAME, beyondThreeHours.session.step)
            assertFalse(requireNotNull(db.dao().client("c-fut-3h")).nameConfirmed)
            assertNotEquals("bk-keep", db.dao().conversation(chatThreeHours)?.bookingKey)

            // Long.MAX_VALUE com now >= 0L (inclusive now = 0L): expira sem overflow.
            val chatMaxZero = chatId('5')
            seedAskName(chatMaxZero, "c-fut-max0", updatedAt = Long.MAX_VALUE)
            val maxAtZero = coordinator.process("ev-fut-max0", chatMaxZero, "c-fut-max0", "Maria Silva", 0L)
            assertEquals(Step.ASK_NAME, maxAtZero.session.step)
            assertFalse(requireNotNull(db.dao().client("c-fut-max0")).nameConfirmed)
            assertNotEquals("bk-keep", db.dao().conversation(chatMaxZero)?.bookingKey)

            // Step.HUMAN com updatedAt muito no futuro permanece HUMAN intacto.
            val chatHuman = chatId('6')
            seedAskName(
                chatHuman,
                "c-fut-human",
                updatedAt = baseNow + 3L * 3_600_000L,
                bookingKey = "bk-human",
                step = "HUMAN",
            )
            val humanResult = coordinator.process("ev-fut-human", chatHuman, "c-fut-human", "Oi", baseNow)
            assertEquals(Step.HUMAN, humanResult.session.step)
            assertNull(humanResult.reply)
            assertEquals("HUMAN", db.dao().conversation(chatHuman)?.step)
            assertEquals("bk-human", db.dao().conversation(chatHuman)?.bookingKey)

            // now < 0L com updatedAt == Long.MAX_VALUE mantem sessao sem expirar (contrato ClockGuardas0594Test).
            val chatNegNow = chatId('7')
            seedAskName(chatNegNow, "c-fut-neg", updatedAt = Long.MAX_VALUE)
            val negNowResult = coordinator.process("ev-fut-neg", chatNegNow, "c-fut-neg", "Maria Silva", -1_000L)
            assertEquals(Step.SERVICE, negNowResult.session.step)
            assertTrue(requireNotNull(db.dao().client("c-fut-neg")).nameConfirmed)
            assertEquals("bk-keep", db.dao().conversation(chatNegNow)?.bookingKey)
        }
    }

    // ---- 6. rotuloVisivelDoWhatsApp, ConversationBindings.observe e OperationalMessageProcessor.process ----

    @Test(timeout = 30_000)
    fun `rotuloVisivelDoWhatsApp and ConversationBindings observe reject fillers and masked wa labels while preserving readable ZWJ names`() {
        val rejectedLabels = listOf(
            "",
            "\u200D",
            "\u3164\u3164",
            "\uFFA0",
            "\u115F\u1160",
            "\u2800",
            "\uFE0E\uFE0F",
            "\uDB40\uDC20\uDB40\uDC67",
            "wa:123",
            "\u3164wa:123",
            "\u200DWA:abc",
        )
        for (label in rejectedLabels) {
            assertNull("rotuloVisivelDoWhatsApp deve recusar label invalido", rotuloVisivelDoWhatsApp(label))
        }
        assertEquals("Ana", rotuloVisivelDoWhatsApp("  \u0007Ana\u200B  "))
        val readableZwj = "Ana $womanTechEmoji"
        assertEquals(readableZwj, rotuloVisivelDoWhatsApp(readableZwj))

        runBlocking {
            val bindings = ConversationBindings(db)
            val clock = 50_000L

            val chatNew = chatId('8')
            for ((idx, hidden) in (rejectedLabels + ("\u3164".repeat(120) + "Ana")).withIndex()) {
                bindings.observe(chatNew, hidden, clock + idx)
                assertEquals("", requireNotNull(bindings.get(chatNew)).displayLabel)
            }

            bindings.observe(chatNew, "Carla Souza", clock + 100L)
            assertEquals("Carla Souza", requireNotNull(bindings.get(chatNew)).displayLabel)

            for ((idx, hidden) in rejectedLabels.withIndex()) {
                val ts = clock + 200L + idx
                bindings.observe(chatNew, hidden, ts)
                val saved = requireNotNull(bindings.get(chatNew))
                assertEquals("Carla Souza", saved.displayLabel)
                assertEquals(ts, saved.lastSeenAt)
            }

            val chatZwj = chatId('9')
            bindings.observe(chatZwj, readableZwj, clock + 500L)
            assertEquals(readableZwj, requireNotNull(bindings.get(chatZwj)).displayLabel)
        }
    }

    @Test(timeout = 30_000)
    fun `OperationalMessageProcessor provisionalName rejects filler-truncated and masked wa labels and preserves readable ZWJ name`() {
        runBlocking {
            db.dao().saveSettings(BotSettingsEntity(paused = false))
            val bindings = ConversationBindings(db)
            val clock = at("10:00")

            suspend fun runProvisionalCase(chatHex: Char, label: String, eventId: String): String {
                val id = chatId(chatHex)
                bindings.observe(id, label, clock - 2_000L)
                val adapter = FakeMessagingAdapter()
                val processor = OperationalMessageProcessor(
                    db = db,
                    adapter = adapter,
                    enabled = { true },
                    now = { clock },
                )
                val batch = OperationalBatch(
                    identityHash = id,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = label,
                    events = listOf(
                        OperationalEvent(
                            eventKey = eventId,
                            body = "oi",
                            timestamp = clock - 1_000L,
                            own = false,
                        ),
                    ),
                )
                assertEquals(SendResult.Sent, processor.process(batch))
                val linkedClientId = requireNotNull(db.dao().messagingBinding(id)?.clientId)
                return requireNotNull(db.dao().client(linkedClientId)).name
            }

            assertEquals("Cliente WhatsApp", runProvisionalCase('a', "\u3164".repeat(40) + "Ana", "ev-prov-1"))
            assertEquals("Cliente WhatsApp", runProvisionalCase('b', "\u3164".repeat(39) + "wa:123", "ev-prov-2"))
            assertEquals("Cliente WhatsApp", runProvisionalCase('c', "\u3164".repeat(36) + "wa:123456", "ev-prov-3"))
            assertEquals("Cliente WhatsApp", runProvisionalCase('d', "\u3164\uFFA0\u115F\u1160\u2800", "ev-prov-4"))
            assertEquals("Cliente WhatsApp", runProvisionalCase('e', "wa:abcdef", "ev-prov-5"))

            val readableZwj = "Ana $womanTechEmoji"
            val keptName = runProvisionalCase('f', readableZwj, "ev-prov-6")
            assertEquals(readableZwj, keptName)
            assertTrue(keptName.contains('\u200D'))
        }
    }
}
