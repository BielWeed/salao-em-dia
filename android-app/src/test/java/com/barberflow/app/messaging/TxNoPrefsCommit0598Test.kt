package com.barberflow.app.messaging

import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.activation.ActivationClockStore
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.MemoryRevokedLicenseStore
import com.barberflow.app.activation.PendingClockJump
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.licensing.DeviceCode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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
import org.robolectric.annotation.Config

/**
 * Testes do lote 0.5.98-tx-no-prefs-commit:
 * 1) `isPausedAsStored()` lê sob `operationalLock` sem liberar pausa horária nem fazer `.commit()`;
 * 2) Zero `.commit()` em `messaging_safety`/`robot_watch` dentro de `db.withTransaction`
 *    (`OperationalMessageProcessor`, `OutboxDispatcher`, `listenerDroppedWhileOn`, `deliverOperationalReply`);
 * 3) `ActivationRuntime.initialize()` executa fora de `db.withTransaction`, e `view()` dentro da tx não toca store;
 * 4) Invariantes de `ConversationBindings.deliverIfCurrent` preservados (cota intacta e `effect()` barrado);
 * 5) `exportToStream` em WAL real (SDK 35 e SDK 28) sem bloquear escritor concorrente, com snapshot consistente,
 *    fechamento limpo em erro de E/S sem apagar `.db`, e fallback `:memory:` (SDK 28 e SDK 35).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TxNoPrefsCommit0598Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val safetyPrefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
    private val chat = "wa:" + "a".repeat(64)
    private val baseClock = Instant.parse("2026-10-01T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val originalListenerBackground = WhatsAppNotificationService.background
    private var t = baseClock

    private data class CommitEvent(val prefsName: String, val inTransaction: Boolean)

    private class CommitSpyEditor(
        private val delegate: SharedPreferences.Editor,
        private val prefsName: String,
        private val inTransaction: () -> Boolean,
        private val commits: MutableList<CommitEvent>,
    ) : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { delegate.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { delegate.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { delegate.putInt(key, value) }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { delegate.putLong(key, value) }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { delegate.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { delegate.putBoolean(key, value) }
        override fun remove(key: String?): SharedPreferences.Editor = apply { delegate.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { delegate.clear() }
        override fun commit(): Boolean {
            commits += CommitEvent(prefsName, inTransaction())
            return delegate.commit()
        }
        override fun apply() {
            delegate.apply()
        }
    }

    private class CommitSpyPrefs(
        private val delegate: SharedPreferences,
        private val prefsName: String,
        private val inTransaction: () -> Boolean,
        private val commits: MutableList<CommitEvent>,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor =
            CommitSpyEditor(delegate.edit(), prefsName, inTransaction, commits)
    }

    private fun spyContext(
        inTransaction: () -> Boolean,
        commits: MutableList<CommitEvent>,
    ): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val resolved = name ?: ""
            return CommitSpyPrefs(context.getSharedPreferences(name, mode), resolved, inTransaction, commits)
        }
    }

    private class SpyActivationStore(
        private val delegate: String?,
        private val seq: AtomicLong,
        private val readSeqs: MutableList<Long>,
        private val inTransaction: () -> Boolean,
        private val txViolations: AtomicInteger,
    ) : ActivationStore {
        override fun read(): String? {
            if (inTransaction()) txViolations.incrementAndGet()
            readSeqs += seq.incrementAndGet()
            return delegate
        }
        override fun write(value: String) {
            if (inTransaction()) txViolations.incrementAndGet()
        }
        override fun clear() {
            if (inTransaction()) txViolations.incrementAndGet()
        }
    }

    private class SpyClockStore(
        private val inTransaction: () -> Boolean,
        private val txViolations: AtomicInteger,
    ) : ActivationClockStore {
        @Volatile private var value: Instant? = null
        @Volatile private var pending: PendingClockJump? = null
        override fun read(): Instant? {
            if (inTransaction()) txViolations.incrementAndGet()
            return value
        }
        override fun write(value: Instant) {
            if (inTransaction()) txViolations.incrementAndGet()
            this.value = value
        }
        override fun readPendingJump(): PendingClockJump? {
            if (inTransaction()) txViolations.incrementAndGet()
            return pending
        }
        override fun writePendingJump(jump: PendingClockJump?) {
            if (inTransaction()) txViolations.incrementAndGet()
            pending = jump
        }
    }

    @Before
    fun setUp() {
        t = baseClock
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        ActivationRuntime.resetForTest()
        WhatsAppNotificationService.background = { it.run() }
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        MessagingSettings(context).setListenerConnected(false)
        ActivationRuntime.resetForTest()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
    }

    private suspend fun seedShop(db: AppDatabase, bindings: ConversationBindings, chatId: String = chat) {
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "Ana Souza", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        bindings.observe(chatId, "Ana", baseClock)
        assertTrue(bindings.link(chatId, "client"))
        assertTrue(bindings.resume(chatId, 0))
    }

    private fun seedExpiredHourlyPause(settings: MessagingSettings) {
        t = baseClock
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        assertTrue(settings.claimOperationalReply(chat, t))
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.isPausedAsStored())
        t = baseClock + 61 * minute
    }

    private fun openWalDb(name: String): Pair<AppDatabase, File> {
        val dbFile = context.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        deleteDbFiles(dbFile)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        return db to dbFile
    }

    private fun deleteDbFiles(dbFile: File) {
        dbFile.delete()
        File("${dbFile.path}-wal").delete()
        File("${dbFile.path}-shm").delete()
        File("${dbFile.path}-journal").delete()
    }

    private fun journalModeOf(db: AppDatabase): String =
        db.openHelper.readableDatabase.query("PRAGMA journal_mode").use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }

    private fun hasInboundEvent(db: AppDatabase, eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    private fun operationalNotification(
        id: Int,
        body: String,
        at: Long,
        shortcut: String = "tx0598-chat",
    ): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer-$shortcut").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0, value, Process.myUserHandle(), at)
    }

    private fun batch(eventId: String, body: String, at: Long = t, chatId: String = chat) = OperationalBatch(
        identityHash = chatId,
        identitySource = OperationalIdentitySource.SHORTCUT,
        displayLabel = "Ana",
        events = listOf(OperationalEvent(eventId, body, at, own = false)),
    )

    @Test
    fun `isPausedAsStored reads under lock without releasing expired hourly pause or committing`() {
        val commits = CopyOnWriteArrayList<CommitEvent>()
        val settings = MessagingSettings(spyContext({ false }, commits), now = { t })
        seedExpiredHourlyPause(settings)
        commits.clear()

        assertTrue("isPausedAsStored não pode liberar pausa horária vencida", settings.isPausedAsStored())
        assertTrue("isPausedAsStored não pode executar commit()", commits.isEmpty())

        settings.releaseExpiredHourlyLimitPauseIfNeeded()
        assertFalse("releaseExpiredHourlyLimitPauseIfNeeded deve liberar pausa vencida", settings.isPausedAsStored())
        val names = commits.map { it.prefsName }
        assertEquals(listOf(RobotWatchState.FILE, "messaging_safety"), names)
    }

    @Test
    fun `processor releases expired hourly pause before tx with zero prefs commits inside db transaction`() = runBlocking {
        val commits = CopyOnWriteArrayList<CommitEvent>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val bindings = ConversationBindings(db)
            seedShop(db, bindings)
            val settings = MessagingSettings(spyContext({ db.inTransaction() }, commits), now = { t })
            seedExpiredHourlyPause(settings)
            commits.clear()

            var expected: ConversationBinding? = null
            val fake = FakeMessagingAdapter()
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String): SendResult =
                        deliverOperationalReply(
                            bindings = bindings,
                            settings = settings,
                            expected = expected,
                            conversationId = conversationId,
                            now = { t },
                            extraPermitted = { true },
                            effect = {
                                fake.sent += conversationId to body
                                SendResult.Sent
                            },
                        )
                },
                enabled = { !settings.paused && settings.operationalEnabled && settings.listenerConnected },
                enabledInTransaction = { !settings.isPausedAsStored() && settings.operationalEnabled && settings.listenerConnected },
                now = { t },
                onDispatch = { expected = it },
                settings = settings,
            )

            val result = processor.process(batch("ev-proc-1", "oi", t))
            assertEquals(SendResult.Sent, result)
            assertEquals(1, fake.sent.size)
            assertFalse("pausa vencida deve ser liberada", settings.isPausedAsStored())
            val releaseCommits = commits.filter { it.prefsName == RobotWatchState.FILE || it.prefsName == "messaging_safety" }
            assertTrue("robot_watch deve commitar fora da tx", releaseCommits.any { it.prefsName == RobotWatchState.FILE && !it.inTransaction })
            assertTrue("messaging_safety deve commitar fora da tx", releaseCommits.any { it.prefsName == "messaging_safety" && !it.inTransaction })
            assertTrue(
                "nenhum commit de liberação (robot_watch) pode ocorrer dentro da tx: $commits",
                commits.none { it.prefsName == RobotWatchState.FILE && it.inTransaction },
            )
            // O único commit permitido dentro de deliverIfCurrent é a gravação de cota em messaging_safety (invariante #2).
            val insideSafety = commits.count { it.prefsName == "messaging_safety" && it.inTransaction }
            assertEquals("apenas o claim de cota deve commitar dentro de deliverIfCurrent", 1, insideSafety)
        } finally {
            db.close()
        }
    }

    @Test
    fun `hourly pause expiring during replyPacing is released outside transaction before claim`() = runBlocking {
        val commits = CopyOnWriteArrayList<CommitEvent>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val bindings = ConversationBindings(db)
            seedShop(db, bindings)
            val settings = MessagingSettings(spyContext({ db.inTransaction() }, commits), now = { t })
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(true)
            assertTrue(settings.claimOperationalReply(chat, t))
            commits.clear()

            var expected: ConversationBinding? = null
            val fake = FakeMessagingAdapter()
            val processor = OperationalMessageProcessor(
                db = db,
                adapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String): SendResult =
                        deliverOperationalReply(
                            bindings = bindings,
                            settings = settings,
                            expected = expected,
                            conversationId = conversationId,
                            now = { t },
                            extraPermitted = { true },
                            effect = {
                                fake.sent += conversationId to body
                                SendResult.Sent
                            },
                        )
                },
                enabled = { !settings.paused && settings.operationalEnabled && settings.listenerConnected },
                enabledInTransaction = { !settings.isPausedAsStored() && settings.operationalEnabled && settings.listenerConnected },
                now = { t },
                onDispatch = { expected = it },
                settings = settings,
                replyPacing = ReplyPacing {
                    settings.pauseForGlobalHourlyLimit()
                    t = baseClock + 61 * minute
                    commits.clear()
                },
            )

            val result = processor.process(batch("ev-pacing-1", "oi", t))
            assertEquals(SendResult.Sent, result)
            assertEquals(1, fake.sent.size)
            assertFalse(settings.isPausedAsStored())
            assertTrue(
                "liberação em robot_watch deve ocorrer fora de db.withTransaction: $commits",
                commits.any { it.prefsName == RobotWatchState.FILE && !it.inTransaction } &&
                    commits.none { it.prefsName == RobotWatchState.FILE && it.inTransaction },
            )
            assertTrue(
                "liberação em messaging_safety deve ocorrer fora de db.withTransaction: $commits",
                commits.any { it.prefsName == "messaging_safety" && !it.inTransaction },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `OutboxDispatcher calls beforeClaim on every iteration outside db transaction`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val bindings = ConversationBindings(db)
            seedShop(db, bindings)
            db.dao().saveConversation(
                ConversationSessionEntity(
                    conversationId = chat,
                    clientId = "client",
                    step = "HUMAN",
                    service = null,
                    professional = null,
                    date = null,
                    time = null,
                    paused = false,
                    updatedAt = t,
                    bookingKey = "bk-tx0598",
                ),
            )
            db.dao().enqueue(OutboxEntity("reply:n", chat, "Aviso", HumanWaiting.handoffKey(chat, t, "ev:1")))
            db.dao().enqueue(OutboxEntity("reply:c", chat, "Confirmação", "confirm:ev:c|a:a1"))

            val beforeClaimTxStates = mutableListOf<Boolean>()
            val sendCalls = AtomicInteger(0)
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    return if (sendCalls.incrementAndGet() == 1) {
                        db.dao().finishOutbox("reply:c", "CANCELLED")
                        SendResult.Unavailable("parceiro cancelado")
                    } else {
                        SendResult.Sent
                    }
                }
            }

            val result = OutboxDispatcher(
                db = db,
                adapter = adapter,
                pauseGate = { false },
                now = { t },
                beforeClaim = { beforeClaimTxStates += db.inTransaction() },
            ).dispatch("reply:n", listOf("reply:c"))

            assertEquals(SendResult.Sent, result)
            assertEquals(listOf(false, false), beforeClaimTxStates)
        } finally {
            db.close()
        }
    }

    @Test
    fun `listenerDroppedWhileOn inside transaction performs zero prefs commits`() = runBlocking {
        val commits = CopyOnWriteArrayList<CommitEvent>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val bindings = ConversationBindings(db)
            seedShop(db, bindings)
            val settings = MessagingSettings(spyContext({ db.inTransaction() }, commits), now = { t })
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(false)
            val snapshotCalls = AtomicInteger(0)
            commits.clear()

            val processor = OperationalMessageProcessor(
                db = db,
                adapter = FakeMessagingAdapter(),
                enabled = { true },
                enabledInTransaction = { false },
                now = { t },
                settings = settings,
                snapshotCurrent = {
                    if (snapshotCalls.incrementAndGet() == 2) {
                        // Planta pausa horária vencida já dentro de db.withTransaction para exercitar a linha de queda do ouvinte.
                        safetyPrefs.edit()
                            .putBoolean("paused", true)
                            .putBoolean("op_hourly_limit_paused", true)
                            .putLong("op_hourly_limit_resume_at", t - 1_000L)
                            .commit()
                        commits.clear()
                    }
                    true
                },
            )

            processor.process(batch("ev-drop-1", "oi", t))
            assertTrue("snapshotCurrent deve ter sido chamado dentro da transação", snapshotCalls.get() >= 2)
            assertTrue("pausa horária plantada dentro da tx não pode ter sido liberada", settings.isPausedAsStored())
            assertTrue(
                "nenhum commit pode ocorrer dentro de db.withTransaction ao checar queda do ouvinte: $commits",
                commits.none { it.inTransaction },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `deliverOperationalReply uses isPausedAsStored and blocks pause without releasing or burning quota`() = runBlocking {
        val commits = CopyOnWriteArrayList<CommitEvent>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val bindings = ConversationBindings(db)
            seedShop(db, bindings)
            val settings = MessagingSettings(spyContext({ db.inTransaction() }, commits), now = { t })
            seedExpiredHourlyPause(settings)
            val expected = requireNotNull(bindings.get(chat))
            val countBefore = safetyPrefs.getInt("op_hour_count", 0)
            commits.clear()

            var effectRan = false
            val result = deliverOperationalReply(
                bindings = bindings,
                settings = settings,
                expected = expected,
                conversationId = chat,
                now = { t },
                extraPermitted = { true },
                effect = {
                    effectRan = true
                    SendResult.Sent
                },
            )

            assertFalse("effect não pode disparar com paused gravado == true", effectRan)
            assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), result)
            assertTrue("isPausedAsStored não pode liberar nem commitar dentro de deliverIfCurrent: $commits", commits.isEmpty())
            assertTrue("pausa horária deve continuar gravada até liberação fora da tx", settings.isPausedAsStored())
            assertEquals(countBefore, safetyPrefs.getInt("op_hour_count", 0))

            // Pausa manual concorrente da dona após liberação também barra sem consumir cota.
            settings.releaseExpiredHourlyLimitPauseIfNeeded()
            settings.paused = true
            val manualBefore = safetyPrefs.getInt("op_hour_count", 0)
            commits.clear()
            val manualResult = deliverOperationalReply(
                bindings = bindings,
                settings = settings,
                expected = expected,
                conversationId = chat,
                now = { t },
                extraPermitted = { true },
                effect = {
                    effectRan = true
                    SendResult.Sent
                },
            )
            assertFalse(effectRan)
            assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), manualResult)
            assertTrue(commits.isEmpty())
            assertEquals(manualBefore, safetyPrefs.getInt("op_hour_count", 0))
        } finally {
            db.close()
        }
    }

    @Test
    fun `deliverOperationalReply preserves deliverIfCurrent invariants on relink pause and block`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val bindings = ConversationBindings(db)
            seedShop(db, bindings)
            db.dao().saveClient(ClientEntity("other-client", "Bia Lima", ""))
            val settings = MessagingSettings(context, now = { t }).apply {
                operationalEnabled = true
                paused = false
                setListenerConnected(true)
            }
            val original = requireNotNull(bindings.get(chat))

            // 1) pause
            assertTrue(bindings.pause(chat, needsAttention = true, now = t))
            var effectRan = false
            val pausedRes = deliverOperationalReply(bindings, settings, original, chat, { t }, { true }) {
                effectRan = true; SendResult.Sent
            }
            assertFalse(effectRan)
            assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), pausedRes)
            assertEquals(0, safetyPrefs.getInt("op_hour_count", 0))

            // 2) relink
            assertTrue(bindings.resume(chat, t + 10))
            assertTrue(bindings.relink(chat, "other-client", t + 20))
            val relinkRes = deliverOperationalReply(bindings, settings, original, chat, { t }, { true }) {
                effectRan = true; SendResult.Sent
            }
            assertFalse(effectRan)
            assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), relinkRes)
            assertEquals(0, safetyPrefs.getInt("op_hour_count", 0))

            // 3) block
            val afterRelink = requireNotNull(bindings.get(chat))
            assertTrue(bindings.block(chat))
            val blockRes = deliverOperationalReply(bindings, settings, afterRelink, chat, { t }, { true }) {
                effectRan = true; SendResult.Sent
            }
            assertFalse(effectRan)
            assertEquals(SendResult.Unavailable("Vínculo ou autorização alterados"), blockRes)
            assertEquals(0, safetyPrefs.getInt("op_hour_count", 0))
        } finally {
            db.close()
        }
    }

    @Test(timeout = 30_000)
    fun `ActivationRuntime initialize executes before SQLite transaction and view never reads store inside tx`() = runBlocking {
        val keysDir = File(context.cacheDir, "tx0598-keys-${System.nanoTime()}").apply { mkdirs() }
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val token = keys.issuer(Instant.ofEpochMilli(baseClock)).issue(deviceId)

        val seq = AtomicLong(0L)
        val readSeqs = CopyOnWriteArrayList<Long>()
        val firstTxSeq = AtomicLong(0L)
        val txViolations = AtomicInteger(0)

        lateinit var dbRef: AppDatabase
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    val upper = sql.trim().uppercase(Locale.ROOT)
                    val isTxMarker =
                        upper == "TRANSACTION SUCCESSFUL" ||
                            upper == "END TRANSACTION" ||
                            (upper.startsWith("BEGIN ") && upper.endsWith(" TRANSACTION"))
                    if (
                        !sql.contains("room_table_modification", ignoreCase = true) &&
                        !isTxMarker &&
                        dbRef.inTransaction()
                    ) {
                        firstTxSeq.compareAndSet(0L, seq.incrementAndGet())
                    }
                },
                { it.run() },
            )
            .build()
        dbRef = db

        val spyStore = SpyActivationStore(token, seq, readSeqs, { dbRef.inTransaction() }, txViolations)
        val spyClockStore = SpyClockStore({ dbRef.inTransaction() }, txViolations)
        val activationController = ActivationController(
            store = spyStore,
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = spyClockStore,
            revokedStore = MemoryRevokedLicenseStore(),
            clock = { Instant.ofEpochMilli(t) },
        )
        ActivationRuntime.setForTest(activationController)

        val settings = MessagingSettings(context, now = { t }).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val serviceController = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = serviceController.get()
            service.databaseProvider = { db }
            service.profileSerialProvider = { 7L }
            service.clock = { t }
            service.replyPacing = ReplyPacing.None
            val sbn = operationalNotification(42, "oi ativado", t - 1_000L, shortcut = "tx0598-act")
            service.activeNotificationsProvider = { arrayOf(sbn) }
            val expectedBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))

            service.onNotificationPosted(sbn)
            val deadline = System.currentTimeMillis() + 5_000L
            while (!hasInboundEvent(db, expectedBatch.events.single().eventKey)) {
                check(System.currentTimeMillis() < deadline) { "evento não processado pelo serviço" }
                Thread.sleep(10)
            }

            assertEquals("ActivationStore/ClockStore não pode ser acessado dentro de db.withTransaction", 0, txViolations.get())
            assertEquals("store.read() deve ocorrer uma única vez na inicialização", 1, readSeqs.size)
            assertTrue(
                "initialize() deve concluir antes da 1ª transação SQLite (read=${readSeqs.first()}, tx=${firstTxSeq.get()})",
                firstTxSeq.get() > 0L && readSeqs.first() < firstTxSeq.get(),
            )
            // Mesmo sem ação de resposta na notificação de teste, o vínculo foi observado porque a licença estava ativa.
            assertNotNull(DataMaintenanceLock.withProcessingIfIdle { ConversationBindings(db).get(expectedBatch.identityHash) })
        } finally {
            serviceController.destroy()
            settings.setListenerConnected(false)
            db.close()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [35])
    fun `exportToStream WAL snapshot does not block concurrent writer on SDK 35`() {
        assertWalSnapshotDoesNotBlockConcurrentWriter("tx0598-wal-35.db")
    }

    @Test(timeout = 30_000)
    @Config(sdk = [28])
    fun `exportToStream WAL snapshot does not block concurrent writer on SDK 28`() {
        assertWalSnapshotDoesNotBlockConcurrentWriter("tx0598-wal-28.db")
    }

    private fun assertWalSnapshotDoesNotBlockConcurrentWriter(dbName: String) = runBlocking {
        val (db, dbFile) = openWalDb(dbName)
        try {
            assertEquals("wal", journalModeOf(db).lowercase())
            db.dao().saveSettings(BotSettingsEntity(paused = true))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
            for (i in 1..180) {
                db.dao().saveClient(ClientEntity("c-$i", "Cliente %03d ".format(i) + "A".repeat(180), ""))
            }

            val midStream = CountDownLatch(1)
            val writerDone = CountDownLatch(1)
            val exportFinished = AtomicBoolean(false)
            val writerSawExportFinished = AtomicBoolean(true)
            val captured = ByteArrayOutputStream()
            val pausedOut = object : OutputStream() {
                private val tripped = AtomicBoolean(false)
                override fun write(b: Int) {
                    captured.write(b)
                    tripOnce()
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    captured.write(b, off, len)
                    tripOnce()
                }
                private fun tripOnce() {
                    if (tripped.compareAndSet(false, true)) {
                        midStream.countDown()
                        check(writerDone.await(10, TimeUnit.SECONDS)) { "escritor concorrente ficou bloqueado pelo exportToStream" }
                    }
                }
            }

            val transfer = LocalDataTransfer(db, now = { baseClock })
            val exportJob = async(Dispatchers.IO) {
                val summary = transfer.exportToStream(pausedOut)
                exportFinished.set(true)
                summary
            }

            assertTrue("exportToStream deve alcançar o 1º flush (>16 KB)", midStream.await(10, TimeUnit.SECONDS))
            withContext(Dispatchers.IO) {
                withTimeout(10_000L) {
                    db.withTransaction {
                        db.dao().saveClient(ClientEntity("late-client", "Cliente Tardio", ""))
                        db.dao().insertAppointment(
                            AppointmentEntity("late-apt", "late-client", "barber", "cut", baseClock, baseClock + 1_800_000L, "CONFIRMED"),
                        )
                    }
                }
            }
            writerSawExportFinished.set(exportFinished.get())
            writerDone.countDown()

            val summary = exportJob.await()
            val exportedJson = captured.toString("UTF-8")
            assertFalse("escritor deve commitar antes do fim do export", writerSawExportFinished.get())
            assertFalse("snapshot não pode incluir late-client", exportedJson.contains("late-client"))
            assertFalse("snapshot não pode incluir late-apt", exportedJson.contains("late-apt"))
            assertEquals(captured.toByteArray().size.toLong(), summary.byteCount)

            val dbAfter = withContext(Dispatchers.IO) {
                db.withTransaction {
                    val hasClient = db.dao().clientsByIds(listOf("late-client")).isNotEmpty()
                    val hasApt = db.dao().appointmentsByIds(listOf("late-apt")).isNotEmpty()
                    hasClient && hasApt
                }
            }
            assertTrue("escrita concorrente deve persistir no banco", dbAfter)

            val secondOut = ByteArrayOutputStream()
            transfer.exportToStream(secondOut)
            val secondJson = secondOut.toString("UTF-8")
            assertTrue("2º export deve enxergar late-client (sem vazamento/snapshot preso)", secondJson.contains("late-client"))
            assertTrue("2º export deve enxergar late-apt", secondJson.contains("late-apt"))
        } finally {
            db.close()
            deleteDbFiles(dbFile)
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [28])
    fun `exportToStream error mid-stream closes read handle cleanly without deleting database file`() = runBlocking {
        val (db, dbFile) = openWalDb("tx0598-wal-err.db")
        try {
            db.dao().saveSettings(BotSettingsEntity(paused = true))
            for (i in 1..180) {
                db.dao().saveClient(ClientEntity("e-$i", "Cliente %03d ".format(i) + "B".repeat(180), ""))
            }
            val flushCalls = AtomicInteger(0)
            val failingOut = object : OutputStream() {
                override fun write(b: Int) { throw IOException("disco cheio") }
                override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("disco cheio") }
                override fun flush() { flushCalls.incrementAndGet() }
            }
            val thrown = AtomicReference<Throwable?>(null)
            try {
                LocalDataTransfer(db, now = { baseClock }).exportToStream(failingOut)
            } catch (error: IOException) {
                thrown.set(error)
            }
            assertNotNull("IOException deve ser propagada", thrown.get())
            assertEquals("flush não deve rodar após erro em writeExportJson", 0, flushCalls.get())
            assertTrue("arquivo .db nunca pode ser apagado em erro no export", dbFile.exists() && dbFile.length() > 0L)

            val okOut = ByteArrayOutputStream()
            LocalDataTransfer(db, now = { baseClock }).exportToStream(okOut)
            assertTrue(okOut.toString("UTF-8").contains("\"e-180\""))
        } finally {
            db.close()
            deleteDbFiles(dbFile)
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [28])
    fun `exportToStream in-memory fallback succeeds on SDK 28`() {
        assertInMemoryFallbackWorks()
    }

    @Test(timeout = 30_000)
    @Config(sdk = [35])
    fun `exportToStream in-memory fallback succeeds on SDK 35`() {
        assertInMemoryFallbackWorks()
    }

    private fun assertInMemoryFallbackWorks() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            db.dao().saveSettings(BotSettingsEntity(paused = true))
            db.dao().saveClient(ClientEntity("mem-c1", "Maria Memória", ""))
            val out = ByteArrayOutputStream()
            val flushCalls = AtomicInteger(0)
            val flushInsideTx = AtomicInteger(0)
            val trackedOut = object : OutputStream() {
                override fun write(b: Int) = out.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun flush() {
                    flushCalls.incrementAndGet()
                    if (db.inTransaction()) flushInsideTx.incrementAndGet()
                }
            }
            val summary = LocalDataTransfer(db, now = { baseClock }).exportToStream(trackedOut)
            assertTrue("flush deve ocorrer ao menos uma vez no sucesso", flushCalls.get() > 0)
            assertEquals("flush não pode ocorrer dentro de transação SQLite", 0, flushInsideTx.get())
            val json = out.toString("UTF-8")
            val root = JSONObject(json)
            assertEquals("Salão em Dia", root.getString("application"))
            assertEquals(19, root.getInt("databaseVersion"))
            assertEquals(out.toByteArray().size.toLong(), summary.byteCount)
            assertTrue(summary.supportsRestore)
            assertTrue(json.contains("mem-c1"))
        } finally {
            db.close()
        }
    }
}
