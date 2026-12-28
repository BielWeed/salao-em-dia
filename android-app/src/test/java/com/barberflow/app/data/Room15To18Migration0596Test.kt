package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.devolvidaEventKey
import com.barberflow.app.contatos.ehConversaDaDonaSemCliente
import com.barberflow.app.contatos.separadaEventKey
import com.barberflow.app.conversation.ConversationMenuEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Teste real encadeado `Room 15 -> 16 -> 17 -> 18 -> 19` partindo da DDL exata de `15.json`
 * (equivalente a `0.5.71`) ate o schema `19.json` validado pelo verifier do Room.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class Room15To18Migration0596Test {
    private data class IndexSpec(
        val table: String,
        val name: String,
        val unique: Boolean,
        val columns: List<String>,
    )

    private data class ColumnSpec(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val defaultValue: String?,
        val primaryKeyPosition: Int,
    )

    private val dayMs = 86_400_000L
    private val nowMs = 1_798_340_000_000L
    private val futureStartMs = nowMs + 2 * 3_600_000L
    private val futureEndMs = futureStartMs + 1_800_000L
    private val laterStartMs = nowMs + 4 * 3_600_000L
    private val laterEndMs = laterStartMs + 1_800_000L
    private val pastStartMs = nowMs - 3 * 3_600_000L
    private val pastEndMs = pastStartMs + 1_800_000L

    private val chatAtivo = "wa:" + "1".repeat(64)
    private val chatPausado = "wa:" + "2".repeat(64)
    private val chatBloqueado = "wa:" + "3".repeat(64)
    private val chatBloqueadoComCliente = "wa:" + "4".repeat(64)
    private val chatDevolvido = "wa:" + "5".repeat(64)
    private val chatDonaSemCliente = "wa:" + "6".repeat(64)
    private val chatReschedule = "wa:" + "7".repeat(64)

    private val sentinelKey = "${BancoDanificado.PREFIXO_SENTINELA_RECUPERACAO}1700000000000:barber-flow.db.danificado-1700000000000"
    private val devolvidaKey = devolvidaEventKey(chatDevolvido, 4_000L)
    private val separadaKey = separadaEventKey(chatDonaSemCliente)

    private val v18NewIndexNames = setOf(
        "index_appointments_professionalId_status_endsAtEpochMs",
        "index_appointments_status_endsAtEpochMs",
        "index_outbox_conversationId",
        "index_clients_source",
        "index_inbound_events_receivedAt",
    )

    private val v19NewIndexNames = setOf(
        "index_appointments_serviceId_status_startsAtEpochMs",
        "index_reminders_status_dueAtEpochMs_id",
        "index_local_audit_events_occurredAt_id",
        "index_time_blocks_endsAtEpochMs",
        "index_time_blocks_professionalId_endsAtEpochMs",
        "index_conversation_sessions_step_updatedAt_conversationId",
    )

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
                val name = idx.getString("name")
                result[name] = IndexSpec(table, name, idx.getBoolean("unique"), cols)
            }
        }
        return result
    }

    private fun expectedColumnsFrom(schema: JSONObject): Map<String, List<ColumnSpec>> {
        val result = linkedMapOf<String, List<ColumnSpec>>()
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            val pkColumns = mutableListOf<String>()
            val pkArr = entity.getJSONObject("primaryKey").getJSONArray("columnNames")
            for (k in 0 until pkArr.length()) {
                pkColumns.add(pkArr.getString(k))
            }
            val cols = mutableListOf<ColumnSpec>()
            val fields = entity.getJSONArray("fields")
            for (j in 0 until fields.length()) {
                val field = fields.getJSONObject(j)
                val colName = field.getString("columnName")
                val pkPos = pkColumns.indexOf(colName).let { if (it >= 0) it + 1 else 0 }
                val defaultValue = if (field.has("defaultValue")) field.getString("defaultValue") else null
                cols.add(
                    ColumnSpec(
                        name = colName,
                        type = field.getString("affinity"),
                        notNull = field.getBoolean("notNull"),
                        defaultValue = defaultValue,
                        primaryKeyPosition = pkPos,
                    ),
                )
            }
            result[table] = cols
        }
        return result
    }

    private fun readSqliteMasterIndices(db: SupportSQLiteDatabase): Map<String, String> {
        val result = linkedMapOf<String, String>()
        db.query("SELECT name, tbl_name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_autoindex_%' ORDER BY tbl_name, name")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    result[cursor.getString(0)] = cursor.getString(1)
                }
            }
        return result
    }

    private fun readAllIndexSpecs(db: SupportSQLiteDatabase): Map<String, IndexSpec> {
        val byTable = readSqliteMasterIndices(db)
        val result = linkedMapOf<String, IndexSpec>()
        for ((indexName, table) in byTable) {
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
            val columnsBySeq = mutableListOf<Pair<Int, String>>()
            db.query("PRAGMA index_info(`$indexName`)").use { cursor ->
                val seqIdx = cursor.getColumnIndexOrThrow("seqno")
                val colNameIdx = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) {
                    columnsBySeq.add(cursor.getInt(seqIdx) to cursor.getString(colNameIdx))
                }
            }
            result[indexName] = IndexSpec(table, indexName, unique, columnsBySeq.sortedBy { it.first }.map { it.second })
        }
        return result
    }

    private fun readTableColumns(db: SupportSQLiteDatabase, table: String): List<ColumnSpec> {
        val cols = mutableListOf<ColumnSpec>()
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow("name")
            val typeIdx = cursor.getColumnIndexOrThrow("type")
            val notNullIdx = cursor.getColumnIndexOrThrow("notnull")
            val defaultIdx = cursor.getColumnIndexOrThrow("dflt_value")
            val pkIdx = cursor.getColumnIndexOrThrow("pk")
            while (cursor.moveToNext()) {
                cols.add(
                    ColumnSpec(
                        name = cursor.getString(nameIdx),
                        type = cursor.getString(typeIdx),
                        notNull = cursor.getInt(notNullIdx) == 1,
                        defaultValue = if (cursor.isNull(defaultIdx)) null else cursor.getString(defaultIdx),
                        primaryKeyPosition = cursor.getInt(pkIdx),
                    ),
                )
            }
        }
        return cols
    }

    private fun readUserVersion(db: SupportSQLiteDatabase): Int =
        db.query("PRAGMA user_version").use { cursor ->
            assertTrue("PRAGMA user_version sem linha", cursor.moveToFirst())
            cursor.getInt(0)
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

    private fun assertMatchesSchema19(db: SupportSQLiteDatabase, schema19: JSONObject) {
        assertEquals(19, db.version)
        assertEquals(19, readUserVersion(db))
        assertEquals(schema19.getString("identityHash"), readIdentityHash(db))
        assertIntegrityAndForeignKeys(db)

        val expectedIndices = expectedIndicesFrom(schema19)
        assertEquals(38, expectedIndices.size)
        val masterIndices = readSqliteMasterIndices(db)
        assertEquals(
            "Conjunto de indices em sqlite_master difere de 19.json",
            expectedIndices.keys,
            masterIndices.keys,
        )
        assertTrue(
            "Todos os 5 indices novos de MIGRATION_17_18 devem existir em sqlite_master",
            masterIndices.keys.containsAll(v18NewIndexNames),
        )
        assertTrue(
            "Todos os 6 indices novos de MIGRATION_18_19 devem existir em sqlite_master",
            masterIndices.keys.containsAll(v19NewIndexNames),
        )
        val actualIndexSpecs = readAllIndexSpecs(db)
        assertEquals(expectedIndices, actualIndexSpecs)

        val expectedColumns = expectedColumnsFrom(schema19)
        assertEquals(19, expectedColumns.size)
        for ((table, cols) in expectedColumns) {
            assertEquals("Colunas divergentes em $table", cols, readTableColumns(db, table))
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

    private fun createV15Helper(context: Context, name: String, seed: Boolean): SupportSQLiteOpenHelper {
        context.deleteDatabase(name)
        val schema15 = loadSchema(15)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(15) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema15.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        val setupQueries = schema15.getJSONArray("setupQueries")
                        for (i in 0 until setupQueries.length()) {
                            db.execSQL(setupQueries.getString(i))
                        }
                        if (seed) {
                            seedRealisticV15Data(db)
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        return helper
    }

    private fun seedRealisticV15Data(db: SupportSQLiteDatabase) {
        db.execSQL("INSERT INTO services(id,name,durationMinutes,priceCents,active) VALUES ('s-cut','Corte',30,3500,1)")
        db.execSQL("INSERT INTO services(id,name,durationMinutes,priceCents,active) VALUES ('s-free','Avaliação',30,0,1)")
        db.execSQL("INSERT INTO services(id,name,durationMinutes,priceCents,active) VALUES ('s-old','Pacote Antigo',45,6000,0)")

        db.execSQL("INSERT INTO professionals(id,name,active) VALUES ('p-1','Rafael',1)")
        db.execSQL("INSERT INTO professionals(id,name,active) VALUES ('p-2','Carla',1)")
        db.execSQL("INSERT INTO professionals(id,name,active) VALUES ('p-3','Ex Barbeiro',0)")

        db.execSQL("INSERT INTO professional_services(professionalId,serviceId) VALUES ('p-1','s-cut')")
        db.execSQL("INSERT INTO professional_services(professionalId,serviceId) VALUES ('p-1','s-free')")
        db.execSQL("INSERT INTO professional_services(professionalId,serviceId) VALUES ('p-2','s-cut')")

        db.execSQL("INSERT INTO working_hours(id,professionalId,dayOfWeek,startMinute,endMinute) VALUES ('wh-1','p-1',1,540,1080)")
        db.execSQL("INSERT INTO working_hours(id,professionalId,dayOfWeek,startMinute,endMinute) VALUES ('wh-2','p-2',3,600,1140)")

        // Duplicata intencional em (professionalId, startsAtEpochMs, endsAtEpochMs).
        db.execSQL(
            "INSERT INTO time_blocks(id,professionalId,startsAtEpochMs,endsAtEpochMs,reason) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("tb-1", "p-1", futureEndMs + 3_600_000L, futureEndMs + 7_200_000L, "Almoço"),
        )
        db.execSQL(
            "INSERT INTO time_blocks(id,professionalId,startsAtEpochMs,endsAtEpochMs,reason) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("tb-2", "p-1", futureEndMs + 3_600_000L, futureEndMs + 7_200_000L, "Reunião"),
        )

        // Telefone normalizado, source nulo/contatos/whatsapp, separador invisivel e homonimo.
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("c-norm-1", "Maria Silva", "5511988880001", null, 1),
        )
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("c-homonimo", "Maria Silva", "5511988880002", "contatos", 1),
        )
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("c-alias", "João Pedro", "5511988880003", "contatos\u2063João Pedro\u2063JP", 1),
        )
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("c-wa", "Ana Costa", "", "whatsapp", 0),
        )
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("c-not-contact", "Lucas", "5511988880004", "contatosX", 1),
        )
        db.execSQL(
            "INSERT INTO clients(id,name,phone,source,nameConfirmed) VALUES (?,?,?,?,?)",
            arrayOf<Any?>("c-wa-dup", "Pedro", "5511988880005", "whatsapp", 0),
        )

        // v15 tem 8 colunas em appointments (sem priceFrozen).
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents) VALUES (?,?,?,?,?,?,?,?)",
            arrayOf<Any?>("a-conf-priced", "c-norm-1", "p-1", "s-cut", futureStartMs, futureEndMs, "CONFIRMED", 3500L),
        )
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents) VALUES (?,?,?,?,?,?,?,?)",
            arrayOf<Any?>("a-conf-dup", "c-alias", "p-1", "s-cut", futureStartMs, futureEndMs, "CONFIRMED", 4200L),
        )
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents) VALUES (?,?,?,?,?,?,?,?)",
            arrayOf<Any?>("a-conf-zero", "c-homonimo", "p-2", "s-free", laterStartMs, laterEndMs, "CONFIRMED", 0L),
        )
        db.execSQL(
            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents) VALUES (?,?,?,?,?,?,?,?)",
            arrayOf<Any?>("a-cancel", "c-norm-1", "p-1", "s-cut", pastStartMs, pastEndMs, "CANCELLED", 3500L),
        )

        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) VALUES (?,?,?,?,?,?)",
            arrayOf<Any?>("r-pend", "a-conf-priced", futureStartMs - 3_600_000L, "PENDING", "rk-pend", futureStartMs),
        )
        db.execSQL(
            "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) VALUES (?,?,?,?,?,?)",
            arrayOf<Any?>("r-done", "a-cancel", pastStartMs - 3_600_000L, "DONE", "rk-done", pastStartMs),
        )

        db.execSQL(
            "INSERT INTO booking_operations(id,appointmentId,startsAtEpochMs,endsAtEpochMs) VALUES (?,?,?,?)",
            arrayOf<Any?>("bo-1", "a-conf-priced", futureStartMs, futureEndMs),
        )
        db.execSQL("INSERT INTO bot_settings(singleton,paused,timezone) VALUES (1,0,'America/Sao_Paulo')")
        db.execSQL(
            "INSERT INTO conversation_preferences(singleton,timeoutMinutes,greeting,invalidInput,metricsConsent,menusOnly,stylePresetId,styleEmojis,styleFormal,styleConcise,frameStyle,frameTitle,paymentMode,pixKey) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(1, 30, "Olá! Como posso ajudar?", "Não entendi.", 1, 0, "PADRAO", 1, 0, 0, "NENHUMA", "${BUSINESS_NAME_MARK}Barbearia 0571", "PIX", "11988880001"),
        )
        db.execSQL("INSERT INTO conversation_metrics(source,started,completed,failed,human) VALUES ('operational',12,8,2,1)")
        db.execSQL("INSERT INTO conversation_metrics(source,started,completed,failed,human) VALUES ('simulator',4,3,1,0)")
        db.execSQL(
            "INSERT INTO conversation_menus(conversationId,kind,itemsJson,createdAt) VALUES (?,?,?,?)",
            arrayOf<Any?>(chatAtivo, "SERVICE", "[{\"id\":\"s-cut\"}]", 5_000L),
        )
        db.execSQL("INSERT INTO message_templates(`key`,body) VALUES ('welcome','Oi, {nome}!')")

        // Bindings: ativo, pausado, pre-bloqueio, bloqueado com cliente, devolvido sem cliente e fala da dona sem cliente.
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatAtivo, "Maria 1", "c-norm-1", 0, 5_000L, 1_000L, 4_500L, 0, 0, 0L),
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatPausado, "Maria 2", "c-homonimo", 1, 6_000L, 2_000L, 5_500L, 0, 3, 5_800L),
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatBloqueado, "Bloqueado Agenda", null, 1, 0L, 0L, 0L, 1, 0, 0L),
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatBloqueadoComCliente, "João Bloqueado", "c-alias", 1, 7_000L, 0L, 6_500L, 1, 0, 7_000L),
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatDevolvido, "Devolvido", null, 0, 8_000L, 4_000L, 0L, 0, 0, 0L),
        )
        db.execSQL(
            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak,pausedAt) VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatDonaSemCliente, "Fala da Dona", null, 1, 8_500L, 0L, 0L, 0, 0, 8_400L),
        )

        // Sessoes: HUMAN e nao-HUMAN (BOOK e RESCHEDULE), com clientId e updatedAt duplicados.
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatPausado, "c-homonimo", "HUMAN", "s-cut", "p-1", "2026-12-27", "10:00", 1, 6_000L, "bk-human", "BOOK", null),
        )
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatAtivo, "c-norm-1", "MENU", null, null, null, null, 0, 5_000L, "bk-menu", "BOOK", null),
        )
        db.execSQL(
            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(chatReschedule, "c-norm-1", "CONFIRM", "s-cut", "p-1", "2026-12-28", "14:00", 0, 6_000L, "bk-resched", "RESCHEDULE", "a-conf-priced"),
        )

        // Outbox: PENDING, SENT, UNCERTAIN, FAILED reconhecido (-1) e FAILED comum.
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES (?,?,?,?,?,?,?)",
            arrayOf<Any?>("ob-pending", chatAtivo, "Confirma?", "dk-pending", "PENDING", 0, 0L),
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES (?,?,?,?,?,?,?)",
            arrayOf<Any?>("ob-sent", chatAtivo, "Confirmado!", "dk-sent", "SENT", 1, 0L),
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES (?,?,?,?,?,?,?)",
            arrayOf<Any?>("ob-uncertain", chatPausado, "Aguarde o barbeiro.", "dk-uncertain", "UNCERTAIN", 1, 0L),
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES (?,?,?,?,?,?,?)",
            arrayOf<Any?>("ob-failed-ack", chatPausado, "Lista enviada", "dk-failed-ack", "FAILED", 2, -1L),
        )
        db.execSQL(
            "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES (?,?,?,?,?,?,?)",
            arrayOf<Any?>("ob-failed-real", chatAtivo, "Falhou", "dk-failed-real", "FAILED", 3, 0L),
        )

        // Inbound events: sentinela de recuperacao, devolvida, separada e eventos comuns (antigo e recente).
        db.execSQL(
            "INSERT INTO inbound_events(eventKey,receivedAt) VALUES (?,?)",
            arrayOf<Any?>(sentinelKey, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE),
        )
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES (?,?)", arrayOf<Any?>(devolvidaKey, 4_000L))
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES (?,?)", arrayOf<Any?>(separadaKey, 3_000L))
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES (?,?)", arrayOf<Any?>("common-old", 1_000L))
        db.execSQL("INSERT INTO inbound_events(eventKey,receivedAt) VALUES (?,?)", arrayOf<Any?>("common-fresh", nowMs - 3_600_000L))

        // v15 tem 4 colunas em local_audit_events (sem clientId).
        db.execSQL(
            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt) VALUES (?,?,?,?)",
            arrayOf<Any?>("ev-book", "BOOKED", "a-conf-priced", 1_000L),
        )
        db.execSQL(
            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt) VALUES (?,?,?,?)",
            arrayOf<Any?>("ev-resched", "RESCHEDULED", "a-conf-priced", 2_000L),
        )
        db.execSQL(
            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt) VALUES (?,?,?,?)",
            arrayOf<Any?>("ev-cancel", "CANCELLED", null, 3_000L),
        )
    }

    private fun openMigratedRoomDb(context: Context, name: String): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()

    private fun allInboundEvents(db: SupportSQLiteDatabase): Map<String, Long> =
        db.query("SELECT eventKey, receivedAt FROM inbound_events").use { cursor ->
            val result = linkedMapOf<String, Long>()
            while (cursor.moveToNext()) {
                result[cursor.getString(0)] = cursor.getLong(1)
            }
            result
        }

    @Test
    fun `chained migration 15 to 18 upgrades realistic 0 5 71 database, passes Room verifier and preserves all 19 tables`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-15-18-realistic-0596.db"
        val schema15 = loadSchema(15)
        val schema19 = loadSchema(19)

        val helper = createV15Helper(context, name, seed = true)
        try {
            val rawV15 = helper.writableDatabase
            assertEquals(15, readUserVersion(rawV15))
            assertEquals(schema15.getString("identityHash"), readIdentityHash(rawV15))
            assertEquals(10, readSqliteMasterIndices(rawV15).size)
        } finally {
            helper.close()
        }

        val db = openMigratedRoomDb(context, name)
        try {
            val writable = db.openHelper.writableDatabase
            assertMatchesSchema19(writable, schema19)

            // Catalogos, vinculos, horarios e bloqueios.
            assertEquals(
                listOf(
                    ServiceEntity("s-free", "Avaliação", 30, 0L, active = true),
                    ServiceEntity("s-cut", "Corte", 30, 3500L, active = true),
                    ServiceEntity("s-old", "Pacote Antigo", 45, 6000L, active = false),
                ),
                db.dao().allServices(),
            )
            assertEquals(
                listOf(
                    ProfessionalEntity("p-2", "Carla", active = true),
                    ProfessionalEntity("p-3", "Ex Barbeiro", active = false),
                    ProfessionalEntity("p-1", "Rafael", active = true),
                ),
                db.dao().allProfessionals(),
            )
            assertEquals(
                listOf(
                    ProfessionalServiceEntity("p-1", "s-cut"),
                    ProfessionalServiceEntity("p-1", "s-free"),
                    ProfessionalServiceEntity("p-2", "s-cut"),
                ),
                db.dao().allProfessionalServices(),
            )
            assertEquals(
                listOf(
                    WorkingHoursEntity("wh-1", "p-1", 1, 540, 1080),
                    WorkingHoursEntity("wh-2", "p-2", 3, 600, 1140),
                ),
                db.dao().allWorkingHours(),
            )
            assertEquals(
                listOf(
                    TimeBlockEntity("tb-1", "p-1", futureEndMs + 3_600_000L, futureEndMs + 7_200_000L, "Almoço"),
                    TimeBlockEntity("tb-2", "p-1", futureEndMs + 3_600_000L, futureEndMs + 7_200_000L, "Reunião"),
                ),
                db.dao().allTimeBlocks(),
            )

            // Clientes (telefone normalizado, source nulo/contatos/whatsapp/contatosX e homonimo).
            assertEquals(
                listOf(
                    ClientEntity("c-wa", "Ana Costa", "", source = "whatsapp", nameConfirmed = false),
                    ClientEntity("c-alias", "João Pedro", "5511988880003", source = "contatos\u2063João Pedro\u2063JP", nameConfirmed = true),
                    ClientEntity("c-not-contact", "Lucas", "5511988880004", source = "contatosX", nameConfirmed = true),
                    ClientEntity("c-homonimo", "Maria Silva", "5511988880002", source = "contatos", nameConfirmed = true),
                    ClientEntity("c-norm-1", "Maria Silva", "5511988880001", source = null, nameConfirmed = true),
                    ClientEntity("c-wa-dup", "Pedro", "5511988880005", source = "whatsapp", nameConfirmed = false),
                ),
                db.dao().clients().first(),
            )

            // Agendamentos (priceCents preservado e priceFrozen = false por padrao na v15->16).
            assertEquals(
                listOf(
                    AppointmentEntity("a-cancel", "c-norm-1", "p-1", "s-cut", pastStartMs, pastEndMs, "CANCELLED", priceCents = 3500L, priceFrozen = false),
                    AppointmentEntity("a-conf-dup", "c-alias", "p-1", "s-cut", futureStartMs, futureEndMs, "CONFIRMED", priceCents = 4200L, priceFrozen = false),
                    AppointmentEntity("a-conf-priced", "c-norm-1", "p-1", "s-cut", futureStartMs, futureEndMs, "CONFIRMED", priceCents = 3500L, priceFrozen = false),
                    AppointmentEntity("a-conf-zero", "c-homonimo", "p-2", "s-free", laterStartMs, laterEndMs, "CONFIRMED", priceCents = 0L, priceFrozen = false),
                ),
                db.dao().appointments().first(),
            )

            // Lembretes, operacoes, configuracoes, preferencias, metricas, menus e modelos.
            assertEquals(
                listOf(
                    ReminderEntity("r-done", "a-cancel", pastStartMs - 3_600_000L, "DONE", "rk-done", pastStartMs),
                    ReminderEntity("r-pend", "a-conf-priced", futureStartMs - 3_600_000L, "PENDING", "rk-pend", futureStartMs),
                ),
                db.dao().reminders().first(),
            )
            assertEquals(BookingOperationEntity("bo-1", "a-conf-priced", futureStartMs, futureEndMs), db.dao().bookingOperation("bo-1"))
            assertEquals(BotSettingsEntity(1, false, "America/Sao_Paulo"), db.dao().settingsValue())
            assertEquals(
                ConversationPreferencesEntity(
                    singleton = 1,
                    timeoutMinutes = 30,
                    greeting = "Olá! Como posso ajudar?",
                    invalidInput = "Não entendi.",
                    metricsConsent = true,
                    menusOnly = false,
                    stylePresetId = "PADRAO",
                    styleEmojis = true,
                    styleFormal = false,
                    styleConcise = false,
                    frameStyle = "NENHUMA",
                    frameTitle = "${BUSINESS_NAME_MARK}Barbearia 0571",
                    paymentMode = "PIX",
                    pixKey = "11988880001",
                ),
                db.dao().conversationPreferences(),
            )
            assertEquals(
                listOf(
                    ConversationMetricsEntity("operational", 12, 8, 2, 1),
                    ConversationMetricsEntity("simulator", 4, 3, 1, 0),
                ),
                db.dao().conversationMetricsFlow().first(),
            )
            assertEquals(
                ConversationMenuEntity(chatAtivo, "SERVICE", "[{\"id\":\"s-cut\"}]", 5_000L),
                db.menus().get(chatAtivo),
            )
            assertEquals(MessageTemplateEntity("welcome", "Oi, {nome}!"), db.templates().get("welcome"))

            // Bindings e sessoes.
            val bindings = db.dao().allMessagingBindings()
            assertEquals(
                listOf(
                    MessagingBindingEntity(chatDonaSemCliente, "Fala da Dona", null, true, 8_500L, 0L, 0L, false, 0, 8_400L),
                    MessagingBindingEntity(chatDevolvido, "Devolvido", null, false, 8_000L, 4_000L, 0L, false, 0, 0L),
                    MessagingBindingEntity(chatBloqueadoComCliente, "João Bloqueado", "c-alias", true, 7_000L, 0L, 6_500L, true, 0, 7_000L),
                    MessagingBindingEntity(chatPausado, "Maria 2", "c-homonimo", true, 6_000L, 2_000L, 5_500L, false, 3, 5_800L),
                    MessagingBindingEntity(chatAtivo, "Maria 1", "c-norm-1", false, 5_000L, 1_000L, 4_500L, false, 0, 0L),
                    MessagingBindingEntity(chatBloqueado, "Bloqueado Agenda", null, true, 0L, 0L, 0L, true, 0, 0L),
                ),
                bindings,
            )
            assertTrue(ehConversaDaDonaSemCliente(bindings.single { it.conversationId == chatDonaSemCliente }))
            assertEquals(
                listOf(
                    ConversationSessionEntity(chatPausado, "c-homonimo", "HUMAN", "s-cut", "p-1", "2026-12-27", "10:00", true, 6_000L, "bk-human", "BOOK", null),
                    ConversationSessionEntity(chatReschedule, "c-norm-1", "CONFIRM", "s-cut", "p-1", "2026-12-28", "14:00", false, 6_000L, "bk-resched", "RESCHEDULE", "a-conf-priced"),
                    ConversationSessionEntity(chatAtivo, "c-norm-1", "MENU", null, null, null, null, false, 5_000L, "bk-menu", "BOOK", null),
                ),
                db.dao().allConversations(),
            )

            // Outbox (incluindo FAILED reconhecido -1).
            val outbox = db.dao().outboxMessages()
            assertEquals(
                listOf(
                    OutboxEntity("ob-pending", chatAtivo, "Confirma?", "dk-pending", "PENDING", 0, 0L),
                    OutboxEntity("ob-sent", chatAtivo, "Confirmado!", "dk-sent", "SENT", 1, 0L),
                    OutboxEntity("ob-uncertain", chatPausado, "Aguarde o barbeiro.", "dk-uncertain", "UNCERTAIN", 1, 0L),
                    OutboxEntity("ob-failed-ack", chatPausado, "Lista enviada", "dk-failed-ack", "FAILED", 2, -1L),
                    OutboxEntity("ob-failed-real", chatAtivo, "Falhou", "dk-failed-real", "FAILED", 3, 0L),
                ),
                outbox,
            )
            assertFalse(outbox.single { it.id == "ob-pending" }.podeTerChegado)
            assertTrue(outbox.single { it.id == "ob-sent" }.podeTerChegado)
            assertTrue(outbox.single { it.id == "ob-uncertain" }.podeTerChegado)
            assertTrue(outbox.single { it.id == "ob-failed-ack" }.podeTerChegado)
            assertFalse(outbox.single { it.id == "ob-failed-real" }.podeTerChegado)

            // Auditoria (clientId nulo em todos os registros legados) e inbound_events intactos.
            assertEquals(
                listOf(
                    AuditEventEntity("ev-cancel", "CANCELLED", null, 3_000L, clientId = null),
                    AuditEventEntity("ev-resched", "RESCHEDULED", "a-conf-priced", 2_000L, clientId = null),
                    AuditEventEntity("ev-book", "BOOKED", "a-conf-priced", 1_000L, clientId = null),
                ),
                db.dao().auditEvents().first(),
            )
            assertEquals(
                mapOf(
                    sentinelKey to BancoDanificado.SENTINELA_RESTORE_ENCAIXE_TRUE,
                    devolvidaKey to 4_000L,
                    separadaKey to 3_000L,
                    "common-old" to 1_000L,
                    "common-fresh" to nowMs - 3_600_000L,
                ),
                allInboundEvents(writable),
            )

            // Consultas reais de BarberDao e ClientesDao pos-migracao.
            assertEquals(listOf("c-alias", "c-homonimo"), db.clientesDao().clientsFromContacts().map { it.id })
            assertEquals(listOf(chatBloqueado), db.clientesDao().contactPreBlocks().map { it.conversationId })
            assertEquals(listOf(chatBloqueadoComCliente), db.clientesDao().bindingsOfClientAll("c-alias").map { it.conversationId })
            assertTrue(db.dao().bindingsForClient("c-alias").isEmpty())
            assertEquals(2, db.clientesDao().appointmentRowCount("c-norm-1"))
            assertEquals(listOf("a-conf-priced"), db.clientesDao().confirmedAppointmentIds("c-norm-1"))
            assertEquals("a-conf-priced", db.clientesDao().firstFutureConfirmed("c-norm-1", nowMs)?.id)
            assertEquals(listOf("a-conf-dup", "a-conf-priced", "a-conf-zero"), db.dao().futureConfirmedAppointments(nowMs).map { it.id })
            assertEquals(listOf("ob-failed-real", "ob-sent", "ob-pending"), db.dao().outboxForConversation(chatAtivo, 10).map { it.id })
            assertEquals(1, db.dao().hasAnyBusinessData())

            // Poda de eventos remove somente common-old e preserva dano_recuperado:, devolvida: e separada:.
            assertEquals(1, db.dao().pruneOldInboundEvents(nowMs - 30L * dayMs))
            assertEquals(
                setOf(sentinelKey, devolvidaKey, separadaKey, "common-fresh"),
                allInboundEvents(writable).keys,
            )
            assertEquals(1, db.dao().inboundEventCount(sentinelKey))
            assertEquals(1, db.dao().inboundEventCount(devolvidaKey))
            assertEquals(1, db.dao().inboundEventCount(separadaKey))
            assertEquals(0, db.dao().inboundEventCount("common-old"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `reopening migrated v18 database is idempotent and MIGRATION_16_17 plus MIGRATION_17_18 tolerate re-execution`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-15-18-idempotent-0596.db"
        val schema19 = loadSchema(19)
        createV15Helper(context, name, seed = true).close()

        val firstDb = openMigratedRoomDb(context, name)
        try {
            val writable = firstDb.openHelper.writableDatabase
            assertMatchesSchema19(writable, schema19)

            // Reexecucao dos passos idempotentes de indice nao altera schema nem linhas.
            AppDatabase.MIGRATION_16_17.migrate(writable)
            AppDatabase.MIGRATION_17_18.migrate(writable)
            AppDatabase.MIGRATION_18_19.migrate(writable)
            assertMatchesSchema19(writable, schema19)
            assertEquals(4, firstDb.dao().appointments().first().size)
            assertEquals(5, firstDb.dao().outboxMessages().size)
            assertEquals(3, firstDb.dao().auditEvents().first().size)
            assertEquals(5, allInboundEvents(writable).size)

            // MIGRATION_15_16 usa ALTER TABLE ADD COLUMN (protegida pelo user_version do Room).
            try {
                AppDatabase.MIGRATION_15_16.migrate(writable)
                fail("Esperava SQLiteException ao forcar MIGRATION_15_16 em banco ja migrado")
            } catch (_: SQLiteException) {
                // esperado
            }
            assertMatchesSchema19(writable, schema19)
        } finally {
            firstDb.close()
        }

        val reopened = openMigratedRoomDb(context, name)
        try {
            val writable = reopened.openHelper.writableDatabase
            assertMatchesSchema19(writable, schema19)
            assertEquals(6, reopened.dao().clients().first().size)
            assertEquals(6, reopened.dao().allMessagingBindings().size)
            assertEquals(3, reopened.dao().allConversations().size)
            assertEquals(5, reopened.dao().outboxMessages().size)
            assertEquals(5, allInboundEvents(writable).size)
        } finally {
            reopened.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `chained migration 15 to 18 rolls back atomically on abort and succeeds on empty v15 database`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-15-18-empty-rollback-0596.db"
        val schema15 = loadSchema(15)
        val schema19 = loadSchema(19)
        val helper = createV15Helper(context, name, seed = false)
        try {
            val rawDb = helper.writableDatabase
            val expectedV15Cols = expectedColumnsFrom(schema15)
            val expectedV15Indices = expectedIndicesFrom(schema15)

            // Abortar apos os 4 passos encadeados nao grava colunas nem indices parciais.
            rawDb.beginTransaction()
            try {
                AppDatabase.MIGRATION_15_16.migrate(rawDb)
                AppDatabase.MIGRATION_16_17.migrate(rawDb)
                AppDatabase.MIGRATION_17_18.migrate(rawDb)
                AppDatabase.MIGRATION_18_19.migrate(rawDb)
            } finally {
                rawDb.endTransaction()
            }
            assertEquals(15, readUserVersion(rawDb))
            assertEquals(expectedV15Indices.keys, readSqliteMasterIndices(rawDb).keys)
            assertEquals(expectedV15Cols["appointments"], readTableColumns(rawDb, "appointments"))
            assertEquals(expectedV15Cols["local_audit_events"], readTableColumns(rawDb, "local_audit_events"))
            assertIntegrityAndForeignKeys(rawDb)

            // Abortar no meio da cadeia (apos 15->16 e 16->17) tambem devolve o banco intacto na v15.
            rawDb.beginTransaction()
            try {
                AppDatabase.MIGRATION_15_16.migrate(rawDb)
                AppDatabase.MIGRATION_16_17.migrate(rawDb)
            } finally {
                rawDb.endTransaction()
            }
            assertEquals(15, readUserVersion(rawDb))
            assertEquals(expectedV15Indices.keys, readSqliteMasterIndices(rawDb).keys)
            assertEquals(expectedV15Cols["appointments"], readTableColumns(rawDb, "appointments"))
            assertEquals(expectedV15Cols["local_audit_events"], readTableColumns(rawDb, "local_audit_events"))
            assertIntegrityAndForeignKeys(rawDb)
        } finally {
            helper.close()
        }

        val db = openMigratedRoomDb(context, name)
        try {
            val writable = db.openHelper.writableDatabase
            assertMatchesSchema19(writable, schema19)
            assertEquals(0, db.dao().hasAnyBusinessData())
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertTrue(db.dao().auditEvents().first().isEmpty())
            assertTrue(allInboundEvents(writable).isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `migrated v18 enforces priceFrozen semantics, unique and FK constraints, cascade deletes, and uses v18 query plans`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-15-18-constraints-0596.db"
        createV15Helper(context, name, seed = true).close()

        val db = openMigratedRoomDb(context, name)
        try {
            val writable = db.openHelper.writableDatabase

            // Preco legado > 0 segue protegido; legado 0 acompanha o servico; novo R$ 0 congelado permanece 0.
            db.dao().saveService(ServiceEntity("s-cut", "Corte", 30, 5000L, active = true))
            db.dao().saveService(ServiceEntity("s-free", "Avaliação", 30, 4000L, active = true))
            assertEquals(3500L, effectivePriceCents(requireNotNull(db.dao().appointment("a-conf-priced")), db.dao().service("s-cut")))
            assertEquals(4000L, effectivePriceCents(requireNotNull(db.dao().appointment("a-conf-zero")), db.dao().service("s-free")))

            db.dao().insertAppointment(
                AppointmentEntity("a-new-frozen", "c-norm-1", "p-1", "s-free", laterStartMs + 3_600_000L, laterEndMs + 3_600_000L, "CONFIRMED", priceCents = 0L, priceFrozen = true),
            )
            assertEquals(0L, effectivePriceCents(requireNotNull(db.dao().appointment("a-new-frozen")), db.dao().service("s-free")))
            db.dao().insertAuditEvent(AuditEventEntity("ev-new-cc", "CLIENT_CHANGED", "a-new-frozen", nowMs, clientId = "c-norm-1"))
            assertEquals("c-norm-1", db.dao().auditEvents().first().single { it.id == "ev-new-cc" }.clientId)

            // Indices unicos preservados.
            try {
                writable.execSQL(
                    "INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES ('ob-dup','chat','dup','dk-pending','PENDING',0,0)",
                )
                fail("Esperava SQLiteConstraintException para deduplicationKey duplicada")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }
            try {
                writable.execSQL(
                    "INSERT INTO reminders(id,appointmentId,dueAtEpochMs,status,requestKey,appointmentStartsAtEpochMs) VALUES ('r-dup','a-conf-priced',1000,'PENDING','rk-pend',2000)",
                )
                fail("Esperava SQLiteConstraintException para requestKey duplicada")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }

            // Chaves estrangeiras: rejeita orfao e preserva ON DELETE CASCADE.
            try {
                writable.execSQL("INSERT INTO professional_services(professionalId,serviceId) VALUES ('p-inexistente','s-cut')")
                fail("Esperava SQLiteConstraintException para FK orfa em professional_services")
            } catch (_: SQLiteConstraintException) {
                // esperado
            }
            writable.execSQL("DELETE FROM appointments WHERE id = 'a-cancel'")
            assertNull(db.dao().reminder("r-done"))
            db.dao().deleteProfessional("p-2")
            assertTrue(db.dao().professionalServicesForProfessional("p-2").isEmpty())
            assertIntegrityAndForeignKeys(writable)

            // Planejador de consultas escolhe todos os 5 indices novos da v18.
            val futurePlan = queryPlanDetails(
                writable,
                "SELECT * FROM appointments WHERE status='CONFIRMED' AND endsAtEpochMs > $nowMs ORDER BY startsAtEpochMs,id",
            )
            assertTrue("Plano sem index_appointments_status_endsAtEpochMs: $futurePlan", futurePlan.contains("index_appointments_status_endsAtEpochMs"))
            val futureProPlan = queryPlanDetails(
                writable,
                "SELECT * FROM appointments WHERE professionalId='p-1' AND status='CONFIRMED' AND endsAtEpochMs > $nowMs ORDER BY startsAtEpochMs,id",
            )
            assertTrue(
                "Plano sem index_appointments_professionalId_status_endsAtEpochMs: $futureProPlan",
                futureProPlan.contains("index_appointments_professionalId_status_endsAtEpochMs"),
            )
            val outboxPlan = queryPlanDetails(
                writable,
                "SELECT * FROM outbox WHERE conversationId='$chatAtivo' ORDER BY rowid DESC LIMIT 100",
            )
            assertTrue("Plano sem index_outbox_conversationId: $outboxPlan", Regex("""\bindex_outbox_conversationId\b""").containsMatchIn(outboxPlan))
            val clientsPlan = queryPlanDetails(
                writable,
                "SELECT * FROM clients WHERE source = 'contatos' OR (source >= 'contatos\u2063' AND source < 'contatos\u2064') ORDER BY name, id",
            )
            assertTrue("Plano sem index_clients_source: $clientsPlan", clientsPlan.contains("index_clients_source"))
            val prunePlan = queryPlanDetails(
                writable,
                "DELETE FROM inbound_events WHERE receivedAt < $nowMs " +
                    "AND NOT (eventKey >= 'devolvida:' AND eventKey < 'devolvida;') " +
                    "AND NOT (eventKey >= 'separada:' AND eventKey < 'separada;') " +
                    "AND NOT (eventKey >= 'solta:' AND eventKey < 'solta;') " +
                    "AND NOT (eventKey >= 'varios:' AND eventKey < 'varios;') " +
                    "AND NOT (eventKey >= 'marcado:' AND eventKey < 'marcado;') " +
                    "AND NOT (eventKey >= 'junto:' AND eventKey < 'junto;') " +
                    "AND NOT (eventKey >= 'outra:' AND eventKey < 'outra;') " +
                    "AND NOT (eventKey >= 'dano_recuperado:' AND eventKey < 'dano_recuperado;')",
            )
            assertTrue("Plano sem index_inbound_events_receivedAt: $prunePlan", prunePlan.contains("index_inbound_events_receivedAt"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
