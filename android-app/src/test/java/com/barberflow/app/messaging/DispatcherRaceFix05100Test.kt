package com.barberflow.app.messaging

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.room.Room
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class DispatcherRaceFix05100Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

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
        MessagingSettings(context).setListenerConnected(false)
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
        MessagingSettings(context).setListenerConnected(false)
        KeepAlive.resetPendingForTest()
        FileDispatcherCacheStore.clear(context)
        ActivationRuntime.resetForTest()
        File(context.noBackupFilesDir, "activation.v1").delete()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
    }

    private fun activateDevice(): File {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "disp05100-keys-${System.nanoTime()}").apply { mkdirs() }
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

    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun compatPerson(
        name: String,
        key: String? = null,
        uri: String? = null,
    ): androidx.core.app.Person =
        androidx.core.app.Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun operationalBatch(
        chatId: String,
        events: List<OperationalEvent>,
        label: String = "Cliente",
    ) = OperationalBatch(
        identityHash = chatId,
        identitySource = OperationalIdentitySource.SHORTCUT,
        displayLabel = label,
        events = events,
    )

    private fun replySbnWithPending(
        id: Int,
        shortcut: String,
        body: String,
        at: Long,
        intentAction: String = "local.test.disp05100.$id",
        requestCode: Int = id,
        withReplyAction: Boolean = true,
        sender: Person = person("Cliente", "peer-$shortcut"),
        self: Person = person("Loja", "self"),
    ): Pair<StatusBarNotification, PendingIntent?> {
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, sender))
        val builder = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
        val pending = if (withReplyAction) {
            PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(intentAction),
                PendingIntent.FLAG_UPDATE_CURRENT,
            ).also { pi ->
                shadowOf(pi).setCreatorPackage("com.whatsapp.w4b")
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

    private fun legacyPlatformNotification(
        shortcut: String? = "chat-legacy",
        self: Person = person("Loja", "self"),
        sender: Person = person("Cliente", "peer"),
        body: String = "oi",
        at: Long = 1_000L,
    ): Notification = Notification.Builder(context, "test")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setShortcutId(shortcut)
        .setStyle(
            Notification.MessagingStyle(self)
                .setGroupConversation(false)
                .addMessage(Notification.MessagingStyle.Message(body, at, sender)),
        )
        .build()

    private fun outboxStateAndAttempts(outboxId: String): Pair<String, Int> =
        db.openHelper.readableDatabase
            .query("SELECT state, attempts FROM outbox WHERE id = ?", arrayOf<Any>(outboxId))
            .use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getInt(1) else "" to 0
            }

    private suspend fun seedPendingOutbox(
        sbn: StatusBarNotification,
        clientId: String,
        clientName: String,
        dedupKey: String,
        body: String,
        at: Long,
    ): Pair<String, String> {
        val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
        val chatId = parsed.identityHash
        val eventKey = parsed.events.single().eventKey
        val outboxId = "reply:$eventKey"
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        val bindings = ConversationBindings(db)
        bindings.observe(chatId, clientName, at - 30_000L)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0))
        dao.insertEvent(InboundEventEntity(eventKey, at))
        dao.enqueue(
            OutboxEntity(
                id = outboxId,
                conversationId = chatId,
                body = body,
                deduplicationKey = dedupKey,
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = at - 10L,
            ),
        )
        return chatId to outboxId
    }

    private suspend fun waitUntil(what: String, timeoutMs: Long = 15_000L, check: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
            delay(20)
        }
    }

    // ---------- 1) OperationalEventDispatcher: reentrega durante inFlight invalidado ----------

    @Test(timeout = 30_000)
    fun `redelivery during invalidated inFlight reruns once with zero attempts`() = runBlocking {
        val chatId = "wa:" + "1".repeat(64)
        val batch = operationalBatch(chatId, listOf(OperationalEvent("ev-r1", "oi", 1_000L, own = false)))
        val calls = AtomicInteger(0)
        val seenAttempts = CopyOnWriteArrayList<Triple<Int, Int, Int>>()
        val enteredFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val finishedSecond = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var dispatcher: OperationalEventDispatcher
        dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { 2_000L },
            processAttempt = { work ->
                val n = calls.incrementAndGet()
                seenAttempts.add(Triple(work.attempt, work.skewAttempt, work.trayAttempt))
                if (n == 1) {
                    dispatcher.setInFlightRedeliverable(work, true)
                    enteredFirst.complete(Unit)
                    releaseFirst.await()
                } else {
                    finishedSecond.complete(Unit)
                }
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch, "k-1"))
            withTimeout(5_000L) { enteredFirst.await() }
            assertTrue(dispatcher.enqueue(batch, "k-1"))
            assertEquals(0, dispatcher.pendingConversations)
            releaseFirst.complete(Unit)
            withTimeout(5_000L) { finishedSecond.await() }
            delay(100)
            assertEquals(2, calls.get())
            assertEquals(listOf(Triple(0, 0, 0), Triple(0, 0, 0)), seenAttempts.toList())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `redelivery during normal inFlight returning null does not rerun`() = runBlocking {
        val chatId = "wa:" + "2".repeat(64)
        val batch = operationalBatch(chatId, listOf(OperationalEvent("ev-r2", "oi", 1_000L, own = false)))
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { 2_000L },
            processAttempt = {
                calls.incrementAndGet()
                entered.complete(Unit)
                release.await()
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch, "k-2"))
            withTimeout(5_000L) { entered.await() }
            assertTrue(dispatcher.enqueue(batch, "k-2"))
            assertEquals(0, dispatcher.pendingConversations)
            release.complete(Unit)
            delay(150)
            assertEquals(1, calls.get())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `redelivery during invalidated inFlight returning retry keeps retry attempt`() = runBlocking {
        val chatId = "wa:" + "3".repeat(64)
        val batch = operationalBatch(chatId, listOf(OperationalEvent("ev-r3", "oi", 1_000L, own = false)))
        val attemptsSeen = CopyOnWriteArrayList<Int>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val retryDone = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var dispatcher: OperationalEventDispatcher
        dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { System.currentTimeMillis() },
            processAttempt = { work ->
                attemptsSeen.add(work.attempt)
                if (work.attempt == 0) {
                    dispatcher.setInFlightRedeliverable(work, true)
                    entered.complete(Unit)
                    release.await()
                    RetryDirective(System.currentTimeMillis() + 30L)
                } else {
                    retryDone.complete(Unit)
                    null
                }
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch, "k-3"))
            withTimeout(5_000L) { entered.await() }
            assertTrue(dispatcher.enqueue(batch, "k-3"))
            release.complete(Unit)
            withTimeout(5_000L) { retryDone.await() }
            delay(150)
            assertEquals(listOf(0, 1), attemptsSeen.toList())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `redelivery before invalidation still reruns when attempt finishes stale`() = runBlocking {
        val chatId = "wa:" + "4".repeat(64)
        val batch = operationalBatch(chatId, listOf(OperationalEvent("ev-r4", "oi", 1_000L, own = false)))
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var dispatcher: OperationalEventDispatcher
        dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { 2_000L },
            processAttempt = { work ->
                if (calls.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    release.await()
                    dispatcher.setInFlightRedeliverable(work, true)
                } else {
                    secondDone.complete(Unit)
                }
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch, "k-4"))
            withTimeout(5_000L) { entered.await() }
            assertTrue(dispatcher.enqueue(batch, "k-4"))
            release.complete(Unit)
            withTimeout(5_000L) { secondDone.await() }
            delay(100)
            assertEquals(2, calls.get())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `redelivery during invalidated inFlight yields to newer snapshot`() = runBlocking {
        val chatId = "wa:" + "5".repeat(64)
        val batch1 = operationalBatch(chatId, listOf(OperationalEvent("ev-r5a", "oi", 1_000L, own = false)))
        val batch2 = operationalBatch(chatId, listOf(OperationalEvent("ev-r5b", "novo", 2_000L, own = false)))
        val seenKeys = CopyOnWriteArrayList<String>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var dispatcher: OperationalEventDispatcher
        dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { 2_000L },
            processAttempt = { work ->
                seenKeys.add(work.batch.events.single().eventKey)
                if (work.batch == batch1) {
                    dispatcher.setInFlightRedeliverable(work, true)
                    entered.complete(Unit)
                    release.await()
                } else {
                    secondDone.complete(Unit)
                }
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch1, "k-5a"))
            withTimeout(5_000L) { entered.await() }
            assertTrue(dispatcher.enqueue(batch1, "k-5a"))
            assertTrue(dispatcher.enqueue(batch2, "k-5b"))
            release.complete(Unit)
            withTimeout(5_000L) { secondDone.await() }
            delay(100)
            assertEquals(listOf("ev-r5a", "ev-r5b"), seenKeys.toList())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `redelivery during invalidated inFlight honors resetState`() = runBlocking {
        val chatId = "wa:" + "6".repeat(64)
        val batch = operationalBatch(chatId, listOf(OperationalEvent("ev-r6", "oi", 1_000L, own = false)))
        val calls = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var dispatcher: OperationalEventDispatcher
        dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { 2_000L },
            processAttempt = { work ->
                calls.incrementAndGet()
                dispatcher.setInFlightRedeliverable(work, true)
                entered.complete(Unit)
                release.await()
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch, "k-6"))
            withTimeout(5_000L) { entered.await() }
            assertTrue(dispatcher.enqueue(batch, "k-6"))
            dispatcher.resetState()
            release.complete(Unit)
            delay(150)
            assertEquals(1, calls.get())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `redeliverable allowlist rejects non-race errors even with tray flags set`() {
        val rejectedReasons = listOf(
            "Falha ao ler a notificação",
            "Sem ação de resposta compatível",
            "Notificação sem identidade verificável",
            "Automação pausada",
            "Conversa não vinculada",
            "Evento fora do prazo",
            "Evento indisponível",
            MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC,
        )
        rejectedReasons.forEach { reason ->
            assertFalse(
                "motivo nao-corrida '$reason' nao pode marcar inFlightRedeliverable",
                isRedeliverableOperationalOutcome(
                    result = SendResult.Unavailable(reason),
                    snapshotMismatchSeen = true,
                    trayUnreadableSeen = true,
                    unreadableInSend = false,
                ),
            )
        }
        assertFalse(
            isRedeliverableOperationalOutcome(
                result = SendResult.Unavailable("Vínculo ou autorização alterados"),
                snapshotMismatchSeen = false,
                trayUnreadableSeen = true,
                unreadableInSend = false,
            ),
        )
        assertTrue(
            isRedeliverableOperationalOutcome(
                result = SendResult.Unavailable("Vínculo ou autorização alterados"),
                snapshotMismatchSeen = true,
                trayUnreadableSeen = false,
                unreadableInSend = false,
            ),
        )
        assertTrue(
            isRedeliverableOperationalOutcome(
                result = SendResult.Unavailable("Vínculo ou autorização alterados"),
                snapshotMismatchSeen = false,
                trayUnreadableSeen = false,
                unreadableInSend = true,
            ),
        )
        listOf("Notificação atualizada", "Notificação substituída", "Notificação indisponível").forEach { reason ->
            assertTrue(
                isRedeliverableOperationalOutcome(
                    result = SendResult.Unavailable(reason),
                    snapshotMismatchSeen = false,
                    trayUnreadableSeen = false,
                    unreadableInSend = false,
                ),
            )
        }
        assertFalse(isRedeliverableOperationalOutcome(SendResult.Sent, true, true, true))
        assertFalse(isRedeliverableOperationalOutcome(SendResult.Failed("erro"), true, true, true))
        assertFalse(isRedeliverableOperationalOutcome(null, false, false, false))
        assertTrue(isRedeliverableOperationalOutcome(null, true, false, false))
        assertTrue(isRedeliverableOperationalOutcome(null, false, true, false))
    }

    @Test(timeout = 30_000)
    fun `redelivery during listener disconnected stale path reruns on reconnect`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbnWithPending(31, "chat-disc-redeliv", "oi", now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(sbn, "c-disc", "Ana", "reply:disc-1", "Oi!", now - 1_000L)
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()
            settings.setListenerConnected(false)

            val reconnected = AtomicBoolean(false)
            service.activeNotificationsProvider = { arrayOf(sbn) }
            service.beforeTakeAlertSignalForTest = {
                if (reconnected.compareAndSet(false, true)) {
                    settings.setListenerConnected(true)
                    service.onNotificationPosted(sbn)
                }
            }
            service.onNotificationPosted(sbn)

            waitUntil("entrega apos reentrega durante !listenerConnected", timeoutMs = 15_000L) {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            assertTrue(reconnected.get())
            assertEquals("SENT", db.dao().outboxMessage(outboxId)?.state)
            assertEquals(1, shadowOf(context as Application).broadcastIntents.size)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `redelivery during deliverPendingAlertSuspend after CanceledException reruns`() = runBlocking {
        val keysDir = activateDevice()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val at = now - 1_000L
            val (sbnCanceled, pending1) = replySbnWithPending(
                id = 41,
                shortcut = "chat-cancel-redeliv",
                body = "oi",
                at = at,
                intentAction = "local.test.disp05100.cancel.old",
                requestCode = 410,
            )
            val (sbnLive, _) = replySbnWithPending(
                id = 41,
                shortcut = "chat-cancel-redeliv",
                body = "oi",
                at = at,
                intentAction = "local.test.disp05100.cancel.live",
                requestCode = 411,
            )
            requireNotNull(pending1).cancel()
            val (_, outboxId) = seedPendingOutbox(sbnCanceled, "c-cr", "Bia", "reply:cr-1", "Oi!", at)
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val currentTray = AtomicReference(arrayOf(sbnCanceled))
            val postedLive = AtomicBoolean(false)
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (!postedLive.get() && state == "PENDING" && attempts == 1) {
                    emptyArray()
                } else {
                    currentTray.get()
                }
            }
            service.beforeTakeAlertSignalForTest = {
                if (!postedLive.get() && outboxStateAndAttempts(outboxId) == ("PENDING" to 1)) {
                    postedLive.set(true)
                    currentTray.set(arrayOf(sbnLive))
                    service.onNotificationPosted(sbnLive)
                }
            }
            service.onNotificationPosted(sbnCanceled)

            waitUntil("entrega apos reentrega em deliverPendingAlertSuspend", timeoutMs = 20_000L) {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            assertTrue(postedLive.get())
            assertEquals("SENT", db.dao().outboxMessage(outboxId)?.state)
            assertEquals(1, shadowOf(context as Application).broadcastIntents.size)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `duplicate during deliverPendingAlertSuspend after Sent does not rerun`() = runBlocking {
        val keysDir = activateDevice()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbnWithPending(42, "chat-sent-dup", "oi", now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(sbn, "c-sd", "Caio", "reply:sd-1", "Oi!", now - 1_000L)
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val activeReads = AtomicInteger(0)
            val readsAfterSent = AtomicInteger(-1)
            val postedDup = AtomicBoolean(false)
            val alertReached = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                activeReads.incrementAndGet()
                arrayOf(sbn)
            }
            service.beforeTakeAlertSignalForTest = {
                if (outboxStateAndAttempts(outboxId).first == "SENT" && postedDup.compareAndSet(false, true)) {
                    readsAfterSent.set(activeReads.get())
                    service.onNotificationPosted(sbn)
                    alertReached.complete(Unit)
                }
            }
            service.onNotificationPosted(sbn)

            withTimeout(15_000L) { alertReached.await() }
            delay(350)
            assertTrue(postedDup.get())
            assertEquals("duplicata apos Sent nao pode reler a bandeja", readsAfterSent.get(), activeReads.get())
            assertEquals(1, shadowOf(context as Application).broadcastIntents.size)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 2) Rede de seguranca terminal usa stillGoneFromTray (1 s) ----------

    @Test(timeout = 30_000)
    fun `CanceledException blink returning K2 after delay keeps confirmation PENDING`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn1, pending1) = replySbnWithPending(
                id = 51,
                shortcut = "chat-blink-k2",
                body = "confirmar",
                at = now - 2_000L,
                intentAction = "local.test.disp05100.blink.k1",
                requestCode = 510,
            )
            val (sbn2, _) = replySbnWithPending(
                id = 52,
                shortcut = "chat-blink-k2",
                body = "ok",
                at = now - 1_000L,
                intentAction = "local.test.disp05100.blink.k2",
                requestCode = 511,
            )
            requireNotNull(pending1).cancel()
            val (_, outboxId) = seedPendingOutbox(
                sbn1,
                "c-bk2",
                "Eva",
                "confirm:blink-k2",
                "Confirmado!",
                now - 2_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val pending1Reads = AtomicInteger(0)
            val firstGoneNanos = AtomicLong(0L)
            val waitedMs = AtomicLong(0L)
            val returnedK2 = AtomicBoolean(false)
            val attemptDone = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "PENDING" && attempts == 1) {
                    // Read 1: OperationalMessageProcessor line 1308 (!snapshotCurrent) sees sbn1 so it skips its own wait;
                    // Read 2: finalizeOperationalAttempt currentMatches sees emptyArray();
                    // Read 3: terminal safety net initiallyGone sees emptyArray();
                    // Read 4: terminal safety net stillGoneFromTray (after 1 s) sees sbn2.
                    when (pending1Reads.incrementAndGet()) {
                        1 -> arrayOf(sbn1)
                        2 -> emptyArray()
                        3 -> {
                            firstGoneNanos.compareAndSet(0L, System.nanoTime())
                            emptyArray()
                        }
                        else -> {
                            val start = firstGoneNanos.get()
                            val elapsedMs = if (start > 0L) (System.nanoTime() - start) / 1_000_000L else 0L
                            waitedMs.compareAndSet(0L, elapsedMs)
                            returnedK2.set(true)
                            arrayOf(sbn2)
                        }
                    }
                } else {
                    arrayOf(sbn1)
                }
            }
            service.beforeTakeAlertSignalForTest = { attemptDone.complete(Unit) }
            service.onNotificationPosted(sbn1)

            withTimeout(15_000L) { attemptDone.await() }
            assertTrue("stillGoneFromTray deve devolver K2 apos espera", returnedK2.get())
            assertTrue("espera minima de 1 s (atual: ${waitedMs.get()} ms)", waitedMs.get() >= 900L)
            assertEquals("PENDING", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `CanceledException still gone after delay cancels confirmation and warns`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn1, pending1) = replySbnWithPending(
                id = 53,
                shortcut = "chat-gone-cancel",
                body = "confirmar",
                at = now - 2_000L,
                intentAction = "local.test.disp05100.gone.k1",
                requestCode = 530,
            )
            requireNotNull(pending1).cancel()
            val (_, outboxId) = seedPendingOutbox(
                sbn1,
                "c-gc",
                "Fabi",
                "confirm:gone-1",
                "Confirmado!",
                now - 2_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val pending1Reads = AtomicInteger(0)
            val firstGoneNanos = AtomicLong(0L)
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "PENDING" && attempts == 1) {
                    when (pending1Reads.incrementAndGet()) {
                        1 -> arrayOf(sbn1)
                        2 -> emptyArray()
                        3 -> {
                            firstGoneNanos.compareAndSet(0L, System.nanoTime())
                            emptyArray()
                        }
                        else -> emptyArray()
                    }
                } else {
                    arrayOf(sbn1)
                }
            }
            service.onNotificationPosted(sbn1)

            waitUntil("confirmacao cancelada apos 1 s ausente", timeoutMs = 15_000L) {
                db.dao().outboxMessage(outboxId)?.state == "CANCELLED" &&
                    settings.dismissedConfirmationWarnings.isNotEmpty()
            }
            val elapsedMs = (System.nanoTime() - firstGoneNanos.get()) / 1_000_000L
            assertTrue("deve esperar 1 s antes de cancelar (atual: $elapsedMs ms)", elapsedMs >= 900L)
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(settings.dismissedConfirmationWarnings.isNotEmpty())
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `CanceledException with newer batch queued during delay keeps confirmation`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn1, pending1) = replySbnWithPending(
                id = 54,
                shortcut = "chat-queue-delay",
                body = "confirmar",
                at = now - 2_000L,
                intentAction = "local.test.disp05100.qd.k1",
                requestCode = 540,
            )
            val (sbn2, _) = replySbnWithPending(
                id = 55,
                shortcut = "chat-queue-delay",
                body = "ok",
                at = now - 1_000L,
                intentAction = "local.test.disp05100.qd.k2",
                requestCode = 541,
            )
            requireNotNull(pending1).cancel()
            val (_, outboxId) = seedPendingOutbox(
                sbn1,
                "c-qd",
                "Gabi",
                "confirm:qd-1",
                "Confirmado!",
                now - 2_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val pending1Reads = AtomicInteger(0)
            val postedNewer = AtomicBoolean(false)
            val stateAtFirstFinish = AtomicReference("")
            val warningsAtFirstFinish = AtomicBoolean(false)
            val firstDone = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "PENDING" && attempts == 1) {
                    // Reads 1..3 seguem o mesmo fluxo do teste vizinho (skip wait, no retry,
                    // initiallyGone); read 4 roda dentro de stillGoneFromTray() antes de
                    // hasNewerBatchWaiting(), enfileirando sbn2 deterministicamente.
                    when (pending1Reads.incrementAndGet()) {
                        1 -> arrayOf(sbn1)
                        2 -> emptyArray()
                        3 -> emptyArray()
                        4 -> {
                            if (postedNewer.compareAndSet(false, true)) {
                                service.onNotificationPosted(sbn2)
                            }
                            emptyArray()
                        }
                        else -> emptyArray()
                    }
                } else {
                    arrayOf(sbn1)
                }
            }
            service.beforeTakeAlertSignalForTest = {
                if (firstDone.isActive) {
                    stateAtFirstFinish.set(outboxStateAndAttempts(outboxId).first)
                    warningsAtFirstFinish.set(settings.dismissedConfirmationWarnings.isNotEmpty())
                    firstDone.complete(Unit)
                }
            }
            service.onNotificationPosted(sbn1)

            withTimeout(15_000L) { firstDone.await() }
            assertTrue(postedNewer.get())
            assertEquals("PENDING", stateAtFirstFinish.get())
            assertFalse(warningsAtFirstFinish.get())
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `unavailable notification blink returning tray after delay keeps confirmation`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn1, _) = replySbnWithPending(56, "chat-unavail-blink", "confirmar", now - 2_000L)
            val (_, outboxId) = seedPendingOutbox(
                sbn1,
                "c-ub",
                "Hugo",
                "confirm:ub-1",
                "Confirmado!",
                now - 2_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val uncertainReads = AtomicInteger(0)
            val adapterReadReturnedEmpty = AtomicBoolean(false)
            val pending1Reads = AtomicInteger(0)
            val firstGoneNanos = AtomicLong(0L)
            val waitedMs = AtomicLong(0L)
            val returnedOnStillGone = AtomicBoolean(false)
            val attemptDone = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                when {
                    // Read 1 in UNCERTAIN/1 is deferGate (keep sbn1 so adapter.send runs);
                    // Read 2+ is OperationalAndroidAdapter.currentNotification() -> returns null -> "Notificação indisponível".
                    state == "UNCERTAIN" && attempts == 1 -> {
                        if (uncertainReads.incrementAndGet() == 1) {
                            arrayOf(sbn1)
                        } else {
                            adapterReadReturnedEmpty.set(true)
                            emptyArray()
                        }
                    }
                    state == "PENDING" && attempts == 1 -> {
                        when (pending1Reads.incrementAndGet()) {
                            1 -> arrayOf(sbn1)
                            2 -> emptyArray()
                            3 -> {
                                firstGoneNanos.compareAndSet(0L, System.nanoTime())
                                emptyArray()
                            }
                            else -> {
                                val start = firstGoneNanos.get()
                                val elapsedMs = if (start > 0L) (System.nanoTime() - start) / 1_000_000L else 0L
                                waitedMs.compareAndSet(0L, elapsedMs)
                                returnedOnStillGone.set(true)
                                arrayOf(sbn1)
                            }
                        }
                    }
                    else -> arrayOf(sbn1)
                }
            }
            service.beforeTakeAlertSignalForTest = { attemptDone.complete(Unit) }
            service.onNotificationPosted(sbn1)

            withTimeout(15_000L) { attemptDone.await() }
            assertTrue("adapter.send deve ter visto bandeja vazia", adapterReadReturnedEmpty.get())
            assertTrue("stillGoneFromTray deve ter sido alcancado", pending1Reads.get() >= 4)
            assertTrue(returnedOnStillGone.get())
            assertTrue("espera minima de 1 s (atual: ${waitedMs.get()} ms)", waitedMs.get() >= 900L)
            assertEquals("PENDING", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `MAX_RETRIES non-replaced unavailable still cancels immediately`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbnWithPending(
                id = 57,
                shortcut = "chat-max-term",
                body = "confirmar",
                at = now - 1_000L,
                withReplyAction = false,
            )
            val (_, outboxId) = seedPendingOutbox(
                sbn,
                "c-mt",
                "Ivo",
                "confirm:mt-1",
                "Confirmado!",
                now - 1_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val resetDone = AtomicBoolean(false)
            val pending2ReadsAfterReset = AtomicInteger(0)
            val goneReadsAfterReset = AtomicInteger(0)
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "PENDING" && attempts == 2 && resetDone.compareAndSet(false, true)) {
                    db.openHelper.writableDatabase.execSQL(
                        "UPDATE outbox SET attempts = 1 WHERE id = ?",
                        arrayOf<Any>(outboxId),
                    )
                    arrayOf(sbn)
                } else if (resetDone.get() && state == "PENDING" && attempts == 2) {
                    if (pending2ReadsAfterReset.incrementAndGet() == 1) {
                        arrayOf(sbn)
                    } else {
                        goneReadsAfterReset.incrementAndGet()
                        emptyArray()
                    }
                } else {
                    arrayOf(sbn)
                }
            }
            service.onNotificationPosted(sbn)

            waitUntil("cancelamento imediato em MAX_RETRIES", timeoutMs = 20_000L) {
                db.dao().outboxMessage(outboxId)?.state == "CANCELLED" &&
                    settings.dismissedConfirmationWarnings.isNotEmpty()
            }
            assertTrue(resetDone.get())
            assertEquals("nao deve esperar stillGoneFromTray em MAX_RETRIES nao substituida", 1, goneReadsAfterReset.get())
            assertEquals("CANCELLED", db.dao().outboxMessage(outboxId)?.state)
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 3) matchesLookup retorna null em RuntimeException ----------

    @Test(timeout = 30_000)
    fun `matchesLookup RuntimeException in extraPermitted preserves attempts and retries`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbnWithPending(61, "chat-lookup-extra", "confirmar", now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(
                sbn,
                "c-le",
                "Julia",
                "confirm:le-1",
                "Confirmado!",
                now - 1_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val uncertainActiveReads = AtomicInteger(0)
            val sawExtraPermittedTrayRead = AtomicBoolean(false)
            val uncertainSerialCalls = AtomicInteger(0)
            val threwInExtra = AtomicBoolean(false)
            val sawUnreadableDiag = AtomicBoolean(false)
            val sawExhaustedEver = AtomicBoolean(false)
            service.profileSerialProvider = {
                val diag = settings.lastDiagnostic
                if (diag == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC) sawExhaustedEver.set(true)
                if (threwInExtra.get() && diag == "Notificações do Android indisponíveis no momento.") {
                    sawUnreadableDiag.set(true)
                }
                // UNCERTAIN/1 serial calls:
                // 1: deferGate -> snapshotCurrent();
                // 2: OperationalAndroidAdapter.kt:76;
                // 3: OperationalNotificationParser.replyAction (:371, swallows RuntimeException);
                // 4: extraPermitted -> matchesLookup (OperationalAndroidAdapter.kt:92).
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "UNCERTAIN" && attempts == 1 &&
                    uncertainSerialCalls.incrementAndGet() == 4 &&
                    threwInExtra.compareAndSet(false, true)
                ) {
                    throw SecurityException("serial binder falhou")
                }
                7L
            }
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "UNCERTAIN" && attempts == 1 && uncertainActiveReads.incrementAndGet() == 3) {
                    sawExtraPermittedTrayRead.set(true)
                }
                arrayOf(sbn)
            }
            service.onNotificationPosted(sbn)

            waitUntil("entrega apos RuntimeException em matchesLookup", timeoutMs = 15_000L) {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            val row = requireNotNull(db.dao().outboxMessage(outboxId))
            assertTrue("extraPermitted deve ter sido atingido antes do erro", sawExtraPermittedTrayRead.get())
            assertTrue("matchesLookup dentro de extraPermitted deve ter falhado uma vez", threwInExtra.get())
            assertTrue("deve registrar diagnostico transitorio de bandeja indisponivel", sawUnreadableDiag.get())
            assertFalse("nao pode registrar EXHAUSTED antes de esgotar tentativas", sawExhaustedEver.get())
            assertEquals("SENT", row.state)
            assertEquals("RuntimeException em matchesLookup nao pode queimar tentativa", 1, row.attempts)
            assertEquals(1, shadowOf(context as Application).broadcastIntents.size)
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `matchesLookup RuntimeException on initial lookup avoids premature exhausted diag`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        try {
            val now = System.currentTimeMillis()
            val (sbn, _) = replySbnWithPending(62, "chat-lookup-init", "confirmar", now - 1_000L)
            val (_, outboxId) = seedPendingOutbox(
                sbn,
                "c-li",
                "Lia",
                "confirm:li-1",
                "Confirmado!",
                now - 1_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val serialCalls = AtomicInteger(0)
            val threwOnInitial = AtomicBoolean(false)
            val sawUnreadableDiag = AtomicBoolean(false)
            val sawExhaustedEver = AtomicBoolean(false)
            service.profileSerialProvider = {
                val diag = settings.lastDiagnostic
                if (diag == TRAY_UNREADABLE_EXHAUSTED_DIAGNOSTIC) sawExhaustedEver.set(true)
                if (threwOnInitial.get() && diag == "Notificações do Android indisponíveis no momento.") {
                    sawUnreadableDiag.set(true)
                }
                if (serialCalls.incrementAndGet() == 2 && threwOnInitial.compareAndSet(false, true)) {
                    throw SecurityException("serial inicial falhou")
                }
                7L
            }
            service.activeNotificationsProvider = { arrayOf(sbn) }
            service.onNotificationPosted(sbn)

            waitUntil("entrega apos RuntimeException inicial em matchesLookup", timeoutMs = 15_000L) {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }
            assertTrue(threwOnInitial.get())
            assertTrue(sawUnreadableDiag.get())
            assertFalse(sawExhaustedEver.get())
            assertEquals(1, db.dao().outboxMessage(outboxId)?.attempts)
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 4) NotificationParser.parseOutcome legado ----------

    @Test(timeout = 30_000)
    fun `legacy parseOutcome ignores non personal JID in shortcutId`() {
        val blocked = listOf(
            "120363012345678901@g.us",
            "status@broadcast",
            "120363000000000000@newsletter",
            "grupo\u2063@g.us",
            "STATUS@BROADCAST",
        )
        blocked.forEach { shortcut ->
            assertEquals(
                "shortcut $shortcut deve ser ignorado",
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome(
                    "com.whatsapp.w4b",
                    "k-sc",
                    legacyPlatformNotification(shortcut = shortcut),
                    1_000L,
                ),
            )
        }
        val valid = NotificationParser.parseOutcome(
            "com.whatsapp.w4b",
            "k-sc",
            legacyPlatformNotification(shortcut = "chat-123"),
            1_000L,
        )
        assertTrue(valid is LegacyParseOutcome.Parsed)
        assertEquals("chat-123", (valid as LegacyParseOutcome.Parsed).message.conversationId)
    }

    @Test(timeout = 30_000)
    fun `legacy parseOutcome ignores non personal JID in EXTRA_MESSAGING_PERSON`() {
        val blockedSelf = listOf(
            person("Loja", key = "120363@g.us"),
            person("Loja", uri = "wa:status@broadcast"),
            person("Loja", key = "120363@newsletter"),
            person("Loja", key = "120363\u2063@g.us"),
        )
        blockedSelf.forEach { self ->
            assertEquals(
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome(
                    "com.whatsapp.w4b",
                    "k-ep",
                    legacyPlatformNotification(self = self),
                    1_000L,
                ),
            )
        }
        val wrongType = legacyPlatformNotification().apply {
            extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, Uri.parse("https://example.com/bad"))
        }
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-ep", wrongType, 1_000L),
        )
        val blockedPeer = listOf(
            person("Cliente", key = "120363@g.us"),
            person("Cliente", uri = "wa:status@broadcast"),
        )
        blockedPeer.forEach { peer ->
            assertEquals(
                LegacyParseOutcome.Ignored,
                NotificationParser.parseOutcome(
                    "com.whatsapp.w4b",
                    "k-ep",
                    legacyPlatformNotification(sender = peer),
                    1_000L,
                ),
            )
        }
        val valid = NotificationParser.parseOutcome(
            "com.whatsapp.w4b",
            "k-ep",
            legacyPlatformNotification(),
            1_000L,
        )
        assertNotNull((valid as? LegacyParseOutcome.Parsed)?.message)
    }

    @Test(timeout = 30_000)
    fun `legacy parseOutcome rejects non personal JID in compat style user`() {
        val compatGroupSelf = NotificationCompat.MessagingStyle(compatPerson("Loja", key = "120363@g.us"))
            .setGroupConversation(false)
            .addMessage("oi", 1_000L, compatPerson("Cliente", key = "peer"))
        val notif = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(compatGroupSelf)
            .build()
        assertEquals(
            LegacyParseOutcome.Ignored,
            NotificationParser.parseOutcome("com.whatsapp.w4b", "k-compat", notif, 1_000L),
        )
    }

    @Test(timeout = 30_000)
    fun `legacy parseOutcome keeps valid 1to1 notification working without shortcut`() {
        val parsed = NotificationParser.parseOutcome(
            "com.whatsapp.w4b",
            "fallback-key",
            legacyPlatformNotification(shortcut = null),
            1_000L,
        )
        assertTrue(parsed is LegacyParseOutcome.Parsed)
        assertEquals("fallback-key", (parsed as LegacyParseOutcome.Parsed).message.conversationId)
    }
}
