package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.DEVOLVIDA_EVENT_PREFIX
import com.barberflow.app.contatos.JUNTO_EVENT_PREFIX
import com.barberflow.app.contatos.MARCADO_EVENT_PREFIX
import com.barberflow.app.contatos.OUTRA_EVENT_PREFIX
import com.barberflow.app.contatos.SEPARADA_EVENT_PREFIX
import com.barberflow.app.contatos.SOLTA_EVENT_PREFIX
import com.barberflow.app.contatos.VARIOS_EVENT_PREFIX
import com.barberflow.app.messaging.ConversationBindings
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
class IndexMigration17To18Test {
    private data class IndexSpec(
        val name: String,
        val unique: Boolean,
        val columns: List<String>,
    )

    private val dayMs = 86_400_000L

    private val permanentPrefixes = listOf(
        DEVOLVIDA_EVENT_PREFIX,
        SEPARADA_EVENT_PREFIX,
        SOLTA_EVENT_PREFIX,
        VARIOS_EVENT_PREFIX,
        MARCADO_EVENT_PREFIX,
        JUNTO_EVENT_PREFIX,
        OUTRA_EVENT_PREFIX,
    )

    private val newIndicesByTable: Map<String, List<IndexSpec>> = mapOf(
        "appointments" to listOf(
            IndexSpec(
                "index_appointments_professionalId_status_endsAtEpochMs",
                false,
                listOf("professionalId", "status", "endsAtEpochMs"),
            ),
            IndexSpec(
                "index_appointments_status_endsAtEpochMs",
                false,
                listOf("status", "endsAtEpochMs"),
            ),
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
    )

    private val preservedIndicesByTable: Map<String, List<IndexSpec>> = mapOf(
        "appointments" to listOf(
            IndexSpec("index_appointments_professionalId", false, listOf("professionalId")),
            IndexSpec("index_appointments_clientId", false, listOf("clientId")),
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
        "outbox" to listOf(
            IndexSpec("index_outbox_deduplicationKey", true, listOf("deduplicationKey")),
            IndexSpec("index_outbox_conversationId_state", false, listOf("conversationId", "state")),
            IndexSpec("index_outbox_state", false, listOf("state")),
        ),
        "clients" to listOf(
            IndexSpec("index_clients_name", false, listOf("name")),
        ),
    )

    // Índices aditivos introduzidos depois (v19) em tabelas já inspecionadas por este teste:
    // somados apenas em assertAllExpectedIndices para manter a contagem v18 (5 índices) e o check de rollback na v17 intactos.
    private val laterIndicesByTable: Map<String, List<IndexSpec>> = mapOf(
        "appointments" to listOf(
            IndexSpec(
                "index_appointments_serviceId_status_startsAtEpochMs",
                false,
                listOf("serviceId", "status", "startsAtEpochMs"),
            ),
        ),
    )

    private fun loadSchema17(): JSONObject {
        val path = "schemas/com.barberflow.app.data.AppDatabase/17.json"
        return JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText())
            .getJSONObject("database")
    }

    private fun createV17Helper(context: Context, name: String, seed: Boolean): SupportSQLiteOpenHelper {
        context.deleteDatabase(name)
        val schema = loadSchema17()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(17) {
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
        // Duplicatas intencionais e NULL em clients.source, além das bordas de 'contatos' e '\u2063'..'\u2064'.
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-null','Ana Null','11900000001',NULL,1)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-exact','Carlos','11900000002','contatos',1)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-sep','Diego','11900000003','contatos\u2063a',1)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-upper','Eva','11900000004','contatos\u2064a',1)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-x','Fabio','11900000005','contatosX',1)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-cap','Gabi','11900000006','Contatos',1)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-wa','Hugo','11900000007','whatsapp',0)")
        db.execSQL("INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES ('c-wa-dup','Hugo','11900000008','whatsapp',0)")

        db.execSQL("INSERT INTO professionals(id,name,active) VALUES ('p1','Rafael Teste',1)")
        db.execSQL("INSERT INTO services(id,name,durationMinutes,priceCents,active) VALUES ('s1','Corte',30,3500,1)")

