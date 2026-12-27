package com.barberflow.app.agenda

import com.barberflow.app.ScheduleInputException
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.scheduleBlockRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class DstGapsAndOverlaps0591Test {
    private val ny = ZoneId.of("America/New_York")
    private val havana = ZoneId.of("America/Havana")
    private val pro = "pro-dst"
    private val thirtyMin = 30 * 60_000L
    private val thirtyFiveMin = 35 * 60_000L
    private val fortyMin = 40 * 60_000L
    private val fortyFiveMin = 45 * 60_000L

    private fun ms(isoUtc: String): Long = Instant.parse(isoUtc).toEpochMilli()

    private fun wh(
        id: String,
        dayOfWeek: Int,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
    ) = WorkingHoursEntity(
        id = id,
        professionalId = pro,
        dayOfWeek = dayOfWeek,
        startMinute = startHour * 60 + startMinute,
        endMinute = endHour * 60 + endMinute,
    )

    @Test
    fun `NY 2026-03-08 end inside gap stops at transition instant and preserves post-gap pause`() {
        val date = LocalDate.of(2026, 3, 8)
        val dow = date.dayOfWeek.value
        val now = ms("2026-03-08T05:00:00Z") // 00:00 EST

        // Janela 01:00..02:30 termina no gap 02:00..02:59 -> recua para 07:00Z (fim de 01:59 EST), nunca abre 03:00.
        val endsInGap = listOf(wh("w1", dow, 1, 0, 2, 30))
        assertEquals(listOf(ms("2026-03-08T06:00:00Z") to ms("2026-03-08T07:00:00Z")), mergedWorkingHourEpochRanges(endsInGap, pro, date, ny))
        val expected = listOf(LocalTime.of(1, 0), LocalTime.of(1, 30))
        assertEquals(expected, freeSlots(date, thirtyMin, now, ny, endsInGap, emptyList(), emptyList(), pro))
        assertEquals(expected, FreeSlotsIndex(endsInGap, emptyList(), emptyList()).freeSlots(date, thirtyMin, now, ny, pro))
        assertEquals(EncaixeResultado.Ok, encaixeValido(date, LocalTime.of(1, 30), thirtyMin, now, ny, endsInGap, emptyList(), emptyList(), pro))
        assertEquals(EncaixeResultado.ForaDoExpediente, encaixeValido(date, LocalTime.of(1, 30), fortyFiveMin, now, ny, endsInGap, emptyList(), emptyList(), pro))
        assertEquals(EncaixeResultado.ForaDoExpediente, encaixeValido(date, LocalTime.of(3, 0), thirtyMin, now, ny, endsInGap, emptyList(), emptyList(), pro))

        // Pausa 02:45..03:30: sem correção 01:00..02:45 virava 01:00..03:45 e engolia a pausa inteira.
        val withPostGapPause = listOf(
            wh("w-am", dow, 1, 0, 2, 45),
            wh("w-pm", dow, 3, 30, 4, 0),
        )
        assertEquals(
            listOf(
                ms("2026-03-08T06:00:00Z") to ms("2026-03-08T07:00:00Z"),
                ms("2026-03-08T07:30:00Z") to ms("2026-03-08T08:00:00Z"),
            ),
            mergedWorkingHourEpochRanges(withPostGapPause, pro, date, ny),
        )
        assertEquals(
            listOf(LocalTime.of(1, 0), LocalTime.of(1, 30), LocalTime.of(3, 30)),
            freeSlots(date, thirtyMin, now, ny, withPostGapPause, emptyList(), emptyList(), pro),
        )
    }

    @Test
    fun `NY 2026-03-08 start inside gap advances to transition instant and gap-only windows are discarded`() {
        val date = LocalDate.of(2026, 3, 8)
        val dow = date.dayOfWeek.value
        val now = ms("2026-03-08T05:00:00Z")

        val startsInGap = listOf(wh("w-start", dow, 2, 30, 4, 0))
        assertEquals(listOf(ms("2026-03-08T07:00:00Z") to ms("2026-03-08T08:00:00Z")), mergedWorkingHourEpochRanges(startsInGap, pro, date, ny))
        assertEquals(
            listOf(LocalTime.of(3, 0), LocalTime.of(3, 30)),
            freeSlots(date, thirtyMin, now, ny, startsInGap, emptyList(), emptyList(), pro),
        )

        val booked0330 = listOf(
            AppointmentEntity("a-0330", "cli-1", pro, "svc-1", ms("2026-03-08T07:30:00Z"), ms("2026-03-08T08:00:00Z"), "CONFIRMED"),
        )
        assertEquals(
            listOf(LocalTime.of(3, 0)),
            freeSlots(date, thirtyMin, now, ny, startsInGap, emptyList(), booked0330, pro),
        )

        // Janelas totalmente dentro do gap viram vazias e são descartadas.
        for (gapOnly in listOf(listOf(wh("g1", dow, 2, 10, 2, 40)), listOf(wh("g2", dow, 2, 0, 3, 0)))) {
            assertTrue(mergedWorkingHourEpochRanges(gapOnly, pro, date, ny).isEmpty())
            assertTrue(freeSlots(date, thirtyMin, now, ny, gapOnly, emptyList(), emptyList(), pro).isEmpty())
            assertFalse(FreeSlotsIndex(gapOnly, emptyList(), emptyList()).hasAnyFreeSlot(date, thirtyMin, now, ny, pro))
        }

        // Pausa totalmente inexistente (02:15..02:45) se funde no instante da transição 07:00Z.
        val pauseInsideGap = listOf(wh("p1", dow, 1, 0, 2, 15), wh("p2", dow, 2, 45, 4, 0))
        assertEquals(
            listOf(ms("2026-03-08T06:00:00Z") to ms("2026-03-08T08:00:00Z")),
            mergedWorkingHourEpochRanges(pauseInsideGap, pro, date, ny),
        )
    }

    @Test
    fun `Havana 2026-03-08 overnight shift does not extend into gap and gap-only D windows are discarded`() {
        val eve = LocalDate.of(2026, 3, 7)
        val springDay = LocalDate.of(2026, 3, 8)
        val beforeNight = ms("2026-03-08T01:00:00Z") // 2026-03-07 20:00 CST

        // D 22:00..24:00 + D+1 00:00..00:30: sem correção extendedUntil virava 01:30 EDT (05:30Z) e abria 23:30.
        val overnightIntoGap = listOf(
            wh("hav-eve", eve.dayOfWeek.value, 22, 0, 24, 0),
            wh("hav-gap", springDay.dayOfWeek.value, 0, 0, 0, 30),
        )
        assertEquals(
            listOf(ms("2026-03-08T03:00:00Z") to ms("2026-03-08T05:00:00Z")),
            mergedWorkingHourEpochRanges(overnightIntoGap, pro, eve, havana),
        )
        val expectedNoCross = listOf(LocalTime.of(22, 0), LocalTime.of(22, 45))
        assertEquals(expectedNoCross, freeSlots(eve, fortyFiveMin, beforeNight, havana, overnightIntoGap, emptyList(), emptyList(), pro))
        assertEquals(expectedNoCross, FreeSlotsIndex(overnightIntoGap, emptyList(), emptyList()).freeSlots(eve, fortyFiveMin, beforeNight, havana, pro))
        assertEquals(EncaixeResultado.ForaDoExpediente, encaixeValido(eve, LocalTime.of(23, 30), fortyFiveMin, beforeNight, havana, overnightIntoGap, emptyList(), emptyList(), pro))

        // Controle: quando D+1 vai além do gap (00:00..01:30), a extensão até 01:30 EDT (05:30Z) continua funcionando.
        val overnightPastGap = listOf(
            wh("hav-eve", eve.dayOfWeek.value, 22, 0, 24, 0),
            wh("hav-past", springDay.dayOfWeek.value, 0, 0, 1, 30),
        )
        assertEquals(
            listOf(ms("2026-03-08T03:00:00Z") to ms("2026-03-08T05:30:00Z")),
            mergedWorkingHourEpochRanges(overnightPastGap, pro, eve, havana),
        )
        assertEquals(
            listOf(LocalTime.of(22, 0), LocalTime.of(22, 45), LocalTime.of(23, 30)),
            freeSlots(eve, fortyFiveMin, beforeNight, havana, overnightPastGap, emptyList(), emptyList(), pro),
        )

        // No próprio dia 2026-03-08 em Havana, 00:00..00:30 e 00:00..01:00 somem; 00:30..02:00 vira 01:00..02:00.
        assertTrue(mergedWorkingHourEpochRanges(listOf(wh("g1", springDay.dayOfWeek.value, 0, 0, 0, 30)), pro, springDay, havana).isEmpty())
        assertTrue(mergedWorkingHourEpochRanges(listOf(wh("g2", springDay.dayOfWeek.value, 0, 0, 1, 0)), pro, springDay, havana).isEmpty())
        val startInHavanaGap = listOf(wh("g3", springDay.dayOfWeek.value, 0, 30, 2, 0))
        assertEquals(
            listOf(ms("2026-03-08T05:00:00Z") to ms("2026-03-08T06:00:00Z")),
            mergedWorkingHourEpochRanges(startInHavanaGap, pro, springDay, havana),
        )
        assertEquals(
            listOf(LocalTime.of(1, 0), LocalTime.of(1, 30)),
            freeSlots(springDay, thirtyMin, beforeNight, havana, startInHavanaGap, emptyList(), emptyList(), pro),
        )
    }

    @Test
    fun `scheduleBlockRange clamps gap endpoints and rejects gap-only blocks on NY and Havana 2026-03-08`() {
        val nyDate = LocalDate.of(2026, 3, 8)
        for ((start, end) in listOf(130 to 160, 120 to 180)) {
            val error = assertThrows(ScheduleInputException::class.java) {
                scheduleBlockRange(nyDate, ny, allDay = false, start = start, end = end)
            }
            assertEquals("Horário indisponível nesse fuso.", error.message)
        }
        // 01:00..02:30 não alarga para 03:30 (para em 07:00Z); 02:30..04:00 cobre 03:00..04:00.
        assertEquals(ms("2026-03-08T06:00:00Z") to ms("2026-03-08T07:00:00Z"), scheduleBlockRange(nyDate, ny, false, 60, 150))
        assertEquals(ms("2026-03-08T07:00:00Z") to ms("2026-03-08T08:00:00Z"), scheduleBlockRange(nyDate, ny, false, 150, 240))
        assertEquals(ms("2026-03-08T06:00:00Z") to ms("2026-03-08T08:00:00Z"), scheduleBlockRange(nyDate, ny, false, 60, 240))

        val havDate = LocalDate.of(2026, 3, 8)
        for ((start, end) in listOf(0 to 30, 0 to 60)) {
            val error = assertThrows(ScheduleInputException::class.java) {
                scheduleBlockRange(havDate, havana, allDay = false, start = start, end = end)
            }
            assertEquals("Horário indisponível nesse fuso.", error.message)
        }
        assertEquals(ms("2026-03-08T05:00:00Z") to ms("2026-03-08T06:00:00Z"), scheduleBlockRange(havDate, havana, false, 30, 120))
        assertEquals(ms("2026-03-08T04:30:00Z") to ms("2026-03-08T05:00:00Z"), scheduleBlockRange(LocalDate.of(2026, 3, 7), havana, false, 23 * 60 + 30, 24 * 60))

        val nyAllDay = scheduleBlockRange(nyDate, ny, allDay = true, start = 0, end = 0)
        val havAllDay = scheduleBlockRange(havDate, havana, allDay = true, start = 0, end = 0)
        assertEquals(23L * 3_600_000L, nyAllDay.second - nyAllDay.first)
        assertEquals(23L * 3_600_000L, havAllDay.second - havAllDay.first)
    }

    @Test
    fun `scheduleBlockRange uses later offset for overlap end without widening exact boundary`() {
        val nyFallBack = LocalDate.of(2026, 11, 1)
        // 00:00..01:30 cobre tanto 01:00..01:30 EDT quanto a segunda ocorrência 01:00..01:30 EST (06:00Z..06:30Z).
        assertEquals(ms("2026-11-01T04:00:00Z") to ms("2026-11-01T06:30:00Z"), scheduleBlockRange(nyFallBack, ny, false, 0, 90))
        assertEquals(ms("2026-11-01T05:00:00Z") to ms("2026-11-01T06:30:00Z"), scheduleBlockRange(nyFallBack, ny, false, 60, 90))
        assertEquals(ms("2026-11-01T05:30:00Z") to ms("2026-11-01T07:00:00Z"), scheduleBlockRange(nyFallBack, ny, false, 90, 120))
        assertEquals(ms("2026-11-01T04:00:00Z") to ms("2026-11-01T07:00:00Z"), scheduleBlockRange(nyFallBack, ny, false, 0, 120))
        // Fronteira exata 00:00..01:00 (01:00 == dateTimeAfter) para em 05:00Z sem bloquear 01:00..01:59 EDT.
        assertEquals(ms("2026-11-01T04:00:00Z") to ms("2026-11-01T05:00:00Z"), scheduleBlockRange(nyFallBack, ny, false, 0, 60))

        // Mesmo comportamento em Havana (overlap 00:00..00:59 em 2025-11-02; Cuba cancelou o fall-back de 2026-11-01).
        val havFallBack = LocalDate.of(2025, 11, 2)
        assertEquals(ms("2025-11-02T04:00:00Z") to ms("2025-11-02T05:30:00Z"), scheduleBlockRange(havFallBack, havana, false, 0, 30))
        assertEquals(ms("2025-11-02T04:00:00Z") to ms("2025-11-02T06:00:00Z"), scheduleBlockRange(havFallBack, havana, false, 0, 60))
        assertEquals(ms("2025-11-02T03:00:00Z") to ms("2025-11-02T04:00:00Z"), scheduleBlockRange(LocalDate.of(2025, 11, 1), havana, false, 23 * 60, 24 * 60))
    }

    @Test
    fun `buildDayTimeline on NY 2026-11-01 resolves first unambiguous minute when gap starts in overlap without grid slot`() {
        val date = LocalDate.of(2026, 11, 1)
        val dow = date.dayOfWeek.value
        val now = ms("2026-11-01T03:00:00Z")

        // Caso 1: lacuna [01:15 EDT, 02:40 EST) com duração 40 min e sem slot de grade -> bookingTime deve ser 02:00.
        val wh40 = listOf(wh("ny-40", dow, 0, 0, 2, 40))
        val blocksEdt = listOf(TimeBlockEntity("b-edt", pro, ms("2026-11-01T04:00:00Z"), ms("2026-11-01T05:15:00Z"), "Ocupado"))
        val rowsEdt = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(fortyMin),
            nowEpochMs = now,
            zone = ny,
            workingHours = wh40,
            blocks = blocksEdt,
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(1, rowsEdt.size)
        val rowEdt = rowsEdt.single()
        assertEquals(LocalTime.of(1, 15), rowEdt.time)
        assertEquals(LocalTime.of(2, 40), rowEdt.endTime)
        assertEquals(ms("2026-11-01T05:15:00Z"), rowEdt.sortEpochMs)
        assertEquals(LocalTime.of(2, 0), rowEdt.bookingTime)
        assertNotNull(unambiguousEpochMs(date, rowEdt.bookingTime!!, ny))
        assertEquals(EncaixeResultado.Ok, encaixeValido(date, rowEdt.bookingTime!!, fortyMin, now, ny, wh40, blocksEdt, emptyList(), pro))

        // Caso 2: lacuna [01:15 EST, 02:35 EST) com duração 35 min e sem slot de grade -> bookingTime deve ser 02:00.
        val wh35 = listOf(wh("ny-35", dow, 0, 0, 2, 35))
        val blocksEst = listOf(TimeBlockEntity("b-est", pro, ms("2026-11-01T04:00:00Z"), ms("2026-11-01T06:15:00Z"), "Ocupado"))
        val rowsEst = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(thirtyFiveMin),
            nowEpochMs = now,
            zone = ny,
            workingHours = wh35,
            blocks = blocksEst,
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(1, rowsEst.size)
        val rowEst = rowsEst.single()
        assertEquals(LocalTime.of(1, 15), rowEst.time)
        assertEquals(LocalTime.of(2, 35), rowEst.endTime)
        assertEquals(ms("2026-11-01T06:15:00Z"), rowEst.sortEpochMs)
        assertEquals(LocalTime.of(2, 0), rowEst.bookingTime)
        assertEquals(EncaixeResultado.Ok, encaixeValido(date, rowEst.bookingTime!!, thirtyFiveMin, now, ny, wh35, blocksEst, emptyList(), pro))
    }

    @Test
    fun `buildDayTimeline on NY 2026-11-01 emits null bookingTime when no unambiguous start fits inside gap`() {
        val date = LocalDate.of(2026, 11, 1)
        val dow = date.dayOfWeek.value
        val now = ms("2026-11-01T03:00:00Z")

        // Lacuna inteira ambígua: [01:30 EDT, 01:00 EST) (30 min).
        val whFull = listOf(wh("ny-full", dow, 0, 0, 4, 0))
        val blocksAllAmb = listOf(
            TimeBlockEntity("b-pre", pro, ms("2026-11-01T04:00:00Z"), ms("2026-11-01T05:30:00Z"), "Antes"),
            TimeBlockEntity("b-post", pro, ms("2026-11-01T06:00:00Z"), ms("2026-11-01T09:00:00Z"), "Depois"),
        )
        val allAmbRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = now,
            zone = ny,
            workingHours = whFull,
            blocks = blocksAllAmb,
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(1, allAmbRows.size)
        assertEquals(LocalTime.of(1, 30), allAmbRows.single().time)
        assertEquals(LocalTime.of(1, 0), allAmbRows.single().endTime)
        assertEquals(ms("2026-11-01T05:30:00Z"), allAmbRows.single().sortEpochMs)
        assertNull(allAmbRows.single().bookingTime)
        assertTrue(
            buildDayTimeline(emptyList(), date, pro, listOf(thirtyMin), now, ny, whFull, blocksAllAmb, emptyList(), permitirEncaixe = false)
                .filterIsInstance<AgendaTimelineRow.FreeSlot>().isEmpty(),
        )

        // Lacuna [01:15 EST, 02:25 EST) com duração 30 min: 02:00 tem só 25 min livres -> bookingTime também é null.
        val whShortTail = listOf(wh("ny-short", dow, 0, 0, 2, 25))
        val blocksShortTail = listOf(TimeBlockEntity("b-est", pro, ms("2026-11-01T04:00:00Z"), ms("2026-11-01T06:15:00Z"), "Ocupado"))
        val shortTailRows = buildDayTimeline(
            dayAppointments = emptyList(),
            date = date,
            focusedProfessionalId = pro,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = now,
            zone = ny,
            workingHours = whShortTail,
            blocks = blocksShortTail,
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(1, shortTailRows.size)
        assertEquals(LocalTime.of(1, 15), shortTailRows.single().time)
        assertEquals(LocalTime.of(2, 25), shortTailRows.single().endTime)
        assertEquals(ms("2026-11-01T06:15:00Z"), shortTailRows.single().sortEpochMs)
        assertNull(shortTailRows.single().bookingTime)
        assertTrue(
            buildDayTimeline(emptyList(), date, pro, listOf(thirtyMin), now, ny, whShortTail, blocksShortTail, emptyList(), permitirEncaixe = false)
                .filterIsInstance<AgendaTimelineRow.FreeSlot>().isEmpty(),
        )
    }

    @Test
    fun `buildDayTimeline on NY 2026-11-01 preserves unambiguous start and existing grid slot controls`() {
        val date = LocalDate.of(2026, 11, 1)
        val dow = date.dayOfWeek.value
        val now = ms("2026-11-01T03:00:00Z")

        // Controle 1: início inequívoco (00:30 EDT) sem slot de grade (40 min em 00:30..01:10 EDT) mantém 00:30.
        val wh40 = listOf(wh("ny-40", dow, 0, 0, 2, 40))
        val blocksUnamb = listOf(
            TimeBlockEntity("b-a", pro, ms("2026-11-01T04:00:00Z"), ms("2026-11-01T04:30:00Z"), "Antes"),
            TimeBlockEntity("b-b", pro, ms("2026-11-01T05:10:00Z"), ms("2026-11-01T07:40:00Z"), "Depois"),
        )
        val unambRow = buildDayTimeline(emptyList(), date, pro, listOf(fortyMin), now, ny, wh40, blocksUnamb, emptyList())
            .filterIsInstance<AgendaTimelineRow.FreeSlot>()
            .single()
        assertEquals(LocalTime.of(0, 30), unambRow.time)
        assertEquals(LocalTime.of(0, 30), unambRow.bookingTime)
        assertEquals(EncaixeResultado.Ok, encaixeValido(date, unambRow.bookingTime!!, fortyMin, now, ny, wh40, blocksUnamb, emptyList(), pro))

        // Controle 2: lacuna [01:15 EDT, 02:30 EST) com 30 min tem slot de grade 02:00 -> mantém 02:00 mesmo com permitirEncaixe = false.
        val wh30 = listOf(wh("ny-30", dow, 0, 0, 2, 30))
        val blocksWithGrid = listOf(TimeBlockEntity("b-pre", pro, ms("2026-11-01T04:00:00Z"), ms("2026-11-01T05:15:00Z"), "Antes"))
        for (permitirEncaixe in listOf(true, false)) {
            val gridRow = buildDayTimeline(emptyList(), date, pro, listOf(thirtyMin), now, ny, wh30, blocksWithGrid, emptyList(), permitirEncaixe = permitirEncaixe)
                .filterIsInstance<AgendaTimelineRow.FreeSlot>()
                .single()
            assertEquals(LocalTime.of(1, 15), gridRow.time)
            assertEquals(LocalTime.of(2, 0), gridRow.bookingTime)
            assertEquals(EncaixeResultado.Ok, encaixeValido(date, gridRow.bookingTime!!, thirtyMin, now, ny, wh30, blocksWithGrid, emptyList(), pro))
        }
    }
}
