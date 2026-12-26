package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.AppStartup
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
import com.barberflow.licensing.DeviceCode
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class WhatsAppNotificationReliability0587Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalRoboBackground = RoboLigadoService.background
    private val originalRoboStopper = RoboLigadoService.stopper

    private val cacheFile: File get() = File(context.noBackupFilesDir, FileDispatcherCacheStore.FILE_NAME)

    @Before
    fun setUp() {
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { false }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        AppStartup.listenerRebinder = { }
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false)
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        RobotWatchdog.background = originalWatchdogBackground
        RobotWatchdog.clock = originalWatchdogClock
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        AppStartup.listenerRebinder = originalRebinder
        RoboLigadoService.background = originalRoboBackground
        RoboLigadoService.stopper = originalRoboStopper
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
        val keysDir = File(context.cacheDir, "wa0587-keys-${System.nanoTime()}").apply { mkdirs() }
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
        events: List<OperationalEvent>,
        label: String = "Cliente",
    ) = OperationalBatch(
        identityHash = chatId,
        identitySource = OperationalIdentitySource.SHORTCUT,
        displayLabel = label,
        events = events,
    )

    private fun ownerSbn(
        at: Long,
        shortcut: String,
        clientName: String,
        clientBody: String,
        ownerBody: String,
        id: Int = 1,
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName(clientName).setKey("peer-$shortcut").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(clientBody, at - 2_000L, peer))
            .addMessage(Notification.MessagingStyle.Message(ownerBody, at, self))
        val value = Notification.Builder(context, "test")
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
            value,
            Process.myUserHandle(),
            at,
        )
    }

    private suspend fun waitUntil(what: String, timeoutMs: Long = 10_000L, check: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            check(System.currentTimeMillis() < deadline) { "tempo esgotado esperando: $what" }
            delay(20)
        }
    }

    // ---------- 1) firstSeenAt + ownMemory persistidos em dispatcher_cache.v1 ----------

    @Test(timeout = 30_000)
    fun `firstSeenAt survives simulated SIGKILL even after lastAliveAt advances past 5 min and respects 30 min TTL and 512 cap`() = runBlocking {
        val t0 = 1_700_000_000_000L
        val clock = AtomicLong(t0)
        val store = FileDispatcherCacheStore.forContext(context)
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val chatId = "wa:" + "a".repeat(64)
        val msg = OperationalEvent("ev-sigkill-1", "oi", t0 - 1_000L, own = false)
        val dispatcher1 = OperationalEventDispatcher(
            scope = scope1,
            now = { clock.get() },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            assertTrue(dispatcher1.enqueue(operationalBatch(chatId, listOf(msg)), "k-1"))
            // Enche acima de 512 para validar o teto em disco; ev-sigkill-1 fica no fim por ser regravada ou checada em lote menor.
        } finally {
            dispatcher1.stopAndJoin()
            scope1.cancel()
        }
        assertTrue("dispatcher_cache.v1 deve ser gravado", cacheFile.isFile)

        // Simula lastAliveAt avançando antes da morte do processo e retorno após 10 min (> 5 min, <= 30 min).
        RobotWatchState(context, now = { clock.get() }).recordAlive(at = t0 + 4 * 60_000L, force = true)
        clock.set(t0 + 10 * 60_000L)

        val received2 = CompletableDeferred<QueuedOperationalWork>()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher2 = OperationalEventDispatcher(
            scope = scope2,
            now = { clock.get() },
            cacheStore = store,
            processAttempt = { work ->
                received2.complete(work)
                null
            },
        )
        try {
            assertTrue(dispatcher2.enqueue(operationalBatch(chatId, listOf(msg)), "k-1"))
            val work = withTimeout(5_000L) { received2.await() }
            assertEquals("firstSeenAt deve sobreviver ao SIGKILL", t0, work.receivedAt[msg.eventKey])
            assertTrue(
                "com firstSeenAt restaurado, a mensagem segue respondível mesmo após lastAliveAt avançar",
                OperationalEventAge.answerable(msg.timestamp, work.receivedAt[msg.eventKey], clock.get()),
            )
        } finally {
            dispatcher2.stopAndJoin()
            scope2.cancel()
        }

        // TTL de 30 min: após 31 min do primeiro registro, a entrada expirada não volta.
        clock.set(t0 + 31 * 60_000L)
        val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher3 = OperationalEventDispatcher(
            scope = scope3,
            now = { clock.get() },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            assertEquals("firstSeenAt acima de 30 min não deve ser restaurado", 0, dispatcher3.trackedReceipts)
        } finally {
            dispatcher3.stopAndJoin()
            scope3.cancel()
        }

        // Teto de 512 entradas em disco.
        clock.set(t0)
        val scopeCap = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherCap = OperationalEventDispatcher(
            scope = scopeCap,
            now = { clock.get() },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            val bulkEvents = (0 until 600).map { i ->
                OperationalEvent("ev-cap-$i", "msg $i", t0 - 1_000L, own = false)
            }
            assertTrue(dispatcherCap.enqueue(operationalBatch(chatId, bulkEvents), "k-cap"))
        } finally {
            dispatcherCap.stopAndJoin()
            scopeCap.cancel()
        }
        val persisted = store.read()
        assertEquals(DispatcherCacheStore.MAX_PERSISTED_RECEIPTS, persisted.firstSeenAt.size)
        assertFalse(persisted.firstSeenAt.containsKey("ev-cap-0"))
        assertTrue(persisted.firstSeenAt.containsKey("ev-cap-599"))
    }

    @Test(timeout = 30_000)
    fun `ownMemory survives SIGKILL and onListenerConnected flushes stale owner speech when notification was dismissed`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val now = System.currentTimeMillis()
        val sbn = ownerSbn(
            at = now - 2_000L,
            shortcut = "chat-own-sigkill",
            clientName = "João Silva",
            clientBody = "Quero 15h",
            ownerBody = "Deixa comigo que eu atendo",
        )
        val chatId = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification)).identityHash
        val dao = memoryDb.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity("c-own", "João Silva", ""))
        val bindings = ConversationBindings(memoryDb)
        bindings.observe(chatId, "João Silva", now - 30_000L)
        assertTrue(bindings.link(chatId, "c-own"))
        assertTrue(bindings.resume(chatId, 0))

        val controller1 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service1 = controller1.get()
            service1.databaseProvider = { memoryDb }
            service1.profileSerialProvider = { 7L }
            service1.activeNotificationsProvider = { arrayOf(sbn) }
            // Simula SIGKILL antes de o consumer gravar a fala própria no SQLite: o enqueue persiste ownMemory em disco.
            service1.operationalAttemptHandler = {
                CompletableDeferred<RetryDirective?>().await()
            }
            service1.onNotificationPosted(sbn)
            waitUntil("dispatcher_cache.v1 com fala própria") {
                FileDispatcherCacheStore.forContext(context).read().ownConversations.any { it.id == chatId }
            }
            assertFalse("SQLite ainda não foi pausado antes da reconexão", bindings.get(chatId)?.paused == true)
        } finally {
            controller1.destroy()
        }

        // Novo processo/serviço sobe e a notificação já foi dispensada da bandeja.
        val controller2 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service2 = controller2.get()
            service2.databaseProvider = { memoryDb }
            service2.profileSerialProvider = { 7L }
            service2.activeNotificationsProvider = { emptyArray() }
            service2.onListenerConnected()
            waitUntil("conversa pausada pela fala própria restaurada do disco") {
                bindings.get(chatId)?.paused == true
            }
            assertTrue(bindings.get(chatId)!!.paused)
        } finally {
            controller2.destroy()
            memoryDb.close()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `ownMemory respects 60 min TTL, 256 conversations and 25 events per conversation caps`() = runBlocking {
        val t0 = 1_700_000_000_000L
        val clock = AtomicLong(t0)
        val store = FileDispatcherCacheStore.forContext(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock.get() },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            for (c in 0 until 270) {
                val id = "wa:" + c.toString(16).padStart(64, '0')
                val events = (0 until 30).map { e ->
                    OperationalEvent("own-$c-$e", "ok $e", t0 - 1_000L + e, own = true)
                }
                assertTrue(dispatcher.enqueue(operationalBatch(id, events, "Chat $c"), "k-$c"))
            }
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
        val persisted = store.read()
        assertEquals(DispatcherCacheStore.MAX_PERSISTED_CONVERSATIONS, persisted.ownConversations.size)
        assertTrue(persisted.ownConversations.all { it.events.size == DispatcherCacheStore.MAX_PERSISTED_OWN_EVENTS })

        // TTL de 60 min: aos 61 min não restaura.
        clock.set(t0 + OperationalEventAge.OWN_OBSERVABLE_MS + 60_000L)
        val scopeAfter = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcherAfter = OperationalEventDispatcher(
            scope = scopeAfter,
            now = { clock.get() },
            cacheStore = store,
            processAttempt = { null },
        )
        try {
            assertTrue(dispatcherAfter.takeRestoredOwnToFlush(emptySet()).isEmpty())
        } finally {
            dispatcherAfter.stopAndJoin()
            scopeAfter.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `DataMaintenanceLock clears dispatcher cache on commit, preserves it on databaseUntouched, and stopRobotExtras clears without live service`() = runBlocking {
        val store = FileDispatcherCacheStore.forContext(context)
        val now = System.currentTimeMillis()
        val sbn = ownerSbn(now - 1_000L, "chat-maint", "Ana", "oi", "ja respondo")
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onNotificationPosted(sbn)
            waitUntil("cache gravado antes da manutenção") { cacheFile.isFile }

            // Falha antes de gravar (markDatabaseUntouched): preserva o cache.
            val failed = runCatching {
                DataMaintenanceLock.withMaintenance {
                    DataMaintenanceLock.markDatabaseUntouched()
                    error("falha simulada antes do commit")
                }
            }
            assertTrue(failed.isFailure)
            assertTrue("cache deve permanecer intacto com markDatabaseUntouched", cacheFile.isFile)
            assertTrue(store.read().firstSeenAt.isNotEmpty())

            // Manutenção concluída: limpa RAM e disco.
            DataMaintenanceLock.withMaintenance { }
            assertFalse("dispatcher_cache.v1 deve ser apagado no reset de manutenção", cacheFile.exists())
        } finally {
            controller.destroy()
        }

        // Sem serviço vivo, stopRobotExtras também apaga dispatcher_cache.v1.
        store.write(
            DispatcherCacheSnapshot(firstSeenAt = mapOf("k-orphan" to now)),
            store.currentClearEpoch(),
        )
        assertTrue(cacheFile.isFile)
        stopRobotExtras(context)
        assertFalse("stopRobotExtras deve apagar cache mesmo sem serviço vivo", cacheFile.exists())
    }

    // ---------- 2) trayAttempt separado + rede de segurança terminal ----------

    @Test(timeout = 30_000)
    fun `trayRetry increments trayAttempt separately without burning outbox attempt budget`() = runBlocking {
        val seen = CopyOnWriteArrayList<QueuedOperationalWork>()
        val done = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { System.currentTimeMillis() },
            processAttempt = { work ->
                seen.add(work)
                when {
                    seen.size <= 2 -> RetryDirective(System.currentTimeMillis() + 5L, trayRetry = true)
                    seen.size <= 4 -> RetryDirective(System.currentTimeMillis() + 5L)
                    else -> {
                        done.complete(Unit)
                        null
                    }
                }
            },
        )
        try {
            val chatId = "wa:" + "b".repeat(64)
            assertTrue(dispatcher.enqueue(operationalBatch(chatId, listOf(OperationalEvent("ev-t", "oi", 1_000L, own = false))), "k-t"))
            withTimeout(10_000L) { done.await() }
            assertEquals(5, seen.size)
            assertEquals(listOf(0, 1, 2, 2, 2), seen.map { it.trayAttempt })
            assertEquals(listOf(0, 0, 0, 1, 2), seen.map { it.attempt })
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `terminal safety net cancels orphan PENDING confirmation and warns owner when Unavailable ends without retry`() = runBlocking {
        val keysDir = activateDevice()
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
            dao.saveClient(ClientEntity("c-orphan", "Carlos", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            for (day in 1..7) dao.saveWorkingHours(WorkingHoursEntity("d-$day", "barber", day, 0, 24 * 60))

            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Carlos").setKey("peer-orphan").build()
            // Sem RemoteInput/PendingIntent válido -> envio devolve Unavailable sem consumir attempts até 3.
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                1,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-orphan")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("confirmar", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey
            val outboxId = "reply:$eventKey"
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Carlos", now - 30_000L)
            assertTrue(bindings.link(chatId, "c-orphan"))
            assertTrue(bindings.resume(chatId, 0))
            dao.insertAppointment(
                AppointmentEntity("apt-orphan", "c-orphan", "barber", "cut", now + 86_400_000L, now + 88_200_000L, "CONFIRMED"),
            )
            // Confirmação já gravada como PENDING com attempts = 0 e evento inbound já registrado para focar na entrega.
            dao.insertEvent(InboundEventEntity(eventKey, now - 1_000L))
            dao.enqueue(
                OutboxEntity(
                    id = outboxId,
                    conversationId = chatId,
                    body = "Horário confirmado!",
                    deduplicationKey = "confirm:orphan-1:apt:apt-orphan",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )
            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Força uma leitura de bandeja ilegível no início e depois bandeja legível sem replyAction:
            // com `trayAttempt` separado, o outbox ainda alcança attempts == 3 / FAILED com aviso ao dono
            // (sem o conserto ficaria preso em PENDING com attempts == 2).
            val reads = AtomicInteger(0)
            service.activeNotificationsProvider = {
                if (reads.incrementAndGet() == 1) throw SecurityException("oscilacao") else arrayOf(sbn)
            }
            service.onNotificationPosted(sbn)

            waitUntil("confirmação encerrada sem ficar órfã em PENDING", timeoutMs = 20_000L) {
                dao.outboxMessage(outboxId)?.state in setOf("FAILED", "CANCELLED")
            }
            val row = requireNotNull(dao.outboxMessage(outboxId))
            assertEquals("estado final deve ser FAILED após 3 tentativas reais", "FAILED", row.state)
            assertEquals("trayUnreadable não pode queimar tentativa do outbox", 3, row.attempts)
            assertTrue("dono deve ser avisado", settings.dismissedConfirmationWarnings.isNotEmpty())
        } finally {
            controller.destroy()
            memoryDb.close()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `terminal safety net cancels orphan PENDING confirmation when Unavailable ends with directive null`() = runBlocking {
        val keysDir = activateDevice()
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
            dao.saveClient(ClientEntity("c-net", "Davi", ""))
            val now = System.currentTimeMillis()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Davi").setKey("peer-net").build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                2,
                null,
                0,
                0,
                0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-net")
                    .setStyle(
                        Notification.MessagingStyle(self)
                            .setGroupConversation(false)
                            .addMessage(Notification.MessagingStyle.Message("confirmar", now - 1_000L, peer)),
                    )
                    .build(),
                Process.myUserHandle(),
                now - 1_000L,
            )
            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
            val chatId = parsed.identityHash
            val eventKey = parsed.events.single().eventKey
            val outboxId = "reply:$eventKey"
            val bindings = ConversationBindings(memoryDb)
            bindings.observe(chatId, "Davi", now - 30_000L)
            assertTrue(bindings.link(chatId, "c-net"))
            assertTrue(bindings.resume(chatId, 0))
            dao.insertEvent(InboundEventEntity(eventKey, now - 1_000L))
            dao.enqueue(
                OutboxEntity(
                    id = outboxId,
                    conversationId = chatId,
                    body = "Confirmado!",
                    deduplicationKey = "confirm:net-1",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )
            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            // Pausa exatamente quando a linha já está reivindicada (UNCERTAIN) dentro de adapter.send:
            // finalizeOperationalAttempt devolve directive = null com Unavailable (não-cota) e listenerConnected == true,
            // deixando attempts == 1 < 3; a rede de segurança cancela e avisa o dono.
            service.activeNotificationsProvider = {
                val claimed = memoryDb.openHelper.readableDatabase
                    .query("SELECT state FROM outbox WHERE id = ?", arrayOf<Any>(outboxId))
                    .use { cursor -> cursor.moveToFirst() && cursor.getString(0) == "UNCERTAIN" }
                if (claimed) {
                    settings.paused = true
                }
                arrayOf(sbn)
            }
            service.onNotificationPosted(sbn)

            waitUntil("rede de segurança cancelar confirmação órfã") {
                dao.outboxMessage(outboxId)?.state == "CANCELLED"
            }
            val row = requireNotNull(dao.outboxMessage(outboxId))
            assertEquals("CANCELLED", row.state)
            assertTrue("confirmação cancelada antes de esgotar 3 tentativas", row.attempts < 3)
            assertTrue("dono deve ser avisado", settings.dismissedConfirmationWarnings.isNotEmpty())
        } finally {
            controller.destroy()
            memoryDb.close()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 3) Reentrega idêntica não reseta attempt/backoff ----------

    @Test(timeout = 30_000)
    fun `identical redelivery during pendingRetries and inFlight is a no-op while changed snapshot still resets attempt`() = runBlocking {
        val chatId = "wa:" + "c".repeat(64)
        val batch1 = operationalBatch(chatId, listOf(OperationalEvent("ev-redeliv-1", "oi", 1_000L, own = false)))
        val batch2 = operationalBatch(chatId, listOf(OperationalEvent("ev-redeliv-2", "novo", 2_000L, own = false)))
        val attemptsSeen = CopyOnWriteArrayList<Pair<String, Int>>()
        val inFlightEntered = CompletableDeferred<Unit>()
        val releaseInFlight = CompletableDeferred<Unit>()
        val retryFinished = CompletableDeferred<Unit>()
        val changedSeen = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { System.currentTimeMillis() },
            processAttempt = { work ->
                attemptsSeen.add(work.batch.events.first().eventKey to work.attempt)
                when {
                    work.batch == batch1 && work.attempt == 0 -> {
                        inFlightEntered.complete(Unit)
                        releaseInFlight.await()
                        RetryDirective(System.currentTimeMillis() + 250L)
                    }
                    work.batch == batch1 && work.attempt == 1 -> {
                        retryFinished.complete(Unit)
                        null
                    }
                    else -> {
                        changedSeen.complete(work)
                        null
                    }
                }
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch1, "k-same"))
            withTimeout(5_000L) { inFlightEntered.await() }
            // Reentrega idêntica durante inFlight: no-op (não marca superseded e não entra em waiting).
            assertTrue(dispatcher.enqueue(batch1, "k-same"))
            assertEquals(0, dispatcher.pendingConversations)

            releaseInFlight.complete(Unit)
            // Espera entrar em pendingRetries e reentrega de novo: no-op (não cancela timer nem zera attempt = 1).
            delay(40)
            assertTrue(dispatcher.enqueue(batch1, "k-same"))
            withTimeout(5_000L) { retryFinished.await() }
            assertEquals(listOf("ev-redeliv-1" to 0, "ev-redeliv-1" to 1), attemptsSeen.toList())

            // Controle negativo: snapshot novo continua sendo aceito com attempt = 0.
            assertTrue(dispatcher.enqueue(batch2, "k-same"))
            val newer = withTimeout(5_000L) { changedSeen.await() }
            assertEquals(0, newer.attempt)
            assertEquals("ev-redeliv-2", newer.batch.events.single().eventKey)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    // ---------- 4) Callbacks fora da Main thread ----------

    @Test(timeout = 30_000)
    fun `default background keeps onListenerConnected and onNotificationPosted non-blocking while operationalLock is held`() {
        WhatsAppNotificationService.background = originalListenerBackground
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            settings.underOperationalLock {
                lockHeld.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }.apply { start() }
        assertTrue(lockHeld.await(5, TimeUnit.SECONDS))

        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { emptyArray() }
            val sbn = ownerSbn(System.currentTimeMillis() - 1_000L, "chat-async", "Bia", "oi", "ja vou")

            val startConnect = System.nanoTime()
            service.onListenerConnected()
            val connectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startConnect)
            assertTrue("onListenerConnected não deve bloquear em operationalLock (levou ${connectMs}ms)", connectMs < 1_000L)
            assertTrue("listenerConnected já fica true na chamada", settings.listenerConnected)

            val startPosted = System.nanoTime()
            service.onNotificationPosted(sbn)
            val postedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startPosted)
            assertTrue("onNotificationPosted não deve bloquear (levou ${postedMs}ms)", postedMs < 1_000L)
        } finally {
            releaseLock.countDown()
            holder.join(5_000L)
            controller.destroy()
        }
    }

    @Test(timeout = 30_000)
    fun `onNotificationPosted runs handlePosted before recordAliveSignal`() {
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val handlePostedRanFirst = AtomicBoolean(false)
        val handlePostedObserved = AtomicBoolean(false)
        val aliveFired = AtomicBoolean(false)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "listener_last_alive_at") {
                aliveFired.set(true)
                handlePostedObserved.set(handlePostedRanFirst.get())
            }
        }
        watchPrefs.registerOnSharedPreferenceChangeListener(listener)
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = {
                assertFalse("recordAliveSignal não pode rodar antes de handlePosted", aliveFired.get())
                handlePostedRanFirst.set(true)
                7L
            }
            service.activeNotificationsProvider = { emptyArray() }
            val sbn = ownerSbn(System.currentTimeMillis() - 1_000L, "chat-order", "Leo", "oi", "estou vendo")
            service.operationalAttemptHandler = { null }
            service.onNotificationPosted(sbn)
            assertTrue("handlePosted deve executar antes de recordAliveSignal", handlePostedRanFirst.get())
            assertTrue("recordAliveSignal deve gravar lastAliveAt", aliveFired.get())
            assertTrue("lastAliveAt só deve ser gravado depois de handlePosted", handlePostedObserved.get())
        } finally {
            watchPrefs.unregisterOnSharedPreferenceChangeListener(listener)
            controller.destroy()
        }
    }

    // ---------- 5) disconnectedStrikes atômico + KeepAlive.reconcile em 2 fases ----------

    @Test(timeout = 30_000)
    fun `disconnectedStrikes atomic helpers never overwrite a concurrent reconnect with strike 1`() {
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        state.disconnectedStrikes = 2

        settings.setListenerConnected(true)
        assertEquals(0, state.recordDisconnectedStrike(countsAsRound = true) { !settings.listenerConnected })
        assertEquals(0, state.disconnectedStrikes)

        state.disconnectedStrikes = 0
        assertFalse(state.setDisconnectedStrikeIf(1) { !settings.listenerConnected })
        assertEquals(0, state.disconnectedStrikes)

        settings.setListenerConnected(false)
        assertEquals(0, state.recordDisconnectedStrike(countsAsRound = true) { !settings.listenerConnected })
        assertEquals(1, state.disconnectedStrikes)
        assertTrue(state.setDisconnectedStrikeIf(1) { !settings.listenerConnected })
        assertEquals(1, state.disconnectedStrikes)
    }

    @Test(timeout = 30_000)
    fun `KeepAlive reconcile runs phase 1 outside startStopLock, rechecks state in phase 2, and recordLicenseStopped respects operationalEnabled`() {
        val settings = MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
        }
        val state = RobotWatchState(context)
        KeepAlive.enabled = { true }
        val starts = CopyOnWriteArrayList<Intent>()
        KeepAlive.starter = { _, intent -> starts.add(intent) }

        val enteredLicenseRead = CountDownLatch(1)
        val allowLicenseFinish = CountDownLatch(1)
        robotLicenseProvider = {
            enteredLicenseRead.countDown()
            assertTrue(allowLicenseFinish.await(5, TimeUnit.SECONDS))
            true
        }

        val reconcileThread = Thread { KeepAlive.reconcile(context) }.apply { start() }
        assertTrue(enteredLicenseRead.await(5, TimeUnit.SECONDS))

        // Prova que startStopLock NÃO está retido durante a leitura de licença (Fase 1).
        val pendingChecked = AtomicBoolean(false)
        val probe = Thread {
            KeepAlive.isStartPending()
            pendingChecked.set(true)
        }.apply { start() }
        probe.join(2_000L)
        assertTrue("KeepAlive.isStartPending() não pode bloquear durante leitura de licença", pendingChecked.get())

        // A dona pausa o robô enquanto readRobotLicenseStatus ainda não terminou: Fase 2 deve re-ler e não chamar start().
        settings.paused = true
        allowLicenseFinish.countDown()
        reconcileThread.join(5_000L)
        assertTrue("Fase 2 deve enxergar pausa feita durante Fase 1 e não iniciar o serviço", starts.isEmpty())

        // recordLicenseStopped grava as duas marcas e ignora quando operationalEnabled == false.
        state.keepAliveStoppedForLicense = false
        state.keepAliveStoppedForUnconfirmedClock = false
        KeepAlive.recordLicenseStopped(context, unconfirmedClock = true)
        assertTrue(state.keepAliveStoppedForLicense)
        assertTrue(state.keepAliveStoppedForUnconfirmedClock)

        state.keepAliveStoppedForLicense = false
        state.keepAliveStoppedForUnconfirmedClock = false
        settings.operationalEnabled = false
        KeepAlive.recordLicenseStopped(context, unconfirmedClock = true)
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStoppedForUnconfirmedClock)
    }
}
