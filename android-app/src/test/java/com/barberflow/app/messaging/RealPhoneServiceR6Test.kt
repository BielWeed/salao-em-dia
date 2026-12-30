package com.barberflow.app.messaging

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.validateAndRestoreWithCompletion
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
import kotlinx.coroutines.withTimeoutOrNull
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Condicoes reais de aparelho no servico de notificacoes (r6): reconexao rapida com destruicao da instancia
 * anterior (J4) e limpeza do estado em memoria do dispatcher ao restaurar/apagar dados (I1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class RealPhoneServiceR6Test {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before fun useSynchronousListenerBackground() {
        WhatsAppNotificationService.background = { it.run() }
    }

    @After fun restoreListenerBackground() {
        WhatsAppNotificationService.background = originalListenerBackground
        AppDatabase.resetForTest()
    }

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
        // O handler devolve null e o servico segue para o processamento real (`?:`): a fala do dono da 1a notificacao chega
        // ao banco. Banco proprio, valido neste teste; o singleton AppDatabase.open pode ter ficado de outro teste, com a
        // conexao do Robolectric ja invalida ("Illegal connection pointer"), e isso pausava o robo no meio do teste.
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { memoryDb }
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
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `caca G5 - restore that fails before writing does not reset live service dispatcher ownMemory`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        // O handler devolve null e o servico segue para o processamento real (`?:`): a fala do dono da 1a notificacao chega
        // ao banco. Banco proprio, valido neste teste; o singleton AppDatabase.open pode ter ficado de outro teste, com a
        // conexao do Robolectric ja invalida ("Illegal connection pointer"), e isso pausava o robo no meio do teste.
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { memoryDb }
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

            // A troca de dados falha ANTES de gravar: o banco segue o mesmo, e a fala da dona que o robo lembra continua valendo.
            runCatching {
                validateAndRestoreWithCompletion(
                    prepare = { "validada" },
                    pauseBeforeWrite = {},
                    restore = { throw IllegalStateException("disco cheio") },
                    clearPreferences = {},
                )
            }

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
                "troca que falhou antes de gravar nao pode apagar a fala da dona que o servico lembra: ${second.carriedOwnEvents}",
                second.carriedOwnEvents.any { it.own },
            )
        } finally {
            controller.destroy()
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `caca G3 - service - listener drops with the dismissed owner speech queued - pauses the chat from the speech and sends nothing`() = runBlocking {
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
            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            // Bandeja vazia: a notificacao ja foi dispensada.
            service.activeNotificationsProvider = { emptyArray() }
            val handled = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
            service.operationalAttemptHandler = { work ->
                // O ouvinte cai com o item ainda na fila: o servico segue para o processamento real (`?:`) com ele caido.
                ConversationBindings(memoryDb).observe(work.batch.identityHash, "Cliente", System.currentTimeMillis())
                settings.setListenerConnected(false)
                handled.send(work)
                null
            }
            service.onListenerConnected()

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Cliente").setKey("peer-1").build()
            val ownAt = now - 1_000L
            service.onNotificationPosted(
                StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId("chat-g3-1")
                        .setStyle(
                            Notification.MessagingStyle(self)
                                .setGroupConversation(false)
                                .addMessage(Notification.MessagingStyle.Message("oi", now - 2_000L, peer))
                                .addMessage(Notification.MessagingStyle.Message("Pode deixar que eu atendo", ownAt, self)),
                        )
                        .build(),
                    Process.myUserHandle(),
                    now - 1_000L,
                ),
            )
            val work = withTimeout(10_000) { handled.receive() }
            assertTrue(work.batch.events.any { it.own })
            val id = work.batch.identityHash

            var pausedAt = 0L
            repeat(100) {
                val binding = memoryDb.dao().messagingBinding(id)
                if (binding != null && binding.paused) pausedAt = binding.pausedAt
                if (pausedAt != 0L) return@repeat
                delay(100)
            }
            assertEquals("a fala da dona precisa pausar a conversa mesmo com o ouvinte caido", ownAt, pausedAt)
            assertTrue("so a fala da dona e gravada, nunca a mensagem do cliente", work.batch.events.filter { !it.own }.none {
                memoryDb.openHelper.writableDatabase.query(
                    androidx.sqlite.db.SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ?", arrayOf<Any>(it.eventKey)),
                ).use { c -> c.moveToFirst() }
            })
            assertTrue("nada e enviado", memoryDb.dao().pendingOutboxForConversation(id).isEmpty())
        } finally {
            controller.destroy()
            memoryDb.close()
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
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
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
        val fakeClock = AtomicLong(System.currentTimeMillis())
        val baseNow = fakeClock.get()
        val settings = MessagingSettings(context, now = { fakeClock.get() }).apply {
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
            bindings.observe(chatA, "Cliente", baseNow - 60_000L)
            assertTrue(bindings.link(chatA, "client-skew"))
            assertTrue(bindings.resume(chatA, 0))
            bindings.observe(chatB, "Outro", baseNow - 60_000L)
            assertTrue(bindings.link(chatB, "client-skew-b"))
            assertTrue(bindings.resume(chatB, 0))

            val fake = FakeMessagingAdapter()
            val chatAAttempts = AtomicInteger(0)
            val chatAFirstDone = CompletableDeferred<Unit>()
            val chatADone = CompletableDeferred<SendResult?>()
            val chatBFirstDone = CompletableDeferred<Unit>()
            val chatBDone = CompletableDeferred<QueuedOperationalWork>()
            val chatBAttempts = AtomicInteger(0)

            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { fakeClock.get() },
                processAttempt = { work ->
                    val processor = OperationalMessageProcessor(
                        db = memoryDb,
                        adapter = fake,
                        enabled = { true },
                        now = { fakeClock.get() },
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
                        if (chatAAttempts.incrementAndGet() == 1) chatAFirstDone.complete(Unit)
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
                val skewedAt = fakeClock.get() + 500L
                val batchA = OperationalBatch(
                    identityHash = chatA,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente",
                    events = listOf(OperationalEvent("skew-svc-a1", "oi", skewedAt, own = false)),
                )
                assertTrue(dispatcher.enqueue(batchA, "k-skew-a"))
                withTimeout(10_000) { chatAFirstDone.await() }
                fakeClock.addAndGet(600L)
                val finalA = withTimeout(10_000) { chatADone.await() }
                assertEquals(SendResult.Sent, finalA)
                assertTrue("deve ter precisado de nova tentativa apos o atraso: ${chatAAttempts.get()}", chatAAttempts.get() >= 2)
                assertEquals(1, fake.sent.count { it.first == chatA })
                assertEquals(0, prefs.getInt("op_failures", 0))
                assertFalse(settings.paused)

                // Parte 2: retry por adiantamento em chatB é cancelado se chegar snapshot mais novo antes do timer vencer.
                val delayedAt = fakeClock.get() + 3_500L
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
                    events = listOf(OperationalEvent("skew-svc-b-fresh", "oi", fakeClock.get() - 10L, own = false)),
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

    @Test(timeout = 30_000)
    fun `future skew retry uses separate counter so Unavailable still gets two retries for 3 sends total`() = runBlocking {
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
            dao.saveClient(ClientEntity("client-skew-u", "Cliente", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("skew-u-day-$day", "barber", day, 0, 24 * 60))
            }
            val chat = "wa:" + "c".repeat(64)
            val baseNow = System.currentTimeMillis()
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chat, "Cliente", baseNow - 60_000L)
            assertTrue(bindings.link(chat, "client-skew-u"))
            assertTrue(bindings.resume(chat, 0))

            val clockStartNanos = AtomicLong(-1L)
            fun testNow(): Long {
                val started = clockStartNanos.get()
                return if (started < 0L) baseNow else baseNow + (System.nanoTime() - started) / 1_000_000L
            }

            val sendAttempts = AtomicInteger(0)
            val delivered = CopyOnWriteArrayList<Pair<String, String>>()
            val flakyAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    return if (sendAttempts.incrementAndGet() <= 2) {
                        SendResult.Unavailable("Sem ação de resposta")
                    } else {
                        delivered += conversationId to body
                        SendResult.Sent
                    }
                }
            }

            val seenCounters = CopyOnWriteArrayList<Pair<Int, Int>>()
            val failuresDuringRetries = CopyOnWriteArrayList<Int>()
            val finished = CompletableDeferred<SendResult?>()

            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { testNow() },
                processAttempt = { work ->
                    seenCounters += work.attempt to work.skewAttempt
                    val processor = OperationalMessageProcessor(
                        db = memoryDb,
                        adapter = flakyAdapter,
                        enabled = { true },
                        now = { testNow() },
                        settings = settings,
                        resetBackoffOnEmpty = work.attempt == 0,
                    )
                    val result = processor.process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    clockStartNanos.compareAndSet(-1L, System.nanoTime())
                    val directive = finalizeOperationalAttempt(
                        result = result,
                        work = work,
                        settings = settings,
                        canRetry = { true },
                        findPendingRetryAt = { findOperationalPendingRetryAt(memoryDb, work.batch, processor.lastCarriedOutboxId) },
                        futureSkewRetryAt = processor.futureSkewRetryAt,
                        onFutureSkewExhausted = { processor.recordFutureSkewSilence(work.batch) },
                    )
                    if (result is SendResult.Unavailable) {
                        failuresDuringRetries += prefs.getInt("op_failures", 0)
                    }
                    if (directive == null) {
                        finished.complete(result)
                    }
                    directive
                },
            )
            try {
                val skewedBatch = OperationalBatch(
                    identityHash = chat,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente",
                    events = listOf(OperationalEvent("skew-u-1", "oi", baseNow + 200L, own = false)),
                )
                assertTrue(dispatcher.enqueue(skewedBatch, "k-skew-u"))
                val finalResult = withTimeout(20_000) { finished.await() }

                assertEquals(SendResult.Sent, finalResult)
                assertEquals(listOf(0 to 0, 0 to 1, 1 to 1, 2 to 1), seenCounters.toList())
                assertEquals(
                    "espera de relogio nao pode roubar nenhuma das 2 novas tentativas de Unavailable (3 envios no total)",
                    3,
                    sendAttempts.get(),
                )
                assertEquals(listOf(0, 0), failuresDuringRetries.toList())
                assertEquals(1, delivered.count { it.first == chat })
                assertEquals("SENT", dao.outboxMessage("reply:skew-u-1")?.state)
                assertEquals(3, dao.outboxMessage("reply:skew-u-1")?.attempts)
                assertEquals(0, prefs.getInt("op_failures", 0))
                assertFalse(settings.paused)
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

    @Test(timeout = 30_000)
    fun `exhausting future skew retries in dispatcher records FUTURE_TIMESTAMP_SILENCE_REASON once`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
            diagnostic("Nenhum evento")
        }
        val prefs = context.getSharedPreferences("messaging_safety", android.content.Context.MODE_PRIVATE)
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val dao = memoryDb.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("client-skew-ex", "Cliente", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("skew-ex-day-$day", "barber", day, 0, 24 * 60))
            }
            val chat = "wa:" + "d".repeat(64)
            val baseNow = System.currentTimeMillis()
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chat, "Cliente", baseNow - 60_000L)
            assertTrue(bindings.link(chat, "client-skew-ex"))
            assertTrue(bindings.resume(chat, 0))

            val frozenClock = AtomicLong(baseNow)
            val fake = FakeMessagingAdapter()
            val seenCounters = CopyOnWriteArrayList<Pair<Int, Int>>()
            val diagnosticsBeforeExhausted = CopyOnWriteArrayList<String>()
            val exhaustedCalls = AtomicInteger(0)
            val done = CompletableDeferred<Unit>()

            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { frozenClock.get() },
                processAttempt = { work ->
                    seenCounters += work.attempt to work.skewAttempt
                    val processor = OperationalMessageProcessor(
                        db = memoryDb,
                        adapter = fake,
                        enabled = { true },
                        now = { frozenClock.get() },
                        settings = settings,
                    )
                    val result = processor.process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    if (work.skewAttempt < OperationalEventDispatcher.MAX_SKEW_RETRIES) {
                        diagnosticsBeforeExhausted += settings.lastDiagnostic
                    }
                    val directive = finalizeOperationalAttempt(
                        result = result,
                        work = work,
                        settings = settings,
                        canRetry = { true },
                        findPendingRetryAt = { findOperationalPendingRetryAt(memoryDb, work.batch, processor.lastCarriedOutboxId) },
                        futureSkewRetryAt = processor.futureSkewRetryAt,
                        onFutureSkewExhausted = {
                            exhaustedCalls.incrementAndGet()
                            processor.recordFutureSkewSilence(work.batch)
                        },
                    )
                    if (directive == null) done.complete(Unit)
                    directive
                },
            )
            try {
                val skewedBatch = OperationalBatch(
                    identityHash = chat,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente",
                    events = listOf(OperationalEvent("skew-ex-1", "oi", baseNow + 20L, own = false)),
                )
                assertTrue(dispatcher.enqueue(skewedBatch, "k-skew-ex"))
                withTimeout(10_000) { done.await() }
                delay(250)

                assertEquals(listOf(0 to 0, 0 to 1, 0 to 2), seenCounters.toList())
                assertEquals(listOf("Nenhum evento", "Nenhum evento"), diagnosticsBeforeExhausted.toList())
                assertEquals("diagnostico deve ser registrado exatamente uma vez ao esgotar", 1, exhaustedCalls.get())
                assertEquals(
                    OperationalMessageProcessor.FUTURE_TIMESTAMP_SILENCE_REASON,
                    settings.lastDiagnostic,
                )
                assertFalse(settings.lastDiagnostic.contains("Cliente"))
                assertTrue(fake.sent.isEmpty())
                assertEquals(0, prefs.getInt("op_failures", 0))
                assertFalse(settings.paused)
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

    @Test(timeout = 30_000)
    fun `resetBackoffOnEmpty remains true on the first real processing after a future skew wait`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val dao = memoryDb.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("client-skew-rb", "Cliente", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("skew-rb-day-$day", "barber", day, 0, 24 * 60))
            }
            val chat = "wa:" + "e".repeat(64)
            val t0 = System.currentTimeMillis()
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chat, "Cliente", t0 - 60_000L)
            assertTrue(bindings.link(chat, "client-skew-rb"))
            assertTrue(bindings.resume(chat, 0))

            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent("skew-rb-1", "oi", t0, own = false)),
            )
            val unavailable = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Unavailable("Notificação indisponível")
            }
            assertTrue(
                OperationalMessageProcessor(memoryDb, unavailable, { true }, now = { t0 }, settings = settings)
                    .process(batch) is SendResult.Unavailable,
            )
            assertTrue(
                OperationalMessageProcessor(memoryDb, unavailable, { true }, now = { t0 + 1_000L }, settings = settings)
                    .process(batch) is SendResult.Unavailable,
            )
            val pendingBefore = requireNotNull(dao.outboxMessage("reply:skew-rb-1"))
            assertEquals("PENDING", pendingBefore.state)
            assertEquals(2, pendingBefore.attempts)
            assertEquals(t0 + 6_000L, pendingBefore.nextAttemptAt)

            val skewStart = t0 - 150L
            val clockStartNanos = AtomicLong(-1L)
            fun testNow(): Long {
                val started = clockStartNanos.get()
                return if (started < 0L) skewStart else skewStart + (System.nanoTime() - started) / 1_000_000L
            }

            val fake = FakeMessagingAdapter()
            val seenWork = CopyOnWriteArrayList<QueuedOperationalWork>()
            val resetFlags = CopyOnWriteArrayList<Boolean>()
            val sentAtMs = AtomicLong(-1L)
            val done = CompletableDeferred<SendResult?>()

            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { testNow() },
                processAttempt = { work ->
                    seenWork += work
                    val resetBackoff = work.attempt == 0
                    resetFlags += resetBackoff
                    val processor = OperationalMessageProcessor(
                        db = memoryDb,
                        adapter = fake,
                        enabled = { true },
                        now = { testNow() },
                        settings = settings,
                        resetBackoffOnEmpty = resetBackoff,
                    )
                    val result = processor.process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    clockStartNanos.compareAndSet(-1L, System.nanoTime())
                    if (result == SendResult.Sent) sentAtMs.set(testNow())
                    val directive = finalizeOperationalAttempt(
                        result = result,
                        work = work,
                        settings = settings,
                        canRetry = { true },
                        findPendingRetryAt = { findOperationalPendingRetryAt(memoryDb, work.batch, processor.lastCarriedOutboxId) },
                        futureSkewRetryAt = processor.futureSkewRetryAt,
                        onFutureSkewExhausted = { processor.recordFutureSkewSilence(work.batch) },
                    )
                    if (directive == null) done.complete(result)
                    directive
                },
            )
            try {
                assertTrue(dispatcher.enqueue(batch, "k-skew-rb"))
                val finalResult = withTimeout(10_000) { done.await() }

                assertEquals(SendResult.Sent, finalResult)
                assertEquals(listOf(0 to 0, 0 to 1), seenWork.map { it.attempt to it.skewAttempt })
                assertEquals(listOf(true, true), resetFlags.toList())
                assertTrue(
                    "resetBackoffOnEmpty deve zerar o backoff pendente no primeiro processamento real apos o relogio: sentAt=${sentAtMs.get()} nextAttemptAt=${pendingBefore.nextAttemptAt}",
                    sentAtMs.get() in t0 until pendingBefore.nextAttemptAt,
                )
                assertEquals("SENT", dao.outboxMessage("reply:skew-rb-1")?.state)
                assertEquals(1, fake.sent.count { it.first == chat })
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

    @Test(timeout = 30_000)
    fun `scheduleRetry allows FUTURE_SKEW_BUFFER_MS above MAX_RETRY_DELAY_MS only for futureSkew directives`() = runBlocking {
        val fakeClock = AtomicLong(100_000L)
        val chatNormalExact = "wa:" + "1".repeat(64)
        val chatNormalOver = "wa:" + "2".repeat(64)
        val chatSkewExact = "wa:" + "3".repeat(64)
        val chatSkewOver = "wa:" + "4".repeat(64)
        val directives = mapOf(
            chatNormalExact to RetryDirective(fakeClock.get() + OperationalEventDispatcher.MAX_RETRY_DELAY_MS),
            chatNormalOver to RetryDirective(fakeClock.get() + 60_000L),
            chatSkewExact to RetryDirective(
                fakeClock.get() + OperationalEventDispatcher.MAX_RETRY_DELAY_MS + OperationalMessageProcessor.FUTURE_SKEW_BUFFER_MS,
                futureSkew = true,
            ),
            chatSkewOver to RetryDirective(fakeClock.get() + 60_000L, futureSkew = true),
        )
        val recordedTimeouts = CopyOnWriteArrayList<Long>()
        val retriedWork = CopyOnWriteArrayList<QueuedOperationalWork>()
        val done = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            keepAwake = { timeoutMs, _ -> recordedTimeouts += timeoutMs },
            processAttempt = { work ->
                if (work.attempt == 0 && work.skewAttempt == 0) {
                    directives.getValue(work.batch.identityHash)
                } else {
                    retriedWork += work
                    done.send(work)
                    null
                }
            },
        )
        try {
            for (chat in listOf(chatNormalExact, chatNormalOver, chatSkewExact, chatSkewOver)) {
                assertTrue(
                    dispatcher.enqueue(
                        OperationalBatch(
                            identityHash = chat,
                            identitySource = OperationalIdentitySource.SHORTCUT,
                            displayLabel = "Cliente",
                            events = listOf(OperationalEvent("ev-$chat", "oi", fakeClock.get(), own = false)),
                        ),
                        "k-$chat",
                    ),
                )
                withTimeout(10_000) { done.receive() }
            }

            assertEquals(4, recordedTimeouts.size)
            val normalExact = recordedTimeouts[0]
            val normalOver = recordedTimeouts[1]
            val skewExact = recordedTimeouts[2]
            val skewOver = recordedTimeouts[3]
            assertEquals("diretiva normal deve manter o teto MAX_RETRY_DELAY_MS", normalExact, normalOver)
            assertEquals(
                "diretiva futureSkew nao pode cortar FUTURE_SKEW_BUFFER_MS acima de MAX_RETRY_DELAY_MS",
                OperationalMessageProcessor.FUTURE_SKEW_BUFFER_MS,
                skewExact - normalExact,
            )
            assertEquals(
                "diretiva futureSkew deve ter teto MAX_RETRY_DELAY_MS + FUTURE_SKEW_BUFFER_MS",
                skewExact,
                skewOver,
            )
            assertEquals(
                listOf(1 to 0, 1 to 0, 0 to 1, 0 to 1),
                retriedWork.map { it.attempt to it.skewAttempt },
            )
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    // ---------- Caca A, achado 2: bandeja ilegivel por um instante nao pode deixar a resposta parada ----------

    @Test(timeout = 60_000)
    fun `caca A2 - tray unreadable for a moment after the wait is retried and the confirmation is sent`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "a2-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-a2", "João Silva", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("João Silva").setKey("peer-a2").build()
            val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply.a2"), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val confirmSbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-a2")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("1", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val confirmBatch = requireNotNull(
                OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbn.notification),
            )
            val chatId = confirmBatch.identityHash
            val confirmEventKey = confirmBatch.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "João Silva", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-a2"))
            assertTrue(bindings.resume(chatId, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                val stepBatch = OperationalBatch(
                    identityHash = chatId,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "João Silva",
                    events = listOf(OperationalEvent("a2-pre-$index", body, setupTime, own = false)),
                )
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(stepBatch)
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // A bandeja falha 2 leituras logo depois da espera (HyperOS religando o ouvinte) e volta ao normal, sem o
            // ouvinte cair e sem nenhuma notificacao nova do cliente.
            val failTray = AtomicBoolean(false)
            val failedReads = AtomicInteger(0)
            val firstPacing = AtomicBoolean(true)
            service.replyPacing = ReplyPacing { if (firstPacing.getAndSet(false)) failTray.set(true) }
            service.activeNotificationsProvider = {
                if (failTray.get()) {
                    if (failedReads.incrementAndGet() >= 2) failTray.set(false)
                    throw SecurityException("ouvinte indisponível")
                }
                arrayOf(confirmSbn)
            }

            service.onNotificationPosted(confirmSbn)
            withTimeout(30_000) {
                while (shadowOf(context).broadcastIntents.isEmpty()) delay(50)
            }
            delay(300)

            assertEquals("a resposta sai uma unica vez", 1, shadowOf(context).broadcastIntents.size)
            assertEquals("SENT", dao.outboxMessage("reply:$confirmEventKey")?.state)
            assertEquals(1, dao.appointments().first().count { it.status == "CONFIRMED" })
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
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

    // ---------- Caca A, achado 3 (servico): fala do dono em notificacao dispensada fica gravada no banco ----------

    @Test(timeout = 60_000)
    fun `caca A3 - owner reply in a notification dismissed before the worker arrived pauses the chat in the database`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "a3-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-a3", "João Silva", ""))
            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("João Silva").setKey("peer-a3").build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-a3")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 6_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("Pode deixar que eu atendo", now - 4_000L, self)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 4_000L,
            )
            val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = batch.identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "João Silva", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-a3"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // O dono respondeu pela notificacao e ela saiu da bandeja (dispensada) antes de o robo chegar nela.
            val tray = AtomicBoolean(true)
            service.activeNotificationsProvider = { if (tray.get()) arrayOf(sbn) else emptyArray() }
            service.operationalAttemptHandler = null
            tray.set(false)
            service.onNotificationPosted(sbn)
            withTimeout(20_000) {
                while (bindings.get(chatId)?.paused != true) delay(50)
            }
            assertTrue(bindings.get(chatId)!!.paused)
            assertTrue(shadowOf(context).broadcastIntents.isEmpty())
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

    // ---------- Caca E, achado 6: bandeja ilegivel nas 3 passadas nao pode engolir a fala do dono ----------

    @Test(timeout = 60_000)
    fun `caca E6 - tray unreadable on every attempt still records the owner speech on the last one`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "e6-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-e6", "João Silva", ""))
            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("João Silva").setKey("peer-e6").build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-e6")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 6_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("Pode deixar que eu atendo", now - 4_000L, self)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 4_000L,
            )
            val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = batch.identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "João Silva", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-e6"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // A bandeja fica ilegivel (HyperOS religando o ouvinte) nas 3 passadas: o despachante descarta o pedido de
            // nova leitura da ultima, e a fala do dono precisa ter ido ao banco ali.
            val reads = AtomicInteger(0)
            service.activeNotificationsProvider = {
                reads.incrementAndGet()
                throw SecurityException("ouvinte indisponível")
            }
            service.onNotificationPosted(sbn)
            withTimeout(30_000) {
                while (bindings.get(chatId)?.paused != true) delay(50)
            }
            assertTrue(bindings.get(chatId)!!.paused)
            assertTrue("as 3 passadas leram a bandeja: ${reads.get()}", reads.get() >= 3)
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

    // ---------- A4: bandeja ilegível entre duas confirmações ----------

    @Test(timeout = 60_000)
    fun `unreadable tray between two confirmations retries and delivers the second confirmation once when tray recovers`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "a4a-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-a4a", "Paulo Mendes", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Paulo Mendes").setKey("peer-a4a").build()
            val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply.a4a"), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val twoConfirmSbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-a4a")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("confirmar", now - 2_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("1", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, twoConfirmSbn.notification))
            val chatId = parsed.identityHash
            val firstKey = parsed.events[0].eventKey
            val secondKey = parsed.events[1].eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Paulo Mendes", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-a4a"))
            assertTrue(bindings.resume(chatId, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                val stepBatch = OperationalBatch(
                    identityHash = chatId,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Paulo Mendes",
                    events = listOf(OperationalEvent("a4a-pre-$index", body, setupTime, own = false)),
                )
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(stepBatch)
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val priorStart = now + 5 * 24 * 60 * 60_000L
            dao.insertAppointment(
                AppointmentEntity("apt-a4a", "client-a4a", "barber", "cut", priorStart, priorStart + 30 * 60_000L, "CONFIRMED"),
            )
            dao.insertEvent(InboundEventEntity(firstKey, now - 2_000L))
            dao.enqueue(OutboxEntity("reply:$firstKey", chatId, "Horário Alfa confirmado", "confirm:$firstKey|a:apt-a4a"))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // A bandeja falha logo após a 1ª confirmação sair (2 leituras) e volta para o retry entregar a 2ª.
            val failedAfterFirst = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (shadowOf(context).broadcastIntents.isNotEmpty() && failedAfterFirst.incrementAndGet() <= 2) {
                    throw SecurityException("ouvinte indisponível")
                }
                arrayOf(twoConfirmSbn)
            }

            service.onNotificationPosted(twoConfirmSbn)
            withTimeout(30_000) {
                while (shadowOf(context).broadcastIntents.size < 2 ||
                    dao.outboxMessage("reply:$secondKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            delay(300)

            assertEquals("as duas confirmações saem uma única vez cada", 2, shadowOf(context).broadcastIntents.size)
            assertEquals("SENT", dao.outboxMessage("reply:$firstKey")?.state)
            assertEquals("SENT", dao.outboxMessage("reply:$secondKey")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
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

    @Test(timeout = 60_000)
    fun `unreadable tray staying broken after first confirmation cancels second confirmation and warns owner`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "a4b-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-a4b", "Tiago Nunes", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Tiago Nunes").setKey("peer-a4b").build()
            val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply.a4b"), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val twoConfirmSbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-a4b")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("confirmar", now - 2_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("1", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, twoConfirmSbn.notification))
            val chatId = parsed.identityHash
            val firstKey = parsed.events[0].eventKey
            val secondKey = parsed.events[1].eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Tiago Nunes", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-a4b"))
            assertTrue(bindings.resume(chatId, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                val stepBatch = OperationalBatch(
                    identityHash = chatId,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Tiago Nunes",
                    events = listOf(OperationalEvent("a4b-pre-$index", body, setupTime, own = false)),
                )
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(stepBatch)
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val priorStart = now + 5 * 24 * 60 * 60_000L
            dao.insertAppointment(
                AppointmentEntity("apt-a4b", "client-a4b", "barber", "cut", priorStart, priorStart + 30 * 60_000L, "CONFIRMED"),
            )
            dao.insertEvent(InboundEventEntity(firstKey, now - 2_000L))
            dao.enqueue(OutboxEntity("reply:$firstKey", chatId, "Horário Beta confirmado", "confirm:$firstKey|a:apt-a4b"))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // A bandeja fica ilegível logo após a 1ª confirmação sair e continua assim até o fim das tentativas.
            service.activeNotificationsProvider = {
                if (shadowOf(context).broadcastIntents.isNotEmpty()) {
                    throw SecurityException("ouvinte indisponível")
                }
                arrayOf(twoConfirmSbn)
            }

            service.onNotificationPosted(twoConfirmSbn)
            withTimeout(30_000) {
                while (dao.outboxMessage("reply:$secondKey")?.state != "CANCELLED" ||
                    !settings.isConfirmationWarningRecorded("reply:$secondKey")
                ) {
                    delay(50)
                }
            }

            assertEquals("só a 1ª confirmação saiu", 1, shadowOf(context).broadcastIntents.size)
            assertEquals("SENT", dao.outboxMessage("reply:$firstKey")?.state)
            assertEquals("CANCELLED", dao.outboxMessage("reply:$secondKey")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            assertTrue("dono precisa ser avisado da 2ª confirmação não enviada", settings.isConfirmationWarningRecorded("reply:$secondKey"))
            assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("já foi gravada na agenda, mas não foi enviada") })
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

    @Test(timeout = 60_000)
    fun `notification disappearing between retries after first confirmation cancels second confirmation and warns owner once`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "a4c-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-a4c", "Bruno Farias", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Bruno Farias").setKey("peer-a4c").build()
            val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply.a4c"), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val twoConfirmSbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-a4c")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("confirmar", now - 2_000L, peer))
                            .addMessage(Notification.MessagingStyle.Message("1", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, twoConfirmSbn.notification))
            val chatId = parsed.identityHash
            val firstKey = parsed.events[0].eventKey
            val secondKey = parsed.events[1].eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Bruno Farias", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-a4c"))
            assertTrue(bindings.resume(chatId, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                val stepBatch = OperationalBatch(
                    identityHash = chatId,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Bruno Farias",
                    events = listOf(OperationalEvent("a4c-pre-$index", body, setupTime, own = false)),
                )
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(stepBatch)
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val priorStart = now + 5 * 24 * 60 * 60_000L
            dao.insertAppointment(
                AppointmentEntity("apt-a4c", "client-a4c", "barber", "cut", priorStart, priorStart + 30 * 60_000L, "CONFIRMED"),
            )
            dao.insertEvent(InboundEventEntity(firstKey, now - 2_000L))
            dao.enqueue(OutboxEntity("reply:$firstKey", chatId, "Horário Gama confirmado", "confirm:$firstKey|a:apt-a4c"))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // A 1ª confirmação sai, a bandeja falha 2 leituras (agenda retry) e volta vazia na tentativa 1 (notificação sumiu).
            val readsAfterFirst = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (shadowOf(context).broadcastIntents.isNotEmpty()) {
                    if (readsAfterFirst.incrementAndGet() <= 2) {
                        throw SecurityException("ouvinte indisponível")
                    }
                    emptyArray()
                } else {
                    arrayOf(twoConfirmSbn)
                }
            }

            service.onNotificationPosted(twoConfirmSbn)
            withTimeout(30_000) {
                while (dao.outboxMessage("reply:$secondKey")?.state != "CANCELLED" ||
                    !settings.isConfirmationWarningRecorded("reply:$secondKey")
                ) {
                    delay(50)
                }
            }
            delay(300)

            assertTrue("a nova tentativa leu a bandeja já vazia: ${readsAfterFirst.get()}", readsAfterFirst.get() >= 3)
            assertEquals("só a 1ª confirmação saiu", 1, shadowOf(context).broadcastIntents.size)
            assertEquals("SENT", dao.outboxMessage("reply:$firstKey")?.state)
            assertEquals("CANCELLED", dao.outboxMessage("reply:$secondKey")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            assertTrue(settings.isConfirmationWarningRecorded("reply:$secondKey"))
            assertEquals("aviso ao dono gravado exatamente uma vez", 1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Bruno Farias"))
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("já foi gravada na agenda, mas não foi enviada"))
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

    @Test(timeout = 60_000)
    fun `notification replaced by a newer one from the same conversation between retries does not cancel or warn falsely`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "a4d-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-a4d", "Diego Castro", ""))
            dao.saveClient(ClientEntity("client-a4e", "Lucas Prado", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            fun buildChatSbn(
                id: Int,
                shortcut: String,
                peer: Person,
                replyAction: Notification.Action,
                messages: List<Pair<String, Long>>,
            ): StatusBarNotification {
                val style = Notification.MessagingStyle(self).setGroupConversation(false)
                for ((body, at) in messages) {
                    style.addMessage(Notification.MessagingStyle.Message(body, at, peer))
                }
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .addAction(replyAction)
                        .setStyle(style)
                        .build(),
                    Process.myUserHandle(),
                    messages.last().second,
                )
            }

            suspend fun assertReplacedNotCancelled(
                clientId: String,
                clientName: String,
                shortcut: String,
                initialSbnId: Int,
                replacementSbnId: Int,
                requestCode: Int,
                actionName: String,
                priorDaysAhead: Int,
                sentinelId: Int,
                sentinelShortcut: String,
            ) {
                val peer = Person.Builder().setName(clientName).setKey("peer-$shortcut").build()
                val pending = PendingIntent.getBroadcast(context, requestCode, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
                shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
                val replyAction = Notification.Action.Builder(null, "Responder", pending)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .addRemoteInput(RemoteInput.Builder("reply").build())
                    .build()
                val twoConfirmSbn = buildChatSbn(
                    id = initialSbnId,
                    shortcut = shortcut,
                    peer = peer,
                    replyAction = replyAction,
                    messages = listOf("confirmar" to (now - 2_000L), "1" to (now - 1_000L)),
                )
                val newerSbn = buildChatSbn(
                    id = replacementSbnId,
                    shortcut = shortcut,
                    peer = peer,
                    replyAction = replyAction,
                    messages = listOf("confirmar" to (now - 2_000L), "1" to (now - 1_000L), "obrigado" to now),
                )
                val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, twoConfirmSbn.notification))
                val parsedNewer = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, newerSbn.notification))
                val chatId = parsed.identityHash
                val firstKey = parsed.events[0].eventKey
                val secondKey = parsed.events[1].eventKey
                val thanksKey = parsedNewer.events[2].eventKey

                val bindings = ConversationBindings(memoryDb)
                bindings.observe(chatId, clientName, now - 30_000L)
                assertTrue(bindings.link(chatId, clientId))
                assertTrue(bindings.resume(chatId, 0))
                val setupAdapter = FakeMessagingAdapter()
                var setupTime = now - 20_000L
                for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                    setupTime += 1_000L
                    val stepBatch = OperationalBatch(
                        identityHash = chatId,
                        identitySource = OperationalIdentitySource.SHORTCUT,
                        displayLabel = clientName,
                        events = listOf(OperationalEvent("$shortcut-pre-$index", body, setupTime, own = false)),
                    )
                    OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(stepBatch)
                }
                assertEquals("REVIEW", dao.conversation(chatId)?.step)

                val priorStart = now + priorDaysAhead * 24 * 60 * 60_000L
                dao.insertAppointment(
                    AppointmentEntity("apt-$shortcut", clientId, "barber", "cut", priorStart, priorStart + 30 * 60_000L, "CONFIRMED"),
                )
                dao.insertEvent(InboundEventEntity(firstKey, now - 2_000L))
                dao.enqueue(OutboxEntity("reply:$firstKey", chatId, "Horário $shortcut confirmado", "confirm:$firstKey|a:apt-$shortcut"))

                val readsAfterFirst = AtomicInteger(0)
                val retrySawNewer = CompletableDeferred<Unit>()
                val sentinelPosted = AtomicBoolean(false)
                val sentinelChecked = CompletableDeferred<Unit>()

                // 1ª confirmação sai, bandeja falha 2 leituras e volta já com a notificação mais nova da mesma conversa.
                service.activeNotificationsProvider = {
                    if (sentinelPosted.get()) {
                        sentinelChecked.complete(Unit)
                        arrayOf(newerSbn)
                    } else if (shadowOf(context).broadcastIntents.any { it.action == actionName }) {
                        if (readsAfterFirst.incrementAndGet() <= 2) {
                            throw SecurityException("ouvinte indisponível")
                        }
                        retrySawNewer.complete(Unit)
                        arrayOf(newerSbn)
                    } else {
                        arrayOf(twoConfirmSbn)
                    }
                }

                service.onNotificationPosted(twoConfirmSbn)
                withTimeout(30_000) { retrySawNewer.await() }

                // Sentinela na mesma fila serial garante que a tentativa 1 terminou antes de conferirmos o banco.
                val sentinelSbn = buildChatSbn(
                    id = sentinelId,
                    shortcut = sentinelShortcut,
                    peer = peer,
                    replyAction = replyAction,
                    messages = listOf("oi" to now),
                )
                sentinelPosted.set(true)
                service.onNotificationPosted(sentinelSbn)
                withTimeout(10_000) { sentinelChecked.await() }

                assertEquals("SENT", dao.outboxMessage("reply:$firstKey")?.state)
                assertEquals(
                    "notificação trocada por outra mais nova da mesma conversa não pode cancelar a 2ª confirmação",
                    "PENDING",
                    dao.outboxMessage("reply:$secondKey")?.state,
                )
                assertFalse("não pode gravar aviso falso", settings.isConfirmationWarningRecorded("reply:$secondKey"))
                assertTrue("não pode haver aviso falso: ${settings.dismissedConfirmationWarnings}", settings.dismissedConfirmationWarnings.isEmpty())

                // Quando a notificação mais nova entra na fila, a 2ª confirmação sai normalmente sem aviso.
                service.onNotificationPosted(newerSbn)
                withTimeout(30_000) {
                    while (dao.outboxMessage("reply:$secondKey")?.state != "SENT" ||
                        dao.outboxMessage("reply:$thanksKey")?.state != "SENT"
                    ) {
                        delay(50)
                    }
                }
                assertEquals("SENT", dao.outboxMessage("reply:$secondKey")?.state)
                assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
                assertFalse(settings.isConfirmationWarningRecorded("reply:$secondKey"))
                assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            }

            // Parte 1: notificação trocada com a MESMA key (id 1 -> id 1, novo balão).
            assertReplacedNotCancelled(
                clientId = "client-a4d",
                clientName = "Diego Castro",
                shortcut = "chat-a4d",
                initialSbnId = 1,
                replacementSbnId = 1,
                requestCode = 1,
                actionName = "local.test.reply.a4d",
                priorDaysAhead = 5,
                sentinelId = 91,
                sentinelShortcut = "chat-a4d-sentinel",
            )

            // Parte 2: notificação trocada com OUTRA key (id 10 -> id 11, mesma conversa).
            assertReplacedNotCancelled(
                clientId = "client-a4e",
                clientName = "Lucas Prado",
                shortcut = "chat-a4e",
                initialSbnId = 10,
                replacementSbnId = 11,
                requestCode = 2,
                actionName = "local.test.reply.a4e",
                priorDaysAhead = 6,
                sentinelId = 92,
                sentinelShortcut = "chat-a4e-sentinel",
            )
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

    // ---------- Defeito 2: notificação trocada por outra key da mesma conversa durante o pacing ----------

    @Test(timeout = 60_000)
    fun `notification replaced with another key from same conversation during pacing does not warn falsely and delivers confirmation next`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "d2-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-d2", "Fábio Costa", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Fábio Costa").setKey("peer-d2").build()
            val actionName = "local.test.reply.d2"
            val pending = PendingIntent.getBroadcast(context, 20, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            fun makeSbn(id: Int, shortcut: String, messages: List<Pair<String, Long>>): StatusBarNotification {
                val style = Notification.MessagingStyle(self).setGroupConversation(false)
                for ((body, at) in messages) {
                    style.addMessage(Notification.MessagingStyle.Message(body, at, peer))
                }
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .addAction(replyAction)
                        .setStyle(style)
                        .build(),
                    Process.myUserHandle(),
                    messages.last().second,
                )
            }

            val confirmSbn = makeSbn(20, "chat-d2", listOf("1" to (now - 1_000L)))
            val replacedSbn = makeSbn(21, "chat-d2", listOf("1" to (now - 1_000L), "obrigado" to now))
            val parsedConfirm = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbn.notification))
            val parsedReplaced = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, replacedSbn.notification))
            val chatId = parsedConfirm.identityHash
            val confirmKey = parsedConfirm.events.single().eventKey
            val thanksKey = parsedReplaced.events[1].eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Fábio Costa", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-d2"))
            assertTrue(bindings.resume(chatId, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(
                    OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, "Fábio Costa", listOf(OperationalEvent("d2-pre-$index", body, setupTime, own = false))),
                )
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val tray = AtomicReference<Array<StatusBarNotification>>(arrayOf(confirmSbn))
            val swapped = AtomicBoolean(false)
            val readsAfterSwap = AtomicInteger(0)
            val trayBackAfterSwap = CompletableDeferred<Unit>()
            val sentinelStarted = CompletableDeferred<Unit>()

            service.replyPacing = ReplyPacing {
                if (swapped.compareAndSet(false, true)) {
                    tray.set(arrayOf(replacedSbn))
                }
            }
            // Nas duas primeiras leituras depois da troca a bandeja está vazia: o WhatsApp tira a velha antes de pôr a nova.
            service.activeNotificationsProvider = {
                val count = if (swapped.get()) readsAfterSwap.incrementAndGet() else 0
                if (count >= 3) trayBackAfterSwap.complete(Unit)
                if (count >= 4) sentinelStarted.complete(Unit)
                if (count == 1 || count == 2) emptyArray() else tray.get()
            }

            service.onNotificationPosted(confirmSbn)
            withTimeout(15_000) { trayBackAfterSwap.await() }

            // Sentinela na fila serial garante que o processamento de confirmSbn terminou antes das asserções.
            service.onNotificationPosted(makeSbn(95, "chat-d2-sentinel", listOf("oi" to now)))
            withTimeout(15_000) { sentinelStarted.await() }

            assertEquals(1, dao.appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("PENDING", dao.outboxMessage("reply:$confirmKey")?.state)
            assertFalse(
                "notificação trocada por outra chave da mesma conversa durante o pacing não pode avisar falsamente",
                settings.isConfirmationWarningRecorded("reply:$confirmKey"),
            )
            assertTrue(
                "não pode haver aviso falso: ${settings.dismissedConfirmationWarnings}",
                settings.dismissedConfirmationWarnings.isEmpty(),
            )

            // A notificação nova entra na fila e some só por um instante (o WhatsApp a tirou para pôr de novo): o robô relê em 1 s,
            // também na segunda passada, e a confirmação sai normalmente sem nenhum aviso.
            val readsBlinking = AtomicInteger(0)
            service.activeNotificationsProvider = { if (readsBlinking.incrementAndGet() <= 2) emptyArray() else arrayOf(replacedSbn) }
            service.onNotificationPosted(replacedSbn)
            withTimeout(15_000) {
                while (dao.outboxMessage("reply:$confirmKey")?.state != "SENT" ||
                    dao.outboxMessage("reply:$thanksKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            assertEquals("SENT", dao.outboxMessage("reply:$confirmKey")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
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

    @Test(timeout = 60_000)
    fun `notification genuinely dismissed during pacing still records confirmation warning once`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "d2c-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-d2c", "Carla Dias", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Carla Dias").setKey("peer-d2c").build()
            val otherPeer = Person.Builder().setName("Outro").setKey("peer-d2c-other").build()
            fun makeSbn(id: Int, shortcut: String, sender: Person, body: String, at: Long): StatusBarNotification =
                StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .setStyle(
                            Notification.MessagingStyle(self)
                                .setGroupConversation(false)
                                .addMessage(Notification.MessagingStyle.Message(body, at, sender)),
                        )
                        .build(),
                    Process.myUserHandle(),
                    at,
                )

            val confirmSbn = makeSbn(22, "chat-d2-ctrl", peer, "1", now - 1_000L)
            val otherChatSbn = makeSbn(23, "chat-d2-other", otherPeer, "oi", now)
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbn.notification))
            val chatId = parsed.identityHash
            val confirmKey = parsed.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Carla Dias", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-d2c"))
            assertTrue(bindings.resume(chatId, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(
                    OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, "Carla Dias", listOf(OperationalEvent("d2c-pre-$index", body, setupTime, own = false))),
                )
            }
            assertEquals("REVIEW", dao.conversation(chatId)?.step)

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Durante a espera, a notificação desta conversa some (sobra só a de outra conversa na bandeja).
            val tray = AtomicReference<Array<StatusBarNotification>>(arrayOf(confirmSbn))
            service.replyPacing = ReplyPacing { tray.set(arrayOf(otherChatSbn)) }
            service.activeNotificationsProvider = { tray.get() }

            service.onNotificationPosted(confirmSbn)
            withTimeout(15_000) {
                while (!settings.isConfirmationWarningRecorded("reply:$confirmKey")) delay(50)
            }

            assertEquals(1, dao.appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("CANCELLED", dao.outboxMessage("reply:$confirmKey")?.state)
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Carla Dias"))
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("já foi gravada na agenda, mas não foi enviada"))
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

    // ---------- Defeito 3: lote novo (attempt 0) que substituiu confirmação PENDING cuja notificação sumiu ----------

    @Test(timeout = 60_000)
    fun `new attempt-0 batch superseding pending confirmation whose notification disappears cancels confirmation and warns owner`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "d3-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-d3a", "Rafael Lima", ""))
            dao.saveClient(ClientEntity("client-d3b", "Marina Souza", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            fun makeSbn(id: Int, shortcut: String, peer: Person, messages: List<Pair<String, Long>>): StatusBarNotification {
                val style = Notification.MessagingStyle(self).setGroupConversation(false)
                for ((body, at) in messages) {
                    style.addMessage(Notification.MessagingStyle.Message(body, at, peer))
                }
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .setStyle(style)
                        .build(),
                    Process.myUserHandle(),
                    messages.last().second,
                )
            }

            // Parte A: lote 1 grava confirmação PENDING; durante a espera, lote 2 (attempt 0) substitui na fila e a notificação some.
            val peerA = Person.Builder().setName("Rafael Lima").setKey("peer-d3a").build()
            val sbn1 = makeSbn(30, "chat-d3a", peerA, listOf("1" to (now - 1_000L)))
            val sbn2 = makeSbn(31, "chat-d3a", peerA, listOf("1" to (now - 1_000L), "obrigado" to now))
            val parsed1 = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn1.notification))
            val chatIdA = parsed1.identityHash
            val confirmKeyA = parsed1.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatIdA, "Rafael Lima", now - 30_000L)
            assertTrue(bindings.link(chatIdA, "client-d3a"))
            assertTrue(bindings.resume(chatIdA, 0))
            val setupAdapter = FakeMessagingAdapter()
            var setupTime = now - 20_000L
            for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
                setupTime += 1_000L
                OperationalMessageProcessor(memoryDb, setupAdapter, { true }, now = { setupTime }).process(
                    OperationalBatch(chatIdA, OperationalIdentitySource.SHORTCUT, "Rafael Lima", listOf(OperationalEvent("d3a-pre-$index", body, setupTime, own = false))),
                )
            }
            assertEquals("REVIEW", dao.conversation(chatIdA)?.step)

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val swapped = AtomicBoolean(false)
            val readsAfterSwap = AtomicInteger(0)
            service.replyPacing = ReplyPacing {
                if (swapped.compareAndSet(false, true)) {
                    // Lote 2 entra na fila com attempt = 0; lote 1 ainda vê sbn2 na bandeja e não avisa.
                    service.onNotificationPosted(sbn2)
                }
            }
            service.activeNotificationsProvider = {
                if (!swapped.get()) {
                    arrayOf(sbn1)
                } else if (readsAfterSwap.incrementAndGet() <= 2) {
                    arrayOf(sbn2)
                } else {
                    // Antes do worker processar lote 2 (attempt 0), a notificação sumiu da bandeja.
                    emptyArray()
                }
            }

            service.onNotificationPosted(sbn1)
            withTimeout(15_000) {
                while (dao.outboxMessage("reply:$confirmKeyA")?.state != "CANCELLED" ||
                    !settings.isConfirmationWarningRecorded("reply:$confirmKeyA")
                ) {
                    delay(50)
                }
            }

            assertEquals("CANCELLED", dao.outboxMessage("reply:$confirmKeyA")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatIdA).isEmpty())
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Rafael Lima"))

            // Parte B: lote novo (attempt 0) sem o evento da confirmação anterior nos balões, cuja notificação sumiu.
            val peerB = Person.Builder().setName("Marina Souza").setKey("peer-d3b").build()
            val sbnOnlyNew = makeSbn(32, "chat-d3b", peerB, listOf("obrigado" to now))
            val chatIdB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnOnlyNew.notification)).identityHash
            bindings.observe(chatIdB, "Marina Souza", now - 30_000L)
            assertTrue(bindings.link(chatIdB, "client-d3b"))
            assertTrue(bindings.resume(chatIdB, 0))
            val slotStart = now + 4 * 24 * 60 * 60_000L
            dao.insertAppointment(AppointmentEntity("apt-d3b", "client-d3b", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"))
            dao.insertEvent(InboundEventEntity("ev-d3b-confirm", now - 2_000L))
            dao.enqueue(OutboxEntity("reply:ev-d3b-confirm", chatIdB, "Horário confirmado", "confirm:ev-d3b-confirm|a:apt-d3b"))

            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onNotificationPosted(sbnOnlyNew)
            withTimeout(15_000) {
                while (dao.outboxMessage("reply:ev-d3b-confirm")?.state != "CANCELLED" ||
                    !settings.isConfirmationWarningRecorded("reply:ev-d3b-confirm")
                ) {
                    delay(50)
                }
            }

            assertEquals("CANCELLED", dao.outboxMessage("reply:ev-d3b-confirm")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatIdB).isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("Marina Souza") })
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

    @Test(timeout = 60_000)
    fun `ordinary new attempt-0 batch whose notification disappears without pending confirmation records no false warning`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "d3c-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-d3c", "Bruno Teles", ""))

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Bruno Teles").setKey("peer-d3c").build()
            fun makeSbn(id: Int, shortcut: String, body: String): StatusBarNotification =
                StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .setStyle(
                            Notification.MessagingStyle(self)
                                .setGroupConversation(false)
                                .addMessage(Notification.MessagingStyle.Message(body, now, peer)),
                        )
                        .build(),
                    Process.myUserHandle(),
                    now,
                )

            val ordinarySbn = makeSbn(33, "chat-d3-ctrl", "oi")
            val chatId = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ordinarySbn.notification)).identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Bruno Teles", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-d3c"))
            assertTrue(bindings.resume(chatId, 0))
            // Prompt comum PENDING (não é confirmação de horário): não pode virar aviso falso.
            dao.enqueue(OutboxEntity("reply:prompt-d3-ctrl", chatId, "Escolha o serviço", "prompt-d3-ctrl"))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val reads = AtomicInteger(0)
            val firstDone = CompletableDeferred<Unit>()
            val sentinelDone = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                val n = reads.incrementAndGet()
                if (n >= 1) firstDone.complete(Unit)
                if (n >= 2) sentinelDone.complete(Unit)
                emptyArray()
            }

            service.onNotificationPosted(ordinarySbn)
            withTimeout(15_000) { firstDone.await() }
            service.onNotificationPosted(makeSbn(96, "chat-d3-ctrl-sentinel", "oi"))
            withTimeout(15_000) { sentinelDone.await() }

            assertTrue("lote novo comum sem confirmação pendente não gera aviso falso", settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals("prompt comum permanece intacto", "PENDING", dao.outboxMessage("reply:prompt-d3-ctrl")?.state)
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

    @Test(timeout = 60_000)
    fun `prior pending confirmation is cancelled and owner warned once when tray turns unreadable after 1s wait on last retry`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "stuck-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-stuck", "Marcos Prado", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Marcos Prado").setKey("peer-stuck").build()
            val sentinelPeer = Person.Builder().setName("Sentinela").setKey("peer-stuck-sentinel").build()
            fun makeSbn(id: Int, shortcut: String, sender: Person, body: String, at: Long): StatusBarNotification =
                StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .setStyle(
                            Notification.MessagingStyle(self)
                                .setGroupConversation(false)
                                .addMessage(Notification.MessagingStyle.Message(body, at, sender)),
                        )
                        .build(),
                    Process.myUserHandle(),
                    at,
                )

            val thanksSbn = makeSbn(40, "chat-stuck", peer, "obrigado", now)
            val chatId = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, thanksSbn.notification)).identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Marcos Prado", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-stuck"))
            assertTrue(bindings.resume(chatId, 0))
            val slotStart = now + 4 * 24 * 60 * 60_000L
            dao.insertAppointment(AppointmentEntity("apt-stuck", "client-stuck", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"))
            dao.insertEvent(InboundEventEntity("ev-stuck-confirm", now - 2_000L))
            dao.enqueue(OutboxEntity("reply:ev-stuck-confirm", chatId, "Horário confirmado", "confirm:ev-stuck-confirm|a:apt-stuck"))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Leituras da bandeja: vazia (attempt 0); vazia, erro (attempt 1); vazia, erro (attempt 2).
            val reads = AtomicInteger(0)
            val fifthRead = CompletableDeferred<Unit>()
            val sentinelPosted = AtomicBoolean(false)
            val sentinelReached = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                val n = reads.incrementAndGet()
                when (n) {
                    1, 2, 4 -> emptyArray()
                    3 -> throw SecurityException("bandeja ilegível")
                    5 -> {
                        fifthRead.complete(Unit)
                        throw SecurityException("bandeja ilegível")
                    }
                    else -> {
                        if (sentinelPosted.get()) sentinelReached.complete(Unit)
                        emptyArray()
                    }
                }
            }

            service.onNotificationPosted(thanksSbn)
            withTimeout(15_000) { fifthRead.await() }
            sentinelPosted.set(true)
            service.onNotificationPosted(makeSbn(97, "chat-stuck-sentinel", sentinelPeer, "oi", now))
            withTimeout(15_000) { sentinelReached.await() }

            // A sentinela é outra conversa: pode chegar antes de o cancelamento desta terminar de gravar.
            withTimeoutOrNull(15_000) { while (dao.outboxMessage("reply:ev-stuck-confirm")?.state == "PENDING") delay(20) }
            assertEquals("CANCELLED", dao.outboxMessage("reply:ev-stuck-confirm")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            // O aviso é gravado logo depois da transação que cancela a confirmação; a sentinela pode chegar entre os dois.
            withTimeout(15_000) { while (settings.dismissedConfirmationWarnings.isEmpty()) delay(20) }
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-stuck-confirm"))
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Marcos Prado"))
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

    @Test(timeout = 60_000)
    fun `notification returning during wait with owner speech cancels nothing early and pauses without sending confirmation`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "owner-wait-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-owner-wait", "Lucas Braga", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Lucas Braga").setKey("peer-owner-wait").build()
            val sentinelPeer = Person.Builder().setName("Sentinela").setKey("peer-owner-wait-sentinel").build()
            val pending = PendingIntent.getBroadcast(context, 42, Intent("local.test.reply.owner.wait"), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            fun makeSbn(id: Int, shortcut: String, messages: List<Triple<String, Long, Person>>): StatusBarNotification {
                val style = Notification.MessagingStyle(self).setGroupConversation(false)
                for ((body, at, sender) in messages) {
                    style.addMessage(Notification.MessagingStyle.Message(body, at, sender))
                }
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .addAction(replyAction)
                        .setStyle(style)
                        .build(),
                    Process.myUserHandle(),
                    messages.last().second,
                )
            }

            val thanksSbn = makeSbn(42, "chat-owner-wait", listOf(Triple("obrigado", now - 1_000L, peer)))
            val ownerReturnedSbn = makeSbn(
                43,
                "chat-owner-wait",
                listOf(
                    Triple("obrigado", now - 1_000L, peer),
                    Triple("Já te confirmo por aqui", now - 500L, self),
                ),
            )
            val parsedThanks = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, thanksSbn.notification))
            val parsedOwner = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, ownerReturnedSbn.notification))
            val chatId = parsedThanks.identityHash
            assertEquals(chatId, parsedOwner.identityHash)
            assertTrue(parsedOwner.events.any { it.own })

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Lucas Braga", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-owner-wait"))
            assertTrue(bindings.resume(chatId, 0))
            val slotStart = now + 4 * 24 * 60 * 60_000L
            dao.insertAppointment(AppointmentEntity("apt-owner-wait", "client-owner-wait", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"))
            dao.insertEvent(InboundEventEntity("ev-owner-confirm", now - 2_000L))
            dao.enqueue(OutboxEntity("reply:ev-owner-confirm", chatId, "Horário confirmado", "confirm:ev-owner-confirm|a:apt-owner-wait"))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Leituras durante a espera de thanksSbn: vazia (attempt 0); vazia (attempt 1); 1 s depois volta a conversa com fala do dono.
            val reads = AtomicInteger(0)
            val fourthRead = CompletableDeferred<Unit>()
            val sentinelPosted = AtomicBoolean(false)
            val sentinelReached = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                val n = reads.incrementAndGet()
                if (n <= 2) {
                    emptyArray()
                } else {
                    if (n == 4) fourthRead.complete(Unit)
                    if (sentinelPosted.get()) sentinelReached.complete(Unit)
                    arrayOf(ownerReturnedSbn)
                }
            }

            service.onNotificationPosted(thanksSbn)
            withTimeout(15_000) { fourthRead.await() }
            sentinelPosted.set(true)
            service.onNotificationPosted(makeSbn(98, "chat-owner-wait-sentinel", listOf(Triple("oi", now, sentinelPeer))))
            withTimeout(15_000) { sentinelReached.await() }

            // Com outra notificação da mesma conversa na bandeja, o lote descartado não cancela nem envia nada.
            assertTrue("robô não pode responder durante a espera", shadowOf(context).broadcastIntents.isEmpty())
            assertEquals("PENDING", dao.outboxMessage("reply:ev-owner-confirm")?.state)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            // A notificação que voltou com a fala do dono entra na fila: pausa a conversa, descarta a confirmação e nada sai.
            service.activeNotificationsProvider = { arrayOf(ownerReturnedSbn) }
            service.onNotificationPosted(ownerReturnedSbn)
            withTimeout(15_000) {
                while (bindings.get(chatId)?.paused != true || dao.outboxMessage("reply:ev-owner-confirm")?.state != "CANCELLED") {
                    delay(50)
                }
            }

            assertTrue(bindings.get(chatId)?.paused == true)
            assertTrue("robô não pode responder por cima do dono", shadowOf(context).broadcastIntents.isEmpty())
            assertEquals("CANCELLED", dao.outboxMessage("reply:ev-owner-confirm")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            // O horário está marcado e o cliente não recebeu a confirmação: o dono fica sabendo (o aviso é gravado depois do banco).
            withTimeout(15_000) {
                while (settings.dismissedConfirmationWarnings.isEmpty()) delay(50)
            }
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Lucas Braga"))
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

    @Test(timeout = 60_000)
    fun `stale batch with owner speech cancels pending confirmation and warns owner once`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "stale-own-confirm-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-stale-own", "Tiago Nunes", ""))
            dao.saveClient(ClientEntity("client-stale-own-2", "Helena Costa", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peerA = Person.Builder().setName("Tiago Nunes").setKey("peer-stale-own-a").build()
            val peerB = Person.Builder().setName("Helena Costa").setKey("peer-stale-own-b").build()
            val sentinelPeer = Person.Builder().setName("Sentinela").setKey("peer-stale-own-sentinel").build()
            fun makeSbn(id: Int, shortcut: String, messages: List<Triple<String, Long, Person>>): StatusBarNotification {
                val style = Notification.MessagingStyle(self).setGroupConversation(false)
                for ((body, at, sender) in messages) {
                    style.addMessage(Notification.MessagingStyle.Message(body, at, sender))
                }
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .setStyle(style)
                        .build(),
                    Process.myUserHandle(),
                    messages.last().second,
                )
            }

            val staleOwnerSbn = makeSbn(
                51,
                "chat-stale-own-a",
                listOf(
                    Triple("obrigado", now - 1_500L, peerA),
                    Triple("Te aguardo no horário", now - 500L, self),
                ),
            )
            val chatIdA = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, staleOwnerSbn.notification)).identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatIdA, "Tiago Nunes", now - 30_000L)
            assertTrue(bindings.link(chatIdA, "client-stale-own"))
            assertTrue(bindings.resume(chatIdA, 0))
            val slotStart = now + 4 * 24 * 60 * 60_000L
            dao.insertAppointment(AppointmentEntity("apt-stale-own-a", "client-stale-own", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"))
            dao.insertEvent(InboundEventEntity("ev-stale-own-confirm-a", now - 2_000L))
            dao.enqueue(OutboxEntity("reply:ev-stale-own-confirm-a", chatIdA, "Horário confirmado", "confirm:ev-stale-own-confirm-a|a:apt-stale-own-a"))

            // Segunda conversa cuja confirmação já foi avisada antes: pausar não pode duplicar o aviso.
            val staleOwnerSbnB = makeSbn(
                52,
                "chat-stale-own-b",
                listOf(
                    Triple("valeu", now - 1_500L, peerB),
                    Triple("Combinado por aqui", now - 500L, self),
                ),
            )
            val chatIdB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, staleOwnerSbnB.notification)).identityHash
            bindings.observe(chatIdB, "Helena Costa", now - 30_000L)
            assertTrue(bindings.link(chatIdB, "client-stale-own-2"))
            assertTrue(bindings.resume(chatIdB, 0))
            dao.insertAppointment(AppointmentEntity("apt-stale-own-b", "client-stale-own-2", "barber", "cut", slotStart + 3_600_000L, slotStart + 5_400_000L, "CONFIRMED"))
            dao.insertEvent(InboundEventEntity("ev-stale-own-confirm-b", now - 2_000L))
            dao.enqueue(OutboxEntity("reply:ev-stale-own-confirm-b", chatIdB, "Horário confirmado", "confirm:ev-stale-own-confirm-b|a:apt-stale-own-b"))
            settings.recordDismissedConfirmationWarning(
                "A resposta para Helena Costa já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
                now - 1_000L,
                listOf("reply:ev-stale-own-confirm-b"),
            )

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val sentinelPosted = AtomicBoolean(false)
            val sentinelReached = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                if (sentinelPosted.get()) sentinelReached.complete(Unit)
                emptyArray()
            }

            service.onNotificationPosted(staleOwnerSbn)
            service.onNotificationPosted(staleOwnerSbnB)
            withTimeout(15_000) {
                while (bindings.get(chatIdA)?.paused != true || bindings.get(chatIdB)?.paused != true) {
                    delay(50)
                }
            }
            sentinelPosted.set(true)
            service.onNotificationPosted(makeSbn(99, "chat-stale-own-sentinel", listOf(Triple("oi", now, sentinelPeer))))
            withTimeout(15_000) { sentinelReached.await() }

            assertEquals("CANCELLED", dao.outboxMessage("reply:ev-stale-own-confirm-a")?.state)
            assertEquals("CANCELLED", dao.outboxMessage("reply:ev-stale-own-confirm-b")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatIdA).isEmpty())
            assertTrue(dao.pendingOutboxForConversation(chatIdB).isEmpty())
            assertTrue(
                "dono precisa ser avisado da confirmação cancelada pelo lote antigo com fala do dono",
                settings.isConfirmationWarningRecorded("reply:ev-stale-own-confirm-a"),
            )
            assertEquals(1, settings.dismissedConfirmationWarnings.count { it.message.contains("Tiago Nunes") })
            assertEquals(1, settings.dismissedConfirmationWarnings.count { it.message.contains("Helena Costa") })
            assertEquals(2, settings.dismissedConfirmationWarnings.size)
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

    // ---------- Releitura tardia da bandeja e exceção em matchesBatch ----------

    @Test(timeout = 60_000)
    fun `tray unreadable on all three attempts recovers on late sweep and delivers one reply`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "late1-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-late1", "Caio Ferraz", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Caio Ferraz").setKey("peer-late1").build()
            val actionName = "local.test.reply.late1"
            val pending = PendingIntent.getBroadcast(context, 61, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 61, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-late1")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Caio Ferraz", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-late1"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(80L, 160L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // As 3 leituras das tentativas normais falham; a partir da 4ª (releitura tardia), a bandeja volta.
            val reads = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (reads.incrementAndGet() <= 3) null else arrayOf(sbn)
            }

            service.onNotificationPosted(sbn)
            withTimeout(15_000) {
                while (shadowOf(context).broadcastIntents.none { it.action == actionName } ||
                    dao.outboxMessage("reply:$eventKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            delay(400)

            val sent = shadowOf(context).broadcastIntents.filter { it.action == actionName }
            assertTrue("as 3 leituras iniciais falharam antes da releitura tardia: ${reads.get()}", reads.get() >= 4)
            assertEquals("o cliente deve receber exatamente uma resposta", 1, sent.size)
            assertEquals("SENT", dao.outboxMessage("reply:$eventKey")?.state)
            assertFalse(settings.paused)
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

    @Test(timeout = 60_000)
    fun `runtime exception in matchesBatch on first read retries and delivers reply on second read`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "matches2-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-matches2", "Daniel Moura", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Daniel Moura").setKey("peer-matches2").build()
            val actionName = "local.test.reply.matches2"
            val pending = PendingIntent.getBroadcast(context, 62, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 62, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-matches2")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Daniel Moura", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-matches2"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            // Espera longa na releitura tardia garante que a resposta veio da 2ª tentativa normal (1 s), não do sweep.
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // 1ª chamada: handlePosted (enfileira); 2ª chamada: 1ª leitura em matchesBatch (lança); 3ª+: funciona.
            val serialCalls = AtomicInteger(0)
            service.profileSerialProvider = {
                if (serialCalls.incrementAndGet() == 2) throw RuntimeException("falha transitória ao ler perfil")
                7L
            }
            service.activeNotificationsProvider = { arrayOf(sbn) }

            service.onNotificationPosted(sbn)
            withTimeout(10_000) {
                while (shadowOf(context).broadcastIntents.none { it.action == actionName } ||
                    dao.outboxMessage("reply:$eventKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            delay(300)

            val sent = shadowOf(context).broadcastIntents.filter { it.action == actionName }
            assertTrue("matchesBatch deve ter tentado novamente após a exceção: ${serialCalls.get()}", serialCalls.get() >= 3)
            assertEquals("cliente deve receber uma resposta na segunda leitura", 1, sent.size)
            assertEquals("SENT", dao.outboxMessage("reply:$eventKey")?.state)
            assertFalse(settings.paused)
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

    @Test(timeout = 60_000)
    fun `owner reply before late sweep prevents robot from answering when tray recovers`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "late4-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-late4", "Eduardo Ramos", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Eduardo Ramos").setKey("peer-late4").build()
            val actionName = "local.test.reply.late4"
            val pending = PendingIntent.getBroadcast(context, 64, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            fun makeSbn(vararg messages: Notification.MessagingStyle.Message): StatusBarNotification {
                val style = Notification.MessagingStyle(self).setGroupConversation(false)
                messages.forEach { style.addMessage(it) }
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", 64, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId("chat-late4")
                        .addAction(replyAction)
                        .setStyle(style)
                        .build(),
                    Process.myUserHandle(),
                    messages.last().timestamp,
                )
            }
            val clientSbn = makeSbn(Notification.MessagingStyle.Message("oi", now - 2_000L, peer))
            val ownerRepliedSbn = makeSbn(
                Notification.MessagingStyle.Message("oi", now - 2_000L, peer),
                Notification.MessagingStyle.Message("Pode deixar que eu já te atendo", now - 1_000L, self),
            )
            val chatId = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, clientSbn.notification)).identityHash

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Eduardo Ramos", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-late4"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(80L, 160L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Bandeja falha nas 3 leituras; quando a releitura tardia lê, o dono já respondeu na conversa.
            val reads = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (reads.incrementAndGet() <= 3) null else arrayOf(ownerRepliedSbn)
            }

            service.onNotificationPosted(clientSbn)
            withTimeout(15_000) {
                while (bindings.get(chatId)?.paused != true) delay(50)
            }
            delay(400)

            val sent = shadowOf(context).broadcastIntents.filter { it.action == actionName }
            assertTrue("a releitura tardia leu a bandeja após as 3 falhas: ${reads.get()}", reads.get() >= 4)
            assertTrue("fala do dono precisa pausar a conversa", bindings.get(chatId)?.paused == true)
            assertTrue("robô não pode responder por cima do dono", sent.isEmpty())
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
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

    @Test(timeout = 60_000)
    fun `two jobs discarded for unreadable tray at the same time run only one late sweep`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "late5-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-late5a", "Gabriel Rocha", ""))
            dao.saveClient(ClientEntity("client-late5b", "Henrique Alves", ""))

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            fun makeSbn(id: Int, shortcut: String, name: String): StatusBarNotification {
                val peer = Person.Builder().setName(name).setKey("peer-$shortcut").build()
                return StatusBarNotification(
                    "com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0,
                    Notification.Builder(context, "test")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setShortcutId(shortcut)
                        .setStyle(
                            Notification.MessagingStyle(self)
                                .setGroupConversation(false)
                                .addMessage(Notification.MessagingStyle.Message("oi", now - 1_000L, peer)),
                        )
                        .build(),
                    Process.myUserHandle(),
                    now - 1_000L,
                )
            }
            val sbnA = makeSbn(65, "chat-late5a", "Gabriel Rocha")
            val sbnB = makeSbn(66, "chat-late5b", "Henrique Alves")
            val chatA = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnA.notification)).identityHash
            val chatB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnB.notification)).identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatA, "Gabriel Rocha", now - 30_000L)
            assertTrue(bindings.link(chatA, "client-late5a"))
            assertTrue(bindings.resume(chatA, 0))
            bindings.observe(chatB, "Henrique Alves", now - 30_000L)
            assertTrue(bindings.link(chatB, "client-late5b"))
            assertTrue(bindings.resume(chatB, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(800L, 800L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // 6 primeiras leituras = 3 tentativas de cada um dos 2 trabalhos; a 7ª é a releitura tardia única (encerra ao ler).
            val reads = AtomicInteger(0)
            val lateSweepHappened = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                if (reads.incrementAndGet() <= 6) {
                    null
                } else {
                    lateSweepHappened.complete(Unit)
                    emptyArray()
                }
            }

            service.onNotificationPosted(sbnA)
            service.onNotificationPosted(sbnB)
            withTimeout(15_000) { lateSweepHappened.await() }
            delay(1_500)

            assertEquals(
                "dois trabalhos descartados juntos devem disparar apenas uma releitura tardia",
                7,
                reads.get(),
            )
            assertFalse(settings.paused)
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

    @Test(timeout = 60_000)
    fun `tray unreadable between recording and send on last attempt recovers on late sweep and delivers one reply`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "late-post-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-late-post", "Felipe Duarte", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Felipe Duarte").setKey("peer-late-post").build()
            val actionName = "local.test.reply.late.post"
            val pending = PendingIntent.getBroadcast(context, 67, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 67, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-late-post")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Felipe Duarte", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-late-post"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(80L, 160L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // As duas primeiras leituras falham e gastam as tentativas rápidas; depois falha só a que acontece dentro do envio
            // (reconhecida pela pilha, não pela contagem), quando a mensagem já está gravada. A seguinte é a releitura tardia.
            val reads = AtomicInteger(0)
            val sendReadFailed = AtomicBoolean(false)
            val stateCaptured = AtomicBoolean(false)
            val inboundBeforeSweep = AtomicBoolean(false)
            val outboxStateBeforeSweep = AtomicReference<String?>(null)
            val outboxAttemptsBeforeSweep = AtomicInteger(-1)
            service.activeNotificationsProvider = {
                val n = reads.incrementAndGet()
                if (sendReadFailed.get() && stateCaptured.compareAndSet(false, true)) {
                    val sqlite = memoryDb.openHelper.writableDatabase
                    inboundBeforeSweep.set(
                        sqlite.query(
                            androidx.sqlite.db.SimpleSQLiteQuery(
                                "SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1",
                                arrayOf<Any>(eventKey),
                            ),
                        ).use { cursor -> cursor.moveToFirst() },
                    )
                    sqlite.query(
                        androidx.sqlite.db.SimpleSQLiteQuery(
                            "SELECT state, attempts FROM outbox WHERE id = ? LIMIT 1",
                            arrayOf<Any>("reply:$eventKey"),
                        ),
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            outboxStateBeforeSweep.set(cursor.getString(0))
                            outboxAttemptsBeforeSweep.set(cursor.getInt(1))
                        }
                    }
                }
                val insideSend = Throwable().stackTrace.any { it.className.contains("OperationalAndroidAdapter") }
                when {
                    n <= 2 -> null
                    insideSend && sendReadFailed.compareAndSet(false, true) -> null
                    else -> arrayOf(sbn)
                }
            }

            service.onNotificationPosted(sbn)
            withTimeout(15_000) {
                while (shadowOf(context).broadcastIntents.none { it.action == actionName } ||
                    dao.outboxMessage("reply:$eventKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            delay(400)

            val sent = shadowOf(context).broadcastIntents.filter { it.action == actionName }
            assertTrue("a mensagem já devia estar em inbound_events antes da releitura tardia", inboundBeforeSweep.get())
            assertEquals("a resposta devia estar PENDING no outbox antes da releitura tardia", "PENDING", outboxStateBeforeSweep.get())
            assertEquals("a leitura que falhou no envio devolve attempts=0 antes da releitura tardia", 0, outboxAttemptsBeforeSweep.get())
            assertTrue("a leitura dentro do envio precisa ter falhado", sendReadFailed.get())
            assertEquals("o cliente deve receber exatamente uma resposta", 1, sent.size)
            assertEquals("SENT", dao.outboxMessage("reply:$eventKey")?.state)
            assertFalse(settings.paused)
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

    @Test(timeout = 60_000)
    fun `flapping tray advances second late sweep to next delay instead of restarting from first`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "flap1-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-flap1", "Gustavo Neves", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Gustavo Neves").setKey("peer-flap1").build()
            val actionName = "local.test.reply.flap1"
            val pending = PendingIntent.getBroadcast(context, 68, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 68, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-flap1")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val chatId = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification)).identityHash
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Gustavo Neves", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-flap1"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(50L, 60_000L, 60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // 1..3: 1º esgotamento -> releitura boa na 4ª (50 ms); 5..7: 2º esgotamento -> próxima releitura parte de 60 s.
            val reads = AtomicInteger(0)
            val firstGoodSweep = CompletableDeferred<Unit>()
            val secondExhaustion = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                when (reads.incrementAndGet()) {
                    4 -> {
                        firstGoodSweep.complete(Unit)
                        arrayOf(sbn)
                    }
                    7 -> {
                        secondExhaustion.complete(Unit)
                        null
                    }
                    else -> null
                }
            }

            service.onNotificationPosted(sbn)
            withTimeout(15_000) { firstGoodSweep.await() }
            withTimeout(15_000) { secondExhaustion.await() }
            delay(400)

            assertEquals(
                "segunda releitura deve partir da espera de 60 s, sem nova leitura em pouco tempo",
                7,
                reads.get(),
            )
            assertTrue(
                "nenhuma resposta deve sair enquanto a bandeja segue oscilando",
                shadowOf(context).broadcastIntents.none { it.action == actionName },
            )
            assertFalse(settings.paused)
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

    @Test(timeout = 60_000)
    fun `flapping tray resets late sweep to first delay after more than ten minutes on service clock`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "flap2-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-flap2", "Rafael Mendes", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val fakeClock = AtomicLong(System.currentTimeMillis())
            val baseNow = fakeClock.get()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Rafael Mendes").setKey("peer-flap2").build()
            val actionName = "local.test.reply.flap2"
            val pending = PendingIntent.getBroadcast(context, 69, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 69, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-flap2")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", baseNow - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                baseNow - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Rafael Mendes", baseNow - 30_000L)
            assertTrue(bindings.link(chatId, "client-flap2"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.clock = { fakeClock.get() }
            service.elapsedClock = { fakeClock.get() }
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(50L, 60_000L, 60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // 1..3: 1º esgotamento -> 4: 1ª releitura boa (grava lastGoodSweepAt = baseNow e reenfileira);
            // 5: já depois de lastGoodSweepAt gravado, adianta o relógio em 11 min (> 10 min de memória, <= 30 min de validade);
            // 5..7: 2º esgotamento -> volta para a 1ª espera (50 ms) e recupera na 8ª leitura.
            val reads = AtomicInteger(0)
            val secondExhaustion = CompletableDeferred<Unit>()
            val secondSweepRead = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                when (reads.incrementAndGet()) {
                    1, 2, 3 -> null
                    4 -> arrayOf(sbn)
                    5 -> {
                        fakeClock.addAndGet(11 * 60_000L)
                        null
                    }
                    6 -> null
                    7 -> {
                        secondExhaustion.complete(Unit)
                        null
                    }
                    8 -> {
                        secondSweepRead.complete(Unit)
                        arrayOf(sbn)
                    }
                    else -> arrayOf(sbn)
                }
            }

            service.onNotificationPosted(sbn)
            withTimeout(15_000) { secondExhaustion.await() }
            withTimeout(5_000) { secondSweepRead.await() }
            withTimeout(5_000) {
                while (shadowOf(context).broadcastIntents.none { it.action == actionName } ||
                    dao.outboxMessage("reply:$eventKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            delay(300)

            val sent = shadowOf(context).broadcastIntents.filter { it.action == actionName }
            assertTrue("a segunda releitura deve voltar para a primeira espera (50 ms): ${reads.get()}", reads.get() >= 8)
            assertEquals("o cliente deve receber exatamente uma resposta após a segunda releitura", 1, sent.size)
            assertEquals("SENT", dao.outboxMessage("reply:$eventKey")?.state)
            assertFalse(settings.paused)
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

    private fun isFromLateTraySweep(): Boolean {
        val stack = Thread.currentThread().stackTrace
        return stack.none { it.methodName == "onListenerConnected" } &&
            stack.any { it.methodName == "readActiveNotificationsOrNull" || it.className.contains("scheduleTraySweep") }
    }

    @Test(timeout = 60_000)
    fun `flapping tray caps second late sweep at penultimate delay and delivers reply once`() = runBlocking {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "flap3-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-flap3", "Thiago Barros", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Thiago Barros").setKey("peer-flap3").build()
            val actionName = "local.test.reply.flap3"
            val pending = PendingIntent.getBroadcast(context, 70, Intent(actionName), PendingIntent.FLAG_UPDATE_CURRENT)
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", 70, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-flap3")
                    .addAction(replyAction)
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("oi", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey

            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Thiago Barros", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-flap3"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(50L, 60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Com 2 esperas (50 ms, 60 s), lastStart é a penúltima (índice 0): a 2ª releitura parte de 50 ms, não 60 s.
            val lateSweeps = AtomicInteger(0)
            val firstSweepRead = CompletableDeferred<Unit>()
            val secondSweepRead = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                if (isFromLateTraySweep()) {
                    when (lateSweeps.incrementAndGet()) {
                        1 -> {
                            firstSweepRead.complete(Unit)
                            arrayOf(sbn)
                        }
                        2 -> {
                            secondSweepRead.complete(Unit)
                            arrayOf(sbn)
                        }
                        else -> arrayOf(sbn)
                    }
                } else if (lateSweeps.get() < 2) {
                    null
                } else {
                    arrayOf(sbn)
                }
            }

            service.onNotificationPosted(sbn)
            withTimeout(15_000) { firstSweepRead.await() }
            withTimeout(15_000) { secondSweepRead.await() }
            withTimeout(5_000) {
                while (shadowOf(context).broadcastIntents.none { it.action == actionName } ||
                    dao.outboxMessage("reply:$eventKey")?.state != "SENT"
                ) {
                    delay(50)
                }
            }
            delay(300)

            val sent = shadowOf(context).broadcastIntents.filter { it.action == actionName }
            assertEquals("devem ocorrer exatamente duas releituras tardias antes da entrega", 2, lateSweeps.get())
            assertEquals("o cliente deve receber exatamente uma resposta", 1, sent.size)
            assertEquals("SENT", dao.outboxMessage("reply:$eventKey")?.state)
            assertFalse(settings.paused)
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

    // ---------- Lote C: recuo de relógio (> 50 ms) em scheduleRetry, evaluateDispatchGate e claimOutbox ----------

    @Test(timeout = 30_000)
    fun `scheduleRetry waits past a wall-clock step-back larger than 50 ms before requeueing`() = runBlocking {
        val start = 100_000L
        val retryAt = start + 120L
        val clockMs = AtomicLong(start)
        val requeuedAt = AtomicLong(-1L)
        val steppedBack = AtomicBoolean(false)
        val done = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clockMs.get() },
            keepAwake = { _, block ->
                if (steppedBack.compareAndSet(true, false)) {
                    // Recua 200 ms depois que waitMs (120 ms) já foi calculado: ao acordar, remaining = 320 ms (> 50 ms).
                    clockMs.set(start - 200L)
                }
                block()
            },
            processAttempt = { work ->
                if (work.attempt == 0) {
                    steppedBack.set(true)
                    RetryDirective(retryAt)
                } else {
                    requeuedAt.set(clockMs.get())
                    done.complete(work)
                    null
                }
            },
        )
        try {
            val chat = "wa:" + "9".repeat(64)
            assertTrue(
                dispatcher.enqueue(
                    OperationalBatch(
                        identityHash = chat,
                        identitySource = OperationalIdentitySource.SHORTCUT,
                        displayLabel = "Cliente",
                        events = listOf(OperationalEvent("ev-step-back", "oi", start, own = false)),
                    ),
                    "k-step-back",
                ),
            )
            delay(350)
            assertFalse("não pode re-enfileirar antes de now() >= retryAt mesmo com recuo > 50 ms", done.isCompleted)
            clockMs.set(retryAt)
            val retried = withTimeout(10_000) { done.await() }
            assertEquals(1, retried.attempt)
            assertTrue("deve re-enfileirar só com now() >= retryAt: ${requeuedAt.get()} < $retryAt", requeuedAt.get() >= retryAt)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `wall-clock step-back during replyPacing captures pendingBackoffRetryAt and reschedules without burning attempt`() = runBlocking {
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val prefs = context.getSharedPreferences("messaging_safety", android.content.Context.MODE_PRIVATE)
        try {
            val dao = memoryDb.dao()
            dao.saveClient(ClientEntity("client-backoff-rb", "Cliente", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("backoff-rb-day-$day", "barber", day, 0, 24 * 60))
            }
            val chat = "wa:" + "8".repeat(64)
            val t0 = System.currentTimeMillis()
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chat, "Cliente", t0 - 60_000L)
            assertTrue(bindings.link(chat, "client-backoff-rb"))
            assertTrue(bindings.resume(chat, 0))

            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent("backoff-rb-1", "oi", t0, own = false)),
            )
            val unavailable = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Unavailable("Notificação indisponível")
            }
            assertTrue(
                OperationalMessageProcessor(memoryDb, unavailable, { true }, now = { t0 }, settings = settings)
                    .process(batch) is SendResult.Unavailable,
            )
            val pending = requireNotNull(dao.outboxMessage("reply:backoff-rb-1"))
            assertEquals("PENDING", pending.state)
            assertEquals(1, pending.attempts)
            assertEquals(t0 + 1_000L, pending.nextAttemptAt)

            // Cenário 1: relógio recua durante replyPacing (evaluateDispatchGate pós-pacing devolve Defer com retryAt).
            val clock = AtomicLong(t0 + 1_000L)
            val fake = FakeMessagingAdapter()
            val pacingProcessor = OperationalMessageProcessor(
                db = memoryDb,
                adapter = fake,
                enabled = { true },
                now = { clock.get() },
                settings = settings,
                replyPacing = ReplyPacing { clock.set(t0 + 500L) },
                resetBackoffOnEmpty = false,
            )
            val deferredResult = pacingProcessor.process(batch)
            assertNull(deferredResult)
            assertEquals(t0 + 1_000L, pacingProcessor.pendingBackoffRetryAt)
            assertEquals(0, prefs.getInt("op_failures", 0))
            assertEquals(0, fake.sent.size)
            assertEquals("PENDING", dao.outboxMessage("reply:backoff-rb-1")?.state)

            var skewExhausted = false
            val directive = finalizeOperationalAttempt(
                result = deferredResult,
                work = QueuedOperationalWork(batch, "k-backoff-rb", attempt = 1, skewAttempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { null },
                futureSkewRetryAt = pacingProcessor.futureSkewRetryAt,
                onFutureSkewExhausted = { skewExhausted = true },
                backoffRetryAt = pacingProcessor.pendingBackoffRetryAt,
            )
            assertEquals(RetryDirective(t0 + 1_000L, preserveAttempt = true), directive)
            assertFalse(skewExhausted)

            val exhaustedDirective = finalizeOperationalAttempt(
                result = deferredResult,
                work = QueuedOperationalWork(batch, "k-backoff-rb", attempt = 1, skewAttempt = OperationalEventDispatcher.MAX_SKEW_RETRIES),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { null },
                futureSkewRetryAt = pacingProcessor.futureSkewRetryAt,
                onFutureSkewExhausted = { skewExhausted = true },
                backoffRetryAt = pacingProcessor.pendingBackoffRetryAt,
            )
            assertNull("não pode entrar em loop infinito após MAX_SKEW_RETRIES", exhaustedDirective)
            assertFalse(skewExhausted)

            // Cenário 2: relógio recua dentro de deferGate (OutboxDispatcher.kt:80, antes de claimedAt em :85),
            // retornando null e exercitando OperationalMessageProcessor.kt:1670-1680.
            clock.set(t0 + 1_000L)
            val postPacing = AtomicBoolean(false)
            val enabledInTxAfterPacing = AtomicInteger(0)
            val observedNowAfterPacing = mutableListOf<Long>()
            val claimProcessor = OperationalMessageProcessor(
                db = memoryDb,
                adapter = fake,
                enabled = { true },
                now = { clock.get().also { if (postPacing.get()) observedNowAfterPacing += it } },
                settings = settings,
                replyPacing = ReplyPacing { postPacing.set(true) },
                enabledInTransaction = {
                    if (postPacing.get() && enabledInTxAfterPacing.incrementAndGet() == 2) {
                        clock.set(t0 + 500L)
                    }
                    true
                },
                resetBackoffOnEmpty = false,
            )
            assertNull(claimProcessor.process(batch))
            assertEquals(2, enabledInTxAfterPacing.get())
            assertEquals(listOf(t0 + 1_000L, t0 + 500L, t0 + 500L), observedNowAfterPacing)
            assertEquals(t0 + 1_000L, claimProcessor.pendingBackoffRetryAt)
            assertEquals(0, fake.sent.size)
            assertEquals("PENDING", dao.outboxMessage("reply:backoff-rb-1")?.state)

            // Quando o relógio alcança nextAttemptAt, a resposta sai uma única vez e limpa pendingBackoffRetryAt.
            clock.set(t0 + 1_000L)
            val sendProcessor = OperationalMessageProcessor(
                db = memoryDb,
                adapter = fake,
                enabled = { true },
                now = { clock.get() },
                settings = settings,
                resetBackoffOnEmpty = false,
            )
            assertEquals(SendResult.Sent, sendProcessor.process(batch))
            assertNull(sendProcessor.pendingBackoffRetryAt)
            assertEquals("SENT", dao.outboxMessage("reply:backoff-rb-1")?.state)
            assertEquals(1, fake.sent.size)
        } finally {
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `skew retry with attempt 0 and skewAttempt 1 preserves outbox nextAttemptAt across step-back over 10 s`() = runBlocking {
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val dao = memoryDb.dao()
            dao.saveClient(ClientEntity("client-skew-keep", "Cliente", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("skew-keep-day-$day", "barber", day, 0, 24 * 60))
            }
            val chat = "wa:" + "7".repeat(64)
            val t0 = System.currentTimeMillis()
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chat, "Cliente", t0 - 60_000L)
            assertTrue(bindings.link(chat, "client-skew-keep"))
            assertTrue(bindings.resume(chat, 0))

            val batch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Cliente",
                events = listOf(OperationalEvent("backoff-skew-1", "oi", t0, own = false)),
            )
            val unavailable = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Unavailable("Notificação indisponível")
            }
            // Falha gravada com relógio em t0 + 14 s -> nextAttemptAt = t0 + 15 s.
            assertTrue(
                OperationalMessageProcessor(memoryDb, unavailable, { true }, now = { t0 + 14_000L }, settings = settings)
                    .process(batch) is SendResult.Unavailable,
            )
            val pendingBefore = requireNotNull(dao.outboxMessage("reply:backoff-skew-1"))
            assertEquals("PENDING", pendingBefore.state)
            assertEquals(1, pendingBefore.attempts)
            assertEquals(t0 + 15_000L, pendingBefore.nextAttemptAt)

            // Relógio recua 13 s (> 10 s): reprocessamento com (attempt=0, skewAttempt=1) segue a regra de
            // WhatsAppNotificationService (work.attempt == 0 && work.skewAttempt == 0) e NAO zera nextAttemptAt.
            val work = QueuedOperationalWork(batch, "k-backoff-skew", attempt = 0, skewAttempt = 1)
            val fake = FakeMessagingAdapter()
            val retryProcessor = OperationalMessageProcessor(
                db = memoryDb,
                adapter = fake,
                enabled = { true },
                now = { t0 + 1_000L },
                settings = settings,
                resetBackoffOnEmpty = work.attempt == 0 && work.skewAttempt == 0,
            )
            val result = retryProcessor.process(batch)
            assertNull(result)
            assertEquals(t0 + 15_000L, retryProcessor.pendingBackoffRetryAt)
            assertEquals(t0 + 15_000L, dao.outboxMessage("reply:backoff-skew-1")?.nextAttemptAt)
            assertEquals("PENDING", dao.outboxMessage("reply:backoff-skew-1")?.state)
            assertEquals(0, fake.sent.size)
            val directive = finalizeOperationalAttempt(
                result = result,
                work = work,
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { null },
                futureSkewRetryAt = retryProcessor.futureSkewRetryAt,
                backoffRetryAt = retryProcessor.pendingBackoffRetryAt,
            )
            assertEquals(RetryDirective(t0 + 15_000L, preserveAttempt = true), directive)
        } finally {
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `scheduleRetry with fixed delayMs resists +60s wall jump and -60s wall step-back`() =
        runBlocking {
            val cases = listOf("salto +60s" to 60_000L, "recuo -60s" to -60_000L)
            for ((label, deltaMs) in cases) {
                val start = 200_000L
                val clockMs = AtomicLong(start)
                val observedTimeoutMs = AtomicLong(-1L)
                val done = CompletableDeferred<QueuedOperationalWork>()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val dispatcher = OperationalEventDispatcher(
                    scope = scope,
                    now = { clockMs.get() },
                    keepAwake = { timeoutMs, block ->
                        observedTimeoutMs.set(timeoutMs)
                        block()
                    },
                    processAttempt = { work ->
                        if (work.trayAttempt == 0) {
                            clockMs.set(start + deltaMs)
                            RetryDirective(
                                nextAttemptAt = start + 1_000L,
                                trayRetry = true,
                                delayMs = 1_000L,
                            )
                        } else {
                            done.complete(work)
                            null
                        }
                    },
                )
                try {
                    val startedNs = System.nanoTime()
                    val chat = "wa:" + (if (deltaMs > 0L) "a" else "b").repeat(64)
                    val key = "k-fixed-${if (deltaMs > 0L) "plus" else "minus"}"
                    assertTrue(
                        "$label: enqueue deve aceitar",
                        dispatcher.enqueue(
                            OperationalBatch(
                                identityHash = chat,
                                identitySource = OperationalIdentitySource.SHORTCUT,
                                displayLabel = "Cliente",
                                events = listOf(
                                    OperationalEvent("ev-$key", "oi", start, own = false),
                                ),
                            ),
                            key,
                        ),
                    )
                    delay(250L)
                    assertFalse(
                        "$label: delayMs=1000L nao pode colapsar antes de 250ms",
                        done.isCompleted,
                    )
                    val retried = withTimeout(4_000L) { done.await() }
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                    assertEquals("$label: trayAttempt deve avancar", 1, retried.trayAttempt)
                    assertEquals(
                        "$label: waitMs fixo deve ser 1000ms (+5000ms buffer)",
                        6_000L,
                        observedTimeoutMs.get(),
                    )
                    assertTrue(
                        "$label: espera real deve ficar >= 850ms (foi ${elapsedMs}ms)",
                        elapsedMs >= 850L,
                    )
                } finally {
                    dispatcher.stopAndJoin()
                    scope.cancel()
                }
            }
        }
}
