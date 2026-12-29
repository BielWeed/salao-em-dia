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
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.TimeZone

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

    @Test fun `saveTimeBlockCheckingConflicts counts only future confirmed overlapping appointments and saves only on zero or force`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val zone = ZoneId.of("America/Sao_Paulo")
            val monday = LocalDate.of(2031, 2, 3)
            fun at(hour: Int, minute: Int): Long =
                LocalDateTime.of(monday, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

            val now = at(8, 0)
            val dao = db.dao()
            dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
            dao.saveProfessional(ProfessionalEntity("p2", "Bruno"))
            dao.saveClient(ClientEntity("c1", "Maria", ""))
            dao.saveService(ServiceEntity("s1", "Corte", 30, 5_000L))

            val a1 = AppointmentEntity("a1", "c1", "p1", "s1", at(10, 0), at(10, 30), "CONFIRMED")
            val a2 = AppointmentEntity("a2", "c1", "p1", "s1", at(11, 45), at(12, 15), "CONFIRMED")
            val appointments = listOf(
                a1,
                a2,
                AppointmentEntity("a-adj-before", "c1", "p1", "s1", at(9, 30), at(10, 0), "CONFIRMED"),
                AppointmentEntity("a-adj-after", "c1", "p1", "s1", at(12, 0), at(12, 30), "CONFIRMED"),
                AppointmentEntity("a-exact-now", "c1", "p1", "s1", now, at(8, 30), "CONFIRMED"),
                AppointmentEntity("a-past", "c1", "p1", "s1", at(7, 0), at(7, 30), "CONFIRMED"),
                AppointmentEntity("a-cancelled", "c1", "p1", "s1", at(10, 30), at(11, 0), "CANCELLED"),
                AppointmentEntity("a-other-pro", "c1", "p2", "s1", at(10, 0), at(10, 30), "CONFIRMED"),
            )
            appointments.forEach { dao.insertAppointment(it) }

            val (blockStart, blockEnd) = scheduleBlockRange(monday, zone, allDay = false, start = 10 * 60, end = 12 * 60)
            assertEquals(2, countFutureAppointmentsOverlappingBlock("p1", blockStart, blockEnd, appointments, now))

            // Sem force: pede confirmação com contagem 2 e não salva o bloqueio.
            val check = saveTimeBlockCheckingConflicts(db, "p1", blockStart, blockEnd, "Bloqueio manual", now, force = false)
            assertEquals(ScheduleSaveResult.NeedsConfirmation(2), check)
            assertTrue(dao.allTimeBlocks().isEmpty())

            // Com force: salva o bloqueio e preserva os agendamentos intactos.
            val forced = saveTimeBlockCheckingConflicts(db, "p1", blockStart, blockEnd, "Bloqueio manual", now, force = true)
            assertEquals(ScheduleSaveResult.Saved, forced)
            assertEquals(1, dao.allTimeBlocks().size)
            assertEquals(a1, dao.appointment("a1"))
            assertEquals(a2, dao.appointment("a2"))

            // Validação de bloqueio duplicado continua falhando antes de pedir confirmação.
            try {
                saveTimeBlockCheckingConflicts(db, "p1", blockStart, blockEnd, "Bloqueio manual", now, force = false)
                fail("Expected duplicate block validation failure")
            } catch (dupFailure: ScheduleInputException) {
                assertEquals("Já existe um bloqueio nesse período.", dupFailure.message)
            }

            // Período livre (15:00-17:00): salva direto sem confirmação.
            val (freeStart, freeEnd) = scheduleBlockRange(monday, zone, allDay = false, start = 15 * 60, end = 17 * 60)
            assertEquals(
                ScheduleSaveResult.Saved,
                saveTimeBlockCheckingConflicts(db, "p1", freeStart, freeEnd, "Bloqueio manual", now, force = false),
            )
            assertEquals(2, dao.allTimeBlocks().size)

            assertEquals("Salvar bloqueio?", scheduleConflictTitle(ScheduleConflictKind.BLOCK))
            assertEquals(
                "1 cliente já marcado nesse período. Os agendamentos continuam marcados; avise os clientes ou remarque.",
                scheduleConflictMessage(ScheduleConflictKind.BLOCK, 1),
            )
            assertEquals(
                "2 clientes já marcados fora da nova jornada. Os agendamentos continuam marcados; avise os clientes ou remarque.",
                scheduleConflictMessage(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS, 2),
            )
        } finally { db.close() }
    }

    @Test fun `saveScheduleDraftCheckingConflicts and deleteWorkingHoursCheckingConflicts detect future confirmed appointments outside shortened or removed hours`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val zone = ZoneId.of("America/Rio_Branco")
            val monday = LocalDate.of(2031, 2, 3)
            fun at(date: LocalDate, hour: Int, minute: Int): Long =
                LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

            val now = at(monday, 8, 0)
            val dao = db.dao()
            dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
            dao.saveProfessional(ProfessionalEntity("p2", "Bruno"))
            dao.saveClient(ClientEntity("c1", "Maria", ""))
            dao.saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            dao.saveWorkingHours(WorkingHoursEntity("w-mon", "p1", 1, 9 * 60, 18 * 60))
            dao.saveWorkingHours(WorkingHoursEntity("w-tue", "p1", 2, 9 * 60, 18 * 60))

            val aMorning = AppointmentEntity("a-morning", "c1", "p1", "s1", at(monday, 10, 0), at(monday, 10, 30), "CONFIRMED")
            val aLunch = AppointmentEntity("a-lunch", "c1", "p1", "s1", at(monday, 12, 15), at(monday, 12, 45), "CONFIRMED")
            val aEdgeLate = AppointmentEntity("a-edge-late", "c1", "p1", "s1", at(monday, 15, 45), at(monday, 16, 15), "CONFIRMED")
            val aNextMonLate = AppointmentEntity("a-next-mon", "c1", "p1", "s1", at(monday.plusWeeks(1), 17, 0), at(monday.plusWeeks(1), 17, 30), "CONFIRMED")
            listOf(
                aMorning,
                aLunch,
                aEdgeLate,
                aNextMonLate,
                AppointmentEntity("a-past", "c1", "p1", "s1", at(monday.minusWeeks(1), 17, 0), at(monday.minusWeeks(1), 17, 30), "CONFIRMED"),
                AppointmentEntity("a-cancelled", "c1", "p1", "s1", at(monday, 17, 0), at(monday, 17, 30), "CANCELLED"),
                AppointmentEntity("a-orphan-wed", "c1", "p1", "s1", at(monday.plusDays(2), 10, 0), at(monday.plusDays(2), 10, 30), "CONFIRMED"),
                AppointmentEntity("a-other-pro", "c1", "p2", "s1", at(monday, 17, 0), at(monday, 17, 30), "CONFIRMED"),
            ).forEach { dao.insertAppointment(it) }

            // 1) Adicionar nova jornada na quinta salva direto mesmo havendo agendamento órfão na quarta.
            assertEquals(
                ScheduleSaveResult.Saved,
                saveScheduleDraftCheckingConflicts(db, "p1", ScheduleDraft(setOf(4), 9 * 60, 18 * 60), replacing = null, zone = zone, nowEpochMs = now),
            )

            // 2) Expandir segunda (09:00-18:00 -> 08:00-19:00) salva direto.
            assertEquals(
                ScheduleSaveResult.Saved,
                saveScheduleDraftCheckingConflicts(db, "p1", ScheduleDraft(setOf(1), 8 * 60, 19 * 60), replacing = "w-mon", zone = zone, nowEpochMs = now),
            )
            val monId = dao.allWorkingHours().single { it.professionalId == "p1" && it.dayOfWeek == 1 }.id

            // 3) Encurtar fim para 16:00 deixa a-edge-late (15:45-16:15) e a-next-mon (17:00-17:30) fora -> pede confirmação com 2.
            val shortenEnd = saveScheduleDraftCheckingConflicts(
                db, "p1", ScheduleDraft(setOf(1), 9 * 60, 16 * 60), replacing = monId, zone = zone, nowEpochMs = now, force = false,
            )
            assertEquals(ScheduleSaveResult.NeedsConfirmation(2), shortenEnd)
            val unchanged = dao.allWorkingHours().single { it.id == monId }
            assertEquals(8 * 60 to 19 * 60, unchanged.startMinute to unchanged.endMinute)

            // 4) Inserir intervalo 12:00-13:00 deixa apenas a-lunch fora -> pede confirmação com 1.
            val withLunch = saveScheduleDraftCheckingConflicts(
                db, "p1", ScheduleDraft(setOf(1), 9 * 60, 18 * 60, 12 * 60, 13 * 60), replacing = monId, zone = zone, nowEpochMs = now, force = false,
            )
            assertEquals(ScheduleSaveResult.NeedsConfirmation(1), withLunch)

            // 5) Trocar dia de segunda para sexta deixa os 4 futuros de segunda fora -> pede confirmação com 4.
            val moveDay = saveScheduleDraftCheckingConflicts(
                db, "p1", ScheduleDraft(setOf(5), 9 * 60, 18 * 60), replacing = monId, zone = zone, nowEpochMs = now, force = false,
            )
            assertEquals(ScheduleSaveResult.NeedsConfirmation(4), moveDay)

            // 6) Confirmar encurtamento (force = true) grava 09:00-16:00 e mantém os agendamentos intactos.
            assertEquals(
                ScheduleSaveResult.Saved,
                saveScheduleDraftCheckingConflicts(
                    db, "p1", ScheduleDraft(setOf(1), 9 * 60, 16 * 60), replacing = monId, zone = zone, nowEpochMs = now, force = true,
                ),
            )
            val shortenedMon = dao.allWorkingHours().single { it.professionalId == "p1" && it.dayOfWeek == 1 }
            assertEquals(9 * 60 to 16 * 60, shortenedMon.startMinute to shortenedMon.endMinute)
            assertEquals(aEdgeLate, dao.appointment("a-edge-late"))
            assertEquals(aNextMonLate, dao.appointment("a-next-mon"))

            // 7) Remover o expediente de segunda (09:00-16:00) afeta a-morning e a-lunch (2) -> bloqueia sem force e remove com force.
            assertEquals(2, countAffectedAppointmentsForWorkingHoursRemoval(db, "p1", shortenedMon.id, zone, now))
            assertEquals(
                ScheduleSaveResult.NeedsConfirmation(2),
                deleteWorkingHoursCheckingConflicts(db, "p1", shortenedMon.id, zone, now, force = false),
            )
            assertTrue(dao.allWorkingHours().any { it.id == shortenedMon.id })

            assertEquals(
                ScheduleSaveResult.Saved,
                deleteWorkingHoursCheckingConflicts(db, "p1", shortenedMon.id, zone, now, force = true),
            )
            assertFalse(dao.allWorkingHours().any { it.id == shortenedMon.id })
            assertEquals(aMorning, dao.appointment("a-morning"))
            assertEquals(aLunch, dao.appointment("a-lunch"))

            // 8) Remover terça (sem agendamentos) remove direto sem pedir confirmação.
            assertEquals(0, countAffectedAppointmentsForWorkingHoursRemoval(db, "p1", "w-tue", zone, now))
            assertEquals(
                ScheduleSaveResult.Saved,
                deleteWorkingHoursCheckingConflicts(db, "p1", "w-tue", zone, now, force = false),
            )
            assertFalse(dao.allWorkingHours().any { it.id == "w-tue" })
        } finally { db.close() }
    }

    @Test fun `deleteWorkingHoursCheckingConflicts refuses removing another professional working hours and no-ops when missing`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val zone = ZoneId.of("America/Sao_Paulo")
            val monday = LocalDate.of(2031, 2, 3)
            fun at(date: LocalDate, hour: Int, minute: Int): Long =
                LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

            val now = at(monday, 8, 0)
            val dao = db.dao()
            dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
            dao.saveProfessional(ProfessionalEntity("p2", "Bruno"))
            dao.saveClient(ClientEntity("c1", "Maria", ""))
            dao.saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
            val p2Hours = WorkingHoursEntity("w-p2", "p2", 1, 9 * 60, 18 * 60)
            val p2Appointment = AppointmentEntity("a-p2", "c1", "p2", "s1", at(monday, 10, 0), at(monday, 10, 30), "CONFIRMED")
            dao.saveWorkingHours(p2Hours)
            dao.insertAppointment(p2Appointment)

            for (force in listOf(false, true)) {
                try {
                    deleteWorkingHoursCheckingConflicts(db, "p1", "w-p2", zone, now, force = force)
                    fail("Esperava ScheduleInputException ao remover jornada de outro profissional (force=$force)")
                } catch (expected: ScheduleInputException) {
                    assertEquals("Este horário mudou. Feche a edição e selecione-o novamente.", expected.message)
                }
                assertEquals(listOf(p2Hours), dao.allWorkingHours())
                assertEquals(p2Appointment, dao.appointment("a-p2"))
            }

            // Linha inexistente retorna Saved em no-op sem afetar jornadas de outros profissionais.
            assertEquals(
                ScheduleSaveResult.Saved,
                deleteWorkingHoursCheckingConflicts(db, "p1", "w-missing", zone, now, force = false),
            )
            assertEquals(
                ScheduleSaveResult.Saved,
                deleteWorkingHoursCheckingConflicts(db, "p1", "w-missing", zone, now, force = true),
            )
            assertEquals(listOf(p2Hours), dao.allWorkingHours())
        } finally { db.close() }
    }

    @Test fun `initializeStoreTimezoneIfEmpty saves device timezone only on empty fresh database and respects offset matching`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        try {
            // 1) Banco novo vazio em Manaus grava America/Manaus com paused = true.
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            val dbManaus = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                assertEquals("America/Manaus", initializeStoreTimezoneIfEmpty(dbManaus))
                assertEquals(BotSettingsEntity(paused = true, timezone = "America/Manaus"), dbManaus.dao().settingsValue())

                // Segunda chamada com bot_settings já gravado não sobrescreve mesmo se o celular mudar de fuso.
                TimeZone.setDefault(TimeZone.getTimeZone("America/Rio_Branco"))
                assertNull(initializeStoreTimezoneIfEmpty(dbManaus))
                assertEquals(BotSettingsEntity(paused = true, timezone = "America/Manaus"), dbManaus.dao().settingsValue())
            } finally { dbManaus.close() }

            // 2) Fuso fora das 5 opções (Campo Grande, UTC-4) grava a opção da lista com mesmo offset (America/Cuiaba).
            TimeZone.setDefault(TimeZone.getTimeZone("America/Campo_Grande"))
            val dbCampoGrande = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                assertEquals("America/Cuiaba", initializeStoreTimezoneIfEmpty(dbCampoGrande))
                assertEquals(BotSettingsEntity(paused = true, timezone = "America/Cuiaba"), dbCampoGrande.dao().settingsValue())
            } finally { dbCampoGrande.close() }

            // 3) Fuso sem correspondência de offset na lista (UTC) não grava nenhuma linha.
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val dbUtc = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                assertNull(initializeStoreTimezoneIfEmpty(dbUtc))
                assertNull(dbUtc.dao().settingsValue())
            } finally { dbUtc.close() }

            // 4) Durante manutenção (restauração/limpeza) não grava nenhuma linha.
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            val dbMaintenance = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                DataMaintenanceLock.withMaintenance {
                    assertNull(initializeStoreTimezoneIfEmpty(dbMaintenance))
                }
                assertNull(dbMaintenance.dao().settingsValue())
            } finally { dbMaintenance.close() }
        } finally {
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test fun `initializeStoreTimezoneIfEmpty never writes when any business data already exists`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousTimeZone = TimeZone.getDefault()
        val seeders: List<Pair<String, suspend (BarberDao) -> Unit>> = listOf(
            "service" to { dao -> dao.saveService(ServiceEntity("s1", "Corte social", 30, 4_500L)) },
            "professional" to { dao -> dao.saveProfessional(ProfessionalEntity("p1", "Diego")) },
            "appointment" to { dao ->
                dao.insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", 1_760_000_000_000L, 1_760_001_800_000L, "CONFIRMED"),
                )
            },
            "time_block" to { dao ->
                dao.saveTimeBlock(
                    TimeBlockEntity("b1", "p1", 1_760_000_000_000L, 1_760_003_600_000L, "Folga"),
                )
            },
            "client" to { dao -> dao.saveClient(ClientEntity("c1", "Paulo Henrique", "")) },
            "messaging_binding" to { dao ->
                dao.saveMessagingBinding(
                    MessagingBindingEntity("conv-1", "Paulo", null, paused = false, lastSeenAt = 1_760_000_000_000L),
                )
            },
            "conversation_session" to { dao ->
                dao.saveConversation(
                    ConversationSessionEntity(
                        conversationId = "conv-1",
                        clientId = "c1",
                        step = "MENU",
                        service = null,
                        professional = null,
                        date = null,
                        time = null,
                        paused = false,
                        updatedAt = 1_760_000_000_000L,
                        bookingKey = "bk-1",
                    ),
                )
            },
        )
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Manaus"))
            for ((label, seed) in seeders) {
                val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
                try {
                    seed(db.dao())
                    assertNull("com $label já salvo não deve gravar fuso", initializeStoreTimezoneIfEmpty(db))
                    assertNull("bot_settings deve continuar vazio quando já existe $label", db.dao().settingsValue())
                } finally {
                    db.close()
                }
            }
        } finally {
            TimeZone.setDefault(previousTimeZone)
        }
    }

    @Test fun `saveTimeBlockCheckingConflicts rejects blocks entirely in the past or inverted and allows ongoing today blocks`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            val zone = ZoneId.of("America/Sao_Paulo")
            val monday = LocalDate.of(2031, 2, 3)
            fun at(date: LocalDate, hour: Int, minute: Int): Long =
                LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

            val now = at(monday, 10, 0)
            val dao = db.dao()
            dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))

            // Ontem (dia inteiro) -> recusado com force = false e force = true.
            val (yesterdayStart, yesterdayEnd) = scheduleBlockRange(monday.minusDays(1), zone, allDay = true, start = 0, end = 0)
            for (force in listOf(false, true)) {
                try {
                    saveTimeBlockCheckingConflicts(db, "p1", yesterdayStart, yesterdayEnd, "Folga — dia inteiro", now, force = force)
                    fail("Esperava recusa para data passada (force=$force)")
                } catch (expected: ScheduleInputException) {
                    assertEquals("Escolha uma data ou horário futuro para o bloqueio.", expected.message)
                }
            }

            // Bloqueio encerrando exatamente em now -> recusado.
            val (pastPartialStart, pastPartialEnd) = scheduleBlockRange(monday, zone, allDay = false, start = 8 * 60, end = 10 * 60)
            try {
                saveTimeBlockCheckingConflicts(db, "p1", pastPartialStart, pastPartialEnd, "Bloqueio manual", now, force = false)
                fail("Esperava recusa quando fim == now")
            } catch (expected: ScheduleInputException) {
                assertEquals("Escolha uma data ou horário futuro para o bloqueio.", expected.message)
            }

            // Intervalo invertido -> recusado antes de checar passado.
            try {
                saveTimeBlockCheckingConflicts(db, "p1", now + 60_000L, now + 60_000L, "Bloqueio manual", now, force = false)
                fail("Esperava recusa para intervalo vazio/invertido")
            } catch (expected: ScheduleInputException) {
                assertEquals("O fim do bloqueio deve ser depois do início.", expected.message)
            }
            assertTrue(dao.allTimeBlocks().isEmpty())

            // Dia inteiro de hoje (iniciou antes de now, mas termina depois) -> permitido.
            val (todayStart, todayEnd) = scheduleBlockRange(monday, zone, allDay = true, start = 0, end = 0)
            assertEquals(
                ScheduleSaveResult.Saved,
                saveTimeBlockCheckingConflicts(db, "p1", todayStart, todayEnd, "Folga — dia inteiro", now, force = false),
            )
            assertEquals(1, dao.allTimeBlocks().size)

            // Bloqueio parcial futuro no dia seguinte -> permitido.
            val (tomorrowStart, tomorrowEnd) = scheduleBlockRange(monday.plusDays(1), zone, allDay = false, start = 14 * 60, end = 16 * 60)
            assertEquals(
                ScheduleSaveResult.Saved,
                saveTimeBlockCheckingConflicts(db, "p1", tomorrowStart, tomorrowEnd, "Bloqueio manual", now, force = false),
            )
            assertEquals(2, dao.allTimeBlocks().size)
        } finally { db.close() }
    }
}
