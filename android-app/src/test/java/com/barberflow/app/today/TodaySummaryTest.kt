package com.barberflow.app.today

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class TodaySummaryTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 12, 16)

    private val haircut = ServiceEntity("svc-cut", "Corte", 30, 3500L)
    private val beard = ServiceEntity("svc-beard", "Barba", 20, 2500L)
    private val combo = ServiceEntity("svc-combo", "Corte e Barba", 50, 5000L)
    private val inactiveService = ServiceEntity("svc-old", "Pacote Antigo", 40, 4200L, active = false)

    private val joao = ProfessionalEntity("pro-joao", "João")
    private val lucas = ProfessionalEntity("pro-lucas", "Lucas")

    private val maria = ClientEntity("cli-maria", "Maria", "+5511999990001")
    private val pedro = ClientEntity("cli-pedro", "Pedro", "+5511999990002")
    private val ana = ClientEntity("cli-ana", "Ana", "+5511999990003")

    private val defaultServices = listOf(haircut, beard, combo, inactiveService)
    private val defaultProfessionals = listOf(joao, lucas)
    private val defaultClients = listOf(maria, pedro, ana)

    private fun appointment(
        id: String,
        date: LocalDate = today,
        start: LocalTime,
        durationMinutes: Long = 30L,
        clientId: String = maria.id,
        professionalId: String = joao.id,
        serviceId: String = haircut.id,
        status: String = APPOINTMENT_STATUS_CONFIRMED,
        targetZone: ZoneId = zone,
    ): AppointmentEntity {
        val startsAt = LocalDateTime.of(date, start).atZone(targetZone).toInstant()
        val endsAt = startsAt.plusSeconds(durationMinutes * 60L)
        return AppointmentEntity(
            id = id,
            clientId = clientId,
            professionalId = professionalId,
            serviceId = serviceId,
            startsAtEpochMs = startsAt.toEpochMilli(),
            endsAtEpochMs = endsAt.toEpochMilli(),
            status = status,
        )
    }

    @Test
    fun `empty day returns zeroed summary`() {
        val summary = buildTodaySummary(
            appointments = emptyList(),
            services = defaultServices,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(9, 0),
            zone = zone,
        )

        assertEquals(today, summary.date)
        assertEquals(0, summary.totalAppointments)
        assertNull(summary.nextAppointment)
        assertTrue(summary.appointments.isEmpty())
        assertEquals(0L, summary.expectedRevenueCents)
    }

    @Test
    fun `orders day appointments by start time with deterministic tie breaker`() {
        val entries = listOf(
            appointment("late", start = LocalTime.of(15, 30), clientId = ana.id, professionalId = lucas.id, serviceId = combo.id, durationMinutes = 50L),
            appointment("same-b", start = LocalTime.of(11, 0), clientId = pedro.id, professionalId = lucas.id, serviceId = beard.id, durationMinutes = 20L),
            appointment("first", start = LocalTime.of(9, 0), clientId = maria.id, professionalId = joao.id, serviceId = haircut.id, durationMinutes = 30L),
            appointment("same-a", start = LocalTime.of(11, 0), clientId = maria.id, professionalId = joao.id, serviceId = haircut.id, durationMinutes = 30L),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = defaultServices,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(8, 0),
            zone = zone,
        )

        assertEquals(listOf("first", "same-a", "same-b", "late"), summary.appointments.map { it.appointmentId })
        assertEquals(listOf(LocalTime.of(9, 0), LocalTime.of(11, 0), LocalTime.of(11, 0), LocalTime.of(15, 30)), summary.appointments.map { it.startsAt })
        assertEquals(4, summary.totalAppointments)
        assertEquals(3500L + 3500L + 2500L + 5000L, summary.expectedRevenueCents)

        val first = summary.appointments.first()
        assertEquals("Maria", first.clientName)
        assertEquals("Corte", first.serviceName)
        assertEquals("João", first.professionalName)
        assertEquals(LocalTime.of(9, 0), first.startsAt)
        assertEquals(LocalTime.of(9, 30), first.endsAt)
        assertEquals(APPOINTMENT_STATUS_CONFIRMED, first.status)
        assertFalse(first.isCancelled)
    }

    @Test
    fun `ignores appointments from other days`() {
        val entries = listOf(
            appointment("yesterday", date = today.minusDays(1), start = LocalTime.of(14, 0), serviceId = combo.id),
            appointment("today-only", date = today, start = LocalTime.of(10, 30), serviceId = haircut.id),
            appointment("tomorrow", date = today.plusDays(1), start = LocalTime.of(9, 0), serviceId = beard.id),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = defaultServices,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(8, 0),
            zone = zone,
        )

        assertEquals(listOf("today-only"), summary.appointments.map { it.appointmentId })
        assertEquals(1, summary.totalAppointments)
        assertEquals("today-only", summary.nextAppointment?.appointmentId)
        assertEquals(3500L, summary.expectedRevenueCents)
    }

    @Test
    fun `ignores cancelled appointments in total revenue and next appointment`() {
        val entries = listOf(
            appointment("confirmed-morning", start = LocalTime.of(9, 0), serviceId = haircut.id, status = APPOINTMENT_STATUS_CONFIRMED),
            appointment("cancelled-midday", start = LocalTime.of(10, 0), serviceId = combo.id, status = APPOINTMENT_STATUS_CANCELLED),
            appointment("non-confirmed-legacy", start = LocalTime.of(10, 30), serviceId = combo.id, status = "UNKNOWN"),
            appointment("confirmed-afternoon", start = LocalTime.of(11, 0), serviceId = beard.id, status = APPOINTMENT_STATUS_CONFIRMED),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = defaultServices,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(9, 30),
            zone = zone,
        )

        assertEquals(4, summary.appointments.size)
        assertEquals(listOf(false, true, true, false), summary.appointments.map { it.isCancelled })
        assertEquals(APPOINTMENT_STATUS_CANCELLED, summary.appointments[1].status)
        assertEquals(2, summary.totalAppointments)
        assertEquals(3500L + 2500L, summary.expectedRevenueCents)
        assertEquals("confirmed-afternoon", summary.nextAppointment?.appointmentId)
    }

    @Test
    fun `picks next appointment before at and after scheduled time`() {
        val entries = listOf(
            appointment("a-0900", start = LocalTime.of(9, 0), serviceId = haircut.id),
            appointment("b-1400", start = LocalTime.of(14, 0), serviceId = beard.id),
            appointment("c-1600-cancelled", start = LocalTime.of(16, 0), serviceId = combo.id, status = APPOINTMENT_STATUS_CANCELLED),
        )

        val beforeFirst = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today, LocalTime.of(8, 30), zone)
        assertEquals("a-0900", beforeFirst.nextAppointment?.appointmentId)

        val atFirst = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today, LocalTime.of(9, 0), zone)
        assertEquals("a-0900", atFirst.nextAppointment?.appointmentId)

        val afterFirst = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today, LocalTime.of(9, 1), zone)
        assertEquals("b-1400", afterFirst.nextAppointment?.appointmentId)

        val afterLastConfirmed = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today, LocalTime.of(14, 1), zone)
        assertNull(afterLastConfirmed.nextAppointment)
    }

    @Test
    fun `missing service counts appointment sums zero and keeps service name empty`() {
        val entries = listOf(
            appointment("missing-service", start = LocalTime.of(9, 0), serviceId = "deleted-svc", clientId = "deleted-cli", professionalId = "deleted-pro"),
            appointment("known-service", start = LocalTime.of(10, 0), serviceId = haircut.id),
            appointment("inactive-service", start = LocalTime.of(11, 0), serviceId = inactiveService.id),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = defaultServices,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(8, 0),
            zone = zone,
        )

        assertEquals(3, summary.totalAppointments)
        assertEquals(3500L + 4200L, summary.expectedRevenueCents)
        assertEquals("missing-service", summary.nextAppointment?.appointmentId)

        val orphan = summary.appointments.first()
        assertEquals("", orphan.serviceName)
        assertEquals("", orphan.clientName)
        assertEquals("", orphan.professionalName)
        assertEquals("Pacote Antigo", summary.appointments[2].serviceName)
    }

    @Test
    fun `day rollover respects business timezone across midnight`() {
        // 23:30 em America/Sao_Paulo (UTC-3) ja e 02:30 do dia seguinte em UTC.
        val lateToday = appointment("late-16", date = today, start = LocalTime.of(23, 30), serviceId = haircut.id, targetZone = zone)
        val exactMidnightTomorrow = appointment("midnight-17", date = today.plusDays(1), start = LocalTime.of(0, 0), serviceId = beard.id, targetZone = zone)
        val earlyTomorrow = appointment("early-17", date = today.plusDays(1), start = LocalTime.of(0, 15), serviceId = combo.id, targetZone = zone)
        val entries = listOf(lateToday, exactMidnightTomorrow, earlyTomorrow)

        val beforeLate = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today, LocalTime.of(23, 0), zone)
        assertEquals(listOf("late-16"), beforeLate.appointments.map { it.appointmentId })
        assertEquals(1, beforeLate.totalAppointments)
        assertEquals("late-16", beforeLate.nextAppointment?.appointmentId)
        assertEquals(3500L, beforeLate.expectedRevenueCents)

        val rightBeforeMidnight = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today, LocalTime.of(23, 59), zone)
        assertEquals(listOf("late-16"), rightBeforeMidnight.appointments.map { it.appointmentId })
        assertNull(rightBeforeMidnight.nextAppointment)

        val rightAfterMidnight = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today.plusDays(1), LocalTime.of(0, 0), zone)
        assertEquals(listOf("midnight-17", "early-17"), rightAfterMidnight.appointments.map { it.appointmentId })
        assertEquals(2, rightAfterMidnight.totalAppointments)
        assertEquals("midnight-17", rightAfterMidnight.nextAppointment?.appointmentId)
        assertEquals(2500L + 5000L, rightAfterMidnight.expectedRevenueCents)

        // No fuso UTC, o agendamento das 23:30 de 16/12 em Sao Paulo cai em 17/12 as 02:30.
        val inUtc = buildTodaySummary(entries, defaultServices, defaultClients, defaultProfessionals, today.plusDays(1), LocalTime.of(2, 0), ZoneId.of("UTC"))
        assertEquals(listOf("late-16", "midnight-17", "early-17"), inUtc.appointments.map { it.appointmentId })
        assertEquals("late-16", inUtc.nextAppointment?.appointmentId)
        assertEquals(LocalTime.of(2, 30), inUtc.appointments.first().startsAt)
    }

    @Test
    fun `huge legacy service prices saturate without overflowing to negative revenue`() {
        val hugeService = ServiceEntity("svc-huge", "Legado Gigante", 30, 5_000_000_000_000_000_000L)
        val maxService = ServiceEntity("svc-max", "Legado Max", 30, Long.MAX_VALUE)
        val services = defaultServices + listOf(hugeService, maxService)

        val entries = listOf(
            appointment("a1", start = LocalTime.of(9, 0), serviceId = hugeService.id),
            appointment("a2", start = LocalTime.of(10, 0), serviceId = hugeService.id),
            appointment("a3", start = LocalTime.of(11, 0), serviceId = maxService.id),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = services,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(8, 0),
            zone = zone,
        )

        assertEquals(3, summary.totalAppointments)
        assertEquals(Long.MAX_VALUE, summary.expectedRevenueCents)
        assertTrue(summary.expectedRevenueCents >= 0L)
        assertFalse(formatBrl(summary.expectedRevenueCents).startsWith("-"))

        // Cancelados com preço enorme não entram na soma nem forçam saturação.
        val cancelledHuge = listOf(
            appointment("ok", start = LocalTime.of(9, 0), serviceId = haircut.id),
            appointment("cancel-huge", start = LocalTime.of(10, 0), serviceId = maxService.id, status = APPOINTMENT_STATUS_CANCELLED),
        )
        val summaryWithCancelled = buildTodaySummary(
            appointments = cancelledHuge,
            services = services,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(8, 0),
            zone = zone,
        )
        assertEquals(3500L, summaryWithCancelled.expectedRevenueCents)
    }

    @Test
    fun `expected revenue uses snapshotted appointment price and falls back to current service price when zero`() {
        val repricedCut = haircut.copy(priceCents = 5000L)
        val entries = listOf(
            appointment("booked-old-price", start = LocalTime.of(9, 0), serviceId = haircut.id).copy(priceCents = 3500L),
            appointment("booked-legacy-zero", start = LocalTime.of(10, 0), serviceId = haircut.id).copy(priceCents = 0L),
            appointment("booked-removed-service", start = LocalTime.of(11, 0), serviceId = "deleted-svc").copy(priceCents = 4000L),
            appointment("booked-new-price", start = LocalTime.of(12, 0), serviceId = haircut.id).copy(priceCents = 5000L),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = listOf(repricedCut),
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(10, 30),
            zone = zone,
        )

        assertEquals(4, summary.totalAppointments)
        assertEquals(3500L + 5000L + 4000L + 5000L, summary.expectedRevenueCents)
    }

    @Test
    fun `expected revenue keeps frozen zero price at zero after service reprice while legacy zero follows new price`() {
        val repricedService = ServiceEntity("svc-free", "Avaliação", 30, 5000L)
        val entries = listOf(
            appointment("frozen-zero", start = LocalTime.of(9, 0), serviceId = repricedService.id).copy(priceCents = 0L, priceFrozen = true),
            appointment("legacy-zero", start = LocalTime.of(10, 0), serviceId = repricedService.id).copy(priceCents = 0L, priceFrozen = false),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = listOf(repricedService),
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = today,
            now = LocalTime.of(8, 0),
            zone = zone,
        )

        assertEquals(2, summary.totalAppointments)
        assertEquals(5000L, summary.expectedRevenueCents)
    }

    @Test
    fun `buildTodaySummary preserves exact nowEpochMs during DST fallback repeated hour`() {
        val nyZone = ZoneId.of("America/New_York")
        val dstDay = LocalDate.of(2026, 11, 1)
        val firstOccurrenceMs = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli() // 01:30 EDT (-04:00)
        val secondOccurrenceMs = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli() // 01:30 EST (-05:00)
        val nextStartMs = Instant.parse("2026-11-01T06:45:00Z").toEpochMilli() // 01:45 EST (-05:00)
        val entries = listOf(
            AppointmentEntity("dst-first", maria.id, joao.id, haircut.id, firstOccurrenceMs, firstOccurrenceMs + 30 * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("dst-next", pedro.id, joao.id, beard.id, nextStartMs, nextStartMs + 20 * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
        )

        val summary = buildTodaySummary(
            appointments = entries,
            services = defaultServices,
            clients = defaultClients,
            professionals = defaultProfessionals,
            today = dstDay,
            now = LocalTime.of(1, 30),
            zone = nyZone,
            nowEpochMs = secondOccurrenceMs,
        )

        assertEquals(2, summary.totalAppointments)
        assertEquals("dst-next", summary.nextAppointment?.appointmentId)
    }
}
