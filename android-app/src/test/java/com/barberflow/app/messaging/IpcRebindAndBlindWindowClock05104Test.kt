package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.BadParcelableException
import android.os.DeadObjectException
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Shadow de PendingIntent para simular falhas transitórias de IPC em replyActionOutcome. */
@Implements(PendingIntent::class)
class IpcRebindPendingIntentShadow05104 : ShadowPendingIntent() {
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
 * Testes TDD de regressão do lote salao-05104-ipc-rebind-and-blindwindow-clock:
 * 1) Falhas transitórias de IPC/rebind em OperationalAndroidAdapter.send() (bloco current e os 4 caminhos
 *    do bloco action) marcam outboxSend.trayUnreadable e invocam onTrayUnreadable, preservando outbox.attempts
 *    e agendando trayRetry no WhatsAppNotificationService, sem mascarar falhas estruturais (Missing/BadParcelable).
 * 2) Recuo pequeno de relógio (0 < blindUntil - now <= FUTURE_GENERATION_TOLERANCE_MS) mantém BlindWindow
 *    ativa (blindWindowActive, bornInBlindWindow, activeBlindWindow, activeBlindResumeAt e connectHeartbeat),
 *    preservando CacaHTest H5 quando now >= blindUntil e mantendo bloqueadas mensagens com timestamp > now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [IpcRebindPendingIntentShadow05104::class])
class IpcRebindAndBlindWindowClock05104Test {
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

