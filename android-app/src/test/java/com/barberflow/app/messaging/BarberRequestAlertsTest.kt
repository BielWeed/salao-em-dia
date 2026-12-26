package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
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
 * O aviso no celular "X quer falar com alguém do salão" (plano 18/12): só no robô de verdade, uma vez por pedido, depois
 * da gravação, e o botão "Já atendi" nunca desfaz uma pausa do dono, um bloqueio nem uma manutenção em andamento.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BarberRequestAlertsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app: android.app.Application get() = context as android.app.Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val chat = "wa:" + "a".repeat(64)
    private val otherChat = "wa:" + "b".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()
    private var delivered = 0

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "barber-request-alerts-test.db").build()
    private fun event(id: String, body: String, time: Long = clock, own: Boolean = false) = OperationalEvent(id, body, time, own)
    private fun batch(chatId: String, vararg events: OperationalEvent) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, "Contato", events.toList())

    private fun processor(
        snapshotCurrent: suspend () -> Boolean = { true },
        sink: suspend (OwnerNotice) -> Unit = { notice ->
            delivered++
            OwnerNoticeDelivery.deliver(context, db, notice)
        },
    ) = OperationalMessageProcessor(
        db, fake, { true }, now = { clock }, snapshotCurrent = snapshotCurrent, onOwnerNotice = sink,
    )

    private fun posted(chatId: String = chat): Notification? = shadowOf(manager).getNotification(chatId, BarberRequestAlerts.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    private fun receive(id: String = chat) = ReturnToRobotReceiver().onReceive(context, ReturnToRobotReceiver.intentFor(context, id))

    @Before fun setup() = runBlocking {
        context.deleteDatabase("barber-request-alerts-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = open()
        bindings = ConversationBindings(db, onLeftWaiting = { BarberRequestAlerts(context).cancel(it) })
        ReturnToRobotReceiver.databaseProvider = { db }
        ReturnToRobotReceiver.background = { it.run() }
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveClient(ClientEntity("client2", "Pedro Lima", ""))
        db.dao().saveClient(ClientEntity("client3", "Lucas Rocha", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        for ((id, client) in listOf(chat to "client", otherChat to "client2")) {
            bindings.observe(id, "Contato", clock)
            assertTrue(bindings.link(id, client))
            assertTrue(bindings.resume(id, 0))
        }
    }

    @After fun teardown() {
        ReturnToRobotReceiver.resetForTest()
        db.close()
        context.deleteDatabase("barber-request-alerts-test.db")
    }

    // ---------- o aviso em si ----------

    @Test fun `asking for the barber posts one notification with the approved words, channel and actions`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)

        val notification = requireNotNull(posted())
        assertEquals("João Silva quer falar com alguém do salão", notification.title())
        assertEquals(
            "O robô parou de responder João. Responda no WhatsApp e, quando terminar, devolva ao robô na tela Clientes.",
            notification.bigText(),
        )
        assertEquals("pedido_barbeiro", notification.channelId)
        assertEquals(R.drawable.ic_stat_robo, notification.icon)
        val channel = requireNotNull(manager.getNotificationChannel("pedido_barbeiro"))
        assertEquals("Cliente pediu atendimento", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertTrue("pedido_barbeiro deve vibrar", channel.shouldVibrate())

        val open = shadowOf(requireNotNull(notification.contentIntent))
        assertTrue(open.isActivityIntent)
        assertEquals(MainActivity::class.java.name, open.savedIntent.component!!.className)
        assertEquals("CLIENTES", open.savedIntent.getStringExtra(MainActivity.EXTRA_OPEN_TAB))
        assertTrue("FLAG_IMMUTABLE", open.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals(listOf("Ver cliente", "Já atendi, devolver ao robô"), notification.actions.map { it.title.toString() })
        val viewClient = shadowOf(notification.actions[0].actionIntent)
        assertTrue(viewClient.isActivityIntent)
        assertEquals("CLIENTES", viewClient.savedIntent.getStringExtra(MainActivity.EXTRA_OPEN_TAB))
        val giveBack = shadowOf(notification.actions[1].actionIntent)
        assertTrue(giveBack.isBroadcastIntent)
        assertEquals(ReturnToRobotReceiver::class.java.name, giveBack.savedIntent.component!!.className)
        assertEquals(chat, giveBack.savedIntent.getStringExtra(ReturnToRobotReceiver.EXTRA_CONVERSATION_ID))
        assertTrue("FLAG_IMMUTABLE", giveBack.flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `each conversation gets its own PendingIntents, so one never acts on another`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        processor().process(batch(otherChat, event("ask-b", "atendente")))
        val first = requireNotNull(posted(chat))
        val second = requireNotNull(posted(otherChat))
        fun Notification.intents() = listOf(
            shadowOf(contentIntent).savedIntent,
            shadowOf(actions[0].actionIntent).savedIntent,
            shadowOf(actions[1].actionIntent).savedIntent,
        )
        val a = first.intents()
        val b = second.intents()
        for (i in a.indices) {
            assertFalse("intent $i colidiria entre conversas", a[i].filterEquals(b[i]))
            assertNotNull("intent $i sem data única", a[i].data)
        }
        assertEquals(otherChat, shadowOf(second.actions[1].actionIntent).savedIntent.getStringExtra(ReturnToRobotReceiver.EXTRA_CONVERSATION_ID))
    }

    @Test fun `the lock screen only shows a generic version without the customer name`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        val notification = requireNotNull(posted())
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val publicVersion = requireNotNull(notification.publicVersion)
        assertEquals("Uma cliente quer falar com alguém do salão", publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(publicVersion.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
    }

    @Test fun `the give back action asks to unlock the phone on Android 12 and newer`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        val actions = requireNotNull(posted()).actions
        assertFalse(actions[0].isAuthenticationRequired)
        assertTrue(actions[1].isAuthenticationRequired)
    }

    @Test fun `the name follows the confirmed name rule, never the provisional one`() = runBlocking {
        db.dao().saveClient(ClientEntity("client2", "Cliente WhatsApp", "", nameConfirmed = false))
        bindings.observe(otherChat, "Marcos Alves", clock + 1)
        processor().process(batch(otherChat, event("ask2", "atendente")))
        val notification = requireNotNull(posted(otherChat))
        assertEquals("Marcos Alves quer falar com alguém do salão", notification.title())
        assertTrue(notification.bigText().startsWith("O robô parou de responder Marcos."))
    }

    @Test fun `typing atendente before giving a name also posts the notice`() = runBlocking {
        db.dao().saveClient(ClientEntity("client", "Cliente WhatsApp", "", nameConfirmed = false))
        processor().process(batch(chat, event("ask-early", "atendente")))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())
    }

    @Test fun `menu option 3 posts the notice too`() = runBlocking {
        processor().process(batch(chat, event("hi", "oi", clock - 2), event("opt3", "3", clock - 1)))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())
    }

    // ---------- uma vez só ----------

    @Test fun `the same event arriving again never posts a second notice`() = runBlocking {
        val same = batch(chat, event("ask", "atendente"))
        processor().process(same)
        processor().process(same)
        assertEquals(1, delivered)
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test fun `two asks in one batch notify once`() = runBlocking {
        processor().process(batch(chat, event("a1", "atendente", clock - 1), event("a2", "atendente", clock)))
        assertEquals(1, delivered)
        assertEquals(1, shadowOf(manager).allNotifications.size)
    }

    @Test fun `raising the same conversation twice replaces the first notification`() {
        val alerts = BarberRequestAlerts(context)
        assertTrue(alerts.raise(chat, "João Silva"))
        assertTrue(alerts.raise(chat, "João Silva"))
        assertEquals(1, shadowOf(manager).allNotifications.size)
        assertTrue(alerts.raise(otherChat, "Pedro Lima"))
        assertEquals(2, shadowOf(manager).allNotifications.size)
    }

    @Test fun `a message that arrives while the conversation is already waiting posts nothing new`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente", clock - 5)))
        assertEquals(1, delivered)
        processor().process(batch(chat, event("more", "oi", clock - 4), event("more2", "atendente", clock - 3)))
        assertEquals(1, delivered)
    }

    @Test fun `later messages do not move the time of the request`() = runBlocking {
        // O cartão "Pediu há X min" lê o updatedAt da conversa: este teste trava a garantia de que, no robô de verdade,
        // nada reescreve a conversa em atendimento humano.
        processor().process(batch(chat, event("ask", "atendente", clock - 5)))
        val asked = requireNotNull(db.dao().conversation(chat)).updatedAt
        val later = OperationalMessageProcessor(db, fake, { true }, now = { clock + 3_600_000L })
        later.process(batch(chat, event("late1", "oi", clock + 3_599_000L), event("late2", "quero cortar", clock + 3_600_000L)))
        assertEquals(asked, requireNotNull(db.dao().conversation(chat)).updatedAt)
    }

    // ---------- só depois de gravar, só no robô de verdade ----------

    @Test fun `a batch that rolls back after the transition never notifies`() = runBlocking {
        val snapshotCurrent: suspend () -> Boolean = { db.dao().conversation(chat)?.step != "HUMAN" }
        processor(snapshotCurrent = snapshotCurrent).process(batch(chat, event("ask", "atendente")))
        assertNull("a transição foi desfeita", db.dao().conversation(chat))
        assertEquals(0, delivered)
        assertNull(posted())
    }

    @Test fun `the notice is delivered after the data is committed, never inside the transaction`() = runBlocking {
        var humanWhenDelivered: String? = null
        var inTransaction = true
        processor(
            sink = { _ ->
                humanWhenDelivered = db.dao().conversation(chat)?.step
                inTransaction = db.inTransaction()
            },
        ).process(batch(chat, event("ask", "atendente")))
        assertEquals("HUMAN", humanWhenDelivered)
        assertFalse("o aviso não pode sair de dentro da transação", inTransaction)
    }

    @Test fun `the simulator coordinator never flags a human request`() = runBlocking {
        val simulator = PersistentConversationCoordinator(db, operational = false, pauseGate = { false })
        val simulated = simulator.process("sim-ask", "sim-chat", "client", "atendente", clock)
        assertEquals("HUMAN", simulated.session.step.name)
        assertFalse(simulated.humanRequested)
        val real = PersistentConversationCoordinator(db, operational = true, pauseGate = { false })
        assertTrue(real.process("real-ask", "real-chat", "client2", "atendente", clock).humanRequested)
        assertFalse(real.process("real-ask-2", "real-chat", "client2", "atendente", clock + 1).humanRequested)
        assertTrue(real.process("real-ask", "real-chat", "client2", "atendente", clock).duplicate)
    }

    @Test fun `a failing sink or a denied permission never breaks the robot`() = runBlocking {
        val result = processor(sink = { throw IllegalStateException("sistema falhou") }).process(batch(chat, event("ask", "atendente")))
        assertEquals("o aviso falhar não derruba o envio ao cliente", SendResult.Sent, result)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)

        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(BarberRequestAlerts(context).raise(otherChat, "Pedro Lima"))
        assertNull(posted(otherChat))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var attempted = false
        val withSecurityError = BarberRequestAlerts(context) { _, _, _ -> attempted = true; throw SecurityException("negado") }
        assertFalse(withSecurityError.raise(otherChat, "Pedro Lima"))
        assertTrue(attempted)
    }

    @Test fun `an unexpected error while resolving the notice is swallowed by the delivery`() = runBlocking {
        // Conversa que não existe mais: nada a avisar, e nada pode lançar para dentro do robô.
        OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BarberRequested("wa:" + "9".repeat(64)))
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }

    @Test fun `the alerts-enabled check also sees the blocked barber request channel`() {
        BarberRequestAlerts(context).raise(chat, "João Silva")
        assertTrue(RobotAlerts.areAlertsEnabled(context))
        manager.deleteNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        manager.createNotificationChannel(android.app.NotificationChannel(BarberRequestAlerts.CHANNEL_ID, "x", NotificationManager.IMPORTANCE_NONE))
        assertFalse(RobotAlerts.areAlertsEnabled(context))
    }

    // ---------- devolver ao robô: a rota única e segura ----------

    @Test fun `giving back a waiting conversation returns it and cancels only its notice`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        processor().process(batch(otherChat, event("ask-b", "atendente")))
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true))
        assertNull("o aviso desta conversa some", posted(chat))
        assertNotNull("o aviso da outra conversa fica", posted(otherChat))
        assertFalse(requireNotNull(bindings.get(chat)).paused)
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `after the barber answers in WhatsApp the conversation is still waiting and can be given back`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente", clock - 10)))
        // O dono responde no WhatsApp: o robô pausa a conversa, mas o pedido continua esperando a devolução.
        processor().process(batch(chat, event("mine", "Oi, é o barbeiro", clock - 5, own = true)))
        assertTrue(requireNotNull(bindings.get(chat)).paused)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true))
        assertFalse(requireNotNull(bindings.get(chat)).paused)
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `the safe path does nothing when the conversation is not a human request anymore`() = runBlocking {
        // Pausada pelo dono, sem pedido de atendente.
        assertTrue(bindings.pause(chat))
        assertEquals(ReturnToRobotResult.NOT_WAITING, bindings.returnToRobot(chat, requireWaitingForBarber = true))
        assertTrue(requireNotNull(bindings.get(chat)).paused)
        // Desconhecida.
        assertEquals(ReturnToRobotResult.NOT_WAITING, bindings.returnToRobot("wa:" + "c".repeat(64), requireWaitingForBarber = true))
        // Já devolvida.
        processor().process(batch(otherChat, event("ask", "atendente")))
        assertTrue(bindings.resume(otherChat))
        val before = requireNotNull(bindings.get(otherChat))
        assertEquals(ReturnToRobotResult.NOT_WAITING, bindings.returnToRobot(otherChat, requireWaitingForBarber = true))
        assertEquals(before, bindings.get(otherChat))
    }

    @Test fun `the safe path never unblocks`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        // Bloqueio gravado por cima de uma conversa ainda em atendimento humano (ordem rara, mas possível).
        db.dao().saveMessagingBinding(requireNotNull(bindings.get(chat)).copy(blocked = true, paused = true))
        assertEquals(ReturnToRobotResult.NOT_WAITING, bindings.returnToRobot(chat, requireWaitingForBarber = true))
        assertTrue(requireNotNull(bindings.get(chat)).blocked)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `the safe path does nothing while a restore or erase is running`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        val result = DataMaintenanceLock.withMaintenance { bindings.returnToRobot(chat, requireWaitingForBarber = true) }
        assertEquals(ReturnToRobotResult.MAINTENANCE, result)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())
    }

    @Test fun `a client shared with another conversation is not handed back and the notice stays`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        db.dao().saveMessagingBinding(requireNotNull(bindings.get(otherChat)).copy(clientId = "client"))
        assertEquals(ReturnToRobotResult.CLIENT_LINKED_ELSEWHERE, bindings.returnToRobot(chat, requireWaitingForBarber = true))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull("continua esperando o barbeiro: o aviso continua", posted())
    }

    @Test fun `the conversations screen button keeps handing back a conversation the owner paused`() = runBlocking {
        assertTrue(bindings.pause(chat))
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = false))
        assertFalse(requireNotNull(bindings.get(chat)).paused)
    }

    // ---------- o receptor do botão da notificação ----------

    @Test fun `the receiver gives the conversation back, cancels the notice and the robot answers again`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente", clock - 10)))
        assertEquals("só o aviso ao cliente saiu", 1, fake.sent.size)
        receive()
        assertNull(posted())
        assertFalse(requireNotNull(bindings.get(chat)).paused)
        assertNull(db.dao().conversation(chat))
        // Devolver recomeça a "geração" da conversa no relógio de verdade: a próxima mensagem tem de ser de agora.
        val real = System.currentTimeMillis()
        val later = OperationalMessageProcessor(db, fake, { true }, now = { real + 2_000L })
        assertEquals(SendResult.Sent, later.process(batch(chat, event("again", "oi", real + 1_000L))))
        assertEquals(2, fake.sent.size)
    }

    @Test fun `the receiver records an unsent confirmation warning when returning a chat with a pending confirmation`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente", clock - 10)))
        db.dao().enqueue(OutboxEntity("reply:ev-notif-1", chat, "Horário confirmado", "confirm:ev-notif-1|a:apt-notif-1"))

        receive()

        assertNull(posted())
        assertNull(db.dao().conversation(chat))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-notif-1")?.state)
        val settings = MessagingSettings(context)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-notif-1"))
        assertEquals(
            listOf("A resposta para João Silva já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."),
            settings.dismissedConfirmationWarnings.map { it.message },
        )
    }

    @Test fun `the receiver never lifts the owner global pause`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        val settings = MessagingSettings(context)
        settings.paused = true
        receive()
        assertTrue("a pausa geral do dono continua", settings.paused)
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `the receiver never unblocks, and clears the stale notice`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        assertTrue(bindings.block(chat))
        receive()
        val binding = requireNotNull(bindings.get(chat))
        assertTrue(binding.blocked)
        assertTrue(binding.paused)
        assertNull(posted())
    }

    @Test fun `the receiver does nothing when someone already gave the conversation back`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        assertTrue(bindings.resume(chat))
        val before = requireNotNull(bindings.get(chat))
        receive()
        assertEquals(before, bindings.get(chat))
        assertNull(posted())
    }

    @Test fun `the receiver does not touch a conversation the owner paused without a request`() = runBlocking {
        assertTrue(bindings.pause(chat))
        receive()
        assertTrue(requireNotNull(bindings.get(chat)).paused)
    }

    @Test fun `the receiver ignores a malformed id, a wrong action and an empty intent before touching the database`() = runBlocking {
        var opened = 0
        ReturnToRobotReceiver.databaseProvider = { opened++; db }
        receive("nao-e-uma-conversa")
        receive("wa:" + "A".repeat(64))
        ReceiverIntents.run(context, Intent(ReturnToRobotReceiver.ACTION_RETURN_TO_ROBOT))
        ReceiverIntents.run(context, Intent("com.outro.ACTION").putExtra(ReturnToRobotReceiver.EXTRA_CONVERSATION_ID, chat))
        ReceiverIntents.run(context, Intent())
        assertEquals(0, opened)
        assertTrue(requireNotNull(bindings.get(chat)).let { !it.paused })
    }

    @Test fun `the receiver does nothing while a restore or erase is running`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        DataMaintenanceLock.withMaintenance { receive() }
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertNotNull(posted())
    }

    @Test fun `the receiver is private and declared in the manifest`() {
        val info = context.packageManager.getReceiverInfo(android.content.ComponentName(context, ReturnToRobotReceiver::class.java), 0)
        assertFalse("o receptor não pode ser exportado", info.exported)
    }

    // ---------- o aviso sai da bandeja quando a conversa deixa de esperar ----------

    private fun noticeLeavesWhen(step: suspend (String) -> Unit) = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        assertNotNull(posted())
        step(chat)
        assertNull("o aviso devia sair da bandeja", posted())
    }

    @Test fun `blocking the conversation takes the notice away`() = noticeLeavesWhen { assertTrue(bindings.block(it)) }

    @Test fun `separating the conversation takes the notice away`() = noticeLeavesWhen { assertTrue(bindings.separate(it)) }

    @Test fun `relinking the conversation to another client takes the notice away`() = noticeLeavesWhen { assertTrue(bindings.relink(it, "client3")) }

    @Test fun `unlinking the conversation takes the notice away`() = noticeLeavesWhen { assertTrue(bindings.unlink(it)) }

    @Test fun `erasing or restoring data clears every pending notice of both kinds`() = runBlocking {
        processor().process(batch(chat, event("ask", "atendente")))
        val notice = BookingNotice(
            BookingChangeKind.BOOKED, "abc", "Maria", clock, null, "Corte", "João", java.time.ZoneId.of("America/Sao_Paulo"),
        )
        assertTrue(BookingAlerts(context).raise(notice))
        assertEquals(2, shadowOf(manager).allNotifications.size)
        stopRobotExtras(context)
        assertEquals(0, shadowOf(manager).allNotifications.size)
    }

    // ---------- atraso na entrega: aviso só sai se a conversa ainda está esperando o barbeiro ----------

    @Test fun `delayed barber request delivery posts nothing after the conversation was returned, blocked or left HUMAN`() = runBlocking {
        BarberRequestThrottle(context).clear()
        val captured = mutableListOf<OwnerNotice>()
        val deferred = processor(sink = { captured += it })

        // 1) Conversa já devolvida ao robô antes do aviso ser entregue.
        deferred.process(batch(chat, event("ask-ret", "atendente", clock - 10)))
        val returnedNotice = captured.single { it is OwnerNotice.BarberRequested }
        assertEquals(ReturnToRobotResult.RETURNED, bindings.returnToRobot(chat, requireWaitingForBarber = true, now = clock - 5))
        OwnerNoticeDelivery.deliver(context, db, returnedNotice)
        assertNull("conversa já devolvida não pode gerar aviso", posted(chat))
        assertTrue("aviso descartado não pode gastar a janela de 30 min", BarberRequestThrottle(context).allows(chat, clock))

        // 2) Conversa bloqueada mesmo ainda com sessão em HUMAN.
        captured.clear()
        deferred.process(batch(otherChat, event("ask-blk", "atendente", clock - 10)))
        val blockedNotice = captured.single { it is OwnerNotice.BarberRequested }
        db.dao().saveMessagingBinding(requireNotNull(bindings.get(otherChat)).copy(blocked = true, paused = true))
        OwnerNoticeDelivery.deliver(context, db, blockedNotice)
        assertNull("conversa bloqueada não pode gerar aviso", posted(otherChat))

        // 3) Cliente mandou "0" e voltou para o robô antes do aviso antigo sair.
        captured.clear()
        deferred.process(batch(chat, event("ask-zero", "atendente", clock - 2)))
        val oldAskNotice = captured.single { it is OwnerNotice.BarberRequested }
        deferred.process(batch(chat, event("back-zero", "0", clock - 1)))
        OwnerNoticeDelivery.deliver(context, db, oldAskNotice)
        assertNull("conversa que já saiu de HUMAN não pode gerar aviso", posted(chat))
    }

    @Test fun `delayed barber request delivery obeys the same 1-hour pause expiry rule as WaitingForBarber`() = runBlocking {
        BarberRequestThrottle(context).clear()
        val captured = mutableListOf<OwnerNotice>()
        val deferred = processor(sink = { captured += it })

        deferred.process(batch(chat, event("ask-own", "atendente", clock - 10)))
        // Barbeiro responde no WhatsApp: conversa fica pausada em `clock - 5` e segue esperando durante 1 hora.
        deferred.process(batch(chat, event("barber-reply", "Já te atendo", clock - 5, own = true)))

        // Depois de 1 hora da fala do barbeiro, a pausa já expirou: não está mais esperando.
        OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BarberRequested(chat, at = clock + 60 * 60_000L))
        assertNull("pausa de 1 hora expirada não está mais esperando o barbeiro", posted(chat))

        // Dentro da hora da fala do barbeiro: ainda está esperando e o aviso sai normalmente.
        OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BarberRequested(chat, at = clock + 10 * 60_000L))
        assertNotNull("dentro da janela de espera o aviso deve sair", posted(chat))
    }

    @Test fun `quer falar com alguem do salao title is only for explicit requests while loop breaker uses O robo nao entendeu including on lock screen`() = runBlocking {
        BarberRequestThrottle(context).clear()

        // 1) 3ª não entendida em `chat`: título é o nome, corpo diz que o robô não entendeu e a hora da volta, tela bloqueada sem nome.
        processor().process(batch(chat, event("hi", "oi", clock - 4)))
        processor().process(batch(chat, event("inv1", "zzz 1", clock - 3)))
        processor().process(batch(chat, event("inv2", "zzz 2", clock - 2)))
        assertNull("antes da 3ª não há aviso", posted(chat))
        processor().process(batch(chat, event("inv3", "zzz 3", clock - 1)))

        val loopNotice = requireNotNull(posted(chat))
        assertEquals("João Silva", loopNotice.title())
        assertFalse("título de 3ª não entendida nunca diz quer falar com alguém do salão", loopNotice.title().contains("quer falar com alguém do salão"))
        assertEquals(
            "O robô não entendeu as últimas mensagens e parou. Ele volta sozinho às 10:00.",
            loopNotice.bigText(),
        )
        assertEquals(BarberRequestAlerts.CHANNEL_ID, loopNotice.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, loopNotice.visibility)
        val loopPublic = requireNotNull(loopNotice.publicVersion)
        assertEquals("O robô não entendeu", loopPublic.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull("tela bloqueada não expõe nome", loopPublic.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(listOf("Ver cliente", "Já atendi, devolver ao robô"), loopNotice.actions.map { it.title.toString() })

        // 2) Pedido explícito em `otherChat`: mantém o título "Pedro Lima quer falar com alguém do salão" e a versão pública original.
        processor().process(batch(otherChat, event("ask-other", "atendente", clock)))
        val askNotice = requireNotNull(posted(otherChat))
        assertEquals("Pedro Lima quer falar com alguém do salão", askNotice.title())
        val askPublic = requireNotNull(askNotice.publicVersion)
        assertEquals("Uma cliente quer falar com alguém do salão", askPublic.extras.getCharSequence(Notification.EXTRA_TITLE).toString())

        // 3) Botão "Já atendi, devolver ao robô" funciona também no aviso de "O robô não entendeu".
        receive(chat)
        assertNull(posted(chat))
        assertNull(db.dao().conversation(chat))
        assertEquals(0, bindings.get(chat)!!.invalidStreak)
        assertEquals(0L, bindings.get(chat)!!.pausedAt)
        assertNotNull("o aviso da outra conversa permanece", posted(otherChat))
    }

    @Test fun `coordinator distinguishes robotGaveUp from humanRequested and simulator never sets either`() = runBlocking {
        val real = PersistentConversationCoordinator(db, operational = true, pauseGate = { false })
        val c1 = "wa:" + "d".repeat(64)
        real.process("e-hi", c1, "client", "oi", clock)
        val gaveUp = real.process("e-inv", c1, "client", "texto sem sentido", clock + 1, handoffOnUnrecognized = true)
        assertEquals("HUMAN", gaveUp.session.step.name)
        assertTrue(gaveUp.robotGaveUp)
        assertFalse(gaveUp.humanRequested)
        assertEquals(com.barberflow.app.conversation.HumanWaiting.CONFIRMATION, gaveUp.reply)

        val c2 = "wa:" + "e".repeat(64)
        val asked = real.process("e-ask", c2, "client2", "atendente", clock, handoffOnUnrecognized = true)
        assertEquals("HUMAN", asked.session.step.name)
        assertTrue(asked.humanRequested)
        assertFalse(asked.robotGaveUp)

        val simulator = PersistentConversationCoordinator(db, operational = false, pauseGate = { false })
        val c3 = "wa:" + "f".repeat(64)
        simulator.process("sim-hi", c3, "client3", "oi", clock)
        val simInv = simulator.process("sim-inv", c3, "client3", "texto sem sentido", clock + 1, handoffOnUnrecognized = true)
        assertFalse(simInv.robotGaveUp)
        assertFalse(simInv.humanRequested)
        assertFalse(simInv.session.step.name == "HUMAN")
    }

    @Test fun `delayed robot did not understand notice is dropped after return, zero or 1 hour expiry`() = runBlocking {
        BarberRequestThrottle(context).clear()
        val captured = mutableListOf<OwnerNotice>()
        val deferred = processor(sink = { captured += it })

        deferred.process(batch(chat, event("d-hi", "oi", clock - 4)))
        deferred.process(batch(chat, event("d-1", "x1", clock - 3)))
        deferred.process(batch(chat, event("d-2", "x2", clock - 2)))
        deferred.process(batch(chat, event("d-3", "x3", clock - 1)))
        val notice = captured.single { it is OwnerNotice.BarberRequested } as OwnerNotice.BarberRequested
        assertTrue(notice.robotDidNotUnderstand)

        // Depois de 1 hora já venceu: entrega atrasada não posta nada.
        OwnerNoticeDelivery.deliver(context, db, notice.copy(at = clock + PAUSE_AUTO_RESUME_MS))
        assertNull(posted(chat))

        // Depois do cliente mandar "0": não posta nada.
        deferred.process(batch(chat, event("d-zero", "0", clock)))
        OwnerNoticeDelivery.deliver(context, db, notice)
        assertNull(posted(chat))
    }
}

/** Atalho: chama o receptor com uma intenção qualquer. */
private object ReceiverIntents {
    fun run(context: Context, intent: Intent) = ReturnToRobotReceiver().onReceive(context, intent)
}
