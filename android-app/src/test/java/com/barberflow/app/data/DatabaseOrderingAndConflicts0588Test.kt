package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.ScheduleDraft
import com.barberflow.app.ScheduleSaveResult
import com.barberflow.app.countAffectedAppointmentsForWorkingHoursRemoval
import com.barberflow.app.countFutureAppointmentsOutsideNewSchedule
import com.barberflow.app.countFutureAppointmentsOverlappingBlock
import com.barberflow.app.deleteWorkingHoursCheckingConflicts
import com.barberflow.app.saveScheduleDraftCheckingConflicts
import com.barberflow.app.saveTimeBlockCheckingConflicts
import com.barberflow.app.scheduleBlockRange
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DatabaseOrderingAndConflicts0588Test {
    private lateinit var db: AppDatabase
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val monday = LocalDate.of(2031, 2, 3)

    private fun at(hour: Int, minute: Int): Long =
        LocalDateTime.of(monday, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun `messagingBindings and conversations break timestamp ties by conversationId ascending`() = runBlocking {
        val dao = db.dao()
        val tied = at(10, 0)
        val newer = at(11, 0)
        // Ordem de insercao ("b", "c", "a") impede coincidencia tanto com rowid ASC quanto com rowid DESC.
        for (cid in listOf("b", "c", "a")) {
            dao.saveMessagingBinding(MessagingBindingEntity(cid, "Label $cid", null, paused = false, lastSeenAt = tied))
            dao.saveConversation(ConversationSessionEntity(cid, "c1", "START", null, null, null, null, false, tied, "bk-$cid"))
        }
        dao.saveMessagingBinding(MessagingBindingEntity("z-newest", "Mais nova", null, paused = false, lastSeenAt = newer))
        dao.saveConversation(ConversationSessionEntity("z-newest", "c1", "START", null, null, null, null, false, newer, "bk-newest"))

        assertEquals(listOf("z-newest", "a", "b", "c"), dao.messagingBindings().first().map { it.conversationId })
        assertEquals(listOf("z-newest", "a", "b", "c"), dao.conversations().first().map { it.conversationId })
    }

    @Test fun `clients services and professionals break name ties by id ascending`() = runBlocking {
        val dao = db.dao()
        for (id in listOf("b", "c", "a")) {
            dao.saveClient(ClientEntity(id, "Ana", ""))
            dao.saveService(ServiceEntity(id, "Corte", 30, 4_000L))
            dao.saveProfessional(ProfessionalEntity(id, "Bruno"))
        }
        dao.saveClient(ClientEntity("z-first", "Aaron", ""))
        dao.saveService(ServiceEntity("z-first", "Barba", 20, 2_500L))
        dao.saveProfessional(ProfessionalEntity("z-first", "Alberto"))

        assertEquals(listOf("z-first", "a", "b", "c"), dao.clients().first().map { it.id })
        assertEquals(listOf("z-first", "a", "b", "c"), dao.services().first().map { it.id })
        assertEquals(listOf("z-first", "a", "b", "c"), dao.professionals().first().map { it.id })
    }

    @Test fun `workingHours and allWorkingHours break day and startMinute ties by id ascending`() = runBlocking {
        val dao = db.dao()
        for (id in listOf("b", "c", "a")) {
            dao.saveWorkingHours(WorkingHoursEntity(id, "p1", dayOfWeek = 1, startMinute = 9 * 60, endMinute = 18 * 60))
        }
        dao.saveWorkingHours(WorkingHoursEntity("z-earlier", "p1", dayOfWeek = 1, startMinute = 8 * 60, endMinute = 12 * 60))

        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.workingHours().first().map { it.id })
        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.allWorkingHours().map { it.id })
    }

    @Test fun `timeBlocks allTimeBlocks and timeBlocksOverlapping break start ties by id ascending`() = runBlocking {
        val dao = db.dao()
        val start = at(10, 0)
        val end = at(12, 0)
        val earlierStart = at(9, 0)
        val earlierEnd = at(10, 30)
        for (id in listOf("b", "c", "a")) {
            dao.saveTimeBlock(TimeBlockEntity(id, "p1", start, end, "Bloqueio $id"))
        }
        dao.saveTimeBlock(TimeBlockEntity("z-earlier", "p1", earlierStart, earlierEnd, "Cedo"))

        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.timeBlocks().first().map { it.id })
        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.allTimeBlocks().map { it.id })
        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.timeBlocksOverlapping(at(9, 30), at(11, 0)).map { it.id })
    }

    @Test fun `appointments confirmedAppointmentsOverlapping and futureConfirmedAppointmentsForProfessional break start ties by id ascending`() = runBlocking {
        val dao = db.dao()
        val start = at(10, 0)
        val end = at(11, 0)
        val earlierStart = at(9, 0)
        val earlierEnd = at(10, 30)
        for (id in listOf("b", "c", "a")) {
            dao.insertAppointment(AppointmentEntity(id, "c1", "p1", "s1", start, end, "CONFIRMED"))
        }
        dao.insertAppointment(AppointmentEntity("z-earlier", "c1", "p1", "s1", earlierStart, earlierEnd, "CONFIRMED"))

        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.appointments().first().map { it.id })
        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.confirmedAppointmentsOverlapping(at(9, 30), at(11, 30)).map { it.id })
        assertEquals(listOf("z-earlier", "a", "b", "c"), dao.futureConfirmedAppointmentsForProfessional("p1", at(8, 0)).map { it.id })
    }

    @Test fun `saveTimeBlockCheckingConflicts detects ongoing confirmed appointment overlapping block`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
        dao.saveClient(ClientEntity("c1", "Maria", ""))
        dao.saveService(ServiceEntity("s1", "Corte", 60, 5_000L))
        val now = at(10, 5)
        val ongoing = AppointmentEntity("a-ongoing", "c1", "p1", "s1", at(10, 0), at(11, 0), "CONFIRMED")
        dao.insertAppointment(ongoing)

        val (blockStart, blockEnd) = scheduleBlockRange(monday, zone, allDay = false, start = 10 * 60 + 30, end = 12 * 60)
        assertEquals(1, dao.futureConfirmedOverlappingCount("p1", now, blockStart, blockEnd))
        assertEquals(1, countFutureAppointmentsOverlappingBlock("p1", blockStart, blockEnd, listOf(ongoing), now))
        assertEquals(
            ScheduleSaveResult.NeedsConfirmation(1),
            saveTimeBlockCheckingConflicts(db, "p1", blockStart, blockEnd, "Bloqueio manual", now, force = false),
        )
        assertTrue(dao.allTimeBlocks().isEmpty())

        assertEquals(
            ScheduleSaveResult.Saved,
            saveTimeBlockCheckingConflicts(db, "p1", blockStart, blockEnd, "Bloqueio manual", now, force = true),
        )
        assertEquals(ongoing, dao.appointment("a-ongoing"))
    }

    @Test fun `time block conflict count handles finished exact-now adjacent cancelled and other professional boundaries`() = runBlocking {
        val dao = db.dao()
        val now = at(10, 5)
        val finishedAtNow = AppointmentEntity("a-ended", "c1", "p1", "s1", at(9, 0), now, "CONFIRMED")
        val startsAtNow = AppointmentEntity("a-starts-now", "c1", "p1", "s1", now, at(10, 35), "CONFIRMED")
        val ongoing = AppointmentEntity("a-ongoing", "c1", "p1", "s1", at(10, 0), at(11, 0), "CONFIRMED")
        val cancelled = AppointmentEntity("a-cancelled", "c1", "p1", "s1", at(10, 0), at(11, 0), "CANCELLED")
        val otherPro = AppointmentEntity("a-other", "c1", "p2", "s1", at(10, 0), at(11, 0), "CONFIRMED")
        val all = listOf(finishedAtNow, startsAtNow, ongoing, cancelled, otherPro)
        all.forEach { dao.insertAppointment(it) }

        // Bloqueio 10:00-12:00 conta apenas startsAtNow e ongoing (exclui encerrado em now, cancelado e outro profissional).
        assertEquals(2, dao.futureConfirmedOverlappingCount("p1", now, at(10, 0), at(12, 0)))
        assertEquals(2, countFutureAppointmentsOverlappingBlock("p1", at(10, 0), at(12, 0), all, now))

        // Bloqueio adjacente 11:00-12:00 nao sobrepoe atendimento 10:00-11:00.
        assertEquals(0, dao.futureConfirmedOverlappingCount("p1", now, at(11, 0), at(12, 0)))
        assertEquals(0, countFutureAppointmentsOverlappingBlock("p1", at(11, 0), at(12, 0), all, now))

        // Bloqueio de dia inteiro de hoje inclui apenas os atendimentos ainda nao encerrados.
        val (todayStart, todayEnd) = scheduleBlockRange(monday, zone, allDay = true, start = 0, end = 0)
        assertEquals(2, dao.futureConfirmedOverlappingCount("p1", now, todayStart, todayEnd))
        assertEquals(2, countFutureAppointmentsOverlappingBlock("p1", todayStart, todayEnd, all, now))
    }

    @Test fun `shortening or removing working hours detects ongoing confirmed appointment`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("p1", "Rafael"))
        dao.saveClient(ClientEntity("c1", "Maria", ""))
        dao.saveService(ServiceEntity("s1", "Corte", 60, 5_000L))
        val hours = WorkingHoursEntity("w-mon", "p1", dayOfWeek = 1, startMinute = 9 * 60, endMinute = 18 * 60)
        dao.saveWorkingHours(hours)

        val now = at(10, 5)
        val ongoing = AppointmentEntity("a-ongoing", "c1", "p1", "s1", at(10, 0), at(11, 0), "CONFIRMED")
        val finished = AppointmentEntity("a-ended", "c1", "p1", "s1", at(9, 0), now, "CONFIRMED")
        val cancelled = AppointmentEntity("a-cancelled", "c1", "p1", "s1", at(10, 0), at(11, 0), "CANCELLED")
        val otherPro = AppointmentEntity("a-other", "c1", "p2", "s1", at(10, 0), at(11, 0), "CONFIRMED")
        listOf(ongoing, finished, cancelled, otherPro).forEach { dao.insertAppointment(it) }

        assertEquals(listOf("a-ongoing"), dao.futureConfirmedAppointmentsForProfessional("p1", now).map { it.id })
        val shortenedDraft = ScheduleDraft(setOf(1), start = 9 * 60, end = 10 * 60 + 30)
        assertEquals(
            1,
            countFutureAppointmentsOutsideNewSchedule(
                professionalId = "p1",
                currentHours = listOf(hours),
                proposedHours = shortenedDraft.windows("p1"),
                appointments = listOf(ongoing, finished, cancelled, otherPro),
                zone = zone,
                nowEpochMs = now,
            ),
        )
        assertEquals(
            ScheduleSaveResult.NeedsConfirmation(1),
            saveScheduleDraftCheckingConflicts(db, "p1", shortenedDraft, replacing = "w-mon", zone = zone, nowEpochMs = now, force = false),
        )
        assertEquals(listOf(hours), dao.allWorkingHours())

        assertEquals(1, countAffectedAppointmentsForWorkingHoursRemoval(db, "p1", "w-mon", zone, now))
        assertEquals(
            ScheduleSaveResult.NeedsConfirmation(1),
            deleteWorkingHoursCheckingConflicts(db, "p1", "w-mon", zone, now, force = false),
        )
        assertEquals(listOf(hours), dao.allWorkingHours())

        assertEquals(
            ScheduleSaveResult.Saved,
            deleteWorkingHoursCheckingConflicts(db, "p1", "w-mon", zone, now, force = true),
        )
        assertTrue(dao.allWorkingHours().isEmpty())
        assertEquals(ongoing, dao.appointment("a-ongoing"))
    }
}
