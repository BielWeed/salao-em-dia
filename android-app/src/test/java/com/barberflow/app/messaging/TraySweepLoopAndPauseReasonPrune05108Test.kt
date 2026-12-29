package com.barberflow.app.messaging

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPendingIntent
import org.robolectric.shadows.ShadowPowerManager

/** Shadow de PendingIntent para simular falhas persistentes de IPC (`TransientIpcFailure`) no `send()`. */
@Implements(PendingIntent::class)
class TraySweepPendingIntentShadow05108 : ShadowPendingIntent() {
    var creatorUser: UserHandle? = Process.myUserHandle()
    var creatorPackageError: Throwable? = null
    var creatorUserHandleError: Throwable? = null
    val creatorPackageCalls = AtomicInteger(0)

    @Implementation
    public override fun getCreatorPackage(): String? {
        creatorPackageCalls.incrementAndGet()
        creatorPackageError?.let { throw it }
        return super.getCreatorPackage()
    }

    @Implementation
    fun getCreatorUserHandle(): UserHandle? {
        creatorUserHandleError?.let { throw it }
        return creatorUser
    }
}

/**
 * Testes de regressão do Lote 3 da 0.5.108 (`05108-traysweep-loop-e-poda-pause-reason`):
 * 1) Erro persistente em `send()` (`TransientIpcFailure` / `SecurityException`) com `activeNotifications`
 *    saudável encerra no teto de sweeps, libera WakeLock, grava `TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC`,
 *    não pausa o robô, não incrementa `op_failures` e não queima `outbox.attempts`;
 * 2) Isolamento entre conversas (B saudável recupera sem re-enfileirar snapshot esgotado de A),
 *    recuperação com snapshot novo em A e reset completo em reconexão (`onListenerDisconnected` -> `onListenerConnected`);
 * 3) Freio global multi-conversa respeitando `MAX_GLOBAL_CONSECUTIVE_SWEEPS`;
 * 4) Poda de `op_chat_pause_reason_*`: 12/min preservada aos 15 min e removida >= 1h; 45/h removida >= 1h;
 *    chave órfã removida no próximo claim `ALLOWED`; recuo de relógio (`now < windowStart`) preservado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [TraySweepPendingIntentShadow05108::class])
class TraySweepLoopAndPauseReasonPrune05108Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false, persistLastKnown = false)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
    }

    @After
    fun tearDown() {
        db.close()
        WhatsAppNotificationService.background = originalListenerBackground
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        MessagingSettings(context).setListenerConnected(false, persistLastKnown = false)
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)
        FileDispatcherCacheStore.clear(context)
        ActivationRuntime.resetForTest()
        File(context.noBackupFilesDir, "activation.v1").delete()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
    }

    private fun activateDevice(): File {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "traysweep05108-keys-${System.nanoTime()}").apply { mkdirs() }
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activation = ActivationRuntime.newController(context, keys.verifier)
        runBlocking {
            activation.initialize()
            assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.issuer().issue(deviceId)))
        }
        ActivationRuntime.setForTest(activation)
        return keysDir
    }

    private suspend fun seedShopCatalog() {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        for (day in 1..7) {
            dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
        }
    }

    private suspend fun linkConversation(
        sbn: StatusBarNotification,
        clientId: String,
        clientName: String,
        observedAt: Long,
    ): Pair<String, String> {
        val dao = db.dao()
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
        val chatId = parsed.identityHash
        val latestEventKey = parsed.events.last().eventKey
        val bindings = ConversationBindings(db)
        bindings.observe(chatId, clientName, observedAt)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0L))
        return chatId to latestEventKey
    }

    private fun replySbn(
        id: Int,
        shortcut: String,
        clientName: String,
        messages: List<Pair<String, Long>>,
        actionName: String,
        requestCode: Int = id,
    ): Pair<StatusBarNotification, PendingIntent> {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName(clientName).setKey("peer-$shortcut").build()
        val style = Notification.MessagingStyle(self).setGroupConversation(false)
        for ((body, at) in messages) {
            style.addMessage(Notification.MessagingStyle.Message(body, at, peer))
        }
        val pending = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(actionName).setPackage("com.whatsapp.w4b"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        ).also { pi ->
            shadowOf(pi).setCreatorPackage("com.whatsapp.w4b")
        }
        val replyAction = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").setAllowFreeFormInput(true).build())
            .build()
        val postTime = messages.last().second
        val sbn = StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            id,
            null,
            0,
            0,
            0,
            Notification.Builder(context, "test")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setShortcutId(shortcut)
                .addAction(replyAction)
                .setStyle(style)
                .build(),
            Process.myUserHandle(),
            postTime,
        )
        return sbn to pending
    }

    private fun isFromLateTraySweep(): Boolean {
        val stack = Thread.currentThread().stackTrace
        return stack.none { it.methodName == "onListenerConnected" } &&
            stack.any { it.methodName == "readActiveNotificationsOrNull" || it.className.contains("scheduleTraySweep") }
    }

    private suspend fun waitUntil(
        message: String,
        timeoutMs: Long = 20_000L,
        predicate: suspend () -> Boolean,
    ) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
        assertTrue(message, predicate())
    }

    // ---------- 1) Erro persistente em send() (TransientIpcFailure / SecurityException) encerra no teto ----------

    @Test(timeout = 60_000)
    fun `persistent TransientIpcFailure in send stops at sweep cap releases wakelock records diagnostic without pausing or burning outbox attempts`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            seedShopCatalog()
            val now = System.currentTimeMillis()
            val actionName = "local.test.05108.ipc.persist"
            val (sbn, pending) = replySbn(
                id = 101,
                shortcut = "chat-ipc-persist",
                clientName = "Lucas Alves",
                messages = listOf("oi" to (now - 1_000L)),
                actionName = actionName,
            )
            val shadowPending = Shadow.extract<TraySweepPendingIntentShadow05108>(pending)
            shadowPending.creatorPackageError = SecurityException("IPC creatorPackage persistentemente indisponível")
            val (_, eventKey) = linkConversation(sbn, "client-ipc-persist", "Lucas Alves", now - 30_000L)

            val elapsedMs = AtomicLong(1_000L)
            service.elapsedClock = { elapsedMs.get() }
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(40L, 40L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val lateSweeps = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (isFromLateTraySweep()) lateSweeps.incrementAndGet()
                arrayOf(sbn)
            }

            service.onNotificationPosted(sbn)

            waitUntil("esgotamento do teto de sweeps deve registrar diagnóstico") {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock deve ser liberado após o encerramento") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            val lockAfterExhaust = ShadowPowerManager.getLatestWakeLock()
            val sweepsAfterExhaust = lateSweeps.get()
            delay(500L)

            assertEquals("deve executar exatamente o teto de sweeps do snapshot (delays.size = 2)", 2, sweepsAfterExhaust)
            assertEquals("não deve agendar novos sweeps após atingir o teto", sweepsAfterExhaust, lateSweeps.get())
            assertSame("nenhum novo WakeLock deve ser adquirido após atingir o teto", lockAfterExhaust, ShadowPowerManager.getLatestWakeLock())
            assertFalse("WakeLock não pode permanecer retido após o teto", ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
            assertEquals(TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse("falha transitória de IPC não pode pausar o robô", settings.paused)
            assertEquals("falha transitória de IPC não pode incrementar op_failures", 0, safetyPrefs.getInt("op_failures", 0))
            val outbox = requireNotNull(db.dao().outboxMessage("reply:$eventKey"))
            assertEquals("PENDING", outbox.state)
            assertEquals("erro transitório de IPC não pode queimar outbox.attempts", 0, outbox.attempts)
            assertTrue("nenhuma resposta pode ter sido enviada", shadowOf(app).broadcastIntents.none { it.action == actionName })
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 60_000)
    fun `persistent SecurityException in adapter send lookup stops at sweep cap releases wakelock and preserves outbox`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            seedShopCatalog()
            val now = System.currentTimeMillis()
            val actionName = "local.test.05108.sec.send"
            val (sbn, _) = replySbn(
                id = 102,
                shortcut = "chat-sec-send",
                clientName = "Bruno Costa",
                messages = listOf("oi" to (now - 1_000L)),
                actionName = actionName,
            )
            val (_, eventKey) = linkConversation(sbn, "client-sec-send", "Bruno Costa", now - 30_000L)

            val elapsedMs = AtomicLong(1_000L)
            service.elapsedClock = { elapsedMs.get() }
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(30L, 30L, 30L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val lateSweeps = AtomicInteger(0)
            service.activeNotificationsProvider = {
                val stack = Thread.currentThread().stackTrace
                val inLateSweep = stack.none { it.methodName == "onListenerConnected" } &&
                    stack.any { it.methodName == "readActiveNotificationsOrNull" || it.className.contains("scheduleTraySweep") }
                val inAdapter = stack.any { it.className.contains("OperationalAndroidAdapter") }
                when {
                    inLateSweep -> {
                        lateSweeps.incrementAndGet()
                        arrayOf(sbn)
                    }
                    inAdapter -> throw SecurityException("SecurityException persistente no send()")
                    else -> arrayOf(sbn)
                }
            }

            service.onNotificationPosted(sbn)

            waitUntil("esgotamento com 3 delays deve registrar diagnóstico") {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock deve ser liberado após o teto") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            val lockAfterExhaust = ShadowPowerManager.getLatestWakeLock()
            val sweepsAfterExhaust = lateSweeps.get()
            delay(500L)

            assertEquals("deve encerrar exatamente após 3 sweeps (delays.size = 3)", 3, sweepsAfterExhaust)
            assertEquals("não pode continuar girando sweeps após o teto", sweepsAfterExhaust, lateSweeps.get())
            assertSame(lockAfterExhaust, ShadowPowerManager.getLatestWakeLock())
            assertFalse(ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
            assertEquals(TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
            val outbox = requireNotNull(db.dao().outboxMessage("reply:$eventKey"))
            assertEquals("PENDING", outbox.state)
            assertEquals(0, outbox.attempts)
            assertTrue(shadowOf(app).broadcastIntents.none { it.action == actionName })
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 2) Isolamento entre conversas, recuperação com snapshot novo e reset na reconexão ----------

    @Test(timeout = 60_000)
    fun `exhausted conversation stays isolated while healthy conversation recovers and new snapshot in exhausted conversation recovers`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            seedShopCatalog()
            val now = System.currentTimeMillis()
            val tA1 = now - 2_000L
            val tB = now - 1_500L
            val tA2 = now - 500L
            val actionA1 = "local.test.05108.iso.a1"
            val actionB = "local.test.05108.iso.b"
            val actionA2 = "local.test.05108.iso.a2"

            val (sbnA1, pendingA1) = replySbn(
                id = 201,
                shortcut = "chat-iso-a",
                clientName = "Gabriel Rocha",
                messages = listOf("oi" to tA1),
                actionName = actionA1,
            )
            val shadowA1 = Shadow.extract<TraySweepPendingIntentShadow05108>(pendingA1)
            shadowA1.creatorPackageError = SecurityException("IPC quebrado só na conversa A")

            val (sbnB, _) = replySbn(
                id = 202,
                shortcut = "chat-iso-b",
                clientName = "Henrique Alves",
                messages = listOf("oi" to tB),
                actionName = actionB,
            )
            val (sbnA2, _) = replySbn(
                id = 201,
                shortcut = "chat-iso-a",
                clientName = "Gabriel Rocha",
                messages = listOf("oi" to tA1, "quero marcar" to tA2),
                actionName = actionA2,
                requestCode = 203,
            )

            val (chatA, eventKeyA1) = linkConversation(sbnA1, "client-iso-a", "Gabriel Rocha", now - 30_000L)
            val (_, eventKeyB) = linkConversation(sbnB, "client-iso-b", "Henrique Alves", now - 30_000L)
            val parsedA2 = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnA2.notification))
            assertEquals("novo snapshot deve pertencer à mesma conversa A", chatA, parsedA2.identityHash)
            val eventKeyA2 = parsedA2.events.last().eventKey

            val elapsedMs = AtomicLong(1_000L)
            service.elapsedClock = { elapsedMs.get() }
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(40L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val phase = AtomicInteger(1)
            val lateSweeps = AtomicInteger(0)
            val phase2NullReads = AtomicInteger(0)
            val phase3NullReads = AtomicInteger(0)
            service.activeNotificationsProvider = {
                val fromSweep = isFromLateTraySweep()
                when (phase.get()) {
                    1 -> {
                        if (fromSweep) lateSweeps.incrementAndGet()
                        arrayOf(sbnA1)
                    }
                    2 -> {
                        if (fromSweep) {
                            lateSweeps.incrementAndGet()
                            arrayOf(sbnA1, sbnB)
                        } else if (phase2NullReads.incrementAndGet() <= 3) {
                            null
                        } else {
                            arrayOf(sbnA1, sbnB)
                        }
                    }
                    else -> {
                        if (fromSweep) {
                            lateSweeps.incrementAndGet()
                            arrayOf(sbnA2)
                        } else if (phase3NullReads.incrementAndGet() <= 3) {
                            null
                        } else {
                            arrayOf(sbnA2)
                        }
                    }
                }
            }

            // Fase 1: conversa A esgota o snapshot sbnA1 após 1 sweep.
            service.onNotificationPosted(sbnA1)
            waitUntil("conversa A deve esgotar seu orçamento de sweeps") {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock deve liberar após esgotamento de A") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            assertEquals(1, lateSweeps.get())
            val callsABeforeB = shadowA1.creatorPackageCalls.get()
            assertTrue("conversa A precisa ter tentado ler o PendingIntent antes de esgotar", callsABeforeB > 0)

            // Fase 2: conversa B (saudável) dispara um sweep contendo [sbnA1, sbnB]; B entrega e A não re-enfileira.
            phase.set(2)
            service.onNotificationPosted(sbnB)
            waitUntil("conversa B deve recuperar no sweep e entregar SENT") {
                db.dao().outboxMessage("reply:$eventKeyB")?.state == "SENT" &&
                    shadowOf(app).broadcastIntents.any { it.action == actionB }
            }
            delay(300L)

            assertEquals("sweep da conversa B deve ter ocorrido exatamente uma vez", 2, lateSweeps.get())
            assertEquals(
                "snapshot esgotado de A não pode ser re-enfileirado durante o sweep disparado por B",
                callsABeforeB,
                shadowA1.creatorPackageCalls.get(),
            )
            assertEquals(1, shadowOf(app).broadcastIntents.count { it.action == actionB })
            assertTrue(shadowOf(app).broadcastIntents.none { it.action == actionA1 })
            val outboxA1 = requireNotNull(db.dao().outboxMessage("reply:$eventKeyA1"))
            assertEquals("PENDING", outboxA1.state)
            assertEquals(0, outboxA1.attempts)

            // Fase 3: snapshot novo sbnA2 na mesma conversa A zera o orçamento e recupera via sweep.
            // Como reply:$eventKeyA1 ainda está PENDING (preservePendingPrompt = true), "quero marcar" preserva
            // reply:$eventKeyA1 sem criar reply:$eventKeyA2 e o sweep entrega reply:$eventKeyA1 via actionA2.
            phase.set(3)
            service.onNotificationPosted(sbnA2)
            waitUntil("snapshot novo de A deve recuperar via sweep e entregar SENT") {
                db.dao().outboxMessage("reply:$eventKeyA1")?.state == "SENT" &&
                    shadowOf(app).broadcastIntents.any { it.action == actionA2 }
            }
            delay(300L)

            assertEquals("snapshot novo de A deve disparar um novo sweep e recuperar", 3, lateSweeps.get())
            assertEquals(1, shadowOf(app).broadcastIntents.count { it.action == actionA2 })
            assertEquals("SENT", db.dao().outboxMessage("reply:$eventKeyA1")?.state)
            assertNull(db.dao().outboxMessage("reply:$eventKeyA2"))
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 60_000)
    fun `reconnection via onListenerDisconnected and onListenerConnected resets exhausted sweep budget and recovers same snapshot`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            seedShopCatalog()
            val now = System.currentTimeMillis()
            val actionName = "local.test.05108.reconnect.reset"
            val (sbn, pending) = replySbn(
                id = 205,
                shortcut = "chat-reconnect-reset",
                clientName = "Felipe Duarte",
                messages = listOf("oi" to (now - 1_000L)),
                actionName = actionName,
            )
            val shadowPending = Shadow.extract<TraySweepPendingIntentShadow05108>(pending)
            shadowPending.creatorPackageError = SecurityException("IPC quebrado antes da reconexão")
            val (_, eventKey) = linkConversation(sbn, "client-reconnect-reset", "Felipe Duarte", now - 30_000L)

            val elapsedMs = AtomicLong(1_000L)
            service.elapsedClock = { elapsedMs.get() }
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.listenerAccessReader = { true }
            service.rebindRequester = { }
            service.reconnectSweepRetryDelaysMs = listOf(40L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val lateSweeps = AtomicInteger(0)
            val failInitialReconnectRead = AtomicInteger(0)
            service.activeNotificationsProvider = {
                val stack = Thread.currentThread().stackTrace
                val inOnListenerConnected = stack.any { it.methodName == "onListenerConnected" }
                if (inOnListenerConnected && failInitialReconnectRead.getAndSet(0) == 1) {
                    null
                } else {
                    if (isFromLateTraySweep()) lateSweeps.incrementAndGet()
                    arrayOf(sbn)
                }
            }

            // Esgota o orçamento do snapshot antes da reconexão.
            service.onNotificationPosted(sbn)
            waitUntil("snapshot deve esgotar antes da reconexão") {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock liberado antes da reconexão") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            assertEquals(1, lateSweeps.get())

            // Conserta o IPC e reconecta: falha a 1ª leitura de onListenerConnected para provar que o sweep pós-reconexão
            // com skipExhaustedSweepSnapshot = true também vê o orçamento limpo por cancelTraySweep().
            shadowPending.creatorPackageError = null
            failInitialReconnectRead.set(1)
            service.onListenerDisconnected()
            assertFalse(settings.listenerConnected)

            service.onListenerConnected()
            assertTrue(settings.listenerConnected)

            waitUntil("após reconexão o mesmo snapshot deve ser reprocessado e entregue") {
                db.dao().outboxMessage("reply:$eventKey")?.state == "SENT" &&
                    shadowOf(app).broadcastIntents.any { it.action == actionName }
            }
            delay(300L)

            assertEquals("sweep pós-reconexão deve ter rodado com orçamento zerado", 2, lateSweeps.get())
            assertEquals(1, shadowOf(app).broadcastIntents.count { it.action == actionName })
            assertEquals("SENT", db.dao().outboxMessage("reply:$eventKey")?.state)
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 3) Freio global multi-conversa respeitando MAX_GLOBAL_CONSECUTIVE_SWEEPS ----------

    @Test(timeout = 90_000)
    fun `global consecutive sweep brake stops multi-conversation storm at MAX_GLOBAL_CONSECUTIVE_SWEEPS`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            seedShopCatalog()
            val now = System.currentTimeMillis()
            assertEquals(8, WhatsAppNotificationService.MAX_GLOBAL_CONSECUTIVE_SWEEPS)

            val (sbn0, pending0) = replySbn(
                id = 301,
                shortcut = "chat-global-0",
                clientName = "Cliente Zero",
                messages = listOf("oi" to (now - 3_000L)),
                actionName = "local.test.05108.global.0",
            )
            val (sbn1, pending1) = replySbn(
                id = 302,
                shortcut = "chat-global-1",
                clientName = "Cliente Um",
                messages = listOf("oi" to (now - 2_500L)),
                actionName = "local.test.05108.global.1",
            )
            val (sbn2, pending2) = replySbn(
                id = 303,
                shortcut = "chat-global-2",
                clientName = "Cliente Dois",
                messages = listOf("oi" to (now - 2_000L)),
                actionName = "local.test.05108.global.2",
            )
            val actionHealthy = "local.test.05108.global.healthy"
            val (sbnHealthy, _) = replySbn(
                id = 304,
                shortcut = "chat-global-healthy",
                clientName = "Cliente Saudavel",
                messages = listOf("oi" to (now - 1_500L)),
                actionName = actionHealthy,
            )

            Shadow.extract<TraySweepPendingIntentShadow05108>(pending0).creatorPackageError = SecurityException("ipc 0")
            Shadow.extract<TraySweepPendingIntentShadow05108>(pending1).creatorPackageError = SecurityException("ipc 1")
            val shadow2 = Shadow.extract<TraySweepPendingIntentShadow05108>(pending2)
            shadow2.creatorPackageError = SecurityException("ipc 2")

            val (_, eventKey0) = linkConversation(sbn0, "client-g0", "Cliente Zero", now - 30_000L)
            val (_, eventKey1) = linkConversation(sbn1, "client-g1", "Cliente Um", now - 30_000L)
            val (_, eventKey2) = linkConversation(sbn2, "client-g2", "Cliente Dois", now - 30_000L)
            val (_, eventKeyHealthy) = linkConversation(sbnHealthy, "client-gh", "Cliente Saudavel", now - 30_000L)

            val elapsedMs = AtomicLong(1_000L)
            service.elapsedClock = { elapsedMs.get() }
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            // 4 delays -> cada conversa consome até 4 sweeps; 2 conversas alcançam MAX_GLOBAL_CONSECUTIVE_SWEEPS (8).
            service.reconnectSweepRetryDelaysMs = listOf(20L, 20L, 20L, 20L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val activeTray = AtomicReference<Array<StatusBarNotification>>(emptyArray())
            val lateSweeps = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (isFromLateTraySweep()) lateSweeps.incrementAndGet()
                activeTray.get()
            }

            // Conversa 0 consome 4 sweeps e esgota seu próprio orçamento.
            activeTray.set(arrayOf(sbn0))
            settings.diagnostic("Nenhum evento")
            service.onNotificationPosted(sbn0)
            waitUntil("conversa 0 deve atingir o teto de 4 sweeps", timeoutMs = 25_000L) {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock deve estar solto após esgotamento da conversa 0") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            assertEquals(4, lateSweeps.get())

            // Conversa 1 consome mais 4 sweeps (total 8 = MAX_GLOBAL_CONSECUTIVE_SWEEPS); sbn0 esgotada não re-enfileira.
            activeTray.set(arrayOf(sbn0, sbn1))
            settings.diagnostic("Nenhum evento")
            service.onNotificationPosted(sbn1)
            waitUntil("conversa 1 deve levar o contador global a 8 sweeps", timeoutMs = 25_000L) {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock deve estar solto após esgotamento da conversa 1") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            assertEquals(WhatsAppNotificationService.MAX_GLOBAL_CONSECUTIVE_SWEEPS, lateSweeps.get())

            // Conversa 2 (nova, previousCycles = 0 < 4) bate no freio global e NÃO dispara o 9º sweep.
            activeTray.set(arrayOf(sbn0, sbn1, sbn2))
            settings.diagnostic("Nenhum evento")
            service.onNotificationPosted(sbn2)
            waitUntil("conversa 2 deve bater no freio global e gravar diagnóstico", timeoutMs = 15_000L) {
                settings.lastDiagnostic == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC
            }
            waitUntil("WakeLock deve estar solto após o freio global") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }
            val lockAfterBrake = ShadowPowerManager.getLatestWakeLock()
            delay(500L)

            assertEquals(
                "freio global deve travar exatamente em MAX_GLOBAL_CONSECUTIVE_SWEEPS",
                WhatsAppNotificationService.MAX_GLOBAL_CONSECUTIVE_SWEEPS,
                lateSweeps.get(),
            )
            assertSame(lockAfterBrake, ShadowPowerManager.getLatestWakeLock())
            assertFalse(ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
            assertEquals(0, requireNotNull(db.dao().outboxMessage("reply:$eventKey0")).attempts)
            assertEquals(0, requireNotNull(db.dao().outboxMessage("reply:$eventKey1")).attempts)
            assertEquals(0, requireNotNull(db.dao().outboxMessage("reply:$eventKey2")).attempts)

            // Uma entrega limpa (Sent sem trayUnreadable) zera consecutiveGoodSweeps e libera o freio global.
            activeTray.set(arrayOf(sbn0, sbn1, sbn2, sbnHealthy))
            service.onNotificationPosted(sbnHealthy)
            waitUntil("conversa saudável deve entregar SENT e zerar consecutiveGoodSweeps") {
                db.dao().outboxMessage("reply:$eventKeyHealthy")?.state == "SENT" &&
                    shadowOf(app).broadcastIntents.any { it.action == actionHealthy }
            }
            waitUntil("worker deve concluir o envio de sbnHealthy e soltar WakeLock") {
                ShadowPowerManager.getLatestWakeLock()?.isHeld != true
            }

            // Conversa 2 NÃO foi marcada exhausted pelo freio global: após consertar IPC e sofrer falha transitória,
            // ela ainda consegue agendar sweep e entregar SENT; sbn0 e sbn1 continuam esgotadas e isoladas.
            shadow2.creatorPackageError = null
            val retryNulls = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (isFromLateTraySweep()) {
                    lateSweeps.incrementAndGet()
                    arrayOf(sbn0, sbn1, sbn2)
                } else if (retryNulls.incrementAndGet() <= 3) {
                    null
                } else {
                    arrayOf(sbn0, sbn1, sbn2)
                }
            }
            service.onNotificationPosted(sbn2)
            waitUntil("conversa 2 não marcada exhausted deve recuperar após reset de consecutiveGoodSweeps") {
                db.dao().outboxMessage("reply:$eventKey2")?.state == "SENT"
            }
            assertEquals(WhatsAppNotificationService.MAX_GLOBAL_CONSECUTIVE_SWEEPS + 1, lateSweeps.get())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 4) Poda de op_chat_pause_reason_* em MessagingSettings ----------

    @Test(timeout = 30_000)
    fun `op_chat_pause_reason prune keeps 12 per minute reason at 15 min and removes at 1 hour`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val base = 10_000_000L
        val chat = "chat-prune-min"
        val digest = NotificationParser.digest(chat)

        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { index ->
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, base + index),
            )
        }
        assertEquals(
            OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT,
            settings.claimOperationalReplyOutcome(chat, base + 1_000L),
        )
        assertEquals(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON, settings.conversationPauseReason(chat))
        assertTrue(safetyPrefs.contains("op_chat_pause_reason_$digest"))

        // Aos 15 min: janela de minuto (10 min) já expirou, mas janela horária da conversa (1 h) continua ativa.
        val at15Min = base + 15 * 60_000L
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("other-chat", at15Min),
        )
        assertFalse("janela de minuto deve ter sido podada aos 15 min", safetyPrefs.contains("op_window_$digest"))
        assertTrue("janela horária da conversa segue ativa aos 15 min", safetyPrefs.contains("op_chat_hour_window_$digest"))
        assertEquals(
            "motivo da pausa 12/min deve ser preservado aos 15 min enquanto a janela horária estiver ativa",
            MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON,
            settings.conversationPauseReason(chat),
        )

        // Em >= 1 h: ambas as janelas expiraram e op_chat_pause_reason_* é podada.
        val at1Hour = base + MessagingSettings.HOUR_WINDOW_MS
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("other-chat", at1Hour),
        )
        assertFalse("janela horária da conversa deve expirar em >= 1 h", safetyPrefs.contains("op_chat_hour_window_$digest"))
        assertNull(
            "motivo da pausa 12/min deve ser removido em >= 1 h",
            settings.conversationPauseReason(chat),
        )
        assertFalse(safetyPrefs.contains("op_chat_pause_reason_$digest"))
    }

    @Test(timeout = 30_000)
    fun `op_chat_pause_reason prune removes 45 per hour reason at 1 hour and cleans orphan keys on next ALLOWED claim`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val base = 10_000_000L
        val chat = "chat-prune-hour"
        val digest = NotificationParser.digest(chat)

        // 45 respostas em 5 minutos (máx. 10 por minuto: abaixo de 12/min, estoura 45/h).
        for (n in 0 until MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES) {
            val at = base + (n / 10) * 60_000L + n % 10
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, at),
            )
        }
        assertEquals(
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT,
            settings.claimOperationalReplyOutcome(chat, base + 300_000L),
        )
        assertEquals(MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON, settings.conversationPauseReason(chat))

        // Chave órfã de versão anterior (sem op_window_* nem op_chat_hour_window_*).
        val orphanKey = "op_chat_pause_reason_orphan_legacy_digest_05108"
        assertTrue(
            safetyPrefs.edit()
                .putString(orphanKey, MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON)
                .commit(),
        )
        assertTrue(safetyPrefs.contains(orphanKey))

        // No próximo claim ALLOWED aos 30 min: chave órfã some e 45/h ativa permanece.
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("other-chat", base + 30 * 60_000L),
        )
        assertFalse("chave órfã deve ser removida no próximo claim ALLOWED", safetyPrefs.contains(orphanKey))
        assertEquals(
            "motivo de pausa 45/h deve permanecer ativo antes de 1 h",
            MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON,
            settings.conversationPauseReason(chat),
        )

        // Em >= 1 h: janela horária expira e motivo de pausa 45/h é removido.
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("other-chat", base + MessagingSettings.HOUR_WINDOW_MS),
        )
        assertNull(settings.conversationPauseReason(chat))
        assertFalse(safetyPrefs.contains("op_chat_pause_reason_$digest"))
    }

    @Test(timeout = 30_000)
    fun `op_chat_pause_reason prune preserves active reasons under clock rollback and still clears own reason on resume`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val base = 10_000_000L
        val chatMin = "chat-rollback-min"
        val chatHour = "chat-rollback-hour"
        val chatMinOnly = "chat-rollback-min-only"
        val digestMin = NotificationParser.digest(chatMin)
        val digestHour = NotificationParser.digest(chatHour)
        val digestMinOnly = NotificationParser.digest(chatMinOnly)

        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { index ->
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chatMin, base + index, generation = 1L),
            )
        }
        assertEquals(
            OperationalQuotaResult.CONVERSATION_MINUTE_LIMIT,
            settings.claimOperationalReplyOutcome(chatMin, base + 1_000L, generation = 1L),
        )

        for (n in 0 until MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES) {
            val at = base + (n / 10) * 60_000L + n % 10
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chatHour, at, generation = 1L),
            )
        }
        assertEquals(
            OperationalQuotaResult.CONVERSATION_HOURLY_LIMIT,
            settings.claimOperationalReplyOutcome(chatHour, base + 300_000L, generation = 1L),
        )

        // Conversa com apenas janela de minuto registrada no futuro relativo ao recuo (sem janela horária).
        assertTrue(
            safetyPrefs.edit()
                .putLong("op_window_$digestMinOnly", base)
                .putInt("op_count_$digestMinOnly", MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES)
                .putString("op_chat_pause_reason_$digestMinOnly", MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON)
                .commit(),
        )

        // Recuo de relógio (now < windowStart): nenhuma janela expira e nenhum motivo é podado prematuramente.
        val rolledBack = base - 5_000_000L
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome("other-rollback", rolledBack, generation = 1L),
        )
        assertEquals(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON, settings.conversationPauseReason(chatMin))
        assertEquals(MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON, settings.conversationPauseReason(chatHour))
        assertEquals(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON, settings.conversationPauseReason(chatMinOnly))
        assertTrue(safetyPrefs.contains("op_chat_pause_reason_$digestMin"))
        assertTrue(safetyPrefs.contains("op_chat_pause_reason_$digestHour"))
        assertTrue(safetyPrefs.contains("op_chat_pause_reason_$digestMinOnly"))

        // Retomada explícita da conversa (nova generation) continua limpando apenas o próprio evaluated.pauseReasonKey.
        assertEquals(
            OperationalQuotaResult.ALLOWED,
            settings.claimOperationalReplyOutcome(chatHour, base + 360_000L, generation = 2L),
        )
        assertNull("própria conversa retomada deve limpar seu pauseReasonKey", settings.conversationPauseReason(chatHour))
        assertFalse(safetyPrefs.contains("op_chat_pause_reason_$digestHour"))
        assertEquals(
            "demais conversas com janela ativa seguem preservadas",
            MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON,
            settings.conversationPauseReason(chatMin),
        )
        assertNotNull(settings.conversationPauseReason(chatMinOnly))
    }
}
