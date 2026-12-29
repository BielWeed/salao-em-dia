package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant

/**
 * Janela de cegueira (60 min): sinal de vida, abertura/limpeza da janela, resposta até 60 min para mensagens
 * nascidas no escuro e aviso único à dona acima de 60 min.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OperationalPendingIntentShadow::class])
class BlindWindowTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application get() = context as Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val fake = FakeMessagingAdapter()
    private val minute = 60_000L
    private val baseClock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var clock = baseClock
    private val chatAna = "wa:" + "a".repeat(64)
    private val chatJoao = "wa:" + "b".repeat(64)
    private val chatPedro = "wa:" + "c".repeat(64)
    private val chatBlocked = "wa:" + "d".repeat(64)
    private val chatPaused = "wa:" + "e".repeat(64)

    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalBlindWindowBackground = BlindWindowNotice.background
    private val originalRebinder = AppStartup.listenerRebinder

    private fun watchState() = RobotWatchState(context, now = { clock })
    private fun settings() = MessagingSettings(context, now = { clock })
    private fun notice(): Notification? = shadowOf(manager).getNotification(BlindWindowNotice.NOTIFICATION_ID)
    private fun flushNotice() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
    }
    private fun Notification.title(): String = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText(): String = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    private fun event(
        id: String,
        body: String = "oi",
        time: Long = clock,
        own: Boolean = false,
        media: Boolean = false,
    ) = OperationalEvent(id, body, time, own, media)

    private fun batch(chatId: String, label: String, vararg events: OperationalEvent) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, label, events.toList())

    private fun processor(
        enabled: suspend () -> Boolean = { true },
        settings: MessagingSettings? = settings(),
        watchState: RobotWatchState? = watchState(),
        onBlindOverdue: suspend (String, String, Long) -> Unit = { id, name, until ->
            BlindWindowNotice(context, now = { clock }).record(until, id, name)
        },
    ) = OperationalMessageProcessor(
        db = db,
        adapter = fake,
        enabled = enabled,
        now = { clock },
        settings = settings,
        blindWindow = { at -> watchState?.activeBlindWindow(at) ?: (0L to 0L) },
        onBlindOverdue = onBlindOverdue,
    )

    private fun otherAppSbn(id: Int = 99, postTime: Long = clock, pkg: String = "com.example.other"): StatusBarNotification {
        val notification = Notification.Builder(context, "other")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Outro app")
            .build()
        return StatusBarNotification(pkg, pkg, id, null, 0, 0, 0, notification, Process.myUserHandle(), postTime)
    }

    private fun whatsAppSbn(body: String, at: Long, shortcut: String = "chat-bw", media: Boolean = false): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Ana").setKey("peer-ana").build()
        val replyIntent = Intent("local.test.reply").setPackage(WHATSAPP_BUSINESS_PACKAGE)
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        shadowOf(pending).setCreatorPackage(WHATSAPP_BUSINESS_PACKAGE)
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build())
            .build()
        val msg = Notification.MessagingStyle.Message(if (media) "📷 Foto" else body, at, peer)
        val style = Notification.MessagingStyle(self).setGroupConversation(false).addMessage(msg)
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .addAction(action)
            .build()
        return StatusBarNotification(
            WHATSAPP_BUSINESS_PACKAGE,
            WHATSAPP_BUSINESS_PACKAGE,
            1,
            null,
            0,
            0,
            0,
            value,
            Process.myUserHandle(),
            at,
        )
    }

    @Before
    fun setup() = runBlocking {
        clock = baseClock
        fake.sent.clear()
        context.deleteDatabase("bw.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = { it.run() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        WhatsAppNotificationService.background = { it.run() }
        RobotWatchdog.clock = { clock }
        AppStartup.listenerRebinder = { }
        MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db = Room.databaseBuilder(context, AppDatabase::class.java, "bw.db").build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("c-ana", "Ana", "", nameConfirmed = true))
        db.dao().saveClient(ClientEntity("c-joao", "Cliente WhatsApp", "", source = "whatsapp", nameConfirmed = false))
        db.dao().saveClient(ClientEntity("c-blk", "Bloqueado", "", nameConfirmed = true))
        db.dao().saveClient(ClientEntity("c-psd", "Pausado", "", nameConfirmed = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Marcos"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))

        bindings.observe(chatAna, "Ana Zap", baseClock - 180 * minute)
        assertTrue(bindings.link(chatAna, "c-ana"))
        assertTrue(bindings.resume(chatAna, 0))

        bindings.observe(chatJoao, "João", baseClock - 180 * minute)
        assertTrue(bindings.link(chatJoao, "c-joao"))
        assertTrue(bindings.resume(chatJoao, 0))

        bindings.observe(chatBlocked, "Bloqueado", baseClock - 180 * minute)
        assertTrue(bindings.link(chatBlocked, "c-blk"))
        assertTrue(bindings.block(chatBlocked))

        bindings.observe(chatPaused, "Pausado", baseClock - 180 * minute)
        assertTrue(bindings.link(chatPaused, "c-psd"))
        assertTrue(bindings.pause(chatPaused, now = 0L))
        Unit
    }

    @After
    fun teardown() {
        RobotWatchdog.clock = originalWatchdogClock
        RobotWatchdog.background = originalWatchdogBackground
        WhatsAppNotificationService.background = originalListenerBackground
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        AppStartup.listenerRebinder = originalRebinder
        MessagingSettings(context).setListenerConnected(false)
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindWindowBackground
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        db.close()
        context.deleteDatabase("bw.db")
        AppDatabase.resetForTest()
    }

    // ---------- (1) restauração com notificações na bandeja não responde ----------

    @Test
    fun `spec 1 - backup restore with notifications on tray opens no blind window and keeps 5 minute rule`() = runBlocking {
        // Sem histórico de sinal de vida (aparelho novo após restauração de cópia): nenhuma cegueira ocorreu.
        assertEquals(0L, watchState().lastAliveAt)
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            assertEquals("sem lastAliveAt anterior não abre janela", 0L, watchState().blindFrom)
            assertEquals("sem lastAliveAt anterior não abre janela", 0L, watchState().blindUntil)
            assertEquals(clock, watchState().lastAliveAt)

            // Mensagem de 20 min atrás já na bandeja (e outra de 40 min) não nascem no escuro -> regra de 5 min.
            val m20 = event("restore-20", "oi", time = clock - 20 * minute)
            val m40 = event("restore-40", "quero cortar", time = clock - 40 * minute)
            assertNull(processor().process(batch(chatAna, "Ana", m20), receivedAt = mapOf(m20.eventKey to clock)))
            assertNull(processor().process(batch(chatJoao, "João", m40), receivedAt = mapOf(m40.eventKey to clock)))
            assertTrue(fake.sent.isEmpty())
            flushNotice()
            assertNull("restauração não gera aviso de janela de cegueira", notice())
        } finally {
            controller.destroy()
        }

        // Mesmo aparelho com janela antiga: limpeza da restauração apaga janela e aviso.
        watchState().blindFrom = clock - 50 * minute
        watchState().blindUntil = clock
        assertTrue(BlindWindowNotice(context, now = { clock }).record(clock, chatAna, "Ana"))
        flushNotice()
        assertNotNull(notice())
        val channel = requireNotNull(manager.getNotificationChannel(BlindWindowNotice.CHANNEL_ID))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertTrue("clientes_sem_resposta deve vibrar", channel.shouldVibrate())
        OwnerNoticeDelivery.cancelAll(context)
        assertEquals(0L, watchState().blindFrom)
        assertEquals(0L, watchState().blindUntil)
        flushNotice()
        assertNull(notice())
    }

    // ---------- (2) reinício + msg de 40 min responde (e só responde uma vez) ----------

    @Test
    fun `spec 2 - restart opens blind window and answers message from 40 minutes ago once`() = runBlocking {
        // Instância 1 estava viva em t0; depois o processo morre sem aviso.
        val t0 = baseClock
        clock = t0
        val controller1 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service1 = controller1.get()
            service1.clock = { clock }
            service1.activeNotificationsProvider = { emptyArray() }
            service1.onListenerConnected()
            assertEquals(t0, watchState().lastAliveAt)
        } finally {
            controller1.destroy()
        }

        // 50 minutos depois o processo volta (reinício/morte do app) e o ouvinte reconecta.
        val tReturn = t0 + 50 * minute
        clock = tReturn
        val controller2 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service2 = controller2.get()
            service2.clock = { clock }
            service2.activeNotificationsProvider = { emptyArray() }
            service2.onListenerConnected()

            assertEquals(t0, watchState().blindFrom)
            assertEquals(tReturn, watchState().blindUntil)
            assertEquals(tReturn, watchState().lastAliveAt)
            // Bônus: duração da parada registrada para medição no aparelho.
            assertEquals(50 * minute, watchState().lastBlindDurationMs)
            assertEquals(1, watchState().blindWindowCount)
            assertEquals(50 * minute, watchState().blindTotalDurationMs)
            assertEquals(50 * minute, watchState().maxBlindDurationMs)

            // Cliente escreveu 10 min após a queda (= 40 min atrás), nunca vista antes.
            val msgAt = t0 + 10 * minute
            val m40 = event("blind-40", "oi", time = msgAt)
            val result = processor().process(
                batch(chatAna, "Ana", m40),
                receivedAt = mapOf(m40.eventKey to tReturn),
            )
            assertEquals(SendResult.Sent, result)
            assertEquals(1, fake.sent.size)
            flushNotice()
            assertNull("respondida dentro de 60 min não vai para a lista à dona", notice())

            // Reentrega da mesma notificação nunca responde uma segunda vez.
            clock = tReturn + 10_000L
            assertNull(
                processor().process(
                    batch(chatAna, "Ana", m40),
                    receivedAt = mapOf(m40.eventKey to tReturn),
                ),
            )
            assertEquals("uma mensagem só pode ser respondida UMA vez", 1, fake.sent.size)
        } finally {
            controller2.destroy()
        }

        // Adaptador também respeita o limite de 60 min + extraMs para texto nascido no escuro (e recusa mídia).
        val sbn = whatsAppSbn("oi", at = t0 + 10 * minute)
        val parsed = requireNotNull(OperationalNotificationParser.parse(WHATSAPP_BUSINESS_PACKAGE, 7L, sbn.notification))
        val key = parsed.events.single().eventKey
        val adapterOk = OperationalAndroidAdapter(
            context = context,
            expected = parsed,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { t0 + 70 * minute + 2_000L }, // 60 min + 2s depois da mensagem
            maxEventAgeMs = { OperationalAndroidAdapter.MAX_EVENT_AGE_MS + 3_000L },
            eventReceivedAt = mapOf(key to tReturn),
            blindFrom = t0,
            blindUntil = tReturn,
        )
        assertEquals(SendResult.Sent, adapterOk.send(parsed.identityHash, "Resposta"))

        val mediaSbn = whatsAppSbn("", at = t0 + 10 * minute, shortcut = "chat-media", media = true)
        val mediaParsed = requireNotNull(OperationalNotificationParser.parse(WHATSAPP_BUSINESS_PACKAGE, 7L, mediaSbn.notification))
        val mediaKey = mediaParsed.events.single().eventKey
        val mediaAdapter = OperationalAndroidAdapter(
            context = context,
            expected = mediaParsed,
            notificationKey = mediaSbn.key,
            currentNotification = { mediaSbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { tReturn },
            eventReceivedAt = mapOf(mediaKey to tReturn),
            blindFrom = t0,
            blindUntil = tReturn,
        )
        assertEquals(
            "mídia nunca nasce no escuro",
            SendResult.Unavailable("Evento fora do prazo"),
            mediaAdapter.send(mediaParsed.identityHash, "Resposta"),
        )
    }

    // ---------- (4b) 2ª queda com resposta já decidida e pendente ----------

    @Test
    fun `pending blind reply still goes out once after a second outage joins the windows`() = runBlocking {
        val t0 = clock
        watchState().recordAlive(t0, force = true)
        val u1 = t0 + 50 * minute
        clock = u1
        assertTrue(watchState().onListenerConnectedHeartbeat(at = u1))
        val msg = event("blind-join", "oi", time = t0 + 10 * minute)
        val busy = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação indisponível")
        }
        // 1ª varredura decide a resposta, mas o envio não sai (processo morto na espera de ritmo).
        OperationalMessageProcessor(
            db = db, adapter = busy, enabled = { true }, now = { clock }, settings = settings(),
            blindWindow = { at -> watchState().activeBlindWindow(at) },
        ).process(batch(chatAna, "Ana", msg), receivedAt = mapOf(msg.eventKey to u1))
        assertEquals(0, fake.sent.size)

        // 2ª queda logo depois: as janelas se juntam e blindUntil avança.
        watchState().recordAlive(u1 + minute, force = true)
        val u2 = u1 + 5 * minute
        clock = u2
        watchState().onListenerConnectedHeartbeat(at = u2)
        assertEquals(t0, watchState().blindFrom)

        val result = processor().process(batch(chatAna, "Ana", msg), receivedAt = mapOf(msg.eventKey to u1))
        assertEquals(SendResult.Sent, result)
        assertEquals("a resposta pendente sai uma vez", 1, fake.sent.size)

        clock = u2 + 10_000L
        processor().process(batch(chatAna, "Ana", msg), receivedAt = mapOf(msg.eventKey to u1))
        assertEquals("nunca uma segunda resposta", 1, fake.sent.size)

        // O adaptador real aceita a chegada gravada antes do novo blindUntil.
        val sbn = whatsAppSbn("oi", at = t0 + 10 * minute)
        val parsed = requireNotNull(OperationalNotificationParser.parse(WHATSAPP_BUSINESS_PACKAGE, 7L, sbn.notification))
        val key = parsed.events.single().eventKey
        fun adapter(receivedAt: Long) = OperationalAndroidAdapter(
            context = context, expected = parsed, notificationKey = sbn.key, currentNotification = { sbn },
            profileSerial = { 7L }, authorized = { true }, deliver = { effect -> effect() }, now = { u2 },
            eventReceivedAt = mapOf(key to receivedAt), blindFrom = t0, blindUntil = u2,
        )
        assertEquals(SendResult.Sent, adapter(receivedAt = u1).send(parsed.identityHash, "Resposta"))
        assertEquals(
            "vista antes da queda não ganha o prazo da janela",
            SendResult.Unavailable("Evento fora do prazo"),
            adapter(receivedAt = t0 - minute).send(parsed.identityHash, "Resposta"),
        )
    }

    // ---------- (3) 90 min só lista ----------

    @Test
    fun `spec 3 - messages from 90 minutes ago born in blind window are not answered and produce one updated owner notice`() = runBlocking {
        val t0 = baseClock
        val tReturn = t0 + 100 * minute
        clock = tReturn
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturn
            lastAliveAt = tReturn
        }

        val sentAt = t0 + 10 * minute // 90 min atrás
        // 1º cliente (Ana, nome confirmado no cadastro).
        val mAna = event("over-ana", "oi", time = sentAt)
        assertNull(processor().process(batch(chatAna, "Ana Zap", mAna), receivedAt = mapOf(mAna.eventKey to tReturn)))
        assertTrue(fake.sent.isEmpty())
        flushNotice()
        val first = requireNotNull(notice())
        assertEquals("1 cliente ficou sem resposta", first.title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana. Responda pelo WhatsApp.",
            first.bigText(),
        )
        assertTrue("setOnlyAlertOnce ativo", first.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.VISIBILITY_PRIVATE, first.visibility)
        assertEquals("1 cliente ficou sem resposta", first.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())

        // 2º cliente (João, nome não confirmado -> usa rótulo do contato via safeConversationName).
        val mJoao = event("over-joao", "bom dia", time = sentAt + 1_000L)
        assertNull(processor().process(batch(chatJoao, "João", mJoao), receivedAt = mapOf(mJoao.eventKey to tReturn)))

        // 3º cliente (Pedro, conversa nova sem vínculo -> usa rótulo via safeConversationName, sem criar vínculo).
        val mPedro = event("over-pedro", "tem horário?", time = sentAt + 2_000L)
        assertNull(processor().process(batch(chatPedro, "Pedro", mPedro), receivedAt = mapOf(mPedro.eventKey to tReturn)))
        assertNull("lista à dona não cria vínculo novo para conversa antiga", bindings.get(chatPedro))

        // Conversas bloqueadas, pausadas, mídia e robô desligado/sem licença NÃO entram na lista.
        val mBlk = event("over-blk", "oi", time = sentAt)
        val mPsd = event("over-psd", "oi", time = sentAt)
        val mMedia = event("over-media", "📷 Foto", time = sentAt, media = true)
        assertNull(processor().process(batch(chatBlocked, "Bloqueado", mBlk), receivedAt = mapOf(mBlk.eventKey to tReturn)))
        assertNull(processor().process(batch(chatPaused, "Pausado", mPsd), receivedAt = mapOf(mPsd.eventKey to tReturn)))
        assertNull(processor().process(batch("wa:" + "f".repeat(64), "Mídia", mMedia), receivedAt = mapOf(mMedia.eventKey to tReturn)))
        val mNoLicense = event("over-nolic", "oi", time = sentAt)
        assertNull(
            processor(enabled = { false }).process(
                batch("wa:" + "1".repeat(64), "Sem Licença", mNoLicense),
                receivedAt = mapOf(mNoLicense.eventKey to tReturn),
            ),
        )

        // Mesma cliente (Ana) chegando de novo na varredura não duplica.
        assertNull(processor().process(batch(chatAna, "Ana Zap", mAna), receivedAt = mapOf(mAna.eventKey to tReturn)))

        flushNotice()
        assertTrue("nenhuma mensagem de 90 min foi respondida", fake.sent.isEmpty())
        assertEquals("uma notificação única por janela", 1, shadowOf(manager).allNotifications.size)
        val consolidated = requireNotNull(notice())
        assertEquals("3 clientes ficaram sem resposta", consolidated.title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana, João e Pedro. Responda pelo WhatsApp.",
            consolidated.bigText(),
        )
        assertFalse("sem pedido de desculpa no texto", consolidated.bigText().contains("desculp", ignoreCase = true))
    }

    // ---------- (4) vista antes da queda segue regra atual ----------

    @Test
    fun `spec 4 - message seen before the outage follows regular rule and never uses blind window`() = runBlocking {
        val t0 = baseClock
        val tReturn = t0 + 45 * minute
        clock = tReturn
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturn
            lastAliveAt = tReturn
        }

        // Caso A: já estava em inbound_events com receivedAt antes da queda -> passou de 30 min -> não responde nem lista.
        val mDb = event("seen-before-db", "oi", time = t0 + 5 * minute) // 40 min atrás
        db.dao().insertEvent(InboundEventEntity(mDb.eventKey, t0 + 5 * minute + 1_000L))
        assertNull(processor().process(batch(chatAna, "Ana", mDb), receivedAt = mapOf(mDb.eventKey to tReturn)))
        assertTrue(fake.sent.isEmpty())
        flushNotice()
        assertNull(notice())

        // Caso B: vista em memória antes de blindUntil (sem linha no banco) -> passou de 30 min -> não responde nem lista.
        val mMem = event("seen-before-mem", "oi", time = t0 + 5 * minute)
        assertNull(processor().process(batch(chatAna, "Ana", mMem), receivedAt = mapOf(mMem.eventKey to t0 + 6 * minute)))
        assertTrue(fake.sent.isEmpty())
        flushNotice()
        assertNull(notice())

        // Caso C: vista antes da queda há 20 min (chegou fresca) -> segue regra normal de 30 min e responde.
        val mFreshBefore = event("seen-before-20m", "oi", time = tReturn - 20 * minute)
        assertEquals(
            SendResult.Sent,
            processor().process(
                batch(chatAna, "Ana", mFreshBefore),
                receivedAt = mapOf(mFreshBefore.eventKey to mFreshBefore.timestamp + 1_000L),
            ),
        )
        assertEquals(1, fake.sent.size)

        // Caso D: mensagem de 90 min que já estava em inbound_events não entra na lista à dona.
        val tReturnLong = t0 + 100 * minute
        clock = tReturnLong
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturnLong
            lastAliveAt = tReturnLong
        }
        val m90Seen = event("seen-before-90m", "oi", time = t0 + 10 * minute)
        db.dao().insertEvent(InboundEventEntity(m90Seen.eventKey, t0 + 10 * minute + 1_000L))
        assertNull(processor().process(batch(chatJoao, "João", m90Seen), receivedAt = mapOf(m90Seen.eventKey to tReturnLong)))
        flushNotice()
        assertNull("já vista antes da queda não entra na lista", notice())
    }

    // ---------- (5) "Você" depois -> pausa, não responde, não lista ----------

    @Test
    fun `spec 5 - owner reply afterwards pauses conversation and neither answers nor lists`() = runBlocking {
        // Caso A: mensagem de 40 min (seria respondível) + "Você" depois -> pausa e não responde.
        val t0 = baseClock
        val tReturn40 = t0 + 50 * minute
        clock = tReturn40
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturn40
            lastAliveAt = tReturn40
        }
        val m40 = event("own-case-40", "oi", time = t0 + 10 * minute)
        val ownAfter40 = event("own-reply-40", "Pode vir às 15h", time = t0 + 30 * minute, own = true)
        assertNull(
            processor().process(
                batch(chatAna, "Ana", m40, ownAfter40),
                receivedAt = mapOf(m40.eventKey to tReturn40, ownAfter40.eventKey to tReturn40),
            ),
        )
        assertTrue("conversa precisa ficar pausada pela fala do dono", bindings.get(chatAna)!!.paused)
        assertTrue(fake.sent.isEmpty())
        flushNotice()
        assertNull(notice())

        // Caso B: mensagem de 90 min (iria para a lista) + "Você" de 30 min atrás -> pausa, não responde e não lista.
        val tReturn90 = t0 + 100 * minute
        clock = tReturn90
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturn90
            lastAliveAt = tReturn90
        }
        val m90 = event("own-case-90", "oi", time = t0 + 10 * minute)
        val ownAfter90 = event("own-reply-90", "Já te respondi por aqui", time = t0 + 70 * minute, own = true)
        assertNull(
            processor().process(
                batch(chatJoao, "João", m90, ownAfter90),
                receivedAt = mapOf(m90.eventKey to tReturn90, ownAfter90.eventKey to tReturn90),
            ),
        )
        assertTrue("conversa precisa ficar pausada mesmo com mensagem do cliente acima de 60 min", bindings.get(chatJoao)!!.paused)
        assertTrue(fake.sent.isEmpty())
        flushNotice()
        assertNull("com fala do dono depois, o cliente não entra na lista", notice())

        // Caso C: conversa nova com msg de 90 min + "Você" de 80 min atrás -> não responde e não lista.
        val m90New = event("own-case-90-new", "oi", time = t0 + 10 * minute)
        val own80 = event("own-reply-80-new", "Já atendi", time = t0 + 20 * minute, own = true)
        assertNull(
            processor().process(
                batch(chatPedro, "Pedro", m90New, own80),
                receivedAt = mapOf(m90New.eventKey to tReturn90, own80.eventKey to tReturn90),
            ),
        )
        assertTrue(fake.sent.isEmpty())
        flushNotice()
        assertNull("fala humana depois da mensagem de 90 min também impede listar", notice())
    }

    // ---------- (6) robô desligado no meio não abre janela ----------

    @Test
    fun `spec 6 - robot disabled or paused in between keeps heartbeat fresh and does not open blind window`() = runBlocking {
        val t0 = baseClock
        clock = t0
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()
            assertEquals(t0, watchState().lastAliveAt)

            // Parte A: dona desliga/pausa o robô no meio, mas o ouvinte segue vivo recebendo notificações de outros apps.
            settings().paused = true
            clock = t0 + 15 * minute
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals("sinal de vida continua gravando com robô pausado", clock, watchState().lastAliveAt)

            settings().operationalEnabled = false
            clock = t0 + 35 * minute
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals("sinal de vida continua gravando com robô desligado", clock, watchState().lastAliveAt)
            assertEquals(0L, watchState().blindFrom)
            assertEquals(0L, watchState().blindUntil)

            // Dona religa o robô: não houve cegueira, mensagem de 20 min atrás não é respondida.
            settings().operationalEnabled = true
            settings().paused = false
            val mMid = event("mid-off", "oi", time = t0 + 15 * minute)
            assertNull(processor().process(batch(chatAna, "Ana", mMid), receivedAt = mapOf(mMid.eventKey to clock)))
            assertTrue(fake.sent.isEmpty())

            // Parte B: mesmo que o ouvinte desconecte e reconecte enquanto o robô está desligado/pausado, não abre janela.
            settings().paused = true
            service.onListenerDisconnected()
            assertEquals(clock, watchState().lastAliveAt)

            clock += 40 * minute
            service.onListenerConnected()
            assertEquals("reconexão com robô pausado não abre janela", 0L, watchState().blindFrom)
            assertEquals("reconexão com robô pausado não abre janela", 0L, watchState().blindUntil)
            assertEquals("mas atualiza o sinal de vida", clock, watchState().lastAliveAt)
        } finally {
            controller.destroy()
        }
    }

    // ---------- sinal de vida no máximo 1x/min, instância destruída e vigia ----------

    @Test
    fun `heartbeat writes at most once per minute from any app, ignores late notification after destroy and watchdog requires live instance`() {
        val t0 = baseClock
        clock = t0
        settings().apply {
            operationalEnabled = false
            paused = true
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var destroyed = false
        try {
            val service = controller.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.rebindRequester = { }
            service.listenerAccessReader = { true }

            // 1ª notificação de outro app grava imediatamente (mesmo com robô desligado).
            service.onNotificationPosted(otherAppSbn(postTime = t0))
            assertEquals(t0, watchState().lastAliveAt)

            // Dentro de 1 minuto (30s e 59,999s) NÃO grava de novo.
            clock = t0 + 30_000L
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals(t0, watchState().lastAliveAt)

            clock = t0 + OperationalEventAge.HEARTBEAT_MIN_INTERVAL_MS - 1L
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals(t0, watchState().lastAliveAt)

            // Com exato 1 minuto grava.
            clock = t0 + OperationalEventAge.HEARTBEAT_MIN_INTERVAL_MS
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals(t0 + OperationalEventAge.HEARTBEAT_MIN_INTERVAL_MS, watchState().lastAliveAt)

            // Instância viva conectada: tique do vigia grava sinal de vida (mesmo com robô desligado).
            service.onListenerConnected()
            clock += 2 * minute
            RobotWatchdog.run(context)
            assertEquals("vigia grava sinal de vida com instância viva conectada", clock, watchState().lastAliveAt)

            // onListenerDisconnected grava sinal de vida na hora (mesmo abaixo de 1 min do último).
            clock += 10_000L
            service.onListenerDisconnected()
            val disconnectedAt = clock
            assertEquals(disconnectedAt, watchState().lastAliveAt)

            // Sem instância viva (activeInstance == null), mesmo com flag de MessagingSettings ligada, vigia NÃO grava.
            settings().setListenerConnected(true)
            clock += 5 * minute
            RobotWatchdog.run(context)
            assertEquals(
                "vigia usa a instância viva em memória, nunca a flag em disco/settings",
                disconnectedAt,
                watchState().lastAliveAt,
            )

            // No Android, NotificationListenerService.onDestroy() chama onListenerDisconnected() antes de
            // super.onDestroy(), gravando uma vez o sinal de vida da destruição. Depois disso, uma notificação
            // atrasada recebida pela instância destruída não altera lastAliveAt.
            destroyed = true
            controller.destroy()
            val afterDestroy = watchState().lastAliveAt
            clock += 5 * minute
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals("notificação atrasada após onDestroy não altera sinal de vida", afterDestroy, watchState().lastAliveAt)
        } finally {
            if (!destroyed) controller.destroy()
        }
    }

    // ---------- janela limpa depois de 60 min ----------

    @Test
    fun `blind window stays active up to 60 minutes after blindUntil and clears right after`() = runBlocking {
        val t0 = baseClock
        val tReturn = t0 + 20 * minute
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturn
            lastAliveAt = tReturn
        }

        // Exatamente 60 min após blindUntil: janela ainda ativa.
        clock = tReturn + OperationalEventAge.BLIND_ANSWER_LIMIT_MS
        assertEquals(t0 to tReturn, watchState().activeBlindWindow(clock))
        assertEquals(t0, watchState().blindFrom)
        assertEquals(tReturn, watchState().blindUntil)

        // 60 min + 1 ms após blindUntil: processador limpa a janela e não responde mensagem que nasceu no escuro.
        clock = tReturn + OperationalEventAge.BLIND_ANSWER_LIMIT_MS + 1L
        val m = event("after-window-clear", "oi", time = tReturn)
        assertNull(processor().process(batch(chatAna, "Ana", m), receivedAt = mapOf(m.eventKey to tReturn)))
        assertTrue(fake.sent.isEmpty())
        assertEquals(0L, watchState().blindFrom)
        assertEquals(0L, watchState().blindUntil)
        flushNotice()
        assertNull(notice())

        // onNotificationPosted após 60 min + 1 ms também limpa a janela vencida em disco.
        watchState().apply {
            blindFrom = t0
            blindUntil = tReturn
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.clock = { clock }
            service.onNotificationPosted(otherAppSbn(postTime = clock))
            assertEquals(0L, watchState().blindFrom)
            assertEquals(0L, watchState().blindUntil)
        } finally {
            controller.destroy()
        }
    }

    // ---------- aviso à dona: textos, "e mais N", WhatsApp Business + fallback e canal bloqueado ----------

    @Test
    fun `blind window notice formats up to 5 names then e mais N, opens WhatsApp Business with MainActivity fallback and respects blocked channel`() {
        assertEquals("1 cliente ficou sem resposta", BlindWindowNotice.title(1))
        assertEquals("3 clientes ficaram sem resposta", BlindWindowNotice.title(3))
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana. Responda pelo WhatsApp.",
            BlindWindowNotice.text(listOf("Ana")),
        )
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana e João. Responda pelo WhatsApp.",
            BlindWindowNotice.text(listOf("Ana", "João")),
        )
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana, João e Pedro. Responda pelo WhatsApp.",
            BlindWindowNotice.text(listOf("Ana", "João", "Pedro")),
        )
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana, João, Pedro, Lucas e Carla. Responda pelo WhatsApp.",
            BlindWindowNotice.text(listOf("Ana", "João", "Pedro", "Lucas", "Carla")),
        )
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana, João, Pedro, Lucas, Carla e mais 1. Responda pelo WhatsApp.",
            BlindWindowNotice.text(listOf("Ana", "João", "Pedro", "Lucas", "Carla", "Bruno")),
        )
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana, João, Pedro, Lucas, Carla e mais 3. Responda pelo WhatsApp.",
            BlindWindowNotice.text(listOf("Ana", "João", "Pedro", "Lucas", "Carla", "Bruno", "Diego", "Eva")),
        )

        // Sem WhatsApp Business instalado -> fallback abre MainActivity.
        val window1 = baseClock + 100 * minute
        assertTrue(BlindWindowNotice(context, now = { clock }).record(window1, chatAna, "Ana"))
        flushNotice()
        val fallbackOpen = shadowOf(requireNotNull(notice()?.contentIntent))
        assertTrue(fallbackOpen.isActivityIntent)
        assertEquals(MainActivity::class.java.name, fallbackOpen.savedIntent.component?.className)
        assertTrue("FLAG_IMMUTABLE", fallbackOpen.flags and PendingIntent.FLAG_IMMUTABLE != 0)

        // Com WhatsApp Business instalado -> toque abre com.whatsapp.w4b.
        val w4bComponent = ComponentName(WHATSAPP_BUSINESS_PACKAGE, "com.whatsapp.Main")
        val pm = shadowOf(context.packageManager)
        pm.addActivityIfNotPresent(w4bComponent)
        pm.addIntentFilterForActivity(
            w4bComponent,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
        assertTrue(BlindWindowNotice(context, now = { clock }).record(window1, chatJoao, "João"))
        flushNotice()
        val w4bOpen = shadowOf(requireNotNull(notice()?.contentIntent))
        assertEquals(
            WHATSAPP_BUSINESS_PACKAGE,
            w4bOpen.savedIntent.component?.packageName ?: w4bOpen.savedIntent.`package`,
        )
        assertEquals("2 clientes ficaram sem resposta", requireNotNull(notice()).title())

        // Nome técnico (wa:...) nunca vaza na lista: safeConversationName cai em "Contato".
        runBlocking {
            val t0 = baseClock
            val tReturn = t0 + 100 * minute
            clock = tReturn
            watchState().apply {
                blindFrom = t0
                blindUntil = tReturn
                lastAliveAt = tReturn
            }
            val rawChat = "wa:" + "9".repeat(64)
            val mTech = event("over-tech", "oi", time = t0 + 10 * minute)
            assertNull(
                processor().process(
                    batch(rawChat, rawChat, mTech),
                    receivedAt = mapOf(mTech.eventKey to tReturn),
                ),
            )
            flushNotice()
            val text = requireNotNull(notice()).bigText()
            assertFalse("id técnico nunca pode aparecer no aviso: $text", text.contains("wa:"))
            assertTrue("fallback seguro de safeConversationName: $text", text.contains("Contato"))
        }

        // Nova janela reinicia a lista de nomes.
        val window2 = window1 + 120 * minute
        assertTrue(BlindWindowNotice(context, now = { clock }).record(window2, chatPedro, "Pedro"))
        flushNotice()
        assertEquals("1 cliente ficou sem resposta", requireNotNull(notice()).title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Pedro. Responda pelo WhatsApp.",
            requireNotNull(notice()).bigText(),
        )

        // Canal bloqueado não posta e devolve false.
        BlindWindowNotice(context).clear()
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        manager.createNotificationChannel(
            NotificationChannel(BlindWindowNotice.CHANNEL_ID, "bloqueado", NotificationManager.IMPORTANCE_NONE),
        )
        assertFalse(BlindWindowNotice(context, now = { clock }).record(window2 + 1_000L, chatAna, "Ana"))
        flushNotice()
        assertNull(notice())
    }

    // ---------- consolidação de atualizações rápidas (evita descarte "Shedding update" do Android) ----------

    @Test
    fun `seven clients recorded in rapid succession produce a single notify with 5 names and e mais 2`() {
        val posted = mutableListOf<Pair<Int, Notification>>()
        val windowUntil = baseClock + 100 * minute
        val clients = listOf(
            "wa:" + "1".repeat(64) to "Ana",
            "wa:" + "2".repeat(64) to "João",
            "wa:" + "3".repeat(64) to "Pedro",
            "wa:" + "4".repeat(64) to "Lucas",
            "wa:" + "5".repeat(64) to "Carla",
            "wa:" + "6".repeat(64) to "Bruno",
            "wa:" + "7".repeat(64) to "Diego",
        )
        for ((index, entry) in clients.withIndex()) {
            if (index > 0) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100L))
            }
            assertTrue(
                BlindWindowNotice(context, now = { clock }) { id, notification ->
                    posted += id to notification
                }.record(windowUntil, entry.first, entry.second),
            )
        }
        // Faltando 1 ms para o atraso de consolidação após o 7º cliente: nenhum notify saiu (agendamentos anteriores removidos).
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS - 1L))
        assertTrue("nenhum notify antes do atraso de consolidação", posted.isEmpty())

        // Ao completar o atraso, sai UM único notify com os 7 clientes (5 nomes + "e mais 2").
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
        assertEquals("7 clientes em sequência rápida geram UM único notify", 1, posted.size)
        val (id, notification) = posted.single()
        assertEquals(BlindWindowNotice.NOTIFICATION_ID, id)
        assertEquals("7 clientes ficaram sem resposta", notification.title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana, João, Pedro, Lucas, Carla e mais 2. Responda pelo WhatsApp.",
            notification.bigText(),
        )

        // Avançar mais tempo não produz disparos extras.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(1, posted.size)
    }

    // ---------- pausa à noite, morte, despausa antes da reconexão ----------

    @Test
    fun `unpausing after process death stamps heartbeat so blind window never starts before robot was re-enabled`() = runBlocking {
        // À noite: robô conectado e ligado grava sinal de vida em t0; dona pausa e processo morre.
        val t0 = baseClock
        clock = t0
        val controller1 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service1 = controller1.get()
            service1.clock = { clock }
            service1.activeNotificationsProvider = { emptyArray() }
            service1.rebindRequester = { }
            service1.listenerAccessReader = { true }
            service1.onListenerConnected()
            assertEquals(t0, watchState().lastAliveAt)

            settings().setPausedByOwner(context, true)
            assertTrue(settings().paused)
        } finally {
            controller1.destroy()
        }

        // De manhã (8 h depois), com o ouvinte ainda desconectado, a dona despausa o robô.
        val tUnpause = t0 + 8 * 60 * minute
        clock = tUnpause
        settings().setPausedByOwner(context, false)
        assertFalse(settings().paused)
        assertEquals("transição pausado->ligado grava sinal de vida com force=true", tUnpause, watchState().lastAliveAt)

        // Reconexão 2 h depois do despausar.
        val tReturn = tUnpause + 2 * 60 * minute
        clock = tReturn
        val controller2 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service2 = controller2.get()
            service2.clock = { clock }
            service2.activeNotificationsProvider = { emptyArray() }
            service2.rebindRequester = { }
            service2.listenerAccessReader = { true }
            service2.onListenerConnected()

            assertEquals("janela nunca começa antes do robô ser religado", tUnpause, watchState().blindFrom)
            assertEquals(tReturn, watchState().blindUntil)

            // Mensagem de 40 min ANTES do despausar: NÃO responde e NÃO entra na lista.
            val mBeforeUnpause = event("before-unpause-40m", "oi", time = tUnpause - 40 * minute)
            assertNull(
                processor().process(
                    batch(chatAna, "Ana", mBeforeUnpause),
                    receivedAt = mapOf(mBeforeUnpause.eventKey to tReturn),
                ),
            )
            flushNotice()
            assertTrue("mensagem de antes do despausar não responde", fake.sent.isEmpty())
            assertNull("mensagem de antes do despausar não entra na lista à dona", notice())

            // Controle positivo: mensagem DEPOIS do despausar (> 60 min atrás) entra normalmente na lista.
            val mAfterUnpauseOverdue = event("after-unpause-90m", "tem horário?", time = tUnpause + 30 * minute)
            assertNull(
                processor().process(
                    batch(chatJoao, "João", mAfterUnpauseOverdue),
                    receivedAt = mapOf(mAfterUnpauseOverdue.eventKey to tReturn),
                ),
            )
            flushNotice()
            val ownerNotice = requireNotNull(notice())
            assertEquals("1 cliente ficou sem resposta", ownerNotice.title())
            assertTrue("só quem escreveu após religar entra na lista: ${ownerNotice.bigText()}", ownerNotice.bigText().contains("João"))
            assertFalse("quem escreveu durante a pausa não entra na lista: ${ownerNotice.bigText()}", ownerNotice.bigText().contains("Ana"))

            // Controle adicional: mesmo numa reconexão 10 min após despausar (msg com 50 min < 60 min),
            // a mensagem de 40 min antes do despausar continua sem resposta por estar antes de blindFrom.
            val tShortReturn = tUnpause + 10 * minute
            clock = tShortReturn
            watchState().apply {
                blindFrom = tUnpause
                blindUntil = tShortReturn
                lastAliveAt = tShortReturn
            }
            val mBeforeUnpauseShort = event("before-unpause-short", "oi de novo", time = tUnpause - 40 * minute)
            assertNull(
                processor().process(
                    batch(chatAna, "Ana", mBeforeUnpauseShort),
                    receivedAt = mapOf(mBeforeUnpauseShort.eventKey to tShortReturn),
                ),
            )
            assertTrue("mensagem anterior ao despausar não responde nem abaixo de 60 min", fake.sent.isEmpty())
        } finally {
            controller2.destroy()
        }
    }

    // ---------- 2ª queda que junta as janelas: o aviso à dona não perde quem já estava na lista ----------

    @Test
    fun `second outage joining the windows keeps the clients already listed in the owner notice`() = runBlocking {
        val t0 = baseClock
        watchState().recordAlive(t0, force = true)
        val u1 = t0 + 100 * minute
        clock = u1
        assertTrue(watchState().onListenerConnectedHeartbeat(at = u1))
        val mAna = event("join-ana", "oi", time = t0 + 10 * minute)
        assertNull(processor().process(batch(chatAna, "Ana Zap", mAna), receivedAt = mapOf(mAna.eventKey to u1)))
        flushNotice()
        assertEquals("1 cliente ficou sem resposta", requireNotNull(notice()).title())

        // O robô cai de novo logo depois e volta em u2: as janelas se juntam (mesmo blindFrom, blindUntil avança).
        watchState().recordAlive(u1 + minute, force = true)
        val u2 = u1 + 3 * minute
        clock = u2
        assertTrue(watchState().onListenerConnectedHeartbeat(at = u2))
        assertEquals(t0, watchState().blindFrom)

        val mJoao = event("join-joao", "bom dia", time = t0 + 20 * minute)
        assertNull(processor().process(batch(chatJoao, "João", mJoao), receivedAt = mapOf(mJoao.eventKey to u2)))
        flushNotice()
        val joined = requireNotNull(notice())
        assertEquals("a lista continua com a Ana e ganha o João", "2 clientes ficaram sem resposta", joined.title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana e João. Responda pelo WhatsApp.",
            joined.bigText(),
        )
        assertTrue(fake.sent.isEmpty())
    }

    // ---------- fala da dona no escuro com mais de 60 min na reconexão ainda pausa a conversa ----------

    private fun reopenWindow(from: Long, until: Long) {
        clock = until
        watchState().apply {
            blindFrom = from
            blindUntil = until
            lastAliveAt = until
        }
    }

    @Test
    fun `owner reply older than 60 minutes at reconnect still pauses the chat when the client wrote within an hour of it`() = runBlocking {
        // O robô morre às 08:50 (t0), a dona responde às 08:58, a cliente escreve às 09:30 e o ouvinte volta às 10:00.
        val t0 = baseClock
        reopenWindow(from = t0, until = t0 + 70 * minute)
        val own = event("late-own", "Pode vir às 15h", time = t0 + 8 * minute, own = true)
        val client = event("late-client", "quero esse horário", time = t0 + 40 * minute)

        assertNull(
            processor().process(
                batch(chatAna, "Ana", own, client),
                receivedAt = mapOf(own.eventKey to clock, client.eventKey to clock),
            ),
        )
        assertTrue("a dona falou antes (pausa vai até 09:58): o robô não responde por cima", fake.sent.isEmpty())
        assertTrue("a conversa fica pausada pela fala da dona", bindings.get(chatAna)!!.paused)
    }

    @Test
    fun `owner reply older than 60 minutes does not pause when the client wrote an hour or more after it`() = runBlocking {
        val t0 = baseClock
        reopenWindow(from = t0, until = t0 + 120 * minute)
        val own = event("old-own", "Pode vir às 15h", time = t0 + 8 * minute, own = true)
        // 60 min exatos depois da fala: a pausa de 1 hora já tinha acabado (pauseExpired usa >= 60 min).
        val client = event("after-pause-client", "quero esse horário", time = t0 + 68 * minute)

        assertEquals(
            SendResult.Sent,
            processor().process(
                batch(chatAna, "Ana", own, client),
                receivedAt = mapOf(own.eventKey to clock, client.eventKey to clock),
            ),
        )
        assertFalse(bindings.get(chatAna)!!.paused)
    }

    @Test
    fun `chat paused by the owner before the outage is not resumed to answer a message that arrived inside the pause`() = runBlocking {
        // Dona fala às 08:40 (vista ao vivo), o robô morre às 08:50, a cliente escreve às 09:20 e o ouvinte volta às 09:55.
        val t0 = baseClock
        assertTrue(bindings.pause(chatAna, now = t0 - 10 * minute))
        reopenWindow(from = t0, until = t0 + 65 * minute)
        val client = event("inside-pause-client", "oi", time = t0 + 30 * minute)

        assertNull(processor().process(batch(chatAna, "Ana", client), receivedAt = mapOf(client.eventKey to clock)))
        assertTrue("a mensagem chegou dentro da hora da pausa: sem resposta", fake.sent.isEmpty())
    }

    // ---------- sem licença a janela abre, mas o robô não responde: o que chegou sem licença não ressuscita depois ----------

    @Test
    fun `without license nothing is answered in the window and the messages are not revived once the license is back`() = runBlocking {
        val t0 = baseClock
        reopenWindow(from = t0, until = t0 + 30 * minute)
        val msg = event("no-license-in-window", "oi", time = t0 + 10 * minute)

        assertNull(
            processor(enabled = { false }).process(batch(chatAna, "Ana", msg), receivedAt = mapOf(msg.eventKey to clock)),
        )
        assertTrue("sem licença o robô não responde", fake.sent.isEmpty())

        // Licença volta (ativação) e a mesma notificação é relida: a mensagem já foi consumida, não é respondida.
        assertNull(processor().process(batch(chatAna, "Ana", msg), receivedAt = mapOf(msg.eventKey to clock)))
        assertTrue("o que chegou sem licença não é respondido depois", fake.sent.isEmpty())
    }

    @Test
    fun `owner reply older than 60 minutes carried from a replaced notification still pauses the chat`() = runBlocking {
        // Mesma situação, mas a fala da dona veio de uma versão ANTERIOR da notificação que a fila substituiu.
        val t0 = baseClock
        reopenWindow(from = t0, until = t0 + 70 * minute)
        val own = event("carried-late-own", "Pode vir às 15h", time = t0 + 8 * minute, own = true)
        val client = event("carried-late-client", "quero esse horário", time = t0 + 40 * minute)

        assertNull(
            processor().process(
                batch(chatAna, "Ana", client),
                receivedAt = mapOf(own.eventKey to clock, client.eventKey to clock),
                carriedOwnEvents = listOf(own),
            ),
        )
        assertTrue("a dona falou antes: o robô não responde por cima", fake.sent.isEmpty())
        assertTrue("a conversa fica pausada pela fala carregada", bindings.get(chatAna)!!.paused)
    }

    @Test
    fun `carried owner reply older than 60 minutes does not pause when the client wrote an hour or more after it`() = runBlocking {
        val t0 = baseClock
        reopenWindow(from = t0, until = t0 + 120 * minute)
        val own = event("carried-old-own", "Pode vir às 15h", time = t0 + 8 * minute, own = true)
        val client = event("carried-after-pause-client", "quero esse horário", time = t0 + 68 * minute)

        assertEquals(
            SendResult.Sent,
            processor().process(
                batch(chatAna, "Ana", client),
                receivedAt = mapOf(own.eventKey to clock, client.eventKey to clock),
                carriedOwnEvents = listOf(own),
            ),
        )
        assertFalse(bindings.get(chatAna)!!.paused)
    }

    @Test
    fun `future blind window beyond tolerance is cleared and never wakes up hours later while small skew is preserved`() {
        val state = watchState()
        val farFuture = baseClock + 3 * 60 * minute

        // 1) clearBlindWindowIfExpired limpa janela gravada com relógio horas adiantado.
        state.blindFrom = farFuture - 20 * minute
        state.blindUntil = farFuture
        state.blindResumeAt = farFuture
        assertTrue("janela além da tolerância deve ser limpa", state.clearBlindWindowIfExpired(baseClock))
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)

        // 2) activeBlindWindow limpa em disco ao ver o relógio voltar, para não "acordar" quando a hora alcançá-la.
        state.blindFrom = farFuture - 20 * minute
        state.blindUntil = farFuture
        state.blindResumeAt = farFuture
        assertEquals(0L to 0L, state.activeBlindWindow(baseClock))
        assertEquals("activeBlindWindow limpa blindUntil em disco", 0L, state.blindUntil)
        assertEquals(
            "horas depois a janela futura já limpa não pode acordar",
            0L to 0L,
            state.activeBlindWindow(farFuture + 10 * minute),
        )

        // 3) connectHeartbeat também limpa a janela futura em vez de deixá-la viva.
        state.lastAliveAt = farFuture
        state.blindFrom = farFuture - 20 * minute
        state.blindUntil = farFuture
        state.blindResumeAt = farFuture
        val heartbeat = state.connectHeartbeat(baseClock, openWindow = true)
        assertFalse(heartbeat.opened)
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)
        assertEquals(baseClock, state.lastAliveAt)

        // Controle: janela cujo fim está apenas dentro da tolerância (5 min) não é apagada e segue ativa sob recuo pequeno.
        val smallFuture = baseClock + 5 * minute
        state.blindFrom = smallFuture - 20 * minute
        state.blindUntil = smallFuture
        state.blindResumeAt = smallFuture
        assertFalse(state.clearBlindWindowIfExpired(baseClock))
        assertEquals((smallFuture - 20 * minute) to smallFuture, state.activeBlindWindow(baseClock))
        assertEquals(smallFuture, state.activeBlindResumeAt(baseClock))
        assertEquals("dentro da tolerância a janela segue gravada", smallFuture, state.blindUntil)
        assertEquals(
            (smallFuture - 20 * minute) to smallFuture,
            state.activeBlindWindow(smallFuture + minute),
        )
    }

    // ---------- recuperação do aviso de janela de cegueira após morte do processo ou falha na entrega ----------

    private fun simulateProcessDeathWithBlindNoticeDiskPreserved() {
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
        val snapshot = prefs.all.toMap()
        // clear() cancela o agendamento em memória; restaurar as preferências reproduz o que sobrou gravado no disco.
        BlindWindowNotice(context).clear()
        val editor = prefs.edit()
        for ((key, value) in snapshot) {
            when (value) {
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
            }
        }
        assertTrue(editor.commit())
    }

    @Test
    fun `blind notice lost when process dies during the 1s delay is retried on reconnect with 1s delay and never repeated`() {
        val windowFrom = baseClock + 100 * minute
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatAna, "Ana"))
        simulateProcessDeathWithBlindNoticeDiskPreserved()

        flushNotice()
        assertNull("morte do processo descartou o agendamento em memória", notice())

        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS - 1L))
            assertNull("a nova tentativa na reconexão mantém o atraso de 1 segundo", notice())

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
            val posted = requireNotNull(notice())
            assertEquals("1 cliente ficou sem resposta", posted.title())
            assertEquals(
                "O robô ficou parado e não deu tempo de responder: Ana. Responda pelo WhatsApp.",
                posted.bigText(),
            )

            // Depois de entregue, uma nova reconexão não pode repetir o aviso.
            manager.cancel(BlindWindowNotice.NOTIFICATION_ID)
            service.onListenerConnected()
            flushNotice()
            assertNull("aviso já postado não repete na próxima reconexão", notice())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `failed blind notice delivery stays pending and is retried on next record without repeating after success`() {
        val windowFrom = baseClock + 100 * minute
        var attempts = 0
        var shouldFail = true
        val delivered = mutableListOf<Notification>()
        fun makeNotice() = BlindWindowNotice(context, now = { clock }) { _, notification ->
            attempts++
            if (shouldFail) throw SecurityException("sistema recusou a postagem")
            delivered += notification
        }

        assertTrue(makeNotice().record(windowFrom, chatAna, "Ana"))
        flushNotice()
        assertEquals("tentou entregar após 1 segundo", 1, attempts)
        assertTrue("a primeira tentativa falhou", delivered.isEmpty())

        shouldFail = false
        assertTrue(
            "com a postagem ainda pendente, novo registro do mesmo cliente reagenda a tentativa",
            makeNotice().record(windowFrom, chatAna, "Ana"),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS - 1L))
        assertTrue("mantém o atraso de 1 segundo na nova tentativa", delivered.isEmpty())

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
        assertEquals("entregou na nova tentativa", 1, delivered.size)
        assertEquals("1 cliente ficou sem resposta", delivered.single().title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana. Responda pelo WhatsApp.",
            delivered.single().bigText(),
        )

        assertFalse("depois de entregue, o mesmo cliente não dispara novo aviso", makeNotice().record(windowFrom, chatAna, "Ana"))
        flushNotice()
        assertEquals("sem repetição após entrega bem-sucedida", 1, delivered.size)
    }

    @Test
    fun `legacy blind notice preferences without post_pending never repeat on reconnect or duplicate record`() {
        val windowFrom = baseClock
        val legacyEntries = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", chatAna).put("name", "Ana"))
            .toString()
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", windowFrom)
                .putString("entries", legacyEntries)
                .commit(),
        )

        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()
            flushNotice()
            assertNull("preferência antiga sem post_pending não pode gerar aviso repetido na reconexão", notice())
        } finally {
            controller.destroy()
        }

        assertFalse(
            "preferência antiga sem post_pending não repete para o mesmo cliente",
            BlindWindowNotice(context, now = { clock }).record(windowFrom, chatAna, "Ana"),
        )
        flushNotice()
        assertNull(notice())

        // Novo cliente na mesma janela continua registrando e postando normalmente junto com o anterior.
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatJoao, "João"))
        flushNotice()
        val posted = requireNotNull(notice())
        assertEquals("2 clientes ficaram sem resposta", posted.title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: Ana e João. Responda pelo WhatsApp.",
            posted.bigText(),
        )
    }

    @Test
    fun `retryPending discards pending notice older than 24 hours and still delivers a recent one while paused by owner`() {
        val windowFrom = baseClock
        clock = windowFrom

        // Parte A: janela com mais de 24 h -> descarta a postagem pendente em vez de aparecer dias depois.
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatAna, "Ana"))
        simulateProcessDeathWithBlindNoticeDiskPreserved()

        clock = windowFrom + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L
        val controllerOld = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controllerOld.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()
            flushNotice()
            assertNull("aviso pendente de janela com mais de 24 h deve ser descartado", notice())
        } finally {
            controllerOld.destroy()
        }
        clock = windowFrom + 10 * minute
        assertFalse(
            "após descartado, o aviso antigo não pode voltar a ser agendado",
            BlindWindowNotice(context, now = { clock }).retryPending(),
        )
        flushNotice()
        assertNull(notice())

        // Parte B: dentro de 24 h o aviso sai na reconexão, mesmo com o robô pausado: esperar a pausa acabar o deixaria sem quem o postasse.
        BlindWindowNotice(context).clear()
        clock = windowFrom
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatJoao, "João"))
        simulateProcessDeathWithBlindNoticeDiskPreserved()

        settings().paused = true
        clock = windowFrom + 2 * 60 * minute
        val controllerPaused = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controllerPaused.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()
            flushNotice()
        } finally {
            controllerPaused.destroy()
        }
        val posted = requireNotNull(notice())
        assertEquals("1 cliente ficou sem resposta", posted.title())
        assertEquals(
            "O robô ficou parado e não deu tempo de responder: João. Responda pelo WhatsApp.",
            posted.bigText(),
        )
    }

    @Test
    fun `retryPending still delivers pending notice up to 24 hours when robot is running and does not repeat`() {
        val windowFrom = baseClock
        clock = windowFrom
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatAna, "Ana"))
        simulateProcessDeathWithBlindNoticeDiskPreserved()

        // Exatamente 24 h depois, com o robô rodando: entrega normalmente.
        clock = windowFrom + BlindWindowNotice.PENDING_MAX_AGE_MS
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.clock = { clock }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()
            flushNotice()
            val posted = requireNotNull(notice())
            assertEquals("1 cliente ficou sem resposta", posted.title())
            assertEquals(
                "O robô ficou parado e não deu tempo de responder: Ana. Responda pelo WhatsApp.",
                posted.bigText(),
            )

            // Já entregue: não repete na próxima reconexão nem em chamada direta.
            manager.cancel(BlindWindowNotice.NOTIFICATION_ID)
            service.onListenerConnected()
            assertFalse(BlindWindowNotice(context, now = { clock }).retryPending())
            flushNotice()
            assertNull(notice())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `expired pending and delivered blind notice data are purged from SharedPreferences for LGPD`() {
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
        val windowFrom = baseClock
        clock = windowFrom

        // 1) Pendência expirada (> 24 h) em retryPending() apaga entries, window_from, pending_recorded_at e post_pending.
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatAna, "Ana"))
        assertTrue(prefs.contains("entries"))
        assertTrue(prefs.contains("window_from"))
        simulateProcessDeathWithBlindNoticeDiskPreserved()

        clock = windowFrom + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L
        assertFalse(BlindWindowNotice(context, now = { clock }).retryPending())
        assertTrue("pendência expirada deve remover todas as chaves de blind_window_notice: ${prefs.all}", prefs.all.isEmpty())

        // 2) Após entrega bem-sucedida: mantém dados só até 24 h (dedup/atualização da janela) e expurga após 24 h.
        clock = windowFrom
        assertTrue(BlindWindowNotice(context, now = { clock }).record(windowFrom, chatAna, "Ana"))
        flushNotice()
        assertNotNull(notice())
        assertFalse(prefs.getBoolean("post_pending", true))
        assertEquals(clock, prefs.getLong(BlindWindowNotice.KEY_POSTED_AT, 0L))
        assertTrue("dentro de 24 h mantém entries para juntar 2ª queda", prefs.contains("entries"))
        assertFalse(
            "dentro de 24 h o mesmo cliente não dispara novo aviso",
            BlindWindowNotice(context, now = { clock + 60_000L }).record(windowFrom, chatAna, "Ana"),
        )

        // Exatamente 24 h após a entrega ainda não expurga.
        clock = windowFrom + BlindWindowNotice.PENDING_MAX_AGE_MS
        assertFalse(BlindWindowNotice(context, now = { clock }).retryPending())
        assertTrue(prefs.contains("entries"))

        // 24 h + 1 ms após a entrega: retryPending() expurga mesmo com post_pending == false.
        clock = windowFrom + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L
        assertFalse(BlindWindowNotice(context, now = { clock }).retryPending())
        assertTrue("dados entregues há > 24 h devem ser removidos: ${prefs.all}", prefs.all.isEmpty())

        // 3) Preferência legada sem posted_at (apenas window_from e entries) também é expurgada após 24 h.
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", baseClock)
                .putString("entries", org.json.JSONArray().put(org.json.JSONObject().put("id", chatJoao).put("name", "João")).toString())
                .commit(),
        )
        clock = baseClock + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L
        assertFalse(BlindWindowNotice(context, now = { clock }).retryPending())
        assertTrue("preferência legada entregue há > 24 h deve ser removida: ${prefs.all}", prefs.all.isEmpty())
    }
}
