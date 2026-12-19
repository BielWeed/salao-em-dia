package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Condicoes reais de aparelho no servico de notificacoes (r6): reconexao rapida com destruicao da instancia
 * anterior (J4) e limpeza do estado em memoria do dispatcher ao restaurar/apagar dados (I1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RealPhoneServiceR6Test {
    private val context get() = RuntimeEnvironment.getApplication()

    // ---------- J4: reconexao rapida entre duas instancias do servico ----------

    @Test(timeout = 30_000)
    fun `J4 - instance A connects, instance B connects, A is destroyed keeps listenerConnected true`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var destroyedA = false
        var destroyedB = false
        try {
            val serviceA = controllerA.get().apply { activeNotificationsProvider = { emptyArray() } }
            val serviceB = controllerB.get().apply { activeNotificationsProvider = { emptyArray() } }

            serviceA.onListenerConnected()
            assertTrue(settings.listenerConnected)

            serviceB.onListenerConnected()
            assertTrue(settings.listenerConnected)

            destroyedA = true
            controllerA.destroy()
            assertTrue(
                "onDestroy da instancia anterior nao pode derrubar listenerConnected da instancia atual",
                settings.listenerConnected,
            )

            destroyedB = true
            controllerB.destroy()
            assertFalse(
                "onDestroy da instancia atual deve marcar listenerConnected como false",
                settings.listenerConnected,
            )
        } finally {
            if (!destroyedA) controllerA.destroy()
            if (!destroyedB) controllerB.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `J4 - stale onListenerDisconnected on old instance does not clear listenerConnected or request rebind`() {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controllerA = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val controllerB = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var destroyedA = false
        var destroyedB = false
        try {
            val serviceA = controllerA.get().apply { activeNotificationsProvider = { emptyArray() } }
            val serviceB = controllerB.get().apply { activeNotificationsProvider = { emptyArray() } }
            var rebinds = 0
            serviceA.rebindRequester = { rebinds++ }
            serviceA.listenerAccessReader = { true }

            serviceA.onListenerConnected()
            serviceB.onListenerConnected()
            settings.diagnostic("Conectado")

            serviceA.onListenerDisconnected()

            assertTrue(settings.listenerConnected)
            assertEquals(0, rebinds)
            assertEquals("Conectado", settings.lastDiagnostic)
        } finally {
            if (!destroyedA) {
                destroyedA = true
                controllerA.destroy()
            }
            if (!destroyedB) {
                destroyedB = true
                controllerB.destroy()
            }
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    // ---------- I1: limpeza da memoria do dispatcher ao restaurar/apagar dados ----------

    @Test(timeout = 30_000)
    fun `I1 - dispatcher resetState forgets own events in memory and clears waiting receipts and retries`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val chatA = "wa:" + "1".repeat(64)
        val chatB = "wa:" + "2".repeat(64)
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val retryScheduled = CompletableDeferred<Unit>()
        val retried = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                taken.send(work)
                if (work.batch.identityHash == chatB && work.attempt == 0) {
                    retryScheduled.complete(Unit)
                    RetryDirective(fakeClock.get() + 400L)
                } else {
                    if (work.batch.identityHash == chatB && work.attempt > 0) retried.set(true)
                    null
                }
            },
        )
        try {
            val m1 = OperationalEvent("i1-m1", "oi", fakeClock.get(), own = false)
            val echo = OperationalEvent("i1-echo", "Olá! Como posso ajudar?", fakeClock.get() + 5, own = true)
            dispatcher.enqueue(
                OperationalBatch(chatA, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(m1, echo)),
                "k-a1",
            )
            withTimeout(10_000) { taken.receive() }

            dispatcher.enqueue(
                OperationalBatch(
                    chatB,
                    OperationalIdentitySource.SHORTCUT,
                    "Outro",
                    listOf(OperationalEvent("i1-b1", "oi", fakeClock.get(), own = false)),
                ),
                "k-b1",
            )
            withTimeout(10_000) { taken.receive() }
            withTimeout(10_000) { retryScheduled.await() }
            delay(50)
            assertTrue(dispatcher.trackedReceipts > 0)

            dispatcher.resetState()

            assertEquals(0, dispatcher.pendingConversations)
            assertEquals(0, dispatcher.trackedReceipts)

            delay(500)
            assertFalse("retry pendente de antes do reset nao pode voltar para a fila", retried.get())

            fakeClock.addAndGet(60_000L)
            val m2 = OperationalEvent("i1-m2", "quero agendar", fakeClock.get(), own = false)
            assertTrue(
                dispatcher.enqueue(
                    OperationalBatch(chatA, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(m2)),
                    "k-a2",
                ),
            )
            val nextWork = withTimeout(10_000) { taken.receive() }
            assertEquals(chatA, nextWork.batch.identityHash)
            assertEquals(listOf(m2), nextWork.batch.events)
            assertTrue(
                "novo lote apos reset nao pode carregar evento proprio antigo: ${nextWork.carriedOwnEvents}",
                nextWork.carriedOwnEvents.isEmpty(),
            )
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `I1 - DataMaintenanceLock withMaintenance resets live service dispatcher ownMemory`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            val handled = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
            service.operationalAttemptHandler = { work ->
                handled.send(work)
                null
            }
            service.onListenerConnected()

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Cliente").setKey("peer-1").build()
            val sbnWithOwn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-restore-1")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 2_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("Resposta do robô", now - 1_000L, self)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            service.onNotificationPosted(sbnWithOwn)
            val first = withTimeout(10_000) { handled.receive() }
            assertTrue(first.batch.events.any { it.own })
            delay(50)

            DataMaintenanceLock.withMaintenance { }

            val sbnAfterRestore = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-restore-1")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("quero cortar", now, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now,
            )
            service.onNotificationPosted(sbnAfterRestore)
            val second = withTimeout(10_000) { handled.receive() }
            assertEquals(first.batch.identityHash, second.batch.identityHash)
            assertTrue(
                "manutencao de dados deve limpar ownMemory do servico vivo: ${second.carriedOwnEvents}",
                second.carriedOwnEvents.isEmpty(),
            )
        } finally {
            controller.destroy()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    // ---------- B6: bandeja ilegível não pode virar aviso falso de confirmação dispensada ----------

    @Test(timeout = 30_000)
    fun `unreadable tray does not record dismissed confirmation warning`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "b6-keys-${System.nanoTime()}").apply { mkdirs() }
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activation = ActivationRuntime.newController(context, keys.verifier)
        activation.initialize()
        assertEquals(ActivationResult.ACTIVATED, activation.activate(keys.issuer().issue(deviceId)))
        ActivationRuntime.setForTest(activation)

        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val dao = memoryDb.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("client-b6", "João Silva", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("João Silva").setKey("peer-b6").build()
            fun makeSbn(id: Int, shortcut: String, body: String, at: Long): StatusBarNotification =
                StatusBarNotification(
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
                        .setStyle(
                            Notification.MessagingStyle(self)
                                .setGroupConversation(false)
                                .addMessage(Notification.MessagingStyle.Message(body, at, peer)),
                        )
                        .build(),
                    Process.myUserHandle(),
                    at,
                )

            val confirmSbn = makeSbn(1, "chat-b6", "1", now - 1_000L)
            val confirmBatch = requireNotNull(
                OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbn.notification),
            )
            val chatId = confirmBatch.identityHash
            val confirmEventKey = confirmBatch.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "João Silva", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-b6"))
            assertTrue(bindings.resume(chatId, 0))

            // Leva a conversa até REVIEW (escolhendo o 2º dia no menu de datas para sempre haver horário futuro).
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                val stepBatch = OperationalBatch(
                    identityHash = chatId,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "João Silva",
                    events = listOf(OperationalEvent("b6-pre-$index", body, setupTime, own = false)),
                )
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(stepBatch)
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val failTray = AtomicBoolean(false)
            val trayErrors = AtomicInteger(0)
            val twoErrorsSeen = CompletableDeferred<Unit>()
            val sentinelChecked = CompletableDeferred<Unit>()

            service.replyPacing = ReplyPacing { failTray.set(true) }
            service.activeNotificationsProvider = {
                if (failTray.get()) {
                    if (trayErrors.incrementAndGet() >= 2) twoErrorsSeen.complete(Unit)
                    throw SecurityException("ouvinte indisponível")
                }
                arrayOf(confirmSbn)
            }

            service.onNotificationPosted(confirmSbn)
            withTimeout(10_000) { twoErrorsSeen.await() }

            // Item sentinela na mesma fila serial: só começa depois que o processamento do confirmSbn terminou.
            service.activeNotificationsProvider = {
                sentinelChecked.complete(Unit)
                emptyArray()
            }
            service.onNotificationPosted(makeSbn(2, "chat-b6-sentinel", "oi", now))
            withTimeout(10_000) { sentinelChecked.await() }

            assertEquals(1, dao.appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("PENDING", dao.outboxMessage("reply:$confirmEventKey")?.state)
            assertTrue(
                "bandeja ilegível (SecurityException) não pode gravar aviso de confirmação dispensada: ${settings.dismissedConfirmationWarnings}",
                settings.dismissedConfirmationWarnings.isEmpty(),
            )

            // Função pura: bandeja nula/exceção = Unreadable; bandeja legível sem a chave = Missing; presente = Found.
            assertEquals(TrayNotificationLookup.Unreadable, lookupTrayNotification(confirmSbn.key, { null }))
            assertEquals(
                TrayNotificationLookup.Unreadable,
                lookupTrayNotification(confirmSbn.key, { throw SecurityException("sem bandeja") }),
            )
            assertEquals(TrayNotificationLookup.Missing, lookupTrayNotification(confirmSbn.key, { emptyArray() }))
            assertEquals(TrayNotificationLookup.Found(confirmSbn), lookupTrayNotification(confirmSbn.key, { arrayOf(confirmSbn) }))
        } finally {
            controller.destroy()
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
            File(context.noBackupFilesDir, "activation.v1").delete()
            keysDir.deleteRecursively()
        }
    }

    // ---------- Defeito A: retry no dispatcher para adiantamento pequeno do relógio ----------

    @Test(timeout = 30_000)
    fun `future skew retry in dispatcher reprocesses after delay and newer snapshot supersedes pending retry`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val prefs = context.getSharedPreferences("messaging_safety", android.content.Context.MODE_PRIVATE)
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val dao = memoryDb.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("client-skew", "Cliente", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("skew-day-$day", "barber", day, 0, 24 * 60))
            }
            val chatA = "wa:" + "a".repeat(64)
            val chatB = "wa:" + "b".repeat(64)
            dao.saveClient(ClientEntity("client-skew-b", "Outro", ""))
            val bindings = ConversationBindings(memoryDb)
            val baseNow = System.currentTimeMillis()
            bindings.observe(chatA, "Cliente", baseNow - 60_000L)
            assertTrue(bindings.link(chatA, "client-skew"))
            assertTrue(bindings.resume(chatA, 0))
            bindings.observe(chatB, "Outro", baseNow - 60_000L)
            assertTrue(bindings.link(chatB, "client-skew-b"))
            assertTrue(bindings.resume(chatB, 0))

            val fake = FakeMessagingAdapter()
            val chatAAttempts = AtomicInteger(0)
            val chatADone = CompletableDeferred<SendResult?>()
            val chatBFirstDone = CompletableDeferred<Unit>()
            val chatBDone = CompletableDeferred<QueuedOperationalWork>()
            val chatBAttempts = AtomicInteger(0)

            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = System::currentTimeMillis,
                processAttempt = { work ->
                    val processor = OperationalMessageProcessor(
                        db = memoryDb,
                        adapter = fake,
                        enabled = { true },
                        now = System::currentTimeMillis,
                        settings = settings,
                    )
                    val result = processor.process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    val directive = finalizeOperationalAttempt(
                        result = result,
                        work = work,
                        settings = settings,
                        canRetry = { true },
                        findPendingRetryAt = { findOperationalPendingRetryAt(memoryDb, work.batch, processor.lastCarriedOutboxId) },
                        futureSkewRetryAt = processor.futureSkewRetryAt,
                        onFutureSkewExhausted = { processor.recordFutureSkewSilence(work.batch) },
                    )
                    if (work.batch.identityHash == chatA) {
                        chatAAttempts.incrementAndGet()
                        if (result == SendResult.Sent) chatADone.complete(result)
                    } else if (work.batch.identityHash == chatB) {
                        if (chatBAttempts.incrementAndGet() == 1) {
                            chatBFirstDone.complete(Unit)
                        } else if (result == SendResult.Sent) {
                            chatBDone.complete(work)
                        }
                    }
                    directive
                },
            )
            try {
                // Parte 1: evento 500 ms no futuro em chatA -> tentativa 0 agenda retry e tentativa 1 responde.
                val skewedAt = System.currentTimeMillis() + 500L
                val batchA = OperationalBatch(
                    identityHash = chatA,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente",
                    events = listOf(OperationalEvent("skew-svc-a1", "oi", skewedAt, own = false)),
                )
                assertTrue(dispatcher.enqueue(batchA, "k-skew-a"))
                val finalA = withTimeout(10_000) { chatADone.await() }
                assertEquals(SendResult.Sent, finalA)
                assertTrue("deve ter precisado de nova tentativa apos o atraso: ${chatAAttempts.get()}", chatAAttempts.get() >= 2)
                assertEquals(1, fake.sent.count { it.first == chatA })
                assertEquals(0, prefs.getInt("op_failures", 0))
                assertFalse(settings.paused)

                // Parte 2: retry por adiantamento em chatB é cancelado se chegar snapshot mais novo antes do timer vencer.
                val delayedAt = System.currentTimeMillis() + 3_500L
                val oldBatchB = OperationalBatch(
                    identityHash = chatB,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Outro",
                    events = listOf(OperationalEvent("skew-svc-b-old", "oi", delayedAt, own = false)),
                )
                assertTrue(dispatcher.enqueue(oldBatchB, "k-skew-b-old"))
                withTimeout(10_000) { chatBFirstDone.await() }
                delay(50)

                val freshBatchB = OperationalBatch(
                    identityHash = chatB,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Outro",
                    events = listOf(OperationalEvent("skew-svc-b-fresh", "oi", System.currentTimeMillis() - 10L, own = false)),
                )
                assertTrue(dispatcher.enqueue(freshBatchB, "k-skew-b-fresh"))
                val handledB = withTimeout(10_000) { chatBDone.await() }
                assertEquals("snapshot mais novo deve vencer com attempt 0", 0, handledB.attempt)
                assertEquals(freshBatchB, handledB.batch)
                assertEquals(1, fake.sent.count { it.first == chatB })
            } finally {
                dispatcher.stopAndJoin()
            }
        } finally {
            scope.cancel()
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }
}
