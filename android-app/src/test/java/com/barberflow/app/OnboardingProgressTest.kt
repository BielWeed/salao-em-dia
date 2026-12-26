package com.barberflow.app

import com.barberflow.app.activation.ActivationView
import com.barberflow.app.data.*
import org.junit.Assert.*
import org.junit.Test

class OnboardingProgressTest {
    private val service = ServiceEntity("cut", "Corte", 30, 1990)
    private val professional = ProfessionalEntity("barber", "Barbeiro")
    private val hours = WorkingHoursEntity("hours", "barber", 3, 540, 1080)
    private val client = ClientEntity("client", "Cliente", "")

    @Test fun `local scheduling readiness needs catalog hours and client but no account`() {
        val progress = OnboardingProgress.from(listOf(service), listOf(professional), listOf(hours), listOf(client))
        assertTrue(progress.localSchedulingReady)
        assertFalse(OnboardingProgress.from(listOf(service), listOf(professional), listOf(hours), emptyList()).localSchedulingReady)
    }

    @Test fun `inactive services never satisfy catalog preparation`() {
        val progress = OnboardingProgress.from(listOf(service.copy(active = false)), listOf(professional), listOf(hours), listOf(client))
        assertFalse(progress.servicesReady)
        assertTrue(progress.professionalsReady)
        assertFalse(progress.localSchedulingReady)
    }

    @Test fun `hours for missing or inactive professionals never imply availability`() {
        val progress = OnboardingProgress.from(listOf(service), listOf(professional.copy(active = false)), listOf(hours), listOf(client))
        assertFalse(progress.professionalsReady)
        assertFalse(progress.hoursReady)
        val orphan = OnboardingProgress.from(listOf(service), listOf(professional), listOf(hours.copy(professionalId = "other")), listOf(client))
        assertTrue(orphan.professionalsReady)
        assertFalse(orphan.hoursReady)
        assertFalse(orphan.localSchedulingReady)
    }

    @Test fun `one scheduled active professional is enough without requiring all staff`() {
        val progress = OnboardingProgress.from(listOf(service), listOf(professional, ProfessionalEntity("new", "Novo")), listOf(hours), listOf(client))
        assertTrue(progress.hoursReady)
        assertTrue(progress.localSchedulingReady)
        assertFalse(OnboardingProgress.from(emptyList(), emptyList(), emptyList(), emptyList()).localSchedulingReady)
    }

    @Test fun `all five steps require local scheduling activation and unpaused connected WhatsApp Business robot`() {
        val readyCatalog = OnboardingProgress.from(listOf(service), listOf(professional), listOf(hours), listOf(client))
        val incompleteCatalog = OnboardingProgress.from(listOf(service), listOf(professional), listOf(hours), emptyList())
        val readyStatus = OnboardingRuntimeStatus(
            activation = ActivationView(initialized = true, deviceCode = "ABCD-EFGH", activated = true, problem = null),
            permission = true,
            connected = true,
            operationalConsent = true,
            paused = false,
            whatsappBusinessInstalled = true,
        )

        assertTrue(readyCatalog.allStepsReady(readyStatus))
        assertFalse(readyCatalog.allStepsReady(null))
        assertFalse(incompleteCatalog.allStepsReady(readyStatus))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(activation = readyStatus.activation.copy(activated = false))))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(permission = false)))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(connected = false)))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(operationalConsent = false)))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(paused = true)))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(whatsappBusinessInstalled = false)))
        assertFalse(readyCatalog.allStepsReady(readyStatus.copy(androidSupported = false)))
    }

    @Test fun `robotBookingGapMessage prioritizes missing service then professional then hours and ignores clients`() {
        val noService = OnboardingProgress.from(
            services = listOf(service.copy(active = false)),
            professionals = emptyList(),
            hours = emptyList(),
            clients = emptyList(),
        )
        assertEquals(
            "Sem nenhum serviço ativo, o robô não consegue marcar horário.",
            noService.robotBookingGapMessage,
        )

        val noProfessional = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional.copy(active = false)),
            hours = listOf(hours),
            clients = listOf(client),
        )
        assertEquals(
            "Sem nenhum profissional ativo, o robô não consegue marcar horário.",
            noProfessional.robotBookingGapMessage,
        )

        val noHours = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional),
            hours = listOf(hours.copy(professionalId = "outro")),
            clients = listOf(client),
        )
        assertEquals(
            "Sem nenhum horário na jornada, o robô não consegue marcar horário.",
            noHours.robotBookingGapMessage,
        )

        val readyWithoutClients = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional),
            hours = listOf(hours),
            clients = emptyList(),
        )
        assertNull(readyWithoutClients.robotBookingGapMessage)
    }

    @Test fun `professional services links must connect an active service to a scheduled active professional`() {
        val readyStatus = OnboardingRuntimeStatus(
            activation = ActivationView(initialized = true, deviceCode = "ABCD-EFGH", activated = true, problem = null),
            permission = true,
            connected = true,
            operationalConsent = true,
            paused = false,
            whatsappBusinessInstalled = true,
        )
        val noLinks = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional),
            hours = listOf(hours),
            clients = listOf(client),
            professionalServices = emptyList(),
        )
        assertFalse(noLinks.linksReady)
        assertFalse(noLinks.localSchedulingReady)
        assertFalse(noLinks.allStepsReady(readyStatus))

        val inactiveService = service.copy(id = "inactive-cut", active = false)
        val onlyInactiveServiceLink = OnboardingProgress.from(
            services = listOf(service, inactiveService),
            professionals = listOf(professional),
            hours = listOf(hours),
            clients = listOf(client),
            professionalServices = listOf(ProfessionalServiceEntity(professional.id, inactiveService.id)),
        )
        assertFalse(onlyInactiveServiceLink.linksReady)
        assertFalse(onlyInactiveServiceLink.localSchedulingReady)

        val inactivePro = professional.copy(id = "inactive-pro", active = false)
        val onlyInactiveProLink = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional, inactivePro),
            hours = listOf(hours),
            clients = listOf(client),
            professionalServices = listOf(ProfessionalServiceEntity(inactivePro.id, service.id)),
        )
        assertFalse(onlyInactiveProLink.linksReady)
        assertFalse(onlyInactiveProLink.localSchedulingReady)

        val unscheduledPro = ProfessionalEntity("no-hours", "Sem Jornada")
        val onlyUnscheduledProLink = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional, unscheduledPro),
            hours = listOf(hours),
            clients = listOf(client),
            professionalServices = listOf(ProfessionalServiceEntity(unscheduledPro.id, service.id)),
        )
        assertFalse(onlyUnscheduledProLink.linksReady)
        assertFalse(onlyUnscheduledProLink.localSchedulingReady)

        val validLink = OnboardingProgress.from(
            services = listOf(service),
            professionals = listOf(professional),
            hours = listOf(hours),
            clients = listOf(client),
            professionalServices = listOf(ProfessionalServiceEntity(professional.id, service.id)),
        )
        assertTrue(validLink.linksReady)
        assertTrue(validLink.localSchedulingReady)
        assertTrue(validLink.allStepsReady(readyStatus))
    }
}
