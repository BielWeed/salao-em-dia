package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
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
}