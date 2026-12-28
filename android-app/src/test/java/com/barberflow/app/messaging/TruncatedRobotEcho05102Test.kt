package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
import java.time.Instant

/**
 * Regressão para Android 16 / Xiaomi HyperOS: quando o robô envia uma mensagem longa pelo WhatsApp,
 * a própria mensagem pode retornar na notificação (`Notification.MessagingStyle`) truncada com
 * sufixos como `"… Ler mais"`, `"... Read more"`, `"… Ver mais"` ou reticências finais `"..."` / `"…"`.
 *
 * Regras verificadas tanto unitariamente em [OperationalMessageProcessor.matchesOutboundEcho] quanto
 * ponta a ponta via `OperationalNotificationParser` -> `OperationalMessageProcessor.process`:
 * - Eco truncado com marcador de expansão (>= 60 chars) ou reticências puras (>= 120 chars) não pausa a conversa;
 * - Eco truncado no meio de emoji (`\uD83D` órfão ou `\uFFFD`) ou de resposta > 4000 chars (`sentDelivered`) é reconhecido;
 * - Falas reais do dono abaixo do piso (60/120), sem marcador de truncamento ou com texto divergente continuam pausando.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TruncatedRobotEcho05102Test {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()
    private var rowCounter = 0

    private val you: Person = Person.Builder().setName("Você").build()
    private val client: Person = Person.Builder().setName("Cliente").setKey("peer").build()

    private val longServiceMenu =
        "Olá! Escolha um dos serviços disponíveis para o seu atendimento:\n" +
            "1. *Corte masculino clássico* - R$ 40,00 (30 min)\n" +
            "2. *Barba completa na navalha* - R$ 30,00 (25 min)\n" +
            "3. *Corte + Barba completo* - R$ 65,00 (55 min)\n" +
            "4. *Sobrancelha alinhada* - R$ 15,00 (15 min)\n" +
            "5. *Hidratação capilar profissional* - R$ 35,00 (30 min)\n" +
            "Responda com o número da opção desejada para vermos os horários livres."

    private val plainLongText =
        "Olá Maria, seguem todos os horários disponíveis para esta semana no nosso salão: " +
            "quarta-feira às 09:00, 10:00, 11:00, 14:00, 15:30 e 17:00; quinta-feira às 09:30, 11:00, 14:30 e 16:00; " +
            "sexta-feira às 09:00, 10:30, 13:30, 15:00 e 17:30. Me diga qual opção fica melhor para você."

    private fun styled(shortcut: String, vararg messages: Notification.MessagingStyle.Message): Notification {
        val style = Notification.MessagingStyle(you).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
    }

    private fun parse(notification: Notification): OperationalBatch =
        requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7, notification)) {
            "notificacao nao reconhecida"
        }

    private fun clientSays(text: String, at: Long) = Notification.MessagingStyle.Message(text, at, client)
    private fun youSay(text: String, at: Long) = Notification.MessagingStyle.Message(text, at, you)
    private fun processor(enabled: suspend () -> Boolean = { true }) =
        OperationalMessageProcessor(db, fake, enabled, now = { clock })

    private fun hasInboundEvent(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    private suspend fun startChat(shortcut: String): String {
        val id = parse(styled(shortcut, clientSays("oi", clock - 60_000L))).identityHash
        bindings.observe(id, "Cliente", clock - 60_000L)
        db.dao().saveClient(ClientEntity("client-$shortcut", "Cliente", ""))
        assertTrue(bindings.link(id, "client-$shortcut"))
        assertTrue(bindings.resume(id, 0))
        return id
    }

    private suspend fun robotSaid(conversationId: String, text: String) {
        val id = "reply:trunc-${rowCounter++}"
        assertNotEquals(-1L, db.dao().enqueue(OutboxEntity(id, conversationId, text, id)))
        assertEquals(
            SendResult.Sent,
            OutboxDispatcher(db, fake, pauseGate = { false }, now = { clock }).dispatch(id),
        )
        assertEquals("SENT", db.dao().outboxMessage(id)?.state)
    }

    @Before
    fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After
    fun teardown() {
        db.close()
    }

    // --- Testes unitários diretos de matchesOutboundEcho ---

    @Test(timeout = 30_000)
    fun `matchesOutboundEcho accepts exact matches with formatting or whitespace normalization and rejects blank inputs`() {
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("", longServiceMenu))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("   \n  ", longServiceMenu))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho(longServiceMenu, ""))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho(longServiceMenu, "   "))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho(longServiceMenu, longServiceMenu))
        assertTrue(
            OperationalMessageProcessor.matchesOutboundEcho(
                longServiceMenu.replace("\n", "\r\n").replace(" ", "\u00A0"),
                longServiceMenu,
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `matchesOutboundEcho recognizes expand truncation markers at or above 60 chars across locales and spacing`() {
        val prefix60 = plainLongText.take(60)
        assertEquals(60, prefix60.length)

        val suffixes = listOf(
            "... Ler mais",
            "… Ler mais",
            " ... ler mais",
            "\n… Ler mais",
            "…Ler mais",
            "... Read more",
            "… Read more",
            "… Ver mais",
            "... Ver mais",
            "… See more",
            "... See more",
            "... Leer más",
            "… LEER MÁS",
            "... leer mas",
            "… leer mas",
            "\u00A0…\u202FLer\u00A0mais",
        )
        suffixes.forEach { suffix ->
            assertTrue(
                "sufixo '$suffix' com prefixo de 60 chars deve casar como eco",
                OperationalMessageProcessor.matchesOutboundEcho(prefix60 + suffix, plainLongText),
            )
        }

        // Corte no meio de palavra formatada com *negrito* aberto sem fechar.
        val cutInsideBold = longServiceMenu.substring(0, longServiceMenu.indexOf("clássico") + 4) + "… Ler mais"
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho(cutInsideBold, longServiceMenu))
    }

    @Test(timeout = 30_000)
    fun `matchesOutboundEcho recognizes bare ellipsis truncation only at or above 120 chars`() {
        val prefix120 = plainLongText.take(120)
        assertEquals(120, prefix120.length)

        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$prefix120...", plainLongText))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$prefix120\u2026", plainLongText))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$prefix120 ...", plainLongText))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$prefix120\n\u2026", plainLongText))

        // Abaixo do piso de 120 chars (80 e 119 chars, mesmo com espaços antes de "..."): NÃO é eco.
        val prefix80 = plainLongText.take(80)
        val prefix119 = plainLongText.take(119)
        assertEquals(119, prefix119.length)
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix80...", plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix80\u2026", plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix119...", plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix119\u2026", plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix119   ...", plainLongText))
    }

    @Test(timeout = 30_000)
    fun `matchesOutboundEcho strips orphan high surrogate and replacement char before truncation suffix`() {
        val sentWithEmoji =
            "Olá! Confira nosso endereço completo e horários de atendimento: 📍 Rua das Flores, 123 - Centro. " +
                "Atendemos de segunda a sábado, das 09h às 19h, com corte, barba e sobrancelha."
        val emojiIdx = sentWithEmoji.indexOf("\uD83D\uDCCD")
        assertTrue("prefixo antes do emoji deve ter >= 60 chars", emojiIdx >= 60)

        // Android / HyperOS cortando UTF-16 no meio de 📍 (\uD83D\uDCCD), deixando high surrogate órfão ou \uFFFD.
        val beforeEmoji = sentWithEmoji.substring(0, emojiIdx)
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$beforeEmoji\uD83D… Ler mais", sentWithEmoji))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$beforeEmoji\uD83D... Ler mais", sentWithEmoji))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$beforeEmoji\uFFFD… Ler mais", sentWithEmoji))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$beforeEmoji\uFFFD ... Read more", sentWithEmoji))

        // Também com reticências puras >= 120 chars antes do emoji.
        val longSentWithLateEmoji =
            "Olá! Confira todos os nossos serviços, valores e horários disponíveis nesta semana para agendar sem espera: " +
                "endereço oficial 📍 Rua das Flores, 123 - Centro, próximo à praça principal."
        val lateEmojiIdx = longSentWithLateEmoji.indexOf("\uD83D\uDCCD")
        assertTrue("prefixo antes do emoji tardio deve ter >= 120 chars", lateEmojiIdx >= 120)
        val beforeLateEmoji = longSentWithLateEmoji.substring(0, lateEmojiIdx)
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$beforeLateEmoji\uD83D...", longSentWithLateEmoji))
        assertTrue(OperationalMessageProcessor.matchesOutboundEcho("$beforeLateEmoji\uFFFD\u2026", longSentWithLateEmoji))
    }

    @Test(timeout = 30_000)
    fun `matchesOutboundEcho rejects short owner speech, divergent content, missing marker, and non-shortened text`() {
        // 1) Fala curta do dono com "... Ler mais" (< 60 chars, inclusive 59 chars + espaços).
        val prefix40 = plainLongText.take(40)
        val prefix59 = plainLongText.take(59)
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix40... Ler mais", plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix59... Ler mais", plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$prefix59   … Ler mais", plainLongText))

        // 2) Conteúdo divergente mesmo com >= 120 chars e "...".
        val divergent = "Boa tarde! Vou verificar aqui na agenda com o barbeiro e já te retorno confirmando " +
            "se conseguimos encaixar o seu corte hoje no fim da tarde..."
        assertTrue(divergent.length >= 123)
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho(divergent, plainLongText))
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("$divergent Ler mais", plainLongText))

        // 3) Prefixo longo (>= 120 chars) SEM marcador de truncamento ("..." / "…" / "... Ler mais").
        val prefix130 = plainLongText.take(130)
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho(prefix130, plainLongText))

        // 4) "Ler mais" sem reticências antes não é marcador de truncamento do WhatsApp.
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("${plainLongText.take(80)} Ler mais", plainLongText))

        // 5) Mensagem recebida igual ou maior que a enviada (não houve encurtamento).
        val shortSent = plainLongText.take(65)
        assertFalse(OperationalMessageProcessor.matchesOutboundEcho("${plainLongText.take(60)}... Ler mais", shortSent))
    }

    // --- Testes ponta a ponta via Notification.MessagingStyle -> OperationalMessageProcessor.process ---

    @Test(timeout = 30_000)
    fun `truncated robot echo with expand suffix does not pause conversation and robot keeps replying`() = runBlocking {
        listOf("... Ler mais", "… Ler mais", "... Read more", "… Ver mais", "... Leer más").forEachIndexed { idx, suffix ->
            val shortcut = "trunc-expand-$idx"
            val chat = startChat(shortcut)
            assertEquals(SendResult.Sent, processor().process(parse(styled(shortcut, clientSays("oi", clock - 4_000L)))))
            robotSaid(chat, longServiceMenu)
            val repliesBefore = fake.sent.size

            // Corta no meio de "*Corte masculino clássico*" mantendo >= 60 chars.
            val cutPos = longServiceMenu.indexOf("clássico") + 4
            val truncatedEcho = longServiceMenu.substring(0, cutPos) + suffix
            val batch = parse(
                styled(
                    shortcut,
                    clientSays("oi", clock - 4_000L),
                    youSay(truncatedEcho, clock - 2_000L),
                    clientSays("1", clock - 1_000L),
                ),
            )
            val echoEvent = batch.events.single { it.own }

            val result = processor().process(batch)

            assertEquals("[$idx] robô deve continuar respondendo após eco com '$suffix'", SendResult.Sent, result)
            assertFalse("[$idx] eco truncado com '$suffix' não pode pausar", bindings.get(chat)!!.paused)
            assertTrue("[$idx] eco deve ser marcado como visto", hasInboundEvent(echoEvent.eventKey))
            assertEquals("[$idx] uma nova resposta para '1'", repliesBefore + 1, fake.sent.size)
            assertEquals("[$idx] menu deve avançar para SERVICES", "SERVICES", db.menus().get(chat)?.kind)
        }
    }

    @Test(timeout = 30_000)
    fun `truncated robot echo with bare ellipsis at or above 120 chars does not pause conversation`() = runBlocking {
        listOf("...", "\u2026").forEachIndexed { idx, suffix ->
            val shortcut = "trunc-ellipsis-$idx"
            val chat = startChat(shortcut)
            assertEquals(SendResult.Sent, processor().process(parse(styled(shortcut, clientSays("oi", clock - 4_000L)))))
            robotSaid(chat, plainLongText)
            val repliesBefore = fake.sent.size

            val truncatedEcho = plainLongText.take(125) + suffix
            val batch = parse(
                styled(
                    shortcut,
                    clientSays("oi", clock - 4_000L),
                    youSay(truncatedEcho, clock - 2_000L),
                    clientSays("1", clock - 1_000L),
                ),
            )

            assertEquals("[$idx] robô segue ativo com '$suffix'", SendResult.Sent, processor().process(batch))
            assertFalse("[$idx] eco truncado >= 120 chars não pausa", bindings.get(chat)!!.paused)
            assertEquals(repliesBefore + 1, fake.sent.size)
        }
    }

    @Test(timeout = 30_000)
    fun `truncated robot echo split inside emoji does not pause conversation`() = runBlocking {
        val sentWithEmoji =
            "📍 Endereço do salão e informações importantes para o seu agendamento: 💈 Rua das Flores, 123 - Centro, " +
                "atendimento de segunda a sábado das 09h às 18h."
        val secondEmojiIdx = sentWithEmoji.indexOf("\uD83D\uDC88")
        assertTrue(secondEmojiIdx >= 60)

        listOf("\uD83D… Ler mais", "\uFFFD... Ler mais").forEachIndexed { idx, tail ->
            val shortcut = "trunc-emoji-$idx"
            val chat = startChat(shortcut)
            assertEquals(SendResult.Sent, processor().process(parse(styled(shortcut, clientSays("oi", clock - 4_000L)))))
            robotSaid(chat, sentWithEmoji)

            val truncatedEcho = sentWithEmoji.substring(0, secondEmojiIdx) + tail
            val batch = parse(
                styled(
                    shortcut,
                    clientSays("oi", clock - 4_000L),
                    youSay(truncatedEcho, clock - 2_000L),
                    clientSays("1", clock - 1_000L),
                ),
            )

            assertEquals("[$idx] eco cortado em emoji não pausa", SendResult.Sent, processor().process(batch))
            assertFalse("[$idx] vínculo segue ativo", bindings.get(chat)!!.paused)
        }
    }

    @Test(timeout = 30_000)
    fun `truncated echo of oversized reply over MAX_OUTBOUND_BODY_LENGTH matches sentDelivered while owner 5000 chars still pauses`() =
        runBlocking {
            val oversized = "Serviço disponível no catálogo completo do salão: " + "M".repeat(4500)
            val chat = startChat("trunc-4000")
            assertEquals(SendResult.Sent, processor().process(parse(styled("trunc-4000", clientSays("oi", clock - 4_000L)))))
            robotSaid(chat, oversized)
            val sentDelivered = fake.sent.last().second
            assertEquals(MAX_OUTBOUND_BODY_LENGTH, sentDelivered.length)
            assertTrue(sentDelivered.endsWith("…"))

            // 1) Android trunca o texto entregue de 4000 chars para ~150 chars + "… Ler mais".
            val androidTruncated = sentDelivered.take(150) + "… Ler mais"
            val echoBatch = parse(
                styled(
                    "trunc-4000",
                    youSay(androidTruncated, clock - 2_000L),
                    clientSays("1", clock - 1_000L),
                ),
            )
            assertEquals(SendResult.Sent, processor().process(echoBatch))
            assertFalse("eco truncado da resposta >4000 chars não pode pausar", bindings.get(chat)!!.paused)

            // 2) Controle: fala própria do dono com >4096 chars começando igual continua pausando!
            val ownerChat = startChat("dono-5000-mesmo-prefixo")
            assertEquals(
                SendResult.Sent,
                processor().process(parse(styled("dono-5000-mesmo-prefixo", clientSays("oi", clock - 4_000L)))),
            )
            robotSaid(ownerChat, oversized)
            val ownerHuge = oversized + "M".repeat(600)
            val ownerBatch = parse(
                styled(
                    "dono-5000-mesmo-prefixo",
                    youSay(ownerHuge, clock - 2_000L),
                    clientSays("1", clock - 1_000L),
                ),
            )
            assertNull(processor().process(ownerBatch))
            assertTrue("fala própria >4096 chars do dono continua pausando", bindings.get(ownerChat)!!.paused)
        }

    @Test(timeout = 30_000)
    fun `with robot disabled, truncated echo does not pause conversation`() = runBlocking {
        val chat = startChat("trunc-off")
        robotSaid(chat, longServiceMenu)
        val truncatedEcho = longServiceMenu.take(90) + "… Ler mais"
        val batch = parse(styled("trunc-off", clientSays("oi", clock - 3_000L), youSay(truncatedEcho, clock - 2_000L)))

        processor { false }.process(batch)

        assertFalse("eco truncado com robô desligado não pausa", bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent(batch.events.single { it.own }.eventKey))
    }

    @Test(timeout = 30_000)
    fun `short owner speech or non-matching ellipsis pauses conversation for 1 hour`() = runBlocking {
        // (a) Fala curta do dono com "... Ler mais" (< 60 chars) -> pausa.
        val shortExpandChat = startChat("dono-curto-expand")
        robotSaid(shortExpandChat, plainLongText)
        val shortExpandBatch = parse(
            styled(
                "dono-curto-expand",
                clientSays("oi", clock - 3_000L),
                youSay(plainLongText.take(45) + "... Ler mais", clock - 2_000L),
                clientSays("1", clock - 1_000L),
            ),
        )
        assertNull(processor().process(shortExpandBatch))
        assertTrue("fala curta (<60) com '... Ler mais' deve pausar", bindings.get(shortExpandChat)!!.paused)
        assertTrue("pausa de 1h registra pausedAt > 0", bindings.get(shortExpandChat)!!.pausedAt > 0L)

        // (b) Fala do dono com "..." (< 120 chars, ex. 80 chars copiando o início) -> pausa.
        val shortEllipsisChat = startChat("dono-curto-ellipsis")
        robotSaid(shortEllipsisChat, plainLongText)
        val shortEllipsisBatch = parse(
            styled(
                "dono-curto-ellipsis",
                clientSays("oi", clock - 3_000L),
                youSay(plainLongText.take(80) + "...", clock - 2_000L),
                clientSays("1", clock - 1_000L),
            ),
        )
        assertNull(processor().process(shortEllipsisBatch))
        assertTrue("fala <120 chars com '...' deve pausar", bindings.get(shortEllipsisChat)!!.paused)

        // (c) Fala do dono >= 120 chars terminando em "..." mas conteúdo divergente -> pausa.
        val divergentChat = startChat("dono-divergente")
        robotSaid(divergentChat, plainLongText)
        val ownerDivergent =
            "Oi Maria, tudo bem? Olhei aqui na minha agenda pessoal e vou tentar encaixar o seu atendimento " +
                "amanhã bem cedinho se você puder vir às oito..."
        assertTrue(ownerDivergent.length >= 123)
        val divergentBatch = parse(
            styled(
                "dono-divergente",
                clientSays("oi", clock - 3_000L),
                youSay(ownerDivergent, clock - 2_000L),
                clientSays("1", clock - 1_000L),
            ),
        )
        assertNull(processor().process(divergentBatch))
        assertTrue("fala divergente >= 120 chars com '...' deve pausar", bindings.get(divergentChat)!!.paused)

        // (d) Prefixo longo (>= 120 chars) SEM marcador de truncamento -> pausa.
        val noMarkerChat = startChat("dono-sem-marcador")
        robotSaid(noMarkerChat, plainLongText)
        val noMarkerBatch = parse(
            styled(
                "dono-sem-marcador",
                clientSays("oi", clock - 3_000L),
                youSay(plainLongText.take(130), clock - 2_000L),
                clientSays("1", clock - 1_000L),
            ),
        )
        assertNull(processor().process(noMarkerBatch))
        assertTrue("prefixo sem marcador de truncamento deve pausar", bindings.get(noMarkerChat)!!.paused)

        // (e) Mensagem apenas PENDING na outbox (nunca enviada) truncada com "... Ler mais" -> pausa.
        val pendingChat = startChat("pendente-nao-eco")
        assertNotNull(db.dao().enqueue(OutboxEntity("never-sent", pendingChat, plainLongText, "never-sent", state = "PENDING")))
        val pendingBatch = parse(
            styled(
                "pendente-nao-eco",
                clientSays("oi", clock - 3_000L),
                youSay(plainLongText.take(90) + "... Ler mais", clock - 2_000L),
            ),
        )
        assertNull(processor().process(pendingBatch))
        assertTrue("linha PENDING nunca enviada não é eco", bindings.get(pendingChat)!!.paused)
    }
}
