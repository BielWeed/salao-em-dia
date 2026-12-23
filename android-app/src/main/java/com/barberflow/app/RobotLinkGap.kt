package com.barberflow.app

import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.offerableServices
import com.barberflow.app.domain.ProfessionalServiceLink
import com.barberflow.app.ui.FeedbackNotice

internal const val NO_ONE_PERFORMS_ROBOT_WARNING =
    "Sem ninguém para fazer os serviços, o robô não consegue marcar horário."
internal const val NO_PERFORMER_HOURS_ROBOT_WARNING =
    "Sem jornada de quem faz os serviços, o robô não consegue marcar horário."

/**
 * Só do Salão: há serviço, profissional e jornada ativos, mas nenhum serviço ativo tem um profissional ativo que o faça, ou
 * quem faz não tem jornada. Segue a mesma regra do robô ([offerableServices]). Nulo quando já falta algo mais básico: esse
 * caso é do [OnboardingProgress.robotBookingGapMessage].
 */
internal fun robotLinkGapMessage(
    services: List<ServiceEntity>,
    professionals: List<ProfessionalEntity>,
    hours: List<WorkingHoursEntity>,
    links: Collection<ProfessionalServiceLink>,
): String? {
    if (OnboardingProgress.from(services, professionals, hours, emptyList()).robotBookingGapMessage != null) return null
    if (offerableServices(services, professionals, links).isEmpty()) return NO_ONE_PERFORMS_ROBOT_WARNING
    val comJornada = hours.mapTo(HashSet()) { it.professionalId }
    if (offerableServices(services, professionals.filter { it.id in comJornada }, links).isEmpty()) {
        return NO_PERFORMER_HOURS_ROBOT_WARNING
    }
    return null
}

/** [robotLinkGapMessage] com o que está no banco agora; chamar dentro da transação que muda o cadastro. */
internal suspend fun currentRobotLinkGap(db: AppDatabase): String? {
    val dao = db.dao()
    return robotLinkGapMessage(
        services = dao.activeServices(),
        professionals = dao.activeProfessionals(),
        hours = dao.allWorkingHours(),
        links = dao.allProfessionalServices(),
    )
}

/** A falta que esta mudança criou; nulo se já era assim antes ([before]), para não repetir o aviso a cada gravação. */
internal suspend fun newRobotLinkGap(db: AppDatabase, before: String?): String? =
    currentRobotLinkGap(db)?.takeIf { it != before }

/**
 * A mensagem de "salvo" de um bloco de `execute`, já depois de gravar. Com [warning] ela sai como [FeedbackNotice], que fica na
 * tela até o toque: a faixa de sucesso some em 4 segundos, pouco para ler que o robô não consegue marcar.
 */
internal fun savedOrWarn(saved: String, warning: String?): String =
    if (warning == null) saved else throw FeedbackNotice("$saved $warning")
