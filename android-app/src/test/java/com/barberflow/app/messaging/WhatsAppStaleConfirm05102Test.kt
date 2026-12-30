package com.barberflow.app.messaging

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
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Testes de regressão do lote salao-05102-whatsapp-stale-confirm:
 * 1) Path A: notificação na bandeja que se torna estruturalmente ilegível (>25 mensagens -> parse == null,
 *    TrayNotificationLookup.Found com matchesLookup == false) antes de processor.process cancela confirmação
 *    PENDING e grava aviso ao dono sem loop infinito;
 * 2) Path B e replyPacing: após processor.process gravar confirmação PENDING, quando a bandeja passa a ter >25
 *    mensagens (Found com parse == null, sem lote mais novo esperando), a rede de segurança cancela a confirmação
 *    e grava aviso ao dono;
 * 3) Guarda de IPC transitório (BadParcelableException e RemoteException): matchesLookup continua devolvendo null
 *    com trayUnreadableSeen = true e trayRetry, sem cair no ramo == false;
 * 4) Guarda de lote mais novo / mesma conversa válida na bandeja: não cancela confirmação nem grava aviso falso.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class WhatsAppStaleConfirm05102Test {
    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)

    private val originalListenerBackground = WhatsAppNotificationService.background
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
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        MessagingSettings(context).setListenerConnected(false, persistLastKnown = false)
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
        val keysDir = File(context.cacheDir, "stale05102-keys-${System.nanoTime()}").apply { mkdirs() }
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

    private fun replyAction(requestCode: Int, actionName: String): Notification.Action {
        val pending = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(actionName),
            PendingIntent.FLAG_UPDATE_CURRENT,
        )
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        return Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build())
            .build()
    }

    private fun makeChatSbn(
        id: Int,
        shortcut: String,
        peer: Person,
        messages: List<Pair<String, Long>>,
        action: Notification.Action? = null,
    ): StatusBarNotification {
        val style = Notification.MessagingStyle(person("Loja", "self")).setGroupConversation(false)
        for ((body, at) in messages) {
            style.addMessage(Notification.MessagingStyle.Message(body, at, peer))
        }
        val builder = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
        if (action != null) builder.addAction(action)
        return StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            id,
            null,
            0,
            0,
            0,
            builder.build(),
            Process.myUserHandle(),
            messages.last().second,
        )
    }

    private fun makeOver25MessagesSbn(
        id: Int,
        shortcut: String,
        peer: Person,
        baseAt: Long,
        action: Notification.Action? = null,
    ): StatusBarNotification {
        // Notification.MessagingStyle.Builder retém no máximo 25 mensagens; anexa a 26ª direto em EXTRA_MESSAGES.
        val messages = (1..25).map { index -> "mensagem $index" to (baseAt + index) }
        val sbn = makeChatSbn(id = id, shortcut = shortcut, peer = peer, messages = messages, action = action)
        @Suppress("DEPRECATION")
        val payload = checkNotNull(sbn.notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES))
        sbn.notification.extras.putParcelableArray(Notification.EXTRA_MESSAGES, payload + payload.first())
        assertNull(
            "notificação com 26 mensagens deve retornar parse == null",
            OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification),
        )
        return sbn
    }

    private suspend fun seedReviewConversation(
        chatId: String,
        clientId: String,
        clientName: String,
        prefix: String,
        now: Long,
    ) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, clientName, ""))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        for (day in 1..7) {
            dao.saveWorkingHours(WorkingHoursEntity("day-$day", "barber", day, 0, 24 * 60))
        }
        val bindings = ConversationBindings(db)
        bindings.observe(chatId, clientName, now - 30_000L)
        assertTrue(bindings.link(chatId, clientId))
        assertTrue(bindings.resume(chatId, 0L))
        val setupAdapter = FakeMessagingAdapter()
        var setupTime = now - 20_000L
        for ((index, body) in listOf("oi", "1", "1", "1", "2", "1").withIndex()) {
            setupTime += 1_000L
            OperationalMessageProcessor(db, setupAdapter, { true }, now = { setupTime }).process(
                OperationalBatch(
                    identityHash = chatId,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = clientName,
                    events = listOf(OperationalEvent("$prefix-pre-$index", body, setupTime, own = false)),
                ),
            )
        }
        assertEquals("REVIEW", dao.conversation(chatId)?.step)
    }

    private suspend fun waitUntil(message: String, timeoutMs: Long = 15_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
        }
        assertTrue(message, predicate())
    }

    // ---------- 1) Path A: >25 mensagens (Found com parse == null) antes de processor.process ----------

    @Test(timeout = 30_000)
    fun `path A - notification exceeding 25 messages cancels pending confirmation and warns owner once without looping`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val peer = person("Renata Lima", "peer-patha")
            val sbnValid = makeChatSbn(101, "chat-patha", peer, listOf("obrigado" to (now - 1_000L)))
            val sbnOver25 = makeOver25MessagesSbn(101, "chat-patha", peer, now - 500L)
            assertEquals(sbnValid.key, sbnOver25.key)

            val parsed = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnValid.notification))
            val chatId = parsed.identityHash
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("client-patha", "Renata Lima", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            val bindings = ConversationBindings(db)
            bindings.observe(chatId, "Renata Lima", now - 30_000L)
            assertTrue(bindings.link(chatId, "client-patha"))
            assertTrue(bindings.resume(chatId, 0L))
            val slotStart = now + 4 * 24 * 60 * 60_000L
            dao.insertAppointment(
                AppointmentEntity("apt-patha", "client-patha", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            dao.insertEvent(InboundEventEntity("ev-patha-confirm", now - 2_000L))
            dao.enqueue(
                OutboxEntity(
                    id = "reply:ev-patha-confirm",
                    conversationId = chatId,
                    body = "Horário confirmado",
                    deduplicationKey = "confirm:ev-patha-confirm|a:apt-patha",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )

            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val trayReads = AtomicInteger(0)
            val sentinelPosted = AtomicBoolean(false)
            val sentinelReads = AtomicInteger(0)
            val sentinelReached = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                if (sentinelPosted.get()) {
                    if (sentinelReads.incrementAndGet() == 1) sentinelReached.complete(Unit)
                } else {
                    trayReads.incrementAndGet()
                }
                arrayOf(sbnOver25)
            }

            service.onNotificationPosted(sbnValid)
            waitUntil("confirmação pendente deve ser cancelada e avisada quando bandeja tem >25 msgs") {
                dao.outboxMessage("reply:ev-patha-confirm")?.state == "CANCELLED" &&
                    settings.isConfirmationWarningRecorded("reply:ev-patha-confirm")
            }

            // Sentinela na fila serial confirma que não entrou em loop infinito de retries.
            sentinelPosted.set(true)
            service.onNotificationPosted(makeChatSbn(191, "chat-patha-sentinel", person("Sentinela", "peer-s1"), listOf("oi" to now)))
            withTimeout(10_000L) { sentinelReached.await() }
            val readsAtCompletion = trayReads.get()
            delay(1_200L)

            assertEquals("não pode ficar em loop após cancelar confirmação órfã", 1, sentinelReads.get())
            assertTrue("deve concluir em poucas leituras da bandeja: $readsAtCompletion", readsAtCompletion in 2..5)
            assertEquals("CANCELLED", dao.outboxMessage("reply:ev-patha-confirm")?.state)
            assertTrue(dao.pendingOutboxForConversation(chatId).isEmpty())
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Renata Lima"))
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("já foi gravada na agenda, mas não foi enviada"))
            assertTrue(shadowOf(context).broadcastIntents.isEmpty())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            settings.setListenerConnected(false, persistLastKnown = false)
            settings.clearLocalData()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 2) Path B: >25 mensagens pós-processor.process com SendResult.Unavailable ----------

    @Test(timeout = 30_000)
    fun `path B - post-process Unavailable safety net cancels pending confirmation when tray turns unparseable`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val peer = person("Eduardo Rocha", "peer-pathb")
            val action = replyAction(102, "local.test.reply.stale05102.pathb")
            val confirmSbn = makeChatSbn(102, "chat-pathb", peer, listOf("1" to (now - 1_000L)), action = action)
            val updatedValidSbn = makeChatSbn(
                102,
                "chat-pathb",
                peer,
                listOf("1" to (now - 1_000L), "ok" to (now - 500L)),
                action = action,
            )
            val sbnOver25 = makeOver25MessagesSbn(102, "chat-pathb", peer, now - 400L, action = action)
            assertEquals(confirmSbn.key, updatedValidSbn.key)
            assertEquals(confirmSbn.key, sbnOver25.key)

            val parsedConfirm = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbn.notification))
            val chatId = parsedConfirm.identityHash
            val confirmKey = parsedConfirm.events.single().eventKey
            seedReviewConversation(chatId, "client-pathb", "Eduardo Rocha", "pathb", now)

            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val afterPacing = AtomicBoolean(false)
            val postPacingReads = AtomicInteger(0)
            val noWarningBeforePathB = AtomicBoolean(false)
            service.replyPacing = ReplyPacing { afterPacing.set(true) }
            // Pós-pacing:
            // #1..#3: evaluateDispatchGate + OutboxDispatcher deferGate (x2) -> confirmSbn (entra em adapter.send)
            // #4..#6: adapter.send (devolve "Notificação atualizada") + processor !snapshotCurrent / notificationDismissed -> updatedValidSbn (não cancela no processor)
            // #7+: finalizeOperationalAttempt + Path B (goneFromTray + stillGoneFromTray) -> sbnOver25 (Path B cancela e avisa!)
            service.activeNotificationsProvider = {
                if (!afterPacing.get()) {
                    arrayOf(confirmSbn)
                } else {
                    when (val n = postPacingReads.incrementAndGet()) {
                        1, 2, 3 -> arrayOf(confirmSbn)
                        4, 5, 6 -> arrayOf(updatedValidSbn)
                        else -> {
                            if (n == 7) {
                                noWarningBeforePathB.set(settings.dismissedConfirmationWarnings.isEmpty())
                            }
                            arrayOf(sbnOver25)
                        }
                    }
                }
            }

            service.onNotificationPosted(confirmSbn)
            waitUntil("rede de segurança Path B deve cancelar confirmação e gravar aviso ao dono") {
                db.dao().outboxMessage("reply:$confirmKey")?.state == "CANCELLED" &&
                    settings.isConfirmationWarningRecorded("reply:$confirmKey")
            }

            assertTrue("aviso só pode ter sido gravado pelo Path B, após processor.process retornar", noWarningBeforePathB.get())
            assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$confirmKey")?.state)
            assertTrue(db.dao().pendingOutboxForConversation(chatId).isEmpty())
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Eduardo Rocha"))
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("já foi gravada na agenda, mas não foi enviada"))
            assertTrue(shadowOf(context).broadcastIntents.isEmpty())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            settings.setListenerConnected(false, persistLastKnown = false)
            settings.clearLocalData()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 3) Durante replyPacing: >25 mensagens dispara notificationDismissed ----------

    @Test(timeout = 30_000)
    fun `pacing - notification turning over 25 messages during replyPacing cancels pending confirmation and warns owner`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val peer = person("Camila Alves", "peer-pacing25")
            val action = replyAction(103, "local.test.reply.stale05102.pacing")
            val confirmSbn = makeChatSbn(103, "chat-pacing25", peer, listOf("1" to (now - 1_000L)), action = action)
            val sbnOver25 = makeOver25MessagesSbn(103, "chat-pacing25", peer, now - 500L, action = action)
            val parsedConfirm = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbn.notification))
            val chatId = parsedConfirm.identityHash
            val confirmKey = parsedConfirm.events.single().eventKey
            seedReviewConversation(chatId, "client-pacing25", "Camila Alves", "pacing25", now)

            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val tray = AtomicReference<Array<StatusBarNotification>>(arrayOf(confirmSbn))
            service.replyPacing = ReplyPacing { tray.set(arrayOf(sbnOver25)) }
            service.activeNotificationsProvider = { tray.get() }

            service.onNotificationPosted(confirmSbn)
            waitUntil("confirmação gravada antes do pacing deve ser cancelada quando bandeja passa de 25 msgs") {
                db.dao().outboxMessage("reply:$confirmKey")?.state == "CANCELLED" &&
                    settings.isConfirmationWarningRecorded("reply:$confirmKey")
            }

            assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:$confirmKey")?.state)
            assertTrue(db.dao().pendingOutboxForConversation(chatId).isEmpty())
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Camila Alves"))
            assertTrue(shadowOf(context).broadcastIntents.isEmpty())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            settings.setListenerConnected(false, persistLastKnown = false)
            settings.clearLocalData()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 4) Guarda: BadParcelableException e RemoteException continuam null + trayRetry ----------

    @Test(timeout = 30_000)
    fun `guard - BadParcelableException and RemoteException in matchesLookup stay null with trayRetry and deliver on recovery`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            diagnostic("Nenhum evento")
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true))
            val bindings = ConversationBindings(db)

            // Parte A: BadParcelableException durante o parse em matchesLookup (initialLookup é Found, mas IPC corrompido).
            val peerA = person("Juliana Reis", "peer-badparcel")
            val actionA = replyAction(104, "local.test.reply.stale05102.badparcel")
            val validSbnA = makeChatSbn(104, "chat-badparcel", peerA, listOf("confirmar" to (now - 1_000L)), action = actionA)
            val parsedA = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, validSbnA.notification))
            val chatIdA = parsedA.identityHash
            val outboxIdA = "reply:${parsedA.events.single().eventKey}"
            dao.saveClient(ClientEntity("client-badparcel", "Juliana Reis", ""))
            bindings.observe(chatIdA, "Juliana Reis", now - 10_000L)
            assertTrue(bindings.link(chatIdA, "client-badparcel"))
            assertTrue(bindings.resume(chatIdA, 0L))
            dao.insertEvent(InboundEventEntity(parsedA.events.single().eventKey, now - 1_000L))
            dao.enqueue(
                OutboxEntity(
                    id = outboxIdA,
                    conversationId = chatIdA,
                    body = "Horário confirmado!",
                    deduplicationKey = "confirm:badparcel-1",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )
            val brokenNotification = object : Notification() {
                init {
                    extras = validSbnA.notification.extras
                }

                override fun getShortcutId(): String = throw BadParcelableException("parcel malformado")
            }
            val brokenSbnA = StatusBarNotification(
                "com.whatsapp.w4b",
                "com.whatsapp.w4b",
                104,
                null,
                0,
                0,
                0,
                brokenNotification,
                Process.myUserHandle(),
                now - 1_000L,
            )
            assertEquals(validSbnA.key, brokenSbnA.key)

            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val badParcelServed = AtomicBoolean(false)
            service.activeNotificationsProvider = {
                if (badParcelServed.compareAndSet(false, true)) {
                    arrayOf(brokenSbnA)
                } else {
                    arrayOf(validSbnA)
                }
            }

            service.onNotificationPosted(validSbnA)
            waitUntil("entrega deve ocorrer após BadParcelableException transitória em matchesLookup") {
                dao.outboxMessage(outboxIdA)?.state == "SENT"
            }
            assertTrue(badParcelServed.get())
            assertEquals("SENT", dao.outboxMessage(outboxIdA)?.state)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))

            // Parte B: RemoteException (DeadObjectException) em profileSerialProvider durante matchesLookup.
            val peerB = person("Henrique Dias", "peer-remote")
            val actionB = replyAction(105, "local.test.reply.stale05102.remote")
            val validSbnB = makeChatSbn(105, "chat-remote", peerB, listOf("confirmar" to (now - 1_000L)), action = actionB)
            val parsedB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, validSbnB.notification))
            val chatIdB = parsedB.identityHash
            val outboxIdB = "reply:${parsedB.events.single().eventKey}"
            dao.saveClient(ClientEntity("client-remote", "Henrique Dias", ""))
            bindings.observe(chatIdB, "Henrique Dias", now - 10_000L)
            assertTrue(bindings.link(chatIdB, "client-remote"))
            assertTrue(bindings.resume(chatIdB, 0L))
            dao.insertEvent(InboundEventEntity(parsedB.events.single().eventKey, now - 1_000L))
            dao.enqueue(
                OutboxEntity(
                    id = outboxIdB,
                    conversationId = chatIdB,
                    body = "Horário confirmado!",
                    deduplicationKey = "confirm:remote-1",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )

            val bPosted = AtomicBoolean(false)
            val serialCalls = AtomicInteger(0)
            val remoteThrown = AtomicBoolean(false)
            service.profileSerialProvider = {
                if (bPosted.get() && serialCalls.incrementAndGet() == 2 && remoteThrown.compareAndSet(false, true)) {
                    throw DeadObjectException("UserManager IPC indisponível")
                }
                7L
            }
            service.activeNotificationsProvider = { arrayOf(validSbnB) }
            bPosted.set(true)
            service.onNotificationPosted(validSbnB)
            waitUntil("entrega deve ocorrer após RemoteException transitória em matchesLookup") {
                dao.outboxMessage(outboxIdB)?.state == "SENT"
            }
            assertTrue(remoteThrown.get())
            assertEquals("SENT", dao.outboxMessage(outboxIdB)?.state)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            settings.setListenerConnected(false, persistLastKnown = false)
            settings.clearLocalData()
            keysDir.deleteRecursively()
        }
    }

    // ---------- 5) Guarda: lote mais novo na fila / mesma conversa válida na bandeja não gera aviso falso ----------

    @Test(timeout = 30_000)
    fun `guard - newer valid batch waiting or same conversation in tray never cancels pending confirmation prematurely`() = runBlocking {
        val keysDir = activateDevice()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false, persistLastKnown = false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val now = System.currentTimeMillis()
            val dao = db.dao()
            val bindings = ConversationBindings(db)

            // Parte A (Path A): mesma key na bandeja tem notificação mais nova e válida da MESMA conversa -> não cancela.
            val peerA = person("Patrícia Gomes", "peer-newer-a")
            val actionA = replyAction(106, "local.test.reply.stale05102.newera")
            val sbnOldA = makeChatSbn(106, "chat-newer-a", peerA, listOf("confirmar" to (now - 2_000L)), action = actionA)
            val sbnNewerA = makeChatSbn(
                106,
                "chat-newer-a",
                peerA,
                listOf("confirmar" to (now - 2_000L), "obrigado" to (now - 500L)),
                action = actionA,
            )
            val parsedOldA = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnOldA.notification))
            val chatIdA = parsedOldA.identityHash
            val confirmKeyA = parsedOldA.events.single().eventKey
            dao.saveSettings(BotSettingsEntity(paused = true))
            dao.saveClient(ClientEntity("client-newer-a", "Patrícia Gomes", ""))
            dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
            dao.saveProfessional(ProfessionalEntity("barber", "João"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
            dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
            bindings.observe(chatIdA, "Patrícia Gomes", now - 30_000L)
            assertTrue(bindings.link(chatIdA, "client-newer-a"))
            assertTrue(bindings.resume(chatIdA, 0L))
            val slotStartA = now + 4 * 24 * 60 * 60_000L
            dao.insertAppointment(
                AppointmentEntity("apt-newer-a", "client-newer-a", "barber", "cut", slotStartA, slotStartA + 30 * 60_000L, "CONFIRMED"),
            )
            dao.insertEvent(InboundEventEntity(confirmKeyA, now - 2_000L))
            dao.enqueue(
                OutboxEntity(
                    id = "reply:$confirmKeyA",
                    conversationId = chatIdA,
                    body = "Horário confirmado",
                    deduplicationKey = "confirm:$confirmKeyA|a:apt-newer-a",
                    state = "PENDING",
                    attempts = 0,
                    nextAttemptAt = now - 10L,
                ),
            )

            val service = controller.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.replyPacing = ReplyPacing.None
            service.reconnectSweepRetryDelaysMs = listOf(60_000L)
            service.activeNotificationsProvider = { emptyArray() }
            service.onListenerConnected()

            val oldReadDone = CompletableDeferred<Unit>()
            val sentinelPostedA = AtomicBoolean(false)
            val sentinelReachedA = CompletableDeferred<Unit>()
            service.activeNotificationsProvider = {
                oldReadDone.complete(Unit)
                if (sentinelPostedA.get()) sentinelReachedA.complete(Unit)
                arrayOf(sbnNewerA)
            }
            service.onNotificationPosted(sbnOldA)
            withTimeout(10_000L) { oldReadDone.await() }
            sentinelPostedA.set(true)
            service.onNotificationPosted(makeChatSbn(192, "chat-newer-a-sentinel", person("Sentinela", "peer-sa"), listOf("oi" to now)))
            withTimeout(10_000L) { sentinelReachedA.await() }

            assertEquals("PENDING", dao.outboxMessage("reply:$confirmKeyA")?.state)
            assertTrue("mesma conversa válida na bandeja não pode gerar aviso falso", settings.dismissedConfirmationWarnings.isEmpty())

            service.activeNotificationsProvider = { arrayOf(sbnNewerA) }
            service.onNotificationPosted(sbnNewerA)
            waitUntil("lote mais novo da mesma conversa entrega confirmação pendente") {
                dao.outboxMessage("reply:$confirmKeyA")?.state == "SENT"
            }
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            // Parte B (Path B): lote mais novo já esperando na fila protege confirmação no Path B mesmo se bandeja oscilar.
            val peerB = person("Gabriel Prado", "peer-newer-b")
            val actionB = replyAction(107, "local.test.reply.stale05102.newerb")
            val confirmSbnB = makeChatSbn(107, "chat-newer-b", peerB, listOf("1" to (now - 1_000L)), action = actionB)
            val updatedValidSbnB = makeChatSbn(
                107,
                "chat-newer-b",
                peerB,
                listOf("1" to (now - 1_000L), "ok" to (now - 500L)),
                action = actionB,
            )
            val newerValidSbnB = makeChatSbn(
                107,
                "chat-newer-b",
                peerB,
                listOf("1" to (now - 1_000L), "obrigado" to (now - 300L)),
                action = actionB,
            )
            val sbnOver25B = makeOver25MessagesSbn(107, "chat-newer-b", peerB, now - 400L, action = actionB)
            val parsedConfirmB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, confirmSbnB.notification))
            val parsedNewerB = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, newerValidSbnB.notification))
            val chatIdB = parsedConfirmB.identityHash
            val confirmKeyB = parsedConfirmB.events.single().eventKey
            assertEquals(chatIdB, parsedNewerB.identityHash)
            assertEquals(confirmKeyB, parsedNewerB.events.first().eventKey)
            seedReviewConversation(chatIdB, "client-newer-b", "Gabriel Prado", "newerb", now)

            val afterPacingB = AtomicBoolean(false)
            val postPacingReadsB = AtomicInteger(0)
            val newerEnqueuedB = AtomicBoolean(false)
            service.replyPacing = ReplyPacing {
                if (afterPacingB.compareAndSet(false, true)) {
                    // Primeira execução (confirmSbnB): apenas marca início do pós-pacing.
                }
            }
            service.activeNotificationsProvider = {
                if (!afterPacingB.get()) {
                    arrayOf(confirmSbnB)
                } else {
                    when (postPacingReadsB.incrementAndGet()) {
                        1, 2, 3 -> arrayOf(confirmSbnB)
                        4, 5, 6 -> arrayOf(updatedValidSbnB)
                        7 -> {
                            // Antes do Path B, enfileira lote mais novo válido da mesma conversa (newerBatchWaiting = true).
                            if (newerEnqueuedB.compareAndSet(false, true)) {
                                service.onNotificationPosted(newerValidSbnB)
                            }
                            arrayOf(sbnOver25B)
                        }
                        else -> arrayOf(newerValidSbnB)
                    }
                }
            }

            service.onNotificationPosted(confirmSbnB)
            waitUntil("lote mais novo na fila assume e entrega a confirmação sem cancelamento prematuro") {
                dao.outboxMessage("reply:$confirmKeyB")?.state == "SENT"
            }

            assertTrue(newerEnqueuedB.get())
            assertEquals("SENT", dao.outboxMessage("reply:$confirmKeyB")?.state)
            assertTrue("newerBatchWaiting não pode gerar aviso falso", settings.dismissedConfirmationWarnings.isEmpty())
            assertFalse(settings.paused)
            assertEquals(0, safetyPrefs.getInt("op_failures", 0))
        } finally {
            controller.destroy()
            settings.setListenerConnected(false, persistLastKnown = false)
            settings.clearLocalData()
            keysDir.deleteRecursively()
        }
    }
}
