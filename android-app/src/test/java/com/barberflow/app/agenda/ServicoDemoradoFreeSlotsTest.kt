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

    // ---- defeito: hoje falham ----

    @Test
    fun `defeito - manicure das 9h nao some com o sabado da progressiva`() {
        val free = slots(listOf(hours(9, 14)), listOf(booked(t(9), t(9, 40))))
        assertTrue("livre das 9:40 às 14:00, mas ofereceu $free", t(9, 40) in free)
    }

    @Test
    fun `defeito - quatro horas com horario no meio da manha deixa a tarde`() {
        val free = slots(listOf(hours(8, 18)), listOf(booked(t(11), t(12, 30))), durationMs = 240 * 60_000L)
        assertTrue("livre das 12:30 às 18:00, mas ofereceu $free", t(12, 30) in free)
    }

    @Test
    fun `defeito - dois servicos seguidos deixam a progressiva comecar no fim deles`() {
        val free = slots(
            listOf(hours(9, 14)),
            listOf(booked(t(9), t(9, 40), serviceId = "escova"), booked(t(9, 40), t(10, 40), serviceId = "hidratacao")),
        )
        assertTrue("livre das 10:40 às 14:00, mas ofereceu $free", t(10, 40) in free)
    }

    @Test
    fun `defeito - folga curta na abertura nao some com o dia`() {
        val pause = TimeBlockEntity("folga", ana, at(t(9)), at(t(9, 30)), "Folga")
        val free = slots(listOf(hours(9, 14)), blocks = listOf(pause))
        assertTrue("livre das 9:30 às 14:00, mas ofereceu $free", t(9, 30) in free)
    }

    @Test
    fun `defeito - hoje com a agenda vazia ainda oferece depois da abertura`() {
        val free = slots(listOf(hours(9, 14)), now = at(t(9, 5)))
        assertTrue("são 9:05 e está livre até as 14:00, mas não ofereceu nada", free.isNotEmpty())
    }

    @Test
    fun `defeito - cada profissional tem o proprio comeco`() {
        val working = listOf(hours(9, 14), hours(9, 14, bia))
        val appointments = listOf(booked(t(9), t(9, 40)), booked(t(9), t(10, 30), bia))
        val anaFree = slots(working, appointments)
        val biaFree = slots(working, appointments, professionalId = bia)
        assertTrue("Ana livre das 9:40, mas ofereceu $anaFree", t(9, 40) in anaFree)
        assertTrue("Bia livre das 10:30, mas ofereceu $biaFree", t(10, 30) in biaFree)
        assertFalse("9:40 é só da Ana", t(9, 40) in biaFree)
    }

    @Test
    fun `defeito - tela da dona oferece o comeco do espaco livre`() {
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

    // ---- controles: passam hoje e têm de continuar passando ----

    @Test
    fun `controle - dia futuro vazio continua com a mesma grade`() {
        assertEquals(listOf(t(9), t(12), t(15)), slots(listOf(hours(9, 18))))
        assertEquals(listOf(t(9)), slots(listOf(hours(9, 14))))
    }

    @Test
    fun `controle - espaco menor que o servico continua sem horario`() {
        assertEquals(emptyList<LocalTime>(), slots(listOf(hours(9, 14)), listOf(booked(t(10), t(11, 1)))))
    }

    @Test
    fun `controle - horario de outra profissional nao ocupa nem cria comeco`() {
        val working = listOf(hours(9, 18), hours(9, 18, bia))
        assertEquals(listOf(t(9), t(12), t(15)), slots(working, listOf(booked(t(9), t(9, 40), bia))))
    }
}
