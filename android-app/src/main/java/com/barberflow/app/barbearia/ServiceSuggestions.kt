package com.barberflow.app.barbearia

/** Sugestão pronta de serviço de salão com nome e duração típica em minutos. */
data class ServiceSuggestion(
    val name: String,
    val durationMinutes: Int,
)

private val COLLAPSE_WHITESPACE = Regex("[\\s\\u00A0\\u2007\\u202F]+")

private val SALON_SERVICE_SUGGESTIONS: List<ServiceSuggestion> = listOf(
    ServiceSuggestion("Corte feminino", 60),
    ServiceSuggestion("Corte masculino", 30),
    ServiceSuggestion("Escova curto", 40),
    ServiceSuggestion("Escova longo", 60),
    ServiceSuggestion("Hidratação", 60),
    ServiceSuggestion("Coloração", 120),
    ServiceSuggestion("Retoque de raiz", 90),
    ServiceSuggestion("Mechas", 180),
    ServiceSuggestion("Progressiva", 180),
    ServiceSuggestion("Penteado", 60),
    ServiceSuggestion("Manicure", 40),
    ServiceSuggestion("Pedicure", 50),
    ServiceSuggestion("Mão e pé", 80),
    ServiceSuggestion("Esmaltação em gel", 60),
    ServiceSuggestion("Alongamento de unhas", 120),
    ServiceSuggestion("Design de sobrancelha", 30),
    ServiceSuggestion("Sobrancelha com henna", 45),
    ServiceSuggestion("Depilação buço", 15),
    ServiceSuggestion("Depilação perna inteira", 50),
    ServiceSuggestion("Maquiagem", 60),
    ServiceSuggestion("Limpeza de pele", 60),
)

private fun normalizeSuggestionKey(value: String): String =
    normalizeSearchText(value).replace(COLLAPSE_WHITESPACE, " ").trim()

/**
 * Devolve sugestões fixas de serviços de salão na ordem padrão, escondendo qualquer sugestão cujo nome
 * já exista em [existingNames] (comparação sem acento, sem maiúsculas e tolerante a espaços extras).
 */
fun salonServiceSuggestions(existingNames: List<String> = emptyList()): List<ServiceSuggestion> {
    if (existingNames.isEmpty()) return SALON_SERVICE_SUGGESTIONS
    val existingKeys = existingNames.mapTo(HashSet(existingNames.size)) { normalizeSuggestionKey(it) }
    return SALON_SERVICE_SUGGESTIONS.filter { normalizeSuggestionKey(it.name) !in existingKeys }
}