        // Duplicatas em (professionalId, status, endsAtEpochMs).
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents,priceFrozen) " +
                "VALUES ('a-1','c-exact','p1','s1',1700000000000,1700001800000,'CONFIRMED',3500,1)",
        )
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents,priceFrozen) " +
                "VALUES ('a-2','c-exact','p1','s1',1700000000000,1700001800000,'CONFIRMED',3500,0)",
        )

        // Duplicatas em outbox.conversationId.
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) " +
                "VALUES ('ob-1','chat-1','Oi 1','dk-1','PENDING',0,0)",
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) " +
                "VALUES ('ob-2','chat-1','Oi 2','dk-2','SENT',1,5000)",
        )

        // Duplicatas em inbound_events.receivedAt + todos os 7 prefixos permanentes.
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES ('0000old',1000)")
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES ('ffffold',1000)")
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES ('recent',5000)")
        for (prefix in permanentPrefixes) {
            db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES ('${prefix}chat-1',1000)")
        }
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
        assertEquals(5, newIndicesByTable.values.sumOf { it.size })
        for (table in newIndicesByTable.keys) {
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

    private fun allInboundKeys(db: AppDatabase): Set<String> =
        db.openHelper.readableDatabase.query("SELECT eventKey FROM inbound_events").use { cursor ->
            val keys = mutableSetOf<String>()
            while (cursor.moveToNext()) {
                keys.add(cursor.getString(0))
            }
            keys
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

    private fun withInMemoryDb(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    @Test
    fun `v17 migration creates all 5 indices, preserves duplicate and null rows, keeps v17 indices and is idempotent`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "index-migration-17-18.db"
        createV17Helper(context, name, seed = true).close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            assertEquals(19, writable.version)
            assertAllExpectedIndices(writable)

            // Dados existentes (incluindo duplicatas, NULL e os 7 prefixos permanentes) preservados.
            assertEquals(8, db.dao().clients().first().size)
            assertEquals(null, db.dao().client("c-null")?.source)
            assertEquals("contatos\u2063a", db.dao().client("c-sep")?.source)
            assertEquals(
                listOf(
                    AppointmentEntity("a-1", "c-exact", "p1", "s1", 1_700_000_000_000L, 1_700_001_800_000L, "CONFIRMED", 3500L, true),
                    AppointmentEntity("a-2", "c-exact", "p1", "s1", 1_700_000_000_000L, 1_700_001_800_000L, "CONFIRMED", 3500L, false),
                ),
                db.dao().appointments().first().sortedBy { it.id },
            )
            assertEquals(
                listOf(
                    OutboxEntity("ob-1", "chat-1", "Oi 1", "dk-1", "PENDING", 0, 0L),
                    OutboxEntity("ob-2", "chat-1", "Oi 2", "dk-2", "SENT", 1, 5000L),
                ),
                db.dao().outboxMessages(),
            )
            assertEquals(10, allInboundKeys(db).size)
            for (prefix in permanentPrefixes) {
                assertEquals(1, db.dao().inboundEventCount("${prefix}chat-1"))
            }

            // Índice único pré-existente segue bloqueando duplicatas.
            try {
                writable.execSQL(
                    "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) " +
                        "VALUES ('ob-dup','chat-1','dup','dk-1','PENDING',0,0)",
                )
                fail("Esperava SQLiteConstraintException para deduplicationKey duplicada")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }

            // Idempotência: rodar MIGRATION_17_18 novamente não altera dados nem índices.
            AppDatabase.MIGRATION_17_18.migrate(writable)
            assertAllExpectedIndices(writable)
            assertEquals(8, db.dao().clients().first().size)
            assertEquals(2, db.dao().appointments().first().size)
            assertEquals(2, db.dao().outboxMessages().size)
            assertEquals(10, allInboundKeys(db).size)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `v17 migration is transactional on rollback and works on empty database`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "index-migration-17-18-empty.db"
        val helper = createV17Helper(context, name, seed = false)
        try {
            val rawDb = helper.writableDatabase
            assertEquals(17, rawDb.version)

            rawDb.beginTransaction()
            try {
                AppDatabase.MIGRATION_17_18.migrate(rawDb)
            } finally {
                rawDb.endTransaction()
            }
            assertEquals(17, rawDb.version)
            for ((table, expectedNew) in newIndicesByTable) {
                val actualNames = readTableIndices(rawDb, table).keys
                for (spec in expectedNew) {
                    assertFalse("Rollback não deveria manter $table.${spec.name}", spec.name in actualNames)
                }
            }
            for ((table, expectedPreserved) in preservedIndicesByTable) {
                val actualNames = readTableIndices(rawDb, table).keys
                for (spec in expectedPreserved) {
                    assertTrue("Rollback não deveria remover $table.${spec.name}", spec.name in actualNames)
                }
            }
        } finally {
            helper.close()
        }

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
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

    @Test
    fun `new v18 indices are selected by SQLite query planner`() = withInMemoryDb { db ->
        val writable = db.openHelper.writableDatabase

        val futurePlan = queryPlanDetails(
            writable,
            "SELECT * FROM appointments WHERE status='CONFIRMED' AND endsAtEpochMs > 1700000000000 ORDER BY startsAtEpochMs,id",
        )
        assertTrue("Plano futureConfirmedAppointments sem índice esperado: $futurePlan", futurePlan.contains("index_appointments_status_endsAtEpochMs"))

        val futureByProPlan = queryPlanDetails(
            writable,
            "SELECT * FROM appointments WHERE professionalId='p1' AND status='CONFIRMED' AND endsAtEpochMs > 1700000000000 ORDER BY startsAtEpochMs,id",
        )
        assertTrue(
            "Plano futureConfirmedAppointmentsForProfessional sem índice esperado: $futureByProPlan",
            futureByProPlan.contains("index_appointments_professionalId_status_endsAtEpochMs"),
        )

        val outboxPlan = queryPlanDetails(
            writable,
            "SELECT * FROM outbox WHERE conversationId='chat-1' ORDER BY rowid DESC LIMIT 100",
        )
        assertTrue(
            "Plano outboxForConversation sem índice esperado: $outboxPlan",
            Regex("""\bindex_outbox_conversationId\b""").containsMatchIn(outboxPlan),
        )

        val clientsPlan = queryPlanDetails(
            writable,
            "SELECT * FROM clients WHERE source = 'contatos' OR (source >= 'contatos\u2063' AND source < 'contatos\u2064') ORDER BY name, id",
        )
        assertTrue("Plano clientsFromContacts sem índice esperado: $clientsPlan", clientsPlan.contains("index_clients_source"))

        val prunePlan = queryPlanDetails(
            writable,
            "DELETE FROM inbound_events WHERE receivedAt < 1700000000000 " +
                "AND NOT (eventKey >= 'devolvida:' AND eventKey < 'devolvida;') " +
                "AND NOT (eventKey >= 'separada:' AND eventKey < 'separada;') " +
                "AND NOT (eventKey >= 'solta:' AND eventKey < 'solta;') " +
                "AND NOT (eventKey >= 'varios:' AND eventKey < 'varios;') " +
                "AND NOT (eventKey >= 'marcado:' AND eventKey < 'marcado;') " +
                "AND NOT (eventKey >= 'junto:' AND eventKey < 'junto;') " +
                "AND NOT (eventKey >= 'outra:' AND eventKey < 'outra;') " +
                "AND NOT (eventKey >= 'dano_recuperado:' AND eventKey < 'dano_recuperado;')",
        )
        assertTrue("Plano pruneOldInboundEvents sem índice esperado: $prunePlan", prunePlan.contains("index_inbound_events_receivedAt"))
    }

    @Test
    fun `pruneOldInboundEvents deletes only unprefixed events strictly before cutoff and keeps all 7 permanent prefixes`() = withInMemoryDb { db ->
        val dao = db.dao()
        val cutoff = 10L * dayMs
        val expectedRemaining = mutableSetOf<String>()
        var expectedDeleted = 0

        // Eventos comuns: < cutoff apaga, == cutoff e > cutoff ficam.
        dao.insertEvent(InboundEventEntity("0000old", 0L))
        expectedDeleted++
        dao.insertEvent(InboundEventEntity("ffffold", cutoff - 1L))
        expectedDeleted++
        dao.insertEvent(InboundEventEntity("exact-cutoff", cutoff))
        expectedRemaining += "exact-cutoff"
        dao.insertEvent(InboundEventEntity("after-cutoff", cutoff + 1L))
        expectedRemaining += "after-cutoff"

        // Todos os 7 prefixos permanentes: ficam mesmo com receivedAt = 0L e cutoff - 1L.
        for (prefix in permanentPrefixes) {
            val bare = prefix
            val withSuffix = "${prefix}chat-1"
            dao.insertEvent(InboundEventEntity(bare, 0L))
            dao.insertEvent(InboundEventEntity(withSuffix, cutoff - 1L))
            expectedRemaining += bare
            expectedRemaining += withSuffix

            // Limite exclusivo ';' (um caractere acima de ':') e maiúscula não são marcas permanentes.
            val semicolonKey = "${prefix.dropLast(1)};chat-1"
            dao.insertEvent(InboundEventEntity(semicolonKey, cutoff - 1L))
            expectedDeleted++
        }
        dao.insertEvent(InboundEventEntity("Devolvida:chat-1", cutoff - 1L))
        expectedDeleted++
        dao.insertEvent(InboundEventEntity("SOLTA:chat-1", cutoff - 1L))
        expectedDeleted++

        // Borda: cutoff negativo ou zero não apaga nada com receivedAt >= 0.
        assertEquals(0, dao.pruneOldInboundEvents(-1L))
        assertEquals(0, dao.pruneOldInboundEvents(0L))

        val deleted = dao.pruneOldInboundEvents(cutoff)
        assertEquals(expectedDeleted, deleted)
        assertEquals(expectedRemaining, allInboundKeys(db))

        // Segunda chamada é idempotente.
        assertEquals(0, dao.pruneOldInboundEvents(cutoff))
    }

    @Test
    fun `ConversationBindings observe prunes only unprefixed inbound events older than 30 days`() = withInMemoryDb { db ->
        val dao = db.dao()
        val bindings = ConversationBindings(db)
        val chat = "wa:" + "a".repeat(64)

        // Relógio pequeno (now < 30d): cutoff <= 0 não apaga receivedAt = 0L.
        dao.insertEvent(InboundEventEntity("zero-ts", 0L))
        bindings.observe(chat, "Ana", 1_000L)
        assertEquals(1, dao.inboundEventCount("zero-ts"))

        val now = 40L * dayMs
        val cutoff = now - 30L * dayMs
        dao.insertEvent(InboundEventEntity("old-msg", cutoff - 1L))
        dao.insertEvent(InboundEventEntity("boundary-msg", cutoff))
        dao.insertEvent(InboundEventEntity("fresh-msg", now - dayMs))
        for (prefix in permanentPrefixes) {
            dao.insertEvent(InboundEventEntity("${prefix}kept", 0L))
        }

        bindings.observe(chat, "Ana", now)

        assertEquals(0, dao.inboundEventCount("zero-ts"))
        assertEquals(0, dao.inboundEventCount("old-msg"))
        assertEquals(1, dao.inboundEventCount("boundary-msg"))
        assertEquals(1, dao.inboundEventCount("fresh-msg"))
        for (prefix in permanentPrefixes) {
            assertEquals("Marca permanente $prefix deve sobreviver à poda de 30 dias", 1, dao.inboundEventCount("${prefix}kept"))
        }
    }

    @Test
    fun `futureConfirmedAppointments matches open overlapping query and orders ties by id`() = withInMemoryDb { db ->
        val dao = db.dao()
        dao.saveClient(ClientEntity("c1", "Ana", "11900000001"))
        dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
        dao.saveService(ServiceEntity("s1", "Corte", 30, 3500L))
        val now = 1_700_000_000_000L

        // Inseridos fora de ordem para validar ORDER BY startsAtEpochMs, id.
        dao.insertAppointment(AppointmentEntity("a-past", "c1", "p1", "s1", now - 7_200_000L, now - 3_600_000L, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-eq-end", "c1", "p1", "s1", now - 3_600_000L, now, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-cancel", "c1", "p1", "s1", now + 3_600_000L, now + 7_200_000L, "CANCELLED"))
        dao.insertAppointment(AppointmentEntity("a-fut-z", "c1", "p1", "s1", now + 3_600_000L, now + 5_400_000L, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-fut-a", "c1", "p1", "s1", now + 3_600_000L, now + 5_400_000L, "CONFIRMED"))
        dao.insertAppointment(AppointmentEntity("a-ongoing", "c1", "p1", "s1", now - 60_000L, now + 1L, "CONFIRMED"))

        val future = dao.futureConfirmedAppointments(now)
        assertEquals(listOf("a-ongoing", "a-fut-a", "a-fut-z"), future.map { it.id })
        assertEquals(dao.confirmedAppointmentsOverlapping(now, Long.MAX_VALUE), future)
    }

    @Test
    fun `clientsFromContacts matches exact contatos and invisible separator prefix range only`() = withInMemoryDb { db ->
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-null", "Ana", "1", source = null))
        dao.saveClient(ClientEntity("c-exact", "Bia", "2", source = "contatos"))
        dao.saveClient(ClientEntity("c-tie-z", "Caio", "3", source = "contatos\u2063"))
        dao.saveClient(ClientEntity("c-tie-a", "Caio", "4", source = "contatos\u2063a"))
        dao.saveClient(ClientEntity("c-alias", "Diego", "5", source = "contatos\u2063Diego\u2063Dieguinho"))
        dao.saveClient(ClientEntity("c-upper-bound", "Eva", "6", source = "contatos\u2064a"))
        dao.saveClient(ClientEntity("c-below", "Fabi", "7", source = "contatos\u2062a"))
        dao.saveClient(ClientEntity("c-suffix-x", "Gabi", "8", source = "contatosX"))
        dao.saveClient(ClientEntity("c-cap", "Hugo", "9", source = "Contatos"))
        dao.saveClient(ClientEntity("c-wa", "Iara", "10", source = "whatsapp"))

        assertEquals(
            listOf("c-exact", "c-tie-a", "c-tie-z", "c-alias"),
            db.clientesDao().clientsFromContacts().map { it.id },
        )
    }
}
