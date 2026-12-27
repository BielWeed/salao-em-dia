package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.DEVOLVIDA_EVENT_PREFIX
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.conversationStatusCounts
import com.barberflow.app.messaging.evaluateStatusAttentionRows
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regressoes do lote 0.5.100-dao-index-fix: indice em robotStatusAttentionRows e throttle de pruneOldInboundEvents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DaoIndexFix05100Test {
    private val dayMs = 86_400_000L
    private val baseNow = 100L * dayMs
    private val hourMs = ConversationBindings.PRUNE_INTERVAL_MS

    private fun waId(index: Int): String = "wa:" + index.toString(16).padStart(64, '0')

    private fun withInMemoryDb(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            db.openHelper.writableDatabase
            block(db)
        } finally {
            db.close()
        }
    }

    private fun queryPlanDetails(db: SupportSQLiteDatabase, sql: String): String {
        val lines = mutableListOf<String>()
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            val detailIdx = cursor.getColumnIndexOrThrow("detail")
            while (cursor.moveToNext()) {
                lines.add(cursor.getString(detailIdx))
            }
        }
        return lines.joinToString("\n")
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
        lastSeenAt = baseNow,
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
        updatedAt = baseNow,
        bookingKey = "bk-$id",
    )

    private fun insertRawBlocked(db: SupportSQLiteDatabase, id: String, clientId: String, rawBlocked: Int) {
        db.execSQL(
            "INSERT INTO messaging_bindings " +
                "(conversationId, displayLabel, clientId, paused, lastSeenAt, automationSince, lastProcessedAt, blocked, invalidStreak, pausedAt) " +
                "VALUES ('$id', 'Raw-$rawBlocked', '$clientId', 0, $baseNow, 0, 0, $rawBlocked, 0, 0)",
        )
    }

    private fun attentionQuerySql(loopBreakerLimit: Int): String =
        "SELECT b.blocked AS blocked, b.clientId AS clientId, b.paused AS paused, b.invalidStreak AS invalidStreak, " +
            "b.pausedAt AS pausedAt, s.step AS sessionStep, 1 AS rowCount " +
            "FROM messaging_bindings b " +
            "LEFT JOIN conversation_sessions s ON s.conversationId = b.conversationId AND s.step = 'HUMAN' " +
            "WHERE b.blocked = 0 " +
            "AND (" +
            "b.paused != 0 " +
            "OR b.invalidStreak >= $loopBreakerLimit " +
            "OR s.conversationId IS NOT NULL " +
            "OR (" +
            "b.clientId IS NOT NULL " +
            "AND EXISTS (" +
            "SELECT 1 FROM messaging_bindings b2 " +
            "WHERE b2.blocked = 0 " +
            "AND b2.clientId = b.clientId " +
            "AND b2.conversationId != b.conversationId" +
            ")" +
            ")" +
            ") " +
            "UNION ALL " +
            "SELECT 1 AS blocked, CAST(NULL AS TEXT) AS clientId, 0 AS paused, 0 AS invalidStreak, " +
            "0 AS pausedAt, CAST(NULL AS TEXT) AS sessionStep, " +
            "(SELECT COUNT(*) FROM messaging_bindings WHERE blocked < 0) + " +
            "(SELECT COUNT(*) FROM messaging_bindings WHERE blocked > 0) AS rowCount"

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows uses covering index seeks for non-zero blocked`() = withInMemoryDb { db ->
        val writable = db.openHelper.writableDatabase
        db.withTransaction {
            val dao = db.dao()
            for (i in 0 until 500) {
                dao.saveMessagingBinding(binding(waId(i), clientId = "c-ok-$i"))
            }
            for (i in 500 until 510) {
                dao.saveMessagingBinding(binding(waId(i), clientId = "c-blk-$i", blocked = true))
            }
        }
        val plan = queryPlanDetails(writable, attentionQuerySql(OperationalMessageProcessor.LOOP_BREAKER_LIMIT))
        val seekLt = Regex(
            """SEARCH (?:TABLE )?messaging_bindings USING COVERING INDEX """ +
                """index_messaging_bindings_blocked_lastSeenAt \(blocked<(?:0|\?)\)""",
        )
        val seekGt = Regex(
            """SEARCH (?:TABLE )?messaging_bindings USING COVERING INDEX """ +
                """index_messaging_bindings_blocked_lastSeenAt \(blocked>(?:0|\?)\)""",
        )
        val fullScan = Regex("""\bSCAN (?:TABLE )?messaging_bindings\b""")
        assertTrue(
            "Ramo de bloqueados deve buscar blocked < 0 no indice de cobertura: $plan",
            seekLt.containsMatchIn(plan),
        )
        assertTrue(
            "Ramo de bloqueados deve buscar blocked > 0 no indice de cobertura: $plan",
            seekGt.containsMatchIn(plan),
        )
        assertFalse(
            "Nao deve fazer SCAN em messaging_bindings: $plan",
            fullScan.containsMatchIn(plan),
        )
        assertTrue(
            "Subconsulta de duplicidade deve manter indice clientId_blocked: $plan",
            plan.contains("index_messaging_bindings_clientId_blocked"),
        )
        assertTrue(
            "LEFT JOIN em conversation_sessions deve manter busca pela chave primaria: $plan",
            plan.contains("sqlite_autoindex_conversation_sessions_1"),
        )
    }

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows counts blocked one two and negative values`() = withInMemoryDb { db ->
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        db.withTransaction {
            dao.saveMessagingBinding(binding("wa:active", clientId = "c-active"))
            dao.saveMessagingBinding(binding("wa:blk-1", clientId = "c-blk-1", blocked = true))
            dao.saveMessagingBinding(binding("wa:paused", clientId = "c-paused", paused = true, pausedAt = baseNow))
            dao.saveMessagingBinding(binding("wa:human", clientId = "c-human"))
            dao.saveConversation(session("wa:human", step = "HUMAN", clientId = "c-human"))
            dao.saveMessagingBinding(binding("wa:streak-3", clientId = "c-s3", invalidStreak = 3))
            dao.saveMessagingBinding(binding("wa:dup-a", clientId = "c-dup"))
            dao.saveMessagingBinding(binding("wa:dup-b", clientId = "c-dup"))
            dao.saveMessagingBinding(binding("wa:empty-1", clientId = ""))
            dao.saveMessagingBinding(binding("wa:empty-2", clientId = ""))
            dao.saveMessagingBinding(binding("wa:null-1", clientId = null))
            dao.saveMessagingBinding(binding("wa:null-2", clientId = null))
            // Conversas ativas compartilhando clientId com bloqueados crus nao devem alertar.
            dao.saveMessagingBinding(binding("wa:share-raw-2", clientId = "c-raw-2"))
            dao.saveMessagingBinding(binding("wa:share-raw-neg", clientId = "c-raw-neg"))
        }
        insertRawBlocked(writable, "wa:blk-raw-2", "c-raw-2", 2)
        insertRawBlocked(writable, "wa:blk-raw-999", "c-raw-999", 999)
        insertRawBlocked(writable, "wa:blk-raw-neg-1", "c-raw-neg", -1)
        insertRawBlocked(writable, "wa:blk-raw-neg-5", "c-raw-neg-5", -5)

        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals(1, rows.count { it.blocked })
        assertEquals(5, rows.single { it.blocked }.rowCount)
        assertEquals(7, rows.count { !it.blocked })

        val allBindings = dao.allMessagingBindings()
        val allSessions = dao.allConversations()
        for (now in listOf(baseNow, baseNow + PAUSE_AUTO_RESUME_MS - 1L, baseNow + PAUSE_AUTO_RESUME_MS)) {
            val expected = conversationStatusCounts(allBindings, allSessions, now)
            val actual = evaluateStatusAttentionRows(rows, now).counts
            assertEquals("Divergencia em now=$now", expected, actual)
        }
        assertEquals(7, evaluateStatusAttentionRows(rows, baseNow + PAUSE_AUTO_RESUME_MS - 1L).counts.needsYou)
        assertEquals(6, evaluateStatusAttentionRows(rows, baseNow + PAUSE_AUTO_RESUME_MS).counts.needsYou)
    }

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows on empty table returns single zero blocked row`() = withInMemoryDb { db ->
        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals(1, rows.size)
        val summary = rows.single()
        assertTrue(summary.blocked)
        assertNull(summary.clientId)
        assertFalse(summary.paused)
        assertEquals(0, summary.invalidStreak)
        assertEquals(0L, summary.pausedAt)
        assertNull(summary.sessionStep)
        assertEquals(0, summary.rowCount)
    }

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows ignores 2000 active bindings and counts mixed`() = withInMemoryDb { db ->
        val writable = db.openHelper.writableDatabase
        db.withTransaction {
            val dao = db.dao()
            for (i in 0 until 2_000) {
                val id = "wa:ok-$i"
                dao.saveMessagingBinding(binding(id, clientId = "c-ok-$i"))
                dao.saveConversation(session(id, step = "COMPLETE", clientId = "c-ok-$i"))
            }
            for (i in 0 until 3) {
                dao.saveMessagingBinding(binding("wa:b-$i", clientId = "c-b-$i", blocked = true))
            }
            dao.saveMessagingBinding(binding("wa:p-1", clientId = "c-p-1", paused = true, pausedAt = baseNow))
            dao.saveMessagingBinding(binding("wa:h-1", clientId = "c-h-1"))
            dao.saveConversation(session("wa:h-1", step = "HUMAN", clientId = "c-h-1"))
        }
        insertRawBlocked(writable, "wa:b-raw-2", "c-b-raw-2", 2)
        insertRawBlocked(writable, "wa:b-raw-neg", "c-b-raw-neg", -1)

        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals(2, rows.count { !it.blocked })
        assertEquals(1, rows.count { it.blocked })
        assertEquals(5, rows.single { it.blocked }.rowCount)
    }

    @Test(timeout = 30_000)
    fun `observe throttles pruneOldInboundEvents within one hour per db`() = withInMemoryDb { db ->
        val dao = db.dao()
        val chat = waId(10)
        val permanentKey = "${DEVOLVIDA_EVENT_PREFIX}$chat:1"
        dao.insertEvent(InboundEventEntity(permanentKey, 0L))
        dao.insertEvent(InboundEventEntity("old-1", 0L))

        // 1a chamada no banco poda imediatamente e preserva a marca permanente.
        ConversationBindings(db).observe(chat, "Ana", baseNow)
        assertEquals(0, dao.inboundEventCount("old-1"))
        assertEquals(1, dao.inboundEventCount(permanentKey))

        // Antes de completar 1h, nova instancia no mesmo banco pula a poda de inbound_events.
        dao.insertEvent(InboundEventEntity("old-2", 0L))
        ConversationBindings(db).observe(chat, "Ana", baseNow + hourMs - 1L)
        assertEquals(1, dao.inboundEventCount("old-2"))
        assertEquals(1, dao.inboundEventCount(permanentKey))

        // Ao completar 1h, poda novamente e preserva a marca permanente.
        ConversationBindings(db).observe(chat, "Ana", baseNow + hourMs)
        assertEquals(0, dao.inboundEventCount("old-2"))
        assertEquals(1, dao.inboundEventCount(permanentKey))
    }

    @Test(timeout = 30_000)
    fun `observe prunes old inbound events again when clock moves backward`() = withInMemoryDb { db ->
        val dao = db.dao()
        val chat = waId(11)
        dao.insertEvent(InboundEventEntity("old-initial", 0L))

        ConversationBindings(db).observe(chat, "Ana", baseNow)
        assertEquals(0, dao.inboundEventCount("old-initial"))

        // Dentro da janela de 1h: nao poda.
        dao.insertEvent(InboundEventEntity("old-backward", 0L))
        ConversationBindings(db).observe(chat, "Ana", baseNow + hourMs / 2L)
        assertEquals(1, dao.inboundEventCount("old-backward"))

        // Recuo do relogio abaixo da ultima poda: poda imediatamente e reinicia o marco.
        val backwardNow = baseNow - 1_000L
        ConversationBindings(db).observe(chat, "Ana", backwardNow)
        assertEquals(0, dao.inboundEventCount("old-backward"))

        // Logo apos o recuo (1 min depois), o throttle volta a valer.
        dao.insertEvent(InboundEventEntity("old-after-backward", 0L))
        ConversationBindings(db).observe(chat, "Ana", backwardNow + 60_000L)
        assertEquals(1, dao.inboundEventCount("old-after-backward"))
    }

    @Test(timeout = 30_000)
    fun `observe retries pruneOldInboundEvents after transaction rollback`() = withInMemoryDb { db ->
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        val chat = waId(12)
        dao.insertEvent(InboundEventEntity("old-rollback", 0L))
        writable.execSQL(
            "CREATE TRIGGER fail_insert_binding BEFORE INSERT ON messaging_bindings " +
                "BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )

        val failure = try {
            ConversationBindings(db).observe(chat, "Ana", baseNow)
            null
        } catch (err: SQLiteException) {
            err
        }
        assertNotNull("Rollback da transacao deve propagar SQLiteException", failure)
        assertEquals(1, dao.inboundEventCount("old-rollback"))

        writable.execSQL("DROP TRIGGER fail_insert_binding")
        // Mesmo 1 min depois, o marco nao foi gravado no rollback, entao a proxima chamada poda.
        ConversationBindings(db).observe(chat, "Ana", baseNow + 60_000L)
        assertEquals(0, dao.inboundEventCount("old-rollback"))
    }
}
