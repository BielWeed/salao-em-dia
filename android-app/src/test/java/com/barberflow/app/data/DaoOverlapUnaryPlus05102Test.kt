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

/** Regressoes do lote 0.5.102-dao-overlap-unary-plus: +startsAtEpochMs nos 3 metodos de sobreposicao sem alterar schema Room 18. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DaoOverlapUnaryPlus05102Test {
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
    fun `overlap queries use endsAtEpochMs indices and avoid startsAtEpochMs indices before and after ANALYZE`() = runBlocking {
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        db.withTransaction {
            val seed = mutableListOf<AppointmentEntity>()
            for (i in 0 until 200) {
                val start = baseNow - (i + 2).toLong() * hourMs
                seed.add(appointment("past-p1-$i", "p1", start, start + hourMs / 2L))
            }
            for (i in 0 until 30) {
                val start = baseNow - (i + 2).toLong() * hourMs
                seed.add(appointment("past-p2-$i", "p2", start, start + hourMs / 2L))
                seed.add(appointment("past-can-$i", "p1", start, start + hourMs / 2L, status = "CANCELLED"))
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

            var overlapResult = -1
            val overlapCaptured = captureSingleSelect {
                overlapResult = dao.overlapCount("p1", windowStart, windowEnd)
            }
            assertEquals("overlapCount ($phase)", 2, overlapResult)
            assertTrue("SQL de overlapCount deve conter +startsAtEpochMs: ${overlapCaptured.sql}", overlapCaptured.sql.contains("+startsAtEpochMs"))
            val overlapPlan = explainQueryPlan(readable, overlapCaptured)
            assertTrue(
                "overlapCount ($phase) deve usar index_appointments_professionalId_status_endsAtEpochMs: $overlapPlan",
                overlapPlan.contains("index_appointments_professionalId_status_endsAtEpochMs"),
            )
            assertFalse(
                "overlapCount ($phase) nao deve usar indice de startsAtEpochMs: $overlapPlan",
                overlapPlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "overlapCount ($phase) nao deve fazer SCAN em appointments: $overlapPlan",
                fullScan.containsMatchIn(overlapPlan),
            )

            var futureOverlapResult = -1
            val futureCaptured = captureSingleSelect {
                futureOverlapResult = dao.futureConfirmedOverlappingCount("p1", baseNow, windowStart, windowEnd)
            }
            assertEquals("futureConfirmedOverlappingCount ($phase)", 2, futureOverlapResult)
            assertTrue(
                "SQL de futureConfirmedOverlappingCount deve conter +startsAtEpochMs: ${futureCaptured.sql}",
                futureCaptured.sql.contains("+startsAtEpochMs"),
            )
            val futurePlan = explainQueryPlan(readable, futureCaptured)
            assertTrue(
                "futureConfirmedOverlappingCount ($phase) deve usar index_appointments_professionalId_status_endsAtEpochMs: $futurePlan",
                futurePlan.contains("index_appointments_professionalId_status_endsAtEpochMs"),
            )
            assertFalse(
                "futureConfirmedOverlappingCount ($phase) nao deve usar indice de startsAtEpochMs: $futurePlan",
                futurePlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "futureConfirmedOverlappingCount ($phase) nao deve fazer SCAN em appointments: $futurePlan",
                fullScan.containsMatchIn(futurePlan),
            )

            var confirmedResult: List<AppointmentEntity> = emptyList()
            val confirmedCaptured = captureSingleSelect {
                confirmedResult = dao.confirmedAppointmentsOverlapping(windowStart, windowEnd)
            }
            assertEquals(
                "confirmedAppointmentsOverlapping ($phase)",
                listOf("fut-p1-0", "fut-p2-0", "fut-p1-1"),
                confirmedResult.map { it.id },
            )
            assertTrue(
                "SQL de confirmedAppointmentsOverlapping deve conter +startsAtEpochMs: ${confirmedCaptured.sql}",
                confirmedCaptured.sql.contains("+startsAtEpochMs"),
            )
            val confirmedPlan = explainQueryPlan(readable, confirmedCaptured)
            assertTrue(
                "confirmedAppointmentsOverlapping ($phase) deve usar index_appointments_status_endsAtEpochMs: $confirmedPlan",
                confirmedPlan.contains("index_appointments_status_endsAtEpochMs"),
            )
            assertFalse(
                "confirmedAppointmentsOverlapping ($phase) nao deve usar indice de startsAtEpochMs: $confirmedPlan",
                confirmedPlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "confirmedAppointmentsOverlapping ($phase) nao deve fazer SCAN em appointments: $confirmedPlan",
                fullScan.containsMatchIn(confirmedPlan),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `empty table returns zero counts and empty list for all overlap queries`() = runBlocking {
        val dao = db.dao()
        assertEquals(0, dao.overlapCount("p1", baseNow, baseNow + hourMs))
        assertEquals(0, dao.futureConfirmedOverlappingCount("p1", baseNow, baseNow, baseNow + hourMs))
        assertEquals(emptyList<AppointmentEntity>(), dao.confirmedAppointmentsOverlapping(baseNow, baseNow + hourMs))
    }

    @Test(timeout = 30_000)
    fun `semi-open interval boundaries match exact overlap semantics across all three methods`() = runBlocking {
        val dao = db.dao()
        val start = baseNow + 10_000L
        val end = baseNow + 20_000L
        val nowBeforeAll = baseNow

        dao.insertAppointments(
            listOf(
                // Fronteiras exatas que NAO sobrepoem: endsAt == start e startsAt == end.
                appointment("a-ends-eq-start", "p1", start - 5_000L, start),
                appointment("a-starts-eq-end", "p1", end, end + 5_000L),
                // Fronteiras de 1 ms que SOBREPOEM: endsAt == start + 1 e startsAt == end - 1.
                appointment("a-ends-start-plus-1", "p1", start - 5_000L, start + 1L),
                appointment("a-starts-end-minus-1", "p1", end - 1L, end + 5_000L),
                // Agendamento inteiramente contido na janela e outro que contem a janela inteira.
                appointment("a-inside", "p1", start + 2_000L, end - 2_000L),
                appointment("a-enclosing", "p1", start - 1_000L, end + 1_000L),
            ),
        )

        val expectedIds = listOf(
            "a-ends-start-plus-1",
            "a-enclosing",
            "a-inside",
            "a-starts-end-minus-1",
        )
        assertEquals(4, dao.overlapCount("p1", start, end))
        assertEquals(4, dao.futureConfirmedOverlappingCount("p1", nowBeforeAll, start, end))
        assertEquals(expectedIds, dao.confirmedAppointmentsOverlapping(start, end).map { it.id })

        // Janela degenerada (start == end == start + 5_000): casa apenas quem contem estritamente o instante.
        val mid = start + 5_000L
        assertEquals(2, dao.overlapCount("p1", mid, mid))
        assertEquals(2, dao.futureConfirmedOverlappingCount("p1", nowBeforeAll, mid, mid))
        assertEquals(listOf("a-enclosing", "a-inside"), dao.confirmedAppointmentsOverlapping(mid, mid).map { it.id })
    }

    @Test(timeout = 30_000)
    fun `multiple professionals and non-confirmed statuses are filtered consistently`() = runBlocking {
        val dao = db.dao()
        val start = baseNow + hourMs
        val end = baseNow + 2L * hourMs

        dao.insertAppointments(
            listOf(
                appointment("p1-confirmed", "p1", start, end, status = "CONFIRMED"),
                appointment("p1-cancelled", "p1", start, end, status = "CANCELLED"),
                appointment("p1-other-status", "p1", start, end, status = "PENDING"),
                appointment("p2-confirmed", "p2", start + 100L, end, status = "CONFIRMED"),
                appointment("p2-cancelled", "p2", start + 100L, end, status = "CANCELLED"),
            ),
        )

        assertEquals(1, dao.overlapCount("p1", start, end))
        assertEquals(1, dao.overlapCount("p2", start, end))
        assertEquals(0, dao.overlapCount("p-unknown", start, end))

        assertEquals(1, dao.futureConfirmedOverlappingCount("p1", baseNow, start, end))
        assertEquals(1, dao.futureConfirmedOverlappingCount("p2", baseNow, start, end))
        assertEquals(0, dao.futureConfirmedOverlappingCount("p-unknown", baseNow, start, end))

        assertEquals(
            listOf("p1-confirmed", "p2-confirmed"),
            dao.confirmedAppointmentsOverlapping(start, end).map { it.id },
        )
    }

    @Test(timeout = 30_000)
    fun `futureConfirmedOverlappingCount enforces strict endsAt greater than now and start`() = runBlocking {
        val dao = db.dao()
        val start = baseNow + 10_000L
        val now = baseNow + 15_000L
        val end = baseNow + 25_000L

        dao.insertAppointments(
            listOf(
                // Encerrou antes de now (ainda dentro de [start, end)).
                appointment("ended-before-now", "p1", start + 1_000L, now - 1L),
                // Encerrou exatamente em now -> NAO conta (endsAtEpochMs > :now e estrito).
                appointment("ended-at-now", "p1", start + 1_000L, now),
                // Encerra 1 ms apos now -> CONTA.
                appointment("ended-after-now", "p1", start + 1_000L, now + 1L),
                // Encerra exatamente em start -> NAO conta mesmo quando now < start.
                appointment("ended-at-start", "p1", start - 5_000L, start),
                // Encerra 1 ms apos start -> CONTA quando now < start, NAO conta quando now > start + 1.
                appointment("ended-after-start", "p1", start - 5_000L, start + 1L),
                // Cancelado no futuro -> NAO conta.
                appointment("cancelled-future", "p1", now, end, status = "CANCELLED"),
            ),
        )

        // Caso 1: now > start -> apenas ended-after-now tem endsAt > now.
        assertEquals(1, dao.futureConfirmedOverlappingCount("p1", now, start, end))

        // Caso 2: now < start -> ended-after-start, ended-before-now, ended-at-now e ended-after-now tem endsAt > start e > now.
        val nowBeforeStart = start - 10_000L
        assertEquals(4, dao.futureConfirmedOverlappingCount("p1", nowBeforeStart, start, end))

        // Caso 3: now == start -> mesmos 4 (ended-at-start tem endsAt == start == now, excluido).
        assertEquals(4, dao.futureConfirmedOverlappingCount("p1", start, start, end))
    }

    @Test(timeout = 30_000)
    fun `confirmedAppointmentsOverlapping orders by startsAtEpochMs then id ascending`() = runBlocking {
        val dao = db.dao()
        val tiedStart = baseNow + 10_000L
        val tiedEnd = baseNow + 20_000L

        // Insercao fora de ordem ("b", "c", "a") impede coincidencia com rowid ASC ou DESC.
        dao.insertAppointments(
            listOf(
                appointment("b", "p2", tiedStart, tiedEnd),
                appointment("c", "p1", tiedStart, tiedEnd),
                appointment("a", "p3", tiedStart, tiedEnd),
                appointment("a-later", "p1", tiedStart + 1_000L, tiedEnd + 1_000L),
                appointment("z-earlier", "p2", tiedStart - 1_000L, tiedEnd - 1_000L),
                appointment("cancelled-tie", "p1", tiedStart, tiedEnd, status = "CANCELLED"),
            ),
        )

        val ordered = dao.confirmedAppointmentsOverlapping(tiedStart - 500L, tiedEnd + 500L)
        assertEquals(listOf("z-earlier", "a", "b", "c", "a-later"), ordered.map { it.id })
    }

    @Test(timeout = 30_000)
    fun `extreme Long values preserve exact unary plus integer comparison semantics`() = runBlocking {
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

        // Janela completa [Long.MIN_VALUE, Long.MAX_VALUE) captura todos os 4 na ordem exata.
        assertEquals(4, dao.overlapCount("p1", Long.MIN_VALUE, Long.MAX_VALUE))
        assertEquals(
            4,
            dao.futureConfirmedOverlappingCount("p1", Long.MIN_VALUE, Long.MIN_VALUE, Long.MAX_VALUE),
        )
        assertEquals(
            listOf("ext-min", "ext-neg", "ext-zero", "ext-max"),
            dao.confirmedAppointmentsOverlapping(Long.MIN_VALUE, Long.MAX_VALUE).map { it.id },
        )

        // Fronteira em Long.MIN_VALUE: [MIN_VALUE, MIN_VALUE + 1) casa apenas ext-min.
        assertEquals(1, dao.overlapCount("p1", Long.MIN_VALUE, Long.MIN_VALUE + 1L))
        assertEquals(
            listOf("ext-min"),
            dao.confirmedAppointmentsOverlapping(Long.MIN_VALUE, Long.MIN_VALUE + 1L).map { it.id },
        )

        // Fronteira em 0L: [0L, 1L) casa apenas ext-zero (ext-neg termina exatamente em 0L).
        assertEquals(1, dao.overlapCount("p1", 0L, 1L))
        assertEquals(1, dao.futureConfirmedOverlappingCount("p1", 0L, 0L, 1L))
        assertEquals(
            listOf("ext-zero"),
            dao.confirmedAppointmentsOverlapping(0L, 1L).map { it.id },
        )

        // Fronteira negativa: [-1L, 0L) casa apenas ext-neg (ext-zero comeca em 0L).
        assertEquals(1, dao.overlapCount("p1", -1L, 0L))
        assertEquals(1, dao.futureConfirmedOverlappingCount("p1", -1L, -1L, 0L))
        assertEquals(
            listOf("ext-neg"),
            dao.confirmedAppointmentsOverlapping(-1L, 0L).map { it.id },
        )

        // Fronteira em Long.MAX_VALUE: [MAX_VALUE - 1, MAX_VALUE) casa apenas ext-max.
        assertEquals(1, dao.overlapCount("p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE))
        assertEquals(
            1,
            dao.futureConfirmedOverlappingCount("p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE - 1L, Long.MAX_VALUE),
        )
        assertEquals(
            listOf("ext-max"),
            dao.confirmedAppointmentsOverlapping(Long.MAX_VALUE - 1L, Long.MAX_VALUE).map { it.id },
        )
        // now == Long.MAX_VALUE exclui ate ext-max (endsAt == MAX_VALUE nao e > MAX_VALUE).
        assertEquals(
            0,
            dao.futureConfirmedOverlappingCount("p1", Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE),
        )
    }
}
