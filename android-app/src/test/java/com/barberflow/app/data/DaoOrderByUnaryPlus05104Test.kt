package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/** Regressoes do lote 0.5.104-dao-orderby-unary-plus: operador unario + no ORDER BY em 4 queries do BarberDao sem alterar schema Room 18. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DaoOrderByUnaryPlus05104Test {
    private data class CapturedQuery(val sql: String, val bindArgs: List<Any?>)

    private val hourMs = 3_600_000L
    private val baseNow = 1_700_000_000_000L

    private lateinit var db: AppDatabase
    private val capturedQueries = CopyOnWriteArrayList<CapturedQuery>()

    @Before
    fun setUp() {
        capturedQueries.clear()
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        )
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, bindArgs ->
                    capturedQueries.add(CapturedQuery(sql, bindArgs.toList()))
                },
                Executor { it.run() },
            )
            .build()
        db.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun appointment(
        id: String,
        professionalId: String = "p1",
        startsAtEpochMs: Long,
        endsAtEpochMs: Long,
        status: String = "CONFIRMED",
        clientId: String = "c1",
        serviceId: String = "s1",
    ) = AppointmentEntity(
        id = id,
        clientId = clientId,
        professionalId = professionalId,
        serviceId = serviceId,
        startsAtEpochMs = startsAtEpochMs,
        endsAtEpochMs = endsAtEpochMs,
        status = status,
    )

    private fun session(
        conversationId: String,
        step: String,
        updatedAt: Long,
        clientId: String = "c-$conversationId",
        paused: Boolean = false,
        bookingKey: String = "bk-$conversationId",
    ) = ConversationSessionEntity(
        conversationId = conversationId,
        clientId = clientId,
        step = step,
        service = null,
        professional = null,
        date = null,
        time = null,
        paused = paused,
        updatedAt = updatedAt,
        bookingKey = bookingKey,
    )

    private suspend fun captureSingleSelectForTable(
        table: String,
        block: suspend () -> Unit,
    ): CapturedQuery {
        capturedQueries.clear()
        block()
        val tablePattern = Regex("""\bFROM\s+${Regex.escape(table)}\b""", RegexOption.IGNORE_CASE)
        val selects = capturedQueries.filter {
            val trimmed = it.sql.trimStart()
            trimmed.startsWith("SELECT", ignoreCase = true) && tablePattern.containsMatchIn(trimmed)
        }
        assertEquals("Esperava exatamente 1 SELECT em $table capturado: $selects", 1, selects.size)
        return selects.single()
    }

    private fun explainQueryPlan(sqlite: SupportSQLiteDatabase, captured: CapturedQuery): String {
        val nonNullArgs: Array<Any> = captured.bindArgs.map { requireNotNull(it) }.toTypedArray()
        val query = if (nonNullArgs.isEmpty()) {
            SimpleSQLiteQuery("EXPLAIN QUERY PLAN ${captured.sql}")
        } else {
            SimpleSQLiteQuery("EXPLAIN QUERY PLAN ${captured.sql}", nonNullArgs)
        }
        val lines = mutableListOf<String>()
        sqlite.query(query).use { cursor ->
            val detailIdx = cursor.getColumnIndexOrThrow("detail")
            while (cursor.moveToNext()) {
                lines.add(cursor.getString(detailIdx))
            }
        }
        return lines.joinToString("\n")
    }

    @Test(timeout = 30_000)
    fun `appointments ORDER BY unary plus queries use endsAtEpochMs indices before and after ANALYZE`() = runBlocking {
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        db.withTransaction {
            val seed = mutableListOf<AppointmentEntity>()
            for (i in 0 until 1_500) {
                val start = baseNow - (i + 2).toLong() * hourMs
                seed.add(appointment("past-p1-$i", "p1", start, start + hourMs / 2L))
            }
            for (i in 0 until 5) {
                val start = baseNow + (i + 1).toLong() * hourMs
                seed.add(appointment("fut-p1-$i", "p1", start, start + hourMs / 2L))
            }
            seed.add(appointment("fut-p2-0", "p2", baseNow + hourMs, baseNow + hourMs + hourMs / 2L))
            dao.insertAppointments(seed)
        }

        val windowStart = baseNow
        val windowEnd = baseNow + 3L * hourMs
        val fullScan = Regex("""\bSCAN (?:TABLE )?appointments\b""")

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            var proResult: List<AppointmentEntity> = emptyList()
            val proCaptured = captureSingleSelectForTable("appointments") {
                proResult = dao.futureConfirmedAppointmentsForProfessional("p1", baseNow)
            }
            assertEquals(
                "futureConfirmedAppointmentsForProfessional ($phase)",
                listOf("fut-p1-0", "fut-p1-1", "fut-p1-2", "fut-p1-3", "fut-p1-4"),
                proResult.map { it.id },
            )
            assertTrue(
                "SQL de futureConfirmedAppointmentsForProfessional deve conter ORDER BY +startsAtEpochMs,id: ${proCaptured.sql}",
                proCaptured.sql.contains("ORDER BY +startsAtEpochMs,id"),
            )
            val proPlan = explainQueryPlan(readable, proCaptured)
            assertTrue(
                "futureConfirmedAppointmentsForProfessional ($phase) deve usar index_appointments_professionalId_status_endsAtEpochMs: $proPlan",
                proPlan.contains("index_appointments_professionalId_status_endsAtEpochMs"),
            )
            assertFalse(
                "futureConfirmedAppointmentsForProfessional ($phase) nao deve usar indice de startsAtEpochMs: $proPlan",
                proPlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "futureConfirmedAppointmentsForProfessional ($phase) nao deve fazer SCAN em appointments: $proPlan",
                fullScan.containsMatchIn(proPlan),
            )

            var overlapResult: List<AppointmentEntity> = emptyList()
            val overlapCaptured = captureSingleSelectForTable("appointments") {
                overlapResult = dao.confirmedAppointmentsOverlapping(windowStart, windowEnd)
            }
            assertEquals(
                "confirmedAppointmentsOverlapping ($phase)",
                listOf("fut-p1-0", "fut-p2-0", "fut-p1-1"),
                overlapResult.map { it.id },
            )
            assertTrue(
                "SQL de confirmedAppointmentsOverlapping deve conter ORDER BY +startsAtEpochMs,id: ${overlapCaptured.sql}",
                overlapCaptured.sql.contains("ORDER BY +startsAtEpochMs,id"),
            )
            val overlapPlan = explainQueryPlan(readable, overlapCaptured)
            assertTrue(
                "confirmedAppointmentsOverlapping ($phase) deve usar index_appointments_status_endsAtEpochMs: $overlapPlan",
                overlapPlan.contains("index_appointments_status_endsAtEpochMs"),
            )
            assertFalse(
                "confirmedAppointmentsOverlapping ($phase) nao deve usar indice de startsAtEpochMs: $overlapPlan",
                overlapPlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "confirmedAppointmentsOverlapping ($phase) nao deve fazer SCAN em appointments: $overlapPlan",
                fullScan.containsMatchIn(overlapPlan),
            )

            var futureResult: List<AppointmentEntity> = emptyList()
            val futureCaptured = captureSingleSelectForTable("appointments") {
                futureResult = dao.futureConfirmedAppointments(baseNow)
            }
            assertEquals(
                "futureConfirmedAppointments ($phase)",
                listOf("fut-p1-0", "fut-p2-0", "fut-p1-1", "fut-p1-2", "fut-p1-3", "fut-p1-4"),
                futureResult.map { it.id },
            )
            assertTrue(
                "SQL de futureConfirmedAppointments deve conter ORDER BY +startsAtEpochMs,id: ${futureCaptured.sql}",
                futureCaptured.sql.contains("ORDER BY +startsAtEpochMs,id"),
            )
            val futurePlan = explainQueryPlan(readable, futureCaptured)
            assertTrue(
                "futureConfirmedAppointments ($phase) deve usar index_appointments_status_endsAtEpochMs: $futurePlan",
                futurePlan.contains("index_appointments_status_endsAtEpochMs"),
            )
            assertFalse(
                "futureConfirmedAppointments ($phase) nao deve usar indice de startsAtEpochMs: $futurePlan",
                futurePlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "futureConfirmedAppointments ($phase) nao deve fazer SCAN em appointments: $futurePlan",
                fullScan.containsMatchIn(futurePlan),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `humanConversationsFlow uses step index and avoids updatedAt scan before and after ANALYZE`() = runBlocking {
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        db.withTransaction {
            val seed = mutableListOf<ConversationSessionEntity>()
            for (i in 0 until 1_000) {
                seed.add(session("comp-$i", "COMPLETE", baseNow - (i + 1).toLong() * 1_000L))
            }
            for (i in 0 until 5) {
                seed.add(session("human-$i", "HUMAN", baseNow + (i + 1).toLong() * 1_000L))
            }
            dao.saveConversations(seed)
        }

        val fullScan = Regex("""\bSCAN (?:TABLE )?conversation_sessions\b""")

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            var humanResult: List<ConversationSessionEntity> = emptyList()
            val captured = captureSingleSelectForTable("conversation_sessions") {
                humanResult = dao.humanConversationsFlow().first()
            }
            assertEquals(
                "humanConversationsFlow ($phase)",
                listOf("human-4", "human-3", "human-2", "human-1", "human-0"),
                humanResult.map { it.conversationId },
            )
            assertTrue(
                "SQL de humanConversationsFlow deve conter ORDER BY updatedAt DESC,conversationId: ${captured.sql}",
                captured.sql.contains("ORDER BY updatedAt DESC,conversationId"),
            )
            val plan = explainQueryPlan(readable, captured)
            assertTrue(
                "humanConversationsFlow ($phase) deve usar index_conversation_sessions_step_updatedAt_conversationId: $plan",
                plan.contains("index_conversation_sessions_step_updatedAt_conversationId"),
            )
            assertFalse(
                "humanConversationsFlow ($phase) nao deve criar TEMP B-TREE: $plan",
                plan.contains("USE TEMP B-TREE"),
            )
            assertFalse(
                "humanConversationsFlow ($phase) nao deve usar index_conversation_sessions_updatedAt: $plan",
                plan.contains("index_conversation_sessions_updatedAt"),
            )
            assertFalse(
                "humanConversationsFlow ($phase) nao deve fazer SCAN em conversation_sessions: $plan",
                fullScan.containsMatchIn(plan),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `all four queries preserve deterministic tie-breaking and extreme Long ordering before and after ANALYZE`() = runBlocking {
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase

        // Tabela vazia retorna lista vazia nos 4 metodos.
        assertEquals(emptyList<AppointmentEntity>(), dao.futureConfirmedAppointmentsForProfessional("p1", Long.MIN_VALUE))
        assertEquals(emptyList<AppointmentEntity>(), dao.confirmedAppointmentsOverlapping(Long.MIN_VALUE, Long.MAX_VALUE))
        assertEquals(emptyList<AppointmentEntity>(), dao.futureConfirmedAppointments(Long.MIN_VALUE))
        assertEquals(emptyList<ConversationSessionEntity>(), dao.humanConversationsFlow().first())

        db.withTransaction {
            // Insercao fora de ordem (incluindo empates "b", "c", "a") impede coincidencia com rowid ASC ou DESC.
            dao.insertAppointments(
                listOf(
                    appointment("ext-max", "p1", Long.MAX_VALUE, Long.MAX_VALUE),
                    appointment("b", "p1", 0L, 100L),
                    appointment("c", "p1", 0L, 100L),
                    appointment("a", "p1", 0L, 100L),
                    appointment("ext-min", "p1", Long.MIN_VALUE, Long.MIN_VALUE + 1L),
                    appointment("ext-max-m1", "p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE),
                    appointment("ext-neg1", "p1", -1L, 10L),
                    appointment("ext-min-p1", "p1", Long.MIN_VALUE + 1L, Long.MIN_VALUE + 2L),
                    appointment("ext-pos1", "p1", 1L, 10L),
                    appointment("ext-cancelled", "p1", 0L, 100L, status = "CANCELLED"),
                    appointment("ext-p2", "p2", 0L, 100L),
                ),
            )
            dao.saveConversations(
                listOf(
                    session("s-min", "HUMAN", Long.MIN_VALUE),
                    session("b", "HUMAN", 0L),
                    session("c", "HUMAN", 0L),
                    session("a", "HUMAN", 0L),
                    session("s-max", "HUMAN", Long.MAX_VALUE),
                    session("s-min-p1", "HUMAN", Long.MIN_VALUE + 1L),
                    session("s-neg1", "HUMAN", -1L),
                    session("s-pos1", "HUMAN", 1L),
                    session("s-max-m1", "HUMAN", Long.MAX_VALUE - 1L),
                    session("s-complete", "COMPLETE", Long.MAX_VALUE),
                ),
            )
        }

        val expectedForPro = listOf(
            "ext-min",
            "ext-min-p1",
            "ext-neg1",
            "a",
            "b",
            "c",
            "ext-pos1",
            "ext-max-m1",
            "ext-max",
        )
        val expectedFutureAll = listOf(
            "ext-min",
            "ext-min-p1",
            "ext-neg1",
            "a",
            "b",
            "c",
            "ext-p2",
            "ext-pos1",
            "ext-max-m1",
            "ext-max",
        )
        // Janela semiaberta [Long.MIN_VALUE, Long.MAX_VALUE): +startsAtEpochMs < Long.MAX_VALUE exclui ext-max.
        val expectedOverlapping = listOf(
            "ext-min",
            "ext-min-p1",
            "ext-neg1",
            "a",
            "b",
            "c",
            "ext-p2",
            "ext-pos1",
            "ext-max-m1",
        )
        // updatedAt DESC, conversationId ASC (empates "b", "c", "a" saem em ordem alfabetica crescente).
        val expectedHuman = listOf(
            "s-max",
            "s-max-m1",
            "s-pos1",
            "a",
            "b",
            "c",
            "s-neg1",
            "s-min-p1",
            "s-min",
        )

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            assertEquals(
                "futureConfirmedAppointmentsForProfessional ($phase)",
                expectedForPro,
                dao.futureConfirmedAppointmentsForProfessional("p1", Long.MIN_VALUE).map { it.id },
            )
            assertEquals(
                "futureConfirmedAppointments ($phase)",
                expectedFutureAll,
                dao.futureConfirmedAppointments(Long.MIN_VALUE).map { it.id },
            )
            assertEquals(
                "confirmedAppointmentsOverlapping ($phase)",
                expectedOverlapping,
                dao.confirmedAppointmentsOverlapping(Long.MIN_VALUE, Long.MAX_VALUE).map { it.id },
            )
            assertEquals(
                "humanConversationsFlow ($phase)",
                expectedHuman,
                dao.humanConversationsFlow().first().map { it.conversationId },
            )
        }
    }
}