    private val baseClock = Instant.parse("2026-10-15T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val chat = "wa:" + "c".repeat(64)

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false, persistLastKnown = false)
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
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun activateDevice(): File {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "ipc05104-keys-${System.nanoTime()}").apply { mkdirs() }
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
        actionName: String = "local.test.ipc05104.$requestCode",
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
        attempts: Int = 2,
    ): Pair<String, String> {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, "", nameConfirmed = true))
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
                attempts = attempts,
                nextAttemptAt = at - 10L,
            ),
        )
        return chatId to outboxId
    }

    private suspend fun seedShopForChat(chatId: String, clientId: String, clientName: String, observedAt: Long) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, "", nameConfirmed = true))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        for (day in 1..7) {
            dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 9 * 60, 18 * 60))
        }
        val bindings = ConversationBindings(db)
        bindings.observe(chatId, clientName, observedAt)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0L))
    }

    private suspend fun waitUntil(message: String, timeoutMs: Long = 15_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
        assertTrue(message, predicate())
    }

    // ---------- BUG 1: OperationalAndroidAdapter marca trayUnreadable e onTrayUnreadable só em IPC transitório ----------

    @Test(timeout = 30_000)
    fun `adapter marks trayUnreadable and calls onTrayUnreadable on all transient IPC paths in current and action`() = runBlocking {
        val (sbn, pending) = replySbn(101, "ipc-transient", at = baseClock - 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val shadow = Shadow.extract<IpcRebindPendingIntentShadow05104>(requireNotNull(pending))

        suspend fun verifyTransient(
            label: String,
            currentNotification: () -> StatusBarNotification? = { sbn },
            profileSerial: (UserHandle) -> Long = { 7L },
        ) {
            val outboxSend = OutboxSend("out-$label")
            val callbackCount = AtomicInteger(0)
            val adapter = OperationalAndroidAdapter(
                context = context,
                expected = batch,
                notificationKey = sbn.key,
                currentNotification = currentNotification,
                profileSerial = profileSerial,
                authorized = { true },
                deliver = { effect -> effect() },
                now = { baseClock },
                onTrayUnreadable = { callbackCount.incrementAndGet() },
            )
            val result = withContext(outboxSend) { adapter.send(batch.identityHash, "Resposta") }
            assertEquals("$label deve retornar Notificação indisponível", SendResult.Unavailable("Notificação indisponível"), result)
            assertTrue("$label deve marcar outboxSend.trayUnreadable", outboxSend.trayUnreadable.get())
            assertEquals("$label deve invocar onTrayUnreadable exatamente uma vez", 1, callbackCount.get())
            assertFalse("$label não pode marcar sendStarted", outboxSend.sendStarted.get())
        }

        // Bloco current: SecurityException e RemoteException.
        verifyTransient("current-security", currentNotification = { throw SecurityException("unbound") })
        verifyTransient("current-remote", currentNotification = { throw DeadObjectException("binder dead") })

        // Bloco action (4 caminhos transitórios):
        // 1) serial < 0L
        verifyTransient("action-neg-serial", profileSerial = { -1L })

        // 2a) OperationalReplyActionOutcome.TransientIpcFailure via profileSerial < 0L na 2ª chamada
        val calls = AtomicInteger(0)
        verifyTransient("action-transient-reply-serial", profileSerial = { if (calls.incrementAndGet() == 1) 7L else -1L })

        // 2b) OperationalReplyActionOutcome.TransientIpcFailure via PendingIntent.creatorPackage / creatorUserHandle
        shadow.creatorPackageError = DeadObjectException("creatorPackage dead")
        verifyTransient("action-transient-creator-pkg")
        shadow.creatorPackageError = null

        shadow.creatorUserHandleError = RuntimeException("creatorUserHandle ipc")
        verifyTransient("action-transient-creator-user")
        shadow.creatorUserHandleError = null

        // 3) catch SecurityException no bloco action
        verifyTransient("action-security", profileSerial = { throw SecurityException("hyperos rebind") })

        // 4) catch RemoteException no bloco action
        verifyTransient("action-remote", profileSerial = { throw DeadObjectException("user manager dead") })
    }

    @Test(timeout = 30_000)
    fun `adapter does not mark trayUnreadable on Missing, BadParcelableException, updated or unverifiable notifications`() = runBlocking {
        val (validSbn, _) = replySbn(102, "ipc-nontransient", body = "oi", at = baseClock - 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(validSbn.packageName, 7L, validSbn.notification))

        suspend fun verifyNotTransient(
            label: String,
            expectedResult: SendResult,
            expectedBatch: OperationalBatch = batch,
            key: String = validSbn.key,
            currentNotification: () -> StatusBarNotification? = { validSbn },
            profileSerial: (UserHandle) -> Long = { 7L },
        ) {
            val outboxSend = OutboxSend("out-$label")
            val callbackCount = AtomicInteger(0)
            val adapter = OperationalAndroidAdapter(
                context = context,
                expected = expectedBatch,
                notificationKey = key,
                currentNotification = currentNotification,
                profileSerial = profileSerial,
                authorized = { true },
                deliver = { effect -> effect() },
                now = { baseClock },
                onTrayUnreadable = { callbackCount.incrementAndGet() },
            )
            val result = withContext(outboxSend) { adapter.send(expectedBatch.identityHash, "Resposta") }
            assertEquals(label, expectedResult, result)
            assertFalse("$label não pode marcar trayUnreadable", outboxSend.trayUnreadable.get())
            assertEquals("$label não pode invocar onTrayUnreadable", 0, callbackCount.get())
        }

        // 1) OperationalReplyActionOutcome.Missing
        val (noActionSbn, _) = replySbn(103, "ipc-missing", body = "oi", at = baseClock - 1_000L, withReplyAction = false)
        val noActionBatch = requireNotNull(OperationalNotificationParser.parse(noActionSbn.packageName, 7L, noActionSbn.notification))
        verifyNotTransient(
            label = "missing-action",
            expectedResult = SendResult.Unavailable("Sem ação de resposta compatível"),
            expectedBatch = noActionBatch,
            key = noActionSbn.key,
            currentNotification = { noActionSbn },
        )

        // 2) BadParcelableException estrutural em currentNotification
        verifyNotTransient(
            label = "bad-parcel-current",
            expectedResult = SendResult.Unavailable("Falha ao ler a notificação"),
            currentNotification = { throw BadParcelableException("parcel corrompido no current") },
        )

        // 3) BadParcelableException estrutural no bloco action (parse / getShortcutId)
        val brokenNotification = object : Notification() {
            init {
                extras = validSbn.notification.extras
            }

            override fun getShortcutId(): String = throw BadParcelableException("shortcut corrompido")
        }
        val brokenSbn = StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            102,
            null,
            0,
            0,
            0,
            brokenNotification,
            Process.myUserHandle(),
            baseClock - 1_000L,
        )
        assertEquals(validSbn.key, brokenSbn.key)
        verifyNotTransient(
            label = "bad-parcel-action",
            expectedResult = SendResult.Unavailable("Falha ao ler a notificação"),
            currentNotification = { brokenSbn },
        )

        // 4) Notificação atualizada
        val (updatedSbn, _) = replySbn(102, "ipc-nontransient", body = "outra msg", at = baseClock - 500L)
        assertEquals(validSbn.key, updatedSbn.key)
        verifyNotTransient(
            label = "updated-notification",
            expectedResult = SendResult.Unavailable("Notificação atualizada"),
            currentNotification = { updatedSbn },
        )

        // 5) Notificação sem identidade verificável (ex.: resumo de grupo)
        val groupSummaryNotif = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setGroup("g")
            .setGroupSummary(true)
            .build()
        val unverifiableSbn = StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            102,
            null,
            0,
            0,
            0,
            groupSummaryNotif,
            Process.myUserHandle(),
            baseClock - 1_000L,
        )
        assertEquals(validSbn.key, unverifiableSbn.key)
        verifyNotTransient(
            label = "unverifiable-notification",
            expectedResult = SendResult.Unavailable("Notificação sem identidade verificável"),
            currentNotification = { unverifiableSbn },
        )

        // 6) CancellationException no bloco action continua propagando sem marcar trayUnreadable
        val cancelOutbox = OutboxSend("out-cancel")
        val cancelCallbacks = AtomicInteger(0)
        val cancelAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = validSbn.key,
            currentNotification = { validSbn },
            profileSerial = { throw CancellationException("cancelado") },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
            onTrayUnreadable = { cancelCallbacks.incrementAndGet() },
        )
        val thrown = runCatching {
            withContext(cancelOutbox) { cancelAdapter.send(batch.identityHash, "Resposta") }
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertFalse(cancelOutbox.trayUnreadable.get())
        assertEquals(0, cancelCallbacks.get())
    }

    @Test(timeout = 30_000)
    fun `OutboxDispatcher unclaims without burning attempts at attempts 2 for transient IPC and respects cancelOnUnavailable`() = runBlocking {
        val (sbn, pending) = replySbn(104, "outbox-ipc", body = "confirmar", at = baseClock - 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val shadow = Shadow.extract<IpcRebindPendingIntentShadow05104>(requireNotNull(pending))
        val (_, outboxId) = seedPendingOutbox(
            sbn = sbn,
            clientId = "c-ipc-outbox",
            clientName = "Lia",
            dedupKey = "reply:outbox-ipc",
            replyBody = "Confirmado!",
            at = baseClock - 1_000L,
            attempts = 2,
        )

        suspend fun dispatchTransientCase(
            label: String,
            profileSerial: (UserHandle) -> Long = { 7L },
        ) {
            val callbacks = AtomicInteger(0)
            val adapter = OperationalAndroidAdapter(
                context = context,
                expected = batch,
                notificationKey = sbn.key,
                currentNotification = { sbn },
                profileSerial = profileSerial,
                authorized = { true },
                deliver = { effect -> effect() },
                now = { baseClock },
                onTrayUnreadable = { callbacks.incrementAndGet() },
            )
            val dispatcher = OutboxDispatcher(
                db = db,
                adapter = adapter,
                pauseGate = { false },
                retryUnavailable = true,
                now = { baseClock },
                cancelOnUnavailable = false,
            )
            val result = dispatcher.dispatch(outboxId)
            assertEquals(label, SendResult.Unavailable("Notificação indisponível"), result)
            val row = requireNotNull(db.dao().outboxMessage(outboxId))
            assertEquals("$label deve devolver linha para PENDING sem marcar FAILED", "PENDING", row.state)
            assertEquals("$label não pode queimar attempts (mantém 2)", 2, row.attempts)
            assertEquals("$label deve acionar onTrayUnreadable", 1, callbacks.get())
        }

        // Os 4 caminhos transitórios do bloco action com attempts == 2 mantêm PENDING e attempts == 2:
        dispatchTransientCase("serial-neg", profileSerial = { -1L })

        shadow.creatorPackageError = DeadObjectException("ipc transient")
        dispatchTransientCase("transient-ipc-outcome")
        shadow.creatorPackageError = null

        dispatchTransientCase("action-security", profileSerial = { throw SecurityException("rebind") })
        dispatchTransientCase("action-remote", profileSerial = { throw DeadObjectException("dead") })

        // Quando o rebind normaliza, o envio conclui normalmente na 3ª tentativa real.
        val recoveredAdapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        val recoveredDispatcher = OutboxDispatcher(
            db = db,
            adapter = recoveredAdapter,
            pauseGate = { false },
            retryUnavailable = true,
            now = { baseClock },
            cancelOnUnavailable = false,
        )
        assertEquals(SendResult.Sent, recoveredDispatcher.dispatch(outboxId))
        val sentRow = requireNotNull(db.dao().outboxMessage(outboxId))
        assertEquals("SENT", sentRow.state)
        assertEquals(3, sentRow.attempts)

        // Controle 1: com cancelOnUnavailable = true, OutboxDispatcher cancela mesmo com trayUnreadable = true.
        val (cancelSbn, _) = replySbn(105, "outbox-cancel-unavail", body = "oi", at = baseClock - 1_000L)
        val cancelBatch = requireNotNull(OperationalNotificationParser.parse(cancelSbn.packageName, 7L, cancelSbn.notification))
        val (_, cancelOutboxId) = seedPendingOutbox(
            sbn = cancelSbn,
            clientId = "c-ipc-cancel",
            clientName = "Bia",
            dedupKey = "reply:outbox-cancel",
            replyBody = "Olá!",
            at = baseClock - 1_000L,
            attempts = 2,
        )
        val cancelOnUnavailAdapter = OperationalAndroidAdapter(
            context = context,
            expected = cancelBatch,
            notificationKey = cancelSbn.key,
            currentNotification = { cancelSbn },
            profileSerial = { -1L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        val cancelDispatcher = OutboxDispatcher(
            db = db,
            adapter = cancelOnUnavailAdapter,
            pauseGate = { false },
            retryUnavailable = true,
            now = { baseClock },
            cancelOnUnavailable = true,
        )
        assertEquals(SendResult.Unavailable("Notificação indisponível"), cancelDispatcher.dispatch(cancelOutboxId))
        assertEquals("CANCELLED", db.dao().outboxMessage(cancelOutboxId)?.state)

        // Controle 2: falha estrutural (Missing) com attempts == 2 continua queimando tentativa e fecha como FAILED.
        val (missingSbn, _) = replySbn(106, "outbox-missing", body = "oi", at = baseClock - 1_000L, withReplyAction = false)
        val missingBatch = requireNotNull(OperationalNotificationParser.parse(missingSbn.packageName, 7L, missingSbn.notification))
        val (_, missingOutboxId) = seedPendingOutbox(
            sbn = missingSbn,
            clientId = "c-ipc-missing",
            clientName = "Rui",
            dedupKey = "reply:outbox-missing",
            replyBody = "Olá!",
            at = baseClock - 1_000L,
            attempts = 2,
        )
        val missingAdapter = OperationalAndroidAdapter(
            context = context,
            expected = missingBatch,
            notificationKey = missingSbn.key,
            currentNotification = { missingSbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { baseClock },
        )
        val missingDispatcher = OutboxDispatcher(
            db = db,
            adapter = missingAdapter,
            pauseGate = { false },
            retryUnavailable = true,
            now = { baseClock },
            cancelOnUnavailable = false,
        )
        assertEquals(SendResult.Unavailable("Sem ação de resposta compatível"), missingDispatcher.dispatch(missingOutboxId))
        val failedRow = requireNotNull(db.dao().outboxMessage(missingOutboxId))
        assertEquals("FAILED", failedRow.state)
        assertEquals(3, failedRow.attempts)
    }

    @Test(timeout = 30_000)
    fun `WhatsAppNotificationService retries via trayRetry when adapter send hits transient negative serial at attempts 2`() = runBlocking {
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
            val (sbn, _) = replySbn(107, "svc-send-rebind", body = "confirmar", at = now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(
                sbn = sbn,
                clientId = "c-svc-rebind",
                clientName = "Duda",
                dedupKey = "confirm:svc-rebind-1",
                replyBody = "Horário confirmado!",
                at = now - 1_000L,
                attempts = 2,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val failedOnceInSend = AtomicBoolean(false)
            val sawTransientDiagnostic = AtomicBoolean(false)
            service.profileSerialProvider = {
                val insideAdapterSend = Throwable().stackTrace.any {
                    it.className.contains("OperationalAndroidAdapter")
                }
                if (failedOnceInSend.get() &&
                    settings.lastDiagnostic == "Notificações do Android indisponíveis no momento."
                ) {
                    sawTransientDiagnostic.set(true)
                }
                if (insideAdapterSend && failedOnceInSend.compareAndSet(false, true)) {
                    -1L
                } else {
                    7L
                }
            }
            service.activeNotificationsProvider = { arrayOf(sbn) }
            service.onNotificationPosted(sbn)

            waitUntil("trayRetry deve concluir a entrega após serial negativo transitório em send") {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            val row = requireNotNull(db.dao().outboxMessage(outboxId))
            assertTrue("falha transitória deve ter acontecido dentro de OperationalAndroidAdapter.send", failedOnceInSend.get())
            assertTrue("onTrayUnreadable deve registrar diagnóstico de bandeja indisponível", sawTransientDiagnostic.get())
            assertEquals("SENT", row.state)
            assertEquals("tentativa do outbox não pode ser queimada antes da entrega real", 3, row.attempts)
            assertFalse("rebind transitório não pode pausar o robô", settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- BUG 2: BlindWindow sob recuo pequeno de relógio ----------

    @Test(timeout = 30_000)
    fun `blindWindowActive exact boundaries for small clock pullback, invalid now, negative extraMs and Long overflow`() {
        val blindFrom = baseClock
        val blindUntil = baseClock + 20 * minute

        // Fronteira exata do recuo de relógio: blindUntil - now == FUTURE_GENERATION_TOLERANCE_MS (true) vs +1L (false).
        assertTrue(
            OperationalEventAge.blindWindowActive(
                blindFrom = blindFrom,
                blindUntil = blindUntil,
                now = blindUntil - FUTURE_GENERATION_TOLERANCE_MS,
            ),
        )
        assertFalse(
            OperationalEventAge.blindWindowActive(
                blindFrom = blindFrom,
                blindUntil = blindUntil,
                now = blindUntil - FUTURE_GENERATION_TOLERANCE_MS - 1L,
            ),
        )
        assertTrue(OperationalEventAge.blindWindowActive(blindFrom, blindUntil, blindUntil - 1L))
        assertTrue(OperationalEventAge.blindWindowActive(blindFrom, blindUntil, blindUntil))

        // Limite superior normal (60 min + extraMs).
        assertTrue(
            OperationalEventAge.blindWindowActive(
                blindFrom,
                blindUntil,
                blindUntil + OperationalEventAge.BLIND_ANSWER_LIMIT_MS,
            ),
        )
        assertFalse(
            OperationalEventAge.blindWindowActive(
                blindFrom,
                blindUntil,
                blindUntil + OperationalEventAge.BLIND_ANSWER_LIMIT_MS + 1L,
            ),
        )
        assertTrue(
            OperationalEventAge.blindWindowActive(
                blindFrom,
                blindUntil,
                blindUntil + OperationalEventAge.BLIND_ANSWER_LIMIT_MS + 5_000L,
                extraMs = 5_000L,
            ),
        )

        // now <= 0L sempre falha fechado (mesmo com blindUntil pequeno dentro de 10 min de 0).
        for (badNow in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertFalse(OperationalEventAge.blindWindowActive(1L, 10_000L, badNow))
            assertFalse(OperationalEventAge.blindWindowActive(blindFrom, blindUntil, badNow))
        }

        // extraMs < 0L e janela inválida sempre falham fechado mesmo sob recuo pequeno.
        assertFalse(OperationalEventAge.blindWindowActive(blindFrom, blindUntil, blindUntil - 1_000L, extraMs = -1L))
        assertFalse(OperationalEventAge.blindWindowActive(0L, blindUntil, blindUntil - 1_000L))
        assertFalse(OperationalEventAge.blindWindowActive(blindUntil, blindUntil, blindUntil))

        // Sem overflow perto de Long.MAX_VALUE.
        val maxUntil = Long.MAX_VALUE
        val maxFrom = maxUntil - 20 * minute
        assertTrue(OperationalEventAge.blindWindowActive(maxFrom, maxUntil, maxUntil - FUTURE_GENERATION_TOLERANCE_MS))
        assertFalse(OperationalEventAge.blindWindowActive(maxFrom, maxUntil, maxUntil - FUTURE_GENERATION_TOLERANCE_MS - 1L))
    }

    @Test(timeout = 30_000)
    fun `bornInBlindWindow relaxes seenFrom only when now is before blindUntil and preserves H5 when now reaches blindUntil`() {
        val t0 = baseClock
        val blindUntil = t0 + 20 * minute

        // 1) Sob recuo pequeno (now < blindUntil): mensagem nascida na queda e vista no relógio recuado é aceita.
        val pulledNow = t0 + 15 * minute
        assertTrue(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = pulledNow,
                now = pulledNow,
                blindFrom = t0,
                blindUntil = blindUntil,
                resumedAt = blindUntil,
            ),
        )
        assertTrue(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = null,
                now = pulledNow,
                blindFrom = t0,
                blindUntil = blindUntil,
                resumedAt = blindUntil,
            ),
        )
        // Fronteira exata de seenFrom sob recuo: blindUntil - FUTURE_GENERATION_TOLERANCE_MS = t0 + 10 min.
        assertTrue(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = blindUntil - FUTURE_GENERATION_TOLERANCE_MS,
                now = pulledNow,
                blindFrom = t0,
                blindUntil = blindUntil,
            ),
        )
        assertFalse(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = blindUntil - FUTURE_GENERATION_TOLERANCE_MS - 1L,
                now = pulledNow,
                blindFrom = t0,
                blindUntil = blindUntil,
            ),
        )
        // Queda menor que 10 min limita seenFrom em blindFrom (maxOf(blindFrom, blindUntil - 10 min)).
        val shortUntil = t0 + 6 * minute
        assertTrue(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 2 * minute,
                receivedAt = t0,
                now = t0 + 4 * minute,
                blindFrom = t0,
                blindUntil = shortUntil,
            ),
        )
        assertFalse(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 2 * minute,
                receivedAt = t0 - 1L,
                now = t0 + 4 * minute,
                blindFrom = t0,
                blindUntil = shortUntil,
            ),
        )
        // Já vista no banco (seenInDb = true) nunca volta a nascer no escuro.
        assertFalse(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = pulledNow,
                now = pulledNow,
                blindFrom = t0,
                blindUntil = blindUntil,
                seenInDb = true,
            ),
        )

        // 2) Contrato H5 preservado 100% quando now >= blindUntil (SEM afrouxar seenFrom):
        // Em queda única, mensagem "vista" antes de blindUntil (mesmo dentro de 10 min de blindUntil) continua FALSE.
        val singleUntil = t0 + 45 * minute
        assertFalse(
            "com now >= blindUntil, seenFrom não pode afrouxar em queda única",
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = singleUntil - 5 * minute,
                now = singleUntil,
                blindFrom = t0,
                blindUntil = singleUntil,
                resumedAt = singleUntil,
            ),
        )
        // Em janela juntada (H5), mensagem da 1ª queda (<= resumedAt) vista em resumedAt passa;
        // mensagem nascida ao vivo depois de resumedAt e recusada antes de u2 continua FALSE mesmo se receivedAt >= u2 - 10 min.
        val u1 = t0 + 10 * minute
        val u2 = t0 + 25 * minute
        assertTrue(
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 5 * minute,
                receivedAt = u1,
                now = u2,
                blindFrom = t0,
                blindUntil = u2,
                resumedAt = u1,
            ),
        )
        assertFalse(
            "mensagem recusada ao vivo entre quedas não pode ressuscitar em now >= blindUntil",
            OperationalEventAge.bornInBlindWindow(
                timestamp = t0 + 12 * minute,
                receivedAt = t0 + 18 * minute,
                now = u2,
                blindFrom = t0,
                blindUntil = u2,
                resumedAt = u1,
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `RobotWatchState preserves window and merges connectHeartbeat under small clock pullback while clearing far future`() {
        val state = RobotWatchState(context, now = { baseClock })

        // 1) activeBlindWindow e activeBlindResumeAt simétricos na fronteira de 10 min e acima dela.
        val from = baseClock
        val until = baseClock + 20 * minute
        state.blindFrom = from
        state.blindUntil = until
        state.blindResumeAt = until

        val exactPullback = until - FUTURE_GENERATION_TOLERANCE_MS
        assertEquals(from to until, state.activeBlindWindow(exactPullback))
        assertEquals(until, state.activeBlindResumeAt(exactPullback))

        // Relógio inválido (<= 0) falha fechado sem apagar janela gravada em disco.
        assertEquals(0L to 0L, state.activeBlindWindow(0L))
        assertEquals(0L, state.activeBlindResumeAt(0L))
        assertEquals(until, state.blindUntil)

        // 1 ms além da tolerância: activeBlindResumeAt limpa em disco (simétrico a activeBlindWindow).
        val beyondPullback = until - FUTURE_GENERATION_TOLERANCE_MS - 1L
        assertEquals(0L, state.activeBlindResumeAt(beyondPullback))
        assertEquals("activeBlindResumeAt deve limpar blindFrom em disco quando stale", 0L, state.blindFrom)
        assertEquals("activeBlindResumeAt deve limpar blindUntil em disco quando stale", 0L, state.blindUntil)
        assertEquals("activeBlindResumeAt deve limpar blindResumeAt em disco quando stale", 0L, state.blindResumeAt)

        // 2) 2ª reconexão durante recuo pequeno (0 < existingUntil - at <= 10 min) preserva blindFrom e maxOf(existingUntil, at).
        val t0 = baseClock
        state.recordAlive(t0, force = true)
        val u1 = t0 + 20 * minute
        assertTrue(state.connectHeartbeat(at = u1, openWindow = true).opened)
        assertEquals(t0 to u1, state.activeBlindWindow(u1))

        // Relógio recua 5 min; o ouvinte grava sinal de vida em t0+15m e sofre nova queda até t0+18m.
        state.recordAlive(t0 + 15 * minute, force = true)
        val u2 = t0 + 18 * minute
        assertTrue(state.connectHeartbeat(at = u2, openWindow = true).opened)
        assertEquals("2ª reconexão sob recuo pequeno deve preservar blindFrom anterior", t0, state.blindFrom)
        assertEquals("2ª reconexão sob recuo pequeno mantém maxOf(existingUntil, at)", u1, state.blindUntil)
        assertEquals(t0 to u1, state.activeBlindWindow(u2))
        assertEquals(u1, state.activeBlindResumeAt(u2))

        // Controle: pausa entre as quedas impede junção mesmo sob recuo pequeno.
        state.markPauseReleased(u1 + 1_000L)
        state.recordAlive(t0 + 16 * minute, force = true)
        val u3 = t0 + 19 * minute
        assertTrue(state.connectHeartbeat(at = u3, openWindow = true).opened)
        assertEquals("pausa entre quedas não junta com blindFrom anterior", t0 + 16 * minute, state.blindFrom)
        assertEquals(u3, state.blindUntil)
    }

    @Test(timeout = 30_000)
    fun `processor and adapter answer outage message under small clock pullback while still blocking future timestamp`() = runBlocking {
        val t0 = baseClock
        val blindUntil = t0 + 20 * minute
        val pulledClock = t0 + 15 * minute // recuo de 5 min (< 10 min)

        seedShopForChat(chat, "c-blind-pullback", "Ana", observedAt = t0 - 60 * minute)
        // Liga o robô ANTES de gravar a janela da queda: `paused = false` chama `markOwnerResumed()` (contrato H3),
        // que apaga propositalmente qualquer janela de cegueira anterior à retomada manual.
        val settings = MessagingSettings(context, now = { pulledClock }).apply {
            setListenerConnected(false, persistLastKnown = false)
            operationalEnabled = true
            paused = false
            setListenerConnected(true, persistLastKnown = false)
        }
        val state = RobotWatchState(context, now = { pulledClock })
        state.blindFrom = t0
        state.blindUntil = blindUntil
        state.blindResumeAt = blindUntil
        state.lastAliveAt = blindUntil
        assertEquals(t0 to blindUntil, state.activeBlindWindow(pulledClock))
        assertEquals(blindUntil, state.activeBlindResumeAt(pulledClock))
        val fake = FakeMessagingAdapter()
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { pulledClock },
            settings = settings,
            blindWindow = { at -> state.activeBlindWindow(at) },
            blindResumeAt = { at -> state.activeBlindResumeAt(at) },
        )

        // 1) Mensagem nascida na queda (t0 + 5 min; idade = 10 min > 5 min de chegada normal) deve ser respondida!
        val outageMsg = OperationalEvent("ev-outage-1", "oi", t0 + 5 * minute, own = false)
        val outageBatch = OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Ana", listOf(outageMsg))
        val answered = processor.process(outageBatch, receivedAt = mapOf(outageMsg.eventKey to pulledClock))
        assertEquals("mensagem da queda sob recuo pequeno de relógio não pode ser descartada", SendResult.Sent, answered)
        assertEquals(1, fake.sent.size)

        // O OperationalAndroidAdapter também aceita a mensagem da queda sob recuo pequeno de relógio.
        val (adapterSbn, _) = replySbn(108, "blind-pullback-adapter", body = "oi", at = t0 + 5 * minute)
        val adapterBatch = requireNotNull(OperationalNotificationParser.parse(adapterSbn.packageName, 7L, adapterSbn.notification))
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = adapterBatch,
            notificationKey = adapterSbn.key,
            currentNotification = { adapterSbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { pulledClock },
            eventReceivedAt = mapOf(adapterBatch.events.single().eventKey to pulledClock),
            blindFrom = t0,
            blindUntil = blindUntil,
        )
        assertEquals(SendResult.Sent, adapter.send(adapterBatch.identityHash, "Oi Ana!"))

        // 2) Mensagem com timestamp > now (t0 + 17 min > t0 + 15 min) continua bloqueada mesmo dentro de [blindFrom, blindUntil]!
        val futureMsg = OperationalEvent("ev-future-1", "oi futuro", t0 + 17 * minute, own = false)
        assertFalse(
            OperationalEventAge.answerable(
                timestamp = futureMsg.timestamp,
                receivedAt = pulledClock,
                now = pulledClock,
                blindFrom = t0,
                blindUntil = blindUntil,
            ),
        )
        val futureBatch = OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Ana", listOf(futureMsg))
        assertNull(
            "mensagem com timestamp > now continua bloqueada no processador",
            processor.process(futureBatch, receivedAt = mapOf(futureMsg.eventKey to pulledClock)),
        )
        assertEquals("nenhuma resposta extra para mensagem com timestamp futuro", 1, fake.sent.size)

        val (futureSbn, _) = replySbn(109, "blind-pullback-future", body = "oi futuro", at = t0 + 17 * minute)
        val futureAdapterBatch = requireNotNull(OperationalNotificationParser.parse(futureSbn.packageName, 7L, futureSbn.notification))
        val futureAdapter = OperationalAndroidAdapter(
            context = context,
            expected = futureAdapterBatch,
            notificationKey = futureSbn.key,
            currentNotification = { futureSbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { pulledClock },
            eventReceivedAt = mapOf(futureAdapterBatch.events.single().eventKey to pulledClock),
            blindFrom = t0,
            blindUntil = blindUntil,
        )
        assertEquals(
            SendResult.Unavailable("Evento fora do prazo"),
            futureAdapter.send(futureAdapterBatch.identityHash, "Oi"),
        )
    }
}
