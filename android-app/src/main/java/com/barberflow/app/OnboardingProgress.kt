package com.barberflow.app

import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity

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
) {
    val localSchedulingReady: Boolean get() = servicesReady && professionalsReady && hoursReady && clientsReady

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
        fun from(services: List<ServiceEntity>, professionals: List<ProfessionalEntity>,
            hours: List<WorkingHoursEntity>, clients: List<ClientEntity>): OnboardingProgress {
            val activeProfessionals = professionals.filter { it.active }.map { it.id }.toSet()
            return OnboardingProgress(
                servicesReady = services.any { it.active },
                professionalsReady = activeProfessionals.isNotEmpty(),
                hoursReady = hours.any { it.professionalId in activeProfessionals },
                clientsReady = clients.isNotEmpty(),
            )
        }
    }
}
