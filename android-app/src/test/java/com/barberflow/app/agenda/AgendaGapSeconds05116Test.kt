package com.barberflow.app.agenda

import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Regressões de `0.5.116` para segundos > 0 no início de lacunas de `buildDayTimeline` (`resolveGapBookingTime`).
 */
class AgendaGapSeconds05116Test {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val date = LocalDate.of(2026, 12, 16)
    private val pro = "pro-rafael"
    private val twentyMin = 20 * 60_000L

    private fun epochMs(time: LocalTime): Long =
        LocalDateTime.of(date, time).atZone(zone).toInstant().toEpochMilli()

    private fun workingHours() = listOf(
        WorkingHoursEntity("wh-1", pro, date.dayOfWeek.value, 9 * 60, 12 * 60),
    )

    @Test
    fun `buildDayTimeline with encaixe enabled rounds bookingTime up to next full minute when gap starts with seconds`() {
        val nowMs = epochMs(LocalTime.of(8, 0))
        val blocks = listOf(
            TimeBlockEntity("b-pre", pro, epochMs(LocalTime.of(9, 0)), epochMs(LocalTime.of(9, 35)) + 30_000L, "Antes"),
            TimeBlockEntity("b-post", pro, epochMs(LocalTime.of(9, 56)), epochMs(LocalTime.of(12, 0)), "Depois"),
        )

        val freeRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(twentyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = workingHours(),
            blocks = blocks,
            allAppointments = emptyList(),
            permitirEncaixe = true,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(1, freeRows.size)
        val row = freeRows.single()
        assertEquals(LocalTime.of(9, 35, 30), row.time)
        assertEquals(LocalTime.of(9, 56), row.endTime)
        assertEquals(LocalTime.of(9, 36), row.bookingTime)
        assertEquals(0, row.bookingTime!!.second)
        assertEquals(0, row.bookingTime!!.nano)
    }

    @Test
    fun `buildDayTimeline with encaixe enabled returns null bookingTime when rounding past seconds leaves less than shortest duration`() {
        val nowMs = epochMs(LocalTime.of(8, 0))
        val blocks = listOf(
            TimeBlockEntity("b-pre", pro, epochMs(LocalTime.of(9, 0)), epochMs(LocalTime.of(9, 35)) + 30_000L, "Antes"),
            TimeBlockEntity("b-post", pro, epochMs(LocalTime.of(9, 55)) + 30_000L, epochMs(LocalTime.of(12, 0)), "Depois"),
        )

        val freeRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(twentyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = workingHours(),
            blocks = blocks,
            allAppointments = emptyList(),
            permitirEncaixe = true,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(1, freeRows.size)
        val row = freeRows.single()
        assertEquals(LocalTime.of(9, 35, 30), row.time)
        assertEquals(LocalTime.of(9, 55, 30), row.endTime)
        assertNull(row.bookingTime)
    }

    @Test
    fun `buildDayTimeline with encaixe enabled keeps full-minute fallback bookingTime when no grid slot fits`() {
        val nowMs = epochMs(LocalTime.of(8, 0))
        // 20 min em 09:36..09:57: a grade (09:20, 09:40) e o fim arredondado (09:40) não cabem.
        val blocks = listOf(
            TimeBlockEntity("b-pre", pro, epochMs(LocalTime.of(9, 0)), epochMs(LocalTime.of(9, 36)), "Antes"),
            TimeBlockEntity("b-post", pro, epochMs(LocalTime.of(9, 57)), epochMs(LocalTime.of(12, 0)), "Depois"),
        )

        val freeRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(twentyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = workingHours(),
            blocks = blocks,
            allAppointments = emptyList(),
            permitirEncaixe = true,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(1, freeRows.size)
        val row = freeRows.single()
        assertEquals(LocalTime.of(9, 36), row.time)
        assertEquals(LocalTime.of(9, 57), row.endTime)
        assertEquals(LocalTime.of(9, 36), row.bookingTime)
        assertEquals(0, row.bookingTime!!.second)
        assertEquals(0, row.bookingTime!!.nano)
    }
}
