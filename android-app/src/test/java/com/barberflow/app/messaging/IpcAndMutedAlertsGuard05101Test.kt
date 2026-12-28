package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.DeadObjectException
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPendingIntent

/** Shadow de PendingIntent para simular falhas de IPC (RuntimeException, RemoteException, CancellationException, Error). */
@Implements(PendingIntent::class)
class IpcGuardPendingIntentShadow05101 : ShadowPendingIntent() {
    var creatorUser: UserHandle? = Process.myUserHandle()
    var creatorPackageError: Throwable? = null
    var creatorUserHandleError: Throwable? = null

    @Implementation
    public override fun getCreatorPackage(): String? {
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
 * Testes de regressão do lote salao-05101-ipc-alerts-guard:
 * 1) Falha transitória de IPC em UserManager (`serial < 0`), PendingIntent (`creatorPackage`/`creatorUserHandle`)
 *    ou `RemoteException` vira indisponibilidade transitória sem queimar `op_failures` nem pausar o robô,
 *    e `matchesLookup` com `serial < 0` agenda `trayRetry` em vez de marcar snapshot incompatível;
 * 2) Corrida entre `deliverIfCurrent` e `bindings.pauseIfCurrent` no estouro de cota por conversa
 *    (minuto e hora) nunca sobrescreve block/resume/relink/separate/unlink concorrente;
 * 3) Canal `pedido_barbeiro` silenciado (`IMPORTANCE_LOW`/`IMPORTANCE_MIN`) posta visualmente na bandeja
 *    sem invocar `onPosted` nem consumir a janela de 30 min do throttle de som.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [IpcGuardPendingIntentShadow05101::class])
