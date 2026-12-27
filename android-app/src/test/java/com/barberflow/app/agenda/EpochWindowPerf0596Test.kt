package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.effectivePriceCents
import com.barberflow.app.today.APPOINTMENT_STATUS_CANCELLED
import com.barberflow.app.today.APPOINTMENT_STATUS_CONFIRMED
import com.barberflow.app.today.TodayAppointment
import com.barberflow.app.today.TodaySummary
import com.barberflow.app.today.buildTodaySummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.random.Random

class EpochWindowPerf0596Test {
    private val clients = listOf(
        ClientEntity("cli-1", "Maria", "(11) 99999-0001"),
        ClientEntity("cli-2", "João", "(11) 99999-0002"),
        ClientEntity("cli-3", "Ana", "(11) 99999-0003"),
    )
    private val professionals = listOf(
        ProfessionalEntity("pro-1", "Rafael", active = true),
        ProfessionalEntity("pro-2", "Bruno", active = true),
    )
    private val services = listOf(
        ServiceEntity("svc-1", "Corte", 30, 3500L, active = true),
        ServiceEntity("svc-2", "Barba", 20, 2500L, active = true),
        ServiceEntity("svc-3", "Combo", 50, 5500L, active = true),
    )

    @Test
    fun `havana dst spring forward 23h day 2025-03-09 boundaries and cross midnight match reference`() {
        val havana = ZoneId.of("America/Havana")
        val dstDay = LocalDate.of(2025, 3, 9)
        val dayStartMs = dstDay.atStartOfDay(havana).toInstant().toEpochMilli()
        val dayEndMs = dstDay.plusDays(1).atStartOfDay(havana).toInstant().toEpochMilli()
        assertEquals(23L * 3_600_000L, dayEndMs - dayStartMs)

        val entries = listOf(
            AppointmentEntity(
                id = "before-dst-2359",
                clientId = "cli-1",
                professionalId = "pro-1",
                serviceId = "svc-1",
                startsAtEpochMs = dayStartMs - 1L,
                endsAtEpochMs = dayStartMs + 30L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "dst-start-exact",
                clientId = "cli-2",
                professionalId = "pro-1",
                serviceId = "svc-2",
                startsAtEpochMs = dayStartMs,
                endsAtEpochMs = dayStartMs + 20L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "dst-mid-cancelled",
                clientId = "cli-3",
                professionalId = "pro-2",
                serviceId = "svc-3",
                startsAtEpochMs = dayStartMs + 10L * 3_600_000L,
                endsAtEpochMs = dayStartMs + 10L * 3_600_000L + 50L * 60_000L,
                status = APPOINTMENT_STATUS_CANCELLED,
            ),
            AppointmentEntity(
                id = "dst-end-2359-cross-midnight",
                clientId = "cli-1",
                professionalId = "pro-2",
                serviceId = "svc-1",
                startsAtEpochMs = dayEndMs - 1L,
                endsAtEpochMs = dayEndMs + 30L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "next-day-0000-exact",
                clientId = "cli-2",
                professionalId = "pro-1",
                serviceId = "svc-2",
                startsAtEpochMs = dayEndMs,
                endsAtEpochMs = dayEndMs + 20L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
        )

        for (targetDate in listOf(dstDay.minusDays(1), dstDay, dstDay.plusDays(1))) {
            val nowMs = targetDate.atStartOfDay(havana).toInstant().toEpochMilli() + 2L * 3_600_000L
            assertEquivalentAcrossAllFunctions(
                appointments = entries,
                date = targetDate,
                nowTime = LocalTime.of(12, 0),
                nowEpochMs = nowMs,
                zone = havana,
                professionalFilterId = null,
            )
            assertEquivalentAcrossAllFunctions(
                appointments = entries,
                date = targetDate,
                nowTime = LocalTime.of(12, 0),
                nowEpochMs = nowMs,
                zone = havana,
                professionalFilterId = "pro-1",
            )
        }

        val dstDayItems = filterAgendaAppointments(
            appointments = entries,
            clients = clients,
            professionals = professionals,
            services = services,
            selectedDate = dstDay,
            mode = AgendaViewMode.DAY,
            zone = havana,
            nowEpochMs = dayStartMs,
        )
        assertEquals(
            listOf("dst-start-exact", "dst-mid-cancelled", "dst-end-2359-cross-midnight"),
            dstDayItems.map { it.id },
        )
        assertEquals(LocalTime.of(1, 0), dstDayItems.first().startsAt)
        assertEquals(LocalTime.of(23, 59, 59, 999_000_000), dstDayItems.last().startsAt)
        assertEquals(LocalTime.of(0, 30), dstDayItems.last().endsAt)
    }

    @Test
    fun `havana dst fall back 25h day 2025-11-02 boundaries and repeated hour match reference`() {
        val havana = ZoneId.of("America/Havana")
        val dstDay = LocalDate.of(2025, 11, 2)
        val dayStartMs = dstDay.atStartOfDay(havana).toInstant().toEpochMilli()
        val dayEndMs = dstDay.plusDays(1).atStartOfDay(havana).toInstant().toEpochMilli()
        assertEquals(25L * 3_600_000L, dayEndMs - dayStartMs)

        val entries = listOf(
            AppointmentEntity(
                id = "prev-day-last-ms",
                clientId = "cli-1",
                professionalId = "pro-1",
                serviceId = "svc-1",
                startsAtEpochMs = dayStartMs - 1L,
                endsAtEpochMs = dayStartMs + 15L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "dst-0000-first-occurrence",
                clientId = "cli-2",
                professionalId = "pro-1",
                serviceId = "svc-1",
                startsAtEpochMs = dayStartMs,
                endsAtEpochMs = dayStartMs + 30L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "dst-0030-second-occurrence",
                clientId = "cli-3",
                professionalId = "pro-2",
                serviceId = "svc-2",
                startsAtEpochMs = dayStartMs + 90L * 60_000L,
                endsAtEpochMs = dayStartMs + 110L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "dst-last-ms",
                clientId = "cli-1",
                professionalId = "pro-1",
                serviceId = "svc-3",
                startsAtEpochMs = dayEndMs - 1L,
                endsAtEpochMs = dayEndMs + 25L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
            AppointmentEntity(
                id = "next-day-0000",
                clientId = "cli-2",
                professionalId = "pro-2",
                serviceId = "svc-1",
                startsAtEpochMs = dayEndMs,
                endsAtEpochMs = dayEndMs + 30L * 60_000L,
                status = APPOINTMENT_STATUS_CONFIRMED,
            ),
        )

        for (targetDate in listOf(dstDay.minusDays(1), dstDay, dstDay.plusDays(1))) {
            val nowMs = dayStartMs + 75L * 60_000L
            assertEquivalentAcrossAllFunctions(
                appointments = entries,
                date = targetDate,
                nowTime = LocalTime.of(0, 15),
                nowEpochMs = nowMs,
                zone = havana,
                professionalFilterId = null,
            )
            assertEquivalentAcrossAllFunctions(
                appointments = entries,
                date = targetDate,
                nowTime = LocalTime.of(0, 15),
                nowEpochMs = nowMs,
                zone = havana,
                professionalFilterId = "pro-2",
            )
        }

        val summary = buildTodaySummary(
            appointments = entries,
            services = services,
            clients = clients,
            professionals = professionals,
            today = dstDay,
            now = LocalTime.of(0, 15),
            zone = havana,
            nowEpochMs = dayStartMs + 75L * 60_000L,
        )
        assertEquals(
            listOf("dst-0000-first-occurrence", "dst-0030-second-occurrence", "dst-last-ms"),
            summary.appointments.map { it.appointmentId },
        )
        assertEquals("dst-0030-second-occurrence", summary.nextAppointment?.appointmentId)
    }

    @Test
    fun `sao paulo and utc exact midnight 00_00_00_000 and 23_59_59_999 and cross midnight match reference`() {
        val sp = ZoneId.of("America/Sao_Paulo")
        val spDst2018 = LocalDate.of(2018, 11, 4)
        assertEquals(
            23L * 3_600_000L,
            spDst2018.plusDays(1).atStartOfDay(sp).toInstant().toEpochMilli() -
                spDst2018.atStartOfDay(sp).toInstant().toEpochMilli(),
        )

        val zones = listOf(sp, ZoneId.of("UTC"))
        val dates = listOf(spDst2018, LocalDate.of(2025, 6, 15))

        for (zone in zones) {
            for (date in dates) {
                val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
                val dayEndMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val entries = listOf(
                    AppointmentEntity("prev-last", "cli-1", "pro-1", "svc-1", dayStartMs - 1L, dayStartMs + 60_000L, APPOINTMENT_STATUS_CONFIRMED),
                    AppointmentEntity("day-first", "cli-2", "pro-1", "svc-2", dayStartMs, dayStartMs + 20L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
                    AppointmentEntity("day-cross", "cli-3", "pro-2", "svc-3", dayEndMs - 10L * 60_000L, dayEndMs + 20L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
                    AppointmentEntity("day-last", "cli-1", "pro-2", "svc-1", dayEndMs - 1L, dayEndMs + 30L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
                    AppointmentEntity("next-first", "cli-2", "pro-1", "svc-2", dayEndMs, dayEndMs + 20L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
                )

                for (probeDate in listOf(date.minusDays(1), date, date.plusDays(1))) {
                    assertEquivalentAcrossAllFunctions(
                        appointments = entries,
                        date = probeDate,
                        nowTime = LocalTime.of(12, 0),
                        nowEpochMs = dayStartMs + 12L * 3_600_000L,
                        zone = zone,
                        professionalFilterId = null,
                    )
                }
            }
        }
    }

    @Test
    fun `2000 appointments across year match reference item by item in Sao Paulo UTC and Havana`() {
        val zones = listOf(
            ZoneId.of("America/Sao_Paulo"),
            ZoneId.of("UTC"),
            ZoneId.of("America/Havana"),
        )
        val appointments = generateYearAppointments(count = 2000)
        val probeDates = listOf(
            LocalDate.of(2025, 1, 1),
            LocalDate.of(2025, 3, 8),
            LocalDate.of(2025, 3, 9),
            LocalDate.of(2025, 3, 10),
            LocalDate.of(2025, 6, 15),
            LocalDate.of(2025, 11, 1),
            LocalDate.of(2025, 11, 2),
            LocalDate.of(2025, 11, 3),
            LocalDate.of(2025, 12, 31),
        )

        for (zone in zones) {
            for (date in probeDates) {
                val nowEpochMs = date.atTime(10, 30).atZone(zone).toInstant().toEpochMilli()
                for (filterId in listOf(null, "pro-1", "pro-2")) {
                    assertEquivalentAcrossAllFunctions(
                        appointments = appointments,
                        date = date,
                        nowTime = LocalTime.of(10, 30),
                        nowEpochMs = nowEpochMs,
                        zone = zone,
                        professionalFilterId = filterId,
                    )
                }
            }
        }
    }

    @Test
    fun `buildAgendaWeekStrip handles non-positive daysCount single-day strip and out-of-window appointments`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val weekStart = LocalDate.of(2025, 6, 16)
        val weekStartMs = weekStart.atStartOfDay(zone).toInstant().toEpochMilli()
        val weekEndMs = weekStart.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
        val entries = listOf(
            AppointmentEntity("before", "cli-1", "pro-1", "svc-1", weekStartMs - 1L, weekStartMs + 1000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("after", "cli-1", "pro-1", "svc-1", weekEndMs, weekEndMs + 1000L, APPOINTMENT_STATUS_CONFIRMED),
        )

        assertTrue(buildAgendaWeekStrip(weekStart, weekStart, weekStart, entries, zone, daysCount = 0).isEmpty())
        assertTrue(buildAgendaWeekStrip(weekStart, weekStart, weekStart, entries, zone, daysCount = -3).isEmpty())

        val singleDay = buildAgendaWeekStrip(weekStart, weekStart, weekStart, entries, zone, daysCount = 1)
        assertEquals(1, singleDay.size)
        assertFalse(singleDay.single().hasAppointments)

        val fullWeek = buildAgendaWeekStrip(weekStart, weekStart, weekStart, entries, zone, daysCount = 7)
        assertEquals(7, fullWeek.size)
        assertTrue(fullWeek.none { it.hasAppointments })
    }

    @Test
    fun `blank professional filter matches null across buildAgendaWeekStrip and filterAgendaAppointments`() {
        val zone = ZoneId.of("America/Havana")
        val date = LocalDate.of(2025, 3, 9)
        val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val entries = listOf(
            AppointmentEntity("a1", "cli-1", "pro-1", "svc-1", dayStartMs, dayStartMs + 1_800_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("a2", "cli-2", "pro-2", "svc-2", dayStartMs + 3_600_000L, dayStartMs + 4_800_000L, APPOINTMENT_STATUS_CONFIRMED),
        )

        assertEquals(
            buildAgendaWeekStrip(date, date, date, entries, zone, professionalFilterId = null),
            buildAgendaWeekStrip(date, date, date, entries, zone, professionalFilterId = "   "),
        )
        assertEquals(
            filterAgendaAppointments(entries, clients, professionals, services, date, AgendaViewMode.WEEK, zone, dayStartMs, professionalFilterId = null),
            filterAgendaAppointments(entries, clients, professionals, services, date, AgendaViewMode.WEEK, zone, dayStartMs, professionalFilterId = "   "),
        )
    }

    @Test
    fun `st johns dst fall back crossing midnight backwards 2010-11-06 matches reference`() {
        val stJohns = ZoneId.of("America/St_Johns")
        val day6 = LocalDate.of(2010, 11, 6)
        val day7 = LocalDate.of(2010, 11, 7)
        val day7First0000Ms = Instant.parse("2010-11-07T02:30:00Z").toEpochMilli()
        val day6Fallback2301Ms = Instant.parse("2010-11-07T02:31:00Z").toEpochMilli()
        val day7Second0000Ms = Instant.parse("2010-11-07T03:30:00Z").toEpochMilli()
        assertEquals(day6, Instant.ofEpochMilli(day6Fallback2301Ms).atZone(stJohns).toLocalDate())
        assertEquals(day7, Instant.ofEpochMilli(day7First0000Ms).atZone(stJohns).toLocalDate())
        assertTrue(day6Fallback2301Ms > day7.atStartOfDay(stJohns).toInstant().toEpochMilli())

        val entries = listOf(
            AppointmentEntity("stjohns-day7-first", "cli-1", "pro-1", "svc-1", day7First0000Ms, day7First0000Ms + 20L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("stjohns-2301-repeated", "cli-2", "pro-1", "svc-2", day6Fallback2301Ms, day6Fallback2301Ms + 20L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("stjohns-day7-second", "cli-3", "pro-2", "svc-3", day7Second0000Ms, day7Second0000Ms + 30L * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
        )

        for (targetDate in listOf(day6, day7)) {
            assertEquivalentAcrossAllFunctions(
                appointments = entries,
                date = targetDate,
                nowTime = LocalTime.of(22, 0),
                nowEpochMs = day7First0000Ms - 60_000L,
                zone = stJohns,
                professionalFilterId = null,
            )
        }

        val day6Items = filterAgendaAppointments(entries, clients, professionals, services, day6, AgendaViewMode.DAY, stJohns, day7First0000Ms - 60_000L)
        assertEquals(listOf("stjohns-2301-repeated"), day6Items.map { it.id })
        val day7Items = filterAgendaAppointments(entries, clients, professionals, services, day7, AgendaViewMode.DAY, stJohns, day7First0000Ms - 60_000L)
        assertEquals(listOf("stjohns-day7-first", "stjohns-day7-second"), day7Items.map { it.id })
    }

    private fun generateYearAppointments(count: Int): List<AppointmentEntity> {
        val random = Random(596)
        val yearStartMs = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli()
        val yearEndMs = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val spanMs = yearEndMs - yearStartMs
        val boundaryDates = listOf(
            LocalDate.of(2025, 3, 8),
            LocalDate.of(2025, 3, 9),
            LocalDate.of(2025, 3, 10),
            LocalDate.of(2025, 11, 1),
            LocalDate.of(2025, 11, 2),
            LocalDate.of(2025, 11, 3),
        )
        val boundaryZones = listOf(
            ZoneId.of("America/Havana"),
            ZoneId.of("America/Sao_Paulo"),
            ZoneId.of("UTC"),
        )

        return List(count) { idx ->
            val startsAtMs = if (idx < 72) {
                val z = boundaryZones[idx % boundaryZones.size]
                val d = boundaryDates[(idx / boundaryZones.size) % boundaryDates.size]
                val dayStart = d.atStartOfDay(z).toInstant().toEpochMilli()
                val dayEnd = d.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli()
                when ((idx / (boundaryZones.size * boundaryDates.size)) % 4) {
                    0 -> dayStart
                    1 -> dayEnd - 1L
                    2 -> dayStart - 1L
                    else -> dayEnd - 10L * 60_000L
                }
            } else {
                yearStartMs + random.nextLong(spanMs)
            }
            val durationMin = 15L + random.nextLong(46L)
            val svc = services[idx % services.size]
            val pro = professionals[idx % professionals.size]
            val cli = clients[idx % clients.size]
            val status = if (idx % 7 == 0) APPOINTMENT_STATUS_CANCELLED else APPOINTMENT_STATUS_CONFIRMED
            AppointmentEntity(
                id = "yr-$idx",
                clientId = cli.id,
                professionalId = pro.id,
                serviceId = svc.id,
                startsAtEpochMs = startsAtMs,
                endsAtEpochMs = startsAtMs + durationMin * 60_000L,
                status = status,
                priceCents = if (idx % 5 == 0) 4100L else 0L,
                priceFrozen = idx % 11 == 0,
            )
        }
    }

    private fun assertEquivalentAcrossAllFunctions(
        appointments: List<AppointmentEntity>,
        date: LocalDate,
        nowTime: LocalTime,
        nowEpochMs: Long,
        zone: ZoneId,
        professionalFilterId: String?,
    ) {
        val actualToday = buildTodaySummary(
            appointments = appointments,
            services = services,
            clients = clients,
            professionals = professionals,
            today = date,
            now = nowTime,
            zone = zone,
            nowEpochMs = nowEpochMs,
        )
        val refToday = referenceBuildTodaySummary(
            appointments = appointments,
            today = date,
            now = nowTime,
            zone = zone,
            nowEpochMs = nowEpochMs,
        )
        assertEquals("buildTodaySummary mismatch for date=$date zone=$zone", refToday, actualToday)

        val weekStart = weekRange(date).first
        val actualStrip = buildAgendaWeekStrip(
            weekStart = weekStart,
            selectedDate = date,
            today = date,
            appointments = appointments,
            zone = zone,
            professionalFilterId = professionalFilterId,
            daysCount = 7,
        )
        val refStrip = referenceBuildAgendaWeekStrip(
            weekStart = weekStart,
            selectedDate = date,
            today = date,
            appointments = appointments,
            zone = zone,
            professionalFilterId = professionalFilterId,
            daysCount = 7,
        )
        assertEquals("buildAgendaWeekStrip mismatch for date=$date zone=$zone filter=$professionalFilterId", refStrip, actualStrip)

        for (mode in listOf(AgendaViewMode.DAY, AgendaViewMode.WEEK)) {
            val actualFiltered = filterAgendaAppointments(
                appointments = appointments,
                clients = clients,
                professionals = professionals,
                services = services,
                selectedDate = date,
                mode = mode,
                zone = zone,
                nowEpochMs = nowEpochMs,
                professionalFilterId = professionalFilterId,
            )
            val refFiltered = referenceFilterAgendaAppointments(
                appointments = appointments,
                selectedDate = date,
                mode = mode,
                zone = zone,
                nowEpochMs = nowEpochMs,
                professionalFilterId = professionalFilterId,
            )
            assertEquals("filterAgendaAppointments mismatch for mode=$mode date=$date zone=$zone filter=$professionalFilterId", refFiltered, actualFiltered)
        }
    }

    private fun referenceBuildTodaySummary(
        appointments: List<AppointmentEntity>,
        today: LocalDate,
        now: LocalTime,
        zone: ZoneId,
        nowEpochMs: Long?,
    ): TodaySummary {
        val servicesById = services.associateBy { it.id }
        val clientsById = clients.associateBy { it.id }
        val professionalsById = professionals.associateBy { it.id }

        val dayEntries = appointments
            .mapNotNull { appointment ->
                val startZoned = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone)
                if (startZoned.toLocalDate() != today) return@mapNotNull null
                val endZoned = Instant.ofEpochMilli(appointment.endsAtEpochMs).atZone(zone)
                val service = servicesById[appointment.serviceId]
                val item = TodayAppointment(
                    appointmentId = appointment.id,
                    clientName = clientsById[appointment.clientId]?.name.orEmpty(),
                    serviceName = service?.name.orEmpty(),
                    professionalName = professionalsById[appointment.professionalId]?.name.orEmpty(),
                    startsAt = startZoned.toLocalTime(),
                    endsAt = endZoned.toLocalTime(),
                    status = appointment.status,
                )
                Triple(appointment, item, effectivePriceCents(appointment, service))
            }
            .sortedWith(compareBy({ it.first.startsAtEpochMs }, { it.first.id }))

        val activeEntries = dayEntries.filter { !it.second.isCancelled }
        val effectiveNowEpochMs = nowEpochMs ?: today.atTime(now).atZone(zone).toInstant().toEpochMilli()
        val nextAppointment = activeEntries
            .firstOrNull { it.first.startsAtEpochMs >= effectiveNowEpochMs }
            ?.second
        var total = 0L
        for (entry in activeEntries) {
            total = try {
                Math.addExact(total, entry.third.coerceAtLeast(0L))
            } catch (_: ArithmeticException) {
                Long.MAX_VALUE
            }
            if (total == Long.MAX_VALUE) break
        }
        return TodaySummary(
            date = today,
            totalAppointments = activeEntries.size,
            nextAppointment = nextAppointment,
            appointments = dayEntries.map { it.second },
            expectedRevenueCents = total,
        )
    }

    private fun referenceBuildAgendaWeekStrip(
        weekStart: LocalDate,
        selectedDate: LocalDate,
        today: LocalDate,
        appointments: List<AppointmentEntity>,
        zone: ZoneId,
        professionalFilterId: String?,
        daysCount: Int,
    ): List<AgendaDayChip> {
        if (daysCount <= 0) return emptyList()
        val endExclusive = weekStart.plusDays(daysCount.toLong())
        val filter = professionalFilterId?.takeIf { it.isNotBlank() }

        val datesWithConfirmed = appointments.asSequence()
            .filter { it.status == STATUS_CONFIRMED && (filter == null || it.professionalId == filter) }
            .map { Instant.ofEpochMilli(it.startsAtEpochMs).atZone(zone).toLocalDate() }
            .filter { !it.isBefore(weekStart) && it.isBefore(endExclusive) }
            .toSet()

        return (0 until daysCount).map { offset ->
            val date = weekStart.plusDays(offset.toLong())
            AgendaDayChip(
                date = date,
                weekdayInitial = weekdayInitialPtBr(date.dayOfWeek),
                weekdayShort = weekdayShortPtBr(date.dayOfWeek),
                dayOfMonth = date.dayOfMonth,
                isSelected = date == selectedDate,
                isToday = date == today,
                isPast = date.isBefore(today),
                hasAppointments = date in datesWithConfirmed,
            )
        }
    }

    private fun referenceFilterAgendaAppointments(
        appointments: List<AppointmentEntity>,
        selectedDate: LocalDate,
        mode: AgendaViewMode,
        zone: ZoneId,
        nowEpochMs: Long,
        professionalFilterId: String?,
    ): List<AgendaAppointmentItem> {
        val (startDate, endDate) = when (mode) {
            AgendaViewMode.DAY -> selectedDate to selectedDate
            AgendaViewMode.WEEK -> weekRange(selectedDate)
        }
        val filter = professionalFilterId?.takeIf { it.isNotBlank() }
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val clientsById = clients.associateBy { it.id }
        val professionalsById = professionals.associateBy { it.id }
        val servicesById = services.associateBy { it.id }

        val matching = appointments
            .filter { filter == null || it.professionalId == filter }
            .mapNotNull { appointment ->
                val startZoned = Instant.ofEpochMilli(appointment.startsAtEpochMs).atZone(zone)
                val date = startZoned.toLocalDate()
                if (date.isBefore(startDate) || date.isAfter(endDate)) return@mapNotNull null
                val endZoned = Instant.ofEpochMilli(appointment.endsAtEpochMs).atZone(zone)
                val service = servicesById[appointment.serviceId]
                val durationMinutes = ((appointment.endsAtEpochMs - appointment.startsAtEpochMs) / 60_000L)
                    .coerceIn(1L, Int.MAX_VALUE.toLong())
                    .toInt()
                val isCancelled = appointment.status != STATUS_CONFIRMED
                val isPast = !isCancelled && appointment.endsAtEpochMs <= nowEpochMs
                AgendaAppointmentItem(
                    id = appointment.id,
                    date = date,
                    startsAt = startZoned.toLocalTime(),
                    endsAt = endZoned.toLocalTime(),
                    startsAtEpochMs = appointment.startsAtEpochMs,
                    endsAtEpochMs = appointment.endsAtEpochMs,
                    durationMinutes = durationMinutes,
                    clientName = safeDisplayName(clientsById[appointment.clientId]?.name, DEFAULT_CLIENT_NAME),
                    serviceName = safeDisplayName(service?.name, DEFAULT_SERVICE_NAME),
                    professionalName = safeDisplayName(professionalsById[appointment.professionalId]?.name, DEFAULT_PROFESSIONAL_NAME),
                    priceCents = if (service != null || appointment.priceFrozen || appointment.priceCents > 0L) {
                        effectivePriceCents(appointment, service)
                    } else {
                        null
                    },
                    isCancelled = isCancelled,
                    isPast = isPast,
                    isNextUp = false,
                    professionalId = appointment.professionalId,
                )
            }
            .sortedWith(compareBy<AgendaAppointmentItem>({ it.startsAtEpochMs }, { it.id }))

        val nextUpId = matching.firstOrNull { !it.isCancelled && it.date == today && it.endsAtEpochMs > nowEpochMs }?.id
        return if (nextUpId == null) {
            matching
        } else {
            matching.map { if (it.id == nextUpId) it.copy(isNextUp = true) else it }
        }
    }
}
