package com.barberflow.app.ui

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.scopedReminderRequestKey
import com.barberflow.app.hasClientsFlow
import com.barberflow.app.history.ReminderStatusKind
import com.barberflow.app.history.buildHistoryScreenModel
import com.barberflow.app.history.reminderRequestKey
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class HistoryPerf0596Test : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val baseDate = LocalDate.of(2026, 12, 20)

    private fun epochMs(date: LocalDate, time: LocalTime): Long =
        LocalDateTime.of(date, time).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `buildHistoryScreenModel matches exact output for referenced missing and large datasets across 60s ticks`() {
        val now = epochMs(baseDate, LocalTime.of(14, 0))
        val referencedClients = listOf(
            ClientEntity("c-ref-1", "Maria Clara", "34991110001"),
            ClientEntity("c-ref-2", "João Paulo", "34991110002"),
        )
        val extraClients = (1..2_000).map { idx ->
            ClientEntity("c-extra-$idx", "Cliente Extra $idx", "3499000$idx")
        }
        val allClients = extraClients + referencedClients

        val soonStart = now + 90 * 60_000L
        val laterStart = now + 180 * 60_000L
        val referencedAppointments = listOf(
            AppointmentEntity("a-ref-1", "c-ref-1", "p1", "s1", soonStart, soonStart + 1_800_000L, "CONFIRMED"),
            AppointmentEntity("a-ref-2", "c-ref-2", "p1", "s1", laterStart, laterStart + 1_800_000L, "CONFIRMED"),
            AppointmentEntity("a-missing-client", "c-does-not-exist", "p1", "s1", laterStart + 60_000L, laterStart + 1_860_000L, "CONFIRMED"),
            AppointmentEntity("a-past", "c-ref-1", "p1", "s1", now - 7_200_000L, now - 5_400_000L, "CONFIRMED"),
        )
        val extraPastAppointments = (1..3_000).map { idx ->
            val start = now - (idx + 10) * 60_000L
            AppointmentEntity("a-extra-$idx", "c-extra-${(idx % 2_000) + 1}", "p1", "s1", start, start + 1_800_000L, "CONFIRMED")
        }
        val allAppointments = extraPastAppointments + referencedAppointments

        val dueInOneMin = now + 60_000L
        val dueInTenMin = now + 10 * 60_000L
        val scopedKey = scopedReminderRequestKey(reminderRequestKey("a-ref-1", dueInTenMin), "c-ref-2", soonStart)
        val reminders = listOf(
            ReminderEntity("r-tick", "a-ref-1", dueInOneMin, "PENDING", reminderRequestKey("a-ref-1", dueInOneMin)),
            ReminderEntity("r-scoped", "a-ref-1", dueInTenMin, "DONE", scopedKey, soonStart),
            ReminderEntity("r-missing-apt", "a-does-not-exist", dueInTenMin, "CANCELLED", "req-missing"),
        )

        val audits = listOf(
            AuditEventEntity("e-direct", "BOOKED", "a-ref-1", now - 120_000L, clientId = "c-ref-2"),
            AuditEventEntity("e-fallback", "RESCHEDULED", "a-past", now - 60_000L, clientId = null),
            AuditEventEntity("e-missing", "CANCELLED", "a-does-not-exist", now - 30_000L, clientId = null),
            AuditEventEntity("e-no-apt", "BOOKED", null, now - 10_000L, clientId = null),
        )

        val modelT0 = buildHistoryScreenModel(
            appointments = allAppointments,
            reminders = reminders,
            audit = audits,
            clients = allClients,
            nowEpochMs = now,
            zone = zone,
        )

        assertEquals(listOf("a-ref-1", "a-ref-2", "a-missing-client"), modelT0.futureBookings.map { it.appointmentId })
        assertEquals("Maria Clara", modelT0.futureBookings[0].clientName)
        assertEquals("João Paulo", modelT0.futureBookings[1].clientName)
        assertEquals("Cliente", modelT0.futureBookings[2].clientName)
        assertFalse(modelT0.hasMoreBookings)

        assertEquals(3, modelT0.reminders.size)
        assertEquals("em 1 min", modelT0.reminders[0].statusLabel)
        assertEquals(ReminderStatusKind.PENDING, modelT0.reminders[0].statusKind)
        assertEquals("Maria Clara", modelT0.reminders[0].clientName)
        assertEquals("João Paulo", modelT0.reminders[1].clientName)
        assertEquals("Agendamento indisponível", modelT0.reminders[2].clientName)
        assertNull(modelT0.reminders[2].appointmentLabel)

        val eventsT0 = modelT0.events.associateBy { it.id }
        assertEquals("João Paulo", eventsT0["e-direct"]?.clientName)
        assertEquals("Maria Clara", eventsT0["e-fallback"]?.clientName)
        assertNull(eventsT0["e-missing"]?.clientName)
        assertNull(eventsT0["e-no-apt"]?.clientName)

        val modelT60 = buildHistoryScreenModel(
            appointments = allAppointments,
            reminders = reminders,
            audit = audits,
            clients = allClients,
            nowEpochMs = now + 60_000L,
            zone = zone,
        )

        assertEquals("vencido agora", modelT60.reminders[0].statusLabel)
        assertEquals(ReminderStatusKind.OVERDUE, modelT60.reminders[0].statusKind)
        assertEquals(modelT0.futureBookings, modelT60.futureBookings)
        assertEquals(modelT0.events, modelT60.events)
    }

    @Test
    fun `OperationsHistoryPanel renders initial data and reflects new reminders without showing loading`() {
        val futureStart = System.currentTimeMillis() + 3L * 86_400_000L
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_000L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveClient(ClientEntity("c1", "Alice Silva", "34991112233"))
            db.dao().saveClient(ClientEntity("c2", "Bruno Costa", "34994445566"))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", futureStart, futureStart + 1_800_000L, "CONFIRMED"),
            )
            db.dao().insertAppointment(
                AppointmentEntity("a2", "c2", "p1", "s1", futureStart + 3_600_000L, futureStart + 5_400_000L, "CONFIRMED"),
            )
            db.dao().insertReminder(
                ReminderEntity("r1", "a1", futureStart - 30 * 60_000L, "PENDING", "req-perf-1"),
            )
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes e histórico", "Alice Silva", "Feito")
        activity.doesNotShow("Carregando…")

        runBlocking {
            db.dao().insertReminder(
                ReminderEntity("r2", "a2", futureStart + 3_000_000L, "PENDING", "req-perf-2"),
            )
        }
        activity.shows("Bruno Costa")
        activity.doesNotShow("Carregando…")
    }

    @Test(timeout = 60_000)
    fun `hasClientsFlow emits initial false, deduplicates inserts, and emits false when last client is removed`() {
        val emissions = Channel<Boolean>(Channel.UNLIMITED)
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = collectorScope.launch {
            hasClientsFlow(db).collect { emissions.send(it) }
        }
        try {
            runBlocking {
                assertFalse(withTimeout(5_000) { emissions.receive() })

                db.dao().saveClient(ClientEntity("c1", "Ana", "34991111111"))
                assertTrue(withTimeout(5_000) { emissions.receive() })

                db.dao().saveClient(ClientEntity("c2", "Beto", "34992222222"))
                Thread.sleep(200)
                assertNull("inserir segundo cliente não deve reemitir true", emissions.tryReceive().getOrNull())

                assertEquals(1, db.clientesDao().deleteClient("c1"))
                Thread.sleep(200)
                assertNull("remover cliente mantendo outro não deve emitir", emissions.tryReceive().getOrNull())

                assertEquals(1, db.clientesDao().deleteClient("c2"))
                assertFalse(withTimeout(5_000) { emissions.receive() })
            }
        } finally {
            try {
                job.cancel()
                runBlocking { withTimeoutOrNull(10_000L) { job.join() } }
            } finally {
                collectorScope.cancel()
            }
        }
    }

    @Test
    fun `OnboardingPanel detects hasClients on first client insert and reverts when last client is removed`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.AJUDA)))
        activity.shows("Vamos preparar seu salão", "2 de 5 prontos", "Cadastrar cliente")

        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Clara", "34993333333"))
        }
        activity.shows("3 de 5 prontos")

        runBlocking {
            assertEquals(1, db.clientesDao().deleteClient("c1"))
        }
        activity.shows("2 de 5 prontos", "Cadastrar cliente")
    }
}
