package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.contactNameKey
import com.barberflow.app.contatos.isMatchableLabel
import com.barberflow.app.contatos.pareceRotuloDeTelefone
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversas.avatarInitial
import com.barberflow.app.conversas.safeClientName
import com.barberflow.app.conversas.safeContactName
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class OutboxAndAgeHardening0588Test {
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

    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun activateDevice(): File {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "wa0588-keys-${System.nanoTime()}").apply { mkdirs() }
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

    private fun replySbn(
        id: Int,
        shortcut: String?,
        body: String,
        at: Long,
        sender: Person = person("Cliente", "peer-$shortcut"),
        self: Person = person("Loja", "self"),
        group: Boolean = false,
    ): StatusBarNotification {
        val pending = PendingIntent.getBroadcast(
            context,
            id,
            Intent("local.test.reply.$id"),
            PendingIntent.FLAG_UPDATE_CURRENT,
        )
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build())
            .build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(group)
            .addMessage(Notification.MessagingStyle.Message(body, at, sender))
        val notification = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .addAction(action)
            .build()
        return StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            id,
            null,
            0,
            0,
            0,
            notification,
            Process.myUserHandle(),
            at,
        )
    }

    private suspend fun seedHumanChat(chatId: String, clientId: String = "c-human") {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, "Ana", ""))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Ana",
                clientId = clientId,
                paused = false,
                lastSeenAt = 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatId,
                clientId = clientId,
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = 1_000L,
                bookingKey = "bk-$clientId",
            ),
        )
    }

    private suspend fun waitUntil(what: String, timeoutMs: Long = 10_000L, check: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
            delay(20)
        }
    }

    private fun outboxStateAndAttempts(outboxId: String): Pair<String, Int> =
        db.openHelper.readableDatabase
            .query("SELECT state, attempts FROM outbox WHERE id = ?", arrayOf<Any>(outboxId))
            .use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) to cursor.getInt(1) else "" to -1
            }

    // ---------- #1: bandeja ilegível vs ausente ----------

    @Test
    fun `lookupTrayNotification calls onUnreadable when activeNotifications is null or throws`() {
        val sbn = replySbn(10, "chat-lookup", "oi", 1_000L)
        var calls = 0

        assertEquals(
            TrayNotificationLookup.Unreadable,
            lookupTrayNotification(sbn.key, { null }, onUnreadable = { calls++ }),
        )
        assertEquals("active == null deve acionar onUnreadable", 1, calls)

        assertEquals(
            TrayNotificationLookup.Unreadable,
            lookupTrayNotification(sbn.key, { throw SecurityException("rebind") }, onUnreadable = { calls++ }),
        )
        assertEquals("SecurityException deve acionar onUnreadable", 2, calls)

        assertEquals(
            TrayNotificationLookup.Missing,
            lookupTrayNotification(sbn.key, { emptyArray() }, onUnreadable = { calls++ }),
        )
        assertEquals(
            TrayNotificationLookup.Found(sbn),
            lookupTrayNotification(sbn.key, { arrayOf(sbn) }, onUnreadable = { calls++ }),
        )
        assertEquals("leituras boas não devem acionar onUnreadable", 2, calls)
    }

    @Test
    fun `securityException reading activeNotifications unclaims outbox without burning attempts even at attempts 2`() = runBlocking {
        val sbn = replySbn(11, "chat-rebind", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { throw SecurityException("HyperOS rebind") },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { 2_000L },
        )

        db.dao().enqueue(OutboxEntity("ob-0", batch.identityHash, "Oi!", "reply:0", state = "PENDING", attempts = 0))
        db.dao().enqueue(OutboxEntity("ob-2", batch.identityHash, "Oi!", "reply:2", state = "PENDING", attempts = 2))
        val dispatcher = OutboxDispatcher(db, adapter, pauseGate = { false }, retryUnavailable = true, now = { 2_000L })

        assertEquals(SendResult.Unavailable("Notificação indisponível"), dispatcher.dispatch("ob-0"))
        val row0 = requireNotNull(db.dao().outboxMessage("ob-0"))
        assertEquals("PENDING", row0.state)
        assertEquals("piscada de rebind não pode gastar tentativa 0 -> 1", 0, row0.attempts)

        assertEquals(SendResult.Unavailable("Notificação indisponível"), dispatcher.dispatch("ob-2"))
        val row2 = requireNotNull(db.dao().outboxMessage("ob-2"))
        assertEquals("PENDING", row2.state)
        assertEquals("piscada de rebind na 3ª tentativa não pode virar FAILED", 2, row2.attempts)
        assertTrue(shadowOf(context as android.app.Application).broadcastIntents.isEmpty())
    }

    @Test
    fun `securityException with combined partners restores notice body and unclaims group without burning attempts`() = runBlocking {
        val sbn = replySbn(12, "chat-rebind-group", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        seedHumanChat(batch.identityHash, "c-rebind")
        val noticeBody = "Já avisei a equipe."
        val confirmBody = "Horário confirmado!"
        db.dao().enqueue(
            OutboxEntity(
                id = "reply:notice",
                conversationId = batch.identityHash,
                body = noticeBody,
                deduplicationKey = HumanWaiting.handoffKey(batch.identityHash, 1_000L, "ev-n"),
                state = "PENDING",
                attempts = 1,
            ),
        )
        db.dao().enqueue(
            OutboxEntity(
                id = "reply:confirm",
                conversationId = batch.identityHash,
                body = confirmBody,
                deduplicationKey = "confirm:rebind-1",
                state = "PENDING",
                attempts = 0,
            ),
        )
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { throw SecurityException("rebind") },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { 2_000L },
        )
        val dispatcher = OutboxDispatcher(db, adapter, pauseGate = { false }, retryUnavailable = true, now = { 2_000L })

        val result = dispatcher.dispatch("reply:notice", listOf("reply:confirm"))
        assertEquals(SendResult.Unavailable("Notificação indisponível"), result)
        val notice = requireNotNull(db.dao().outboxMessage("reply:notice"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:confirm"))
        assertEquals("PENDING", notice.state)
        assertEquals(1, notice.attempts)
        assertEquals("corpo combinado deve voltar ao texto original do aviso", noticeBody, notice.body)
        assertEquals("PENDING", partner.state)
        assertEquals(0, partner.attempts)
    }

    @Test
    fun `missing notification null still burns outbox attempts unlike unreadable SecurityException`() = runBlocking {
        val sbn = replySbn(13, "chat-missing", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { null },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { 2_000L },
        )
        db.dao().enqueue(OutboxEntity("ob-miss-0", batch.identityHash, "Oi!", "reply:m0", state = "PENDING", attempts = 0))
        db.dao().enqueue(OutboxEntity("ob-miss-2", batch.identityHash, "Oi!", "reply:m2", state = "PENDING", attempts = 2))
        val dispatcher = OutboxDispatcher(db, adapter, pauseGate = { false }, retryUnavailable = true, now = { 2_000L })

        assertEquals(SendResult.Unavailable("Notificação indisponível"), dispatcher.dispatch("ob-miss-0"))
        val row0 = requireNotNull(db.dao().outboxMessage("ob-miss-0"))
        assertEquals("PENDING", row0.state)
        assertEquals("notificação ausente continua gastando tentativa", 1, row0.attempts)

        assertEquals(SendResult.Unavailable("Notificação indisponível"), dispatcher.dispatch("ob-miss-2"))
        val row2 = requireNotNull(db.dao().outboxMessage("ob-miss-2"))
        assertEquals("FAILED", row2.state)
        assertEquals(3, row2.attempts)
    }

    @Test
    fun `trayUnreadable with cancelOnUnavailable true cancels secondary message instead of leaving it pending`() = runBlocking {
        val sbn = replySbn(14, "chat-sec-cancel", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { throw SecurityException("rebind") },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect -> effect() },
            now = { 2_000L },
        )
        db.dao().enqueue(OutboxEntity("ob-sec", batch.identityHash, "Pergunta extra", "reply:sec", state = "PENDING", attempts = 0))
        val dispatcher = OutboxDispatcher(
            db = db,
            adapter = adapter,
            pauseGate = { false },
            retryUnavailable = false,
            now = { 2_000L },
            cancelOnUnavailable = true,
        )

        assertEquals(SendResult.Unavailable("Notificação indisponível"), dispatcher.dispatch("ob-sec"))
        assertEquals("CANCELLED", db.dao().outboxMessage("ob-sec")?.state)
    }

    @Test(timeout = 30_000)
    fun `unreadable tray null inside adapter send unclaims outbox with zero attempt burn and delivers on trayRetry`() = runBlocking {
        val keysDir = activateDevice()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val sawUnreadableDiag = AtomicBoolean(false)
        val diagCheckedAfterBlink = AtomicBoolean(false)
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val sbn = replySbn(15, "chat-svc-null", "confirmar", now - 1_000L)
            val parsed = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey
            val outboxId = "reply:$eventKey"
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("c-svc-null", "Lucas", ""))
            val bindings = ConversationBindings(db)
            bindings.observe(chatId, "Lucas", now - 30_000L)
            assertTrue(bindings.link(chatId, "c-svc-null"))
            assertTrue(bindings.resume(chatId, 0))
            dao.insertEvent(InboundEventEntity(eventKey, now - 1_000L))
            dao.enqueue(
                OutboxEntity(
                    id = outboxId,
                    conversationId = chatId,
                    body = "Confirmado!",
                    deduplicationKey = "confirm:svc-null-1",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val blinkedOnce = AtomicBoolean(false)
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "UNCERTAIN" && attempts == 1 && blinkedOnce.compareAndSet(false, true)) {
                    null
                } else {
                    if (blinkedOnce.get() && diagCheckedAfterBlink.compareAndSet(false, true)) {
                        sawUnreadableDiag.set(
                            safetyPrefs.getString("diagnostic", null) == "Notificações do Android indisponíveis no momento.",
                        )
                    }
                    arrayOf(sbn)
                }
            }
            service.onNotificationPosted(sbn)

            waitUntil("entrega após trayRetry sem queimar attempts", timeoutMs = 20_000L) {
                dao.outboxMessage(outboxId)?.state == "SENT"
            }
            val row = requireNotNull(dao.outboxMessage(outboxId))
            assertTrue("piscada de bandeja nula precisa ter ocorrido após claimOutbox", blinkedOnce.get())
            assertTrue("active == null deve registrar diagnóstico via onUnreadable", sawUnreadableDiag.get())
            assertEquals("SENT", row.state)
            assertEquals("attempts deve permanecer 1 após unclaim da piscada + envio real", 1, row.attempts)
            assertEquals(1, shadowOf(context as android.app.Application).broadcastIntents.size)
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `unreadable tray inside extraPermitted unclaims outbox with zero attempt burn and delivers on trayRetry`() = runBlocking {
        val keysDir = activateDevice()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val sbn = replySbn(16, "chat-svc-extra", "confirmar", now - 1_000L)
            val parsed = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey
            val outboxId = "reply:$eventKey"
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("c-svc-extra", "Bia", ""))
            val bindings = ConversationBindings(db)
            bindings.observe(chatId, "Bia", now - 30_000L)
            assertTrue(bindings.link(chatId, "c-svc-extra"))
            assertTrue(bindings.resume(chatId, 0))
            dao.insertEvent(InboundEventEntity(eventKey, now - 1_000L))
            dao.enqueue(
                OutboxEntity(
                    id = outboxId,
                    conversationId = chatId,
                    body = "Confirmado!",
                    deduplicationKey = "confirm:svc-extra-1",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )
            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Deixa a 1ª leitura dentro do claim (currentNotification) passar e falha na 2ª (extraPermitted).
            val uncertainReads = AtomicInteger(0)
            val blinkedInExtra = AtomicBoolean(false)
            service.activeNotificationsProvider = {
                val (state, attempts) = outboxStateAndAttempts(outboxId)
                if (state == "UNCERTAIN" && attempts == 1 && uncertainReads.incrementAndGet() == 2) {
                    blinkedInExtra.set(true)
                    throw SecurityException("rebind em extraPermitted")
                } else {
                    arrayOf(sbn)
                }
            }
            service.onNotificationPosted(sbn)

            waitUntil("entrega após trayRetry de extraPermitted sem queimar attempts", timeoutMs = 20_000L) {
                dao.outboxMessage(outboxId)?.state == "SENT"
            }
            val row = requireNotNull(dao.outboxMessage(outboxId))
            assertTrue("piscada em extraPermitted precisa ter ocorrido", blinkedInExtra.get())
            assertEquals("SENT", row.state)
            assertEquals(1, row.attempts)
            assertEquals(1, shadowOf(context as android.app.Application).broadcastIntents.size)
        } finally {
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- #2: CancellationException antes vs depois de PendingIntent.send() ----------

    @Test(timeout = 15_000)
    fun `cancellation inside OperationalAndroidAdapter before PendingIntent send unclaims outbox in NonCancellable`() = runBlocking {
        val sbn = replySbn(20, "chat-cancel-auth", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        db.dao().enqueue(OutboxEntity("ob-cancel-auth", batch.identityHash, "Oi!", "reply:ca", state = "PENDING", attempts = 0))
        val enteredAuthorized = CompletableDeferred<Unit>()
        val cancelledRef = AtomicReference<CancellationException?>(null)
        lateinit var dispatchJob: Job
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = {
                enteredAuthorized.complete(Unit)
                CompletableDeferred<Boolean>().await()
            },
            deliver = { effect -> effect() },
            now = { 2_000L },
        )
        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                OutboxDispatcher(db, adapter, pauseGate = { false }, now = { 2_000L }).dispatch("ob-cancel-auth")
            } catch (cancelled: CancellationException) {
                cancelledRef.set(cancelled)
                throw cancelled
            }
        }
        dispatchJob.start()
        withTimeout(5_000L) { enteredAuthorized.await() }
        dispatchJob.cancel()
        dispatchJob.join()

        assertNotNull("CancellationException deve ser relançada", cancelledRef.get())
        val row = requireNotNull(db.dao().outboxMessage("ob-cancel-auth"))
        assertEquals("PENDING", row.state)
        assertEquals(0, row.attempts)
        assertTrue(shadowOf(context as android.app.Application).broadcastIntents.isEmpty())
    }

    @Test(timeout = 15_000)
    fun `cancellation during pauseGate or deferGate after claim unclaims outbox in NonCancellable`() = runBlocking {
        db.dao().enqueue(OutboxEntity("ob-cancel-pause", "chat-p", "Oi!", "reply:cp", state = "PENDING", attempts = 0))
        var pauseChecks = 0
        val enteredPause = CompletableDeferred<Unit>()
        val pauseCancelled = AtomicReference<CancellationException?>(null)
        lateinit var pauseJob: Job
        pauseJob = launch(start = CoroutineStart.LAZY) {
            try {
                OutboxDispatcher(
                    db = db,
                    adapter = FakeMessagingAdapter(),
                    pauseGate = {
                        if (++pauseChecks == 2) {
                            enteredPause.complete(Unit)
                            CompletableDeferred<Boolean>().await()
                        } else {
                            false
                        }
                    },
                    now = { 2_000L },
                ).dispatch("ob-cancel-pause")
            } catch (cancelled: CancellationException) {
                pauseCancelled.set(cancelled)
                throw cancelled
            }
        }
        pauseJob.start()
        withTimeout(5_000L) { enteredPause.await() }
        pauseJob.cancel()
        pauseJob.join()

        assertNotNull(pauseCancelled.get())
        assertEquals("PENDING", db.dao().outboxMessage("ob-cancel-pause")?.state)
        assertEquals(0, db.dao().outboxMessage("ob-cancel-pause")?.attempts)

        db.dao().enqueue(OutboxEntity("ob-cancel-defer", "chat-d", "Oi!", "reply:cd", state = "PENDING", attempts = 0))
        var deferChecks = 0
        val enteredDefer = CompletableDeferred<Unit>()
        val deferCancelled = AtomicReference<CancellationException?>(null)
        lateinit var deferJob: Job
        deferJob = launch(start = CoroutineStart.LAZY) {
            try {
                OutboxDispatcher(
                    db = db,
                    adapter = FakeMessagingAdapter(),
                    pauseGate = { false },
                    deferGate = {
                        if (++deferChecks == 2) {
                            enteredDefer.complete(Unit)
                            CompletableDeferred<Boolean>().await()
                        } else {
                            false
                        }
                    },
                    now = { 2_000L },
                ).dispatch("ob-cancel-defer")
            } catch (cancelled: CancellationException) {
                deferCancelled.set(cancelled)
                throw cancelled
            }
        }
        deferJob.start()
        withTimeout(5_000L) { enteredDefer.await() }
        deferJob.cancel()
        deferJob.join()

        assertNotNull(deferCancelled.get())
        assertEquals("PENDING", db.dao().outboxMessage("ob-cancel-defer")?.state)
        assertEquals(0, db.dao().outboxMessage("ob-cancel-defer")?.attempts)
    }

    @Test(timeout = 15_000)
    fun `cancellation after PendingIntent send started keeps outbox UNCERTAIN fail-closed`() = runBlocking {
        val sbn = replySbn(21, "chat-cancel-after-send", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        db.dao().enqueue(OutboxEntity("ob-cancel-started", batch.identityHash, "Oi!", "reply:cs", state = "PENDING", attempts = 0))
        val sendDispatched = CompletableDeferred<Unit>()
        val cancelledRef = AtomicReference<CancellationException?>(null)
        lateinit var dispatchJob: Job
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = { true },
            deliver = { effect ->
                // effect() marca sendStarted = true e executa PendingIntent.send(); cancela antes de devolver SendResult.
                effect()
                sendDispatched.complete(Unit)
                CompletableDeferred<SendResult>().await()
            },
            now = { 2_000L },
        )
        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                OutboxDispatcher(db, adapter, pauseGate = { false }, now = { 2_000L }).dispatch("ob-cancel-started")
            } catch (cancelled: CancellationException) {
                cancelledRef.set(cancelled)
                throw cancelled
            }
        }
        dispatchJob.start()
        withTimeout(5_000L) { sendDispatched.await() }
        dispatchJob.cancel()
        dispatchJob.join()

        assertNotNull(cancelledRef.get())
        assertEquals(1, shadowOf(context as android.app.Application).broadcastIntents.size)
        val row = requireNotNull(db.dao().outboxMessage("ob-cancel-started"))
        assertEquals("após PendingIntent.send() iniciar sem retorno confirmado deve manter UNCERTAIN", "UNCERTAIN", row.state)
        assertEquals(1, row.attempts)
    }

    @Test(timeout = 15_000)
    fun `cancellation inside unknown adapter without tracksSendStart keeps outbox UNCERTAIN fail-closed`() = runBlocking {
        db.dao().enqueue(OutboxEntity("ob-cancel-unknown", "chat-u", "Oi!", "reply:cu", state = "PENDING", attempts = 0))
        val enteredAdapter = CompletableDeferred<Unit>()
        val cancelledRef = AtomicReference<CancellationException?>(null)
        lateinit var dispatchJob: Job
        val unknownAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                enteredAdapter.complete(Unit)
                CompletableDeferred<SendResult>().await()
                return SendResult.Sent
            }
        }
        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                OutboxDispatcher(db, unknownAdapter, pauseGate = { false }, now = { 2_000L }).dispatch("ob-cancel-unknown")
            } catch (cancelled: CancellationException) {
                cancelledRef.set(cancelled)
                throw cancelled
            }
        }
        dispatchJob.start()
        withTimeout(5_000L) { enteredAdapter.await() }
        dispatchJob.cancel()
        dispatchJob.join()

        assertNotNull(cancelledRef.get())
        val row = requireNotNull(db.dao().outboxMessage("ob-cancel-unknown"))
        assertEquals("adaptador sem tracksSendStart deve falhar fechado em UNCERTAIN", "UNCERTAIN", row.state)
        assertEquals(1, row.attempts)
    }

    @Test(timeout = 15_000)
    fun `cancellation after body overwritten in combined send before PendingIntent restores notice body and unclaims group`() = runBlocking {
        val sbn = replySbn(22, "chat-cancel-group", "oi", 1_000L)
        val batch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        seedHumanChat(batch.identityHash, "c-cancel-group")
        val noticeBody = "Já avisei a equipe."
        db.dao().enqueue(
            OutboxEntity(
                id = "reply:cancel-n",
                conversationId = batch.identityHash,
                body = noticeBody,
                deduplicationKey = HumanWaiting.handoffKey(batch.identityHash, 1_000L, "ev-cn"),
                state = "PENDING",
                attempts = 0,
            ),
        )
        db.dao().enqueue(
            OutboxEntity(
                id = "reply:cancel-c",
                conversationId = batch.identityHash,
                body = "Horário confirmado!",
                deduplicationKey = "confirm:cancel-1",
                state = "PENDING",
                attempts = 0,
            ),
        )
        var authChecks = 0
        val secondAuthEntered = CompletableDeferred<Unit>()
        val cancelledRef = AtomicReference<CancellationException?>(null)
        lateinit var dispatchJob: Job
        val adapter = OperationalAndroidAdapter(
            context = context,
            expected = batch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = {
                if (++authChecks == 2) {
                    secondAuthEntered.complete(Unit)
                    CompletableDeferred<Boolean>().await()
                } else {
                    true
                }
            },
            deliver = { effect -> effect() },
            now = { 2_000L },
        )
        dispatchJob = launch(start = CoroutineStart.LAZY) {
            try {
                OutboxDispatcher(db, adapter, pauseGate = { false }, now = { 2_000L })
                    .dispatch("reply:cancel-n", listOf("reply:cancel-c"))
            } catch (cancelled: CancellationException) {
                cancelledRef.set(cancelled)
                throw cancelled
            }
        }
        dispatchJob.start()
        withTimeout(5_000L) { secondAuthEntered.await() }
        dispatchJob.cancel()
        dispatchJob.join()

        assertNotNull(cancelledRef.get())
        val notice = requireNotNull(db.dao().outboxMessage("reply:cancel-n"))
        val partner = requireNotNull(db.dao().outboxMessage("reply:cancel-c"))
        assertEquals("PENDING", notice.state)
        assertEquals(0, notice.attempts)
        assertEquals(noticeBody, notice.body)
        assertEquals("PENDING", partner.state)
        assertEquals(0, partner.attempts)
        assertTrue(shadowOf(context as android.app.Application).broadcastIntents.isEmpty())
    }

    // ---------- f8c3d5c3: CancellationException no finally nunca esconde falha fatal do Room ----------

    @Test(timeout = 30_000)
    fun `processOperationalAttempt preserves fatal Room failure and pauses robot when scope cancels during alert delivery`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        val signalCancelFired = AtomicBoolean(false)
        try {
            val now = System.currentTimeMillis()
            val sbn = replySbn(25, "chat-fatal-finally", "oi", now - 1_000L)
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Grava sinal pendente e cancela scope de forma síncrona dentro do finally -> deliverPendingAlertSuspend(),
            // sem corrida com deliverPendingAlert() em onNotificationPosted. Remove messaging_bindings para disparar
            // falha fatal no Room mantendo o banco aberto para resolveStoreTimeZone(db) durante o alerta.
            service.beforeTakeAlertSignalForTest = {
                if (signalCancelFired.compareAndSet(false, true)) {
                    assertTrue(safetyPrefs.edit().putString("op_alert_signal", "hourly:${now + 3_600_000L}").commit())
                    val scopeField = WhatsAppNotificationService::class.java.getDeclaredField("scope").apply { isAccessible = true }
                    val serviceScope = scopeField.get(service) as CoroutineScope
                    serviceScope.cancel("onDestroy concorrente durante entrega do alerta")
                }
            }
            db.openHelper.writableDatabase.execSQL("DROP TABLE messaging_bindings")

            service.activeNotificationsProvider = { arrayOf(sbn) }
            service.onNotificationPosted(sbn)

            waitUntil("onFatalError pausar o robô após falha do Room") {
                service.operationalDispatcherFatalHandled && settings.paused
            }
            assertTrue("o cancelamento concorrente durante takeAlertSignal deve ter disparado", signalCancelFired.get())
            assertFalse("o sinal pendente deve ter sido consumido no finally", safetyPrefs.contains("op_alert_signal"))
            assertTrue(service.operationalDispatcherFatalHandled)
            assertTrue(settings.paused)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    // ---------- #3: OperationalEventAge e OperationalAndroidAdapter overflow / inválidos ----------

    @Test
    fun `answerable observableOwn and blindWindowActive fail closed on invalid timestamps negative extraMs and Long overflow`() {
        val t0 = 1_700_000_000_000L
        // timestamp <= 0, now < timestamp, extraMs < 0 falham fechado.
        for (invalid in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertFalse(OperationalEventAge.answerable(invalid, null, t0))
            assertFalse(OperationalEventAge.answerable(invalid, t0, t0))
            assertFalse(OperationalEventAge.observableOwn(invalid, t0))
        }
        assertFalse(OperationalEventAge.answerable(t0, null, t0 - 1L))
        assertFalse(OperationalEventAge.observableOwn(t0, t0 - 1L))
        assertFalse(OperationalEventAge.answerable(t0, t0, t0, extraMs = -1L))
        assertFalse(OperationalEventAge.blindWindowActive(t0 - 10_000L, t0 - 1_000L, t0, extraMs = -1L))

        // Overflow em receivedAt - timestamp (receivedAt negativo extremo) não pode gerar falso positivo/negativo.
        assertTrue(OperationalEventAge.answerable(t0, Long.MIN_VALUE, t0 + 1_000L))
        assertTrue(OperationalEventAge.answerable(t0, t0 + OperationalEventAge.ARRIVAL_LIMIT_MS, t0 + OperationalEventAge.ANSWER_LIMIT_MS))
        assertFalse(OperationalEventAge.answerable(t0, t0 + OperationalEventAge.ARRIVAL_LIMIT_MS + 1L, t0 + OperationalEventAge.ANSWER_LIMIT_MS))

        // Overflow em limit + extraMs / BLIND_ANSWER_LIMIT_MS + extraMs.
        assertTrue(OperationalEventAge.answerable(t0, t0, t0 + OperationalEventAge.ANSWER_LIMIT_MS + 10_000L, extraMs = Long.MAX_VALUE))
        assertTrue(OperationalEventAge.blindWindowActive(t0 - 10_000L, t0 - 1_000L, t0, extraMs = Long.MAX_VALUE))

        // observableOwn limites exatos.
        assertTrue(OperationalEventAge.observableOwn(t0, t0 + OperationalEventAge.OWN_OBSERVABLE_MS))
        assertFalse(OperationalEventAge.observableOwn(t0, t0 + OperationalEventAge.OWN_OBSERVABLE_MS + 1L))
    }

    @Test
    fun `adapter refuses non-positive instant and non-positive or future event timestamps including own events`() = runBlocking {
        val sbn = replySbn(30, "chat-age-adapter", "oi", 1_000L)
        val baseBatch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val clientEvent = baseBatch.events.single()

        for (badNow in listOf(0L, -10L)) {
            val adapter = OperationalAndroidAdapter(context, baseBatch, sbn.key, { sbn }, { 7L }, { true }, { it() }, now = { badNow })
            assertEquals(SendResult.Unavailable("Evento fora do prazo"), adapter.send(baseBatch.identityHash, "Oi"))
        }

        val badBatches = listOf(
            baseBatch.copy(events = listOf(clientEvent, OperationalEvent("ev-own-zero", "ok", 0L, own = true))),
            baseBatch.copy(events = listOf(clientEvent, OperationalEvent("ev-own-neg", "ok", -5L, own = true))),
            baseBatch.copy(events = listOf(clientEvent, OperationalEvent("ev-own-future", "ok", 2_001L, own = true))),
            baseBatch.copy(events = listOf(OperationalEvent("ev-cli-zero", "oi", 0L, own = false))),
            baseBatch.copy(events = listOf(OperationalEvent("ev-cli-future", "oi", 2_001L, own = false), clientEvent)),
        )
        for (bad in badBatches) {
            val adapter = OperationalAndroidAdapter(context, bad, sbn.key, { sbn }, { 7L }, { true }, { it() }, now = { 2_000L })
            assertEquals(SendResult.Unavailable("Evento fora do prazo"), adapter.send(bad.identityHash, "Oi"))
        }
        assertTrue(shadowOf(context as android.app.Application).broadcastIntents.isEmpty())
    }

    // ---------- #4: rejeitar @g.us, @broadcast e @newsletter ----------

    @Test
    fun `parser rejects group broadcast and newsletter JIDs case-insensitively even when isGroupConversation is false`() {
        val forbiddenShortcuts = listOf(
            "120363012345678901@g.us",
            "120363012345678901@G.US",
            "status@broadcast",
            "STATUS@BROADCAST",
            "120363000000000000@newsletter",
            "120363000000000000@NewsLetter",
            "120363012345678901@g\u200B.us",
        )
        for ((idx, sc) in forbiddenShortcuts.withIndex()) {
            val sbn = replySbn(40 + idx, sc, "oi", 1_000L, group = false)
            assertNull("shortcut '$sc' deve ser recusado", OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        }

        val forbiddenPeople = listOf(
            person("Grupo", key = "120363@g.us"),
            person("Lista", uri = "wa:status@broadcast"),
            person("Canal", uri = "tel:123@NEWSLETTER"),
            person("AnonimoMascarado", key = "123@news\u00ADletter"),
        )
        for ((idx, peer) in forbiddenPeople.withIndex()) {
            val sbn = replySbn(60 + idx, "chat-normal-$idx", "oi", 1_000L, sender = peer, group = false)
            assertNull("sender '${peer.key}/${peer.uri}' deve ser recusado", OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        }

        val forbiddenSelf = replySbn(70, "chat-normal-self", "oi", 1_000L, self = person("Loja", key = "120363@g.us"), group = false)
        assertNull(OperationalNotificationParser.parse(forbiddenSelf.packageName, 7L, forbiddenSelf.notification))

        // Controle positivo: JIDs pessoais (@lid, @s.whatsapp.net e tel:) continuam aceitos.
        val validLid = replySbn(71, "90873639526453@lid", "oi", 1_000L)
        val validPersonal = replySbn(72, "5511999999999@s.whatsapp.net", "oi", 1_000L, sender = person("Ana", uri = "tel:+5511999999999"))
        assertNotNull(OperationalNotificationParser.parse(validLid.packageName, 7L, validLid.notification))
        assertNotNull(OperationalNotificationParser.parse(validPersonal.packageName, 7L, validPersonal.notification))
    }

    // ---------- #5: sanitização e avatarInitial fora do BMP ----------

    @Test
    fun `conversas sanitization strips SHY ALM WJ control chars and unicode spaces without leaking wa prefix`() {
        val invisibleOnly = "\u00AD\u061C\u2060\u0000\u0007\u001F\u007F\u009F\u00A0\u2007\u202F"
        val badClient = ClientEntity("c1", invisibleOnly, "", nameConfirmed = true)
        val badBinding = MessagingBindingEntity("wa:1", invisibleOnly, "c1", paused = false, lastSeenAt = 100L)
        assertEquals("Contato", safeConversationName(badBinding, badClient))
        assertEquals("Contato", safeContactName(badBinding, badClient))
        assertEquals("atual", safeClientName(badClient))

        val maskedIds = listOf(
            "\u00A0wa:123456",
            "\u2007wa:123456",
            "\u202Fwa:123456",
            "\u00ADwa:123456",
            "\u061Cwa:123456",
            "\u2060wa:123456",
            "\u0000wa:123456",
            "w\u2060a:123456",
            "w\u00ADa:123456",
        )
        for (masked in maskedIds) {
            val client = ClientEntity("c2", masked, "", nameConfirmed = true)
            val binding = MessagingBindingEntity("wa:2", masked, "c2", paused = false, lastSeenAt = 100L)
            assertEquals("Contato", safeConversationName(binding, client))
            assertEquals("Contato", safeContactName(binding, client))
            assertEquals("atual", safeClientName(client))
        }

        val zwjName = "Ana \uD83D\uDC69\u200D\uD83D\uDCBB"
        assertEquals(zwjName, safeClientName(ClientEntity("c3", "\u00AD\u061C\u2060\u00A0$zwjName\u0007\u202F", "", nameConfirmed = true)))
    }

    @Test
    fun `avatarInitial handles supplementary plane letters via code points`() {
        assertEquals("\uD835\uDC00", avatarInitial("\uD835\uDC00na")) // 𝐀na
        assertEquals("\uD835\uDC00", avatarInitial("  \u00AD\u061C\u2060\u00A0\uD835\uDC00na"))
        assertEquals("\uD835\uDC00", avatarInitial("\uD835\uDC00"))
        assertEquals("\uD801\uDC00", avatarInitial("\uD801\uDC28na")) // Deseret small i -> uppercase 𐐀
        assertEquals("É", avatarInitial("e\u0301rico"))
        assertEquals("?", avatarInitial("✂️🔥"))
    }

    // ---------- #6: NomeWhatsApp + hasVisibleBody ----------

    @Test
    fun `NomeWhatsApp and hasVisibleBody handle SHY ALM WJ control chars and unicode phone dashes`() {
        assertEquals("Ana Souza", contactDisplayName("\u00ADAna\u061C \u2060Souza\u00AD"))
        assertEquals("ana souza", contactNameKey("\u00ADAna\u061C \u2060Souza\u00AD"))
        assertTrue(contactDisplayName("Ana \uD83D\uDC69\u200D\uD83D\uDCBB").contains('\u200D'))
        assertFalse(isMatchableLabel("\u00AD\u061C\u2060"))
        assertFalse(isMatchableLabel("\u061C~Ana"))
        assertFalse(isMatchableLabel("\u2060Conversa"))

        for (dash in listOf('\u2012', '\u2013', '\u2212')) {
            val maskedPhone = "+55 34 99877${dash}1203"
            assertTrue("traço U+${dash.code.toString(16)} deve contar como telefone", pareceRotuloDeTelefone(maskedPhone))
            assertFalse(isMatchableLabel(maskedPhone))
        }

        val invisibleOrControlOnly = listOf(
            "\u00AD",
            "\u061C",
            "\u2060",
            "\u0000",
            "\u0007",
            "\u001F",
            "\u007F",
            "\u009F",
            "\u00AD\u061C\u2060\u0000\u00A0\u202F",
        )
        for ((idx, body) in invisibleOrControlOnly.withIndex()) {
            val peerSbn = replySbn(80 + idx, "chat-vis-$idx", body, 1_000L)
            assertNull("corpo invisível/controle '$body' deve ser ignorado", OperationalNotificationParser.parse(peerSbn.packageName, 7L, peerSbn.notification))
            val ownOnly = replySbn(100 + idx, "chat-vis-own-$idx", body, 1_000L, sender = person("Loja", "self"))
            assertNull("fala própria só de invisíveis/controle deve falhar fechado", OperationalNotificationParser.parse(ownOnly.packageName, 7L, ownOnly.notification))
        }

        val kept = requireNotNull(
            OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                replySbn(120, "chat-vis-ok", "\u00ADOi\u2060", 1_000L).notification,
            ),
        )
        assertEquals("\u00ADOi\u2060", kept.events.single().body)
        assertNull(
            "ZWJ isolado não conta como conteúdo visível",
            OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                replySbn(121, "chat-vis-zwj", "\u200D", 1_000L).notification,
            ),
        )
        val zwjEmoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val zwjKept = requireNotNull(
            OperationalNotificationParser.parse(
                "com.whatsapp.w4b",
                7L,
                replySbn(122, "chat-vis-zwj-emoji", zwjEmoji, 1_000L).notification,
            ),
        )
        assertEquals(zwjEmoji, zwjKept.events.single().body)
    }
}
