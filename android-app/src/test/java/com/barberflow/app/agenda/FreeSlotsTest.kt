package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class FreeSlotsTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val wednesday = LocalDate.of(2026, 12, 16)
    private val joao = "pro-joao"
    private val lucas = "pro-lucas"
    private val thirtyMin = 30 * 60_000L
    private val fortyFiveMin = 45 * 60_000L
    private val sixtyMin = 60 * 60_000L

    private fun epochMs(
        time: LocalTime,
        date: LocalDate = wednesday,
        targetZone: ZoneId = zone,
    ): Long = LocalDateTime.of(date, time).atZone(targetZone).toInstant().toEpochMilli()

    private fun hours(
        id: String,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        dayOfWeek: Int = wednesday.dayOfWeek.value,
        professionalId: String = joao,
    ) = WorkingHoursEntity(
        id = id,
        professionalId = professionalId,
        dayOfWeek = dayOfWeek,
        startMinute = startHour * 60 + startMinute,
        endMinute = endHour * 60 + endMinute,
    )

    private fun block(
        id: String,
        start: LocalTime,
        end: LocalTime,
        date: LocalDate = wednesday,
        professionalId: String = joao,
        targetZone: ZoneId = zone,
    ) = TimeBlockEntity(
        id = id,
        professionalId = professionalId,
        startsAtEpochMs = epochMs(start, date, targetZone),
        endsAtEpochMs = epochMs(end, date, targetZone),
        reason = "Bloqueio",
    )

    private fun appointment(
        id: String,
        start: LocalTime,
        end: LocalTime,
        status: String = "CONFIRMED",
        date: LocalDate = wednesday,
        professionalId: String = joao,
        targetZone: ZoneId = zone,
    ) = AppointmentEntity(
        id = id,
        clientId = "cli-1",
        professionalId = professionalId,
        serviceId = "svc-1",
        startsAtEpochMs = epochMs(start, date, targetZone),
        endsAtEpochMs = epochMs(end, date, targetZone),
        status = status,
    )

    @Test
    fun `day without working hours returns empty`() {
        assertEquals(3, wednesday.dayOfWeek.value)
        val noHours = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = emptyList(),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertTrue(noHours.isEmpty())

        val onlyOtherWeekdays = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(
                hours("tue", 9, 0, 18, 0, dayOfWeek = 2),
                hours("thu", 9, 0, 18, 0, dayOfWeek = 4),
            ),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertTrue(onlyOtherWeekdays.isEmpty())
    }

    @Test
    fun `simple working hours generates all slots stepping by duration without capping at ten`() {
        val thirtyMinSlots = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 15, 0)),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 30),
                LocalTime.of(10, 0),
                LocalTime.of(10, 30),
                LocalTime.of(11, 0),
                LocalTime.of(11, 30),
                LocalTime.of(12, 0),
                LocalTime.of(12, 30),
                LocalTime.of(13, 0),
                LocalTime.of(13, 30),
                LocalTime.of(14, 0),
                LocalTime.of(14, 30),
            ),
            thirtyMinSlots,
        )

        val fortyFiveMinSlots = freeSlots(
            date = wednesday,
            durationMs = fortyFiveMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 12, 0)),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 45),
                LocalTime.of(10, 30),
                LocalTime.of(11, 15),
            ),
            fortyFiveMinSlots,
        )
    }

    @Test
    fun `confirmed appointment occupies overlapping slots while adjacent slots stay free`() {
        val slots = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 12, 0)),
            blocks = emptyList(),
            appointments = listOf(
                appointment("exact", LocalTime.of(9, 30), LocalTime.of(10, 0)),
                appointment("partial", LocalTime.of(10, 45), LocalTime.of(11, 15)),
            ),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(10, 0),
                LocalTime.of(11, 15),
                LocalTime.of(11, 30),
            ),
            slots,
        )
    }

    @Test
    fun `cancelled appointment does not occupy slot`() {
        val slots = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 11, 0)),
            blocks = emptyList(),
            appointments = listOf(
                appointment("cancelled", LocalTime.of(9, 30), LocalTime.of(10, 0), status = "CANCELLED"),
                appointment("other-status", LocalTime.of(10, 0), LocalTime.of(10, 30), status = "OTHER"),
            ),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 30),
                LocalTime.of(10, 0),
                LocalTime.of(10, 30),
            ),
            slots,
        )
    }

    @Test
    fun `full day time block removes all slots`() {
        val fullDay = TimeBlockEntity(
            id = "day-off",
            professionalId = joao,
            startsAtEpochMs = wednesday.atStartOfDay(zone).toInstant().toEpochMilli(),
            endsAtEpochMs = wednesday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            reason = "Folga",
        )
        val slots = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 18, 0)),
            blocks = listOf(fullDay),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertTrue(slots.isEmpty())
    }

    @Test
    fun `partial time block removes only overlapping slots and keeps adjacent slots free`() {
        val slots = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 12, 0)),
            blocks = listOf(
                block("exact", LocalTime.of(9, 30), LocalTime.of(10, 0)),
                block("partial", LocalTime.of(10, 45), LocalTime.of(11, 15)),
            ),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(10, 0),
                LocalTime.of(11, 15),
                LocalTime.of(11, 30),
            ),
            slots,
        )
    }

    @Test
    fun `service that does not fit before end of working hours is excluded`() {
        val partialTail = freeSlots(
            date = wednesday,
            durationMs = fortyFiveMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("wed", 9, 0, 11, 0)),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(listOf(LocalTime.of(9, 0), LocalTime.of(9, 45)), partialTail)

        val windowTooShort = freeSlots(
            date = wednesday,
            durationMs = fortyFiveMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("short", 9, 0, 9, 30)),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertTrue(windowTooShort.isEmpty())

        val exactFit = freeSlots(
            date = wednesday,
            durationMs = fortyFiveMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("exact", 9, 0, 9, 45)),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(listOf(LocalTime.of(9, 0)), exactFit)
    }

    @Test
    fun `past and current slots of today are excluded strictly after now`() {
        val window = listOf(hours("wed", 9, 0, 11, 0))
        val atExactSlot = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(9, 30)),
            zone = zone,
            workingHours = window,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(listOf(LocalTime.of(10, 0), LocalTime.of(10, 30)), atExactSlot)

        val oneMsBeforeSlot = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(9, 30)) - 1L,
            zone = zone,
            workingHours = window,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(LocalTime.of(9, 30), LocalTime.of(10, 0), LocalTime.of(10, 30)),
            oneMsBeforeSlot,
        )

        val afterClosing = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(11, 0)),
            zone = zone,
            workingHours = window,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertTrue(afterClosing.isEmpty())
    }

    @Test
    fun `two working hour intervals on the same day are merged in order`() {
        val slots = freeSlots(
            date = wednesday,
            durationMs = sixtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(
                hours("afternoon", 13, 30, 16, 0),
                hours("morning", 9, 0, 11, 30),
            ),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(10, 0),
                LocalTime.of(13, 30),
                LocalTime.of(14, 30),
            ),
            slots,
        )
    }

    @Test
    fun `other professional hours blocks and appointments do not interfere`() {
        val lucasFullDay = TimeBlockEntity(
            id = "lucas-off",
            professionalId = lucas,
            startsAtEpochMs = wednesday.atStartOfDay(zone).toInstant().toEpochMilli(),
            endsAtEpochMs = wednesday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            reason = "Folga Lucas",
        )
        val slots = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(
                hours("joao-am", 9, 0, 11, 0, professionalId = joao),
                hours("lucas-pm", 14, 0, 16, 0, professionalId = lucas),
            ),
            blocks = listOf(lucasFullDay),
            appointments = listOf(
                appointment("lucas-booked", LocalTime.of(9, 0), LocalTime.of(11, 0), professionalId = lucas),
            ),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 30),
                LocalTime.of(10, 0),
                LocalTime.of(10, 30),
            ),
            slots,
        )
    }

    @Test
    fun `timezone rollover respects business zone across midnight`() {
        // 2026-12-17T01:00:00Z corresponde a 2026-12-16 22:00 em America/Sao_Paulo (UTC-3),
        // mas ja e 2026-12-17 01:00 em UTC.
        val lateNow = Instant.parse("2026-12-17T01:00:00Z").toEpochMilli()
        val bookedAt2230Sp = AppointmentEntity(
            id = "late-booked",
            clientId = "cli-1",
            professionalId = joao,
            serviceId = "svc-1",
            startsAtEpochMs = Instant.parse("2026-12-17T01:30:00Z").toEpochMilli(),
            endsAtEpochMs = Instant.parse("2026-12-17T02:00:00Z").toEpochMilli(),
            status = "CONFIRMED",
        )
        val lateHours = listOf(hours("late", 22, 0, 23, 30))

        val inSaoPaulo = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = lateNow,
            zone = zone,
            workingHours = lateHours,
            blocks = emptyList(),
            appointments = listOf(bookedAt2230Sp),
            professionalId = joao,
        )
        assertEquals(listOf(LocalTime.of(23, 0)), inSaoPaulo)

        val inUtcAfterMidnight = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = lateNow,
            zone = ZoneId.of("UTC"),
            workingHours = lateHours,
            blocks = emptyList(),
            appointments = listOf(bookedAt2230Sp),
            professionalId = joao,
        )
        assertTrue(inUtcAfterMidnight.isEmpty())

        // 2026-12-16T01:00:00Z ainda e 2026-12-15 22:00 em Sao Paulo, mas ja e 2026-12-16 01:00 em UTC.
        val earlyNow = Instant.parse("2026-12-16T01:00:00Z").toEpochMilli()
        val earlyHours = listOf(hours("early", 0, 0, 2, 0))

        val earlyInSaoPaulo = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = earlyNow,
            zone = zone,
            workingHours = earlyHours,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(0, 0),
                LocalTime.of(0, 30),
                LocalTime.of(1, 0),
                LocalTime.of(1, 30),
            ),
            earlyInSaoPaulo,
        )

        val earlyInUtc = freeSlots(
            date = wednesday,
            durationMs = thirtyMin,
            nowEpochMs = earlyNow,
            zone = ZoneId.of("UTC"),
            workingHours = earlyHours,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(listOf(LocalTime.of(1, 30)), earlyInUtc)
    }

    @Test
    fun `non positive duration returns empty`() {
        val window = listOf(hours("wed", 9, 0, 12, 0))
        assertTrue(
            freeSlots(
                date = wednesday,
                durationMs = 0L,
                nowEpochMs = epochMs(LocalTime.of(8, 0)),
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ).isEmpty(),
        )
        assertTrue(
            freeSlots(
                date = wednesday,
                durationMs = -thirtyMin,
                nowEpochMs = epochMs(LocalTime.of(8, 0)),
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ).isEmpty(),
        )
    }

    @Test
    fun `contiguous and overlapping working hour windows merge across the seam for the same barber and day`() {
        val fortyMin = 40 * 60_000L
        val contiguousSlots = freeSlots(
            date = wednesday,
            durationMs = fortyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(
                hours("afternoon", 12, 0, 18, 0),
                hours("morning", 9, 0, 12, 0),
            ),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 40),
                LocalTime.of(10, 20),
                LocalTime.of(11, 0),
                LocalTime.of(11, 40),
                LocalTime.of(12, 20),
                LocalTime.of(13, 0),
                LocalTime.of(13, 40),
                LocalTime.of(14, 20),
                LocalTime.of(15, 0),
                LocalTime.of(15, 40),
                LocalTime.of(16, 20),
                LocalTime.of(17, 0),
            ),
            contiguousSlots,
        )

        val overlappingSlots = freeSlots(
            date = wednesday,
            durationMs = fortyFiveMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(
                hours("early", 9, 0, 13, 0),
                hours("late", 12, 0, 15, 0),
            ),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 45),
                LocalTime.of(10, 30),
                LocalTime.of(11, 15),
                LocalTime.of(12, 0),
                LocalTime.of(12, 45),
                LocalTime.of(13, 30),
                LocalTime.of(14, 15),
            ),
            overlappingSlots,
        )

        val isolatedFromOtherBarberAndDay = freeSlots(
            date = wednesday,
            durationMs = fortyMin,
            nowEpochMs = epochMs(LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(
                hours("joao-am", 9, 0, 12, 0, professionalId = joao),
                hours("lucas-pm", 12, 0, 18, 0, professionalId = lucas),
                hours("joao-thu-pm", 12, 0, 18, 0, dayOfWeek = 4, professionalId = joao),
            ),
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        assertEquals(
            listOf(
                LocalTime.of(9, 0),
                LocalTime.of(9, 40),
                LocalTime.of(10, 20),
                LocalTime.of(11, 0),
            ),
            isolatedFromOtherBarberAndDay,
        )
    }

    @Test
    fun `index and freeSlots with 15000 old appointments match future only and honor cross-boundary booking`() {
        val professionals = listOf(joao, lucas)
        val workingHours = buildList {
            for (dow in 1..7) {
                add(hours("joao-$dow", 9, 0, 12, 0, dayOfWeek = dow, professionalId = joao))
                add(hours("lucas-$dow", 10, 0, 13, 0, dayOfWeek = dow, professionalId = lucas))
            }
        }
        val thursday = wednesday.plusDays(1)
        val blocks = listOf(
            TimeBlockEntity(
                id = "joao-full-day-thu",
                professionalId = joao,
                startsAtEpochMs = thursday.atStartOfDay(zone).toInstant().toEpochMilli(),
                endsAtEpochMs = thursday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                reason = "Folga",
            ),
            block("lucas-partial-wed", LocalTime.of(10, 30), LocalTime.of(11, 30), wednesday, lucas),
        )
        val futureAppointments = listOf(
            // Começa 3 dias antes de wednesday e termina dentro da janela de wednesday (09:45): bloqueia 09:00 e 09:30.
            AppointmentEntity(
                id = "cross-start",
                clientId = "cli-1",
                professionalId = joao,
                serviceId = "svc-1",
                startsAtEpochMs = epochMs(LocalTime.of(18, 0), wednesday.minusDays(3)),
                endsAtEpochMs = epochMs(LocalTime.of(9, 45), wednesday),
                status = "CONFIRMED",
            ),
            appointment("joao-cancelled", LocalTime.of(10, 0), LocalTime.of(10, 30), status = "CANCELLED", date = wednesday, professionalId = joao),
            appointment("joao-confirmed", LocalTime.of(11, 0), LocalTime.of(11, 30), status = "CONFIRMED", date = wednesday, professionalId = joao),
            appointment("lucas-confirmed", LocalTime.of(12, 0), LocalTime.of(12, 30), status = "CONFIRMED", date = thursday, professionalId = lucas),
        )
        val baseOld = epochMs(LocalTime.of(8, 0), wednesday.minusDays(730))
        val oldAppointments = List(15_000) { i ->
            val start = baseOld + i * thirtyMin
            AppointmentEntity(
                id = "old-$i",
                clientId = "cli-old",
                professionalId = professionals[i % professionals.size],
                serviceId = "svc-1",
                startsAtEpochMs = start,
                endsAtEpochMs = start + thirtyMin,
                status = if (i % 10 == 0) "CANCELLED" else "CONFIRMED",
            )
        }
        val now = epochMs(LocalTime.of(8, 0), wednesday)
        val futureIndex = FreeSlotsIndex(workingHours, blocks, futureAppointments)
        val historyIndex = FreeSlotsIndex(workingHours, blocks, oldAppointments + futureAppointments)

        for (offset in 0L..6L) {
            val day = wednesday.plusDays(offset)
            for (pid in professionals) {
                val expected = futureIndex.freeSlots(day, thirtyMin, now, zone, pid)
                assertEquals("historyIndex $day $pid", expected, historyIndex.freeSlots(day, thirtyMin, now, zone, pid))
                assertEquals(
                    "top-level freeSlots $day $pid",
                    expected,
                    freeSlots(day, thirtyMin, now, zone, workingHours, blocks, oldAppointments + futureAppointments, pid),
                )
                assertEquals("hasAnyFreeSlot $day $pid", expected.isNotEmpty(), historyIndex.hasAnyFreeSlot(day, thirtyMin, now, zone, pid))
            }
        }

        // Confirma explicitamente o bloqueio de 09:00 e 09:30 pelo agendamento que começou 3 dias antes.
        assertEquals(
            listOf(LocalTime.of(9, 45), LocalTime.of(10, 0), LocalTime.of(10, 30), LocalTime.of(11, 30)),
            historyIndex.freeSlots(wednesday, thirtyMin, now, zone, joao),
        )
        // Folga de dia inteiro esconde quinta-feira de João.
        assertFalse(historyIndex.hasAnyFreeSlot(thursday, thirtyMin, now, zone, joao))
    }

    @Test
    fun `hasAnyFreeSlot respects excludedStartEpochMs and ambiguous DST hours`() {
        val singleSlotHours = listOf(hours("wed-one", 10, 0, 10, 30))
        val index = FreeSlotsIndex(singleSlotHours, emptyList(), emptyList())
        val now = epochMs(LocalTime.of(8, 0))
        val tenAm = epochMs(LocalTime.of(10, 0))

        assertTrue(index.hasAnyFreeSlot(wednesday, thirtyMin, now, zone, joao, excludedStartEpochMs = null))
        assertFalse(index.hasAnyFreeSlot(wednesday, thirtyMin, now, zone, joao, excludedStartEpochMs = tenAm))

        val twoSlotsIndex = FreeSlotsIndex(listOf(hours("wed-two", 10, 0, 11, 0)), emptyList(), emptyList())
        assertTrue(twoSlotsIndex.hasAnyFreeSlot(wednesday, thirtyMin, now, zone, joao, excludedStartEpochMs = tenAm))
        assertEquals(
            listOf(LocalTime.of(10, 30)),
            twoSlotsIndex.freeSlots(wednesday, thirtyMin, now, zone, joao, excludedStartEpochMs = tenAm),
        )

        // Em 2026-11-01 em America/New_York, 01:00 e 01:30 são ambíguos (fall-back DST).
        val ny = ZoneId.of("America/New_York")
        val dstDate = LocalDate.of(2026, 11, 1)
        val dstNow = LocalDateTime.of(dstDate, LocalTime.of(0, 0)).atZone(ny).toInstant().toEpochMilli()
        val onlyAmbiguous = FreeSlotsIndex(
            listOf(hours("ny-amb", 1, 0, 2, 0, dayOfWeek = dstDate.dayOfWeek.value)),
            emptyList(),
            emptyList(),
        )
        assertFalse(onlyAmbiguous.hasAnyFreeSlot(dstDate, thirtyMin, dstNow, ny, joao))
        assertTrue(onlyAmbiguous.freeSlots(dstDate, thirtyMin, dstNow, ny, joao).isEmpty())
    }

    @Test
    fun `overnight contiguous shift includes 23_30 for 45 min without leaking into next day`() {
        val thursday = wednesday.plusDays(1)
        val overnightHours = listOf(
            hours("wed-late", 22, 0, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-early", 0, 0, 2, 0, dayOfWeek = thursday.dayOfWeek.value),
            // Expediente de outro profissional em D+1 não pode estender João.
            hours("lucas-early", 0, 0, 2, 0, dayOfWeek = thursday.dayOfWeek.value, professionalId = lucas),
        )
        val now = epochMs(LocalTime.of(20, 0), wednesday)
        val expected = listOf(
            LocalTime.of(22, 0),
            LocalTime.of(22, 45),
            LocalTime.of(23, 30),
        )

        val directSlots = freeSlots(
            date = wednesday,
            durationMs = fortyFiveMin,
            nowEpochMs = now,
            zone = zone,
            workingHours = overnightHours,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = joao,
        )
        val index = FreeSlotsIndex(overnightHours, emptyList(), emptyList())
        assertEquals(expected, directSlots)
        assertEquals(expected, index.freeSlots(wednesday, fortyFiveMin, now, zone, joao))
        assertTrue(index.hasAnyFreeSlot(wednesday, fortyFiveMin, now, zone, joao))
        assertFalse(directSlots.contains(LocalTime.of(0, 15)))
        assertFalse(directSlots.contains(LocalTime.of(1, 0)))

        // Sem expediente em D+1, 23:30 (45 min) não cabe em 22:00-24:00.
        val onlyDayD = listOf(
            hours("wed-late", 22, 0, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("lucas-early", 0, 0, 2, 0, dayOfWeek = thursday.dayOfWeek.value, professionalId = lucas),
        )
        val noCross = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45))
        assertEquals(
            noCross,
            freeSlots(wednesday, fortyFiveMin, now, zone, onlyDayD, emptyList(), emptyList(), joao),
        )
        assertEquals(
            noCross,
            FreeSlotsIndex(onlyDayD, emptyList(), emptyList()).freeSlots(wednesday, fortyFiveMin, now, zone, joao),
        )
    }

    @Test
    fun `tight overnight shift 23_30 to 00_30 fits single 60 min slot and honors excludedStartEpochMs`() {
        val thursday = wednesday.plusDays(1)
        val tightHours = listOf(
            hours("wed-tail", 23, 30, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-head", 0, 0, 0, 30, dayOfWeek = thursday.dayOfWeek.value),
        )
        val now = epochMs(LocalTime.of(22, 0), wednesday)
        val slotStart = epochMs(LocalTime.of(23, 30), wednesday)
        val index = FreeSlotsIndex(tightHours, emptyList(), emptyList())

        assertEquals(
            listOf(LocalTime.of(23, 30)),
            freeSlots(wednesday, sixtyMin, now, zone, tightHours, emptyList(), emptyList(), joao),
        )
        assertEquals(
            listOf(LocalTime.of(23, 30)),
            index.freeSlots(wednesday, sixtyMin, now, zone, joao),
        )
        assertTrue(index.hasAnyFreeSlot(wednesday, sixtyMin, now, zone, joao))
        assertTrue(index.freeSlots(wednesday, sixtyMin, now, zone, joao, excludedStartEpochMs = slotStart).isEmpty())
        assertFalse(index.hasAnyFreeSlot(wednesday, sixtyMin, now, zone, joao, excludedStartEpochMs = slotStart))
    }

    @Test
    fun `overnight block or confirmed appointment in next day removes 23_30 while cancelled does not`() {
        val thursday = wednesday.plusDays(1)
        val overnightHours = listOf(
            hours("wed-late", 22, 0, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-early", 0, 0, 2, 0, dayOfWeek = thursday.dayOfWeek.value),
        )
        val tightHours = listOf(
            hours("wed-tail", 23, 30, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-head", 0, 0, 0, 30, dayOfWeek = thursday.dayOfWeek.value),
        )
        val now = epochMs(LocalTime.of(20, 0), wednesday)

        val block0000 = listOf(block("thu-blk", LocalTime.of(0, 0), LocalTime.of(0, 30), date = thursday))
        val expectedWithout2330 = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45))
        assertEquals(
            expectedWithout2330,
            freeSlots(wednesday, fortyFiveMin, now, zone, overnightHours, block0000, emptyList(), joao),
        )
        assertEquals(
            expectedWithout2330,
            FreeSlotsIndex(overnightHours, block0000, emptyList()).freeSlots(wednesday, fortyFiveMin, now, zone, joao),
        )

        val confirmed0000 = listOf(appointment("thu-conf", LocalTime.of(0, 0), LocalTime.of(0, 30), date = thursday))
        assertEquals(
            expectedWithout2330,
            freeSlots(wednesday, fortyFiveMin, now, zone, overnightHours, emptyList(), confirmed0000, joao),
        )
        assertEquals(
            expectedWithout2330,
            FreeSlotsIndex(overnightHours, emptyList(), confirmed0000).freeSlots(wednesday, fortyFiveMin, now, zone, joao),
        )

        val cancelled0000 = listOf(
            appointment("thu-canc", LocalTime.of(0, 0), LocalTime.of(0, 30), status = "CANCELLED", date = thursday),
        )
        val fullList = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45), LocalTime.of(23, 30))
        assertEquals(
            fullList,
            freeSlots(wednesday, fortyFiveMin, now, zone, overnightHours, emptyList(), cancelled0000, joao),
        )
        assertEquals(
            fullList,
            FreeSlotsIndex(overnightHours, emptyList(), cancelled0000).freeSlots(wednesday, fortyFiveMin, now, zone, joao),
        )

        // Bloqueio/agendamento 00:15-01:00 em D+1 não toca 23:30-00:15 (adjacente), mas remove 23:30-00:30.
        val block0015 = listOf(block("thu-blk-15", LocalTime.of(0, 15), LocalTime.of(1, 0), date = thursday))
        val confirmed0015 = listOf(appointment("thu-conf-15", LocalTime.of(0, 15), LocalTime.of(1, 0), date = thursday))
        val cancelled0015 = listOf(
            appointment("thu-canc-15", LocalTime.of(0, 15), LocalTime.of(1, 0), status = "CANCELLED", date = thursday),
        )
        assertEquals(
            fullList,
            freeSlots(wednesday, fortyFiveMin, now, zone, overnightHours, emptyList(), confirmed0015, joao),
        )
        assertTrue(freeSlots(wednesday, sixtyMin, now, zone, tightHours, block0015, emptyList(), joao).isEmpty())
        assertFalse(FreeSlotsIndex(tightHours, block0015, emptyList()).hasAnyFreeSlot(wednesday, sixtyMin, now, zone, joao))
        assertTrue(freeSlots(wednesday, sixtyMin, now, zone, tightHours, emptyList(), confirmed0015, joao).isEmpty())
        assertFalse(FreeSlotsIndex(tightHours, emptyList(), confirmed0015).hasAnyFreeSlot(wednesday, sixtyMin, now, zone, joao))
        assertEquals(
            listOf(LocalTime.of(23, 30)),
            freeSlots(wednesday, sixtyMin, now, zone, tightHours, emptyList(), cancelled0015, joao),
        )
        assertTrue(FreeSlotsIndex(tightHours, emptyList(), cancelled0015).hasAnyFreeSlot(wednesday, sixtyMin, now, zone, joao))
    }

    @Test
    fun `overnight shift handles sunday to monday and new year rollover`() {
        val sunday = LocalDate.of(2026, 12, 20)
        val monday = LocalDate.of(2026, 12, 21)
        assertEquals(7, sunday.dayOfWeek.value)
        assertEquals(1, monday.dayOfWeek.value)
        val sunMonHours = listOf(
            hours("sun-late", 22, 0, 24, 0, dayOfWeek = 7),
            hours("mon-early", 0, 0, 2, 0, dayOfWeek = 1),
        )
        val sunNow = epochMs(LocalTime.of(21, 0), sunday)
        val expected = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45), LocalTime.of(23, 30))
        assertEquals(expected, freeSlots(sunday, fortyFiveMin, sunNow, zone, sunMonHours, emptyList(), emptyList(), joao))
        assertEquals(expected, FreeSlotsIndex(sunMonHours, emptyList(), emptyList()).freeSlots(sunday, fortyFiveMin, sunNow, zone, joao))

        val newYearsEve = LocalDate.of(2026, 12, 31)
        val newYearsDay = LocalDate.of(2027, 1, 1)
        assertEquals(4, newYearsEve.dayOfWeek.value)
        assertEquals(5, newYearsDay.dayOfWeek.value)
        val nyeHours = listOf(
            hours("nye-late", 23, 30, 24, 0, dayOfWeek = newYearsEve.dayOfWeek.value),
            hours("nyd-early", 0, 0, 0, 30, dayOfWeek = newYearsDay.dayOfWeek.value),
        )
        val nyeNow = epochMs(LocalTime.of(22, 0), newYearsEve)
        val nyeIndex = FreeSlotsIndex(nyeHours, emptyList(), emptyList())
        assertEquals(
            listOf(LocalTime.of(23, 30)),
            freeSlots(newYearsEve, sixtyMin, nyeNow, zone, nyeHours, emptyList(), emptyList(), joao),
        )
        assertEquals(listOf(LocalTime.of(23, 30)), nyeIndex.freeSlots(newYearsEve, sixtyMin, nyeNow, zone, joao))
        assertTrue(nyeIndex.hasAnyFreeSlot(newYearsEve, sixtyMin, nyeNow, zone, joao))
    }

    @Test
    fun `gap before or after midnight prevents merging overnight shifts`() {
        val thursday = wednesday.plusDays(1)
        val now = epochMs(LocalTime.of(20, 0), wednesday)

        val gapBeforeMidnight = listOf(
            hours("wed-2345", 22, 0, 23, 45, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-0000", 0, 0, 2, 0, dayOfWeek = thursday.dayOfWeek.value),
        )
        val gapAfterMidnight = listOf(
            hours("wed-2400", 22, 0, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-0015", 0, 15, 2, 0, dayOfWeek = thursday.dayOfWeek.value),
        )
        val noCross = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45))

        for (candidate in listOf(gapBeforeMidnight, gapAfterMidnight)) {
            assertEquals(noCross, freeSlots(wednesday, fortyFiveMin, now, zone, candidate, emptyList(), emptyList(), joao))
            assertEquals(noCross, FreeSlotsIndex(candidate, emptyList(), emptyList()).freeSlots(wednesday, fortyFiveMin, now, zone, joao))
        }

        val tightGapBefore = listOf(
            hours("wed-gap", 23, 30, 23, 45, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-0000", 0, 0, 2, 0, dayOfWeek = thursday.dayOfWeek.value),
        )
        val tightGapAfter = listOf(
            hours("wed-2400", 23, 30, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-0015", 0, 15, 2, 0, dayOfWeek = thursday.dayOfWeek.value),
        )
        for (candidate in listOf(tightGapBefore, tightGapAfter)) {
            assertTrue(freeSlots(wednesday, sixtyMin, now, zone, candidate, emptyList(), emptyList(), joao).isEmpty())
            assertFalse(FreeSlotsIndex(candidate, emptyList(), emptyList()).hasAnyFreeSlot(wednesday, sixtyMin, now, zone, joao))
        }
    }

    @Test
    fun `24_7 schedule stops at last start of day without leaking into next day`() {
        val thursday = wednesday.plusDays(1)
        val hours24x7 = listOf(
            hours("wed-all", 0, 0, 24, 0, dayOfWeek = wednesday.dayOfWeek.value),
            hours("thu-all", 0, 0, 24, 0, dayOfWeek = thursday.dayOfWeek.value),
        )
        val beforeDay = epochMs(LocalTime.of(23, 0), wednesday.minusDays(1))
        val index = FreeSlotsIndex(hours24x7, emptyList(), emptyList())

        val expected60 = (0..23).map { LocalTime.of(it, 0) }
        val slots60 = freeSlots(wednesday, sixtyMin, beforeDay, zone, hours24x7, emptyList(), emptyList(), joao)
        assertEquals(expected60, slots60)
        assertEquals(expected60, index.freeSlots(wednesday, sixtyMin, beforeDay, zone, joao))
        assertEquals(LocalTime.of(23, 0), slots60.last())

        val expected30 = (0..47).map { LocalTime.of(it / 2, (it % 2) * 30) }
        val slots30 = freeSlots(wednesday, thirtyMin, beforeDay, zone, hours24x7, emptyList(), emptyList(), joao)
        assertEquals(expected30, slots30)
        assertEquals(expected30, index.freeSlots(wednesday, thirtyMin, beforeDay, zone, joao))
        assertEquals(LocalTime.of(23, 30), slots30.last())

        val lateNow = epochMs(LocalTime.of(23, 15), wednesday)
        assertEquals(
            listOf(LocalTime.of(23, 30)),
            freeSlots(wednesday, thirtyMin, lateNow, zone, hours24x7, emptyList(), emptyList(), joao),
        )
        // 60 min às 23:15: a próxima meia hora (23:30) ainda é hoje e vai até 00:30.
        assertEquals(
            listOf(LocalTime.of(23, 30)),
            freeSlots(wednesday, sixtyMin, lateNow, zone, hours24x7, emptyList(), emptyList(), joao),
        )
        // Às 23:30 a próxima já seria 00:00 de amanhã.
        val lastNow = epochMs(LocalTime.of(23, 30), wednesday)
        assertTrue(freeSlots(wednesday, sixtyMin, lastNow, zone, hours24x7, emptyList(), emptyList(), joao).isEmpty())
        assertFalse(index.hasAnyFreeSlot(wednesday, sixtyMin, lastNow, zone, joao))
    }

    @Test
    fun `overnight shift preserves exact DST bounds on fall-back and spring-forward`() {
        val ny = ZoneId.of("America/New_York")
        val nyEve = LocalDate.of(2026, 10, 31)
        val nyFallBack = LocalDate.of(2026, 11, 1)
        val nyHours = listOf(
            hours("ny-late", 22, 0, 24, 0, dayOfWeek = nyEve.dayOfWeek.value),
            hours("ny-early", 0, 0, 2, 0, dayOfWeek = nyFallBack.dayOfWeek.value),
        )
        val nyRanges = mergedWorkingHourEpochRanges(nyHours, joao, nyEve, ny)
        assertEquals(1, nyRanges.size)
        val (nyFrom, nyUntil) = nyRanges.single()
        assertEquals(epochMs(LocalTime.of(22, 0), nyEve, ny), nyFrom)
        assertEquals(epochMs(LocalTime.of(2, 0), nyFallBack, ny), nyUntil)
        assertEquals(300 * 60_000L, nyUntil - nyFrom)
        assertEquals(
            listOf(LocalTime.of(22, 0), LocalTime.of(22, 45), LocalTime.of(23, 30)),
            freeSlots(nyEve, fortyFiveMin, epochMs(LocalTime.of(20, 0), nyEve, ny), ny, nyHours, emptyList(), emptyList(), joao),
        )

        val havana = ZoneId.of("America/Havana")
        val havEve = LocalDate.of(2026, 3, 7)
        val havSpringForward = LocalDate.of(2026, 3, 8)
        val havHours = listOf(
            hours("hav-late", 22, 0, 24, 0, dayOfWeek = havEve.dayOfWeek.value),
            hours("hav-early", 0, 0, 2, 0, dayOfWeek = havSpringForward.dayOfWeek.value),
        )
        val havRanges = mergedWorkingHourEpochRanges(havHours, joao, havEve, havana)
        assertEquals(1, havRanges.size)
        val (havFrom, havUntil) = havRanges.single()
        assertEquals(epochMs(LocalTime.of(22, 0), havEve, havana), havFrom)
        assertEquals(epochMs(LocalTime.of(2, 0), havSpringForward, havana), havUntil)
        assertEquals(180 * 60_000L, havUntil - havFrom)
        assertEquals(
            listOf(LocalTime.of(22, 0), LocalTime.of(22, 45), LocalTime.of(23, 30)),
            freeSlots(havEve, fortyFiveMin, epochMs(LocalTime.of(20, 0), havEve, havana), havana, havHours, emptyList(), emptyList(), joao),
        )
    }

    @Test
    fun `overnight shift in America Havana with skipped-only next-day window (0, 60) does not extend`() {
        val havana = ZoneId.of("America/Havana")
        val havEve = LocalDate.of(2026, 3, 7)
        val havSpringForward = LocalDate.of(2026, 3, 8)
        val havSkipHours = listOf(
            hours("hav-late", 22, 0, 24, 0, dayOfWeek = havEve.dayOfWeek.value),
            hours("hav-skip", 0, 0, 1, 0, dayOfWeek = havSpringForward.dayOfWeek.value),
        )
        val havSkipRanges = mergedWorkingHourEpochRanges(havSkipHours, joao, havEve, havana)
        assertEquals(1, havSkipRanges.size)
        val (skipFrom, skipUntil) = havSkipRanges.single()
        assertEquals(epochMs(LocalTime.of(22, 0), havEve, havana), skipFrom)
        assertEquals(havSpringForward.atStartOfDay(havana).toInstant().toEpochMilli(), skipUntil)
        assertEquals(epochMs(LocalTime.of(1, 0), havSpringForward, havana), skipUntil)
        assertEquals(120 * 60_000L, skipUntil - skipFrom)

        val beforeNight = epochMs(LocalTime.of(20, 0), havEve, havana)
        val expected = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45))
        assertEquals(expected, freeSlots(havEve, fortyFiveMin, beforeNight, havana, havSkipHours, emptyList(), emptyList(), joao))
        assertEquals(expected, FreeSlotsIndex(havSkipHours, emptyList(), emptyList()).freeSlots(havEve, fortyFiveMin, beforeNight, havana, joao))
    }
}