package com.barberflow.app.domain

interface ProfessionalServiceLink {
    val professionalId: String
    val serviceId: String
}

data class ServiceQualification(
    override val professionalId: String,
    override val serviceId: String,
) : ProfessionalServiceLink {
    init {
        require(professionalId.isNotBlank())
        require(serviceId.isNotBlank())
    }
}

/**
 * Regra explícita: o profissional realiza o serviço se e somente se existe o vínculo
 * `(professionalId, serviceId)` em [links]. Lista vazia significa que não faz nenhum serviço.
 */
fun performs(
    professionalId: String,
    serviceId: String,
    links: Collection<ProfessionalServiceLink>,
): Boolean {
    if (professionalId.isBlank() || serviceId.isBlank()) return false
    return links.any { it.professionalId == professionalId && it.serviceId == serviceId }
}

/** Filtra os profissionais ativos que realizam [serviceId], preservando a ordem recebida. */
fun <T> eligibleProfessionals(
    professionals: List<T>,
    serviceId: String,
    links: Collection<ProfessionalServiceLink>,
    idOf: (T) -> String,
    activeOf: (T) -> Boolean,
): List<T> {
    if (serviceId.isBlank() || professionals.isEmpty() || links.isEmpty()) return emptyList()
    val allowedIds = links.asSequence()
        .filter { it.serviceId == serviceId }
        .map { it.professionalId }
        .toHashSet()
    if (allowedIds.isEmpty()) return emptyList()
    return professionals.filter { activeOf(it) && idOf(it) in allowedIds }
}

/** Sobrecarga direta para o modelo de domínio [Professional]. */
fun eligibleProfessionals(
    professionals: List<Professional>,
    serviceId: String,
    links: Collection<ProfessionalServiceLink>,
): List<Professional> = eligibleProfessionals(
    professionals = professionals,
    serviceId = serviceId,
    links = links,
    idOf = { it.id },
    activeOf = { it.active },
)

/** Filtra os serviços ativos realizados por [professionalId], preservando a ordem recebida. */
fun <T> eligibleServicesForProfessional(
    services: List<T>,
    professionalId: String,
    links: Collection<ProfessionalServiceLink>,
    idOf: (T) -> String,
    activeOf: (T) -> Boolean,
): List<T> {
    if (professionalId.isBlank() || services.isEmpty() || links.isEmpty()) return emptyList()
    val allowedIds = links.asSequence()
        .filter { it.professionalId == professionalId }
        .map { it.serviceId }
        .toHashSet()
    if (allowedIds.isEmpty()) return emptyList()
    return services.filter { activeOf(it) && idOf(it) in allowedIds }
}

/** Sobrecarga direta para o modelo de domínio [Service]. */
fun eligibleServicesForProfessional(
    services: List<Service>,
    professionalId: String,
    links: Collection<ProfessionalServiceLink>,
): List<Service> = eligibleServicesForProfessional(
    services = services,
    professionalId = professionalId,
    links = links,
    idOf = { it.id },
    activeOf = { true },
)

/** Filtra os serviços ativos que ao menos um profissional ativo realiza, preservando a ordem. */
fun <S, P> offerableServices(
    services: List<S>,
    professionals: List<P>,
    links: Collection<ProfessionalServiceLink>,
    serviceIdOf: (S) -> String,
    serviceActiveOf: (S) -> Boolean,
    professionalIdOf: (P) -> String,
    professionalActiveOf: (P) -> Boolean,
): List<S> {
    if (services.isEmpty() || professionals.isEmpty() || links.isEmpty()) return emptyList()
    val activeProfessionalIds = professionals.asSequence()
        .filter(professionalActiveOf)
        .map(professionalIdOf)
        .toHashSet()
    if (activeProfessionalIds.isEmpty()) return emptyList()
    val coveredServiceIds = links.asSequence()
        .filter { it.professionalId in activeProfessionalIds }
        .map { it.serviceId }
        .toHashSet()
    if (coveredServiceIds.isEmpty()) return emptyList()
    return services.filter { serviceActiveOf(it) && serviceIdOf(it) in coveredServiceIds }
}

/** Sobrecarga direta para os modelos de domínio [Service] e [Professional]. */
fun offerableServices(
    services: List<Service>,
    professionals: List<Professional>,
    links: Collection<ProfessionalServiceLink>,
): List<Service> = offerableServices(
    services = services,
    professionals = professionals,
    links = links,
    serviceIdOf = { it.id },
    serviceActiveOf = { true },
    professionalIdOf = { it.id },
    professionalActiveOf = { it.active },
)
