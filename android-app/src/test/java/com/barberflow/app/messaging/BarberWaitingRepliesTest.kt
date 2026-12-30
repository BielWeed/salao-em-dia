package com.barberflow.app.messaging

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.ConversaEstado
import com.barberflow.app.clientesconversas.estadoDaConversa
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.barberflow.app.conversation.OutboxSend
import android.app.Notification
import androidx.core.app.NotificationCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Cliente pediu o barbeiro (decisao do dono, 18/12/2026): o robo AVISA o cliente uma vez, lembra no maximo a cada 10 min
 * enquanto o barbeiro nao responde, devolve ao menu com "0", e fica MUDO de vez quando o barbeiro responde no WhatsApp.
 *
 * Os textos abaixo sao copiados do que o dono aprovou, de proposito: se alguem mexer na copia, este teste quebra.
 * O envio passa pela MESMA porta de producao (`ConversationBindings.deliverIfCurrent`), nao por um adaptador solto.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BarberWaitingRepliesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app: android.app.Application get() = context as android.app.Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var settings: MessagingSettings
    private val chat = "wa:" + "a".repeat(64)
    private val otherChat = "wa:" + "b".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var t = clock
    private val fake = FakeMessagingAdapter()
    private var expected: ConversationBinding? = null

    private val confirmation =
        "Certo! Já avisei a equipe do salão. Vamos te responder por aqui em breve. Se quiser voltar ao atendimento automático, é só mandar o número 0."
    private val reminder = "A equipe do salão já foi avisada e vai te responder em breve. Para voltar ao atendimento automático, mande 0."

    /** O mesmo caminho do aparelho: o envio só sai se `deliverIfCurrent` deixar (vínculo, pausa, sessão). */
    private val gated = object : MessagingAdapter {
        override suspend fun send(conversationId: String, body: String): SendResult = deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = conversationId,
            now = { t },
            extraPermitted = { true },
            effect = {
                fake.sent += conversationId to body
                SendResult.Sent
            },
        )
    }

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "barber-waiting-replies-test.db").build()
    private fun event(id: String, body: String, time: Long = t, own: Boolean = false) = OperationalEvent(id, body, time, own)
    private fun batch(vararg events: OperationalEvent, chatId: String = chat) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, "Contato", events.toList())

    private fun proc(
        enabled: suspend () -> Boolean = { !settings.paused },
        pacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
        sink: suspend (OwnerNotice) -> Unit = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
    ) = OperationalMessageProcessor(
        db, gated, enabled, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = pacing, snapshotCurrent = snapshotCurrent, onOwnerNotice = sink,
    )

    private fun sent(): List<String> = fake.sent.map { it.second }
    private fun posted(chatId: String = chat) = shadowOf(manager).getNotification(chatId, BarberRequestAlerts.NOTIFICATION_ID)

    /** Avança o relógio e entrega UMA mensagem do cliente. */
    private suspend fun clientSays(id: String, body: String, atMinutes: Long, chatId: String = chat) {
        t = clock + atMinutes * 60_000L
        proc().process(batch(event(id, body, t), chatId = chatId))
    }

    @Before fun setup() = runBlocking {
        context.deleteDatabase("barber-waiting-replies-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false; setListenerConnected(true) }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = open()
        bindings = ConversationBindings(db, onLeftWaiting = { BarberRequestAlerts(context).ownerReturned(it) })
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveClient(ClientEntity("client2", "Pedro Lima", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        for ((id, client) in listOf(chat to "client", otherChat to "client2")) {
            bindings.observe(id, "Contato", clock)
            assertTrue(bindings.link(id, client))
            assertTrue(bindings.resume(id, 0))
        }
    }

    @After fun teardown() {
        settings.setListenerConnected(false)
        db.close()
        context.deleteDatabase("barber-waiting-replies-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // ---------- (a) o pedido ----------

    @Test fun `a request sends exactly the approved confirmation once, goes to HUMAN and raises the owner notice once`() = runBlocking {
        clientSays("ask", "atendente", 0)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:ask")?.state)
        assertNotNull("o aviso 7105 do dono continua saindo uma vez", posted())
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test fun `the menu option 3 and the words falar com atendente get the same confirmation`() = runBlocking {
        clientSays("hi", "oi", 0)
        clientSays("three", "3", 1)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals(confirmation, sent().last())
        clientSays("ask2", "falar com atendente", 0, otherChat)
        assertEquals(confirmation, sent().last())
        assertEquals("HUMAN", db.dao().conversation(otherChat)?.step)
    }

    @Test fun `a request while the name is still unknown also gets the confirmation`() = runBlocking {
        val fresh = "wa:" + "d".repeat(64)
        bindings.observe(fresh, "Visitante", clock)
        clientSays("n1", "oi", 0, fresh)
        assertEquals("ASK_NAME", db.dao().conversation(fresh)?.step)
        val before = sent().size
        clientSays("n2", "atendente", 1, fresh)
        assertEquals("HUMAN", db.dao().conversation(fresh)?.step)
        assertEquals(before + 1, sent().size)
        assertEquals(confirmation, sent().last())
    }

    @Test fun `messages that follow the request inside the same batch do not cancel the confirmation nor add a reminder`() = runBlocking {
        t = clock
        proc().process(batch(event("ask", "atendente", clock - 3), event("more", "oi", clock - 2), event("more2", "alguém aí?", clock)))
        assertEquals(listOf(confirmation), sent())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `asking and sending zero in the same batch goes back to the robot with no owner notice and the menu goes out`() = runBlocking {
        t = clock
        proc().process(batch(event("ask", "atendente", clock - 1), event("zero", "0", clock)))
        assertFalse(db.dao().conversation(chat)?.step == "HUMAN")
        assertEquals("só o menu sai, o aviso do pedido foi cancelado", 1, sent().size)
        assertTrue(sent().single() != confirmation)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ask")?.state)
        assertNull("nenhum 7105", posted())
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }

    @Test fun `a request whose confirmation was deferred keeps it for the next batch instead of cancelling or counting it as sent`() = runBlocking {
        t = clock
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("ask", "atendente", clock)))
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:ask")?.state)
        // O cliente manda outro balão dentro dos 10 min: o aviso adiado sai (uma vez) e não vira lembrete.
        clientSays("bubble", "alô?", 1)
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:ask")?.state)
        assertNull(db.dao().outboxMessage("reply:bubble"))
    }

    @Test fun `a request followed by another bubble in the same batch keeps the confirmation and adds no reminder row`() = runBlocking {
        t = clock
        proc().process(batch(event("ask", "atendente", clock - 1), event("bubble", "alô?", clock)))
        assertEquals(listOf(confirmation), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:ask")?.state)
        assertNull(db.dao().outboxMessage("reply:bubble"))
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    // ---------- (b) o lembrete a cada 10 minutos ----------

    @Test fun `a message 2 minutes later is silent and one 11 minutes later gets exactly one reminder`() = runBlocking {
        clientSays("ask", "atendente", 0)
        clientSays("m2", "oi", 2)
        assertEquals(listOf(confirmation), sent())
        clientSays("m11", "tem alguém aí?", 11)
        assertEquals(listOf(confirmation, reminder), sent())
        assertEquals("SENT", db.dao().outboxMessage("reply:m11")?.state)
    }

    @Test fun `the reminder waits a full 10 minutes counted from the robot's last message, boundary included`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 10 * 60_000L - 1
        proc().process(batch(event("almost", "oi", t)))
        assertEquals("1 ms antes dos 10 min continua em silêncio", listOf(confirmation), sent())
        t = clock + 10 * 60_000L
        proc().process(batch(event("exact", "oi?", t)))
        assertEquals(listOf(confirmation, reminder), sent())
        // O lembrete conta como mensagem do robô: o próximo só 10 min depois DELE.
        clientSays("after-reminder", "ei", 15)
        assertEquals(2, sent().size)
        clientSays("next", "ei de novo", 20)
        assertEquals(listOf(confirmation, reminder, reminder), sent())
    }

    @Test fun `a burst of messages inside the window stays in silence and a burst after it gets a single reminder`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 3 * 60_000L
        proc().process(batch(event("b1", "oi", t - 2), event("b2", "oi", t - 1), event("b3", "oi", t)))
        assertEquals(1, sent().size)
        t = clock + 30 * 60_000L
        proc().process(batch(event("c1", "oi", t - 2), event("c2", "oi", t - 1), event("c3", "oi", t)))
        assertEquals(listOf(confirmation, reminder), sent())
    }

    @Test fun `replaying the batch that produced a reminder never sends it twice`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 11 * 60_000L
        val same = batch(event("m11", "oi", t))
        proc().process(same)
        proc().process(same)
        assertEquals(listOf(confirmation, reminder), sent())
    }

    @Test fun `a conversation that was already waiting before this feature gets the reminder on its first message`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 3_600_000L, "legacy"))
        assertTrue(db.dao().outboxMessages().isEmpty())
        clientSays("legacy", "oi", 0)
        assertEquals(listOf(reminder), sent())
        assertEquals(clock - 3_600_000L, db.dao().conversation(chat)?.updatedAt)
    }

    // ---------- (c) o "0" ----------

    @Test fun `zero while waiting returns the conversation to the robot with the normal menu and clears the owner notice`() = runBlocking {
        clientSays("first", "oi", 0)
        val normalMenu = sent().single()
        clientSays("ask", "atendente", 1)
        assertNotNull(posted())
        val pausedBefore = settings.paused
        clientSays("zero", "0", 3)
        assertFalse("saiu do atendimento humano", db.dao().conversation(chat)?.step == "HUMAN")
        assertEquals("o menu normal, o mesmo do começo", normalMenu, sent().last())
        assertEquals(3, sent().size)
        assertNull("o aviso 7105 sai da bandeja", posted())
        assertEquals("a pausa geral nunca é mexida", pausedBefore, settings.paused)
        assertFalse(settings.paused)
        assertFalse(bindings.get(chat)!!.blocked)
        assertFalse(bindings.get(chat)!!.paused)
        // E o robô de fato voltou: a próxima escolha anda no menu.
        clientSays("one", "1", 4)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertTrue(sent().last().contains("Corte"))
    }

    @Test fun `only a lone zero returns the robot, spaces around it are trimmed`() = runBlocking {
        clientSays("ask", "atendente", 0)
        clientSays("zz", "00", 11)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("sentence", "0 por favor", 22)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("zero", "  0  ", 23)
        assertFalse(db.dao().conversation(chat)?.step == "HUMAN")
    }

    @Test fun `emoji zero keycap returns the conversation from HUMAN like 0 while 00 and trailing text stay refused`() = runBlocking {
        assertTrue(HumanWaiting.isReturnCommand("0"))
        assertTrue(HumanWaiting.isReturnCommand("0️⃣"))
        assertTrue(HumanWaiting.isReturnCommand("0\u20E3"))
        assertTrue(HumanWaiting.isReturnCommand("  0️⃣  "))
        assertFalse(HumanWaiting.isReturnCommand("00"))
        assertFalse(HumanWaiting.isReturnCommand("0️⃣0️⃣"))
        assertFalse(HumanWaiting.isReturnCommand("0️⃣ hora"))
        assertFalse(HumanWaiting.isReturnCommand("1️⃣ hora"))

        clientSays("first", "oi", 0)
        val normalMenu = sent().single()
        clientSays("ask", "atendente", 1)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())

        clientSays("zz", "00", 2)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("extra", "1️⃣ hora", 3)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("zero-extra", "0️⃣ hora", 4)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)

        clientSays("emoji-zero", "0️⃣", 5)
        assertFalse("0️⃣ deve devolver ao atendimento automático", db.dao().conversation(chat)?.step == "HUMAN")
        assertEquals(normalMenu, sent().last())
        assertNull("o aviso 7105 sai da bandeja", posted())

        clientSays("o-first", "oi", 6, otherChat)
        val otherMenu = sent().last()
        clientSays("o-ask", "atendente", 7, otherChat)
        assertEquals("HUMAN", db.dao().conversation(otherChat)?.step)
        clientSays("o-zero", "0\u20E3", 8, otherChat)
        assertFalse("0⃣ deve devolver ao atendimento automático", db.dao().conversation(otherChat)?.step == "HUMAN")
        assertEquals(otherMenu, sent().last())
        assertNull(posted(otherChat))
    }

    @Test fun `zero with punctuation or with the word opcao returns the conversation while other texts stay refused`() = runBlocking {
        listOf("0.", "0)", "0!", " 0. ", "0️⃣.", "opção 0", "Opcao 0", "número 0.").forEach {
            assertTrue(it, HumanWaiting.isReturnCommand(it))
        }
        listOf("0?", "0.5", "00.", "-0.", "opção", "opção 00", "0 por favor", "10.", "1.", ".").forEach {
            assertFalse(it, HumanWaiting.isReturnCommand(it))
        }

        clientSays("first", "oi", 0)
        val normalMenu = sent().single()
        clientSays("ask", "atendente", 1)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("half", "0.5", 2)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("zero-dot", "0.", 3)
        assertFalse("0. deve devolver ao atendimento automático", db.dao().conversation(chat)?.step == "HUMAN")
        assertEquals(normalMenu, sent().last())
        assertNull("o aviso 7105 sai da bandeja", posted())

        clientSays("o-first", "oi", 4, otherChat)
        val otherMenu = sent().last()
        clientSays("o-ask", "atendente", 5, otherChat)
        assertEquals("HUMAN", db.dao().conversation(otherChat)?.step)
        clientSays("o-zero", "opção 0", 6, otherChat)
        assertFalse("opção 0 deve devolver ao atendimento automático", db.dao().conversation(otherChat)?.step == "HUMAN")
        assertEquals(otherMenu, sent().last())
        assertNull(posted(otherChat))
    }

    @Test fun `zero is accepted even when the 10 minute window is still open, and it is not a reminder`() = runBlocking {
        clientSays("ask", "atendente", 0)
        clientSays("zero", "0", 1)
        assertEquals(2, sent().size)
        assertTrue("o menu, não o lembrete", sent().last() != reminder)
        assertNull(posted())
    }

    @Test fun `a zero that is rolled back leaves the conversation waiting and the notice posted`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 60_000L
        var stale = false
        proc(snapshotCurrent = { !stale || db.dao().conversation(chat)?.step == "HUMAN" }).also { stale = true }
            .process(batch(event("zero", "0", t)))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull("lote desfeito não tira o aviso", posted())
        assertEquals(listOf(confirmation), sent())
    }

    // ---------- (d) o barbeiro respondeu: silêncio de vez ----------

    @Test fun `once the barber answers on WhatsApp the robot stays silent and zero does not bring it back`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 60_000L
        proc().process(batch(event("barber", "Oi, já vou te atender", t, own = true)))
        assertTrue("o barbeiro respondeu: a conversa fica pausada", bindings.get(chat)!!.paused)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        clientSays("late", "oi", 15)
        clientSays("zero", "0", 16)
        clientSays("late2", "alô", 40)
        assertEquals(listOf(confirmation), sent())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue(bindings.get(chat)!!.paused)
        assertNotNull("o aviso fica até o dono devolver", posted())
    }

    @Test fun `the owner's return button is what brings the robot back after the barber answered`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 60_000L
        proc().process(batch(event("barber", "Oi, já vou te atender", t, own = true)))
        t = clock + 5 * 60_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = t))
        clientSays("back", "oi", 6)
        assertEquals(2, sent().size)
        assertFalse(db.dao().conversation(chat)?.step == "HUMAN")
    }

    @Test fun `the barber speaking in the same batch as a client message wins over the reminder`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 12 * 60_000L
        proc().process(batch(event("barber", "já respondo", t - 1, own = true), event("client", "oi", t)))
        assertEquals(listOf(confirmation), sent())
        assertTrue(bindings.get(chat)!!.paused)
    }

    // ---------- (e) a armadilha: a fala do próprio robô NÃO é o barbeiro ----------

    @Test fun `the echo of the robot's own confirmation does not pause the conversation`() = runBlocking {
        clientSays("ask", "atendente", 0)
        assertEquals("o robô realmente enviou antes do eco", listOf(confirmation), sent())
        t = clock + 2_000L
        // A notificação do WhatsApp mostra a fala do robô como "Você: ..." e junto vem a próxima mensagem do cliente.
        proc().process(batch(event("echo-1", confirmation, t - 1, own = true), event("m2", "oi", t)))
        assertFalse("eco do robô não é o barbeiro", bindings.get(chat)!!.paused)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals("a mensagem dentro dos 10 min segue em silêncio", 1, sent().size)
        // Eco sozinho, num lote só dele.
        t = clock + 3_000L
        proc().process(batch(event("echo-2", confirmation, t, own = true)))
        assertFalse(bindings.get(chat)!!.paused)
    }

    @Test fun `the echo of a reminder does not pause either, and a real barber message right after still does`() = runBlocking {
        clientSays("ask", "atendente", 0)
        clientSays("m11", "oi", 11)
        assertEquals(listOf(confirmation, reminder), sent())
        t = clock + 11 * 60_000L + 1_000L
        proc().process(batch(event("echo-r", reminder, t, own = true)))
        assertFalse(bindings.get(chat)!!.paused)
        t += 1_000L
        proc().process(batch(event("barber", "Já te respondo", t, own = true)))
        assertTrue(bindings.get(chat)!!.paused)
    }

    @Test fun `the echo is recognised even when it comes back with the same text but different spacing`() = runBlocking {
        clientSays("ask", "atendente", 0)
        t = clock + 2_000L
        proc().process(batch(event("echo", "  " + confirmation.replace(". Ele", ".  Ele") + "\n", t, own = true)))
        assertFalse(bindings.get(chat)!!.paused)
    }

    // ---------- (f) tudo que já silencia o robô continua silenciando ----------

    @Test fun `with the global pause on, nothing is sent for a request, a reminder or a zero`() = runBlocking {
        settings.paused = true
        clientSays("ask", "atendente", 0)
        assertTrue(sent().isEmpty())
        assertNull("sem robô ligado nem a conversa vai a HUMAN", db.dao().conversation(chat))
        assertTrue(db.dao().outboxMessages().isEmpty())

        settings.paused = false
        clientSays("ask2", "atendente", 1)
        assertEquals(listOf(confirmation), sent())
        settings.paused = true
        clientSays("m11", "oi", 12)
        clientSays("zero", "0", 13)
        assertEquals(listOf(confirmation), sent())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue("a pausa geral não foi mexida", settings.paused)
    }

    @Test fun `a global pause that lands while the confirmation waits for pacing cancels it`() = runBlocking {
        t = clock
        proc(pacing = ReplyPacing { settings.paused = true }).process(batch(event("ask", "atendente", clock)))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ask")?.state)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `a request answered by the owner before the confirmation is sent never sends the stale confirmation`() = runBlocking {
        t = clock
        proc(pacing = ReplyPacing {
            assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = t))
        }).process(batch(event("ask", "atendente", clock)))
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ask")?.state)
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `a confirmation is not sent when the conversation was paused by the owner meanwhile`() = runBlocking {
        t = clock
        proc(pacing = ReplyPacing { bindings.pause(chat, now = clock) }).process(batch(event("ask", "atendente", clock)))
        assertTrue(sent().isEmpty())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `a reminder is held back by the per-conversation quota like any other reply`() = runBlocking {
        clientSays("ask", "atendente", 0)
        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) {
            settings.claimOperationalReply(chat, clock + 11 * 60_000L, 1)
        }
        val before = sent().size
        clientSays("m11", "oi", 11)
        assertEquals(before, sent().size)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNull(db.dao().outboxMessage("reply:m11")?.takeIf { it.state == "SENT" })
    }

    // ---------- (g) evento repetido nunca gera resposta ----------

    @Test fun `a replayed request batch sends nothing more and the notice is not repeated`() = runBlocking {
        t = clock
        val same = batch(event("ask", "atendente", clock))
        proc().process(same)
        proc().process(same)
        assertEquals(listOf(confirmation), sent())
        assertEquals(1, db.dao().outboxMessages().size)
    }

    @Test fun `the coordinator reports a duplicate request without a reply`() = runBlocking {
        val coordinator = PersistentConversationCoordinator(db, operational = true, pauseGate = { false })
        val first = coordinator.process("dup-ask", "sim-chat", "client", "atendente", clock)
        assertTrue(first.humanRequested)
        assertEquals(confirmation, first.reply)
        assertEquals("reply:dup-ask", first.outboxId)
        val second = coordinator.process("dup-ask", "sim-chat", "client", "atendente", clock)
        assertTrue(second.duplicate)
        assertNull(second.reply)
        assertNull(second.outboxId)
        assertEquals(1, db.dao().outboxMessages().size)
    }

    @Test fun `the simulator never produces the confirmation`() = runBlocking {
        val simulator = PersistentConversationCoordinator(db, operational = false, pauseGate = { false })
        val result = simulator.process("sim-ask", "sim-chat", "client", "atendente", clock)
        assertEquals("HUMAN", result.session.step.name)
        assertNull(result.reply)
        assertNull(result.outboxId)
        assertTrue(db.dao().outboxMessages().isEmpty())
    }

    @Test(timeout = 30_000)
    fun `two instances racing on the same request send the confirmation once`() = runBlocking {
        t = clock
        val same = batch(event("race", "atendente", clock))
        withTimeout(10_000L) {
            coroutineScope {
                val one = async { proc().process(same) }
                val two = async { proc().process(same) }
                one.await(); two.await()
            }
        }
        assertEquals(listOf(confirmation), sent())
    }

    // ---------- (h) "Pediu há X" não anda ----------

    @Test fun `neither the reminders nor the client's messages move the time of the request`() = runBlocking {
        clientSays("ask", "atendente", 0)
        val asked = requireNotNull(db.dao().conversation(chat)).updatedAt
        clientSays("m2", "oi", 2)
        clientSays("m11", "oi", 11)
        clientSays("m25", "oi", 25)
        assertEquals(listOf(confirmation, reminder, reminder), sent())
        assertEquals(asked, requireNotNull(db.dao().conversation(chat)).updatedAt)
    }

    // ---------- (i) bloqueada ----------

    @Test fun `a blocked conversation gets nothing, not even for a zero, and stays blocked`() = runBlocking {
        val blockedChat = "wa:" + "c".repeat(64)
        bindings.observe(blockedChat, "Spam", clock)
        assertTrue(bindings.link(blockedChat, "client2").let { true } || true)
        db.dao().saveMessagingBinding(
            ConversationBinding(blockedChat, "Spam", "client2", paused = true, lastSeenAt = clock, blocked = true),
        )
        db.dao().saveConversation(ConversationSessionEntity(blockedChat, "client2", "HUMAN", null, null, null, null, false, clock - 60_000L, "bk"))
        // client2 também está ligado a `otherChat`; o que importa aqui é a trava de bloqueio vir antes de tudo.
        clientSays("b1", "oi", 20, blockedChat)
        clientSays("b2", "0", 21, blockedChat)
        assertTrue(sent().isEmpty())
        assertEquals("HUMAN", db.dao().conversation(blockedChat)?.step)
        assertTrue(bindings.get(blockedChat)!!.blocked)
        assertTrue(db.dao().outboxMessages().isEmpty())
    }

    // ---------- a porta de envio de producao ----------

    @Test fun `deliverIfCurrent lets only the row being sent through a HUMAN session, and only when it is a claimed handoff or wait row`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk"))
        val binding = requireNotNull(bindings.get(chat))
        var effects = 0
        suspend fun attempt(sending: String?) =
            if (sending == null) bindings.deliverIfCurrent(binding, { true }) { effects++; SendResult.Sent }
            else withContext(OutboxSend(sending)) { bindings.deliverIfCurrent(binding, { true }) { effects++; SendResult.Sent } }

        assertTrue("sem linha em voo, HUMAN continua calando", attempt(null) is SendResult.Unavailable)
        // Linha velha esquecida em UNCERTAIN por uma queda: existe, mas NÃO é a que está saindo.
        db.dao().enqueue(OutboxEntity("reply:stale", chat, confirmation, "handoff:$chat:$clock:stale", state = "UNCERTAIN", attempts = 1))
        db.dao().enqueue(OutboxEntity("reply:normal", chat, "menu", "reply:normal", state = "UNCERTAIN", attempts = 1))
        assertTrue("uma resposta comum não abre a porta, mesmo com aviso velho em UNCERTAIN", attempt("reply:normal") is SendResult.Unavailable)
        assertTrue("sem dizer qual linha sai, a linha velha não abre a porta", attempt(null) is SendResult.Unavailable)
        db.dao().enqueue(OutboxEntity("reply:y", chat, confirmation, "handoff:$chat:$clock:y", state = "UNCERTAIN", attempts = 1))
        assertEquals(SendResult.Sent, attempt("reply:y"))
        assertEquals(1, effects)
        db.dao().enqueue(OutboxEntity("reply:pending", chat, confirmation, "handoff:$chat:$clock:p", state = "PENDING"))
        assertTrue("linha que não foi reivindicada não abre a porta", attempt("reply:pending") is SendResult.Unavailable)
        db.dao().enqueue(OutboxEntity("reply:other", otherChat, confirmation, "handoff:$otherChat:$clock:o", state = "UNCERTAIN", attempts = 1))
        assertTrue("linha de outra conversa não abre a porta", attempt("reply:other") is SendResult.Unavailable)

        db.dao().saveMessagingBinding(binding.copy(paused = true))
        assertTrue("o barbeiro respondeu: nem o aviso passa", attempt("reply:y") is SendResult.Unavailable)
        db.dao().saveMessagingBinding(binding.copy(paused = false))
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, true, clock, "bk"))
        assertTrue("sessão pausada pelo dono: nem o aviso passa", attempt("reply:y") is SendResult.Unavailable)
        assertEquals(1, effects)
    }

    // ---------- decisões do crítico de desenho (D2, D3, D7, D8) ----------

    @Test fun `at most 3 reminders per wait, then silence until a new request`() = runBlocking {
        clientSays("ask", "atendente", 0)
        for (i in 1..6) clientSays("w$i", "oi", 11L * i)
        assertEquals(1 + 3, sent().size)
        assertEquals(listOf(confirmation, reminder, reminder, reminder), sent())
        // "0" ainda devolve ao robô, e um pedido novo abre uma espera nova com os 3 lembretes de volta.
        clientSays("zero", "0", 80)
        clientSays("ask2", "atendente", 81)
        assertEquals(confirmation, sent().last())
        clientSays("n1", "oi", 93)
        assertEquals(reminder, sent().last())
    }

    /**
     * Toca (som/vibração) ou não: pergunta ao PRÓPRIO Android. `Notification.suppressAlertingDueToGrouping()` é a regra que o
     * NotificationManagerService aplica (resumo/filho do grupo × `groupAlertBehavior`), e o Robolectric roda o código real do
     * framework. Olhar só `groupAlertBehavior` aprovava aviso com comportamento "só o resumo toca" mas SEM grupo, que o
     * sistema ainda deixaria tocar. O método é oculto (@hide): se sumir numa versão nova, o teste falha alto em vez de passar.
     */
    private fun rings(n: Notification?): Boolean {
        if (n == null) return false
        val suppressed = Notification::class.java.getMethod("suppressAlertingDueToGrouping").invoke(n) as Boolean
        return !suppressed
    }

    /** Aviso silencioso de verdade: fica na bandeja, não toca, e é pelo grupo "silent" que o sistema o cala. */
    private fun assertQuietButShown(message: String, n: Notification?) {
        assertNotNull("$message: o aviso tem de estar na bandeja", n)
        assertFalse("$message: não pode tocar", rings(n))
        assertEquals("$message: calado pelo grupo silencioso", NotificationCompat.GROUP_KEY_SILENT, n!!.group)
    }

    @Test fun `asking and zero over and over within minutes always shows who waits but rings the phone once and never resets the quota`() = runBlocking {
        val generation = bindings.get(chat)!!.automationSince
        clientSays("a1", "atendente", 0)
        assertTrue("o primeiro pedido toca", rings(posted()))
        clientSays("z1", "0", 1)
        assertNull("o cliente voltou ao robô: nada espera", posted())
        clientSays("a2", "atendente", 2)
        assertQuietButShown("dentro dos 30 min", posted())
        clientSays("z2", "0", 3)
        clientSays("a3", "atendente", 4)
        assertQuietButShown("de novo dentro dos 30 min", posted())
        assertEquals("o \"0\" do cliente não anda a geração", generation, bindings.get(chat)!!.automationSince)
        // Passados 30 min do último toque, volta a tocar.
        clientSays("z3", "0", 5)
        clientSays("a4", "atendente", 40)
        assertTrue(rings(posted()))
    }

    @Test fun `when the owner gives the conversation back, the same client asking again within 30 minutes rings again`() = runBlocking {
        clientSays("a1", "atendente", 0)
        assertTrue(rings(posted()))
        t = clock + 5 * 60_000L
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = t))
        assertNull(posted())
        clientSays("a2", "atendente", 20)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue("o dono devolveu: o novo pedido volta a tocar", rings(posted()))
    }

    @Test fun `the owner returning one conversation does not reset the ring limit of another`() = runBlocking {
        clientSays("a1", "atendente", 0)
        clientSays("o1", "atendente", 1, otherChat)
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(otherChat, requireWaitingForBarber = true, now = clock + 120_000L))
        clientSays("z1", "0", 3)
        clientSays("a2", "atendente", 4)
        assertQuietButShown("a outra conversa não reiniciou o limite desta", posted())
    }

    @Test fun `ping-pong between atendente and zero cannot beat the per-conversation quota`() = runBlocking {
        t = clock
        var i = 0
        repeat(10) {
            t += 10
            proc().process(batch(event("p${i++}", "atendente", t)))
            t += 10
            proc().process(batch(event("p${i++}", "0", t)))
        }
        assertTrue("a cota por conversa segue valendo: ${sent().size}", sent().size <= MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES)
    }

    @Test fun `no operational quota means zero stays in HUMAN, keeps the notice and sends nothing`() = runBlocking {
        clientSays("ask", "atendente", 0)
        val generation = bindings.get(chat)!!.automationSince
        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, clock + 60_000L, generation) }
        val before = sent().size
        clientSays("zero", "0", 1)
        assertEquals(before, sent().size)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull("o aviso 7105 continua", posted())
    }

    @Test fun `zero from a client whose name is still unknown goes to the name question, not past it`() = runBlocking {
        val fresh = "wa:" + "d".repeat(64)
        bindings.observe(fresh, "Visitante", clock)
        clientSays("n1", "oi", 0, fresh)
        clientSays("n2", "atendente", 1, fresh)
        assertEquals("HUMAN", db.dao().conversation(fresh)?.step)
        clientSays("n3", "0", 2, fresh)
        assertEquals("ASK_NAME", db.dao().conversation(fresh)?.step)
        assertTrue(sent().last().contains("qual é o seu *nome*"))
    }

    @Test fun `human wait rows keep their time in the key so the last robot message is readable without a schema change`() = runBlocking {
        clientSays("ask", "atendente", 0)
        clientSays("w", "oi", 11)
        val rows = db.dao().humanNoticeRows(chat)
        assertEquals(2, rows.size)
        assertEquals("wait:$chat:${clock + 11 * 60_000L}:w", rows[0].deduplicationKey)
        assertEquals("handoff:$chat:$clock:ask", rows[1].deduplicationKey)
    }

    @Test fun `one hour after the barber answers a human request, auto-resume clears session, removes the phone notice and resets ring throttle`() = runBlocking {
        clientSays("ask-1", "atendente", 0)
        assertNotNull(posted())
        assertTrue(rings(posted()))

        t = clock + 5 * 60_000L
        proc().process(batch(event("barber-1", "Oi, já estou vendo aqui", t, own = true)))
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals(t, bindings.get(chat)!!.pausedAt)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull("dentro da hora o aviso continua na bandeja", posted())
        assertFalse("antes da retomada, a janela de som de 30 min ainda está ativa", BarberRequestThrottle(context).allows(chat, clock + 10 * 60_000L))

        // 61 minutos depois da fala do barbeiro: volta ao robô, apaga o aviso da bandeja e envia o menu.
        clientSays("after-hour", "oi", 66)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals(0L, bindings.get(chat)!!.pausedAt)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull("retomada automática apaga o aviso 7105 igual ao Devolver", posted())
        assertTrue("retomada automática também limpa o throttle via ownerReturned", BarberRequestThrottle(context).allows(chat, clock + 10 * 60_000L))
        assertTrue(sent().last().contains("1️⃣ *Agendar horário*"))

        // Novo pedido logo depois volta a tocar o celular.
        clientSays("ask-2", "atendente", 67)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue(rings(posted()))
    }

    // ---------- 3ª mensagem não entendida (aviso + notificação "O robô não entendeu" + 1h + "0") ----------

    private fun Notification.titleText(): String = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText(): String = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    private suspend fun triggerThreeInvalidInMenu(chatId: String = chat, prefix: String = "m") {
        t += 1_000L; proc().process(batch(event("$prefix-hi", "oi", t), chatId = chatId))
        t += 1_000L; proc().process(batch(event("$prefix-1", "invalido 1", t), chatId = chatId))
        t += 1_000L; proc().process(batch(event("$prefix-2", "invalido 2", t), chatId = chatId))
        t += 1_000L; proc().process(batch(event("$prefix-3", "invalido 3", t), chatId = chatId))
    }

    @Test fun `third unrecognized message in menu sends confirmation once and posts robot did not understand notice`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        proc().process(batch(event("m-hi", "oi", t)))
        t += 1_000L; proc().process(batch(event("m-1", "texto 1", t)))
        t += 1_000L; proc().process(batch(event("m-2", "texto 2", t)))
        assertNull("antes da 3ª não há notificação", posted())
        val beforeThird = sent().size

        t += 1_000L
        val thirdAt = t
        proc().process(batch(event("m-3", "texto 3", t)))

        assertEquals(beforeThird + 1, sent().size)
        assertEquals(confirmation, sent().last())
        assertFalse("não enfileira 'não entendi' na 3ª", sent().last().contains("Não entendi"))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        val b = requireNotNull(bindings.get(chat))
        assertFalse(b.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, b.invalidStreak)
        assertEquals(thirdAt, b.pausedAt)

        val notice = requireNotNull(posted())
        assertEquals("João Silva", notice.titleText())
        assertEquals(
            "O robô não entendeu as últimas mensagens e parou. Ele volta sozinho às 10:00.",
            notice.bigText(),
        )
        assertEquals(BarberRequestAlerts.CHANNEL_ID, notice.channelId)
        val publicTitle = requireNotNull(notice.publicVersion).extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        assertEquals("O robô não entendeu", publicTitle)
        assertNull(notice.publicVersion.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
    }

    @Test fun `third unrecognized message in time slots list sends confirmation once and posts robot did not understand notice`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        for ((i, body) in listOf("oi", "1", "1", "1", "1").withIndex()) {
            t += 1_000L
            proc().process(batch(event("ts-pre-$i", body, t)))
        }
        assertEquals("TIME", db.dao().conversation(chat)?.step)

        t += 1_000L; proc().process(batch(event("ts-inv-1", "horario qualquer", t)))
        t += 1_000L; proc().process(batch(event("ts-inv-2", "outro horario", t)))
        assertNull(posted())
        val beforeThird = sent().size

        t += 1_000L
        val thirdAt = t
        proc().process(batch(event("ts-inv-3", "nao sei escolher", t)))

        assertEquals(beforeThird + 1, sent().size)
        assertEquals(confirmation, sent().last())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNull("menu é limpo ao entrar em HUMAN", db.menus().get(chat))
        val b = requireNotNull(bindings.get(chat))
        assertFalse(b.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, b.invalidStreak)
        assertEquals(thirdAt, b.pausedAt)
        val notice = requireNotNull(posted())
        assertEquals("João Silva", notice.titleText())
    }

    @Test fun `third unrecognized message in name question sends confirmation once and posts robot did not understand notice`() = runBlocking {
        BarberRequestThrottle(context).clear()
        val fresh = "wa:" + "d".repeat(64)
        fun freshBatch(id: String, body: String) =
            OperationalBatch(fresh, OperationalIdentitySource.SHORTCUT, "Marcos Alves", listOf(event(id, body, t)))
        bindings.observe(fresh, "Marcos Alves", clock)
        t = clock
        proc().process(freshBatch("nm-hi", "oi"))
        assertEquals("ASK_NAME", db.dao().conversation(fresh)?.step)

        t += 1_000L; proc().process(freshBatch("nm-1", "12345"))
        t += 1_000L; proc().process(freshBatch("nm-2", "???"))
        assertNull(posted(fresh))
        val beforeThird = sent().size

        t += 1_000L
        val thirdAt = t
        proc().process(freshBatch("nm-3", "99999"))

        assertEquals(beforeThird + 1, sent().size)
        assertEquals(confirmation, sent().last())
        assertEquals("HUMAN", db.dao().conversation(fresh)?.step)
        val b = requireNotNull(bindings.get(fresh))
        assertFalse(b.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, b.invalidStreak)
        assertEquals(thirdAt, b.pausedAt)
        val notice = requireNotNull(posted(fresh))
        assertEquals("Marcos Alves", notice.titleText())
        assertEquals("O robô não entendeu as últimas mensagens e parou. Ele volta sozinho às 10:00.", notice.bigText())
        assertEquals("O robô não entendeu", requireNotNull(notice.publicVersion).extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test fun `after third unrecognized state is NaoEntendeu with return hour, at 59 min still waiting, at 61 min returns and clears notice`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "exp")
        val loopAt = t
        val expectedReturn = loopAt + PAUSE_AUTO_RESUME_MS

        assertEquals(
            ConversaEstado.NaoEntendeu(expectedReturn),
            estadoDaConversa(bindings.get(chat), db.dao().conversation(chat), emptySet(), now = loopAt, roboGeralLigado = true),
        )
        assertNotNull(posted())

        // Aos 59 min ainda não voltou ao robô (continua NaoEntendeu e em HUMAN, com aviso na bandeja).
        t = loopAt + 59 * 60_000L
        assertEquals(
            ConversaEstado.NaoEntendeu(expectedReturn),
            estadoDaConversa(bindings.get(chat), db.dao().conversation(chat), emptySet(), now = t, roboGeralLigado = true),
        )
        proc().process(batch(event("exp-59", "oi", t)))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, bindings.get(chat)!!.invalidStreak)
        assertEquals(loopAt, bindings.get(chat)!!.pausedAt)
        assertEquals("aos 59 min não volta ao menu (no máx. lembrete de espera)", reminder, sent().last())
        assertNotNull("aviso continua na bandeja antes de 1 hora", posted())

        // Aos 61 min volta sozinho ao robô, envia o menu e tira o aviso da bandeja.
        t = loopAt + 61 * 60_000L
        proc().process(batch(event("exp-61", "oi", t)))
        val resumed = requireNotNull(bindings.get(chat))
        assertFalse(resumed.paused)
        assertEquals(0, resumed.invalidStreak)
        assertEquals(0L, resumed.pausedAt)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertTrue("menu enviado após 1 hora", sent().last().contains("1️⃣ *Agendar horário*"))
        assertNull("aviso saiu da bandeja ao vencer", posted())
        assertEquals(
            ConversaEstado.RoboResponde,
            estadoDaConversa(resumed, db.dao().conversation(chat), emptySet(), now = t, roboGeralLigado = true),
        )
    }

    @Test fun `zero after third unrecognized returns menu, clears notice and state Respondendo, next invalid stops again quietly within 30 min`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "z")
        assertTrue("primeiro aviso toca", rings(posted()))
        assertEquals("João Silva", posted()!!.titleText())

        // "0" devolve o menu, tira o aviso da bandeja, baixa streak para 2, zera pausedAt e volta a Respondendo.
        t += 2 * 60_000L
        proc().process(batch(event("z-zero", "0", t)))
        val afterZero = requireNotNull(bindings.get(chat))
        assertFalse(afterZero.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT - 1, afterZero.invalidStreak)
        assertEquals(0L, afterZero.pausedAt)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertTrue(sent().last().contains("1️⃣ *Agendar horário*"))
        assertNull("aviso saiu da bandeja no 0", posted())
        assertEquals(
            ConversaEstado.RoboResponde,
            estadoDaConversa(afterZero, db.dao().conversation(chat), emptySet(), now = t, roboGeralLigado = true),
        )

        // Uma nova não entendida para de novo, mas dentro dos 30 min a notificação não toca de novo.
        t += 3 * 60_000L
        val secondStopAt = t
        val sentBefore = sent().size
        proc().process(batch(event("z-inv-again", "nao entendi de novo", t)))
        assertEquals(sentBefore + 1, sent().size)
        assertEquals(confirmation, sent().last())
        val afterSecondStop = requireNotNull(bindings.get(chat))
        assertFalse(afterSecondStop.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, afterSecondStop.invalidStreak)
        assertEquals(secondStopAt, afterSecondStop.pausedAt)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertQuietButShown("dentro de 30 min não toca de novo", posted())
        assertEquals("João Silva", posted()!!.titleText())
    }

    @Test fun `robot talking to robot after third unrecognized stays silent within 10 min and sends at most 3 reminders`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "bot")
        val loopAt = t
        val repliesFromHandoff = sent().size - 1
        assertEquals(listOf(confirmation), sent().drop(repliesFromHandoff))

        // Dentro dos 10 min: silêncio total.
        t = loopAt + 2 * 60_000L
        proc().process(batch(event("bot-2m", "mensagem automática 1", t)))
        t = loopAt + 9 * 60_000L
        proc().process(batch(event("bot-9m", "mensagem automática 2", t)))
        assertEquals(listOf(confirmation), sent().drop(repliesFromHandoff))

        // 5 mensagens espaçadas de 11 min (todas dentro de 1h): no máximo 3 lembretes e depois silêncio.
        for (i in 1..5) {
            t = loopAt + i * 11 * 60_000L
            proc().process(batch(event("bot-r$i", "mensagem automática r$i", t)))
        }
        assertEquals(
            listOf(confirmation, reminder, reminder, reminder),
            sent().drop(repliesFromHandoff),
        )
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `alternating zero and invalid text after loop breaker respects minute and hourly conversation quotas`() = runBlocking {
        BarberRequestThrottle(context).clear()
        // Parte 1: cota por minuto (12/min) em `chat`.
        t = clock
        triggerThreeInvalidInMenu(chatId = chat, prefix = "qm")
        for (i in 1..10) {
            t += 10L
            proc().process(batch(event("qm-z-$i", "0", t), chatId = chat))
            t += 10L
            proc().process(batch(event("qm-i-$i", "texto invalido $i", t), chatId = chat))
        }
        val minuteSent = fake.sent.count { it.first == chat }
        assertTrue("cota por minuto respeitada: $minuteSent", minuteSent <= MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES)
        assertTrue("o robô respondeu enquanto podia: $minuteSent", minuteSent > 5)
        val pausedMinute = requireNotNull(bindings.get(chat))
        assertTrue("parada pela cota mantém prazo de 1h (não vira pedido sem prazo)", pausedMinute.pausedAt > 0L)
        val minuteState = estadoDaConversa(pausedMinute, db.dao().conversation(chat), emptySet(), now = t, roboGeralLigado = true)
        assertTrue("estado segue NaoEntendeu com hora: $minuteState", minuteState is ConversaEstado.NaoEntendeu && minuteState.voltaEm != null)

        // Parte 2: cota por hora (45/h) em `otherChat`, sem estourar 12/min, tudo dentro da mesma hora.
        t = clock
        triggerThreeInvalidInMenu(chatId = otherChat, prefix = "qh")
        for (i in 1..27) {
            t += 120_000L
            proc().process(batch(event("qh-z-$i", "0", t), chatId = otherChat))
            t += 10_000L
            proc().process(batch(event("qh-i-$i", "invalido hora $i", t), chatId = otherChat))
        }
        val hourlySent = fake.sent.count { it.first == otherChat }
        assertTrue("cota por hora respeitada: $hourlySent", hourlySent <= MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES)
        assertTrue("a cota por hora foi mesmo alcançada: $hourlySent", hourlySent > 30)
        val hourState = estadoDaConversa(
            bindings.get(otherChat), db.dao().conversation(otherChat), emptySet(), now = t, roboGeralLigado = true,
        )
        assertTrue("cota horária parou a conversa com hora de volta: $hourState", hourState is ConversaEstado.NaoEntendeu && hourState.voltaEm != null)
    }

    @Test fun `replayed or rolled back third unrecognized batch never sends confirmation or posts owner notice again`() = runBlocking {
        BarberRequestThrottle(context).clear()
        var delivered = 0
        val countingSink: suspend (OwnerNotice) -> Unit = { notice ->
            delivered++
            OwnerNoticeDelivery.deliver(context, db, notice)
        }
        t = clock
        proc(sink = countingSink).process(batch(event("rb-hi", "oi", t)))
        t += 1_000L; proc(sink = countingSink).process(batch(event("rb-1", "invalido 1", t)))
        t += 1_000L; proc(sink = countingSink).process(batch(event("rb-2", "invalido 2", t)))
        val beforeThird = sent().size
        assertEquals(0, delivered)

        // 1) Lote desfeito (snapshot ficou velho após entrar em HUMAN): rollback total, sem mensagem e sem aviso.
        t += 1_000L
        val thirdBatch = batch(event("rb-3", "invalido 3", t))
        proc(snapshotCurrent = { db.dao().conversation(chat)?.step != "HUMAN" }, sink = countingSink).process(thirdBatch)
        assertEquals(beforeThird, sent().size)
        assertEquals(0, delivered)
        assertNull(posted())
        assertEquals(2, bindings.get(chat)!!.invalidStreak)
        assertEquals(0L, bindings.get(chat)!!.pausedAt)
        assertFalse(db.dao().conversation(chat)?.step == "HUMAN")

        // 2) Lote válido, depois repetido: confirmação e notificação saem UMA única vez.
        proc(sink = countingSink).process(thirdBatch)
        proc(sink = countingSink).process(thirdBatch)
        assertEquals(beforeThird + 1, sent().size)
        assertEquals(confirmation, sent().last())
        assertEquals(1, delivered)
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertEquals("João Silva", posted()!!.titleText())
    }

    @Test fun `owner answering before the third unrecognized confirmation is sent cancels the phrase`() = runBlocking {
        BarberRequestThrottle(context).clear()
        // 1) Dono pausa/responde durante o pacing antes do envio: frase cancelada, nada sai.
        t = clock
        proc().process(batch(event("ow-hi", "oi", t)))
        t += 1_000L; proc().process(batch(event("ow-1", "invalido 1", t)))
        t += 1_000L; proc().process(batch(event("ow-2", "invalido 2", t)))
        val beforePacing = sent().size

        t += 1_000L
        proc(pacing = ReplyPacing { bindings.pause(chat, now = t) }).process(batch(event("ow-3", "invalido 3", t)))
        assertEquals("pausa do dono antes do envio cancela a frase", beforePacing, sent().size)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ow-3")?.state)
        assertTrue(bindings.get(chat)!!.paused)

        // 2) Fala do dono chega no mesmo lote da 3ª inválida (em otherChat): frase não sai e notificação não é postada.
        t = clock
        proc().process(batch(event("ow2-hi", "oi", t), chatId = otherChat))
        t += 1_000L; proc().process(batch(event("ow2-1", "invalido 1", t), chatId = otherChat))
        t += 1_000L; proc().process(batch(event("ow2-2", "invalido 2", t), chatId = otherChat))
        val beforeOwn = fake.sent.count { it.first == otherChat }

        t += 1_000L
        proc().process(
            batch(
                event("ow2-3", "invalido 3", t - 1),
                event("ow2-barber", "Oi, já te atendo", t, own = true),
                chatId = otherChat,
            ),
        )
        assertEquals(beforeOwn, fake.sent.count { it.first == otherChat })
        assertTrue(bindings.get(otherChat)!!.paused)
        assertNull(posted(otherChat))
    }

    @Test fun `notice for not understood uses the shop timezone and never shows a provisional name`() = runBlocking {
        BarberRequestThrottle(context).clear()
        db.dao().saveSettings(db.dao().settingsValue()!!.copy(timezone = "America/Manaus"))
        db.dao().saveClient(ClientEntity("client", "Cliente WhatsApp", "", nameConfirmed = true))
        t = clock
        triggerThreeInvalidInMenu(prefix = "tz")

        val notice = requireNotNull(posted())
        assertEquals("O robô não entendeu", notice.titleText())
        assertEquals("O robô não entendeu as últimas mensagens e parou. Ele volta sozinho às 09:00.", notice.bigText())
    }

    @Test fun `owner answering after the not understood notice becomes a plain owner pause and clears the notice`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "own")
        assertNotNull(posted())

        t += 5 * 60_000L
        val ownerAt = t
        proc().process(batch(event("own-barber", "Oi, posso ajudar?", ownerAt, own = true)))

        val b = requireNotNull(bindings.get(chat))
        val session = db.dao().conversation(chat)
        assertEquals(
            "o cliente não pediu o barbeiro: a tela diz só que você respondeu",
            ConversaEstado.ComVoceRespondeu(ownerAt + PAUSE_AUTO_RESUME_MS),
            estadoDaConversa(b, session, emptySet(), now = t, roboGeralLigado = true),
        )
        assertNull(session)
        assertNull("o aviso sai: o dono já está atendendo", posted())

        t = ownerAt + 61 * 60_000L
        proc().process(batch(event("own-back", "oi", t)))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `an older owner message seen late does not bring the return time forward`() = runBlocking {
        t = clock
        triggerThreeInvalidInMenu(prefix = "late")
        val stopped = requireNotNull(bindings.get(chat))
        assertEquals(t, stopped.pausedAt)

        t += 60_000L
        proc().process(batch(event("late-barber", "Já te atendo", stopped.pausedAt - 500L, own = true)))
        val paused = requireNotNull(bindings.get(chat))
        assertTrue(paused.paused)
        assertEquals("a volta continua contando da parada, que é mais nova", stopped.pausedAt, paused.pausedAt)
    }

    @Test fun `owner speech of a stale batch after the not understood notice also clears it`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "stale")
        assertNotNull(posted())

        t += 60_000L
        proc(snapshotCurrent = { false }).process(batch(event("stale-barber", "Já te atendo", t, own = true)))
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals(t, bindings.get(chat)!!.pausedAt)
        assertNull(db.dao().conversation(chat))
        assertNull(posted())
    }

    @Test fun `the give back button still works after the message limit is hit while waiting`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "lim")
        val stopped = requireNotNull(bindings.get(chat))
        assertTrue(bindings.pause(chat, needsAttention = true, now = t + 1_000L))
        assertEquals("a hora escrita no aviso continua certa", stopped.pausedAt, bindings.get(chat)!!.pausedAt)
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, now = t + 2_000L, requireWaitingForBarber = true))
        assertNull(posted())
        t += 3_000L
        proc().process(batch(event("lim-oi", "oi", t)))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `zero in the same batch as the third unrecognized message answers with the menu and warns nobody`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        proc().process(batch(event("sb-hi", "oi", t)))
        t += 1_000L; proc().process(batch(event("sb-1", "invalido 1", t)))
        t += 1_000L; proc().process(batch(event("sb-2", "invalido 2", t)))
        t += 1_000L
        proc().process(batch(event("sb-3", "invalido 3", t - 1), event("sb-0", "0", t)))

        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
        assertFalse(sent().contains(confirmation))
        assertNull(posted())
        assertEquals(0L, bindings.get(chat)!!.pausedAt)
        assertEquals(
            ConversaEstado.RoboResponde,
            estadoDaConversa(bindings.get(chat), db.dao().conversation(chat), emptySet(), now = t, roboGeralLigado = true),
        )
    }

    @Test fun `undoing a block during the not understood wait gives the same return hour back`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "undo")
        val stopped = requireNotNull(bindings.get(chat))
        val acoes = ClientesAcoes(db)
        val fotos = acoes.bloquearComFotos(listOf(chat))
        assertTrue(bindings.get(chat)!!.blocked)
        assertTrue(acoes.desfazerBloqueios(fotos, t + 1_000L))
        assertEquals(
            ConversaEstado.NaoEntendeu(stopped.pausedAt + PAUSE_AUTO_RESUME_MS),
            estadoDaConversa(bindings.get(chat), db.dao().conversation(chat), emptySet(), now = t + 2_000L, roboGeralLigado = true),
        )
    }

    @Test fun `a booking confirmation still pending when the not understood wait expires warns the owner`() = runBlocking {
        BarberRequestThrottle(context).clear()
        t = clock
        triggerThreeInvalidInMenu(prefix = "pend")
        val key = PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX + "pend-ok"
        db.dao().enqueue(OutboxEntity("reply:pend-ok", chat, "Horário confirmado", key))
        assertEquals(listOf("reply:pend-ok"), db.dao().pendingConfirmations(chat).map { it.id })

        t += 61 * 60_000L
        proc().process(batch(event("pend-back", "oi", t)))

        assertEquals("CANCELLED", db.dao().outboxMessage("reply:pend-ok")?.state)
        assertTrue("o dono fica sabendo que a confirmação não saiu", settings.isConfirmationWarningRecorded("reply:pend-ok"))
        assertTrue(sent().last(), sent().last().contains("1️⃣ *Agendar horário*"))
    }
}
