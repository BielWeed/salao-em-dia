package com.barberflow.app

import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Quem faz cada serviço (só do Salão) entra na conta de "o robô não consegue marcar horário". */
class RobotLinkGapTest {
    private val escova = ServiceEntity("s1", "Escova", 45, 4_500L)
    private val ana = ProfessionalEntity("p1", "Ana")
    private val bia = ProfessionalEntity("p2", "Bia")
    private val jornadaAna = WorkingHoursEntity("w1", "p1", 1, 540, 1080)
    private val jornadaBia = WorkingHoursEntity("w2", "p2", 1, 540, 1080)
    private val anaFaz = ProfessionalServiceEntity("p1", "s1")

    @Test fun `no gap when someone active with working hours performs an active service`() {
        assertNull(robotLinkGapMessage(listOf(escova), listOf(ana, bia), listOf(jornadaAna, jornadaBia), listOf(anaFaz)))
    }

    @Test fun `active service nobody active performs is a gap`() {
        val falta = "Sem ninguém para fazer os serviços, o robô não consegue marcar horário."
        val jornadas = listOf(jornadaAna, jornadaBia)
        assertEquals(falta, robotLinkGapMessage(listOf(escova), listOf(ana, bia), jornadas, emptyList()))
        assertEquals(falta, robotLinkGapMessage(listOf(escova), listOf(ana.copy(active = false), bia), jornadas, listOf(anaFaz)))
        val desligado = ServiceEntity("s2", "Manicure", 30, 3_000L, active = false)
        assertEquals(
            falta,
            robotLinkGapMessage(listOf(escova, desligado), listOf(bia), jornadas, listOf(ProfessionalServiceEntity("p2", "s2"))),
        )
    }

    @Test fun `working hours only of who performs nothing is a gap`() {
        assertEquals(
            "Sem jornada de quem faz os serviços, o robô não consegue marcar horário.",
            robotLinkGapMessage(listOf(escova), listOf(ana, bia), listOf(jornadaBia), listOf(anaFaz)),
        )
    }

    @Test fun `more basic gaps belong to the other message`() {
        assertNull(robotLinkGapMessage(emptyList(), listOf(ana), listOf(jornadaAna), emptyList()))
        assertNull(robotLinkGapMessage(listOf(escova), emptyList(), listOf(jornadaAna), emptyList()))
        assertNull(robotLinkGapMessage(listOf(escova), listOf(ana), emptyList(), emptyList()))
    }
}
