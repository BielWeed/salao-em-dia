package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SchedulePersistenceTest {
    @Test fun batchConflictDoesNotPartiallySaveEarlierDays() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            db.dao().saveProfessional(ProfessionalEntity("p","Barbeiro"))
            db.dao().saveWorkingHours(WorkingHoursEntity("old","p",5,540,1080))
            try { saveScheduleDraft(db,"p",ScheduleDraft(setOf(1,5),540,1080,720,780)); fail("Expected overlap") }
            catch (_: IllegalArgumentException) { }
            assertEquals(listOf("old"),db.dao().workingHours().first().map { it.id })
        } finally { db.close() }
    }
    @Test fun editPreservesSiblingsAndSavesSplitAtomically() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            db.dao().saveProfessional(ProfessionalEntity("p","Barbeiro"))
            db.dao().saveWorkingHours(WorkingHoursEntity("old","p",1,540,1080))
            db.dao().saveWorkingHours(WorkingHoursEntity("sibling","p",2,540,1080))
            saveScheduleDraft(db,"p",ScheduleDraft(setOf(1),540,1080,720,780),"old")
            val rows=db.dao().workingHours().first()
            assertEquals(3,rows.size)
            assertTrue(rows.any { it.id=="sibling" })
            assertFalse(rows.any { it.id=="old" })
        } finally { db.close() }
    }

    @Test fun `saveBusinessTimezone reanchors all day blocks for Sao_Paulo to Rio_Branco and Noronha while preserving timed blocks`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val saoPaulo = ZoneId.of("America/Sao_Paulo")
            val rioBranco = ZoneId.of("America/Rio_Branco")
            val noronha = ZoneId.of("America/Noronha")
            val dao = db.dao()

            dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
            dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
            dao.saveClient(ClientEntity("c1", "Maria", ""))
            dao.saveService(ServiceEntity("s1", "Corte", 30, 5_000L))

            val (singleStart, singleEnd) = scheduleBlockRange(LocalDate.of(2026, 12, 25), saoPaulo, allDay = true, start = 0, end = 0)
            val multiStart = LocalDate.of(2026, 12, 28).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
            val multiEnd = LocalDate.of(2026, 12, 31).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
            val (timedStart, timedEnd) = scheduleBlockRange(LocalDate.of(2026, 12, 25), saoPaulo, allDay = false, start = 14 * 60, end = 16 * 60)
            val apptStart = Instant.parse("2026-12-26T13:00:00Z").toEpochMilli()

            dao.saveTimeBlock(TimeBlockEntity("single", "p1", singleStart, singleEnd, "Folga — dia inteiro"))
            dao.saveTimeBlock(TimeBlockEntity("multi", "p1", multiStart, multiEnd, "Férias"))
            dao.saveTimeBlock(TimeBlockEntity("timed", "p1", timedStart, timedEnd, "Bloqueio manual"))
            dao.insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", apptStart, apptStart + 1_800_000L, "CONFIRMED"))

            // 1) America/Sao_Paulo -> America/Rio_Branco (UTC-3 -> UTC-5)
            assertEquals(2, saveBusinessTimezone(db, rioBranco))
            assertEquals(BotSettingsEntity(paused = false, timezone = rioBranco.id), dao.settingsValue())
            val blocksInAcre = dao.allTimeBlocks().associateBy { it.id }
            assertEquals(Instant.parse("2026-12-25T05:00:00Z").toEpochMilli(), blocksInAcre["single"]?.startsAtEpochMs)
            assertEquals(Instant.parse("2026-12-26T05:00:00Z").toEpochMilli(), blocksInAcre["single"]?.endsAtEpochMs)
            assertEquals(Instant.parse("2026-12-28T05:00:00Z").toEpochMilli(), blocksInAcre["multi"]?.startsAtEpochMs)
            assertEquals(Instant.parse("2026-12-31T05:00:00Z").toEpochMilli(), blocksInAcre["multi"]?.endsAtEpochMs)
            assertEquals(timedStart, blocksInAcre["timed"]?.startsAtEpochMs)
            assertEquals(timedEnd, blocksInAcre["timed"]?.endsAtEpochMs)
            assertEquals(apptStart, dao.appointment("a1")?.startsAtEpochMs)

            // Salvar o mesmo fuso não ajusta nada.
            assertEquals(0, saveBusinessTimezone(db, rioBranco))

            // 2) Volta para Sao_Paulo e troca para America/Noronha (UTC-3 -> UTC-2)
            assertEquals(2, saveBusinessTimezone(db, saoPaulo))
            assertEquals(2, saveBusinessTimezone(db, noronha))
            assertEquals(BotSettingsEntity(paused = false, timezone = noronha.id), dao.settingsValue())
            val blocksInNoronha = dao.allTimeBlocks().associateBy { it.id }
            assertEquals(Instant.parse("2026-12-25T02:00:00Z").toEpochMilli(), blocksInNoronha["single"]?.startsAtEpochMs)
            assertEquals(Instant.parse("2026-12-26T02:00:00Z").toEpochMilli(), blocksInNoronha["single"]?.endsAtEpochMs)
            assertEquals(Instant.parse("2026-12-28T02:00:00Z").toEpochMilli(), blocksInNoronha["multi"]?.startsAtEpochMs)
            assertEquals(Instant.parse("2026-12-31T02:00:00Z").toEpochMilli(), blocksInNoronha["multi"]?.endsAtEpochMs)
            assertEquals(timedStart, blocksInNoronha["timed"]?.startsAtEpochMs)
            assertEquals(timedEnd, blocksInNoronha["timed"]?.endsAtEpochMs)
            assertEquals(apptStart, dao.appointment("a1")?.startsAtEpochMs)
        } finally { db.close() }
    }

    @Test fun `saveBusinessTimezone rolls back timezone when time block update fails`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val saoPaulo = ZoneId.of("America/Sao_Paulo")
            val rioBranco = ZoneId.of("America/Rio_Branco")
            val dao = db.dao()
            dao.saveSettings(BotSettingsEntity(paused = true, timezone = saoPaulo.id))
            dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
            val (start, end) = scheduleBlockRange(LocalDate.of(2026, 12, 25), saoPaulo, allDay = true, start = 0, end = 0)
            dao.saveTimeBlock(TimeBlockEntity("single", "p1", start, end, "Folga — dia inteiro"))

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_block_update BEFORE UPDATE ON time_blocks BEGIN SELECT RAISE(ABORT, 'block update failure'); END",
            )
            try {
                saveBusinessTimezone(db, rioBranco)
                fail("Expected rollback when time_blocks update fails")
            } catch (_: android.database.sqlite.SQLiteException) {
                // esperado
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_block_update")
            }

            assertEquals(saoPaulo.id, dao.settingsValue()?.timezone)
            val preserved = dao.allTimeBlocks().single()
            assertEquals(start, preserved.startsAtEpochMs)
            assertEquals(end, preserved.endsAtEpochMs)
        } finally { db.close() }
    }
}
