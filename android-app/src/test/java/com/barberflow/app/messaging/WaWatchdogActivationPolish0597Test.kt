package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.Context
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.activation.isWithinClockJumpLimit
import com.barberflow.app.conversation.ConversationMode
import com.barberflow.app.conversation.MenuSnapshot
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.ProcessResult
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaWatchdogActivationPolish0597Test {
    @get:Rule val temporary = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private var seq = 0

    @Before
    fun setUp() = runBlocking<Unit> {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        RobotWatchdogReceiver.resetTickInFlightForTest()
        MessagingSettings(context).apply {
            setListenerConnected(true)
            operationalEnabled = true
            paused = false
        }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = { }
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", listener)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.cancelAll()

        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 30, menusOnly = true))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("hours", "barber", 3, 540, 1080))
        dao.insertAppointment(
            AppointmentEntity(
                id = "bk-1",
                clientId = "client",
                professionalId = "barber",
                serviceId = "cut",
                startsAtEpochMs = now + 4 * 3_600_000L,
                endsAtEpochMs = now + 4 * 3_600_000L + 1_800_000L,
                status = "CONFIRMED",
            ),
        )
    }

    @After
    fun tearDown() {
        db.close()
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        RobotWatchdogReceiver.resetTickInFlightForTest()
        RobotWatchdog.cancel(context)
        KeepAlive.resetPendingForTest()
        MessagingSettings(context).setListenerConnected(false)
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        notifications.cancelAll()
    }

    private suspend fun send(
        coordinator: PersistentConversationCoordinator,
        text: String,
        chat: String,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult = coordinator.process(
        eventId = "polish0597-${seq++}",
        conversationId = chat,
        clientId = "client",
        text = text,
        now = now,
        preservePendingPrompt = preservePendingPrompt,
    )

    private fun testNotification(body: String): Notification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, 1_000L, peer))
        return Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat-obs")
            .setStyle(style)
            .build()
    }

    // ---------- 1. RobotWatchdog.onBootOrUpdate (1ª leitura UNREADABLE) ----------

    @Test
    fun `onBootOrUpdate blocks KeepAlive on first UNREADABLE read for every activation alert kind`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        robotLicenseProvider = { throw IllegalStateException("disco ocupado") }

        val activationKinds = listOf(
            RobotAlertKind.ATIVACAO,
            RobotAlertKind.TESTE_VENCIDO,
            RobotAlertKind.PLANO_VENCIDO,
        )
        for (kind in activationKinds) {
            for (trayCleared in listOf(true, false)) {
                notifications.cancelAll()
                context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
                RobotAlerts.resetBootAlertClearedForTest()
                KeepAlive.resetPendingForTest()
                starts = 0
                if (trayCleared) {
                    assertTrue(RobotAlerts(context).raise(kind))
                } else {
                    state.activeAlertKind = kind.name
                }
                state.setKeepAliveLicenseState(
                    stoppedForLicense = false,
                    stoppedForUnconfirmedClock = false,
                    startRefused = true,
                )

                RobotWatchdog.onBootOrUpdate(context, trayCleared = trayCleared)

                assertEquals("$kind trayCleared=$trayCleared deve bloquear KeepAlive.start", 0, starts)
                assertFalse("$kind trayCleared=$trayCleared deve limpar startRefused", state.keepAliveStartRefused)
                assertFalse("$kind trayCleared=$trayCleared preserva stoppedForLicense", state.keepAliveStoppedForLicense)
                assertEquals(kind.name, state.activeAlertKind)
            }
        }
    }

    @Test
    fun `onBootOrUpdate still starts KeepAlive on first UNREADABLE read for non-activation alert or no alert`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        robotLicenseProvider = { throw IllegalStateException("disco ocupado") }

        // Sem alerta ativo.
        state.setKeepAliveLicenseState(
            stoppedForLicense = false,
            stoppedForUnconfirmedClock = false,
            startRefused = false,
        )
        RobotWatchdog.onBootOrUpdate(context, trayCleared = false)
        assertEquals(1, starts)

        // Alerta operacional (não é de ativação): continua subindo normalmente.
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        RobotWatchdog.onBootOrUpdate(context, trayCleared = false)
        assertEquals(2, starts)
    }

    @Test
    fun `onBootOrUpdate clears startRefused and keeps KeepAlive stopped on first UNREADABLE when stoppedForLicense or paused`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        robotLicenseProvider = { throw IllegalStateException("disco ocupado") }

        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = false,
            startRefused = true,
        )
        RobotWatchdog.onBootOrUpdate(context, trayCleared = false)
        assertEquals(0, starts)
        assertFalse(state.keepAliveStartRefused)
        assertTrue(state.keepAliveStoppedForLicense)

        state.setKeepAliveLicenseState(
            stoppedForLicense = false,
            stoppedForUnconfirmedClock = false,
            startRefused = true,
        )
        settings.paused = true
        RobotWatchdog.onBootOrUpdate(context, trayCleared = false)
        assertEquals(0, starts)
        assertFalse(state.keepAliveStartRefused)
    }

    // ---------- 2. PersistentConversationCoordinator (agendar/reagendar/cancelar + SPACE_RUN) ----------

    @Test
    fun `MAIN accepts formatted agendar and rejects interrogative with pendingPrompt active`() = runBlocking<Unit> {
        for (cmd in listOf("*agendar*", "agendar!", " _agendar!)_ ")) {
            val coordinator = PersistentConversationCoordinator(db, operational = true)
            val chat = "main-ok-${seq++}"
            val main = send(coordinator, "oi", chat)
            val pendingId = checkNotNull(main.outboxId)
            val res = send(coordinator, cmd, chat, preservePendingPrompt = true)
            assertNotNull("$cmd deve furar pendingPrompt", res.reply)
            assertNotEquals(pendingId, res.outboxId)
            assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
            assertEquals(Step.SERVICE, res.session.step)
            assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
            assertFalse(res.unrecognizedInput)
        }

        for (bad in listOf("agendar?", "*agendar?*", "!agendar")) {
            val coordinator = PersistentConversationCoordinator(db, operational = true)
            val chat = "main-bad-${seq++}"
            val main = send(coordinator, "oi", chat)
            val pendingId = checkNotNull(main.outboxId)
            val swallowed = send(coordinator, bad, chat, preservePendingPrompt = true)
            assertNull("$bad deve ser engolido com pendingPrompt ativo", swallowed.reply)
            assertEquals(pendingId, swallowed.outboxId)
            assertEquals("PENDING", db.dao().outboxMessage(pendingId)?.state)
            assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)

            val rejected = send(coordinator, bad, chat, preservePendingPrompt = false)
            assertTrue("$bad deve ser recusado sem pendingPrompt", rejected.unrecognizedInput)
            assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        }
    }

    @Test
    fun `MAIN with undelivered menu advances on formatted agendar and rejects interrogative`() = runBlocking<Unit> {
        val chat = "main-undelivered-${seq++}"
        val first = PersistentConversationCoordinator(db, operational = true)
        val main = send(first, "oi", chat)
        assertEquals("PENDING", db.dao().outboxMessage(checkNotNull(main.outboxId))?.state)

        // Novo coordenador simula outro lote sem enqueuedOutboxIds: menuUndelivered == true.
        val second = PersistentConversationCoordinator(db, operational = true)
        val res = send(second, "*agendar*", chat, preservePendingPrompt = true)
        assertEquals(Step.SERVICE, res.session.step)
        assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        assertFalse(res.unrecognizedInput)

        val chatBad = "main-undelivered-bad-${seq++}"
        send(first, "oi", chatBad)
        val bad = send(second, "agendar?", chatBad, preservePendingPrompt = true)
        assertNull(bad.reply)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatBad))?.kind)
    }

    @Test
    fun `ACTION card accepts formatted reagendar and cancelar with pendingPrompt active`() = runBlocking<Unit> {
        for (cmd in listOf("*reagendar*", "reagendar!", " _reagendar!)_ ")) {
            val coordinator = PersistentConversationCoordinator(db, operational = true)
            val chat = "act-resched-${seq++}"
            send(coordinator, "oi", chat)
            send(coordinator, "2", chat)
            val card = send(coordinator, "1", chat)
            val pendingId = checkNotNull(card.outboxId)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)

            val res = send(coordinator, cmd, chat, preservePendingPrompt = true)
            assertNotNull("$cmd deve abrir reagendamento", res.reply)
            assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
            assertEquals(ConversationMode.RESCHEDULE, res.session.mode)
            assertEquals(Step.DATE, res.session.step)
            assertEquals("DATE", MenuSnapshot.read(db.menus().get(chat))?.kind)
            assertFalse(res.unrecognizedInput)
        }

        for (cmd in listOf("*cancelar*", "cancelar!", "`cancelar,`")) {
            val coordinator = PersistentConversationCoordinator(db, operational = true)
            val chat = "act-cancel-${seq++}"
            send(coordinator, "oi", chat)
            send(coordinator, "2", chat)
            val card = send(coordinator, "1", chat)
            val pendingId = checkNotNull(card.outboxId)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)

            val res = send(coordinator, cmd, chat, preservePendingPrompt = true)
            assertNotNull("$cmd deve abrir confirmação de cancelamento", res.reply)
            assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
            assertEquals(ConversationMode.CANCEL, res.session.mode)
            assertEquals(Step.REVIEW, res.session.step)
            assertEquals("bk-1", res.session.targetAppointmentId)
            assertFalse(res.unrecognizedInput)
        }
    }

    @Test
    fun `ACTION card rejects interrogative and leading punctuation on reagendar and cancelar`() = runBlocking<Unit> {
        for (bad in listOf("reagendar?", "*reagendar?*", "!reagendar", "cancelar?", "*cancelar?*", ".cancelar")) {
            val coordinator = PersistentConversationCoordinator(db, operational = true)
            val chat = "act-bad-${seq++}"
            send(coordinator, "oi", chat)
            send(coordinator, "2", chat)
            val card = send(coordinator, "1", chat)
            val pendingId = checkNotNull(card.outboxId)

            val swallowed = send(coordinator, bad, chat, preservePendingPrompt = true)
            assertNull("$bad deve ser engolido com pendingPrompt ativo", swallowed.reply)
            assertEquals(pendingId, swallowed.outboxId)
            assertEquals("PENDING", db.dao().outboxMessage(pendingId)?.state)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)

            val rejected = send(coordinator, bad, chat, preservePendingPrompt = false)
            assertTrue("$bad deve ser recusado sem pendingPrompt", rejected.unrecognizedInput)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)
        }
    }

    @Test
    fun `ACTION card accepts cancelar and reagendar with unicode spaces and invisible marks`() = runBlocking<Unit> {
        val coordinator = PersistentConversationCoordinator(db, operational = true)

        for (raw in listOf("cancelar\u00A0\u200B", "cancelar\u2007\uFEFF", "\u200Bcancelar\u202F")) {
            val chat = "act-cancel-uni-${seq++}"
            send(coordinator, "oi", chat)
            send(coordinator, "2", chat)
            val card = send(coordinator, "1", chat)
            val pendingId = checkNotNull(card.outboxId)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chat))?.kind)

            val res = send(coordinator, raw, chat, preservePendingPrompt = true)
            assertNotNull("'$raw' deve abrir confirmação de cancelamento", res.reply)
            assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
            assertEquals(ConversationMode.CANCEL, res.session.mode)
            assertEquals(Step.REVIEW, res.session.step)
            assertEquals("bk-1", res.session.targetAppointmentId)
            assertFalse(res.unrecognizedInput)
        }

        val chatResched = "act-resched-uni-${seq++}"
        send(coordinator, "oi", chatResched)
        send(coordinator, "2", chatResched)
        val card = send(coordinator, "1", chatResched)
        val pendingId = checkNotNull(card.outboxId)
        assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatResched))?.kind)

        val resched = send(coordinator, "reagendar\u00A0\u200B", chatResched, preservePendingPrompt = true)
        assertNotNull("'reagendar\\u00A0\\u200B' deve abrir reagendamento", resched.reply)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
        assertEquals(ConversationMode.RESCHEDULE, resched.session.mode)
        assertEquals(Step.DATE, resched.session.step)
        assertEquals("bk-1", resched.session.targetAppointmentId)
        assertEquals("DATE", MenuSnapshot.read(db.menus().get(chatResched))?.kind)
        assertFalse(resched.unrecognizedInput)
    }

    @Test
    fun `menusOnly stays enforced even when Room stores menusOnly false`() = runBlocking<Unit> {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(timeoutMinutes = 30, menusOnly = false))
        val coordinator = PersistentConversationCoordinator(db, operational = true)

        // Pedir para remarcar já na primeira mensagem abre a lista de horários; o código escrito nunca escolhe o agendamento.
        for ((raw, firstMenu) in listOf("cancelar\u00A0bk-1" to "MAIN", "reagendar\u202Fbk-1" to "APPOINTMENTS")) {
            val chatStart = "menus-only-start-${seq++}"
            val started = send(coordinator, raw, chatStart)
            assertEquals(firstMenu, MenuSnapshot.read(db.menus().get(chatStart))?.kind)
            assertEquals(ConversationMode.BOOK, started.session.mode)
            assertNull(started.session.targetAppointmentId)
            assertFalse(started.unrecognizedInput)

            val chatAction = "menus-only-action-${seq++}"
            send(coordinator, "oi", chatAction)
            send(coordinator, "2", chatAction)
            send(coordinator, "1", chatAction)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatAction))?.kind)

            val rejected = send(coordinator, raw, chatAction)
            assertTrue("'$raw' deve ser recusado no cartão ACTION com menusOnly=true", rejected.unrecognizedInput)
            assertEquals("ACTION", MenuSnapshot.read(db.menus().get(chatAction))?.kind)
            assertNull(rejected.session.targetAppointmentId)
        }
    }

    // ---------- 3. TestReplyProcessor.isTestCommand + NotificationParser.observation ----------

    @Test
    fun `isTestCommand accepts unicode spaces invisible marks NFD accents and edge formatting`() {
        val accepted = listOf(
            "teste salão em dia",
            "teste salao em dia",
            "TESTE SALÃO EM DIA",
            "teste\u00A0salão\u2007em\u202Fdia",
            "teste sal\u0061\u0303o em dia",
            "TESTE SAL\u0041\u0303O EM DIA",
            "teste\u200B salão em dia\uFEFF",
            "\u200Dteste salão em dia\u200C",
            "*teste salão em dia*",
            "_teste salão em dia_",
            "~teste salão em dia~",
            "`teste salão em dia`",
            "!teste salão em dia!",
            "?teste salão em dia?",
            ".teste salão em dia.",
            ",teste salão em dia,",
            "\u00A0*_~`teste\u00A0sal\u0061\u0303o\u202Fem\u2007dia!?.,`~_*\u202F",
        )
        for (raw in accepted) {
            assertTrue("deveria aceitar '$raw'", TestReplyProcessor.isTestCommand(raw))
        }
    }

    @Test
    fun `isTestCommand rejects non-commands middle formatting parens and blanks`() {
        val rejected = listOf(
            null,
            "",
            "   ",
            "\u00A0\u2007\u202F\u200B",
            "***!?.,",
            "teste barber flow",
            "teste *salão* em dia",
            "(teste salão em dia)",
            "teste salão em dia)",
            "oi teste salão em dia",
            "teste salão em dia agora",
            "teste\u200Bsalão em dia",
            "teste salão? em dia",
            "teste sal\u0065\u0301o em dia",
        )
        for (raw in rejected) {
            assertFalse("deveria recusar '$raw'", TestReplyProcessor.isTestCommand(raw))
        }
    }

    @Test
    fun `TestReplyProcessor and NotificationParser observation agree on normalized test command`() = runBlocking<Unit> {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = false
            testRepliesEnabled = true
            paused = false
        }
        val sent = mutableListOf<Pair<String, String>>()
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sent += conversationId to body
                return SendResult.Sent
            }
        }
        val processor = TestReplyProcessor(settings, adapter) { 2_000L }
        val normalizedBody = "*teste\u00A0sal\u0061\u0303o\u202Fem\u2007dia!*"
        processor.process(IncomingMessage("ev-ok", "chat-ok", "Cliente", normalizedBody, 1_000L))
        processor.process(IncomingMessage("ev-bad", "chat-bad", "Cliente", "(teste salão em dia)", 1_000L))
        assertEquals(listOf("chat-ok" to TestReplyProcessor.REPLY), sent)

        val okNotif = testNotification(normalizedBody)
        val okParsed = NotificationParser.parse("com.whatsapp.w4b", "k-ok", okNotif, 1_000L)
        assertNotNull(okParsed)
        val okObs = NotificationParser.observation(okNotif, okParsed)
        assertTrue(okObs, okObs.contains("Comando reconhecido: sim"))
        assertTrue(okObs, okObs.contains("Último comando Android/compat: sim/sim"))

        val badNotif = testNotification("(teste salão em dia)")
        val badParsed = NotificationParser.parse("com.whatsapp.w4b", "k-bad", badNotif, 1_000L)
        assertNotNull(badParsed)
        val badObs = NotificationParser.observation(badNotif, badParsed)
        assertTrue(badObs, badObs.contains("Comando reconhecido: não"))
        assertTrue(badObs, badObs.contains("Último comando Android/compat: não/não"))
    }

    // ---------- 4. ActivationController (underflow/overflow em wallMs - knownMs) ----------

    @Test
    fun `isWithinClockJumpLimit handles Long extremes without underflow or overflow`() {
        val limit = 24 * 60 * 60 * 1_000L
        assertTrue(isWithinClockJumpLimit(Long.MIN_VALUE, 1_000L))
        assertTrue(isWithinClockJumpLimit(Long.MIN_VALUE, Long.MAX_VALUE))
        assertTrue(isWithinClockJumpLimit(Long.MIN_VALUE, Long.MIN_VALUE))
        assertFalse(isWithinClockJumpLimit(Long.MAX_VALUE, Long.MIN_VALUE))
        assertFalse(isWithinClockJumpLimit(0L, Long.MIN_VALUE))
        assertFalse(isWithinClockJumpLimit(Long.MAX_VALUE, -1L))
        assertFalse(isWithinClockJumpLimit(Long.MAX_VALUE, -10_000L))
        assertTrue(isWithinClockJumpLimit(Long.MAX_VALUE, Long.MAX_VALUE - limit))
        assertFalse(isWithinClockJumpLimit(Long.MAX_VALUE, Long.MAX_VALUE - limit - 1L))
        assertTrue(isWithinClockJumpLimit(Long.MAX_VALUE, Long.MAX_VALUE - limit + 1L))
        assertTrue(isWithinClockJumpLimit(Long.MIN_VALUE + limit, Long.MIN_VALUE))
        assertFalse(isWithinClockJumpLimit(Long.MIN_VALUE + limit + 1L, Long.MIN_VALUE))
        assertTrue(isWithinClockJumpLimit(limit, 0L))
        assertFalse(isWithinClockJumpLimit(limit + 1L, 0L))
    }

    @Test
    fun `ActivationController treats Long MIN_VALUE clock as backwards and clears pending jump`() = runBlocking<Unit> {
        val keys = TestKeys(temporary.newFolder("vault-0597"))
        val device = DeviceCode.deviceIdFor("0123456789abcdef", "com.barberflow.app")
        val t0 = Instant.parse("2026-12-20T12:00:00Z")
        var currentClock = t0
        val uptimeMs = 1_000L
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { device },
            clockStore = MemoryClockStore(),
            uptime = { uptimeMs },
            clock = { currentClock },
        )
        controller.initialize()
        val token = keys.paidToken(device, t0, t0.plus(Duration.ofDays(180)))
        assertEquals(ActivationResult.ACTIVATED, controller.activate(token))
        assertTrue(controller.view().automationAllowed)
        assertFalse(controller.view().clockJumpPending)

        // Salto para o futuro abre pending jump.
        currentClock = t0.plus(Duration.ofDays(10))
        assertTrue(controller.view().clockJumpPending)

        // Queda extrema para Long.MIN_VALUE não pode dar underflow para positivo nem manter salto pendente.
        currentClock = Instant.ofEpochMilli(Long.MIN_VALUE)
        val underflowView = controller.view()
        assertFalse(underflowView.clockJumpPending)
        assertTrue(underflowView.automationAllowed)
        assertEquals(t0, controller.effectiveNow())

        // Retorno dentro da janela segue sem salto pendente preso.
        currentClock = t0.plus(Duration.ofHours(1))
        val recovered = controller.view()
        assertFalse(recovered.clockJumpPending)
        assertTrue(recovered.automationAllowed)
        assertEquals(t0.plus(Duration.ofHours(1)), controller.effectiveNow())
    }
}
