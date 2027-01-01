package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Random

/** 31/12/2026: um serviço de 4 horas só era testado às 8:00 e às 12:00, e o dia sumia com 5h30 livres. */
class HorariosServicoDemoradoTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2026, 12, 16)
    private val joao = "pro-joao"
    private val minute = 60_000L

    private fun at(text: String, date: LocalDate = day, z: ZoneId = zone): Long =
        LocalDateTime.of(date, LocalTime.parse(text)).atZone(z).toInstant().toEpochMilli()

    private fun hours(from: String, until: String, date: LocalDate = day): WorkingHoursEntity {
        fun minuteOf(text: String) = text.substringBefore(':').toInt() * 60 + text.substringAfter(':').toInt()
        return WorkingHoursEntity("wh-$from", joao, date.dayOfWeek.value, minuteOf(from), minuteOf(until))
    }

    private fun booked(from: String, until: String, date: LocalDate = day, z: ZoneId = zone) =
        AppointmentEntity("a-$from", "cli", joao, "svc", at(from, date, z), at(until, date, z), "CONFIRMED")

    private fun off(from: String, until: String) = TimeBlockEntity("b-$from", joao, at(from), at(until), "Folga")

    private fun slots(
        minutes: Int,
        now: Long = at("07:00"),
        windows: List<WorkingHoursEntity> = listOf(hours("08:00", "18:00")),
        blocks: List<TimeBlockEntity> = emptyList(),
        appointments: List<AppointmentEntity> = emptyList(),
        date: LocalDate = day,
        z: ZoneId = zone,
        excluded: Long? = null,
    ): List<String> {
        val index = FreeSlotsIndex(windows, blocks, appointments)
        val found = index.freeSlots(date, minutes * minute, now, z, joao, excluded)
        assertEquals("o dia aparece se e só se tem horário", found.isNotEmpty(), index.hasAnyFreeSlot(date, minutes * minute, now, z, joao, excluded))
        assertEquals("tela do dono e robô", found, freeSlots(date, minutes * minute, now, z, windows, blocks, appointments, joao, excluded))
        return found.map { it.toString() }
    }

    @Test
    fun `servico de 4 horas e oferecido no fim da marcacao que cruza os dois blocos`() {
        assertEquals(listOf("12:30"), slots(240, appointments = listOf(booked("11:00", "12:30"))))
    }

    @Test
    fun `dia futuro vazio continua com a grade de sempre`() {
        assertEquals(listOf("08:00", "12:00"), slots(240, now = at("12:05", day.minusDays(1))))
        assertEquals(listOf("08:00", "08:45", "09:30", "10:15"), slots(45, windows = listOf(hours("08:00", "11:00"))))
    }

    @Test
    fun `hoje no meio do dia oferece a proxima hora cheia ou meia hora se couber`() {
        assertEquals(listOf("12:30"), slots(240, now = at("12:05")))
        assertEquals(listOf("14:00"), slots(240, now = at("13:30")))
        assertEquals("às 14:00 em ponto já não cabe", emptyList<String>(), slots(240, now = at("14:00")))
        // Corte de 30 min na grade da meia hora: nenhuma opção a mais.
        assertEquals(listOf("16:30", "17:00", "17:30"), slots(30, now = at("16:07")))
    }

    @Test
    fun `hoje a meia hora oferecida nao some quando outra marcacao entra antes dela`() {
        assertEquals(listOf("12:30"), slots(240, now = at("12:05")))
        assertEquals(listOf("12:20", "12:30"), slots(240, now = at("12:05"), appointments = listOf(booked("12:10", "12:20"))))
        assertEquals(listOf("12:20", "12:30"), slots(240, now = at("12:05"), appointments = listOf(booked("11:00", "12:20"))))
    }

    @Test
    fun `folga sem fim nao apaga o dia de antes dela`() {
        val forever = TimeBlockEntity("b", joao, at("14:00"), Long.MAX_VALUE, "Folga")
        assertEquals(listOf("08:00", "09:00", "10:00", "11:00", "12:00", "13:00"), slots(60, blocks = listOf(forever)))
    }

    @Test
    fun `fim quebrado e arredondado para cima e continua valendo ate a hora chegar`() {
        val odd = listOf(booked("11:00", "12:37"))
        assertEquals(listOf("12:40"), slots(240, appointments = odd))
        assertEquals(listOf("12:40", "13:00"), slots(240, now = at("12:38"), appointments = odd))
        assertEquals(listOf("13:00"), slots(240, now = at("12:40"), appointments = odd))
        // Arredondado não cabe mais: não oferece.
        assertEquals(emptyList<String>(), slots(240, windows = listOf(hours("10:00", "16:38")), appointments = odd))
    }

    @Test
    fun `folga colada na marcacao conta como uma ocupacao so`() {
        assertEquals(
            listOf("13:30"),
            slots(240, blocks = listOf(off("12:30", "13:30")), appointments = listOf(booked("11:00", "12:30"))),
        )
    }

    @Test
    fun `varias jornadas no dia ficam cada uma no seu espaco`() {
        val split = listOf(hours("08:00", "12:00"), hours("13:00", "19:00"))
        assertEquals(listOf("08:00", "13:00", "15:00", "17:00"), slots(120, windows = split, appointments = listOf(booked("10:30", "11:00"))))
        // O fim da marcação na pausa do almoço não vira horário, e nada atravessa a pausa.
        assertEquals(listOf("08:00", "13:00", "15:00", "17:00"), slots(120, windows = split, appointments = listOf(booked("11:30", "12:30"))))
        assertEquals(listOf("14:10"), slots(240, windows = split, appointments = listOf(booked("08:00", "08:30"), booked("13:00", "14:10"))))
    }

    @Test
    fun `remarcar nao oferece o mesmo inicio nem faz o dia sumir`() {
        // O próprio (12:30) já saiu da lista de ocupados; o início atual não volta como opção.
        val others = listOf(booked("11:00", "12:30"))
        assertEquals("era o único: oferece a meia hora seguinte", listOf("13:00"), slots(240, appointments = others, excluded = at("12:30")))
        assertEquals("às 13:00 não caberia", emptyList<String>(), slots(240, windows = listOf(hours("08:00", "16:45")), appointments = others, excluded = at("12:30")))
        assertEquals(
            "às 13:00 cruzaria a folga",
            emptyList<String>(),
            slots(240, blocks = listOf(off("16:30", "18:00")), appointments = others, excluded = at("12:30")),
        )
        assertEquals("havendo outro, nada muda", listOf("08:00"), slots(240, excluded = at("12:00")))
        assertEquals(listOf("12:30"), slots(240, appointments = others, excluded = at("13:00")))
        // Hoje, com o próprio horário colado no atendimento de agora, a meia hora seguinte continua valendo.
        val current = listOf(booked("11:00", "12:20"))
        assertEquals(listOf("12:30"), slots(240, now = at("12:05"), appointments = current, excluded = at("12:20")))
    }

    @Test
    fun `troca de horario de verao nao cria horario que nao existe nem que se repete`() {
        val ny = ZoneId.of("America/New_York")
        val back = LocalDate.of(2026, 11, 1)
        val ambiguousEnd = AppointmentEntity("a", "cli", joao, "svc", at("00:00", back, ny), at("00:00", back, ny) + 90 * minute, "CONFIRMED")
        val onFallBack = slots(60, at("22:00", back.minusDays(1), ny), listOf(hours("00:00", "06:00", back)), appointments = listOf(ambiguousEnd), date = back, z = ny)
        assertEquals(listOf("02:00", "03:00", "04:00", "05:00"), onFallBack)

        val forward = LocalDate.of(2027, 3, 14)
        val beforeGap = AppointmentEntity("a", "cli", joao, "svc", at("01:00", forward, ny), at("01:00", forward, ny) + 60 * minute, "CONFIRMED")
        val onSpring = slots(120, at("22:00", forward.minusDays(1), ny), listOf(hours("00:00", "08:00", forward)), appointments = listOf(beforeGap), date = forward, z = ny)
        assertEquals("1:00 + 1 h cai às 3:00, não às 2:00", listOf("03:00", "05:00"), onSpring)
    }

    @Test
    fun `em 20 mil agendas sorteadas nada cruza e nenhum espaco em que cabe fica sem oferta`() {
        val random = Random(31122026L)
        val zones = listOf(zone to day, ZoneId.of("America/New_York") to LocalDate.of(2026, 11, 1), ZoneId.of("America/New_York") to LocalDate.of(2027, 3, 14))
        var withOffer = 0
        var extras = 0
        repeat(20_000) { round ->
            val (z, date) = zones[if (random.nextInt(4) == 0) 1 + random.nextInt(2) else 0]
            val midnight = date.atStartOfDay(z).toInstant().toEpochMilli()
            val opens = random.nextInt(20) * 30
            val breakAt = opens + 60 + random.nextInt(10) * 30
            val windows = buildList {
                add(WorkingHoursEntity("w1", joao, date.dayOfWeek.value, opens, minOf(breakAt, 1440)))
                val again = breakAt + random.nextInt(4) * 30
                if (again < 1380) add(WorkingHoursEntity("w2", joao, date.dayOfWeek.value, again, minOf(again + 60 + random.nextInt(12) * 30, 1440)))
            }
            val duration = listOf(20, 30, 40, 45, 60, 90, 120, 180, 240, 300)[random.nextInt(10)] * minute
            var cursor = midnight
            val appointments = mutableListOf<AppointmentEntity>()
            val blocks = mutableListOf<TimeBlockEntity>()
            repeat(random.nextInt(7)) { i ->
                val start = cursor + random.nextInt(300) * minute
                val end = start + (5 + random.nextInt(120)) * minute
                if (random.nextInt(3) == 0) blocks += TimeBlockEntity("b$i", joao, start, end, "Folga")
                else appointments += AppointmentEntity("a$i", "cli", joao, "svc", start, end, "CONFIRMED")
                cursor = if (random.nextInt(3) == 0) end else end + random.nextInt(90) * minute
            }
            val now = if (random.nextBoolean()) midnight - 60 * minute else midnight + random.nextInt(1440) * minute + random.nextInt(60_000)
            val label = "rodada $round"

            val found = freeSlots(date, duration, now, z, windows, blocks, appointments, joao)
            assertEquals(label, found, FreeSlotsIndex(windows, blocks, appointments).freeSlots(date, duration, now, z, joao))
            assertEquals(label, found.isNotEmpty(), FreeSlotsIndex(windows, blocks, appointments).hasAnyFreeSlot(date, duration, now, z, joao))
            assertEquals("$label: em ordem e sem repetir", found.distinct().sorted(), found)
            // A regra que o encaixe e a gravação usam: no expediente, no futuro, sem cruzar marcação nem folga.
            for (slot in found) {
                assertEquals("$label $slot", EncaixeResultado.Ok, encaixeValido(date, slot, duration, now, z, windows, blocks, appointments, joao))
            }

            // Remarcar a partir de qualquer um deles: os outros iguais ou, se era o único, no máximo um que também vale.
            if (found.isNotEmpty()) {
                val own = found[random.nextInt(found.size)]
                val others = freeSlots(date, duration, now, z, windows, blocks, appointments, joao, unambiguousEpochMs(date, own, z))
                if (found.size > 1) assertEquals(label, found - own, others) else assertTrue(label, others.size <= 1 && own !in others)
                for (slot in others) {
                    assertEquals("$label $slot", EncaixeResultado.Ok, encaixeValido(date, slot, duration, now, z, windows, blocks, appointments, joao))
                }
            }

            val ranges = mergedWorkingHourEpochRanges(windows, joao, date, z)
            fun free(start: Long): LocalTime? {
                val local = java.time.Instant.ofEpochMilli(start).atZone(z).toLocalDateTime()
                if (local.toLocalDate() != date) return null
                return local.toLocalTime().takeIf { encaixeValido(date, it, duration, now, z, windows, blocks, appointments, joao) == EncaixeResultado.Ok }
            }
            val grid = ranges.flatMap { (from, until) -> generateSequence(from) { it + duration }.takeWhile { it < until }.toList() }.mapNotNull(::free)
            assertTrue("$label: a grade de antes continua inteira", found.containsAll(grid))
            val added = found - grid.toSet()
            assertTrue("$label: $added", added.all { it.minute % 5 == 0 && it.second == 0 })
            assertTrue("$label: no máximo um a mais por ocupação e um por hoje", added.size <= appointments.size + blocks.size + 1)
            if (appointments.isEmpty() && blocks.isEmpty() && now < midnight) assertTrue(label, added.isEmpty())

            // Todo espaço livre com folga para o arredondamento (5 min depois de ocupação, 30 min depois de agora) tem oferta.
            for ((from, until) in ranges) {
                var minuteStart = from
                while (minuteStart < until) {
                    val opensGap = minuteStart == from || appointments.any { it.endsAtEpochMs == minuteStart } || blocks.any { it.endsAtEpochMs == minuteStart }
                    val lastFit = minuteStart + 4 * minute
                    if (opensGap && minuteStart > now && free(minuteStart) != null && free(lastFit) != null) {
                        assertTrue("$label: espaço que abre em ${free(minuteStart)} ficou sem oferta: $found", found.any { it >= free(minuteStart)!! && it <= free(lastFit)!! })
                    }
                    minuteStart += minute
                }
            }
            if (found.isNotEmpty()) withOffer++
            extras += added.size
        }
        assertTrue("o sorteio precisa exercitar os dois caminhos", withOffer > 5_000 && extras > 5_000)
    }

    @Test
    fun `dia comum de barbearia nao ganha uma lista de opcoes sem fim`() {
        // Corte de 30 min, 9h às 19h, com um combo de 45 e um encaixe às 14:07.
        val busyDay = listOf(booked("09:00", "09:45"), booked("11:00", "11:30"), booked("14:07", "14:37"))
        val window = listOf(hours("09:00", "19:00"))
        val found = slots(30, windows = window, appointments = busyDay)
        assertTrue(found.toString(), "09:45" in found && "14:40" in found)
        assertEquals("só dois horários a mais que a grade", 2, found.count { !it.endsWith(":00") && !it.endsWith(":30") })
        assertEquals(15 + 2, found.size)
    }

    @Test
    fun `quinze mil marcacoes antigas nao pesam na varredura`() {
        val base = at("08:00", day.minusDays(700))
        val history = List(15_000) { AppointmentEntity("o$it", "c", joao, "s", base + it * 60 * minute, base + it * 60 * minute + 37 * minute, "CONFIRMED") }
        val week = (1..7).map { WorkingHoursEntity("w$it", joao, it, 0, 1440) }
        val index = FreeSlotsIndex(week, emptyList(), history)
        val now = at("07:00")
        index.freeSlots(day, 20 * minute, now, zone, joao)
        val started = System.nanoTime()
        repeat(1_000) { index.freeSlots(day.plusDays((it % 7).toLong()), 20 * minute, now, zone, joao) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        println("VARREDURA 1000 dias com 15 mil marcacoes: $elapsedMs ms")
        assertTrue("levou $elapsedMs ms", elapsedMs < 5_000)
        assertFalse(index.freeSlots(day, 20 * minute, now, zone, joao).isEmpty())
    }
}
