package com.barberflow.app.barbearia

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import java.text.Collator
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val CLIENT_LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")
private val COMBINING_DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
private val WHITESPACE = Regex("\\s+")
private val SHORT_MONTHS_PT_BR = listOf(
    "jan", "fev", "mar", "abr", "mai", "jun",
    "jul", "ago", "set", "out", "nov", "dez",
)
private val CLIENT_SHORT_WEEKDAYS_PT_BR = listOf("Seg", "Ter", "Qua", "Qui", "Sex", "Sáb", "Dom")
private val CLIENT_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private const val STATUS_CONFIRMED = "CONFIRMED"
private const val SHORT_STATUS_WEEKDAY_MAX_DAYS = 6L

internal data class ClientStatusLabel(
    val text: String,
    val isToday: Boolean,
)

internal val EMPTY_CLIENT_STATUS = ClientStatusLabel(
    text = "",
    isToday = false,
)

/** Tinge o avatar do cliente somente quando há status de próximo horário visível à direita. */
internal fun shouldTintClientAvatar(status: ClientStatusLabel): Boolean = status.text.isNotEmpty()

internal data class ClientVisitSummary(
    val text: String,
    val hasUpcoming: Boolean,
    val isTodayUpcoming: Boolean,
)

internal val NEW_CLIENT_SUMMARY = ClientVisitSummary(
    text = "Novo cliente",
    hasUpcoming = false,
    isTodayUpcoming = false,
)

/** Remove acentos, espaços extras e diferenças de maiúsculas para busca em pt-BR. */
internal fun normalizeSearchText(value: String): String {
    val decomposed = Normalizer.normalize(value.trim(), Normalizer.Form.NFD)
    return COMBINING_DIACRITICS.replace(decomposed, "").lowercase(CLIENT_LOCALE_PT_BR)
}

/** Mantém apenas dígitos ASCII (0-9). */
internal fun digitsOnly(value: String): String = buildString(value.length) {
    for (ch in value) {
        if (ch in '0'..'9') append(ch)
    }
}

internal const val MIN_PHONE_DIGITS = 8
internal const val MAX_PHONE_DIGITS = 15

/**
 * Valida o telefone do cliente: vazio continua permitido; se preenchido, não aceita letras
 * e exige de 8 a 15 dígitos (0-9).
 */
internal fun isValidClientPhone(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed.any { it.isLetter() }) return false
    return digitsOnly(trimmed).length in MIN_PHONE_DIGITS..MAX_PHONE_DIGITS
}

/** Remove o DDI brasileiro `55` quando o número tem 12 ou 13 dígitos começando com `55` (mesma regra de [formatPhone]). */
internal fun stripBrazilDdi(digits: String): String = when {
    (digits.length == 12 || digits.length == 13) && digits.startsWith("55") -> digits.drop(2)
    else -> digits
}

/** Extrai apenas os dígitos ASCII do telefone, removendo o DDI brasileiro `55` quando aplicável. */
internal fun normalizedPhoneDigits(raw: String): String = stripBrazilDdi(digitsOnly(raw))

/** Compara dígitos do telefone com a busca de dígitos com e sem o DDI brasileiro `55`. */
internal fun phoneMatchesDigitQuery(phone: String, queryDigits: String): Boolean {
    if (queryDigits.isEmpty()) return false
    val phoneDigits = digitsOnly(phone)
    if (phoneDigits.isEmpty()) return false
    val queryWithoutDdi = stripBrazilDdi(queryDigits)
    val phoneWithoutDdi = stripBrazilDdi(phoneDigits)
    return phoneDigits.contains(queryDigits) ||
        phoneWithoutDdi.contains(queryWithoutDdi) ||
        phoneDigits.contains(queryWithoutDdi) ||
        phoneWithoutDdi.contains(queryDigits)
}

/**
 * Procura outro cliente cadastrado com os mesmos dígitos de telefone (ignorando máscara e DDI 55).
 * Telefone vazio não compara. Ao editar um cliente, informe [excludeClientId] e [originalPhone]
 * para comparar apenas quando o telefone foi alterado.
 */
internal fun findDuplicateClientByPhone(
    phone: String,
    clients: List<ClientEntity>,
    excludeClientId: String? = null,
    originalPhone: String? = null,
): ClientEntity? {
    val targetDigits = normalizedPhoneDigits(phone)
    if (targetDigits.isEmpty()) return null
    if (excludeClientId != null && originalPhone != null && normalizedPhoneDigits(originalPhone) == targetDigits) {
        return null
    }
    return clients.firstOrNull { candidate ->
        candidate.id != excludeClientId &&
            normalizedPhoneDigits(candidate.phone) == targetDigits
    }
}

