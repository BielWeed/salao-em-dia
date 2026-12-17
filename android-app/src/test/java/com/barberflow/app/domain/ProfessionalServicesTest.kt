package com.barberflow.app.domain

import org.junit.Assert.*
import org.junit.Test

class ProfessionalServicesTest {
    private val ana = Professional(id = "ana", name = "Ana", active = true)
    private val bia = Professional(id = "bia", name = "Bia", active = true)
    private val carlaPausada = Professional(id = "carla", name = "Carla", active = false)
    private val manicure = Service(id = "manicure", name = "Manicure", durationMinutes = 45, priceCents = 4500)
    private val coloracao = Service(id = "coloracao", name = "Coloração", durationMinutes = 90, priceCents = 15000)
    private val escova = Service(id = "escova", name = "Escova", durationMinutes = 40, priceCents = 6000)

    @Test fun `performs requires explicit link and never treats empty links as all`() {
        assertFalse(performs("ana", "manicure", emptyList()))
        assertFalse(performs("", "manicure", listOf(ServiceQualification("ana", "manicure"))))
        assertFalse(performs("ana", " ", listOf(ServiceQualification("ana", "manicure"))))

        val links = listOf(ServiceQualification("ana", "manicure"))
        assertTrue(performs("ana", "manicure", links))
        assertFalse(performs("ana", "coloracao", links))
        assertFalse(performs("bia", "manicure", links))
    }

    @Test fun `eligibleProfessionals filters only active professionals linked to the service`() {
        val links = listOf(
            ServiceQualification("ana", "manicure"),
            ServiceQualification("carla", "manicure"),
            ServiceQualification("bia", "coloracao"),
        )
        assertEquals(
            listOf(ana),
            eligibleProfessionals(listOf(ana, bia, carlaPausada), "manicure", links),
        )
        assertEquals(
            listOf(bia),
            eligibleProfessionals(listOf(ana, bia, carlaPausada), "coloracao", links),
        )
        assertTrue(eligibleProfessionals(listOf(ana, bia, carlaPausada), "escova", links).isEmpty())
        assertTrue(eligibleProfessionals(listOf(ana, bia), "manicure", emptyList()).isEmpty())
    }

    @Test fun `eligibleServicesForProfessional returns only linked services for that professional`() {
        val links = listOf(
            ServiceQualification("ana", "manicure"),
            ServiceQualification("ana", "escova"),
            ServiceQualification("bia", "coloracao"),
        )
        assertEquals(
            listOf(manicure, escova),
            eligibleServicesForProfessional(listOf(manicure, coloracao, escova), "ana", links),
        )
        assertEquals(
            listOf(coloracao),
            eligibleServicesForProfessional(listOf(manicure, coloracao, escova), "bia", links),
        )
        assertTrue(eligibleServicesForProfessional(listOf(manicure, coloracao), "carla", links).isEmpty())
    }

    @Test fun `offerableServices hides services with no active linked professional`() {
        val links = listOf(
            ServiceQualification("ana", "manicure"),
            ServiceQualification("carla", "coloracao"),
        )
        assertEquals(
            listOf(manicure),
            offerableServices(listOf(manicure, coloracao, escova), listOf(ana, bia, carlaPausada), links),
        )
        assertTrue(
            offerableServices(listOf(manicure, coloracao), listOf(carlaPausada), links).isEmpty(),
        )
        assertTrue(
            offerableServices(listOf(manicure, coloracao), listOf(ana, bia), emptyList()).isEmpty(),
        )
    }
}
