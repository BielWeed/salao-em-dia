package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.domain.ServiceQualification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Serviço demorado (progressiva, mechas): o dia não pode sumir enquanto o serviço couber num espaço livre. */
class ServicoDemoradoFreeSlotsTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val saturday = LocalDate.of(2026, 9, 19)
    private val dayBefore = at(LocalTime.of(18, 0), saturday.minusDays(1))
    private val ana = "pro-ana"
    private val bia = "pro-bia"
    private val progressiva = 180 * 60_000L

    private fun at(time: LocalTime, date: LocalDate = saturday): Long =
        date.atTime(time).atZone(zone).toInstant().toEpochMilli()

    private fun t(hour: Int, minute: Int = 0): LocalTime = LocalTime.of(hour, minute)

    private fun hours(fromHour: Int, untilHour: Int, professionalId: String = ana) = WorkingHoursEntity(
        "h-$professionalId", professionalId, saturday.dayOfWeek.value, fromHour * 60, untilHour * 60,
    )

    private fun booked(start: LocalTime, end: LocalTime, professionalId: String = ana, serviceId: String = "manicure") =
        AppointmentEntity("a-$professionalId-$start", "cli", professionalId, serviceId, at(start), at(end), "CONFIRMED")

    /** As duas entradas da conta (telas e robô) têm de dizer o mesmo, e "tem horário?" tem de bater com a lista. */
    private fun slots(
        working: List<WorkingHoursEntity>,
        appointments: List<AppointmentEntity> = emptyList(),
        blocks: List<TimeBlockEntity> = emptyList(),
        durationMs: Long = progressiva,
        now: Long = dayBefore,
        professionalId: String = ana,
    ): List<LocalTime> {
        val screens = freeSlots(saturday, durationMs, now, zone, working, blocks, appointments, professionalId)
        val index = FreeSlotsIndex(working, blocks, appointments)
        assertEquals("telas e robô", screens, index.freeSlots(saturday, durationMs, now, zone, professionalId))
        assertEquals("tem horário", screens.isNotEmpty(), index.hasAnyFreeSlot(saturday, durationMs, now, zone, professionalId))
        assertEquals("em ordem e sem repetir", screens.distinct().sorted(), screens)
        for (slot in screens) {
            assertEquals(
                "horário oferecido tem de caber: $slot",
                EncaixeResultado.Ok,
                encaixeValido(saturday, slot, durationMs, now, zone, working, blocks, appointments, professionalId),
            )
        }
        return screens
    }

    @Test
    fun `manicure das 9h nao some com o sabado da progressiva`() {
        val free = slots(listOf(hours(9, 14)), listOf(booked(t(9), t(9, 40))))
        assertTrue("livre das 9:40 às 14:00, mas ofereceu $free", t(9, 40) in free)
    }

    @Test
    fun `quatro horas com horario no meio da manha deixa a tarde`() {
        val free = slots(listOf(hours(8, 18)), listOf(booked(t(11), t(12, 30))), durationMs = 240 * 60_000L)
        assertTrue("livre das 12:30 às 18:00, mas ofereceu $free", t(12, 30) in free)
    }

    @Test
    fun `dois servicos seguidos deixam a progressiva comecar no fim deles`() {
        val free = slots(
            listOf(hours(9, 14)),
            listOf(booked(t(9), t(9, 40), serviceId = "escova"), booked(t(9, 40), t(10, 40), serviceId = "hidratacao")),
        )
        assertTrue("livre das 10:40 às 14:00, mas ofereceu $free", t(10, 40) in free)
    }

    @Test
    fun `folga curta na abertura nao some com o dia`() {
        val pause = TimeBlockEntity("folga", ana, at(t(9)), at(t(9, 30)), "Folga")
        val free = slots(listOf(hours(9, 14)), blocks = listOf(pause))
        assertTrue("livre das 9:30 às 14:00, mas ofereceu $free", t(9, 30) in free)
    }

    @Test
    fun `hoje com a agenda vazia ainda oferece depois da abertura`() {
        val free = slots(listOf(hours(9, 14)), now = at(t(9, 5)))
        assertTrue("são 9:05 e está livre até as 14:00, mas não ofereceu nada", free.isNotEmpty())
    }

    @Test
    fun `cada profissional tem o proprio comeco`() {
        val working = listOf(hours(9, 14), hours(9, 14, bia))
        val appointments = listOf(booked(t(9), t(9, 40)), booked(t(9), t(10, 30), bia))
        val anaFree = slots(working, appointments)
        val biaFree = slots(working, appointments, professionalId = bia)
        assertTrue("Ana livre das 9:40, mas ofereceu $anaFree", t(9, 40) in anaFree)
        assertTrue("Bia livre das 10:30, mas ofereceu $biaFree", t(10, 30) in biaFree)
        assertFalse("9:40 é só da Ana", t(9, 40) in biaFree)
    }

    @Test
    fun `tela da dona oferece o comeco do espaco livre`() {
        val free = bookingFreeSlots(
            saturday,
            ServiceEntity("prog", "Progressiva", 180, 25_000),
            ProfessionalEntity(ana, "Ana"),
            dayBefore,
            zone,
            listOf(hours(9, 14)),
            emptyList(),
            listOf(booked(t(9), t(9, 40))),
            listOf(ServiceQualification(ana, "prog")),
        )
        assertTrue("Novo agendamento ofereceu $free", t(9, 40) in free)
    }

    @Test
    fun `dia futuro vazio continua com a mesma grade`() {
        assertEquals(listOf(t(9), t(12), t(15)), slots(listOf(hours(9, 18))))
        assertEquals(listOf(t(9)), slots(listOf(hours(9, 14))))
    }

    @Test
    fun `espaco menor que o servico continua sem horario`() {
        assertEquals(emptyList<LocalTime>(), slots(listOf(hours(9, 14)), listOf(booked(t(10), t(11, 1)))))
    }

    @Test
    fun `horario de outra profissional nao ocupa nem cria comeco`() {
        val working = listOf(hours(9, 18), hours(9, 18, bia))
        assertEquals(listOf(t(9), t(12), t(15)), slots(working, listOf(booked(t(9), t(9, 40), bia))))
    }

    // Só do Salão: o expediente que termina às 24:00 continua na madrugada do dia seguinte.

    private fun overnight(nextDayUntilHour: Int = 2) = listOf(
        WorkingHoursEntity("noite", ana, saturday.dayOfWeek.value, 18 * 60, 24 * 60),
        WorkingHoursEntity("madrugada", ana, saturday.plusDays(1).dayOfWeek.value, 0, nextDayUntilHour * 60),
    )

    private fun bookedUntil(startMs: Long, endMs: Long) =
        AppointmentEntity("a-$startMs", "cli", ana, "manicure", startMs, endMs, "CONFIRMED")

    @Test
    fun `progressiva comeca no fim da marcacao e atravessa a meia-noite`() {
        // Sem a marcação a grade é 18:00 e 21:00 (até 0:00); das 22:40 cabe até 1:40.
        assertEquals(listOf(t(18), t(21)), slots(overnight()))
        assertEquals(listOf(t(22, 40)), slots(overnight(), listOf(booked(t(19), t(22, 40)))))
        assertEquals("22:40 + 3 h passaria da 1:00", emptyList<LocalTime>(), slots(overnight(1), listOf(booked(t(19), t(22, 40)))))
    }

    @Test
    fun `marcacao que acaba na madrugada nao cria horario no dia anterior`() {
        val sunday = saturday.plusDays(1)
        val crossing = bookedUntil(at(t(21)), at(t(0, 30), sunday))
        assertEquals(listOf(t(18)), slots(overnight(8), listOf(crossing)))
        // O fim das 0:30 é do domingo, e lá aparece.
        val onSunday = freeSlots(sunday, progressiva, dayBefore, zone, overnight(8), emptyList(), listOf(crossing), ana)
        assertEquals(listOf(t(0, 30), t(3)), onSunday)
    }

    @Test
    fun `hoje as 23h40 a proxima meia hora ja e amanha e nao entra hoje`() {
        assertEquals(emptyList<LocalTime>(), slots(overnight(8), now = at(t(23, 40))))
        // Às 23:10 ainda há 23:30, que vai até as 2:30.
        assertEquals(listOf(t(23, 30)), slots(overnight(8), now = at(t(23, 10))))
    }

    @Test
    fun `remarcar as 23h40 nao joga a meia hora seguinte para o mesmo dia`() {
        val busy = listOf(booked(t(18), t(23, 40)))
        fun excluding(start: LocalTime) =
            freeSlots(saturday, progressiva, dayBefore, zone, overnight(8), emptyList(), busy, ana, at(start))
        assertEquals(listOf(t(23, 40)), excluding(t(20)))
        assertEquals(emptyList<LocalTime>(), excluding(t(23, 40)))
    }

    @Test
    fun `grade conta os passos desde a abertura tambem na virada do dia`() {
        val index = FreeSlotsIndex(overnight(), emptyList(), listOf(booked(t(19), t(22, 40))))
        assertTrue(index.isGridStart(saturday, t(21), progressiva, zone, ana))
        assertFalse(index.isGridStart(saturday, t(22, 40), progressiva, zone, ana))
    }
}
