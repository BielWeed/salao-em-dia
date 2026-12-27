package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.horaCurta
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OperationalPendingIntentShadow::class])
class ClockGuardas0594Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application get() = context as Application
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val chat = "wa:" + "a".repeat(64)
    private val originalListenerBackground = WhatsAppNotificationService.background
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        WhatsAppNotificationService.background = { it.run() }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.cancelAll()
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        BarberRequestThrottle(context).clear()
        notifications.cancelAll()
        db.close()
    }

    // ---------- HumanWaiting ----------

    @Test
    fun `HumanWaiting plan blocks reminder when notice timestamp is negative`() {
        val negativeRow = OutboxEntity(
            id = "h-neg",
            conversationId = chat,
            body = "aviso",
            deduplicationKey = HumanWaiting.handoffKey(chat, -10_000_000L, "e1"),
            state = "SENT",
            attempts = 1,
        )
        assertFalse(HumanWaiting.plan(listOf(negativeRow), chat, 0L).reminderDue)

        val minRow = OutboxEntity(
            id = "h-min",
            conversationId = chat,
            body = "aviso",
            deduplicationKey = HumanWaiting.handoffKey(chat, Long.MIN_VALUE, "e2"),
            state = "SENT",
            attempts = 1,
        )
        assertFalse(HumanWaiting.plan(listOf(minRow), chat, -1L).reminderDue)
    }

    @Test
    fun `HumanWaiting plan blocks reminder on future notice timestamp including Long MAX_VALUE overflow`() {
        val maxRow = OutboxEntity(
            id = "h-max",
            conversationId = chat,
            body = "aviso",
            deduplicationKey = HumanWaiting.handoffKey(chat, Long.MAX_VALUE, "e1"),
            state = "SENT",
            attempts = 1,
        )
        assertFalse(HumanWaiting.plan(listOf(maxRow), chat, -1_000L).reminderDue)
        assertFalse(HumanWaiting.plan(listOf(maxRow), chat, 0L).reminderDue)

        val aheadRow = OutboxEntity(
            id = "h-ahead",
            conversationId = chat,
            body = "aviso",
            deduplicationKey = HumanWaiting.handoffKey(chat, 10_000L, "e2"),
            state = "SENT",
            attempts = 1,
        )
        assertFalse(HumanWaiting.plan(listOf(aheadRow), chat, 9_999L).reminderDue)
    }

    @Test
    fun `HumanWaiting plan opens reminder at exact interval boundary and keeps zero timestamp valid`() {
        val zeroRow = OutboxEntity(
            id = "h-zero",
            conversationId = chat,
            body = "aviso",
            deduplicationKey = HumanWaiting.handoffKey(chat, 0L, "e1"),
            state = "SENT",
            attempts = 1,
        )
        assertFalse(HumanWaiting.plan(listOf(zeroRow), chat, HumanWaiting.REMINDER_INTERVAL_MS - 1L).reminderDue)
        assertTrue(HumanWaiting.plan(listOf(zeroRow), chat, HumanWaiting.REMINDER_INTERVAL_MS).reminderDue)

        val normalRow = OutboxEntity(
            id = "h-norm",
            conversationId = chat,
            body = "aviso",
            deduplicationKey = HumanWaiting.handoffKey(chat, 5_000L, "e2"),
            state = "SENT",
            attempts = 1,
        )
        assertTrue(HumanWaiting.plan(listOf(normalRow), chat, 5_000L + HumanWaiting.REMINDER_INTERVAL_MS).reminderDue)
    }

    // ---------- PersistentConversationCoordinator ----------

    private suspend fun seedAskName(clientId: String, updatedAt: Long, bookingKey: String = "bk-keep") {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false))
        dao.saveClient(ClientEntity(id = clientId, name = "Cliente", phone = "", nameConfirmed = false))
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = clientId,
                step = "ASK_NAME",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = updatedAt,
                bookingKey = bookingKey,
            ),
        )
    }

    @Test
    fun `coordinator does not time out session when updatedAt is negative`() {
        runBlocking {
            seedAskName("c-neg", updatedAt = -10_000_000L)
            val coordinator = PersistentConversationCoordinator(db, pauseGate = { false })
            val result = coordinator.process(
                eventId = "ev-neg",
                conversationId = chat,
                clientId = "c-neg",
                text = "Maria Silva",
                now = 0L,
            )
            assertEquals(Step.SERVICE, result.session.step)
            assertTrue(requireNotNull(db.dao().client("c-neg")).nameConfirmed)
            assertEquals("bk-keep", db.dao().conversation(chat)?.bookingKey)
        }
    }

    @Test
    fun `coordinator does not time out session when updatedAt is Long MIN_VALUE and now is negative`() {
        runBlocking {
            seedAskName("c-min", updatedAt = Long.MIN_VALUE)
            val coordinator = PersistentConversationCoordinator(db, pauseGate = { false })
            val result = coordinator.process(
                eventId = "ev-min",
                conversationId = chat,
                clientId = "c-min",
                text = "Maria Silva",
                now = -1L,
            )
            assertEquals(Step.SERVICE, result.session.step)
            assertTrue(requireNotNull(db.dao().client("c-min")).nameConfirmed)
            assertEquals("bk-keep", db.dao().conversation(chat)?.bookingKey)
        }
    }

    @Test
    fun `coordinator does not time out session when updatedAt is Long MAX_VALUE and now is negative`() {
        runBlocking {
            seedAskName("c-max", updatedAt = Long.MAX_VALUE)
            val coordinator = PersistentConversationCoordinator(db, pauseGate = { false })
            val result = coordinator.process(
                eventId = "ev-max",
                conversationId = chat,
                clientId = "c-max",
                text = "Maria Silva",
                now = -1_000L,
            )
            assertEquals(Step.SERVICE, result.session.step)
            assertTrue(requireNotNull(db.dao().client("c-max")).nameConfirmed)
            assertEquals("bk-keep", db.dao().conversation(chat)?.bookingKey)
        }
    }

    @Test
    fun `coordinator times out strictly after timeoutMinutes and not on exact boundary`() {
        runBlocking {
            val timeoutMs = 30 * 60_000L
            seedAskName("c-bound", updatedAt = 10_000L, bookingKey = "bk-bound")
            val coordinator = PersistentConversationCoordinator(db, pauseGate = { false })
            val atBoundary = coordinator.process(
                eventId = "ev-bound",
                conversationId = chat,
                clientId = "c-bound",
                text = "Maria Silva",
                now = 10_000L + timeoutMs,
            )
            assertEquals(Step.SERVICE, atBoundary.session.step)
            assertTrue(requireNotNull(db.dao().client("c-bound")).nameConfirmed)
            assertEquals("bk-bound", db.dao().conversation(chat)?.bookingKey)

            db.dao().saveClient(ClientEntity(id = "c-exp", name = "Cliente", phone = "", nameConfirmed = false))
            db.dao().saveConversation(
                ConversationSessionEntity(
                    conversationId = chat,
                    clientId = "c-exp",
                    step = "ASK_NAME",
                    service = null,
                    professional = null,
                    date = null,
                    time = null,
                    paused = false,
                    updatedAt = 10_000L,
                    bookingKey = "bk-exp",
                ),
            )
            val afterBoundary = coordinator.process(
                eventId = "ev-exp",
                conversationId = chat,
                clientId = "c-exp",
                text = "Maria Silva",
                now = 10_000L + timeoutMs + 1L,
            )
            assertEquals(Step.ASK_NAME, afterBoundary.session.step)
            assertFalse(requireNotNull(db.dao().client("c-exp")).nameConfirmed)
            assertNotEquals("bk-exp", db.dao().conversation(chat)?.bookingKey)
        }
    }

    // ---------- OwnerNotices (BarberRequestThrottle & notUnderstoodReturnsAt) ----------

    @Test
    fun `BarberRequestThrottle allows negative and future stored marks without overflow`() {
        val prefs = context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE)
        val throttle = BarberRequestThrottle(context)

        prefs.edit().putLong("last_$chat", -1L).commit()
        assertTrue(throttle.allows(chat, 0L))

        prefs.edit().putLong("last_$chat", Long.MIN_VALUE).commit()
        assertTrue(throttle.allows(chat, Long.MAX_VALUE))

        prefs.edit().putLong("last_$chat", Long.MAX_VALUE).commit()
        assertTrue(throttle.allows(chat, -1_000L))

        prefs.edit().putLong("last_$chat", 50_000L).commit()
        assertTrue(throttle.allows(chat, 49_999L))
        assertFalse(throttle.allows(chat, 50_000L + BarberRequestThrottle.WINDOW_MS - 1L))
        assertTrue(throttle.allows(chat, 50_000L + BarberRequestThrottle.WINDOW_MS))
    }

    @Test
    fun `BarberRequestThrottle record prunes negative future and expired entries while keeping active entry`() {
        val prefs = context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE)
        val throttle = BarberRequestThrottle(context)
        val at = 2_000_000L
        val exactExpired = at - BarberRequestThrottle.WINDOW_MS
        prefs.edit()
            .putLong("last_neg", -5L)
            .putLong("last_future", at + 1L)
            .putLong("last_expired", exactExpired)
            .putLong("last_active", exactExpired + 1L)
            .commit()

        throttle.record("new-chat", at)

        assertFalse(prefs.contains("last_neg"))
        assertFalse(prefs.contains("last_future"))
        assertFalse(prefs.contains("last_expired"))
        assertTrue(prefs.contains("last_active"))
        assertEquals(at, prefs.getLong("last_new-chat", -1L))

        throttle.record("active", at)
        assertEquals(at, prefs.getLong("last_active", -1L))
    }

    @Test
    fun `BarberRequestThrottle record with Long MIN_VALUE and Long MAX_VALUE entries prunes cleanly`() {
        val prefs = context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE)
        val throttle = BarberRequestThrottle(context)
        prefs.edit()
            .putLong("last_min", Long.MIN_VALUE)
            .putLong("last_max", Long.MAX_VALUE)
            .commit()

        throttle.record("fresh", -1_000L)

        assertFalse(prefs.contains("last_min"))
        assertFalse(prefs.contains("last_max"))
        assertEquals(-1_000L, prefs.getLong("last_fresh", 0L))
    }

    @Test
    fun `OwnerNoticeDelivery saturates notUnderstoodReturnsAt when pausedAt is near Long MAX_VALUE`() {
        runBlocking {
            val now = 1_700_000_000_000L
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true, timezone = "UTC"))
            dao.saveClient(ClientEntity(id = "c1", name = "Ana Lima", phone = ""))
            dao.saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chat,
                    displayLabel = "Ana",
                    clientId = "c1",
                    paused = false,
                    lastSeenAt = now,
                    invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                    pausedAt = Long.MAX_VALUE - 10L,
                ),
            )
            dao.saveConversation(
                ConversationSessionEntity(
                    conversationId = chat,
                    clientId = "c1",
                    step = "HUMAN",
                    service = null,
                    professional = null,
                    date = null,
                    time = null,
                    paused = false,
                    updatedAt = now,
                    bookingKey = "bk-loop",
                ),
            )

            OwnerNoticeDelivery.deliver(
                context,
                db,
                OwnerNotice.BarberRequested(chat, at = now, robotDidNotUnderstand = true),
            )

            val notification = requireNotNull(shadowOf(notifications).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
            val expected = ClientesTextos.statusNaoEntendeuTexto(horaCurta(Long.MAX_VALUE, ZoneId.of("UTC")))
            assertEquals(expected, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        }
    }

    // ---------- ConversationBindings ----------

    @Test
    fun `pauseExpired blocks negative now against Long MAX_VALUE pausedAt and honors exact boundary`() {
        val base = MessagingBindingEntity(
            conversationId = chat,
            displayLabel = "Contato",
            clientId = "c1",
            paused = true,
            lastSeenAt = 0L,
            pausedAt = Long.MAX_VALUE,
        )
        assertFalse(pauseExpired(base, now = -1L))
        assertFalse(pauseExpired(base, now = Long.MIN_VALUE))
        assertFalse(pauseExpired(base, now = Long.MAX_VALUE))

        val maxMinusWindow = base.copy(pausedAt = Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS)
        assertFalse(pauseExpired(maxMinusWindow, now = Long.MAX_VALUE - 1L))
        assertTrue(pauseExpired(maxMinusWindow, now = Long.MAX_VALUE))
    }

    @Test
    fun `autoResumeIfExpired handles pausedAt at Long MAX_VALUE minus window without overflow`() {
        runBlocking {
            db.dao().saveClient(ClientEntity(id = "c1", name = "Ana Lima", phone = ""))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chat,
                    displayLabel = "Ana",
                    clientId = "c1",
                    paused = true,
                    lastSeenAt = 0L,
                    automationSince = 0L,
                    pausedAt = Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS,
                ),
            )
            val bindings = ConversationBindings(db)
            assertTrue(bindings.autoResumeIfExpired(chat, now = Long.MAX_VALUE))
            val updated = requireNotNull(bindings.get(chat))
            assertFalse(updated.paused)
            assertEquals(0L, updated.pausedAt)
            assertEquals((Long.MAX_VALUE / 1000L) * 1000L - 1L, updated.automationSince)
        }
    }

    @Test
    fun `nextGeneration handles Long MAX_VALUE and Long MIN_VALUE without overflow`() {
        assertEquals(Long.MAX_VALUE, nextGeneration(current = Long.MAX_VALUE, now = Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, nextGeneration(current = Long.MAX_VALUE, now = Long.MAX_VALUE - 5L))
        assertEquals(
            Long.MAX_VALUE,
            nextGeneration(current = Long.MAX_VALUE, now = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS),
        )
        assertEquals(
            Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS - 1L,
            nextGeneration(current = Long.MAX_VALUE, now = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS - 1L),
        )
        assertEquals(0L, nextGeneration(current = Long.MAX_VALUE, now = -1_000L))
        assertEquals(0L, nextGeneration(current = Long.MAX_VALUE, now = Long.MIN_VALUE))
        assertEquals(1_000L, nextGeneration(current = Long.MIN_VALUE, now = 1_000L))
        assertEquals(-500L, nextGeneration(current = Long.MIN_VALUE, now = -500L))
        assertEquals(Long.MAX_VALUE, nextGeneration(current = Long.MAX_VALUE - 1L, now = Long.MAX_VALUE - 1L))
    }

    @Test
    fun `pulledBackClockMark avoids underflow for negative and small timestamps`() {
        assertEquals(0L, pulledBackClockMark(Long.MIN_VALUE))
        assertEquals(0L, pulledBackClockMark(-100L))
        assertEquals(0L, pulledBackClockMark(0L))
        assertEquals(0L, pulledBackClockMark(1L))
        assertEquals(1L, pulledBackClockMark(2L))
        assertEquals(1L, pulledBackClockMark(OperationalEventAge.ARRIVAL_LIMIT_MS + 1L))
        assertEquals(1L, pulledBackClockMark(OperationalEventAge.ARRIVAL_LIMIT_MS + 2L))
        assertEquals(2L, pulledBackClockMark(OperationalEventAge.ARRIVAL_LIMIT_MS + 3L))
        assertEquals(Long.MAX_VALUE - OperationalEventAge.ARRIVAL_LIMIT_MS - 1L, pulledBackClockMark(Long.MAX_VALUE))
    }

    @Test
    fun `effectiveClockMark uses overflow-free future tolerance check`() {
        assertEquals(0L, effectiveClockMark(mark = Long.MAX_VALUE, now = -1_000L))
        assertEquals(0L, effectiveClockMark(mark = Long.MAX_VALUE, now = Long.MIN_VALUE))
        assertEquals(Long.MIN_VALUE, effectiveClockMark(mark = Long.MIN_VALUE, now = 1_000L))
        assertEquals(
            Long.MAX_VALUE,
            effectiveClockMark(mark = Long.MAX_VALUE, now = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS),
        )
        val justBeyond = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS - 1L
        assertEquals(pulledBackClockMark(justBeyond), effectiveClockMark(mark = Long.MAX_VALUE, now = justBeyond))
        assertEquals(1_000_000L, effectiveClockMark(mark = 1_000_000L, now = 2_000_000L))
    }

    @Test
    fun `effectiveOwnClockMark uses overflow-free future tolerance and avoids underflow`() {
        assertEquals(0L, effectiveOwnClockMark(mark = Long.MAX_VALUE, now = Long.MIN_VALUE))
        assertEquals(0L, effectiveOwnClockMark(mark = Long.MAX_VALUE, now = -1_000L))
        assertEquals(0L, effectiveOwnClockMark(mark = Long.MAX_VALUE, now = OperationalEventAge.OWN_OBSERVABLE_MS + 1L))
        assertEquals(1L, effectiveOwnClockMark(mark = Long.MAX_VALUE, now = OperationalEventAge.OWN_OBSERVABLE_MS + 2L))
        assertEquals(Long.MIN_VALUE, effectiveOwnClockMark(mark = Long.MIN_VALUE, now = 10_000_000L))
        assertEquals(
            Long.MAX_VALUE,
            effectiveOwnClockMark(mark = Long.MAX_VALUE, now = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS),
        )
        assertEquals(10_000_000L, effectiveOwnClockMark(mark = 10_000_000L, now = 10_000_000L))
    }

    // ---------- WhatsAppNotificationService.elapsedClock ----------

    private data class ServiceFixture(
        val service: WhatsAppNotificationService,
        val memoryDb: AppDatabase,
        val sbn: StatusBarNotification,
        val eventKey: String,
        val actionName: String,
        val baseNow: Long,
        val fakeClock: AtomicLong,
    )

    private suspend fun withActivatedService(
        tag: String,
        requestCode: Int,
        block: suspend (ServiceFixture) -> Unit,
    ) {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val keysDir = File(context.cacheDir, "$tag-keys-${System.nanoTime()}").apply { mkdirs() }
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
            dao.saveClient(ClientEntity("client-$tag", "Rafael Mendes", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            for (day in 1..7) {
                dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
            }

            val fakeClock = AtomicLong(System.currentTimeMillis())
            val baseNow = fakeClock.get()
            val self = Person.Builder().setName("Loja").setKey("self").build()
            val peer = Person.Builder().setName("Rafael Mendes").setKey("peer-$tag").build()
            val actionName = "local.test.reply.$tag"
            val pending = PendingIntent.getBroadcast(
                context,
                requestCode,
                Intent(actionName).setPackage("com.whatsapp.w4b"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
            val replyAction = Notification.Action.Builder(null, "Responder", pending)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build())
                .build()
            val sbn = StatusBarNotification(
                "com.whatsapp.w4b", "com.whatsapp.w4b", requestCode, null, 0, 0, 0,
                Notification.Builder(context, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setShortcutId("chat-$tag")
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
            assertTrue(bindings.link(chatId, "client-$tag"))
            assertTrue(bindings.resume(chatId, 0))

            val service = controller.get()
            service.clock = { fakeClock.get() }
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            block(ServiceFixture(service, memoryDb, sbn, eventKey, actionName, baseNow, fakeClock))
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
    fun `service lastGoodSweepAt treats elapsed zero as valid recorded sweep and keeps backoff within ten minutes`() {
        runBlocking {
            withActivatedService("cg0594-zero", 91) { fx ->
                val elapsed = AtomicLong(0L)
                fx.service.elapsedClock = { elapsed.get() }
                fx.service.reconnectSweepRetryDelaysMs = listOf(50L, 60_000L, 60_000L)

                val reads = AtomicInteger(0)
                val firstGoodSweep = CompletableDeferred<Unit>()
                val secondExhaustion = CompletableDeferred<Unit>()
                fx.service.activeNotificationsProvider = {
                    when (reads.incrementAndGet()) {
                        4 -> {
                            firstGoodSweep.complete(Unit)
                            arrayOf(fx.sbn)
                        }
                        5 -> {
                            elapsed.set(5_000L)
                            null
                        }
                        7 -> {
                            secondExhaustion.complete(Unit)
                            null
                        }
                        else -> null
                    }
                }

                fx.service.onNotificationPosted(fx.sbn)
                withTimeout(15_000) { firstGoodSweep.await() }
                withTimeout(15_000) { secondExhaustion.await() }
                delay(400)

                assertEquals(7, reads.get())
                assertTrue(shadowOf(context).broadcastIntents.none { it.action == fx.actionName })
            }
        }
    }

    @Test(timeout = 60_000)
    fun `service lastGoodSweepAt resets late sweep after ten minutes on elapsedClock even when wall clock stays fixed`() {
        runBlocking {
            withActivatedService("cg0594-adv", 92) { fx ->
                val elapsed = AtomicLong(0L)
                fx.service.elapsedClock = { elapsed.get() }
                fx.service.reconnectSweepRetryDelaysMs = listOf(50L, 60_000L, 60_000L)

                val reads = AtomicInteger(0)
                val secondExhaustion = CompletableDeferred<Unit>()
                val secondSweepRead = CompletableDeferred<Unit>()
                fx.service.activeNotificationsProvider = {
                    when (reads.incrementAndGet()) {
                        1, 2, 3 -> null
                        4 -> arrayOf(fx.sbn)
                        5 -> {
                            elapsed.set(11 * 60_000L)
                            null
                        }
                        6 -> null
                        7 -> {
                            secondExhaustion.complete(Unit)
                            null
                        }
                        8 -> {
                            secondSweepRead.complete(Unit)
                            arrayOf(fx.sbn)
                        }
                        else -> arrayOf(fx.sbn)
                    }
                }

                fx.service.onNotificationPosted(fx.sbn)
                withTimeout(15_000) { secondExhaustion.await() }
                withTimeout(5_000) { secondSweepRead.await() }
                withTimeout(5_000) {
                    while (shadowOf(context).broadcastIntents.none { it.action == fx.actionName } ||
                        fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.state != "SENT"
                    ) {
                        delay(50)
                    }
                }

                assertTrue(reads.get() >= 8)
                assertEquals(1, shadowOf(context).broadcastIntents.count { it.action == fx.actionName })
                assertEquals("SENT", fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.state)
            }
        }
    }

    @Test(timeout = 60_000)
    fun `service lastGoodSweepAt resets late sweep when elapsedClock steps backward`() {
        runBlocking {
            withActivatedService("cg0594-back", 93) { fx ->
                val elapsed = AtomicLong(500_000L)
                fx.service.elapsedClock = { elapsed.get() }
                fx.service.reconnectSweepRetryDelaysMs = listOf(50L, 60_000L, 60_000L)

                val reads = AtomicInteger(0)
                val secondExhaustion = CompletableDeferred<Unit>()
                val secondSweepRead = CompletableDeferred<Unit>()
                fx.service.activeNotificationsProvider = {
                    when (reads.incrementAndGet()) {
                        1, 2, 3 -> null
                        4 -> arrayOf(fx.sbn)
                        5 -> {
                            elapsed.set(100_000L)
                            null
                        }
                        6 -> null
                        7 -> {
                            secondExhaustion.complete(Unit)
                            null
                        }
                        8 -> {
                            secondSweepRead.complete(Unit)
                            arrayOf(fx.sbn)
                        }
                        else -> arrayOf(fx.sbn)
                    }
                }

                fx.service.onNotificationPosted(fx.sbn)
                withTimeout(15_000) { secondExhaustion.await() }
                withTimeout(5_000) { secondSweepRead.await() }
                withTimeout(5_000) {
                    while (shadowOf(context).broadcastIntents.none { it.action == fx.actionName } ||
                        fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.state != "SENT"
                    ) {
                        delay(50)
                    }
                }

                assertTrue(reads.get() >= 8)
                assertEquals(1, shadowOf(context).broadcastIntents.count { it.action == fx.actionName })
                assertEquals("SENT", fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.state)
            }
        }
    }

    @Test(timeout = 60_000)
    fun `service pacedRunner ignores backward elapsedClock jump to Long MIN_VALUE instead of extending event age`() {
        runBlocking {
            withActivatedService("cg0594-pback", 94) { fx ->
                val elapsed = AtomicLong(1_000L)
                val firstPacing = AtomicBoolean(true)
                val pacingRan = CompletableDeferred<Unit>()
                fx.service.elapsedClock = { elapsed.get() }
                fx.service.activeNotificationsProvider = { arrayOf(fx.sbn) }
                fx.service.replyPacing = ReplyPacing {
                    if (firstPacing.compareAndSet(true, false)) {
                        fx.fakeClock.set(fx.baseNow + OperationalEventAge.ANSWER_LIMIT_MS + 1_500L)
                        elapsed.set(Long.MIN_VALUE)
                        pacingRan.complete(Unit)
                    }
                }

                fx.service.onNotificationPosted(fx.sbn)
                withTimeout(15_000) { pacingRan.await() }
                withTimeout(5_000) {
                    while (fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.let {
                            it.attempts >= 1 && it.state != "UNCERTAIN"
                        } != true
                    ) {
                        delay(25)
                    }
                }

                val row = requireNotNull(fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}"))
                assertNotEquals("SENT", row.state)
                assertNotEquals("UNCERTAIN", row.state)
                assertTrue(shadowOf(context).broadcastIntents.none { it.action == fx.actionName })
            }
        }
    }

    @Test(timeout = 60_000)
    fun `service pacedRunner extends event age when elapsedClock advances during pacing`() {
        runBlocking {
            withActivatedService("cg0594-pfwd", 95) { fx ->
                val elapsed = AtomicLong(1_000L)
                val firstPacing = AtomicBoolean(true)
                val pacingRan = CompletableDeferred<Unit>()
                fx.service.elapsedClock = { elapsed.get() }
                fx.service.activeNotificationsProvider = { arrayOf(fx.sbn) }
                fx.service.replyPacing = ReplyPacing {
                    if (firstPacing.compareAndSet(true, false)) {
                        fx.fakeClock.set(fx.baseNow + OperationalEventAge.ANSWER_LIMIT_MS + 1_500L)
                        elapsed.set(5_000L)
                        pacingRan.complete(Unit)
                    }
                }

                fx.service.onNotificationPosted(fx.sbn)
                withTimeout(15_000) { pacingRan.await() }
                withTimeout(5_000) {
                    while (shadowOf(context).broadcastIntents.none { it.action == fx.actionName } ||
                        fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.state != "SENT"
                    ) {
                        delay(25)
                    }
                }

                assertEquals(1, shadowOf(context).broadcastIntents.count { it.action == fx.actionName })
                assertEquals("SENT", fx.memoryDb.dao().outboxMessage("reply:${fx.eventKey}")?.state)
            }
        }
    }
}
