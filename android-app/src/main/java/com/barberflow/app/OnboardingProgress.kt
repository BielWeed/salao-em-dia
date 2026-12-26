package com.barberflow.app

import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.offerableServices
import com.barberflow.app.domain.ProfessionalServiceLink

internal const val NO_ACTIVE_SERVICE_ROBOT_WARNING =
    "Sem nenhum serviço ativo, o robô não consegue marcar horário."
internal const val NO_ACTIVE_PROFESSIONAL_ROBOT_WARNING =
    "Sem nenhum profissional ativo, o robô não consegue marcar horário."
internal const val NO_WORKING_HOURS_ROBOT_WARNING =
    "Sem nenhum horário na jornada, o robô não consegue marcar horário."

data class OnboardingProgress(
    val servicesReady: Boolean,
    val professionalsReady: Boolean,
    val hoursReady: Boolean,
    val clientsReady: Boolean,
    val linksReady: Boolean = true,
) {
    val localSchedulingReady: Boolean
        get() = servicesReady && professionalsReady && hoursReady && clientsReady && linksReady

    internal val robotBookingGapMessage: String?
        get() = when {
            !servicesReady -> NO_ACTIVE_SERVICE_ROBOT_WARNING
            !professionalsReady -> NO_ACTIVE_PROFESSIONAL_ROBOT_WARNING
            !hoursReady -> NO_WORKING_HOURS_ROBOT_WARNING
            else -> null
        }

    /** Verdadeiro quando os 5 passos do guia (3 cadastros locais + aparelho ativado + robô ligado) estão prontos. */
    internal fun allStepsReady(status: OnboardingRuntimeStatus?): Boolean =
        localSchedulingReady && status?.robotReady == true

    companion object {
        fun from(
            services: List<ServiceEntity>,
            professionals: List<ProfessionalEntity>,
            hours: List<WorkingHoursEntity>,
            clients: List<ClientEntity>,
            professionalServices: Collection<ProfessionalServiceLink>? = null,
        ): OnboardingProgress {
            val activeProfessionals = professionals.filter { it.active }.map { it.id }.toSet()
            val scheduledActiveProfessionals = professionals.filter { pro ->
                pro.active && hours.any { it.professionalId == pro.id }
            }
            val linksReady = if (professionalServices == null) {
                true
            } else {
                offerableServices(services, scheduledActiveProfessionals, professionalServices).isNotEmpty()
            }
            return OnboardingProgress(
                servicesReady = services.any { it.active },
                professionalsReady = activeProfessionals.isNotEmpty(),
                hoursReady = hours.any { it.professionalId in activeProfessionals },
                clientsReady = clients.isNotEmpty(),
                linksReady = linksReady,
            )
        }
    }
}
