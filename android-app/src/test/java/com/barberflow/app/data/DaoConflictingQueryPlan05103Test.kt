package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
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

/** Regressoes do lote 0.5.103-appdatabase-conflicting: +startsAtEpochMs em BarberDao.conflicting sem alterar schema Room 18. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DaoConflictingQueryPlan05103Test {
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

    private suspend fun captureSingleSelect(block: suspend () -> Unit): CapturedQuery {
        capturedQueries.clear()
        block()
        val selects = capturedQueries.filter {
            it.sql.trimStart().startsWith("SELECT", ignoreCase = true) &&
                !it.sql.contains("room_table_modification_log", ignoreCase = true)
        }
        assertEquals("Esperava exatamente 1 SELECT capturado: $selects", 1, selects.size)
        return selects.single()
    }

    private fun explainQueryPlan(sqlite: SupportSQLiteDatabase, captured: CapturedQuery): String {
        val nonNullArgs: Array<Any> = captured.bindArgs.map { requireNotNull(it) }.toTypedArray()
        val lines = mutableListOf<String>()
        sqlite.query(SimpleSQLiteQuery("EXPLAIN QUERY PLAN ${captured.sql}", nonNullArgs)).use { cursor ->
            val detailIdx = cursor.getColumnIndexOrThrow("detail")
            while (cursor.moveToNext()) {
                lines.add(cursor.getString(detailIdx))
            }
        }
        return lines.joinToString("\n")
    }

    @Test(timeout = 30_000)
    fun `conflicting uses endsAtEpochMs index and avoids startsAtEpochMs index before and after ANALYZE`() = runBlocking {
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        // Cenario de barbeiro unico (p1) com 200 agendamentos passados: sem +startsAtEpochMs,
        // apos ANALYZE o planejador tende a escolher index_appointments_startsAtEpochMs.
        db.withTransaction {
            val seed = mutableListOf<AppointmentEntity>()
            for (i in 0 until 200) {
                val start = baseNow - (i + 2).toLong() * hourMs
                seed.add(appointment("past-p1-$i", "p1", start, start + hourMs / 2L))
            }
            for (i in 0 until 3) {
                val start = baseNow + (i + 1).toLong() * hourMs
                seed.add(appointment("fut-p1-$i", "p1", start, start + hourMs / 2L))
            }
            dao.insertAppointments(seed)
        }

        val windowStart = baseNow
        val windowEnd = baseNow + 3L * hourMs
        val fullScan = Regex("""\bSCAN (?:TABLE )?appointments\b""")

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            var conflictingResult = -1
            val captured = captureSingleSelect {
                conflictingResult = dao.conflicting("p1", windowStart, windowEnd, "fut-p1-0")
            }
            assertEquals("conflicting ($phase)", 1, conflictingResult)
            assertTrue(
                "SQL de conflicting deve conter +startsAtEpochMs: ${captured.sql}",
                captured.sql.contains("+startsAtEpochMs"),
            )
            val plan = explainQueryPlan(readable, captured)
            assertTrue(
                "conflicting ($phase) deve usar index_appointments_professionalId_status_endsAtEpochMs: $plan",
                plan.contains("index_appointments_professionalId_status_endsAtEpochMs"),
            )
            assertFalse(
                "conflicting ($phase) nao deve usar index_appointments_startsAtEpochMs: $plan",
                plan.contains("index_appointments_startsAtEpochMs"),
            )
            assertFalse(
                "conflicting ($phase) nao deve usar indice de startsAtEpochMs: $plan",
                plan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "conflicting ($phase) nao deve fazer SCAN em appointments: $plan",
                fullScan.containsMatchIn(plan),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `conflicting excludes exceptId and ignores cancelled or other professional appointments`() = runBlocking {
        val dao = db.dao()
        val start = baseNow + 10_000L
        val end = baseNow + 20_000L

        // Tabela vazia retorna 0.
        assertEquals(0, dao.conflicting("p1", start, end, "a-self"))

        dao.insertAppointments(
            listOf(
                appointment("a-self", "p1", start, end, status = "CONFIRMED"),
                appointment("a-cancelled", "p1", start, end, status = "CANCELLED"),
                appointment("a-pending", "p1", start, end, status = "PENDING"),
                appointment("a-other-prof", "p2", start, end, status = "CONFIRMED"),
            ),
        )

        // Exclui a-self, ignora CANCELLED/PENDING e outro profissional p2.
        assertEquals(0, dao.conflicting("p1", start, end, "a-self"))
        assertEquals(1, dao.conflicting("p1", start, end, "a-other"))
        assertEquals(1, dao.conflicting("p2", start, end, "a-self"))
        assertEquals(0, dao.conflicting("p2", start, end, "a-other-prof"))
        assertEquals(0, dao.conflicting("p-unknown", start, end, "a-self"))

        // Segundo agendamento CONFIRMED do mesmo profissional e contabilizado mesmo excluindo a-self.
        dao.insertAppointment(appointment("a-peer", "p1", start, end, status = "CONFIRMED"))
        assertEquals(1, dao.conflicting("p1", start, end, "a-self"))
        assertEquals(2, dao.conflicting("p1", start, end, "a-other"))
    }

    @Test(timeout = 30_000)
    fun `conflicting enforces semi-open interval boundaries`() = runBlocking {
        val dao = db.dao()
        val start = baseNow + 10_000L
        val end = baseNow + 20_000L

        // Fronteiras exatas que NAO conflitam: endsAt == start e startsAt == end.
        dao.insertAppointments(
            listOf(
                appointment("a-self", "p1", start, end),
                appointment("a-ends-eq-start", "p1", start - 5_000L, start),
                appointment("a-starts-eq-end", "p1", end, end + 5_000L),
            ),
        )
        assertEquals(0, dao.conflicting("p1", start, end, "a-self"))

        // Fronteira de 1 ms na esquerda que CONFLITA: endsAt == start + 1 -> 1.
        dao.insertAppointment(appointment("a-ends-start-plus-1", "p1", start - 5_000L, start + 1L))
        assertEquals(1, dao.conflicting("p1", start, end, "a-self"))
        assertEquals(1, dao.conflicting("p1", start, end, "a-ends-start-plus-1"))
        assertEquals(2, dao.conflicting("p1", start, end, "a-other"))

        // Fronteira de 1 ms na direita em janela isolada: startsAt == end2 - 1 -> 1.
        val start2 = baseNow + 100_000L
        val end2 = baseNow + 110_000L
        dao.insertAppointments(
            listOf(
                appointment("a-self-2", "p1", start2, end2),
                appointment("a-ends-eq-start-2", "p1", start2 - 5_000L, start2),
                appointment("a-starts-eq-end-2", "p1", end2, end2 + 5_000L),
                appointment("a-starts-end-minus-1", "p1", end2 - 1L, end2 + 5_000L),
            ),
        )
        assertEquals(1, dao.conflicting("p1", start2, end2, "a-self-2"))
        assertEquals(1, dao.conflicting("p1", start2, end2, "a-starts-end-minus-1"))
        assertEquals(2, dao.conflicting("p1", start2, end2, "a-other"))

        // Janela degenerada (start == end == mid) casa apenas quem contem estritamente mid.
        val mid = start + 5_000L
        assertEquals(0, dao.conflicting("p1", mid, mid, "a-self"))
        assertEquals(1, dao.conflicting("p1", mid, mid, "a-other"))
    }

    @Test(timeout = 30_000)
    fun `conflicting preserves exact unary plus comparison semantics on extreme Long values`() = runBlocking {
        val dao = db.dao()
        val minStart = Long.MIN_VALUE
        val minEnd = Long.MIN_VALUE + 1_000L
        val maxStart = Long.MAX_VALUE - 1_000L
        val maxEnd = Long.MAX_VALUE

        dao.insertAppointments(
            listOf(
                appointment("ext-min", "p1", minStart, minEnd),
                appointment("ext-neg", "p1", -1_000L, 0L),
                appointment("ext-zero", "p1", 0L, 1_000L),
                appointment("ext-max", "p1", maxStart, maxEnd),
            ),
        )

        // Janela completa [Long.MIN_VALUE, Long.MAX_VALUE) captura todos os 4; exceptId reduz para 3.
        assertEquals(4, dao.conflicting("p1", Long.MIN_VALUE, Long.MAX_VALUE, "a-self"))
        assertEquals(3, dao.conflicting("p1", Long.MIN_VALUE, Long.MAX_VALUE, "ext-min"))
        assertEquals(3, dao.conflicting("p1", Long.MIN_VALUE, Long.MAX_VALUE, "ext-max"))

        // Fronteira em Long.MIN_VALUE: [MIN_VALUE, MIN_VALUE + 1) casa apenas ext-min.
        assertEquals(1, dao.conflicting("p1", Long.MIN_VALUE, Long.MIN_VALUE + 1L, "a-self"))
        assertEquals(0, dao.conflicting("p1", Long.MIN_VALUE, Long.MIN_VALUE + 1L, "ext-min"))

        // Fronteira em 0L: [0L, 1L) casa apenas ext-zero (ext-neg termina exatamente em 0L).
        assertEquals(1, dao.conflicting("p1", 0L, 1L, "a-self"))
        assertEquals(0, dao.conflicting("p1", 0L, 1L, "ext-zero"))

        // Fronteira negativa: [-1L, 0L) casa apenas ext-neg (ext-zero comeca em 0L).
        assertEquals(1, dao.conflicting("p1", -1L, 0L, "a-self"))
        assertEquals(0, dao.conflicting("p1", -1L, 0L, "ext-neg"))

        // Fronteira em Long.MAX_VALUE: [MAX_VALUE - 1, MAX_VALUE) casa apenas ext-max.
        assertEquals(1, dao.conflicting("p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE, "a-self"))
        assertEquals(0, dao.conflicting("p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE, "ext-max"))

        // Janelas degeneradas nos extremos nao casam nenhum intervalo semiaberto.
        assertEquals(0, dao.conflicting("p1", Long.MIN_VALUE, Long.MIN_VALUE, "a-self"))
        assertEquals(0, dao.conflicting("p1", Long.MAX_VALUE, Long.MAX_VALUE, "a-self"))
    }
}