internal fun formatDuplicatePhoneWarning(clientName: String): String =
    "Já existe um cliente com esse telefone: ${clientName.trim()}."

/** Ordena clientes em ordem alfabética pt-BR sem jogar minúsculas nem acentos para o fim da lista. */
internal fun sortClientsForDisplay(clients: List<ClientEntity>): List<ClientEntity> {
    if (clients.size <= 1) return clients
    val collator = Collator.getInstance(CLIENT_LOCALE_PT_BR).apply {
        strength = Collator.SECONDARY
        decomposition = Collator.CANONICAL_DECOMPOSITION
    }
    return clients.sortedWith { a, b ->
        val nameA = a.name.trim()
        val nameB = b.name.trim()
        val byLocale = collator.compare(nameA, nameB)
        if (byLocale != 0) return@sortedWith byLocale
        val byExactName = nameA.compareTo(nameB)
        if (byExactName != 0) return@sortedWith byExactName
        a.id.compareTo(b.id)
    }
}

/** Filtra clientes por nome ou telefone sem diferenciar acento, maiúscula, máscara ou DDI 55. */
internal fun filterClients(clients: List<ClientEntity>, query: String): List<ClientEntity> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return clients
    val normalizedQuery = normalizeSearchText(trimmed)
    val queryDigits = digitsOnly(trimmed)
    val matchByPhoneDigits = queryDigits.isNotEmpty() && normalizedQuery.none { it.isLetter() }
    return clients.filter { client ->
        normalizeSearchText(client.name).contains(normalizedQuery) ||
            normalizeSearchText(client.phone).contains(normalizedQuery) ||
            (matchByPhoneDigits && phoneMatchesDigitQuery(client.phone, queryDigits))
    }
}

/** Formata telefones brasileiros mantendo números estrangeiros ou parciais sem destruir o texto salvo. */
internal fun formatPhone(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed.any { it.isLetter() }) return trimmed
    val digits = digitsOnly(trimmed)
    if (trimmed.startsWith("+") && !digits.startsWith("55")) return trimmed
    val local = stripBrazilDdi(digits)
    return when (local.length) {
        11 -> "(${local.substring(0, 2)}) ${local.substring(2, 7)}-${local.substring(7)}"
        10 -> "(${local.substring(0, 2)}) ${local.substring(2, 6)}-${local.substring(6)}"
        9 -> "${local.substring(0, 5)}-${local.substring(5)}"
        8 -> "${local.substring(0, 4)}-${local.substring(4)}"
        else -> trimmed
    }
}

/** Extrai 1 ou 2 iniciais maiúsculas para o avatar circular, ignorando emojis e símbolos por code point. */
internal fun nameInitials(name: String, maxChars: Int = 2): String {
    fun firstLetterOrDigit(part: String): String? {
        var index = 0
        while (index < part.length) {
            val codePoint = Character.codePointAt(part, index)
            if (Character.isLetterOrDigit(codePoint)) {
                return String(Character.toChars(codePoint))
            }
            index += Character.charCount(codePoint)
        }
        return null
    }

    val initials = name.trim()
        .split(WHITESPACE)
        .mapNotNull { firstLetterOrDigit(it) }
    if (initials.isEmpty()) return "?"
    if (maxChars <= 1 || initials.size == 1) {
        return initials.first().uppercase(CLIENT_LOCALE_PT_BR)
    }
    return "${initials.first()}${initials.last()}".uppercase(CLIENT_LOCALE_PT_BR)
}

/** Data curta em pt-BR sem ponto no mês (ex.: "28 nov", "3 dez"). */
internal fun formatShortDayMonth(date: LocalDate): String =
    "${date.dayOfMonth} ${SHORT_MONTHS_PT_BR[date.monthValue - 1]}"

/**
 * Deriva a linha de histórico/retorno do cliente a partir dos agendamentos confirmados no fuso da agenda:
 * último início < agora = "Veio"; primeiro início >= agora = "volta"; "Novo cliente" sem nenhum confirmado.
 */
internal fun buildClientVisitSummary(
    clientId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): ClientVisitSummary {
    val confirmed = appointments.filter { it.clientId == clientId && it.status == STATUS_CONFIRMED }
    return summarizeConfirmedAppointments(confirmed, nowEpochMs, zone)
}

/** Calcula em uma passada o resumo de visitas de todos os clientes que possuem agendamentos confirmados. */
internal fun buildClientVisitSummaries(
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): Map<String, ClientVisitSummary> {
    if (appointments.isEmpty()) return emptyMap()
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    return appointments
        .filter { it.status == STATUS_CONFIRMED }
        .groupBy { it.clientId }
        .mapValues { (_, list) -> summarizeConfirmedAppointments(list, nowEpochMs, zone, today) }
}

