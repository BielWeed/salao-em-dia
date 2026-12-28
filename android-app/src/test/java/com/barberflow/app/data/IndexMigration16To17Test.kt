package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IndexMigration16To17Test {
    private data class IndexSpec(
        val name: String,
        val unique: Boolean,
        val columns: List<String>,
    )

    private val newIndicesByTable: Map<String, List<IndexSpec>> = mapOf(
        "outbox" to listOf(
            IndexSpec("index_outbox_conversationId_state", false, listOf("conversationId", "state")),
            IndexSpec("index_outbox_state", false, listOf("state")),
        ),
        "messaging_bindings" to listOf(
            IndexSpec("index_messaging_bindings_clientId_blocked", false, listOf("clientId", "blocked")),
            IndexSpec("index_messaging_bindings_lastSeenAt", false, listOf("lastSeenAt")),
            IndexSpec("index_messaging_bindings_blocked_lastSeenAt", false, listOf("blocked", "lastSeenAt")),
        ),
        "conversation_sessions" to listOf(
            IndexSpec("index_conversation_sessions_clientId", false, listOf("clientId")),
            IndexSpec("index_conversation_sessions_updatedAt", false, listOf("updatedAt")),
            IndexSpec("index_conversation_sessions_step", false, listOf("step")),
        ),
        "appointments" to listOf(
            IndexSpec("index_appointments_startsAtEpochMs", false, listOf("startsAtEpochMs")),
            IndexSpec(
                "index_appointments_status_startsAtEpochMs_endsAtEpochMs",
                false,
                listOf("status", "startsAtEpochMs", "endsAtEpochMs"),
            ),
            IndexSpec(
                "index_appointments_professionalId_status_startsAtEpochMs_endsAtEpochMs",
                false,
                listOf("professionalId", "status", "startsAtEpochMs", "endsAtEpochMs"),
            ),
            IndexSpec(
                "index_appointments_clientId_status_startsAtEpochMs",
                false,
                listOf("clientId", "status", "startsAtEpochMs"),
            ),
        ),
        "time_blocks" to listOf(
            IndexSpec("index_time_blocks_startsAtEpochMs_endsAtEpochMs", false, listOf("startsAtEpochMs", "endsAtEpochMs")),
            IndexSpec(
                "index_time_blocks_professionalId_startsAtEpochMs_endsAtEpochMs",
                false,
                listOf("professionalId", "startsAtEpochMs", "endsAtEpochMs"),
            ),
        ),
        "reminders" to listOf(
            IndexSpec("index_reminders_dueAtEpochMs", false, listOf("dueAtEpochMs")),
            IndexSpec("index_reminders_appointmentId_status", false, listOf("appointmentId", "status")),
        ),
        "clients" to listOf(
            IndexSpec("index_clients_name", false, listOf("name")),
        ),
    )

    private val preservedIndicesByTable: Map<String, List<IndexSpec>> = mapOf(
        "outbox" to listOf(
            IndexSpec("index_outbox_deduplicationKey", true, listOf("deduplicationKey")),
        ),
        "appointments" to listOf(
            IndexSpec("index_appointments_professionalId", false, listOf("professionalId")),
            IndexSpec("index_appointments_clientId", false, listOf("clientId")),
        ),
        "time_blocks" to listOf(
            IndexSpec("index_time_blocks_professionalId", false, listOf("professionalId")),
        ),
        "reminders" to listOf(
            IndexSpec("index_reminders_appointmentId", false, listOf("appointmentId")),
            IndexSpec("index_reminders_requestKey", true, listOf("requestKey")),
        ),
        "local_audit_events" to listOf(
            IndexSpec("index_local_audit_events_appointmentId", false, listOf("appointmentId")),
            IndexSpec("index_local_audit_events_occurredAt", false, listOf("occurredAt")),
        ),
    )

    // Índices aditivos introduzidos depois (v18 e v19): somados apenas em assertAllExpectedIndices
    // para manter a contagem v17 (17 índices) e o check de rollback na v16 intactos.
    private val laterIndicesByTable: Map<String, List<IndexSpec>> = mapOf(
        "appointments" to listOf(
            IndexSpec("index_appointments_professionalId_status_endsAtEpochMs", false, listOf("professionalId", "status", "endsAtEpochMs")),
            IndexSpec("index_appointments_status_endsAtEpochMs", false, listOf("status", "endsAtEpochMs")),
            IndexSpec("index_appointments_serviceId_status_startsAtEpochMs", false, listOf("serviceId", "status", "startsAtEpochMs")),
        ),
        "outbox" to listOf(
            IndexSpec("index_outbox_conversationId", false, listOf("conversationId")),
        ),
        "clients" to listOf(
            IndexSpec("index_clients_source", false, listOf("source")),
        ),
        "inbound_events" to listOf(
            IndexSpec("index_inbound_events_receivedAt", false, listOf("receivedAt")),
        ),
        "reminders" to listOf(
            IndexSpec("index_reminders_status_dueAtEpochMs_id", false, listOf("status", "dueAtEpochMs", "id")),
        ),
        "local_audit_events" to listOf(
            IndexSpec("index_local_audit_events_occurredAt_id", false, listOf("occurredAt", "id")),
        ),
        "time_blocks" to listOf(
            IndexSpec("index_time_blocks_endsAtEpochMs", false, listOf("endsAtEpochMs")),
            IndexSpec("index_time_blocks_professionalId_endsAtEpochMs", false, listOf("professionalId", "endsAtEpochMs")),
        ),
        "conversation_sessions" to listOf(
            IndexSpec(
                "index_conversation_sessions_step_updatedAt_conversationId",
                false,
                listOf("step", "updatedAt", "conversationId"),
            ),
        ),
    )

    private fun loadSchema16(): JSONObject {
        val path = "schemas/com.barberflow.app.data.AppDatabase/16.json"
        return JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText())
            .getJSONObject("database")
    }

    private fun createV16Helper(context: Context, name: String, seed: Boolean): SupportSQLiteOpenHelper {
        context.deleteDatabase(name)
        val schema = loadSchema16()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(16) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        if (seed) {
                            seedRows(db)
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        return helper
    }

    private fun seedRows(db: SupportSQLiteDatabase) {
        // Duplicatas intencionais em colunas dos novos índices não-únicos e NULL em messaging_bindings.clientId.
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c1','Maria Teste','11900000001',NULL,1)",
        )
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c2','Maria Teste','11900000002','whatsapp',0)",
        )
        db.execSQL("INSERT INTO professionals(id,name,active) VALUES ('p1','Rafael Teste',1)")
        db.execSQL("INSERT INTO services(id,name,durationMinutes,priceCents,active) VALUES ('s1','Corte',30,3500,1)")
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents,priceFrozen) " +
                "VALUES ('a-1','c1','p1','s1',1700000000000,1700001800000,'CONFIRMED',3500,1)",
        )
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents,priceFrozen) " +
                "VALUES ('a-2','c1','p1','s1',1700000000000,1700001800000,'CONFIRMED',3500,0)",
        )
        db.execSQL(
            "INSERT INTO time_blocks(id,professionalId,startsAtEpochMs,endsAtEpochMs,reason) " +
                "VALUES ('tb-1','p1',1700010000000,1700013600000,'Almoço')",
        )
        db.execSQL(
            "INSERT INTO time_blocks(id,professionalId,startsAtEpochMs,endsAtEpochMs,reason) " +
                "VALUES ('tb-2','p1',1700010000000,1700013600000,'Reunião')",
        )
        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                "VALUES ('r-1','a-1',1699996400000,'PENDING','rk-1',1700000000000)",
        )
        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                "VALUES ('r-2','a-1',1699996400000,'PENDING','rk-2',1700000000000)",
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) " +
                "VALUES ('ob-1','chat-1','Oi 1','dk-1','PENDING',0,0)",
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) " +
                "VALUES ('ob-2','chat-1','Oi 2','dk-2','PENDING',1,5000)",
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) " +
                "VALUES ('chat-1','Maria 1','c1',0,5000,1000,2000,0,0,0)",
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) " +
                "VALUES ('chat-2','Maria 2','c1',0,5000,1000,2000,0,0,0)",
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) " +
                "VALUES ('chat-null','Sem cliente',NULL,1,0,0,0,1,0,0)",
        )
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) " +
                "VALUES ('chat-1','c1','MENU',NULL,NULL,NULL,NULL,0,7000,'bk-1','BOOK',NULL)",
        )
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) " +
                "VALUES ('chat-2','c1','MENU','s1','p1','2026-12-27','10:00',1,7000,'bk-2','RESCHEDULE','a-1')",
        )
    }

    private fun readTableIndices(db: SupportSQLiteDatabase, table: String): Map<String, IndexSpec> {
        val rawIndices = mutableListOf<Pair<String, Boolean>>()
        db.query("PRAGMA index_list(`$table`)").use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow("name")
            val uniqueIdx = cursor.getColumnIndexOrThrow("unique")
            while (cursor.moveToNext()) {
                val indexName = cursor.getString(nameIdx)
                if (!indexName.startsWith("sqlite_autoindex_")) {
                    rawIndices.add(indexName to (cursor.getInt(uniqueIdx) == 1))
                }
            }
        }
        return rawIndices.associate { (indexName, unique) ->
            val columnsBySeq = mutableListOf<Pair<Int, String>>()
            db.query("PRAGMA index_info(`$indexName`)").use { cursor ->
                val seqIdx = cursor.getColumnIndexOrThrow("seqno")
                val colNameIdx = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) {
                    columnsBySeq.add(cursor.getInt(seqIdx) to cursor.getString(colNameIdx))
                }
            }
            val orderedColumns = columnsBySeq.sortedBy { it.first }.map { it.second }
            indexName to IndexSpec(indexName, unique, orderedColumns)
        }
    }

    private fun assertAllExpectedIndices(db: SupportSQLiteDatabase) {
        assertEquals(17, newIndicesByTable.values.sumOf { it.size })
        for (table in newIndicesByTable.keys + laterIndicesByTable.keys) {
            val actual = readTableIndices(db, table)
            val expected = newIndicesByTable[table].orEmpty() +
                preservedIndicesByTable[table].orEmpty() +
                laterIndicesByTable[table].orEmpty()
            assertEquals("Conjunto de índices inesperado em $table", expected.map { it.name }.toSet(), actual.keys)
            for (spec in expected) {
                assertEquals("Especificação divergente em $table.${spec.name}", spec, actual[spec.name])
            }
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

    @Test
    fun `v16 migration creates all 17 indices, preserves duplicate and null rows, keeps unique constraints and is idempotent`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "index-migration-16-17.db"
        createV16Helper(context, name, seed = true).close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            assertEquals(19, writable.version)
            assertAllExpectedIndices(writable)

            // Dados existentes (incluindo duplicatas e NULL) preservados integralmente.
            assertEquals(
                listOf(
                    ClientEntity("c1", "Maria Teste", "11900000001", source = null, nameConfirmed = true),
                    ClientEntity("c2", "Maria Teste", "11900000002", source = "whatsapp", nameConfirmed = false),
                ),
                db.dao().clients().first().sortedBy { it.id },
            )
            assertEquals(
                listOf(
                    OutboxEntity("ob-1", "chat-1", "Oi 1", "dk-1", "PENDING", 0, 0L),
                    OutboxEntity("ob-2", "chat-1", "Oi 2", "dk-2", "PENDING", 1, 5000L),
                ),
                db.dao().outboxMessages(),
            )
            assertEquals(
                listOf(
                    MessagingBindingEntity("chat-1", "Maria 1", "c1", false, 5000L, 1000L, 2000L, false, 0, 0L),
                    MessagingBindingEntity("chat-2", "Maria 2", "c1", false, 5000L, 1000L, 2000L, false, 0, 0L),
                    MessagingBindingEntity("chat-null", "Sem cliente", null, true, 0L, 0L, 0L, true, 0, 0L),
                ),
                db.dao().messagingBindings().first().sortedBy { it.conversationId },
            )
            assertEquals(
                listOf(
                    ConversationSessionEntity("chat-1", "c1", "MENU", null, null, null, null, false, 7000L, "bk-1", "BOOK", null),
                    ConversationSessionEntity("chat-2", "c1", "MENU", "s1", "p1", "2026-12-27", "10:00", true, 7000L, "bk-2", "RESCHEDULE", "a-1"),
                ),
                db.dao().conversations().first().sortedBy { it.conversationId },
            )
            assertEquals(
                listOf(
                    AppointmentEntity("a-1", "c1", "p1", "s1", 1_700_000_000_000L, 1_700_001_800_000L, "CONFIRMED", 3500L, true),
                    AppointmentEntity("a-2", "c1", "p1", "s1", 1_700_000_000_000L, 1_700_001_800_000L, "CONFIRMED", 3500L, false),
                ),
                db.dao().appointments().first().sortedBy { it.id },
            )
            assertEquals(
                listOf(
                    TimeBlockEntity("tb-1", "p1", 1_700_010_000_000L, 1_700_013_600_000L, "Almoço"),
                    TimeBlockEntity("tb-2", "p1", 1_700_010_000_000L, 1_700_013_600_000L, "Reunião"),
                ),
                db.dao().allTimeBlocks().sortedBy { it.id },
            )
            assertEquals(
                listOf(
                    ReminderEntity("r-1", "a-1", 1_699_996_400_000L, "PENDING", "rk-1", 1_700_000_000_000L),
                    ReminderEntity("r-2", "a-1", 1_699_996_400_000L, "PENDING", "rk-2", 1_700_000_000_000L),
                ),
                db.dao().reminders().first().sortedBy { it.id },
            )

            // Índices únicos pré-existentes seguem bloqueando duplicatas.
            try {
                writable.execSQL(
                    "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) " +
                        "VALUES ('ob-dup','chat-1','dup','dk-1','PENDING',0,0)",
                )
                fail("Esperava SQLiteConstraintException para deduplicationKey duplicada")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }
            try {
                writable.execSQL(
                    "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) " +
                        "VALUES ('r-dup','a-1',1699996400000,'PENDING','rk-1',1700000000000)",
                )
                fail("Esperava SQLiteConstraintException para requestKey duplicada")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }

            // Idempotência: executar a migração novamente sobre banco já migrado não altera dados nem índices.
            AppDatabase.MIGRATION_16_17.migrate(writable)
            assertAllExpectedIndices(writable)
            assertEquals(2, db.dao().outboxMessages().size)
            assertEquals(3, db.dao().messagingBindings().first().size)
            assertEquals(2, db.dao().conversations().first().size)
            assertEquals(2, db.dao().appointments().first().size)
            assertEquals(2, db.dao().allTimeBlocks().size)
            assertEquals(2, db.dao().reminders().first().size)
            assertEquals(2, db.dao().clients().first().size)

            // Plano de consulta para buscas diretas por igualdade com índice inequívoco.
            val outboxPlan = queryPlanDetails(writable, "SELECT * FROM outbox WHERE conversationId = 'chat-1' AND state = 'PENDING'")
            assertTrue("Plano outbox sem índice esperado: $outboxPlan", outboxPlan.contains("index_outbox_conversationId_state"))
            val bindingsPlan = queryPlanDetails(writable, "SELECT * FROM messaging_bindings WHERE clientId = 'c1' AND blocked = 0")
            assertTrue("Plano messaging_bindings sem índice esperado: $bindingsPlan", bindingsPlan.contains("index_messaging_bindings_clientId_blocked"))
            val sessionsPlan = queryPlanDetails(writable, "SELECT * FROM conversation_sessions WHERE clientId = 'c1'")
            assertTrue("Plano conversation_sessions sem índice esperado: $sessionsPlan", sessionsPlan.contains("index_conversation_sessions_clientId"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `v16 migration is transactional on rollback and works on empty database`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "index-migration-16-17-empty.db"
        val helper = createV16Helper(context, name, seed = false)
        try {
            val rawDb = helper.writableDatabase
            assertEquals(16, rawDb.version)

            // Interrupção antes de confirmar transação não deixa índices parciais gravados.
            rawDb.beginTransaction()
            try {
                AppDatabase.MIGRATION_16_17.migrate(rawDb)
            } finally {
                rawDb.endTransaction()
            }
            assertEquals(16, rawDb.version)
            for ((table, expectedNew) in newIndicesByTable) {
                val actualNames = readTableIndices(rawDb, table).keys
                for (spec in expectedNew) {
                    assertFalse("Rollback não deveria manter $table.${spec.name}", spec.name in actualNames)
                }
            }
        } finally {
            helper.close()
        }

        // Migração completa em banco vazio via Room também cria todos os 17 índices novos.
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            assertEquals(19, writable.version)
            assertAllExpectedIndices(writable)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
