package com.barberflow.app.messaging

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.room.InvalidationTracker
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.RobotStatusAttentionRow
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Equivalência semântica, leitura enxuta e cache seguro de [readRobotStatus] (0.5.96-perf-a). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotStatusPerf0596Test {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val t0 = 1_750_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val keys = TestKeys(temporary.newFolder("vault"))
        val token = keys.issuer().issue(deviceId)
        ActivationRuntime.setForTest(
            ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
        )
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
        }
        shadowOf(context.packageManager).installPackage(info)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        ActivationRuntime.resetForTest()
        MessagingSettings(context).setListenerConnected(false)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        db.close()
    }

    private fun binding(
        id: String,
        clientId: String? = "c-$id",
        paused: Boolean = false,
        blocked: Boolean = false,
        invalidStreak: Int = 0,
        pausedAt: Long = 0L,
    ) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = "Label-$id",
        clientId = clientId,
        paused = paused,
        lastSeenAt = t0,
        blocked = blocked,
        invalidStreak = invalidStreak,
        pausedAt = pausedAt,
    )

    private fun session(
        id: String,
        step: String,
        clientId: String = "c-$id",
    ) = ConversationSessionEntity(
        conversationId = id,
        clientId = clientId,
        step = step,
        service = null,
        professional = null,
        date = null,
        time = null,
        paused = false,
        updatedAt = t0,
        bookingKey = "bk-$id",
    )

    private fun projectLikeDao(
        bindings: List<MessagingBindingEntity>,
        sessions: List<ConversationSessionEntity>,
    ): List<RobotStatusAttentionRow> {
        val sessionsById = sessions.associateBy { it.conversationId }
        val sharedClients = sharedClientIds(bindings)
        val out = ArrayList<RobotStatusAttentionRow>()
        var blockedCount = 0
        for (item in bindings) {
            if (item.blocked) {
                blockedCount++
                continue
            }
            val humanStep = if (sessionsById[item.conversationId]?.step == "HUMAN") "HUMAN" else null
            val isShared = item.clientId != null && item.clientId in sharedClients
            if (item.paused ||
                item.invalidStreak >= OperationalMessageProcessor.LOOP_BREAKER_LIMIT ||
                humanStep != null ||
                isShared
            ) {
                out.add(
                    RobotStatusAttentionRow(
                        blocked = false,
                        clientId = item.clientId,
                        paused = item.paused,
                        invalidStreak = item.invalidStreak,
                        pausedAt = item.pausedAt,
                        sessionStep = humanStep,
                        rowCount = 1,
                    ),
                )
            }
        }
        out.add(
            RobotStatusAttentionRow(
                blocked = true,
                clientId = null,
                paused = false,
                invalidStreak = 0,
                pausedAt = 0L,
                sessionStep = null,
                rowCount = blockedCount,
            ),
        )
        return out
    }

    @Test
    fun `evaluateStatusAttentionRows matches conversationStatusCounts across exhaustive edge combinations and clocks`() {
        val maxExpirable = Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS
        val pausedAtValues = listOf(-1L, 0L, t0, maxExpirable, maxExpirable + 1L, Long.MAX_VALUE)
        val streaks = listOf(0, 2, OperationalMessageProcessor.LOOP_BREAKER_LIMIT, 4)
        val steps = listOf(null, "SERVICE", "COMPLETE", "HUMAN")
        val clientIds = listOf(null, "", "unique", "dup")
        val clocks = listOf(
            t0 - 1_000L,
            t0,
            t0 + PAUSE_AUTO_RESUME_MS - 1L,
            t0 + PAUSE_AUTO_RESUME_MS,
            t0 + PAUSE_AUTO_RESUME_MS * 2L,
            Long.MAX_VALUE - 1L,
            Long.MAX_VALUE,
        )

        var checked = 0
        for (blocked in listOf(false, true)) {
            for (paused in listOf(false, true)) {
                for (streak in streaks) {
                    for (pausedAt in pausedAtValues) {
                        for (step in steps) {
                            for (clientId in clientIds) {
                                val firstId = "wa:single-$checked"
                                val firstClient = if (clientId == "unique") "u-$checked" else clientId
                                val bindings = if (clientId == "dup") {
                                    listOf(
                                        binding(firstId, clientId = "dup-c", paused = paused, blocked = blocked, invalidStreak = streak, pausedAt = pausedAt),
                                        binding("wa:partner-$checked", clientId = "dup-c", paused = false, blocked = false, invalidStreak = 0, pausedAt = 0L),
                                    )
                                } else {
                                    listOf(
                                        binding(firstId, clientId = firstClient, paused = paused, blocked = blocked, invalidStreak = streak, pausedAt = pausedAt),
                                    )
                                }
                                val sessions = if (step != null) listOf(session(firstId, step)) else emptyList()
                                val projected = projectLikeDao(bindings, sessions)
                                for (now in clocks) {
                                    val expected = conversationStatusCounts(bindings, sessions, now)
                                    val actual = evaluateStatusAttentionRows(projected, now).counts
                                    assertEquals(
                                        "mismatch blocked=$blocked paused=$paused streak=$streak pausedAt=$pausedAt step=$step client=$clientId now=$now",
                                        expected,
                                        actual,
                                    )
                                }
                                checked++
                            }
                        }
                    }
                }
            }
        }
        assertTrue("deve exercitar centenas de combinações", checked > 500)
    }

    @Test
    fun `robotStatusAttentionRows ignores 2000 active bindings and 2000 COMPLETE sessions`() = runBlocking {
        db.withTransaction {
            val dao = db.dao()
            for (i in 0 until 2_000) {
                dao.saveMessagingBinding(binding("wa:ok-$i", clientId = "c-ok-$i"))
                dao.saveConversation(session("wa:ok-$i", step = "COMPLETE", clientId = "c-ok-$i"))
            }
        }

        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals("só a linha agregada de bloqueados deve voltar", 1, rows.size)
        assertTrue(rows[0].blocked)
        assertEquals(0, rows[0].rowCount)

        val status = readRobotStatus(context, db, sdkInt = 34, now = t0)
        assertTrue(status.isActive)
        assertTrue(status.contagemConferida)
        assertEquals(0, status.pausedConversations)
        assertEquals(0, status.blockedConversations)
    }

    @Test
    fun `robotStatusAttentionRows and readRobotStatus match conversationStatusCounts with 2000 COMPLETE sessions and all edge cases`() = runBlocking {
        db.withTransaction {
            val dao = db.dao()
            for (i in 0 until 2_000) {
                dao.saveMessagingBinding(binding("wa:complete-$i", clientId = "c-complete-$i"))
                dao.saveConversation(session("wa:complete-$i", step = "COMPLETE", clientId = "c-complete-$i"))
            }
            // Pausa comum temporária (expira em t0 + 1h)
            dao.saveMessagingBinding(binding("wa:paused-temp", clientId = "c-pt", paused = true, pausedAt = t0))
            // Pausa permanente (pausedAt = 0)
            dao.saveMessagingBinding(binding("wa:paused-perm", clientId = "c-pp", paused = true, pausedAt = 0L))
            // invalidStreak = 2 (não alerta) vs 3 sem pausa (alerta e não expira)
            dao.saveMessagingBinding(binding("wa:streak-2", clientId = "c-s2", paused = false, invalidStreak = 2, pausedAt = t0))
            dao.saveMessagingBinding(binding("wa:streak-3", clientId = "c-s3", paused = false, invalidStreak = 3, pausedAt = t0))
            // Corta-loop com pausa temporária sem HUMAN (expira em t0 + 1h)
            dao.saveMessagingBinding(binding("wa:loop-paused", clientId = "c-lp", paused = true, invalidStreak = 3, pausedAt = t0))
            // Espera do corta-loop em HUMAN com paused = false e pausedAt = t0 (expira em t0 + 1h)
            dao.saveMessagingBinding(binding("wa:loop-human-wait", clientId = "c-lhw", paused = false, invalidStreak = 3, pausedAt = t0))
            dao.saveConversation(session("wa:loop-human-wait", step = "HUMAN", clientId = "c-lhw"))
            // Pedido de barbeiro pausado por limite (nunca expira)
            dao.saveMessagingBinding(binding("wa:human-limit", clientId = "c-hl", paused = true, invalidStreak = 3, pausedAt = t0))
            dao.saveConversation(session("wa:human-limit", step = "HUMAN", clientId = "c-hl"))
            // Pedido de barbeiro respondido pelo dono (invalidStreak zerado -> expira em t0 + 1h)
            dao.saveMessagingBinding(binding("wa:human-answered", clientId = "c-ha", paused = true, invalidStreak = 0, pausedAt = t0))
            dao.saveConversation(session("wa:human-answered", step = "HUMAN", clientId = "c-ha"))
            // Cliente pediu HUMAN sem pausa e sem streak (nunca expira)
            dao.saveMessagingBinding(binding("wa:human-open", clientId = "c-ho", paused = false, invalidStreak = 0, pausedAt = 0L))
            dao.saveConversation(session("wa:human-open", step = "HUMAN", clientId = "c-ho"))
            // Sessão HUMAN órfã sem binding (ignorada)
            dao.saveConversation(session("wa:human-orphan", step = "HUMAN", clientId = "c-orphan"))
            // clientId duplicado entre duas conversas ativas comuns (ambas precisam de atenção)
            dao.saveMessagingBinding(binding("wa:dup-a", clientId = "c-dup-active"))
            dao.saveMessagingBinding(binding("wa:dup-b", clientId = "c-dup-active"))
            // clientId duplicado onde uma está bloqueada (a ativa NÃO alerta)
            dao.saveMessagingBinding(binding("wa:dup-blk-a", clientId = "c-dup-blk"))
            dao.saveMessagingBinding(binding("wa:dup-blk-b", clientId = "c-dup-blk", blocked = true))
            // clientId vazio duplicado (ambas alertam) e null duplicado (nenhuma alerta)
            dao.saveMessagingBinding(binding("wa:empty-1", clientId = ""))
            dao.saveMessagingBinding(binding("wa:empty-2", clientId = ""))
            dao.saveMessagingBinding(binding("wa:null-1", clientId = null))
            dao.saveMessagingBinding(binding("wa:null-2", clientId = null))
            // Bloqueado com HUMAN (conta só como bloqueado)
            dao.saveMessagingBinding(binding("wa:blocked-human", clientId = "c-bh", blocked = true, paused = true))
            dao.saveConversation(session("wa:blocked-human", step = "HUMAN", clientId = "c-bh"))
        }
        // Valor cru não-zero (2) em blocked: Room lê como true e a query deve contar em blocked, nunca em needsYou.
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO messaging_bindings (conversationId, displayLabel, clientId, paused, lastSeenAt, automationSince, lastProcessedAt, blocked, invalidStreak, pausedAt) " +
                "VALUES ('wa:blocked-raw-2', 'Raw', 'c-raw', 0, $t0, 0, 0, 2, 0, 0)",
        )

        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        val allBindings = db.dao().allMessagingBindings()
        val allSessions = db.dao().allConversations()
        assertEquals(12, rows.count { !it.blocked })
        assertEquals(1, rows.count { it.blocked })
        assertEquals(3, rows.single { it.blocked }.rowCount)

        for (now in listOf(t0, t0 + PAUSE_AUTO_RESUME_MS - 1L, t0 + PAUSE_AUTO_RESUME_MS, t0 + PAUSE_AUTO_RESUME_MS * 2L)) {
            val expected = conversationStatusCounts(allBindings, allSessions, now)
            val status = readRobotStatus(context, db, sdkInt = 34, now = now)
            assertTrue(status.contagemConferida)
            assertEquals("needsYou em now=$now", expected.needsYou, status.pausedConversations)
            assertEquals("blocked em now=$now", expected.blocked, status.blockedConversations)
        }
        assertEquals(12, readRobotStatus(context, db, sdkInt = 34, now = t0 + PAUSE_AUTO_RESUME_MS - 1L).pausedConversations)
        assertEquals(8, readRobotStatus(context, db, sdkInt = 34, now = t0 + PAUSE_AUTO_RESUME_MS).pausedConversations)
    }

    @Test
    fun `robotStatusAttentionRows aggregates 50 blocked bindings into a single summary row`() = runBlocking {
        db.withTransaction {
            val dao = db.dao()
            for (i in 0 until 50) {
                dao.saveMessagingBinding(binding("wa:blk-$i", clientId = "c-blk-$i", blocked = true, paused = true))
            }
        }
        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals(1, rows.size)
        assertTrue(rows[0].blocked)
        assertEquals(50, rows[0].rowCount)
    }

    private suspend fun awaitInvalidation(
        database: AppDatabase,
        tables: Array<String>,
        write: suspend () -> Unit,
    ) {
        val notified = CountDownLatch(1)
        val observer = object : InvalidationTracker.Observer(tables) {
            override fun onInvalidated(tables: Set<String>) {
                notified.countDown()
            }
        }
        database.invalidationTracker.addObserver(observer)
        try {
            write()
            assertTrue("InvalidationTracker deve notificar alteração em ${tables.joinToString()}", notified.await(5, TimeUnit.SECONDS))
        } finally {
            database.invalidationTracker.removeObserver(observer)
        }
    }

    @Test
    fun `readConversationStatusCounts hits cache when database and clock stay within validity window`() = runBlocking {
        db.dao().saveMessagingBinding(binding("wa:p1", paused = true, pausedAt = t0))
        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }
        val mono = 1_000L

        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, t0 + 1_500L, mono + 1_500L, fetcher))
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, t0 + PAUSE_AUTO_RESUME_MS - 1L, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS - 1L, fetcher),
        )
        assertEquals(1, fetchCount.get())

        // Após o TTL monotônico curto, recomputa mesmo sem mudança no banco.
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, t0 + 6_000L, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS, fetcher),
        )
        assertEquals(2, fetchCount.get())
    }

    @Test
    fun `readConversationStatusCounts invalidates cache when pause expires and when fake clock moves backwards`() = runBlocking {
        db.dao().saveMessagingBinding(binding("wa:p1", paused = true, pausedAt = t0))
        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }
        val mono = 1_000L

        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(1, fetchCount.get())

        val expiry = t0 + PAUSE_AUTO_RESUME_MS
        assertEquals(ConversationStatusCounts(needsYou = 0, blocked = 0), readConversationStatusCounts(db, expiry, mono, fetcher))
        assertEquals(2, fetchCount.get())

        assertEquals(ConversationStatusCounts(needsYou = 0, blocked = 0), readConversationStatusCounts(db, expiry + 5_000L, mono, fetcher))
        assertEquals(2, fetchCount.get())

        // Relógio falso voltando antes do vencimento precisa recomputar e voltar a exibir needsYou = 1.
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, expiry - 1L, mono, fetcher))
        assertEquals(3, fetchCount.get())
    }

    @Test
    fun `readConversationStatusCounts handles mixed expired and active pause bounds accurately`() = runBlocking {
        val later = t0 + 2L * PAUSE_AUTO_RESUME_MS
        db.dao().saveMessagingBinding(binding("wa:early", clientId = "c-e", paused = true, pausedAt = t0))
        db.dao().saveMessagingBinding(binding("wa:late", clientId = "c-l", paused = true, pausedAt = later))
        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }
        val mono = 1_000L

        val mid = t0 + PAUSE_AUTO_RESUME_MS + 10_000L
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, mid, mono, fetcher))
        assertEquals(1, fetchCount.get())

        // Ainda dentro de [t0 + 1h, later + 1h) -> cache hit.
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, t0 + PAUSE_AUTO_RESUME_MS, mono, fetcher))
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, later + PAUSE_AUTO_RESUME_MS - 1L, mono, fetcher))
        assertEquals(1, fetchCount.get())

        // Cruzou o limite superior (later expirou) -> recomputa.
        assertEquals(ConversationStatusCounts(needsYou = 0, blocked = 0), readConversationStatusCounts(db, later + PAUSE_AUTO_RESUME_MS, mono, fetcher))
        assertEquals(2, fetchCount.get())

        // Voltou abaixo de t0 + 1h -> ambas ativas.
        assertEquals(ConversationStatusCounts(needsYou = 2, blocked = 0), readConversationStatusCounts(db, t0 + PAUSE_AUTO_RESUME_MS - 1L, mono, fetcher))
        assertEquals(3, fetchCount.get())
    }

    @Test
    fun `readConversationStatusCounts invalidates cache on same-connection Room DAO writes`() = runBlocking {
        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }
        val mono = 1_000L

        assertEquals(ConversationStatusCounts(0, 0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(1, fetchCount.get())

        awaitInvalidation(db, arrayOf("messaging_bindings")) {
            db.dao().saveMessagingBinding(binding("wa:h1", clientId = "c-h1"))
        }
        awaitInvalidation(db, arrayOf("conversation_sessions")) {
            db.dao().saveConversation(session("wa:h1", step = "HUMAN", clientId = "c-h1"))
        }
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(2, fetchCount.get())

        awaitInvalidation(db, arrayOf("conversation_sessions")) {
            db.dao().deleteConversation("wa:h1")
        }
        assertEquals(ConversationStatusCounts(0, 0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(3, fetchCount.get())
    }

    @Test(timeout = 30_000)
    fun `readConversationStatusCounts recovers from raw execSQL writes via monotonic TTL or refreshVersionsAsync`() = runBlocking {
        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }
        val mono = 1_000L

        assertEquals(ConversationStatusCounts(0, 0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(1, fetchCount.get())

        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO messaging_bindings (conversationId, displayLabel, clientId, paused, lastSeenAt, automationSince, lastProcessedAt, blocked, invalidStreak, pausedAt) " +
                "VALUES ('wa:raw', 'Raw', 'c-raw', 1, $t0, 0, 0, 0, 0, $t0)",
        )
        // Sem refreshVersionsAsync(), execSQL cru só sai do cache ao vencer o TTL monotônico curto.
        assertEquals(
            ConversationStatusCounts(0, 0),
            readConversationStatusCounts(db, t0, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS - 1L, fetcher),
        )
        assertEquals(1, fetchCount.get())
        assertEquals(
            ConversationStatusCounts(needsYou = 1, blocked = 0),
            readConversationStatusCounts(db, t0, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS, fetcher),
        )
        assertEquals(2, fetchCount.get())

        // Com refreshVersionsAsync(), o observer invalida imediatamente antes do TTL vencer.
        awaitInvalidation(db, arrayOf("messaging_bindings")) {
            db.openHelper.writableDatabase.execSQL("UPDATE messaging_bindings SET blocked = 1 WHERE conversationId = 'wa:raw'")
            db.invalidationTracker.refreshVersionsAsync()
        }
        assertEquals(
            ConversationStatusCounts(needsYou = 0, blocked = 1),
            readConversationStatusCounts(db, t0, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS, fetcher),
        )
        assertEquals(3, fetchCount.get())
    }

    @Test
    fun `readConversationStatusCounts refreshes cross-connection writes when monotonic TTL expires`() = runBlocking {
        val dbFile = File(temporary.newFolder("disk_db"), "robot-status-perf.db")
        val primaryDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
        val externalDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
        try {
            primaryDb.openHelper.writableDatabase
            externalDb.openHelper.writableDatabase
            val fetchCount = AtomicInteger(0)
            val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
                fetchCount.incrementAndGet()
                primaryDb.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
            }
            val mono = 1_000L

            assertEquals(ConversationStatusCounts(0, 0), readConversationStatusCounts(primaryDb, t0, mono, fetcher))
            assertEquals(ConversationStatusCounts(0, 0), readConversationStatusCounts(primaryDb, t0 + 1_500L, mono + 1_500L, fetcher))
            assertEquals(1, fetchCount.get())

            // Outra instância Room sem multi-instance invalidation: cache single-process não depende de pragma_data_version;
            // ao vencer o TTL monotônico curto, a leitura recomputa e enxerga o commit externo.
            externalDb.dao().saveMessagingBinding(binding("wa:ext", clientId = "c-ext", paused = true, pausedAt = t0))
            assertEquals(
                ConversationStatusCounts(0, 0),
                readConversationStatusCounts(primaryDb, t0 + 3_000L, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS - 1L, fetcher),
            )
            assertEquals(1, fetchCount.get())
            assertEquals(
                ConversationStatusCounts(needsYou = 1, blocked = 0),
                readConversationStatusCounts(primaryDb, t0 + 3_000L, mono + STATUS_COUNTS_CACHE_MAX_TTL_MS, fetcher),
            )
            assertEquals(2, fetchCount.get())
        } finally {
            externalDb.close()
            primaryDb.close()
        }
    }

    @Test
    fun `readRobotStatus invalidates cache and sets contagemConferida false after DROP TABLE`() = runBlocking {
        db.dao().saveMessagingBinding(binding("wa:p1", paused = true, pausedAt = t0))
        val healthy = readRobotStatus(context, db, sdkInt = 34, now = t0)
        assertTrue(healthy.contagemConferida)
        assertEquals(1, healthy.pausedConversations)

        db.openHelper.writableDatabase.execSQL("DROP TABLE conversation_sessions")
        val broken = readRobotStatus(context, db, sdkInt = 34, now = t0)
        assertFalse(broken.contagemConferida)
        assertEquals(0, broken.pausedConversations)
        assertEquals(0, broken.blockedConversations)
        assertTrue(broken.isActive)
    }

    @Test
    fun `pausedAt near Long MAX_VALUE and negative pausedAt avoid overflow and match pauseExpired`() = runBlocking {
        val boundary = Long.MAX_VALUE - PAUSE_AUTO_RESUME_MS
        val bindings = listOf(
            binding("wa:boundary", clientId = "c-b", paused = true, pausedAt = boundary),
            binding("wa:overflow", clientId = "c-o", paused = true, pausedAt = boundary + 1L),
            binding("wa:negative", clientId = "c-n", paused = true, pausedAt = -10L),
            binding("wa:future", clientId = "c-f", paused = true, pausedAt = t0 + 10_000L),
        )
        db.withTransaction {
            for (item in bindings) db.dao().saveMessagingBinding(item)
        }
        val fetchCount = AtomicInteger(0)
        val fetcher: suspend () -> List<RobotStatusAttentionRow> = {
            fetchCount.incrementAndGet()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        }
        val mono = 1_000L

        assertEquals(conversationStatusCounts(bindings, emptyList(), t0), readConversationStatusCounts(db, t0, mono, fetcher))
        assertEquals(1, fetchCount.get())
        assertEquals(conversationStatusCounts(bindings, emptyList(), Long.MAX_VALUE - 1L), readConversationStatusCounts(db, Long.MAX_VALUE - 1L, mono, fetcher))
        assertEquals(2, fetchCount.get())
        assertEquals(conversationStatusCounts(bindings, emptyList(), Long.MAX_VALUE), readConversationStatusCounts(db, Long.MAX_VALUE, mono, fetcher))
        assertEquals(3, fetchCount.get())
        assertEquals(3, readConversationStatusCounts(db, t0 + 10_000L + PAUSE_AUTO_RESUME_MS, mono, fetcher).needsYou)
        assertEquals(4, fetchCount.get())
        assertEquals(2, readConversationStatusCounts(db, Long.MAX_VALUE, mono, fetcher).needsYou)
        assertEquals(5, fetchCount.get())
        // Segunda leitura no mesmo limite [Long.MAX_VALUE, null) deve reaproveitar o cache sem nova consulta.
        assertEquals(2, readConversationStatusCounts(db, Long.MAX_VALUE, mono, fetcher).needsYou)
        assertEquals(5, fetchCount.get())
    }

    @Test
    fun `readConversationStatusCounts rethrows CancellationException without corrupting cached counts`() = runBlocking {
        val mono = 1_000L
        db.dao().saveMessagingBinding(binding("wa:p1", clientId = "c-1", paused = true, pausedAt = t0))
        assertEquals(ConversationStatusCounts(needsYou = 1, blocked = 0), readConversationStatusCounts(db, t0, mono))

        awaitInvalidation(db, arrayOf("messaging_bindings")) {
            db.dao().saveMessagingBinding(binding("wa:p2", clientId = "c-2", paused = true, pausedAt = t0))
        }
        val cancelled = try {
            readConversationStatusCounts(db, t0, mono) { throw CancellationException("cancelled") }
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue("CancellationException deve ser relançada", cancelled)
        assertEquals(ConversationStatusCounts(needsYou = 2, blocked = 0), readConversationStatusCounts(db, t0, mono))
    }
}