class IpcAndMutedAlertsGuard05101Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter

    private val chat = "wa:" + "a".repeat(64)
    private val chatHour = "wa:" + "b".repeat(64)
    private val baseClock = Instant.parse("2026-10-15T12:00:00Z").toEpochMilli()
    private val minute = 60_000L

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        BarberRequestThrottle(context).clear()
        FileDispatcherCacheStore.clear(context)
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false, persistLastKnown = false)
        manager.cancelAll()
        manager.deleteNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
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
        FileDispatcherCacheStore.clear(context)
        ActivationRuntime.resetForTest()
        File(context.noBackupFilesDir, "activation.v1").delete()
        BarberRequestThrottle(context).clear()
        manager.cancelAll()
        manager.deleteNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
    }

    private fun activateDevice(): File {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "ipc05101-keys-${System.nanoTime()}").apply { mkdirs() }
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

    private fun person(name: String, key: String): Person =
        Person.Builder().setName(name).setKey(key).build()

    private fun pendingIntentForReply(
        requestCode: Int,
        actionName: String = "local.test.ipc05101.$requestCode",
        creatorPackage: String = "com.whatsapp.w4b",
    ): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode,
        Intent(actionName).setPackage("com.whatsapp.w4b"),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    ).also { pi ->
        shadowOf(pi).setCreatorPackage(creatorPackage)
    }

    private fun replySbn(
        id: Int,
        shortcut: String,
        body: String = "oi",
        at: Long = baseClock - 1_000L,
        withReplyAction: Boolean = true,
        creatorPackage: String = "com.whatsapp.w4b",
    ): Pair<StatusBarNotification, PendingIntent?> {
        val style = Notification.MessagingStyle(person("Loja", "self"))
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, person("Cliente", "peer-$shortcut")))
        val builder = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
        val pending = if (withReplyAction) {
            pendingIntentForReply(id, creatorPackage = creatorPackage).also { pi ->
                val action = Notification.Action.Builder(null, "Responder", pi)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .addRemoteInput(RemoteInput.Builder("reply").setAllowFreeFormInput(true).build())
                    .build()
                builder.addAction(action)
            }
        } else {
            null
        }
        val sbn = StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            id,
            null,
            0,
            0,
            0,
            builder.build(),
            Process.myUserHandle(),
            at,
        )
        return sbn to pending
    }

    private suspend fun seedPendingOutbox(
        sbn: StatusBarNotification,
        clientId: String,
        clientName: String,
        dedupKey: String,
        replyBody: String,
        at: Long,
    ): Pair<String, String> {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
        val chatId = parsed.identityHash
        val eventKey = parsed.events.single().eventKey
        val outboxId = "reply:$eventKey"
        val bindings = ConversationBindings(db)
        bindings.observe(chatId, clientName, at - 10_000L)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0L))
        dao.insertEvent(InboundEventEntity(eventKey, at))
        dao.enqueue(
            OutboxEntity(
                id = outboxId,
                conversationId = chatId,
                body = replyBody,
                deduplicationKey = dedupKey,
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = at - 10L,
            ),
        )
        return chatId to outboxId
    }

    private suspend fun seedShop(
        bindings: ConversationBindings,
        chatId: String = chat,
        clientId: String = "client-1",
        clientName: String = "Ana Souza",
    ): ConversationBinding {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        bindings.observe(chatId, clientName, baseClock)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0L))
        return requireNotNull(bindings.get(chatId))
    }

    private fun activate(settings: MessagingSettings) {
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true, persistLastKnown = false)
    }

    private suspend fun waitUntil(message: String, timeoutMs: Long = 15_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
        assertTrue(message, predicate())
    }

    private fun runOnDaemonThreadAndJoin(block: () -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        val thread = Thread({
            try {
                block()
            } catch (error: Throwable) {
                failure.set(error)
            }
        }, "ipc-alerts-guard-05101").apply {
            isDaemon = true
            start()
        }
        thread.join(5_000L)
        assertFalse("thread auxiliar não terminou no prazo", thread.isAlive)
        failure.get()?.let { throw AssertionError("falha na thread auxiliar", it) }
    }

    private fun setBarberChannelImportance(importance: Int) {
        val existing = manager.getNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        if (existing != null) {
            existing.importance = importance
        } else {
            manager.createNotificationChannel(
                NotificationChannel(BarberRequestAlerts.CHANNEL_ID, BarberRequestAlerts.CHANNEL_NAME, importance),
            )
            manager.getNotificationChannel(BarberRequestAlerts.CHANNEL_ID)?.importance = importance
        }
    }

    // ---------- 1) IPC em OperationalNotificationParser + OperationalAndroidAdapter ----------

    @Test(timeout = 30_000)
    fun `replyActionOutcome distinguishes transient IPC failures from missing reply action and never swallows cancellation or error`() {
        val (noActionSbn, _) = replySbn(1, "no-action", withReplyAction = false)
        assertEquals(
            OperationalReplyActionOutcome.Missing,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, noActionSbn.notification) { 7L },
        )

        val (otherPkgSbn, _) = replySbn(2, "other-pkg", creatorPackage = "other.app")
        assertEquals(
            OperationalReplyActionOutcome.Missing,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, otherPkgSbn.notification) { 7L },
        )

        val (validSbn, validPending) = replySbn(3, "valid")
        val shadow = Shadow.extract<IpcGuardPendingIntentShadow05101>(requireNotNull(validPending))

        // Serial diferente (>= 0) continua Missing (outro perfil, não erro de IPC).
        assertEquals(
            OperationalReplyActionOutcome.Missing,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 8L },
        )

        // profileSerial < 0 ou profileSerialForUser < 0 ou exceções de IPC -> TransientIpcFailure (e replyAction retorna null).
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", -1L, validSbn.notification) { -1L },
        )
        assertNull(OperationalNotificationParser.replyAction("com.whatsapp.w4b", -1L, validSbn.notification) { -1L })

        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { -1L },
        )
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) {
                throw RuntimeException("binder timeout")
            },
        )
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) {
                throw DeadObjectException("user manager died")
            },
        )

        shadow.creatorPackageError = RuntimeException("binder creatorPackage")
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 7L },
        )
        shadow.creatorPackageError = DeadObjectException("remote creatorPackage")
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 7L },
        )
        shadow.creatorPackageError = null

        shadow.creatorUserHandleError = RuntimeException("binder creatorUserHandle")
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 7L },
        )
        shadow.creatorUserHandleError = DeadObjectException("remote creatorUserHandle")
        assertEquals(
            OperationalReplyActionOutcome.TransientIpcFailure,
            OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 7L },
        )
        shadow.creatorUserHandleError = null

        // Segunda ação válida vence mesmo quando a primeira sofre falha transitória de IPC.
        val failingPending = pendingIntentForReply(4)
        Shadow.extract<IpcGuardPendingIntentShadow05101>(failingPending).creatorPackageError = DeadObjectException("primeira")
        val workingPending = pendingIntentForReply(5)
        val multiNotification = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .addAction(
                Notification.Action.Builder(null, "Responder 1", failingPending)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .addRemoteInput(RemoteInput.Builder("r1").setAllowFreeFormInput(true).build())
                    .build(),
            )
            .addAction(
                Notification.Action.Builder(null, "Responder 2", workingPending)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .addRemoteInput(RemoteInput.Builder("r2").setAllowFreeFormInput(true).build())
                    .build(),
            )
            .build()
        val found = OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, multiNotification) { 7L }
        assertTrue(found is OperationalReplyActionOutcome.Found)
        assertEquals("r2", (found as OperationalReplyActionOutcome.Found).remoteInput.resultKey)

        // CancellationException e Error nunca são engolidos.
        shadow.creatorPackageError = CancellationException("cancelado")
        assertTrue(
            runCatching {
                OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 7L }
            }.exceptionOrNull() is CancellationException,
        )
        shadow.creatorPackageError = AssertionError("erro fatal")
        assertTrue(
            runCatching {
                OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) { 7L }
            }.exceptionOrNull() is AssertionError,
        )
        shadow.creatorPackageError = null

        assertTrue(
            runCatching {
                OperationalNotificationParser.replyActionOutcome("com.whatsapp.w4b", 7L, validSbn.notification) {
                    throw CancellationException("cancel serial")
                }
            }.exceptionOrNull() is CancellationException,
        )
    }

    @Test(timeout = 30_000)
    fun `OperationalAndroidAdapter maps negative serial, replyAction IPC failures and RemoteException to race unavailable without pausing robot`() = runBlocking {
        val (sbn, pending) = replySbn(10, "adapter-ipc", at = baseClock - 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val shadow = Shadow.extract<IpcGuardPendingIntentShadow05101>(requireNotNull(pending))
        val settings = MessagingSettings(context, now = { baseClock })
        activate(settings)

        fun assertDoesNotPauseRobot(result: SendResult) {
            assertEquals(SendResult.Unavailable("Notificação indisponível"), result)
            assertTrue("deve ser corrida, não falha do aparelho: $result", MessagingSettings.isRaceUnavailable(result))
            repeat(3) { settings.recordOperationalResult(result) }
            assertFalse("falha transitória de IPC não pode pausar o robô", settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        }

        // 1) profileSerial(current.user) retorna -1 (IPC do UserManager falhou).
        val negSerialAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { -1L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        assertDoesNotPauseRobot(negSerialAdapter.send(batch.identityHash, "Oi"))

        // 2) profileSerial funciona no parse (7L) e falha (-1L) em replyAction.
        val serialCalls = AtomicInteger(0)
        val replySerialFailAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { if (serialCalls.incrementAndGet() == 1) 7L else -1L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        assertDoesNotPauseRobot(replySerialFailAdapter.send(batch.identityHash, "Oi"))

        // 3) creatorPackage lança DeadObjectException dentro de replyAction.
        shadow.creatorPackageError = DeadObjectException("binder morto")
        val creatorPkgAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        assertDoesNotPauseRobot(creatorPkgAdapter.send(batch.identityHash, "Oi"))
        shadow.creatorPackageError = null

        // 4) creatorUserHandle lança RuntimeException dentro de replyAction.
        shadow.creatorUserHandleError = RuntimeException("binder creatorUser")
        assertDoesNotPauseRobot(creatorPkgAdapter.send(batch.identityHash, "Oi"))
        shadow.creatorUserHandleError = null

        // 5) RemoteException direta em currentNotification marca trayUnreadable e retorna Notificação indisponível.
        val outboxSend = OutboxSend("out-remote-1")
        val remoteCurrentAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { throw DeadObjectException("listener binder") },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        val remoteCurrentResult = withContext(outboxSend) {
            remoteCurrentAdapter.send(batch.identityHash, "Oi")
        }
        assertTrue("RemoteException em currentNotification deve marcar trayUnreadable", outboxSend.trayUnreadable.get())
        assertDoesNotPauseRobot(remoteCurrentResult)

        // 6) RemoteException direta em profileSerial retorna Notificação indisponível.
        val remoteSerialAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { throw DeadObjectException("user manager binder") },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        assertDoesNotPauseRobot(remoteSerialAdapter.send(batch.identityHash, "Oi"))

        // 7) Notificação genuinamente sem ação de resposta continua devolvendo "Sem ação de resposta compatível".
        val (noActionSbn, _) = replySbn(11, "adapter-no-action", at = baseClock - 1_000L, withReplyAction = false)
        val noActionBatch = requireNotNull(OperationalNotificationParser.parse(noActionSbn.packageName, 7L, noActionSbn.notification))
        val noActionAdapter = OperationalAndroidAdapter(
            context = context,
            expected = noActionBatch,
            notificationKey = noActionSbn.key,
            currentNotification = { noActionSbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        val noActionResult = noActionAdapter.send(noActionBatch.identityHash, "Oi")
        assertEquals(SendResult.Unavailable("Sem ação de resposta compatível"), noActionResult)
        assertFalse(MessagingSettings.isRaceUnavailable(noActionResult))

        // 8) Error nunca é engolido.
        val errorAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { throw AssertionError("erro fatal") },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        assertTrue(
            runCatching { errorAdapter.send(batch.identityHash, "Oi") }.exceptionOrNull() is AssertionError,
        )
    }

    // ---------- 1b) WhatsAppNotificationService: lookupTrayNotification e matchesLookup com serial < 0 / RemoteException ----------

    @Test(timeout = 30_000)
    fun `lookupTrayNotification maps RemoteException to Unreadable and rethrows CancellationException`() {
        val unreadableCalls = AtomicInteger(0)
        val lookup = lookupTrayNotification(
            notificationKey = "k",
            readActiveNotifications = { throw DeadObjectException("bandeja remota") },
            onUnreadable = { unreadableCalls.incrementAndGet() },
        )
        assertEquals(TrayNotificationLookup.Unreadable, lookup)
        assertEquals(1, unreadableCalls.get())

        val cancelled = runCatching {
            lookupTrayNotification(
                notificationKey = "k",
                readActiveNotifications = { throw CancellationException("cancelado") },
                onUnreadable = { unreadableCalls.incrementAndGet() },
            )
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(1, unreadableCalls.get())
    }

    @Test(timeout = 30_000)
    fun `matchesLookup with negative serial from UserManager schedules trayRetry and delivers on recovery without pausing`() = runBlocking {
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
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbn(21, "neg-serial-init", body = "confirmar", at = now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(sbn, "c-neg", "Nora", "confirm:neg-1", "Confirmado!", now - 1_000L)

            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // 1ª chamada: handlePosted (7L); 2ª chamada: initial matchesLookup (-1L -> trayUnreadable -> trayRetry); 3ª+: 7L.
            val serialCalls = AtomicInteger(0)
            val returnedNeg = AtomicBoolean(false)
            val sawUnreadableDiag = AtomicBoolean(false)
            val sawExhaustedEver = AtomicBoolean(false)
            service.profileSerialProvider = {
                val diag = settings.lastDiagnostic
                if (diag == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC) sawExhaustedEver.set(true)
                if (returnedNeg.get() && diag == "Notificações do Android indisponíveis no momento.") {
                    sawUnreadableDiag.set(true)
                }
                if (serialCalls.incrementAndGet() == 2 && returnedNeg.compareAndSet(false, true)) {
                    -1L
                } else {
                    7L
                }
            }
            service.activeNotificationsProvider = { arrayOf(sbn) }
            service.onNotificationPosted(sbn)

            waitUntil("entrega após serial < 0 transitório em matchesLookup") {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            val row = requireNotNull(db.dao().outboxMessage(outboxId))
            assertTrue("matchesLookup deve ter observado serial < 0", returnedNeg.get())
            assertTrue("deve registrar diagnóstico transitório de bandeja indisponível", sawUnreadableDiag.get())
            assertFalse("não pode registrar diagnóstico de esgotamento antes do limite", sawExhaustedEver.get())
            assertEquals("SENT", row.state)
            assertEquals("trayRetry não pode queimar tentativa do outbox", 1, row.attempts)
            assertFalse("erro transitório de UserManager não pode pausar o robô", settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
            assertEquals(1, shadowOf(app).broadcastIntents.size)
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `matchesLookup with RemoteException on initial lookup schedules trayRetry and delivers on recovery`() = runBlocking {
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
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbn(22, "remote-init", body = "confirmar", at = now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(sbn, "c-rem", "Rui", "confirm:rem-1", "Confirmado!", now - 1_000L)

            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val serialCalls = AtomicInteger(0)
            val threwRemote = AtomicBoolean(false)
            service.profileSerialProvider = {
                if (serialCalls.incrementAndGet() == 2 && threwRemote.compareAndSet(false, true)) {
                    throw DeadObjectException("UserManager IPC caiu")
                }
                7L
            }
            service.activeNotificationsProvider = { arrayOf(sbn) }
            service.onNotificationPosted(sbn)

            waitUntil("entrega após RemoteException em matchesLookup") {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            assertTrue(threwRemote.get())
            assertEquals(1, db.dao().outboxMessage(outboxId)?.attempts)
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 2) Corrida entre deliverIfCurrent e bindings.pauseIfCurrent no estouro de cota ----------

    @Test(timeout = 30_000)
    fun `pauseIfCurrent pauses unchanged binding and skips when blocked resumed relinked separated or unlinked`() = runBlocking {
        val bindings = ConversationBindings(db)
        db.dao().saveClient(ClientEntity("client-2", "Bia Lima", ""))

        // 1) Vínculo inalterado: pausa com needsAttention e cancela outbox pendente.
        val unchanged = seedShop(bindings, chatId = chat, clientId = "client-1", clientName = "Ana Souza")
        db.dao().enqueue(OutboxEntity("reply:unchanged", chat, "Oi", "dedup:unchanged"))
        assertTrue(bindings.pauseIfCurrent(unchanged, needsAttention = true, now = baseClock + 10L))
        val pausedRow = requireNotNull(bindings.get(chat))
        assertTrue(pausedRow.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, pausedRow.invalidStreak)
        assertEquals(baseClock + 10L, pausedRow.pausedAt)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:unchanged")?.state)

        // 2) Conversa bloqueada concorrentemente: não altera blocked, invalidStreak nem pausedAt.
        assertTrue(bindings.resume(chat, baseClock + 20L))
        val beforeBlock = requireNotNull(bindings.get(chat))
        assertTrue(bindings.block(chat))
        assertFalse(bindings.pauseIfCurrent(beforeBlock, needsAttention = true, now = baseClock + 30L))
        val afterBlockedAttempt = requireNotNull(bindings.get(chat))
        assertTrue(afterBlockedAttempt.blocked)
        assertEquals(0, afterBlockedAttempt.invalidStreak)
        assertEquals(0L, afterBlockedAttempt.pausedAt)

        // 3) Geração alterada por resume: não repausa nem cancela outbox da nova geração.
        assertTrue(bindings.unblock(chat, baseClock + 40L))
        val beforeResume = requireNotNull(bindings.get(chat))
        assertTrue(bindings.resume(chat, baseClock + 50L))
        db.dao().enqueue(OutboxEntity("reply:fresh-gen", chat, "Nova", "dedup:fresh-gen"))
        assertFalse(bindings.pauseIfCurrent(beforeResume, needsAttention = true, now = baseClock + 60L))
        val afterResumeAttempt = requireNotNull(bindings.get(chat))
        assertFalse(afterResumeAttempt.paused)
        assertEquals(0, afterResumeAttempt.invalidStreak)
        assertEquals("PENDING", db.dao().outboxMessage("reply:fresh-gen")?.state)

        // 4) Relink concorrente: não pausa novo vínculo.
        val beforeRelink = requireNotNull(bindings.get(chat))
        assertTrue(bindings.relink(chat, "client-2", baseClock + 70L))
        assertFalse(bindings.pauseIfCurrent(beforeRelink, needsAttention = true, now = baseClock + 80L))
        val afterRelinkAttempt = requireNotNull(bindings.get(chat))
        assertEquals("client-2", afterRelinkAttempt.clientId)
        assertFalse(afterRelinkAttempt.paused)
        assertEquals(0, afterRelinkAttempt.invalidStreak)

        // 5) Separate concorrente: não pausa conversa separada.
        val beforeSeparate = requireNotNull(bindings.get(chat))
        assertTrue(bindings.separate(chat, baseClock + 90L))
        assertFalse(bindings.pauseIfCurrent(beforeSeparate, needsAttention = true, now = baseClock + 100L))
        val afterSeparateAttempt = requireNotNull(bindings.get(chat))
        assertNull(afterSeparateAttempt.clientId)
        assertFalse(afterSeparateAttempt.paused)
        assertEquals(0, afterSeparateAttempt.invalidStreak)

        // 6) Unlink concorrente (clientId virou null): não eleva invalidStreak.
        assertTrue(bindings.link(chat, "client-1"))
        assertTrue(bindings.resume(chat, baseClock + 110L))
        val beforeUnlink = requireNotNull(bindings.get(chat))
        assertTrue(bindings.unlink(chat))
        assertFalse(bindings.pauseIfCurrent(beforeUnlink, needsAttention = true, now = baseClock + 120L))
        val afterUnlinkAttempt = requireNotNull(bindings.get(chat))
        assertNull(afterUnlinkAttempt.clientId)
        assertEquals(0, afterUnlinkAttempt.invalidStreak)
        assertEquals(0L, afterUnlinkAttempt.pausedAt)
    }

    @Test(timeout = 30_000)
    fun `deliverOperationalReply does not overwrite concurrent block on minute limit or concurrent resume on hourly limit`() = runBlocking {
        val bindings = ConversationBindings(db)
        val expectedMin = seedShop(bindings, chatId = chat, clientId = "client-min", clientName = "Ana")
        val expectedHour = seedShop(bindings, chatId = chatHour, clientId = "client-hour", clientName = "Bia")
        val settings = MessagingSettings(context, now = { baseClock })
        activate(settings)

        // 1) Estouro de cota por minuto + block concorrente entre deliverIfCurrent e pauseIfCurrent.
        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) {
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, baseClock, expectedMin.automationSince),
            )
        }
        val minNowCalls = AtomicInteger(0)
        val minEffectCalls = AtomicInteger(0)
        val minResult = deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expectedMin,
            conversationId = chat,
            now = {
                val call = minNowCalls.incrementAndGet()
                if (call == 2) {
                    // Janela exata entre o fim de deliverIfCurrent e o início de bindings.pauseIfCurrent.
                    runOnDaemonThreadAndJoin { runBlocking { assertTrue(bindings.block(chat)) } }
                }
                baseClock + call
            },
            extraPermitted = { true },
            effect = {
                minEffectCalls.incrementAndGet()
                SendResult.Sent
            },
        )
        assertEquals(SendResult.Unavailable(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON), minResult)
        assertEquals(0, minEffectCalls.get())
        assertEquals(2, minNowCalls.get())
        val afterMinBlock = requireNotNull(bindings.get(chat))
        assertTrue("bloqueio concorrente deve permanecer", afterMinBlock.blocked)
        assertEquals("block não pode ter invalidStreak sobrescrito por cota velha", 0, afterMinBlock.invalidStreak)
        assertEquals("block não pode ter pausedAt sobrescrito", 0L, afterMinBlock.pausedAt)

        // 2) Estouro de cota por hora + resume concorrente (nova geração + outbox novo) entre deliverIfCurrent e pauseIfCurrent.
        for (n in 0 until MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES) {
            val at = baseClock - 5 * minute + (n / 10) * minute + (n % 10)
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chatHour, at, expectedHour.automationSince),
            )
        }
        val hourNowCalls = AtomicInteger(0)
        val hourEffectCalls = AtomicInteger(0)
        val hourResult = deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expectedHour,
            conversationId = chatHour,
            now = {
                val call = hourNowCalls.incrementAndGet()
                if (call == 2) {
                    runOnDaemonThreadAndJoin {
                        runBlocking {
                            assertTrue(bindings.resume(chatHour, baseClock + 100L))
                            db.dao().enqueue(OutboxEntity("reply:new-gen-hour", chatHour, "Nova resposta", "dedup:new-gen-hour"))
                        }
                    }
                }
                baseClock + call
            },
            extraPermitted = { true },
            effect = {
                hourEffectCalls.incrementAndGet()
                SendResult.Sent
            },
        )
        assertEquals(SendResult.Unavailable(MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON), hourResult)
        assertEquals(0, hourEffectCalls.get())
        assertEquals(2, hourNowCalls.get())
        val afterHourResume = requireNotNull(bindings.get(chatHour))
        assertFalse("resume concorrente não pode ser repausado por cota da geração antiga", afterHourResume.paused)
        assertEquals(0, afterHourResume.invalidStreak)
        assertTrue(afterHourResume.automationSince > expectedHour.automationSince)
        assertEquals("outbox da nova geração não pode ser cancelado", "PENDING", db.dao().outboxMessage("reply:new-gen-hour")?.state)
    }

    // ---------- 3) Canal pedido_barbeiro silenciado (IMPORTANCE_LOW / IMPORTANCE_MIN) ----------

    @Test(timeout = 30_000)
    fun `muted pedido_barbeiro channel posts visually without invoking onPosted or burning 30-min sound throttle`() = runBlocking {
        val bindings = ConversationBindings(db)
        seedShop(bindings, chatId = chat, clientId = "client-muted", clientName = "João Silva")
        db.dao().saveConversation(
            ConversationSessionEntity(chat, "client-muted", "HUMAN", null, null, null, null, false, baseClock - 1_000L, "bk-muted"),
        )
        val throttle = BarberRequestThrottle(context)

        // 1) IMPORTANCE_LOW: posta na bandeja, devolve true, NÃO chama onPosted e NÃO consome throttle.
        setBarberChannelImportance(NotificationManager.IMPORTANCE_LOW)
        val lowOnPosted = AtomicInteger(0)
        assertTrue(
            BarberRequestAlerts(context).raise(
                conversationId = chat,
                displayName = "João Silva",
                onPosted = { lowOnPosted.incrementAndGet() },
            ),
        )
        assertNotNull("aviso visual continua na bandeja com canal em IMPORTANCE_LOW", shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
        assertEquals("canal silenciado não pode disparar onPosted", 0, lowOnPosted.get())

        manager.cancelAll()
        OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BarberRequested(chat, at = baseClock))
        assertNotNull(shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
        assertTrue("canal em IMPORTANCE_LOW não pode queimar a janela de 30 min", throttle.allows(chat, baseClock + 1_000L))

        // 2) IMPORTANCE_MIN: mesmo comportamento.
        manager.cancelAll()
        setBarberChannelImportance(NotificationManager.IMPORTANCE_MIN)
        val minOnPosted = AtomicInteger(0)
        assertTrue(
            BarberRequestAlerts(context).raise(
                conversationId = chat,
                displayName = "João Silva",
                onPosted = { minOnPosted.incrementAndGet() },
            ),
        )
        assertNotNull(shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
        assertEquals(0, minOnPosted.get())

        manager.cancelAll()
        OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BarberRequested(chat, at = baseClock + 2 * minute))
        assertNotNull(shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
        assertTrue("canal em IMPORTANCE_MIN não pode queimar a janela de 30 min", throttle.allows(chat, baseClock + 3 * minute))

        // 3) Dona reativa som (IMPORTANCE_HIGH) dentro dos 30 min: próximo aviso toca (não sai silencioso) e agora grava throttle.
        manager.cancelAll()
        setBarberChannelImportance(NotificationManager.IMPORTANCE_HIGH)
        OwnerNoticeDelivery.deliver(context, db, OwnerNotice.BarberRequested(chat, at = baseClock + 5 * minute))
        val audibleNotif = requireNotNull(shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
        @Suppress("DEPRECATION")
        assertEquals("ao reativar o canal dentro dos 30 min, aviso deve sair com prioridade alta (não silencioso)", Notification.PRIORITY_HIGH, audibleNotif.priority)
        assertFalse("agora que tocou, throttle de 30 min deve estar ativo", throttle.allows(chat, baseClock + 6 * minute))

        // 4) Aviso explicitamente silencioso em canal audível posta visualmente mas não chama onPosted.
        val silentOnPosted = AtomicInteger(0)
        assertTrue(
            BarberRequestAlerts(context).raise(
                conversationId = chat,
                displayName = "João Silva",
                silent = true,
                onPosted = { silentOnPosted.incrementAndGet() },
            ),
        )
        assertEquals(0, silentOnPosted.get())

        // 5) IMPORTANCE_NONE (canal bloqueado) continua devolvendo false sem postar nem chamar onPosted.
        manager.cancelAll()
        setBarberChannelImportance(NotificationManager.IMPORTANCE_NONE)
        val blockedOnPosted = AtomicInteger(0)
        assertFalse(
            BarberRequestAlerts(context).raise(
                conversationId = chat,
                displayName = "João Silva",
                onPosted = { blockedOnPosted.incrementAndGet() },
            ),
        )
        assertNull(shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
        assertEquals(0, blockedOnPosted.get())
    }
}
