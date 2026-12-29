package com.barberflow.app.diagnostics

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DiagnosticReportTest {
    private lateinit var db: AppDatabase
    private val safety = DiagnosticSafetySnapshot(true, false, false, true, true, false, 28, 1)
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
    }
    @After fun teardown() { db.close() }

    @Test fun `allowlisted aggregate report excludes malicious personal and message fields`() = runBlocking {
        val secrets = listOf("Cliente Sigiloso", "+5511987654321", "token=private_bearer_value", "pessoa@example.invalid", "secret-id", "C:/private/secret.txt")
        db.dao().saveClient(ClientEntity(secrets[4], secrets[0], secrets[1]))
        db.dao().insertAppointment(AppointmentEntity("appointment-secret", secrets[4], "professional-secret", "service-secret", 1000, 2000, "CONFIRMED"))
        db.dao().insertAppointment(AppointmentEntity("cancelled-secret", secrets[4], "professional-secret", "service-secret", 3000, 4000, "CANCELLED"))
        listOf("PENDING", "SENT", "FAILED", "UNCERTAIN", "CANCELLED").forEachIndexed { index, state ->
            db.dao().enqueue(OutboxEntity("private-$index", "conversation-secret", secrets.joinToString(" "), "dedupe-private-$index", state))
        }
        db.dao().enqueue(OutboxEntity("evil", "conversation-secret", "body", "evil-key", "token=unknown_secret_state"))
        val report = DiagnosticReport.capture(db, safety)
        assertEquals(1L, report.totalClients)
        assertEquals(2L, report.totalAppointments)
        assertEquals(DiagnosticOutboxCounts(1, 1, 1, 1, 1, 1), report.outbox)
        val json = report.toJson()
        (secrets + listOf("appointment-secret", "conversation-secret", "unknown_secret_state", "professional-secret", "service-secret")).forEach {
            assertFalse("Sensitive seed must not appear", json.contains(it))
        }
        val parsed = JSONObject(json)
        assertEquals(2L, parsed.getJSONObject("totals").getLong("appointmentsIncludingCancelled"))
        assertEquals(1L, parsed.getJSONObject("outbox").getLong("unknown"))
        assertEquals(setOf("reportVersion", "appVersionCode", "androidApi", "schemaVersion", "safety", "totals", "outbox"), parsed.keys().asSequence().toSet())
    }

    @Test fun `empty database preserves zero counts and observed safety flags`() = runBlocking {
        val report = DiagnosticReport.capture(db, safety)
        assertEquals(db.openHelper.readableDatabase.version, report.schemaVersion)
        assertEquals(0L, report.totalClients)
        assertEquals(0L, report.totalAppointments)
        assertEquals(DiagnosticOutboxCounts(0, 0, 0, 0, 0, 0), report.outbox)
        val json = JSONObject(report.toJson())
        assertEquals(28, json.getInt("androidApi"))
        assertEquals(1, json.getInt("appVersionCode"))
        assertTrue(json.getJSONObject("safety").getBoolean("paused"))
        assertTrue(json.getJSONObject("safety").getBoolean("listenerConnected"))
        assertFalse(json.getJSONObject("safety").getBoolean("licenseAllowed"))
    }

    @Test fun `unknown outbox states are counted without emitting their names`() = runBlocking {
        db.dao().enqueue(OutboxEntity("a", "a", "a", "a", "SENT\"},\"token\":\"injected"))
        db.dao().enqueue(OutboxEntity("b", "b", "b", "b", ""))
        val report = DiagnosticReport.capture(db, safety)
        assertEquals(2L, report.outbox.unknown)
        assertEquals(0L, report.outbox.sent)
        assertFalse(report.toJson().contains("injected"))
        assertEquals(2L, JSONObject(report.toJson()).getJSONObject("outbox").getLong("unknown"))
    }

    @Test fun `invalid environment metadata is refused`() = runBlocking {
        for (invalid in listOf(safety.copy(androidApi = 25), safety.copy(appVersionCode = 0))) {
            try {
                DiagnosticReport.capture(db, invalid)
                fail("Expected invalid environment metadata to be refused")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test(timeout = 30_000)
    fun `capture reads consistent snapshot without blocking on active WAL write transaction`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath("diagnostic-wal-${System.nanoTime()}.db")
        dbFile.parentFile?.mkdirs()
        deleteDbFiles(dbFile)
        val walDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        val writerHolding = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val lockTimedOut = AtomicBoolean(false)
        val writerFinished = AtomicBoolean(false)
        val writerFailure = AtomicReference<Throwable?>(null)
        var writerThread: Thread? = null
        try {
            val journalMode = walDb.openHelper.readableDatabase.query("PRAGMA journal_mode").use { cursor ->
                check(cursor.moveToFirst())
                cursor.getString(0) ?: ""
            }
            assertEquals("wal", journalMode.lowercase())
            val expectedSchemaVersion = walDb.openHelper.readableDatabase.version

            walDb.dao().saveClient(ClientEntity("c-committed", "Cliente Committed", "+5511999999999"))
            walDb.dao().insertAppointment(AppointmentEntity("a-committed-1", "c-committed", "p-1", "s-1", 1_000L, 2_000L, "CONFIRMED"))
            walDb.dao().insertAppointment(AppointmentEntity("a-committed-2", "c-committed", "p-1", "s-1", 3_000L, 4_000L, "CANCELLED"))
            walDb.dao().enqueue(OutboxEntity("o-pending", "chat-1", "body", "k-pending", "PENDING"))
            walDb.dao().enqueue(OutboxEntity("o-sent", "chat-1", "body", "k-sent", "SENT"))
            walDb.dao().enqueue(OutboxEntity("o-unknown", "chat-1", "body", "k-unknown", "secret_committed_state"))

            writerThread = thread(name = "diag-wal-writer") {
                runCatching {
                    val writer = walDb.openHelper.writableDatabase
                    writer.beginTransaction()
                    try {
                        writer.execSQL(
                            "INSERT INTO clients (id, name, phone, source, nameConfirmed) VALUES (?, ?, ?, ?, ?)",
                            arrayOf<Any>("c-uncommitted", "Cliente Uncommitted", "+5511000000000", "manual", 1),
                        )
                        writer.execSQL(
                            "INSERT INTO appointments (id, clientId, professionalId, serviceId, startsAtEpochMs, endsAtEpochMs, status, priceCents, priceFrozen) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            arrayOf<Any>("a-uncommitted", "c-uncommitted", "p-1", "s-1", 5_000L, 6_000L, "CONFIRMED", 0L, 0),
                        )
                        writer.execSQL(
                            "INSERT INTO outbox (id, conversationId, body, deduplicationKey, state, attempts, nextAttemptAt) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            arrayOf<Any>("o-uncommitted", "chat-2", "body-2", "k-uncommitted", "FAILED", 0, 0L),
                        )
                        writerHolding.countDown()
                        if (!releaseWriter.await(20, TimeUnit.SECONDS)) {
                            lockTimedOut.set(true)
                        }
                        writer.setTransactionSuccessful()
                    } finally {
                        writer.endTransaction()
                        writerFinished.set(true)
                    }
                }.onFailure { writerFailure.compareAndSet(null, it) }
            }

            assertTrue("writer não abriu a transação bloqueante a tempo", writerHolding.await(5, TimeUnit.SECONDS))
            val report = withTimeout(5_000L) {
                DiagnosticReport.capture(walDb, safety)
            }
            assertFalse("transação de escrita ainda deve estar aberta durante a captura", writerFinished.get())
            assertEquals(expectedSchemaVersion, report.schemaVersion)
            assertEquals(1L, report.totalClients)
            assertEquals(2L, report.totalAppointments)
            assertEquals(
                DiagnosticOutboxCounts(pending = 1, sent = 1, failed = 0, uncertain = 0, cancelled = 0, unknown = 1),
                report.outbox,
            )
            val json = report.toJson()
            listOf("secret_committed_state", "c-uncommitted", "Cliente Uncommitted", "a-uncommitted", "o-uncommitted").forEach {
                assertFalse("Relatório não pode vazar '$it'", json.contains(it))
            }
        } finally {
            releaseWriter.countDown()
            writerThread?.join(5_000L)
            walDb.close()
            deleteDbFiles(dbFile)
        }
        writerFailure.get()?.let { throw it }
        assertFalse("thread escritora não encerrou a tempo", writerThread?.isAlive == true)
        assertFalse("trava de escrita não pode ter vencido sozinha", lockTimedOut.get())
    }

    private fun deleteDbFiles(dbFile: File) {
        dbFile.delete()
        File("${dbFile.path}-wal").delete()
        File("${dbFile.path}-shm").delete()
        File("${dbFile.path}-journal").delete()
    }
}
