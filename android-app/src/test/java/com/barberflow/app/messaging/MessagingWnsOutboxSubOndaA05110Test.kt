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
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.CopiaLimpezaPendente
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class MessagingWnsOutboxSubOndaA05110Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        ActivationRuntime.resetForTest()
        MessagingSettings(context).setListenerConnected(false)
        FileDispatcherCacheStore.clear(context)
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        db.close()
    }

    private data class RecordedWrite(
        val snapshot: DispatcherCacheSnapshot,
        val capturedEpoch: Long,
        val accepted: Boolean,
        val threadName: String,
    )

    private class SharedHandoffCacheStore : DispatcherCacheStore {
        private val epoch = AtomicLong(0L)
        private val lock = Any()
        @Volatile private var latest: DispatcherCacheSnapshot = DispatcherCacheSnapshot.EMPTY
        val writes = CopyOnWriteArrayList<RecordedWrite>()
        val readCount = AtomicInteger(0)
        val blockNextWrite = AtomicBoolean(false)
        @Volatile var writeStarted = CountDownLatch(1)
        @Volatile var writeRelease = CountDownLatch(1)
        var onRead: (() -> Unit)? = null

        override fun read(): DispatcherCacheSnapshot {
            readCount.incrementAndGet()
            onRead?.invoke()
            return synchronized(lock) { latest }
        }

        override fun write(snapshot: DispatcherCacheSnapshot, capturedEpoch: Long): Boolean {
            if (blockNextWrite.compareAndSet(true, false)) {
                writeStarted.countDown()
                writeRelease.await(5L, TimeUnit.SECONDS)
            }
            val accepted = synchronized(lock) {
                if (epoch.get() != capturedEpoch) {
                    false
                } else {
                    latest = snapshot
                    true
                }
            }
            writes.add(
                RecordedWrite(
                    snapshot = snapshot,
                    capturedEpoch = capturedEpoch,
                    accepted = accepted,
                    threadName = Thread.currentThread().name,
                ),
            )
            return accepted
        }

        override fun clear() {
            synchronized(lock) {
                epoch.incrementAndGet()
                latest = DispatcherCacheSnapshot.EMPTY
            }
        }

        override fun currentClearEpoch(): Long = epoch.get()
    }

    private fun activateDevice(): File {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "subonda-a-keys-${System.nanoTime()}").apply { mkdirs() }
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

    private fun operationalBatch(
        chatId: String,
        eventId: String,
        body: String = "oi",
        own: Boolean = false,
        at: Long = System.currentTimeMillis() - 1_000L,
    ) = OperationalBatch(
        identityHash = chatId,
        identitySource = OperationalIdentitySource.SHORTCUT,
        displayLabel = "Cliente",
        events = listOf(OperationalEvent(eventId, body, at, own = own)),
    )

    private fun ownerSbn(
        at: Long,
        shortcut: String,
        clientBody: String,
        ownerBody: String,
        id: Int,
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer-$shortcut").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(clientBody, at - 1_000L, peer))
            .addMessage(Notification.MessagingStyle.Message(ownerBody, at, self))
        val notification = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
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

    private fun replySbn(
        id: Int,
        shortcut: String,
        body: String,
        at: Long,
        intentAction: String,
        requestCode: Int,
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer-$shortcut").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, peer))
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(intentAction),
            PendingIntent.FLAG_UPDATE_CURRENT,
        ).also { pending ->
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        }
        val action = Notification.Action.Builder(null, "Responder", pi)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").setAllowFreeFormInput(true).build())
            .build()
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
        assertTrue(bindings.resume(chatId, 0L))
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

    private fun outboxStateSync(outboxId: String): String =
        db.openHelper.readableDatabase
            .query("SELECT state FROM outbox WHERE id = ?", arrayOf<Any>(outboxId))
            .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else "" }

    private suspend fun waitUntil(what: String, timeoutMs: Long = 10_000L, check: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
            delay(20L)
        }
    }

    // ---------- 1) Handoff A -> B + clearEpoch ----------

    @Test(timeout = 20_000)
    fun `cache handoff waits for closing instance A flush before instance B reads without blocking main thread`() = runBlocking {
        MessagingSettings(context).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val store = SharedHandoffCacheStore().apply {
            blockNextWrite.set(true)
        }
        val controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java)
        val serviceA = controllerA.get()
        serviceA.databaseProvider = { db }
        serviceA.cacheStoreProvider = { store }
        serviceA.profileSerialProvider = { 7L }
        serviceA.activeNotificationsProvider = { emptyArray() }
        controllerA.create()

        val now = System.currentTimeMillis()
        val sbnA = ownerSbn(now - 2_000L, "chat-handoff-a", "oi a", "resp a", id = 101)
        val sbnB = ownerSbn(now - 1_000L, "chat-handoff-b", "oi b", "resp b", id = 102)
        val chatA = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnA.notification)).identityHash
        val chatB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnB.notification)).identityHash
        val persistJobA = checkNotNull(serviceA.currentPersistJobForTest())

        serviceA.onNotificationPosted(sbnA)
        assertTrue("escrita de A devia iniciar em IO", store.writeStarted.await(5L, TimeUnit.SECONDS))

        // onDestroy() de A não pode bloquear a Main thread.
        controllerA.destroy()
        assertFalse("onDestroy de A não deve aguardar flush em IO", persistJobA.isCompleted)

        val readsBeforeB = store.readCount.get()
        val readBeforeFlushFinished = AtomicBoolean(false)
        store.onRead = {
            if (!persistJobA.isCompleted) readBeforeFlushFinished.set(true)
        }

        // onCreate() de B também não pode bloquear esperando A.
        val controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java)
        val serviceB = controllerB.get()
        serviceB.databaseProvider = { db }
        serviceB.cacheStoreProvider = { store }
        serviceB.profileSerialProvider = { 7L }
        serviceB.activeNotificationsProvider = { emptyArray() }
        controllerB.create()

        val pool = Executors.newSingleThreadExecutor()
        try {
            val postedB = pool.submit {
                serviceB.onNotificationPosted(sbnB)
            }
            // Enquanto A ainda está travado em write(), B não pode ler arquivo velho.
            Thread.sleep(150L)
            assertEquals("B não pode ler antes do flush de A terminar", readsBeforeB, store.readCount.get())

            store.writeRelease.countDown()
            withTimeout(5_000L) { persistJobA.join() }
            postedB.get(5L, TimeUnit.SECONDS)

            val persistJobB = checkNotNull(serviceB.currentPersistJobForTest())
            waitUntil("B persiste snapshot mesclado com A e B") {
                store.writes.size >= 2 && store.writes.last().snapshot.ownConversations.any { it.id == chatB }
            }
            controllerB.destroy()
            withTimeout(5_000L) { persistJobB.join() }

            assertFalse("B nunca devia ler enquanto persistJobA ainda não havia concluído", readBeforeFlushFinished.get())
            assertTrue(store.writes.all { it.accepted })
            val finalOwnIds = store.writes.last().snapshot.ownConversations.map { it.id }.toSet()
            assertTrue("snapshot final de B deve preservar chatA", chatA in finalOwnIds)
            assertTrue("snapshot final de B deve conter chatB", chatB in finalOwnIds)
        } finally {
            store.writeRelease.countDown()
            pool.shutdownNow()
        }
    }

    @Test(timeout = 20_000)
    fun `closing instance A never overwrites state after clear or resetState and direct clear blocks stale reuse`() = runBlocking {
        val baseTime = 1_700_000_000_000L
        val store = SharedHandoffCacheStore().apply {
            blockNextWrite.set(true)
        }
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherA = OperationalEventDispatcher(
            scope = scopeA,
            now = { baseTime },
            cacheStore = store,
            processAttempt = { null },
        )
        assertTrue(dispatcherA.enqueue(operationalBatch("wa:" + "1".repeat(64), "ev-a-old", "fala antiga", own = true, at = baseTime - 500L), "k-a"))
        assertTrue(store.writeStarted.await(5L, TimeUnit.SECONDS))
        dispatcherA.close()
        scopeA.cancel()

        // B nasce com o mesmo store, faz resetState() (clear -> epoch 1) e enfileira ev-b-fresh (epoch 1).
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherB = OperationalEventDispatcher(
            scope = scopeB,
            now = { baseTime },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            dispatcherB.resetState()
            assertEquals(1L, store.currentClearEpoch())
            assertTrue(dispatcherB.enqueue(operationalBatch("wa:" + "2".repeat(64), "ev-b-fresh", "fala nova", own = true, at = baseTime - 400L), "k-b"))
            store.writeRelease.countDown()
        } finally {
            dispatcherB.stopAndJoin()
            scopeB.cancel()
        }

        assertTrue("esperado ao menos 2 escritas (A rejeitada + B aceita), recebeu ${store.writes.size}", store.writes.size >= 2)
        assertTrue("nenhuma escrita no epoch 0 pode ser aceita após resetState de B", store.writes.none { it.capturedEpoch == 0L && it.accepted })
        assertTrue("escrita atrasada de A no epoch 0 deve ser rejeitada", store.writes.any { it.capturedEpoch == 0L && !it.accepted })
        val lastWrite = store.writes.last()
        assertEquals(1L, lastWrite.capturedEpoch)
        assertTrue("escrita de B no epoch 1 deve ser aceita", lastWrite.accepted)
        val persistedIds = lastWrite.snapshot.ownConversations.flatMap { it.events }.map { it.eventKey }.toSet()
        assertEquals("snapshot final no epoch 1 deve conter apenas ev-b-fresh", setOf("ev-b-fresh"), persistedIds)

        // clear() direto no mesmo dispatcher sem resetState(): enqueue posterior não promove snapshot pré-clear ao epoch novo.
        val storeDirect = SharedHandoffCacheStore()
        val scopeDirect = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherDirect = OperationalEventDispatcher(
            scope = scopeDirect,
            now = { baseTime },
            cacheStore = storeDirect,
            processAttempt = { null },
        )
        try {
            assertTrue(dispatcherDirect.enqueue(operationalBatch("wa:" + "3".repeat(64), "ev-pre-clear", "antes", own = true, at = baseTime - 300L), "k-d1"))
            waitUntil("primeira escrita gravada") { storeDirect.writes.size == 1 }
            storeDirect.clear()
            assertTrue(dispatcherDirect.enqueue(operationalBatch("wa:" + "4".repeat(64), "ev-post-direct-clear", "depois", own = true, at = baseTime - 200L), "k-d2"))
            waitUntil("segunda escrita rejeitada pelo epoch antigo") { storeDirect.writes.size == 2 }
            assertEquals(0L, storeDirect.writes[1].capturedEpoch)
            assertFalse("enqueue sem resetState não pode promover dados pré-clear para epoch 1", storeDirect.writes[1].accepted)

            // Após resetState(), o epoch novo (2: clear direto -> 1, resetState -> 2) passa a valer e memória antiga é limpa.
            dispatcherDirect.resetState()
            assertTrue(dispatcherDirect.enqueue(operationalBatch("wa:" + "5".repeat(64), "ev-after-reset", "limpo", own = true, at = baseTime - 100L), "k-d3"))
            waitUntil("terceira escrita aceita após resetState") { storeDirect.writes.size == 3 }
            assertEquals(2L, storeDirect.writes[2].capturedEpoch)
            assertTrue(storeDirect.writes[2].accepted)
            val afterResetEvents = storeDirect.writes[2].snapshot.ownConversations.flatMap { it.events }.map { it.eventKey }.toSet()
            assertFalse("ev-pre-clear" in afterResetEvents)
            assertTrue("ev-after-reset" in afterResetEvents)
        } finally {
            dispatcherDirect.stopAndJoin()
            scopeDirect.cancel()
        }
    }

    @Test(timeout = 15_000)
    fun `interrupted callers waiting on closing flush exit cleanly without spinning or reading stale cache`() = runBlocking {
        val baseTime = 1_700_000_000_000L
        val store = SharedHandoffCacheStore().apply {
            blockNextWrite.set(true)
        }
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherA = OperationalEventDispatcher(
            scope = scopeA,
            now = { baseTime },
            cacheStore = store,
            processAttempt = { null },
        )
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherB = OperationalEventDispatcher(
            scope = scopeB,
            now = { baseTime },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            assertTrue(dispatcherA.enqueue(operationalBatch("wa:" + "a".repeat(64), "ev-a-hold", "fala a", own = true, at = baseTime - 500L), "k-a"))
            assertTrue(store.writeStarted.await(5L, TimeUnit.SECONDS))
            dispatcherA.close()

            val readsBefore = store.readCount.get()

            fun assertExitsWhenInterrupted(name: String, block: () -> Unit) {
                val entered = CountDownLatch(1)
                val interruptedAfter = AtomicBoolean(false)
                val failure = AtomicReference<Throwable?>()
                val worker = Thread(
                    {
                        try {
                            entered.countDown()
                            block()
                            interruptedAfter.set(Thread.currentThread().isInterrupted)
                        } catch (t: Throwable) {
                            failure.set(t)
                        }
                    },
                    name,
                ).apply {
                    isDaemon = true
                    start()
                }
                assertTrue("$name devia iniciar", entered.await(2L, TimeUnit.SECONDS))
                val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1L)
                while (worker.state != Thread.State.WAITING && worker.isAlive && System.nanoTime() < waitDeadline) {
                    Thread.yield()
                }
                worker.interrupt()
                worker.join(2_000L)
                assertFalse("$name não deve entrar em busy-spin após interrupção", worker.isAlive)
                failure.get()?.let { throw it }
                assertTrue("$name deve preservar flag de interrupção", interruptedAfter.get())
            }

            var enqueuedResult = true
            assertExitsWhenInterrupted("enqueue-interrupted") {
                enqueuedResult = dispatcherB.enqueue(
                    operationalBatch("wa:" + "b".repeat(64), "ev-b-int", "fala b", own = true, at = baseTime - 400L),
                    "k-b",
                )
            }
            assertFalse("enqueue interrompido deve retornar false", enqueuedResult)
            assertEquals(0, dispatcherB.pendingConversations)

            var restoredResult: List<QueuedOperationalWork> = listOf(
                QueuedOperationalWork(operationalBatch("wa:" + "c".repeat(64), "ev-sentinel", "s", own = true, at = baseTime), "k-s"),
            )
            assertExitsWhenInterrupted("takeRestoredOwnToFlush-interrupted") {
                restoredResult = dispatcherB.takeRestoredOwnToFlush(emptySet())
            }
            assertTrue("takeRestoredOwnToFlush interrompido deve retornar vazio", restoredResult.isEmpty())

            var receiptsResult = -1
            assertExitsWhenInterrupted("trackedReceipts-interrupted") {
                receiptsResult = dispatcherB.trackedReceipts
            }
            assertEquals("trackedReceipts interrompido não deve carregar cache velho", 0, receiptsResult)
            assertEquals("nenhum chamador interrompido deve ler o store antes do flush de A", readsBefore, store.readCount.get())
        } finally {
            store.writeRelease.countDown()
            dispatcherB.stopAndJoin()
            dispatcherA.stopAndJoin()
            scopeB.cancel()
            scopeA.cancel()
        }
    }

    @Test(timeout = 10_000)
    fun `FileDispatcherCacheStore normalizes handoffKey for equivalent paths`() {
        val dir = File(context.noBackupFilesDir, "handoff-norm-${System.nanoTime()}").apply { mkdirs() }
        try {
            val direct = FileDispatcherCacheStore(File(dir, FileDispatcherCacheStore.FILE_NAME))
            val nested = FileDispatcherCacheStore(File(dir, "sub/../${FileDispatcherCacheStore.FILE_NAME}"))
            assertEquals(direct.handoffKey(), nested.handoffKey())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---------- 2) Assinaturas compatíveis: deliverOperationalReply + isRedeliverableOperationalOutcome ----------

    @Test(timeout = 15_000)
    fun `deliverOperationalReply invokes onListenerDisconnected without breaking trailing lambda or calling effect`() = runBlocking {
        val chat = "wa:" + "6".repeat(64)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("c-6", "Ana", ""))
        val bindings = ConversationBindings(db)
        bindings.observe(chat, "Ana", 1_000L)
        assertTrue(bindings.link(chat, "c-6"))
        assertTrue(bindings.resume(chat, 0L))
        val expected = requireNotNull(bindings.get(chat))

        val settings = MessagingSettings(context, now = { 2_000L }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(false)
        }

        // 1) Chamada posicional legada com trailing lambda continua compilando e funcionando.
        var trailingRan = false
        val legacyRes = deliverOperationalReply(bindings, settings, expected, chat, { 2_000L }, { true }) {
            trailingRan = true
            SendResult.Sent
        }
        assertFalse(trailingRan)
        assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), legacyRes)

        // 2) Quando habilitado, não pausado e listener desconectado: dispara callback sem chamar extraPermitted nem effect.
        val discCalls = AtomicInteger(0)
        val extraCalls = AtomicInteger(0)
        var effectRan = false
        val res = deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = chat,
            now = { 2_000L },
            extraPermitted = {
                extraCalls.incrementAndGet()
                true
            },
            onListenerDisconnected = { discCalls.incrementAndGet() },
        ) {
            effectRan = true
            SendResult.Sent
        }
        assertFalse(effectRan)
        assertEquals(0, extraCalls.get())
        assertEquals(1, discCalls.get())
        assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), res)

        // 3) Quando pausado ou desligado, não dispara onListenerDisconnected.
        discCalls.set(0)
        settings.paused = true
        deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = chat,
            now = { 2_000L },
            extraPermitted = { true },
            onListenerDisconnected = { discCalls.incrementAndGet() },
        ) { SendResult.Sent }
        assertEquals(0, discCalls.get())

        settings.paused = false
        settings.operationalEnabled = false
        deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = chat,
            now = { 2_000L },
            extraPermitted = { true },
            onListenerDisconnected = { discCalls.incrementAndGet() },
        ) { SendResult.Sent }
        assertEquals(0, discCalls.get())

        // 4) Queda entre baseOk e claimOperationalReplyOutcomeIfActive também dispara onListenerDisconnected.
        discCalls.set(0)
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        deliverOperationalReply(
            bindings = bindings,
            settings = settings,
            expected = expected,
            conversationId = chat,
            now = { 2_000L },
            extraPermitted = {
                settings.setListenerConnected(false, persistLastKnown = false)
                true
            },
            onListenerDisconnected = { discCalls.incrementAndGet() },
        ) {
            effectRan = true
            SendResult.Sent
        }
        assertFalse(effectRan)
        assertEquals(1, discCalls.get())
        assertEquals(0, safetyPrefs.getInt("op_hour_count", 0))
    }

    @Test(timeout = 10_000)
    fun `isRedeliverableOperationalOutcome honors listenerDisconnectedSeen only for eligible outcomes`() {
        assertFalse(isRedeliverableOperationalOutcome(null, false, false, false))
        assertTrue(isRedeliverableOperationalOutcome(null, false, false, false, listenerDisconnectedSeen = true))

        assertFalse(isRedeliverableOperationalOutcome(SendResult.Unavailable("Automação pausada"), true, true, false))
        assertTrue(
            isRedeliverableOperationalOutcome(
                SendResult.Unavailable("Automação pausada"),
                snapshotMismatchSeen = false,
                trayUnreadableSeen = false,
                unreadableInSend = false,
                listenerDisconnectedSeen = true,
            ),
        )

        assertFalse(
            isRedeliverableOperationalOutcome(
                SendResult.Unavailable("Vínculo ou autorização alterados"),
                snapshotMismatchSeen = false,
                trayUnreadableSeen = false,
                unreadableInSend = false,
            ),
        )
        assertTrue(
            isRedeliverableOperationalOutcome(
                SendResult.Unavailable("Vínculo ou autorização alterados"),
                snapshotMismatchSeen = false,
                trayUnreadableSeen = false,
                unreadableInSend = false,
                listenerDisconnectedSeen = true,
            ),
        )

        assertFalse(isRedeliverableOperationalOutcome(SendResult.Sent, false, false, false, listenerDisconnectedSeen = true))
        assertFalse(isRedeliverableOperationalOutcome(SendResult.Failed("erro"), false, false, false, listenerDisconnectedSeen = true))
        assertFalse(
            isRedeliverableOperationalOutcome(
                SendResult.Unavailable(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC),
                snapshotMismatchSeen = true,
                trayUnreadableSeen = true,
                unreadableInSend = true,
                listenerDisconnectedSeen = true,
            ),
        )
    }

    // ---------- 3) finalizeOperationalAttempt: maintenanceEpoch + Sent com backoffRetryAt ----------

    @Test(timeout = 15_000)
    fun `finalizeOperationalAttempt aborts on changed or active maintenanceEpoch and retries Sent with backoffRetryAt`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
            diagnostic("Nenhum evento")
        }
        val batch = operationalBatch("wa:" + "7".repeat(64), "ev-fin-1", "oi", own = false, at = 1_000L)
        val work = QueuedOperationalWork(batch, "k-fin", attempt = 0, skewAttempt = 0)

        // Semeia 2 falhas prévias para comprovar se recordOperationalResult foi chamado ou abortado.
        safetyPrefs.edit().putInt("op_failures", 2).commit()
        val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch
        DataMaintenanceLock.withMaintenance { }

        val skewExhaustedCalls = AtomicInteger(0)
        val canRetryCalls = AtomicInteger(0)
        val findRetryCalls = AtomicInteger(0)
        val abortedAfterMaint = finalizeOperationalAttempt(
            result = SendResult.Sent,
            work = work,
            settings = settings,
            canRetry = {
                canRetryCalls.incrementAndGet()
                true
            },
            findPendingRetryAt = {
                findRetryCalls.incrementAndGet()
                5_000L
            },
            onFutureSkewExhausted = { skewExhaustedCalls.incrementAndGet() },
            maintenanceEpoch = epochBefore,
        )
        assertNull(abortedAfterMaint)
        assertEquals(0, skewExhaustedCalls.get())
        assertEquals(0, canRetryCalls.get())
        assertEquals(0, findRetryCalls.get())
        assertEquals("op_failures não deve mudar quando manutenção avançou a época", 2, safetyPrefs.getInt("op_failures", 0))
        assertEquals("Nenhum evento", settings.lastDiagnostic)

        // Manutenção ativa (antes do finally incrementar a época) também aborta sem chamar callbacks.
        val maintEntered = CompletableDeferred<Unit>()
        val maintRelease = CompletableDeferred<Unit>()
        val epochCurrent = DataMaintenanceLock.currentMaintenanceEpoch
        val maintJob = async(Dispatchers.IO) {
            DataMaintenanceLock.withMaintenance {
                maintEntered.complete(Unit)
                maintRelease.await()
            }
        }
        try {
            withTimeout(5_000L) { maintEntered.await() }
            val abortedWhileActive = finalizeOperationalAttempt(
                result = null,
                work = work.copy(skewAttempt = OperationalEventDispatcher.MAX_SKEW_RETRIES),
                settings = settings,
                canRetry = {
                    canRetryCalls.incrementAndGet()
                    true
                },
                findPendingRetryAt = {
                    findRetryCalls.incrementAndGet()
                    5_000L
                },
                futureSkewRetryAt = 5_000L,
                onFutureSkewExhausted = { skewExhaustedCalls.incrementAndGet() },
                maintenanceEpoch = epochCurrent,
            )
            assertNull(abortedWhileActive)
            assertEquals(0, skewExhaustedCalls.get())
            assertEquals(0, canRetryCalls.get())
            assertEquals(0, findRetryCalls.get())
            assertEquals("Nenhum evento", settings.lastDiagnostic)
        } finally {
            maintRelease.complete(Unit)
            maintJob.await()
        }

        // SendResult.Sent + backoffRetryAt != null: agenda RetryDirective(preserveAttempt = true) e o envio que saiu zera as falhas (como na 0.5.106).
        val freshEpoch = DataMaintenanceLock.currentMaintenanceEpoch
        val retryFromSent = finalizeOperationalAttempt(
            result = SendResult.Sent,
            work = work.copy(skewAttempt = 0),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { null },
            backoffRetryAt = 9_500L,
            maintenanceEpoch = freshEpoch,
        )
        assertNotNull(retryFromSent)
        assertEquals(9_500L, retryFromSent!!.nextAttemptAt)
        assertTrue(retryFromSent.preserveAttempt)
        assertFalse(retryFromSent.futureSkew)
        assertEquals("envio que saiu zera a contagem mesmo com outra linha pendente", 0, safetyPrefs.getInt("op_failures", 0))

        // Esgotado MAX_SKEW_RETRIES com Sent + backoffRetryAt: devolve null.
        val exhaustedSentBackoff = finalizeOperationalAttempt(
            result = SendResult.Sent,
            work = work.copy(skewAttempt = OperationalEventDispatcher.MAX_SKEW_RETRIES),
            settings = settings,
            canRetry = { true },
            findPendingRetryAt = { null },
            backoffRetryAt = 9_500L,
            maintenanceEpoch = freshEpoch,
        )
        assertNull(exhaustedSentBackoff)
    }

    // ---------- 4) processOperationalAttemptCore: epochBeforeProcess pós-reconciliação + listenerDisconnectedSeen ----------

    @Test(timeout = 30_000)
    fun `epochBeforeProcess is captured after CopiaLimpezaPendente reconciliation and aborts concurrent maintenance`() = runBlocking {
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
            val sbn1 = replySbn(201, "chat-epoch-recon", "oi", now - 1_000L, "local.test.subonda.a.recon", 201)
            val (_, outboxId1) = seedPendingOutbox(
                sbn = sbn1,
                clientId = "c-recon",
                clientName = "Ana",
                dedupKey = "reply:recon-1",
                body = "Oi!",
                at = now - 1_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Insere sentinela CHAVE_CUTOFF após onListenerConnected() para reconciliar dentro de processOperationalAttemptCore.
            db.dao().insertEvent(InboundEventEntity(CopiaLimpezaPendente.CHAVE_CUTOFF, CopiaLimpezaPendente.SENTINELA_ERASE))
            safetyPrefs.edit().putInt("op_failures", 2).commit()
            service.activeNotificationsProvider = { arrayOf(sbn1) }
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch

            service.onNotificationPosted(sbn1)
            waitUntil("entrega concluída e op_failures zerado após reconciliação") {
                db.dao().outboxMessage(outboxId1)?.state == "SENT" && safetyPrefs.getInt("op_failures", 0) == 0
            }
            assertTrue("reconciliação da sentinela devia avançar maintenanceEpoch", DataMaintenanceLock.currentMaintenanceEpoch > epochBefore)
            assertEquals("SENT", db.dao().outboxMessage(outboxId1)?.state)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))

            // Agora dispara manutenção concorrente durante replyPacing.beforeSend(): finalizeOperationalAttempt precisa abortar.
            val sbn2 = replySbn(202, "chat-epoch-conc", "oi 2", now - 500L, "local.test.subonda.a.conc", 202)
            val (_, outboxId2) = seedPendingOutbox(
                sbn = sbn2,
                clientId = "c-conc",
                clientName = "Bia",
                dedupKey = "${PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX}conc-1",
                body = "Confirmado!",
                at = now - 500L,
            )
            safetyPrefs.edit().putInt("op_failures", 2).commit()
            val maintRan = AtomicBoolean(false)
            val concFinished = CompletableDeferred<Unit>()
            service.replyPacing = ReplyPacing {
                if (maintRan.compareAndSet(false, true)) {
                    DataMaintenanceLock.withMaintenance { }
                }
            }
            service.beforeTakeAlertSignalForTest = {
                if (maintRan.get()) concFinished.complete(Unit)
            }
            service.activeNotificationsProvider = { arrayOf(sbn2) }
            service.onNotificationPosted(sbn2)
            withTimeout(10_000L) { concFinished.await() }
            assertTrue("manutenção concorrente devia ter rodado", maintRan.get())
            assertEquals("manutenção concorrente deve impedir finalizeOperationalAttempt de alterar op_failures", 2, safetyPrefs.getInt("op_failures", 0))
            assertEquals("PENDING", db.dao().outboxMessage(outboxId2)?.state)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `finalizeOperationalAttempt ignores structural failure when maintenance runs during canRetry`() = runBlocking {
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
            val sbn3 = replySbn(401, "chat-epoch-finalize", "oi 3", now - 1_000L, "local.test.subonda.a.finalize", 401)
            val (_, outboxId3) = seedPendingOutbox(
                sbn = sbn3,
                clientId = "c-finalize",
                clientName = "Clara",
                dedupKey = "reply:finalize-1",
                body = "Oi Clara!",
                at = now - 1_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Semeia 2 falhas prévias: sem maintenanceEpoch em finalizeOperationalAttempt, uma falha estrutural
            // ("Falha ao ler a notificação") subiria op_failures para 3 e pausaria o robô.
            settings.diagnostic("Nenhum evento")
            safetyPrefs.edit().putInt("op_failures", 2).commit()
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch

            val providerCalls = AtomicInteger(0)
            val uncertainReads = AtomicInteger(0)
            val structuralFailureThrown = AtomicBoolean(false)
            val maintRan = AtomicBoolean(false)
            val finalizeFinished = CompletableDeferred<Unit>()

            // Leituras esperadas de activeNotificationsProvider neste caminho:
            // #1 initialLookup (WNS:1882)
            // #2 phaseA snapshotCurrent (OMP:314)
            // #3 transação snapshotCurrent (OMP:591)
            // #4 pré-cota snapshotCurrent (OMP:1012)
            // #5 evaluateDispatchGateLocked pré-pacing (OMP:1466 -> OMP:2534)
            // #6 evaluateDispatchGateLocked pós-pacing (OMP:1504 -> OMP:2534; WNS:1949/2028 sempre embrulha pacedRunner)
            // #7 OutboxDispatcher deferGate pré-claim (OD:80)
            // #8 OutboxDispatcher deferGate pós-claim em UNCERTAIN (OD:168 -> uncertainReads = 1)
            // #9 OperationalAndroidAdapter currentNotification em UNCERTAIN (OAA:79 -> uncertainReads = 2)
            // #10 finalizeOperationalAttempt -> canRetry -> currentMatches (WNS:2056 -> roda manutenção e devolve vazio)
            service.profileSerialProvider = {
                if (uncertainReads.get() == 2 && structuralFailureThrown.compareAndSet(false, true)) {
                    throw IllegalStateException("falha estrutural simulada")
                }
                7L
            }
            service.activeNotificationsProvider = {
                providerCalls.incrementAndGet()
                when {
                    structuralFailureThrown.get() -> {
                        if (maintRan.compareAndSet(false, true)) {
                            runBlocking { DataMaintenanceLock.withMaintenance { } }
                        }
                        emptyArray()
                    }
                    outboxStateSync(outboxId3) == "UNCERTAIN" -> {
                        uncertainReads.incrementAndGet()
                        arrayOf(sbn3)
                    }
                    else -> arrayOf(sbn3)
                }
            }
            service.beforeTakeAlertSignalForTest = {
                if (maintRan.get()) finalizeFinished.complete(Unit)
            }

            service.onNotificationPosted(sbn3)
            withTimeout(10_000L) { finalizeFinished.await() }

            assertTrue("falha estrutural em adapter.send devia ter ocorrido", structuralFailureThrown.get())
            assertTrue("manutenção durante canRetry devia ter rodado", maintRan.get())
            assertTrue("manutenção devia ter avançado maintenanceEpoch", DataMaintenanceLock.currentMaintenanceEpoch > epochBefore)
            assertEquals(2, uncertainReads.get())
            assertEquals(10, providerCalls.get())
            assertEquals(
                "manutenção durante canRetry deve impedir finalizeOperationalAttempt de incrementar op_failures",
                2,
                safetyPrefs.getInt("op_failures", 0),
            )
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            assertFalse(settings.paused)
            assertEquals("PENDING", db.dao().outboxMessage(outboxId3)?.state)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `listenerDisconnectedSeen marks interrupted confirmation redeliverable and completes on reconnect`() = runBlocking {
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
            val clockRef = AtomicLong(now)
            val sbn = replySbn(301, "chat-disc-term", "1", now - 1_000L, "local.test.subonda.a.disc", 301)
            val (chatId, outboxId) = seedPendingOutbox(
                sbn = sbn,
                clientId = "c-disc-term",
                clientName = "Carla",
                dedupKey = "${PersistentConversationCoordinator.CONFIRMATION_DEDUP_PREFIX}disc-term-1",
                body = "Horário confirmado!",
                at = now - 1_000L,
            )
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.clock = { clockRef.get() }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val disconnectedInSend = AtomicBoolean(false)
            val reconnectedAfterAttempt = AtomicBoolean(false)
            val disconnectedStateChecked = AtomicBoolean(false)
            service.activeNotificationsProvider = {
                val state = outboxStateSync(outboxId)
                if (state == "UNCERTAIN" && disconnectedInSend.compareAndSet(false, true)) {
                    // Cai o ouvinte durante adapter.send() para acionar authorized(markListenerDisconnected) e reentrega o snapshot em voo.
                    settings.setListenerConnected(false, persistLastKnown = false)
                    service.onNotificationPosted(sbn)
                }
                arrayOf(sbn)
            }
            service.beforeTakeAlertSignalForTest = {
                if (disconnectedInSend.get() && reconnectedAfterAttempt.compareAndSet(false, true)) {
                    disconnectedStateChecked.set(outboxStateSync(outboxId) == "PENDING")
                    clockRef.set(now + 2_000L)
                    settings.setListenerConnected(true, persistLastKnown = false)
                }
            }

            service.onNotificationPosted(sbn)
            waitUntil("confirmação entregue pela reentrega automática após reconexão") {
                db.dao().outboxMessage(outboxId)?.state == "SENT"
            }

            assertTrue("devia ter desconectado durante envio UNCERTAIN", disconnectedInSend.get())
            assertTrue("devia ter reconectado após a tentativa interrompida", reconnectedAfterAttempt.get())
            assertTrue("confirmação PENDING não podia ter sido cancelada na tentativa interrompida", disconnectedStateChecked.get())
            assertEquals("SENT", db.dao().outboxMessage(outboxId)?.state)
            assertTrue(db.dao().pendingConfirmations(chatId).isEmpty())
            assertEquals(1, shadowOf(context as Application).broadcastIntents.size)
        } finally {
            service.beforeTakeAlertSignalForTest = null
            controller.destroy()
            keysDir.deleteRecursively()
        }
    }
}
