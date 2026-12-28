package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.messaging.conversationStatusCounts
import com.barberflow.app.messaging.evaluateStatusAttentionRows
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regressoes do lote 0.5.101-dao-attention-cte: CTE + UNION em robotStatusAttentionRows sem alterar schema Room 18. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DaoAttentionCte05101Test {
    private val dayMs = 86_400_000L
    private val baseNow = 100L * dayMs

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun waId(index: Int): String = "wa:" + index.toString(16).padStart(64, '0')

    private fun queryPlanDetails(sqlite: SupportSQLiteDatabase, sql: String): String {
        val lines = mutableListOf<String>()
        sqlite.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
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

    private fun insertRawBinding(
        sqlite: SupportSQLiteDatabase,
        id: String,
        clientId: String,
        rawPaused: Int = 0,
        rawBlocked: Int = 0,
        invalidStreak: Int = 0,
        pausedAt: Long = 0L,
    ) {
        sqlite.execSQL(
            "INSERT INTO messaging_bindings " +
                "(conversationId, displayLabel, clientId, paused, lastSeenAt, automationSince, lastProcessedAt, blocked, invalidStreak, pausedAt) " +
                "VALUES ('$id', 'Raw-$id', '$clientId', $rawPaused, $baseNow, 0, 0, $rawBlocked, $invalidStreak, $pausedAt)",
        )
    }

    private fun attentionCteQuerySql(loopBreakerLimit: Int): String =
        "WITH dup_clients AS (" +
            "SELECT clientId FROM messaging_bindings " +
            "WHERE clientId IS NOT NULL AND +blocked = 0 " +
            "GROUP BY clientId HAVING COUNT(*) > 1" +
            "), " +
            "matched_ids AS (" +
            "SELECT conversationId FROM messaging_bindings " +
            "WHERE blocked = 0 AND (paused != 0 OR invalidStreak >= $loopBreakerLimit) " +
            "UNION " +
            "SELECT b.conversationId FROM conversation_sessions s " +
            "CROSS JOIN messaging_bindings b " +
            "WHERE s.step = 'HUMAN' AND b.conversationId = s.conversationId AND b.blocked = 0 " +
            "UNION " +
            "SELECT b.conversationId FROM dup_clients d " +
            "CROSS JOIN messaging_bindings b " +
            "WHERE b.clientId = d.clientId AND b.blocked = 0" +
            ") " +
            "SELECT b.blocked AS blocked, b.clientId AS clientId, b.paused AS paused, b.invalidStreak AS invalidStreak, " +
            "b.pausedAt AS pausedAt, s.step AS sessionStep, 1 AS rowCount " +
            "FROM matched_ids m " +
            "INNER JOIN messaging_bindings b ON b.conversationId = m.conversationId " +
            "LEFT JOIN conversation_sessions s ON s.conversationId = b.conversationId AND s.step = 'HUMAN' " +
            "UNION ALL " +
            "SELECT 1 AS blocked, CAST(NULL AS TEXT) AS clientId, 0 AS paused, 0 AS invalidStreak, " +
            "0 AS pausedAt, CAST(NULL AS TEXT) AS sessionStep, " +
            "(SELECT COUNT(*) FROM messaging_bindings WHERE blocked < 0) + " +
            "(SELECT COUNT(*) FROM messaging_bindings WHERE blocked > 0) AS rowCount"

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows CTE plan avoids correlated subquery and uses expected indices`() = runBlocking {
        val writable = db.openHelper.writableDatabase
        db.withTransaction {
            val dao = db.dao()
            for (i in 0 until 500) {
                val id = waId(i)
                dao.saveMessagingBinding(binding(id, clientId = "c-ok-$i"))
                dao.saveConversation(session(id, step = "COMPLETE", clientId = "c-ok-$i"))
            }
            for (i in 500 until 510) {
                dao.saveMessagingBinding(binding(waId(i), clientId = "c-blk-$i", blocked = true))
            }
            dao.saveMessagingBinding(binding("wa:human", clientId = "c-human"))
            dao.saveConversation(session("wa:human", step = "HUMAN", clientId = "c-human"))
            dao.saveMessagingBinding(binding("wa:dup-1", clientId = "c-dup"))
            dao.saveMessagingBinding(binding("wa:dup-2", clientId = "c-dup"))
        }

        val sql = attentionCteQuerySql(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        val plans = mutableListOf(queryPlanDetails(writable, sql))
        writable.execSQL("ANALYZE")
        plans.add(queryPlanDetails(writable, sql))

        val seekLt = Regex(
            """SEARCH (?:TABLE )?messaging_bindings USING COVERING INDEX """ +
                """index_messaging_bindings_blocked_lastSeenAt \(blocked<(?:0|\?)\)""",
        )
        val seekGt = Regex(
            """SEARCH (?:TABLE )?messaging_bindings USING COVERING INDEX """ +
                """index_messaging_bindings_blocked_lastSeenAt \(blocked>(?:0|\?)\)""",
        )
        for (plan in plans) {
            assertFalse(
                "CTE nao deve usar CORRELATED SCALAR SUBQUERY: $plan",
                plan.contains("CORRELATED SCALAR SUBQUERY"),
            )
            assertFalse(
                "dup_clients nao deve criar TEMP B-TREE FOR GROUP BY: $plan",
                plan.contains("USE TEMP B-TREE FOR GROUP BY"),
            )
            assertFalse(
                "Join de dup_clients nao deve criar AUTOMATIC COVERING INDEX: $plan",
                plan.contains("AUTOMATIC COVERING INDEX"),
            )
            assertTrue(
                "Ramo HUMAN deve usar index_conversation_sessions_step: $plan",
                plan.contains("index_conversation_sessions_step"),
            )
            assertTrue(
                "Ramo de duplicados deve usar index_messaging_bindings_clientId_blocked: $plan",
                plan.contains("index_messaging_bindings_clientId_blocked"),
            )
            assertTrue(
                "Ramo de bloqueados deve manter seek blocked < 0 no indice de cobertura: $plan",
                seekLt.containsMatchIn(plan),
            )
            assertTrue(
                "Ramo de bloqueados deve manter seek blocked > 0 no indice de cobertura: $plan",
                seekGt.containsMatchIn(plan),
            )
            assertTrue(
                "Projecao final deve consultar conversation_sessions pela chave primaria: $plan",
                plan.contains("sqlite_autoindex_conversation_sessions_1"),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows deduplicates conversation matching all branches simultaneously`() = runBlocking {
        val writable = db.openHelper.writableDatabase
        val dao = db.dao()
        db.withTransaction {
            dao.saveMessagingBinding(
                binding("wa:all-1", clientId = "c-multi", paused = true, invalidStreak = 5, pausedAt = baseNow),
            )
            dao.saveConversation(session("wa:all-1", step = "HUMAN", clientId = "c-multi"))
            dao.saveConversation(session("wa:all-2", step = "HUMAN", clientId = "c-multi"))
        }
        // paused = -1 cru + streak = 3 + HUMAN + mesmo clientId de wa:all-1 (casa todos os 3 ramos).
        insertRawBinding(
            sqlite = writable,
            id = "wa:all-2",
            clientId = "c-multi",
            rawPaused = -1,
            rawBlocked = 0,
            invalidStreak = 3,
            pausedAt = baseNow,
        )

        val rows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        val activeRows = rows.filter { !it.blocked }
        assertEquals("Cada conversa deve voltar uma unica vez mesmo casando os 3 ramos", 2, activeRows.size)
        assertTrue(activeRows.all { it.clientId == "c-multi" && it.paused && it.sessionStep == "HUMAN" && it.rowCount == 1 })
        assertEquals(setOf(3, 5), activeRows.map { it.invalidStreak }.toSet())
        assertEquals(0, rows.single { it.blocked }.rowCount)

        val expected = conversationStatusCounts(dao.allMessagingBindings(), dao.allConversations(), baseNow)
        assertEquals(expected, evaluateStatusAttentionRows(rows, baseNow).counts)
    }

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows handles empty and only-blocked tables with single sentinel row`() = runBlocking {
        val writable = db.openHelper.writableDatabase
        val dao = db.dao()

        val emptyRows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals(1, emptyRows.size)
        val emptySummary = emptyRows.single()
        assertTrue(emptySummary.blocked)
        assertNull(emptySummary.clientId)
        assertFalse(emptySummary.paused)
        assertEquals(0, emptySummary.invalidStreak)
        assertEquals(0L, emptySummary.pausedAt)
        assertNull(emptySummary.sessionStep)
        assertEquals(0, emptySummary.rowCount)

        // Apenas bloqueados (incluindo valores crus negativos e > 1, com paused/streak/HUMAN/clientId duplicado).
        insertRawBinding(writable, "wa:b-neg5", "c-dup-blk", rawPaused = 1, rawBlocked = -5, invalidStreak = 5, pausedAt = baseNow)
        insertRawBinding(writable, "wa:b-neg1", "c-dup-blk", rawPaused = -1, rawBlocked = -1, invalidStreak = 3, pausedAt = baseNow)
        insertRawBinding(writable, "wa:b-1", "c-b1", rawPaused = 1, rawBlocked = 1, invalidStreak = 4, pausedAt = baseNow)
        insertRawBinding(writable, "wa:b-2", "c-b2", rawPaused = 0, rawBlocked = 2, invalidStreak = 0, pausedAt = 0L)
        insertRawBinding(writable, "wa:b-999", "c-b999", rawPaused = 1, rawBlocked = 999, invalidStreak = 9, pausedAt = baseNow)
        dao.saveConversation(session("wa:b-neg5", step = "HUMAN", clientId = "c-dup-blk"))
        dao.saveConversation(session("wa:b-999", step = "HUMAN", clientId = "c-b999"))

        val onlyBlockedRows = db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        assertEquals(1, onlyBlockedRows.size)
        val blockedSummary = onlyBlockedRows.single()
        assertTrue(blockedSummary.blocked)
        assertNull(blockedSummary.clientId)
        assertEquals(5, blockedSummary.rowCount)
    }

    @Test(timeout = 30_000)
    fun `robotStatusAttentionRows matches conversationStatusCounts across all edge cases`() = runBlocking {
        val writable = db.openHelper.writableDatabase
        val dao = db.dao()
        db.withTransaction {
            for (i in 0 until 200) {
                val id = "wa:ok-$i"
                dao.saveMessagingBinding(binding(id, clientId = "c-ok-$i"))
                dao.saveConversation(session(id, step = "COMPLETE", clientId = "c-ok-$i"))
            }
            dao.saveMessagingBinding(binding("wa:paused-1", clientId = "c-p1", paused = true, pausedAt = baseNow))
            dao.saveMessagingBinding(binding("wa:streak-0", clientId = "c-s0", invalidStreak = 0))
            dao.saveMessagingBinding(binding("wa:streak-2", clientId = "c-s2", invalidStreak = 2))
            dao.saveMessagingBinding(binding("wa:streak-3", clientId = "c-s3", invalidStreak = 3))
            dao.saveMessagingBinding(binding("wa:streak-5", clientId = "c-s5", invalidStreak = 5))
            dao.saveMessagingBinding(binding("wa:human", clientId = "c-h"))
            dao.saveConversation(session("wa:human", step = "HUMAN", clientId = "c-h"))
            dao.saveMessagingBinding(binding("wa:menu", clientId = "c-m"))
            dao.saveConversation(session("wa:menu", step = "MENU", clientId = "c-m"))
            // Sessao HUMAN orfa sem binding deve ser ignorada.
            dao.saveConversation(session("wa:human-orphan", step = "HUMAN", clientId = "c-orphan"))
            // clientId duplicado entre duas ativas -> ambas alertam.
            dao.saveMessagingBinding(binding("wa:dup-a", clientId = "c-dup"))
            dao.saveMessagingBinding(binding("wa:dup-b", clientId = "c-dup"))
            // clientId vazio duplicado entre duas ativas -> ambas alertam.
            dao.saveMessagingBinding(binding("wa:empty-a", clientId = ""))
            dao.saveMessagingBinding(binding("wa:empty-b", clientId = ""))
            // clientId null duplicado -> nenhuma alerta.
            dao.saveMessagingBinding(binding("wa:null-a", clientId = null))
            dao.saveMessagingBinding(binding("wa:null-b", clientId = null))
            // clientId compartilhado entre 1 ativa e 1 bloqueada -> ativa NAO alerta.
            dao.saveMessagingBinding(binding("wa:share-blk-1", clientId = "c-share-1"))
            dao.saveMessagingBinding(binding("wa:share-blk-2", clientId = "c-share-2"))
            dao.saveMessagingBinding(binding("wa:share-blk-neg", clientId = "c-share-neg"))
        }
        // paused = -1 cru (nao-zero -> conta como pausada).
        insertRawBinding(writable, "wa:paused-neg1", "c-pneg1", rawPaused = -1, rawBlocked = 0, pausedAt = baseNow)
        // Bloqueados crus em {-5, -1, 1, 2, 999}.
        insertRawBinding(writable, "wa:blk-1", "c-share-1", rawBlocked = 1)
        insertRawBinding(writable, "wa:blk-2", "c-share-2", rawBlocked = 2)
        insertRawBinding(writable, "wa:blk-neg1", "c-share-neg", rawBlocked = -1)
        insertRawBinding(writable, "wa:blk-neg5", "c-blk-neg5", rawBlocked = -5)
        insertRawBinding(writable, "wa:blk-999", "c-blk-999", rawPaused = 1, rawBlocked = 999, invalidStreak = 5)

        val rowsAt3 = db.clientesDao().robotStatusAttentionRows(3)
        // Esperado em limit=3: paused-1, paused-neg1, streak-3, streak-5, human, dup-a, dup-b, empty-a, empty-b = 9.
        assertEquals(9, rowsAt3.count { !it.blocked })
        assertEquals(1, rowsAt3.count { it.blocked })
        assertEquals(5, rowsAt3.single { it.blocked }.rowCount)

        // Com limit=5, streak-3 sai do Ramo 1 e restam 8 linhas ativas.
        val rowsAt5 = db.clientesDao().robotStatusAttentionRows(5)
        assertEquals(8, rowsAt5.count { !it.blocked })
        assertEquals(5, rowsAt5.single { it.blocked }.rowCount)

        val allBindings = dao.allMessagingBindings()
        val allSessions = dao.allConversations()
        for (now in listOf(baseNow, baseNow + PAUSE_AUTO_RESUME_MS - 1L, baseNow + PAUSE_AUTO_RESUME_MS)) {
            val expected = conversationStatusCounts(allBindings, allSessions, now)
            val actual = evaluateStatusAttentionRows(rowsAt3, now).counts
            assertEquals("Divergencia em now=$now", expected, actual)
        }
    }
}
