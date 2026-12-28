package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.OperationalMessageProcessor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IndexMigration18To19Test {
    private data class IndexSpec(
        val table: String,
        val name: String,
        val unique: Boolean,
        val columns: List<String>,
        val orders: List<String>,
    )

    private data class CapturedQuery(val sql: String, val bindArgs: List<Any?>)

    private val hourMs = 3_600_000L
    private val baseNow = 1_700_000_000_000L

    private val newIndicesByName: Map<String, IndexSpec> = listOf(
        IndexSpec(
            table = "appointments",
            name = "index_appointments_serviceId_status_startsAtEpochMs",
            unique = false,
            columns = listOf("serviceId", "status", "startsAtEpochMs"),
            orders = listOf("ASC", "ASC", "ASC"),
        ),
        IndexSpec(
            table = "reminders",
            name = "index_reminders_status_dueAtEpochMs_id",
            unique = false,
            columns = listOf("status", "dueAtEpochMs", "id"),
            orders = listOf("ASC", "DESC", "ASC"),
        ),
        IndexSpec(
            table = "local_audit_events",
            name = "index_local_audit_events_occurredAt_id",
            unique = false,
            columns = listOf("occurredAt", "id"),
            orders = listOf("DESC", "ASC"),
        ),
        IndexSpec(
            table = "time_blocks",
            name = "index_time_blocks_endsAtEpochMs",
            unique = false,
            columns = listOf("endsAtEpochMs"),
            orders = listOf("ASC"),
        ),
        IndexSpec(
            table = "time_blocks",
            name = "index_time_blocks_professionalId_endsAtEpochMs",
            unique = false,
            columns = listOf("professionalId", "endsAtEpochMs"),
            orders = listOf("ASC", "ASC"),
        ),
        IndexSpec(
            table = "conversation_sessions",
            name = "index_conversation_sessions_step_updatedAt_conversationId",
            unique = false,
            columns = listOf("step", "updatedAt", "conversationId"),
            orders = listOf("ASC", "DESC", "ASC"),
        ),
    ).associateBy { it.name }

    private fun loadSchema(version: Int): JSONObject {
        val path = "schemas/com.barberflow.app.data.AppDatabase/$version.json"
        return JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText())
            .getJSONObject("database")
    }

    private fun expectedIndicesFrom(schema: JSONObject): Map<String, IndexSpec> {
        val result = linkedMapOf<String, IndexSpec>()
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            val indices = entity.getJSONArray("indices")
            for (j in 0 until indices.length()) {
                val idx = indices.getJSONObject(j)
                val cols = mutableListOf<String>()
                val colArr = idx.getJSONArray("columnNames")
                for (k in 0 until colArr.length()) {
                    cols.add(colArr.getString(k))
                }
                val orders = mutableListOf<String>()
                val orderArr = idx.getJSONArray("orders")
                for (k in 0 until orderArr.length()) {
                    orders.add(orderArr.getString(k))
                }
                val normalizedOrders = if (orders.isEmpty()) List(cols.size) { "ASC" } else orders
                val name = idx.getString("name")
                result[name] = IndexSpec(
                    table = table,
                    name = name,
                    unique = idx.getBoolean("unique"),
                    columns = cols,
                    orders = normalizedOrders,
                )
            }
        }
        return result
    }

    private fun readAllIndexSpecs(db: SupportSQLiteDatabase): Map<String, IndexSpec> {
        val byName = linkedMapOf<String, String>()
        db.query("SELECT name, tbl_name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_autoindex_%' ORDER BY tbl_name, name")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    byName[cursor.getString(0)] = cursor.getString(1)
                }
            }
        val result = linkedMapOf<String, IndexSpec>()
        for ((indexName, table) in byName) {
            var unique = false
            db.query("PRAGMA index_list(`$table`)").use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow("name")
                val uniqueIdx = cursor.getColumnIndexOrThrow("unique")
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIdx) == indexName) {
                        unique = cursor.getInt(uniqueIdx) == 1
                        break
                    }
                }
            }
            val entries = mutableListOf<Triple<Int, String, String>>()
            db.query("PRAGMA index_xinfo(`$indexName`)").use { cursor ->
                val seqIdx = cursor.getColumnIndexOrThrow("seqno")
                val keyIdx = cursor.getColumnIndexOrThrow("key")
                val nameIdx = cursor.getColumnIndexOrThrow("name")
                val descIdx = cursor.getColumnIndexOrThrow("desc")
                while (cursor.moveToNext()) {
                    if (cursor.getInt(keyIdx) == 1 && !cursor.isNull(nameIdx)) {
                        val order = if (cursor.getInt(descIdx) == 1) "DESC" else "ASC"
                        entries.add(Triple(cursor.getInt(seqIdx), cursor.getString(nameIdx), order))
                    }
                }
            }
            val sorted = entries.sortedBy { it.first }
            result[indexName] = IndexSpec(
                table = table,
                name = indexName,
                unique = unique,
                columns = sorted.map { it.second },
                orders = sorted.map { it.third },
            )
        }
        return result
    }

    private fun readIdentityHash(db: SupportSQLiteDatabase): String =
        db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
            assertTrue("room_master_table sem registro id=42", cursor.moveToFirst())
            cursor.getString(0)
        }

    private fun assertIntegrityAndForeignKeys(db: SupportSQLiteDatabase) {
        val integrity = db.query("PRAGMA integrity_check").use { cursor ->
            val rows = mutableListOf<String>()
            while (cursor.moveToNext()) {
                rows.add(cursor.getString(0))
            }
            rows
        }
        assertEquals("PRAGMA integrity_check falhou", listOf("ok"), integrity)

        val fkViolations = db.query("PRAGMA foreign_key_check").use { cursor ->
            val rows = mutableListOf<String>()
            while (cursor.moveToNext()) {
                rows.add("${cursor.getString(0)}:${cursor.getLong(1)}->${cursor.getString(2)}#${cursor.getInt(3)}")
            }
            rows
        }
        assertTrue("PRAGMA foreign_key_check encontrou violacoes: $fkViolations", fkViolations.isEmpty())
    }

    private fun createV18Helper(context: Context, name: String, seed: Boolean): SupportSQLiteOpenHelper {
        context.deleteDatabase(name)
        val schema18 = loadSchema(18)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(18) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema18.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        val setupQueries = schema18.getJSONArray("setupQueries")
                        for (i in 0 until setupQueries.length()) {
                            db.execSQL(setupQueries.getString(i))
                        }
                        if (seed) {
                            seedV18Rows(db)
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        return helper
    }

    private fun seedV18Rows(db: SupportSQLiteDatabase) {
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c1','Ana Teste','11900000001',NULL,1)")
        db.execSQL("INSERT INTO professionals(id,name,active) VALUES ('p1','Rafael Teste',1)")
        db.execSQL("INSERT INTO services(id,name,durationMinutes,priceCents,active) VALUES ('s1','Corte',30,3500,1)")

        // Duplicatas intencionais nas chaves dos novos indices em appointments.
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents,priceFrozen) " +
                "VALUES ('a-1','c1','p1','s1',1700000000000,1700001800000,'CONFIRMED',3500,1)",
        )
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents,priceFrozen) " +
                "VALUES ('a-2','c1','p1','s1',1700000000000,1700001800000,'CONFIRMED',3500,0)",
        )

        // Duplicatas em reminders (status, dueAtEpochMs) e distintos status.
        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                "VALUES ('r-p1','a-1',1700001000000,'PENDING','rk-p1',1700000000000)",
        )
        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                "VALUES ('r-p2','a-1',1700001000000,'PENDING','rk-p2',1700000000000)",
        )
        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                "VALUES ('r-d1','a-2',1700002000000,'DONE','rk-d1',1700000000000)",
        )

        // Duplicatas de occurredAt e NULLs em local_audit_events.
        db.execSQL(
            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt,clientId) " +
                "VALUES ('ev-1','BOOKED','a-1',1700000500000,'c1')",
        )
        db.execSQL(
            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt,clientId) " +
                "VALUES ('ev-2','CANCELLED',NULL,1700000500000,NULL)",
        )

        // Duplicatas de (step, updatedAt) em conversation_sessions.
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) " +
                "VALUES ('chat-1','c1','HUMAN',NULL,NULL,NULL,NULL,1,1700003000000,'bk-1','BOOK',NULL)",
        )
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) " +
                "VALUES ('chat-2','c1','HUMAN',NULL,NULL,NULL,NULL,0,1700003000000,'bk-2','BOOK',NULL)",
        )

        // Duplicatas de (professionalId, endsAtEpochMs) em time_blocks.
        db.execSQL(
            "INSERT INTO time_blocks(id,professionalId,startsAtEpochMs,endsAtEpochMs,reason) " +
                "VALUES ('tb-1','p1',1700010000000,1700013600000,'Almoco')",
        )
        db.execSQL(
            "INSERT INTO time_blocks(id,professionalId,startsAtEpochMs,endsAtEpochMs,reason) " +
                "VALUES ('tb-2','p1',1700010000000,1700013600000,'Reuniao')",
        )
    }

    private fun assertMatchesSchema19Indices(db: SupportSQLiteDatabase, schema18: JSONObject, schema19: JSONObject) {
        val expected18 = expectedIndicesFrom(schema18)
        val expected19 = expectedIndicesFrom(schema19)
        assertEquals(32, expected18.size)
        assertEquals(38, expected19.size)
        assertEquals(6, newIndicesByName.size)
        assertEquals(expected19, expected18 + newIndicesByName)

        val actual = readAllIndexSpecs(db)
        assertEquals("Conjunto e ordem dos 38 indices divergem de 19.json", expected19, actual)
        for ((name, spec) in newIndicesByName) {
            assertEquals("Novo indice $name divergente", spec, actual[name])
        }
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

    private fun withTrackedInMemoryDb(
        block: suspend (AppDatabase, CopyOnWriteArrayList<CapturedQuery>) -> Unit,
    ) = runBlocking {
        val captured = CopyOnWriteArrayList<CapturedQuery>()
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        )
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, bindArgs ->
                    captured.add(CapturedQuery(sql, bindArgs.toList()))
                },
                Executor { it.run() },
            )
            .build()
        try {
            db.openHelper.writableDatabase
            block(db, captured)
        } finally {
            db.close()
        }
    }

    private suspend fun captureSingleQuery(
        captured: CopyOnWriteArrayList<CapturedQuery>,
        verb: String,
        table: String,
        block: suspend () -> Unit,
    ): CapturedQuery {
        captured.clear()
        block()
        val tablePattern = Regex("""\bFROM\s+${Regex.escape(table)}\b""", RegexOption.IGNORE_CASE)
        val matches = captured.filter {
            val trimmed = it.sql.trimStart()
            trimmed.startsWith(verb, ignoreCase = true) && tablePattern.containsMatchIn(trimmed)
        }
        assertEquals("Esperava exatamente 1 $verb em $table capturado: $matches", 1, matches.size)
        return matches.single()
    }

    @Test(timeout = 30_000)
    fun `v18 migration creates all 6 indices with exact orders preserves 32 previous indices and data and is idempotent`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "index-migration-18-19.db"
        val schema18 = loadSchema(18)
        val schema19 = loadSchema(19)
        createV18Helper(context, name, seed = true).close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_18_19)
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            assertEquals(19, writable.version)
            assertEquals(schema19.getString("identityHash"), readIdentityHash(writable))
            assertIntegrityAndForeignKeys(writable)
            assertMatchesSchema19Indices(writable, schema18, schema19)

            // Dados existentes preservados integralmente nas 5 tabelas indexadas.
            assertEquals(
                listOf("a-1", "a-2"),
                db.dao().appointments().first().map { it.id },
            )
            assertEquals(
                listOf("r-p1", "r-p2", "r-d1"),
                db.dao().displayReminders().first().map { it.id },
            )
            assertEquals(
                listOf(
                    AuditEventEntity("ev-1", "BOOKED", "a-1", 1_700_000_500_000L, "c1"),
                    AuditEventEntity("ev-2", "CANCELLED", null, 1_700_000_500_000L, null),
                ),
                db.dao().auditEvents().first(),
            )
            assertEquals(
                listOf("chat-1", "chat-2"),
                db.dao().humanConversationsFlow().first().map { it.conversationId },
            )
            assertEquals(
                listOf("tb-1", "tb-2"),
                db.dao().allTimeBlocks().map { it.id },
            )

            // Indice unico pre-existente continua bloqueando duplicata.
            try {
                writable.execSQL(
                    "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                        "VALUES ('r-dup','a-1',1700001000000,'PENDING','rk-p1',1700000000000)",
                )
                fail("Esperava SQLiteConstraintException para requestKey duplicada")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }

            // Idempotencia: rodar MIGRATION_18_19 uma segunda vez nao falha nem altera dados ou indices.
            AppDatabase.MIGRATION_18_19.migrate(writable)
            assertMatchesSchema19Indices(writable, schema18, schema19)
            assertIntegrityAndForeignKeys(writable)
            assertEquals(2, db.dao().appointments().first().size)
            assertEquals(3, db.dao().reminders().first().size)
            assertEquals(2, db.dao().auditEvents().first().size)
            assertEquals(2, db.dao().allConversations().size)
            assertEquals(2, db.dao().allTimeBlocks().size)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test(timeout = 30_000)
    fun `v18 migration is transactional on rollback and works on empty database`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "index-migration-18-19-empty.db"
        val schema18 = loadSchema(18)
        val schema19 = loadSchema(19)
        val expected18 = expectedIndicesFrom(schema18)
        val helper = createV18Helper(context, name, seed = false)
        try {
            val rawDb = helper.writableDatabase
            assertEquals(18, rawDb.version)

            rawDb.beginTransaction()
            try {
                AppDatabase.MIGRATION_18_19.migrate(rawDb)
            } finally {
                rawDb.endTransaction()
            }
            assertEquals(18, rawDb.version)
            val afterRollback = readAllIndexSpecs(rawDb)
            assertEquals(expected18, afterRollback)
            for (newName in newIndicesByName.keys) {
                assertFalse("Rollback nao deveria manter $newName", newName in afterRollback)
            }
            assertIntegrityAndForeignKeys(rawDb)
        } finally {
            helper.close()
        }

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_18_19)
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            assertEquals(19, writable.version)
            assertEquals(schema19.getString("identityHash"), readIdentityHash(writable))
            assertMatchesSchema19Indices(writable, schema18, schema19)
            assertIntegrityAndForeignKeys(writable)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test(timeout = 30_000)
    fun `v19 query plans select all 6 new indices before and after ANALYZE`() = withTrackedInMemoryDb { db, captured ->
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        db.withTransaction {
            val appointments = mutableListOf<AppointmentEntity>()
            for (i in 0 until 200) {
                val start = baseNow - (i + 2).toLong() * hourMs
                appointments.add(AppointmentEntity("a-past-$i", "c1", "p1", "s1", start, start + hourMs / 2L, "CONFIRMED"))
            }
            for (i in 0 until 5) {
                val start = baseNow + (i + 1).toLong() * hourMs
                appointments.add(AppointmentEntity("a-fut-$i", "c1", "p1", "s1", start, start + hourMs / 2L, "CONFIRMED"))
            }
            dao.insertAppointments(appointments)

            for (i in 0 until 150) {
                dao.insertReminder(ReminderEntity("r-p-$i", "a-fut-0", baseNow + (i + 1).toLong() * 1_000L, "PENDING", "rk-p-$i"))
                dao.insertReminder(ReminderEntity("r-d-$i", "a-fut-0", baseNow - (i + 1).toLong() * 1_000L, "DONE", "rk-d-$i"))
                dao.insertReminder(ReminderEntity("r-c-$i", "a-fut-0", baseNow - (i + 1).toLong() * 1_000L, "CANCELLED", "rk-c-$i"))
            }

            for (i in 0 until 250) {
                dao.insertAuditEvent(AuditEventEntity("ev-$i", "BOOKED", "a-fut-0", baseNow - i * 1_000L, "c1"))
            }

            val sessions = mutableListOf<ConversationSessionEntity>()
            val bindings = mutableListOf<MessagingBindingEntity>()
            for (i in 0 until 500) {
                val id = "wa:comp-$i"
                sessions.add(ConversationSessionEntity(id, "c-$i", "COMPLETE", null, null, null, null, false, baseNow - i * 1_000L, "bk-c-$i"))
                bindings.add(MessagingBindingEntity(id, "Comp $i", "c-$i", false, baseNow))
            }
            for (i in 0 until 5) {
                val id = "wa:human-$i"
                sessions.add(ConversationSessionEntity(id, "ch-$i", "HUMAN", null, null, null, null, false, baseNow + i * 1_000L, "bk-h-$i"))
                bindings.add(MessagingBindingEntity(id, "Human $i", "ch-$i", false, baseNow))
            }
            dao.saveConversations(sessions)
            dao.saveMessagingBindings(bindings)

            val blocks = mutableListOf<TimeBlockEntity>()
            for (i in 0 until 200) {
                val start = baseNow - (i + 2).toLong() * hourMs
                blocks.add(TimeBlockEntity("tb-past-$i", "p1", start, start + hourMs / 2L, "Passado"))
            }
            for (i in 0 until 5) {
                val start = baseNow + (i + 1).toLong() * hourMs
                blocks.add(TimeBlockEntity("tb-fut-$i", "p1", start, start + hourMs / 2L, "Futuro"))
            }
            dao.saveTimeBlocks(blocks)
        }

        val reminderSeek = Regex("""SEARCH (?:TABLE )?reminders USING INDEX index_reminders_status_dueAtEpochMs_id""")
        val serviceCountCovering = Regex("""COVERING INDEX index_appointments_serviceId_status_startsAtEpochMs""")
        val robotHumanCovering = Regex("""COVERING INDEX index_conversation_sessions_step_updatedAt_conversationId""")
        val fullScanTimeBlocks = Regex("""\bSCAN (?:TABLE )?time_blocks\b""")
        val windowStart = baseNow
        val windowEnd = baseNow + 3L * hourMs

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            // 1) displayReminders(): 3 ramos UNION ALL usando index_reminders_status_dueAtEpochMs_id.
            val remindersCaptured = captureSingleQuery(captured, "SELECT", "reminders") {
                assertEquals(101, dao.displayReminders().first().size)
            }
            val remindersPlan = explainQueryPlan(readable, remindersCaptured)
            assertEquals(
                "displayReminders ($phase) deve usar index_reminders_status_dueAtEpochMs_id nos 3 ramos: $remindersPlan",
                3,
                reminderSeek.findAll(remindersPlan).count(),
            )
            assertFalse(
                "displayReminders ($phase) nao deve fazer SCAN em reminders: $remindersPlan",
                Regex("""\bSCAN (?:TABLE )?reminders\b""").containsMatchIn(remindersPlan),
            )

            // 2) futureConfirmedAppointmentCountForService: COVERING INDEX em appointments.
            var serviceCount = -1
            val serviceCountCaptured = captureSingleQuery(captured, "SELECT", "appointments") {
                serviceCount = dao.futureConfirmedAppointmentCountForService("s1", baseNow)
            }
            assertEquals(5, serviceCount)
            val serviceCountPlan = explainQueryPlan(readable, serviceCountCaptured)
            assertTrue(
                "futureConfirmedAppointmentCountForService ($phase) deve usar COVERING INDEX: $serviceCountPlan",
                serviceCountCovering.containsMatchIn(serviceCountPlan),
            )

            // 3) auditEvents() e pruneOldAuditEvents(): index_local_audit_events_occurredAt_id sem USE TEMP B-TREE.
            val auditCaptured = captureSingleQuery(captured, "SELECT", "local_audit_events") {
                assertEquals(100, dao.auditEvents().first().size)
            }
            val auditPlan = explainQueryPlan(readable, auditCaptured)
            assertTrue(
                "auditEvents ($phase) deve usar index_local_audit_events_occurredAt_id: $auditPlan",
                auditPlan.contains("index_local_audit_events_occurredAt_id"),
            )
            assertFalse(
                "auditEvents ($phase) nao deve usar USE TEMP B-TREE: $auditPlan",
                auditPlan.contains("USE TEMP B-TREE"),
            )

            val pruneAuditCaptured = captureSingleQuery(captured, "DELETE", "local_audit_events") {
                // Cutoff muito antigo para nao remover linhas durante a checagem de plano.
                assertEquals(0, dao.pruneOldAuditEvents(before = 0L, keepLatest = 1_000))
            }
            val pruneAuditPlan = explainQueryPlan(readable, pruneAuditCaptured)
            assertTrue(
                "pruneOldAuditEvents ($phase) deve usar index_local_audit_events_occurredAt_id: $pruneAuditPlan",
                pruneAuditPlan.contains("index_local_audit_events_occurredAt_id"),
            )
            assertFalse(
                "pruneOldAuditEvents ($phase) nao deve usar USE TEMP B-TREE: $pruneAuditPlan",
                pruneAuditPlan.contains("USE TEMP B-TREE"),
            )

            // 4) humanConversationsFlow() e ClientesDao.robotStatusAttentionRows.
            val humanCaptured = captureSingleQuery(captured, "SELECT", "conversation_sessions") {
                assertEquals(5, dao.humanConversationsFlow().first().size)
            }
            val humanPlan = explainQueryPlan(readable, humanCaptured)
            assertTrue(
                "humanConversationsFlow ($phase) deve usar index_conversation_sessions_step_updatedAt_conversationId: $humanPlan",
                humanPlan.contains("index_conversation_sessions_step_updatedAt_conversationId"),
            )
            assertFalse(
                "humanConversationsFlow ($phase) nao deve usar USE TEMP B-TREE: $humanPlan",
                humanPlan.contains("USE TEMP B-TREE"),
            )
            assertFalse(
                "humanConversationsFlow ($phase) nao deve cair em index_conversation_sessions_updatedAt: $humanPlan",
                humanPlan.contains("index_conversation_sessions_updatedAt"),
            )

            captured.clear()
            db.clientesDao().robotStatusAttentionRows(OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
            val robotCaptured = captured.single {
                it.sql.trimStart().startsWith("WITH", ignoreCase = true) &&
                    it.sql.contains("conversation_sessions", ignoreCase = true)
            }
            val robotPlan = explainQueryPlan(readable, robotCaptured)
            assertTrue(
                "robotStatusAttentionRows ($phase) deve usar COVERING INDEX index_conversation_sessions_step_updatedAt_conversationId: $robotPlan",
                robotHumanCovering.containsMatchIn(robotPlan),
            )

            // 5) timeBlocksOverlapping() e blocked().
            var overlappingBlocks: List<TimeBlockEntity> = emptyList()
            val overlapCaptured = captureSingleQuery(captured, "SELECT", "time_blocks") {
                overlappingBlocks = dao.timeBlocksOverlapping(windowStart, windowEnd)
            }
            assertEquals(listOf("tb-fut-0", "tb-fut-1"), overlappingBlocks.map { it.id })
            val overlapPlan = explainQueryPlan(readable, overlapCaptured)
            assertTrue(
                "timeBlocksOverlapping ($phase) deve usar index_time_blocks_endsAtEpochMs: $overlapPlan",
                overlapPlan.contains("index_time_blocks_endsAtEpochMs"),
            )
            assertFalse(
                "timeBlocksOverlapping ($phase) nao deve usar indice de startsAtEpochMs: $overlapPlan",
                overlapPlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "timeBlocksOverlapping ($phase) nao deve fazer SCAN em time_blocks: $overlapPlan",
                fullScanTimeBlocks.containsMatchIn(overlapPlan),
            )

            var blockedCount = -1
            val blockedCaptured = captureSingleQuery(captured, "SELECT", "time_blocks") {
                blockedCount = dao.blocked("p1", windowStart, windowEnd)
            }
            assertEquals(2, blockedCount)
            val blockedPlan = explainQueryPlan(readable, blockedCaptured)
            assertTrue(
                "blocked ($phase) deve usar index_time_blocks_professionalId_endsAtEpochMs: $blockedPlan",
                blockedPlan.contains("index_time_blocks_professionalId_endsAtEpochMs"),
            )
            assertFalse(
                "blocked ($phase) nao deve usar indice de startsAtEpochMs: $blockedPlan",
                blockedPlan.contains("startsAtEpochMs"),
            )
            assertFalse(
                "blocked ($phase) nao deve fazer SCAN em time_blocks: $blockedPlan",
                fullScanTimeBlocks.containsMatchIn(blockedPlan),
            )
        }
    }

    @Test(timeout = 30_000)
    fun `displayReminders preserves exact ordering parity across PENDING ASC mixed DONE and CANCELLED DESC ties and 101 cap`() = withTrackedInMemoryDb { db, _ ->
        val dao = db.dao()

        // Tabela vazia retorna lista vazia.
        assertEquals(emptyList<ReminderEntity>(), dao.displayReminders().first())

        dao.insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", baseNow, baseNow + hourMs, "CONFIRMED"))

        fun expectedOrder(all: List<ReminderEntity>): List<String> =
            all.sortedWith(
                compareBy<ReminderEntity>(
                    { if (it.status == "PENDING") 0 else 1 },
                    { if (it.status == "PENDING") it.dueAtEpochMs else 0L },
                ).thenByDescending {
                    if (it.status == "PENDING") 0L else it.dueAtEpochMs
                }.thenBy {
                    it.id
                },
            ).take(101).map { it.id }

        // Cenario 1: 40 PENDING com empates + 110 DONE e 110 CANCELLED intercalados com empates de dueAtEpochMs.
        db.withTransaction {
            for (i in 0 until 40) {
                val due = 10_000L + (i / 3) * 100L
                val id = "p-" + (40 - i).toString().padStart(3, '0')
                dao.insertReminder(ReminderEntity(id, "a1", due, "PENDING", "rk-$id", baseNow))
            }
            for (i in 0 until 110) {
                val due = 50_000L + (i / 2) * 100L
                val dId = "d-" + (110 - i).toString().padStart(3, '0')
                val cId = "c-" + (110 - i).toString().padStart(3, '0')
                dao.insertReminder(ReminderEntity(dId, "a1", due, "DONE", "rk-$dId", baseNow))
                dao.insertReminder(ReminderEntity(cId, "a1", due, "CANCELLED", "rk-$cId", baseNow))
            }
        }
        val allMixed = dao.reminders().first()
        val displayedMixed = dao.displayReminders().first()
        assertEquals(101, displayedMixed.size)
        assertEquals(expectedOrder(allMixed), displayedMixed.map { it.id })

        // Cenario 2: mais de 101 PENDING (total 130 PENDING) -> somente os 101 PENDING mais cedo.
        db.withTransaction {
            for (i in 40 until 130) {
                val due = 10_000L + (i / 3) * 100L
                val id = "p-" + (200 - i).toString().padStart(3, '0')
                dao.insertReminder(ReminderEntity(id, "a1", due, "PENDING", "rk-$id", baseNow))
            }
        }
        val allOverCap = dao.reminders().first()
        val displayedOverCap = dao.displayReminders().first()
        assertEquals(101, displayedOverCap.size)
        assertTrue(displayedOverCap.all { it.status == "PENDING" })
        assertEquals(expectedOrder(allOverCap), displayedOverCap.map { it.id })
    }

    @Test(timeout = 30_000)
    fun `timeBlocksOverlapping and blocked enforce semi open boundaries tie breaking and extreme Long values`() = withTrackedInMemoryDb { db, _ ->
        val dao = db.dao()
        val writable = db.openHelper.writableDatabase

        // Tabela vazia.
        assertEquals(emptyList<TimeBlockEntity>(), dao.timeBlocksOverlapping(baseNow, baseNow + hourMs))
        assertEquals(0, dao.blocked("p1", baseNow, baseNow + hourMs))

        val start = baseNow + 10_000L
        val end = baseNow + 20_000L

        // Inseridos fora de ordem ("b", "c", "a") para validar desempate deterministico por id ASC.
        dao.saveTimeBlocks(
            listOf(
                TimeBlockEntity("ends-eq-start", "p1", start - 5_000L, start, "Borda esquerda fora"),
                TimeBlockEntity("starts-eq-end", "p1", end, end + 5_000L, "Borda direita fora"),
                TimeBlockEntity("b", "p1", start + 1_000L, end - 1_000L, "Empate b"),
                TimeBlockEntity("c", "p2", start + 1_000L, end - 1_000L, "Empate c outro prof"),
                TimeBlockEntity("a", "p1", start + 1_000L, end - 1_000L, "Empate a"),
                TimeBlockEntity("ends-start-plus-1", "p1", start - 5_000L, start + 1L, "Sobrepoe 1ms esq"),
                TimeBlockEntity("starts-end-minus-1", "p1", end - 1L, end + 5_000L, "Sobrepoe 1ms dir"),
                TimeBlockEntity("ext-min", "p1", Long.MIN_VALUE, Long.MIN_VALUE + 1_000L, "Minimo"),
                TimeBlockEntity("ext-max", "p1", Long.MAX_VALUE - 1_000L, Long.MAX_VALUE, "Maximo"),
            ),
        )

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            assertEquals(
                "timeBlocksOverlapping ($phase)",
                listOf("ends-start-plus-1", "a", "b", "c", "starts-end-minus-1"),
                dao.timeBlocksOverlapping(start, end).map { it.id },
            )
            assertEquals("blocked p1 ($phase)", 4, dao.blocked("p1", start, end))
            assertEquals("blocked p2 ($phase)", 1, dao.blocked("p2", start, end))
            assertEquals("blocked unknown ($phase)", 0, dao.blocked("p-unknown", start, end))

            // Janela degenerada (start == end == mid) casa apenas quem contem estritamente mid.
            val mid = start + 5_000L
            assertEquals(listOf("a", "b", "c"), dao.timeBlocksOverlapping(mid, mid).map { it.id })
            assertEquals(2, dao.blocked("p1", mid, mid))

            // Extremos de Long com operador unario +startsAtEpochMs.
            assertEquals(listOf("ext-min"), dao.timeBlocksOverlapping(Long.MIN_VALUE, Long.MIN_VALUE + 1L).map { it.id })
            assertEquals(1, dao.blocked("p1", Long.MIN_VALUE, Long.MIN_VALUE + 1L))
            assertEquals(listOf("ext-max"), dao.timeBlocksOverlapping(Long.MAX_VALUE - 1L, Long.MAX_VALUE).map { it.id })
            assertEquals(1, dao.blocked("p1", Long.MAX_VALUE - 1L, Long.MAX_VALUE))
        }
    }
}