private fun summarizeConfirmedAppointments(
    confirmed: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
    today: LocalDate = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate(),
): ClientVisitSummary {
    if (confirmed.isEmpty()) return NEW_CLIENT_SUMMARY
    var lastPastMs: Long? = null
    var nextUpcomingMs: Long? = null
    for (appointment in confirmed) {
        val start = appointment.startsAtEpochMs
        if (start < nowEpochMs) {
            if (lastPastMs == null || start > lastPastMs) lastPastMs = start
        } else {
            if (nextUpcomingMs == null || start < nextUpcomingMs) nextUpcomingMs = start
        }
    }
    val lastDate = lastPastMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val nextDate = nextUpcomingMs?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val text = when {
        lastDate != null && nextDate != null ->
            "Veio ${formatShortDayMonth(lastDate)} · volta ${formatShortDayMonth(nextDate)}"
        lastDate != null ->
            "Veio ${formatShortDayMonth(lastDate)}"
        nextDate != null ->
            "Volta ${formatShortDayMonth(nextDate)}"
        else ->
            NEW_CLIENT_SUMMARY.text
    }
    return ClientVisitSummary(
        text = text,
        hasUpcoming = nextDate != null,
        isTodayUpcoming = nextDate != null && nextDate == today,
    )
}

/**
 * Deriva o estado curto exibido à direita da linha do cliente na lista:
 * - "Hoje, HH:mm" quando há horário confirmado hoje (primeiro de hoje ainda não passado; se todos de hoje já passaram, o último de hoje);
 * - "Amanhã, HH:mm" para o dia seguinte;
 * - "Qui, 18 dez" para os próximos 6 dias (2 a 6 dias à frente);
 * - "Volta 16 dez" para datas além disso;
 * - vazio quando não há horário confirmado hoje nem no futuro.
 * Agendamentos cancelados são ignorados.
 */
internal fun buildClientStatus(
    clientId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): ClientStatusLabel {
    val confirmed = appointments.filter { it.clientId == clientId && it.status == STATUS_CONFIRMED }
    return summarizeClientStatus(confirmed, nowEpochMs, zone)
}

/** Calcula em uma passada o estado curto de todos os clientes que possuem agendamentos confirmados. */
internal fun buildClientStatuses(
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): Map<String, ClientStatusLabel> {
    if (appointments.isEmpty()) return emptyMap()
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    return appointments
        .filter { it.status == STATUS_CONFIRMED }
        .groupBy { it.clientId }
        .mapValues { (_, list) -> summarizeClientStatus(list, nowEpochMs, zone, today) }
}

private fun summarizeClientStatus(
    confirmed: List<AppointmentEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
    today: LocalDate = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate(),
): ClientStatusLabel {
    if (confirmed.isEmpty()) return EMPTY_CLIENT_STATUS

    var firstTodayUpcomingMs: Long? = null
    var lastTodayPastMs: Long? = null
    var nextFutureMs: Long? = null

    for (appointment in confirmed) {
        val start = appointment.startsAtEpochMs
        val date = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
        if (date == today) {
            if (start >= nowEpochMs) {
                if (firstTodayUpcomingMs == null || start < firstTodayUpcomingMs) {
                    firstTodayUpcomingMs = start
                }
            } else {
                if (lastTodayPastMs == null || start > lastTodayPastMs) {
                    lastTodayPastMs = start
                }
            }
        } else if (date.isAfter(today)) {
            if (nextFutureMs == null || start < nextFutureMs) {
                nextFutureMs = start
            }
        }
    }

    val todayMs = firstTodayUpcomingMs ?: lastTodayPastMs
    if (todayMs != null) {
        val time = Instant.ofEpochMilli(todayMs).atZone(zone).toLocalTime()
        return ClientStatusLabel(
            text = "Hoje, ${time.format(CLIENT_TIME_FORMATTER)}",
            isToday = true,
        )
    }

    val futureMs = nextFutureMs ?: return EMPTY_CLIENT_STATUS
    val futureZoned = Instant.ofEpochMilli(futureMs).atZone(zone)
    val futureDate = futureZoned.toLocalDate()
    val daysAhead = ChronoUnit.DAYS.between(today, futureDate)
    val text = when {
        daysAhead == 1L -> "Amanhã, ${futureZoned.toLocalTime().format(CLIENT_TIME_FORMATTER)}"
        daysAhead in 2L..SHORT_STATUS_WEEKDAY_MAX_DAYS ->
            "${CLIENT_SHORT_WEEKDAYS_PT_BR[futureDate.dayOfWeek.value - 1]}, ${formatShortDayMonth(futureDate)}"
        else -> "Volta ${formatShortDayMonth(futureDate)}"
    }
    return ClientStatusLabel(
        text = text,
        isToday = false,
    )
}
