package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationMetricsEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalDataTransferLimitsTest {
    private val chatId = "wa:" + "a".repeat(64)

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun seedFullBackup(db: AppDatabase) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", false))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        dao.saveWorkingHours(WorkingHoursEntity("hours", "barber", 1, 540, 1080))
        dao.saveTimeBlock(TimeBlockEntity("block", "barber", 5000, 8000, "Folga"))
        dao.insertAppointment(AppointmentEntity("booking", "client", "barber", "cut", 1000L, 2701000L, "CONFIRMED"))
        dao.saveSettings(BotSettingsEntity())
        dao.saveMessagingBinding(MessagingBindingEntity(chatId, "Contato", "client", paused = false, lastSeenAt = 1000L))
        dao.saveConversationPreferences(ConversationPreferencesEntity())
        dao.saveConversationMetrics(ConversationMetricsEntity("simulator"))
        dao.insertEvent(InboundEventEntity("solta:$chatId", 1000L))
    }

    @Test(timeout = 30_000)
    fun `rejects oversized strings across all restored tables and ownerMarks without altering existing data`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val base = transfer.exportJson()
        val beforeTables = JSONObject(base).getJSONObject("tables").toString()

        val tableCases = listOf(
            Triple("services", "id", "x".repeat(257)),
            Triple("professionals", "id", "x".repeat(257)),
            Triple("professional_services", "professionalId", "x".repeat(257)),
            Triple("professional_services", "serviceId", "x".repeat(257)),
            Triple("clients", "id", "x".repeat(257)),
            Triple("clients", "source", "c".repeat(513)),
            Triple("working_hours", "id", "x".repeat(257)),
            Triple("working_hours", "professionalId", "x".repeat(257)),
            Triple("time_blocks", "id", "x".repeat(257)),
            Triple("time_blocks", "professionalId", "x".repeat(257)),
            Triple("appointments", "id", "x".repeat(257)),
            Triple("appointments", "clientId", "x".repeat(257)),
            Triple("appointments", "professionalId", "x".repeat(257)),
            Triple("appointments", "serviceId", "x".repeat(257)),
            Triple("appointments", "status", "C".repeat(65)),
            Triple("bot_settings", "timezone", "Z".repeat(129)),
            Triple("messaging_bindings", "conversationId", "x".repeat(257)),
            Triple("messaging_bindings", "displayLabel", "d".repeat(1025)),
            Triple("messaging_bindings", "clientId", "x".repeat(257)),
            Triple("conversation_preferences", "greeting", "g".repeat(241)),
            Triple("conversation_preferences", "invalidInput", "i".repeat(241)),
            Triple("conversation_preferences", "stylePresetId", "S".repeat(65)),
            Triple("conversation_preferences", "frameStyle", "F".repeat(65)),
            Triple("conversation_preferences", "frameTitle", "t".repeat(61)),
            Triple("conversation_preferences", "paymentMode", "P".repeat(65)),
            Triple("conversation_preferences", "pixKey", "k".repeat(78)),
            Triple("conversation_metrics", "source", "m".repeat(65)),
        )
        for ((table, field, value) in tableCases) {
            val mutated = JSONObject(base)
            mutated.getJSONObject("tables").getJSONArray(table).getJSONObject(0).put(field, value)
            val err = runCatching { transfer.restoreJson(mutated.toString()) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("deveria rejeitar $table.$field com length=${value.length}", err)
            assertEquals(BackupValidationError.CORRUPTED_DATA, err!!.error)
        }

        val ownerMarkMutated = JSONObject(base)
        ownerMarkMutated.getJSONArray("ownerMarks").getJSONObject(0).put("key", "k".repeat(513))
        val ownerErr = runCatching { transfer.restoreJson(ownerMarkMutated.toString()) }.exceptionOrNull() as? BackupValidationException
        assertNotNull("deveria rejeitar ownerMarks.key com length=513", ownerErr)
        assertEquals(BackupValidationError.CORRUPTED_DATA, ownerErr!!.error)

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `accepts valid strings exactly at the configured field limits`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val root = JSONObject(transfer.exportJson())
        val tables = root.getJSONObject("tables")
        val maxSource = "contatos\u2063" + "c".repeat(512 - 9)
        tables.getJSONArray("clients").getJSONObject(0).put("source", maxSource)
        tables.getJSONArray("working_hours").getJSONObject(0).put("id", "w".repeat(256))
        tables.getJSONArray("time_blocks").getJSONObject(0).put("id", "b".repeat(256))
        tables.getJSONArray("messaging_bindings").getJSONObject(0).put("displayLabel", "d".repeat(1024))
        tables.getJSONArray("conversation_preferences").getJSONObject(0)
            .put("greeting", "g".repeat(240))
            .put("invalidInput", "i".repeat(240))
            .put("frameTitle", "t".repeat(60))
            .put("pixKey", "k".repeat(77))
        root.getJSONArray("ownerMarks").getJSONObject(0).put("key", "k".repeat(512))

        transfer.restoreJson(root.toString())

        assertEquals(512, requireNotNull(db.dao().client("client")).source?.length)
        assertEquals(120, requireNotNull(db.dao().messagingBinding(chatId)).displayLabel.length)
        val prefs = requireNotNull(db.dao().conversationPreferences())
        assertEquals(60, prefs.frameTitle.length)
        assertEquals(77, prefs.pixKey.length)
    }

    @Test(timeout = 30_000)
    fun `rejects multi-megabyte service name cleanly as CORRUPTED_DATA without OOM`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val root = JSONObject(transfer.exportJson())
        root.getJSONObject("tables").getJSONArray("services").getJSONObject(0)
            .put("name", "a".repeat(2 * 1024 * 1024))
        val bytes = root.toString().toByteArray(Charsets.UTF_8)

        val err = runCatching { transfer.validateBackupStream(ByteArrayInputStream(bytes)) }
            .exceptionOrNull() as? BackupValidationException
        assertNotNull(err)
        assertEquals(BackupValidationError.CORRUPTED_DATA, err!!.error)
    }

    @Test(timeout = 60_000)
    fun `conversation_sessions ignores 65k non-HUMAN rows and caps distinct HUMAN entries at 60k`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val baseJson = JSONObject(transfer.exportJson()).toString()
        val marker = """"conversation_sessions":[]"""
        val markerIndex = baseJson.indexOf(marker)
        assertTrue("Esperava $marker no JSON exportado", markerIndex >= 0)
        val zeros = "0".repeat(64)

        fun buildWithSessions(sessionCount: Int, step: String, duplicateLast: Boolean = false): ByteArray {
            val sb = StringBuilder(baseJson.length + sessionCount * 136)
            sb.append(baseJson, 0, markerIndex)
            sb.append(""""conversation_sessions":[""")
            for (i in 0 until sessionCount) {
                if (i > 0) sb.append(',')
                val hexIndex = if (duplicateLast && i == sessionCount - 1) 0 else i
                val hex = hexIndex.toString(16)
                sb.append("""{"conversationId":"wa:""")
                sb.append(zeros, 0, 64 - hex.length)
                sb.append(hex)
                sb.append("""","clientId":"client","step":""").append('"')
                sb.append(step)
                sb.append("""","updatedAt":1000}""")
            }
            sb.append(']')
            sb.append(baseJson, markerIndex + marker.length, baseJson.length)
            return sb.toString().toByteArray(Charsets.UTF_8)
        }

        // (a) 65.000 linhas não-HUMAN são ignoradas sem TOO_MANY_RECORDS e sem entrar no mapa.
        val nonHumanValidated = transfer.validateBackupStream(
            ByteArrayInputStream(buildWithSessions(LocalDataTransfer.MAX_RESTORE_RECORDS + 5_000, step = "SERVICE")),
        )
        assertTrue(nonHumanValidated.humanSessions.isEmpty())

        // (b) 60.000 HUMAN distintas + 1 duplicata continuam dentro do teto do mapa HUMAN.
        val atLimitWithDuplicate = transfer.validateBackupStream(
            ByteArrayInputStream(buildWithSessions(LocalDataTransfer.MAX_RESTORE_RECORDS + 1, step = "HUMAN", duplicateLast = true)),
        )
        assertTrue(atLimitWithDuplicate.humanSessions.isEmpty())

        // (c) 60.001 HUMAN distintas excedem o teto dedicado do mapa e falham com TOO_MANY_RECORDS sem OOM.
        val humanErr = runCatching {
            transfer.validateBackupStream(
                ByteArrayInputStream(buildWithSessions(LocalDataTransfer.MAX_RESTORE_RECORDS + 1, step = "HUMAN")),
            )
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull(humanErr)
        assertEquals(BackupValidationError.TOO_MANY_RECORDS, humanErr!!.error)
    }

    @Test(timeout = 30_000)
    fun `readHumanSessions ignores oversized conversationId and clientId without failing backup`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val root = JSONObject(transfer.exportJson())
        val sessions = JSONArray()
            .put(
                JSONObject()
                    .put("conversationId", "wa:" + "a".repeat(260))
                    .put("clientId", "client")
                    .put("step", "HUMAN")
                    .put("updatedAt", 1_000L),
            )
            .put(
                JSONObject()
                    .put("conversationId", chatId)
                    .put("clientId", "c".repeat(260))
                    .put("step", "HUMAN")
                    .put("updatedAt", 1_000L),
            )
        root.getJSONObject("tables").put("conversation_sessions", sessions)

        transfer.restoreJson(root.toString())
        assertNull(db.dao().conversation(chatId))
    }

    private suspend fun assertRejected(
        transfer: LocalDataTransfer,
        label: String,
        badJson: String,
        expected: BackupValidationError,
    ) {
        val fromJson = runCatching { transfer.restoreJson(badJson) }.exceptionOrNull() as? BackupValidationException
        assertNotNull("restoreJson deveria rejeitar $label", fromJson)
        assertEquals("restoreJson deveria retornar $expected para $label", expected, fromJson!!.error)

        val fromStream = runCatching {
            transfer.validateBackupStream(ByteArrayInputStream(badJson.toByteArray(Charsets.UTF_8)))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull("validateBackupStream deveria rejeitar $label", fromStream)
        assertEquals("validateBackupStream deveria retornar $expected para $label", expected, fromStream!!.error)
    }

    @Test(timeout = 30_000)
    fun `rejects NUL characters across all strict string fields and exportedAt without altering existing data`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val base = transfer.exportJson()
        val beforeTables = JSONObject(base).getJSONObject("tables").toString()
        val marker = "__NUL_MARKER__"
        val nulLiterals = listOf("\"\\u0000\"", "\"x\\u0000y\"")

        val tableFields = listOf(
            "services" to "id",
            "services" to "name",
            "professionals" to "id",
            "professionals" to "name",
            "professional_services" to "professionalId",
            "professional_services" to "serviceId",
            "clients" to "id",
            "clients" to "name",
            "clients" to "phone",
            "clients" to "source",
            "working_hours" to "id",
            "working_hours" to "professionalId",
            "time_blocks" to "id",
            "time_blocks" to "professionalId",
            "time_blocks" to "reason",
            "appointments" to "id",
            "appointments" to "clientId",
            "appointments" to "professionalId",
            "appointments" to "serviceId",
            "appointments" to "status",
            "bot_settings" to "timezone",
            "messaging_bindings" to "conversationId",
            "messaging_bindings" to "displayLabel",
            "messaging_bindings" to "clientId",
            "conversation_preferences" to "greeting",
            "conversation_preferences" to "invalidInput",
            "conversation_preferences" to "stylePresetId",
            "conversation_preferences" to "frameStyle",
            "conversation_preferences" to "frameTitle",
            "conversation_preferences" to "paymentMode",
            "conversation_preferences" to "pixKey",
            "conversation_metrics" to "source",
        )
        for ((table, field) in tableFields) {
            for (literal in nulLiterals) {
                val mutated = JSONObject(base)
                mutated.getJSONObject("tables").getJSONArray(table).getJSONObject(0).put(field, marker)
                val badJson = mutated.toString().replace("\"$marker\"", literal)
                assertTrue("marcador deveria ter sido substituído para $table.$field", marker !in badJson)
                assertRejected(transfer, "$table.$field=$literal", badJson, BackupValidationError.CORRUPTED_DATA)
            }
        }

        for (literal in nulLiterals) {
            val ownerMarkMutated = JSONObject(base)
            ownerMarkMutated.getJSONArray("ownerMarks").getJSONObject(0).put("key", marker)
            val ownerMarkJson = ownerMarkMutated.toString().replace("\"$marker\"", literal)
            assertTrue("marcador deveria ter sido substituído para ownerMarks.key", marker !in ownerMarkJson)
            assertRejected(transfer, "ownerMarks.key=$literal", ownerMarkJson, BackupValidationError.CORRUPTED_DATA)
        }

        for (literal in listOf("\"\\u0000\"", "\"x\\u0000y\"", "\"2026-01-01T00:00:00Z\\u0000\"")) {
            val exportedAtMutated = JSONObject(base).put("exportedAt", marker)
            val exportedAtJson = exportedAtMutated.toString().replace("\"$marker\"", literal)
            assertTrue("marcador deveria ter sido substituído para exportedAt", marker !in exportedAtJson)
            assertRejected(transfer, "exportedAt=$literal", exportedAtJson, BackupValidationError.CORRUPTED_DATA)
        }

        val appMutated = JSONObject(base).put("application", marker)
        val appJson = appMutated.toString().replace("\"$marker\"", "\"Salão em Dia\\u0000\"")
        assertTrue("marcador deveria ter sido substituído para application", marker !in appJson)
        assertRejected(transfer, "application=Salão em Dia\\u0000", appJson, BackupValidationError.NOT_BARBER_FLOW)

        // Cabeçalho no final: erro em tables com NUL fica diferido até validar o cabeçalho e retorna CORRUPTED_DATA.
        val exportedRoot = JSONObject(base)
        for ((table, field) in listOf("services" to "name", "conversation_preferences" to "pixKey")) {
            for (literal in nulLiterals) {
                val tablesWithNul = JSONObject(exportedRoot.getJSONObject("tables").toString())
                tablesWithNul.getJSONArray(table).getJSONObject(0).put(field, marker)
                val tablesJson = tablesWithNul.toString().replace("\"$marker\"", literal)
                assertTrue("marcador deveria ter sido substituído no cabeçalho no final ($table.$field)", marker !in tablesJson)
                val trailingHeaderJson = """{"tables":$tablesJson,"application":"Salão em Dia","databaseVersion":${exportedRoot.getLong("databaseVersion")},"exportedAt":"${exportedRoot.getString("exportedAt")}"}"""
                assertRejected(transfer, "trailingHeader $table.$field=$literal", trailingHeaderJson, BackupValidationError.CORRUPTED_DATA)
            }
        }

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `rejects NUL characters in conversation_sessions for HUMAN and non-HUMAN rows without altering existing data`() = withDatabase { db ->
        seedFullBackup(db)
        val transfer = LocalDataTransfer(db)
        val base = JSONObject(transfer.exportJson()).toString()
        val beforeTables = JSONObject(base).getJSONObject("tables").toString()
        val marker = """"conversation_sessions":[]"""
        assertTrue("Esperava $marker no JSON exportado", marker in base)

        val badSessionsCases = listOf(
            "HUMAN conversationId isolated NUL" to """"conversation_sessions":[{"conversationId":"\u0000","clientId":"client","step":"HUMAN","updatedAt":1000}]""",
            "HUMAN conversationId embedded NUL" to """"conversation_sessions":[{"conversationId":"wa:\u0000","clientId":"client","step":"HUMAN","updatedAt":1000}]""",
            "HUMAN clientId isolated NUL" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"\u0000","step":"HUMAN","updatedAt":1000}]""",
            "HUMAN clientId embedded NUL" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"c-\u0000-x","step":"HUMAN","updatedAt":1000}]""",
            "HUMAN step isolated NUL" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"client","step":"\u0000","updatedAt":1000}]""",
            "HUMAN step embedded NUL" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"client","step":"HUMAN\u0000","updatedAt":1000}]""",
            "non-HUMAN conversationId NUL" to """"conversation_sessions":[{"conversationId":"wa:\u0000","clientId":"client","step":"SERVICE","updatedAt":1000}]""",
            "non-HUMAN clientId NUL" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"\u0000","step":"SERVICE","updatedAt":1000}]""",
            "non-HUMAN step NUL" to """"conversation_sessions":[{"conversationId":"$chatId","clientId":"client","step":"SERVICE\u0000","updatedAt":1000}]""",
        )

        for ((reason, badSessions) in badSessionsCases) {
            val badJson = base.replace(marker, badSessions)
            assertTrue("marcador deveria ter sido substituído ($reason)", badJson != base)
            assertRejected(transfer, reason, badJson, BackupValidationError.CORRUPTED_DATA)
        }

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
        assertNull(db.dao().conversation(chatId))
    }
}
