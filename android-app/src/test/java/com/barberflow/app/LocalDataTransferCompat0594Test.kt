package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.filterClients
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.conversas.safeClientName
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.mergeEditedClient
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalDataTransferCompat0594Test {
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

    private suspend fun seedSampleData(
        db: AppDatabase,
        clientName: String = "Pessoa fictícia",
        clientPhone: String = "+5511999999999",
    ) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", false))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveClient(ClientEntity("client", clientName, clientPhone))
        dao.saveWorkingHours(WorkingHoursEntity("hours", "barber", 1, 540, 1080))
        dao.saveTimeBlock(TimeBlockEntity("block", "barber", 5000, 8000, "Folga"))
        dao.insertAppointment(
            AppointmentEntity(
                id = "booking",
                clientId = "client",
                professionalId = "barber",
                serviceId = "cut",
                startsAtEpochMs = 1000L,
                endsAtEpochMs = 2701000L,
                status = "CONFIRMED",
                priceCents = 2500L,
                priceFrozen = true,
            ),
        )
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
    }

    private fun buildJsonWithHeaderAtEnd(
        base: JSONObject,
        databaseVersion: Int,
    ): String {
        val tables = base.getJSONObject("tables").toString()
        val exportedAt = base.getString("exportedAt")
        val application = base.getString("application")
        return """{"tables":$tables,"application":"$application","databaseVersion":$databaseVersion,"exportedAt":"$exportedAt"}"""
    }

    @Test(timeout = 30_000)
    fun `restore accepts schema versions 15 to 19 and rejects version 20 preserving data`() = withDatabase { db ->
        seedSampleData(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()

        // v15 (sem priceFrozen), v16, v17, v18 e v19 são aceitas em validateBackupStream e restoreJson.
        for (version in listOf(15, 16, 17, 18, 19)) {
            val doc = JSONObject(exported).put("databaseVersion", version)
            if (version == 15) {
                doc.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).remove("priceFrozen")
            }
            val json = doc.toString()
            transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            transfer.restoreJson(json)
            val appointment = requireNotNull(db.dao().appointment("booking"))
            assertEquals("v$version deve preservar priceCents", 2500L, appointment.priceCents)
            assertEquals("v$version deve resolver priceFrozen", version >= 16, appointment.priceFrozen)
            assertTrue("v$version deve manter robô pausado", requireNotNull(db.dao().settingsValue()).paused)
        }

        // Cabeçalho com databaseVersion = 19 no final do arquivo também é aceito.
        val v19HeaderAtEnd = buildJsonWithHeaderAtEnd(JSONObject(exported), 19)
        transfer.restoreJson(v19HeaderAtEnd)
        assertNotNull(db.dao().appointment("booking"))
        val tablesAfterV19 = JSONObject(transfer.exportJson()).getJSONObject("tables").toString()

        // Versão 20 (tanto no início quanto após tables) continua recusada como NEWER_APP_VERSION.
        val v20 = JSONObject(exported).put("databaseVersion", 20).toString()
        val v20HeaderAtEnd = buildJsonWithHeaderAtEnd(JSONObject(exported), 20)
        for (candidate in listOf(v20, v20HeaderAtEnd)) {
            val err = runCatching { transfer.restoreJson(candidate) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("deveria recusar v20", err)
            assertEquals(BackupValidationError.NEWER_APP_VERSION, err!!.error)
            val streamErr = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(candidate.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("stream deveria recusar v20", streamErr)
            assertEquals(BackupValidationError.NEWER_APP_VERSION, streamErr!!.error)
        }

        assertEquals(tablesAfterV19, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `restore preserves legacy 0571 client name 300 and phone 90 across versions 15 17 and 18`() = withDatabase { db ->
        val legacyName = "Ana " + "a".repeat(296)
        val legacyPhone = "5511999999999 ou recado " + "1".repeat(66)
        assertEquals(300, legacyName.length)
        assertEquals(90, legacyPhone.length)

        seedSampleData(db, clientName = legacyName, clientPhone = legacyPhone)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()

        for (version in listOf(15, 17, 18)) {
            val doc = JSONObject(exported).put("databaseVersion", version)
            if (version == 15) {
                doc.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).remove("priceFrozen")
            }
            val json = doc.toString()
            transfer.validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            // Sobrescreve o cliente local antes de restaurar para provar que os dados vieram da cópia.
            db.dao().saveClient(ClientEntity("client", "Temporário", ""))
            transfer.restoreJson(json)
            val restored = requireNotNull(db.dao().client("client"))
            assertEquals("v$version deve preservar name=300", legacyName, restored.name)
            assertEquals("v$version deve preservar phone=90", legacyPhone, restored.phone)
            assertEquals("client", requireNotNull(db.dao().appointment("booking")).clientId)
            assertEquals(legacyName, safeClientName(restored))
            assertEquals(1, filterClients(listOf(restored), "recado").size)
            assertEquals(legacyPhone, formatPhone(restored.phone))
        }

        // Reexportação após restaurar continua preservando nome e telefone completos.
        val reexportedClient = JSONObject(transfer.exportJson())
            .getJSONObject("tables")
            .getJSONArray("clients")
            .getJSONObject(0)
        assertEquals(legacyName, reexportedClient.getString("name"))
        assertEquals(legacyPhone, reexportedClient.getString("phone"))
    }

    @Test(timeout = 30_000)
    fun `restore accepts client name and phone at exact caps including emoji surrogate pairs`() = withDatabase { db ->
        val emoji = "\uD83D\uDE00" // 2 code units UTF-16
        val nameAtCap = "a".repeat(2046) + emoji
        val phoneAtCap = "9".repeat(254) + emoji
        assertEquals(2048, nameAtCap.length)
        assertEquals(256, phoneAtCap.length)

        seedSampleData(db)
        val transfer = LocalDataTransfer(db)
        val doc = JSONObject(transfer.exportJson()).put("databaseVersion", 18)
        doc.getJSONObject("tables").getJSONArray("clients").getJSONObject(0)
            .put("name", nameAtCap)
            .put("phone", phoneAtCap)

        transfer.restoreJson(doc.toString())
        val restored = requireNotNull(db.dao().client("client"))
        assertEquals(nameAtCap, restored.name)
        assertEquals(phoneAtCap, restored.phone)
    }

    @Test(timeout = 30_000)
    fun `restore rejects oversized blank and unpaired-surrogate legacy client fields preserving data`() = withDatabase { db ->
        seedSampleData(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val beforeTables = JSONObject(exported).getJSONObject("tables").toString()

        for (version in listOf(15, 18)) {
            for ((field, badValue) in listOf(
                "name" to "a".repeat(2049),
                "phone" to "9".repeat(257),
                "name" to "   ",
            )) {
                val doc = JSONObject(exported).put("databaseVersion", version)
                if (version == 15) {
                    doc.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).remove("priceFrozen")
                }
                doc.getJSONObject("tables").getJSONArray("clients").getJSONObject(0).put(field, badValue)
                val err = runCatching { transfer.restoreJson(doc.toString()) }.exceptionOrNull() as? BackupValidationException
                assertNotNull("v$version deveria rejeitar clients.$field (len=${badValue.length})", err)
                assertEquals(BackupValidationError.CORRUPTED_DATA, err!!.error)
            }

            // Surrogate solto via escape JSON explícito (sem depender do escape de org.json) também é recusado.
            val surrogateDoc = JSONObject(exported).put("databaseVersion", version)
            if (version == 15) {
                surrogateDoc.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0).remove("priceFrozen")
            }
            surrogateDoc.getJSONObject("tables").getJSONArray("clients").getJSONObject(0)
                .put("name", "__SURROGATE_MARKER__")
            val surrogateJson = surrogateDoc.toString()
                .replace("\"__SURROGATE_MARKER__\"", "\"${"a".repeat(300)}\\uD800\"")
            assertTrue("marcador deve ter sido substituído", "__SURROGATE_MARKER__" !in surrogateJson)
            val surrogateErr = runCatching { transfer.restoreJson(surrogateJson) }.exceptionOrNull() as? BackupValidationException
            assertNotNull("v$version deveria rejeitar surrogate solto em clients.name", surrogateErr)
            assertEquals(BackupValidationError.CORRUPTED_DATA, surrogateErr!!.error)
            val surrogateStreamErr = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(surrogateJson.toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("v$version stream deveria rejeitar surrogate solto em clients.name", surrogateStreamErr)
            assertEquals(BackupValidationError.CORRUPTED_DATA, surrogateStreamErr!!.error)
        }

        // Payloads multi-megabyte em clients.name e clients.phone falham em streaming como CORRUPTED_DATA sem OOM.
        for (field in listOf("name", "phone")) {
            val huge = JSONObject(exported).put("databaseVersion", 18)
            huge.getJSONObject("tables").getJSONArray("clients").getJSONObject(0)
                .put(field, "a".repeat(2 * 1024 * 1024))
            val streamErr = runCatching {
                transfer.validateBackupStream(ByteArrayInputStream(huge.toString().toByteArray(Charsets.UTF_8)))
            }.exceptionOrNull() as? BackupValidationException
            assertNotNull("deveria rejeitar $field multi-MB", streamErr)
            assertEquals(BackupValidationError.CORRUPTED_DATA, streamErr!!.error)
        }

        assertEquals(beforeTables, JSONObject(transfer.exportJson()).getJSONObject("tables").toString())
    }

    @Test(timeout = 30_000)
    fun `mergeEditedClient preserves unchanged legacy name above 240 and phone above 64`() {
        val legacyName = "Ana " + "a".repeat(296)
        val legacyPhone = "5511999999999 ou recado " + "1".repeat(66)
        val existing = ClientEntity("client", legacyName, legacyPhone, source = null, nameConfirmed = true)

        val phoneEdited = mergeEditedClient(
            existing = existing,
            initialName = legacyName,
            submittedName = legacyName,
            submittedPhone = "+55 11 98888-7777",
            targetId = existing.id,
        )
        assertEquals(legacyName, phoneEdited.name)
        assertEquals("+55 11 98888-7777", phoneEdited.phone)

        val nameEdited = mergeEditedClient(
            existing = existing,
            initialName = legacyName,
            submittedName = "Ana Silva",
            submittedPhone = legacyPhone,
            targetId = existing.id,
        )
        assertEquals("Ana Silva", nameEdited.name)
        assertEquals(legacyPhone, nameEdited.phone)

        val unchanged = mergeEditedClient(
            existing = existing,
            initialName = legacyName,
            submittedName = legacyName,
            submittedPhone = legacyPhone,
            targetId = existing.id,
        )
        assertEquals(legacyName, unchanged.name)
        assertEquals(legacyPhone, unchanged.phone)
    }
}
