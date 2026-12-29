package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TimeBlockAppointmentEpoch05116Test {
    private val invalidIntervals = listOf(
        -1L to 1000L,
        -2000L to -1000L,
        Long.MIN_VALUE to Long.MAX_VALUE,
        0L to 0L,
    )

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

    private suspend fun seedBackup(db: AppDatabase) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        dao.saveProfessional(ProfessionalEntity("barber", "Barbeiro", false))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        dao.saveWorkingHours(WorkingHoursEntity("hours", "barber", 1, 540, 1080))
        dao.saveTimeBlock(TimeBlockEntity("block", "barber", 5000L, 8000L, "Folga"))
        dao.insertAppointment(
            AppointmentEntity(
                id = "booking",
                clientId = "client",
                professionalId = "barber",
                serviceId = "cut",
                startsAtEpochMs = 1000L,
                endsAtEpochMs = 2701000L,
                status = "CONFIRMED",
                priceCents = 1990L,
                priceFrozen = true,
            ),
        )
        dao.saveSettings(BotSettingsEntity())
    }

    private fun buildJsonWithHeaderAtEnd(base: JSONObject): String {
        val tables = base.getJSONObject("tables").toString()
        val application = base.getString("application")
        val databaseVersion = base.getLong("databaseVersion")
        val exportedAt = base.getString("exportedAt")
        return """{"tables":$tables,"application":"$application","databaseVersion":$databaseVersion,"exportedAt":"$exportedAt"}"""
    }

    private suspend fun assertCorruptedWithoutMutation(
        transfer: LocalDataTransfer,
        beforeTables: String,
        candidateJson: String,
        description: String,
    ) {
        val restoreFailure = runCatching { transfer.restoreJson(candidateJson) }
            .exceptionOrNull() as? BackupValidationException
        assertNotNull("restoreJson deveria rejeitar ($description)", restoreFailure)
        assertEquals(
            "restoreJson deveria devolver CORRUPTED_DATA ($description)",
            BackupValidationError.CORRUPTED_DATA,
            restoreFailure!!.error,
        )

        val streamFailure = runCatching {
            transfer.validateBackupStream(ByteArrayInputStream(candidateJson.toByteArray(Charsets.UTF_8)))
        }.exceptionOrNull() as? BackupValidationException
        assertNotNull("validateBackupStream deveria rejeitar ($description)", streamFailure)
        assertEquals(
            "validateBackupStream deveria devolver CORRUPTED_DATA ($description)",
            BackupValidationError.CORRUPTED_DATA,
            streamFailure!!.error,
        )

        assertEquals(
            "banco existente não deveria mudar após rejeição ($description)",
            beforeTables,
            JSONObject(transfer.exportJson()).getJSONObject("tables").toString(),
        )
    }

    @Test(timeout = 30_000)
    fun `rejects time_blocks with negative or zero-length intervals in restoreJson and validateBackupStream`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val beforeTables = JSONObject(exported).getJSONObject("tables").toString()

        for ((start, end) in invalidIntervals) {
            val doc = JSONObject(exported)
            doc.getJSONObject("tables").getJSONArray("time_blocks").getJSONObject(0)
                .put("startsAtEpochMs", start)
                .put("endsAtEpochMs", end)

            assertCorruptedWithoutMutation(
                transfer = transfer,
                beforeTables = beforeTables,
                candidateJson = doc.toString(),
                description = "time_blocks ($start, $end) header-first",
            )
            assertCorruptedWithoutMutation(
                transfer = transfer,
                beforeTables = beforeTables,
                candidateJson = buildJsonWithHeaderAtEnd(doc),
                description = "time_blocks ($start, $end) header-after-tables",
            )
        }
    }

    @Test(timeout = 30_000)
    fun `rejects confirmed and cancelled appointments with negative or zero-length intervals in restoreJson and validateBackupStream`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val exported = transfer.exportJson()
        val beforeTables = JSONObject(exported).getJSONObject("tables").toString()

        for (status in listOf("CONFIRMED", "CANCELLED")) {
            for ((start, end) in invalidIntervals) {
                val doc = JSONObject(exported)
                doc.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0)
                    .put("status", status)
                    .put("startsAtEpochMs", start)
                    .put("endsAtEpochMs", end)

                assertCorruptedWithoutMutation(
                    transfer = transfer,
                    beforeTables = beforeTables,
                    candidateJson = doc.toString(),
                    description = "appointments $status ($start, $end) header-first",
                )
                assertCorruptedWithoutMutation(
                    transfer = transfer,
                    beforeTables = beforeTables,
                    candidateJson = buildJsonWithHeaderAtEnd(doc),
                    description = "appointments $status ($start, $end) header-after-tables",
                )
            }
        }
    }

    @Test(timeout = 30_000)
    fun `accepts time_blocks at lower boundary epoch 0 to 1 in restoreJson and validateBackupStream`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val doc = JSONObject(transfer.exportJson())
        doc.getJSONObject("tables").getJSONArray("time_blocks").getJSONObject(0)
            .put("startsAtEpochMs", 0L)
            .put("endsAtEpochMs", 1L)

        for (candidate in listOf(doc.toString(), buildJsonWithHeaderAtEnd(doc))) {
            val validated = transfer.validateBackupStream(ByteArrayInputStream(candidate.toByteArray(Charsets.UTF_8)))
            val validatedBlock = validated.blocks.single()
            assertEquals(0L, validatedBlock.startsAtEpochMs)
            assertEquals(1L, validatedBlock.endsAtEpochMs)

            transfer.restoreJson(candidate)
            val restoredBlock = db.dao().allTimeBlocks().single()
            assertEquals(0L, restoredBlock.startsAtEpochMs)
            assertEquals(1L, restoredBlock.endsAtEpochMs)
        }
    }

    @Test(timeout = 30_000)
    fun `accepts confirmed and cancelled appointments at lower boundary epoch 0 to 1 in restoreJson and validateBackupStream`() = withDatabase { db ->
        seedBackup(db)
        val transfer = LocalDataTransfer(db)
        val baseExported = transfer.exportJson()

        for (status in listOf("CONFIRMED", "CANCELLED")) {
            val doc = JSONObject(baseExported)
            doc.getJSONObject("tables").getJSONArray("appointments").getJSONObject(0)
                .put("status", status)
                .put("startsAtEpochMs", 0L)
                .put("endsAtEpochMs", 1L)

            for (candidate in listOf(doc.toString(), buildJsonWithHeaderAtEnd(doc))) {
                val validated = transfer.validateBackupStream(ByteArrayInputStream(candidate.toByteArray(Charsets.UTF_8)))
                val validatedAppt = validated.appointments.single()
                assertEquals(status, validatedAppt.status)
                assertEquals(0L, validatedAppt.startsAtEpochMs)
                assertEquals(1L, validatedAppt.endsAtEpochMs)

                transfer.restoreJson(candidate)
                val restoredAppt = requireNotNull(db.dao().appointment("booking"))
                assertEquals(status, restoredAppt.status)
                assertEquals(0L, restoredAppt.startsAtEpochMs)
                assertEquals(1L, restoredAppt.endsAtEpochMs)
            }
        }
    }
}
