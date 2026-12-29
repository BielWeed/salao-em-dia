package com.barberflow.app.barbearia

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.text.Normalizer
import java.util.Locale

internal const val MAX_SERVICE_PRICE_CENTS = 9_999_999L
internal const val SERVICE_PRICE_INVALID_MESSAGE = "Informe um preço válido (ex.: 35,00)."
internal const val SERVICE_PRICE_MAX_MESSAGE = "O preço máximo é R$ 99.999,99."
internal const val DUPLICATE_SERVICE_NAME_MESSAGE = "Já existe um serviço com esse nome."
internal const val DUPLICATE_PROFESSIONAL_NAME_MESSAGE = "Já existe um profissional com esse nome."

private val BARBEARIA_LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")
private val CATALOG_COMBINING_DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
private val CATALOG_EXTRA_MARKS = Regex("[\\uFE0E\\uFE0F\\u20E3]+")

private fun isDisallowedControlChar(ch: Char): Boolean =
    ch <= '\u0008' || ch in '\u000E'..'\u001F' || ch in '\u007F'..'\u0084' || ch in '\u0086'..'\u009F'

/**
 * Remove caracteres de controle C0/DEL/C1 (exceto `\t`, `\n`, `\u000B`, `\u000C`, `\r`, `\u0085`)
 * e marcas invisíveis/bidi, delegando as marcas para [stripInvisibleFormatMarks]. Com
 * [preserveZwj] = true (padrão), preserva emojis compostos por ZWJ em nomes.
 */
internal fun stripControlAndInvisibleMarks(raw: String, preserveZwj: Boolean = true): String {
    val withoutInvisible = stripInvisibleFormatMarks(raw, preserveZwj = preserveZwj)
    var firstBad = -1
    for (i in 0 until withoutInvisible.length) {
        if (isDisallowedControlChar(withoutInvisible[i])) {
            firstBad = i
            break
        }
    }
    if (firstBad < 0) return withoutInvisible
    return buildString(withoutInvisible.length - 1) {
        append(withoutInvisible, 0, firstBad)
        for (i in firstBad + 1 until withoutInvisible.length) {
            val ch = withoutInvisible[i]
            if (!isDisallowedControlChar(ch)) append(ch)
        }
    }
}
private const val STATUS_CONFIRMED = "CONFIRMED"

private val SHORT_WEEKDAYS_UPPER = listOf("Seg", "Ter", "Qua", "Qui", "Sex", "Sáb", "Dom")
private val SHORT_WEEKDAYS_LOWER = listOf("seg", "ter", "qua", "qui", "sex", "sáb", "dom")
private val PRICE_WITH_COMMA = Regex("^(\\d+|\\d{1,3}(\\.\\d{3})+),(\\d{1,2})$")
private val PRICE_WITH_DOT = Regex("^(\\d+)\\.(\\d{1,2})$")
private val PRICE_INTEGER = Regex("^\\d+$")
private val REAIS_PREFIX = Regex("^[Rr]\\$(?:${SEARCH_WHITESPACE.pattern})?")

/** Formata centavos em reais no padrão do desenho ("R$ 35", "R$ 35,50", "R$ 1.250"). */
internal fun formatPriceReais(priceCents: Long): String {
    val negative = priceCents < 0
    val absCents = if (negative) {
        if (priceCents == Long.MIN_VALUE) Long.MAX_VALUE else -priceCents
    } else {
        priceCents
    }
    val reais = formatThousandsPtBr(absCents / 100L)
    val cents = absCents % 100L
    val prefix = if (negative) "-R$ " else "R$ "
    return if (cents == 0L) "$prefix$reais"
    else "$prefix$reais,${cents.toString().padStart(2, '0')}"
}

/** Formata centavos para edição em campo de texto ("35,00", "19,90"). */
internal fun formatPriceInput(priceCents: Long): String {
    val safe = priceCents.coerceAtLeast(0L)
    val reais = safe / 100L
    val cents = safe % 100L
    return "$reais,${cents.toString().padStart(2, '0')}"
}

internal sealed interface PriceParseResult {
    data class Valid(val cents: Long) : PriceParseResult
    data object Invalid : PriceParseResult
    data object ExceedsMax : PriceParseResult
}

/**
 * Converte texto em reais ("35", "35,50", "35.50", "1.250,50", "R$ 35,00") para centavos não negativos
 * até [MAX_SERVICE_PRICE_CENTS] (R$ 99.999,99), diferenciando formato inválido de valor acima do teto.
 */
internal fun parsePriceResult(raw: String): PriceParseResult {
    val sanitized = stripControlAndInvisibleMarks(raw, preserveZwj = false).trimUnicodeSpaces()
    val cleaned = REAIS_PREFIX.replace(sanitized, "").trimUnicodeSpaces()
    if (cleaned.isEmpty()) return PriceParseResult.Invalid
    val (intPart, fracPart) = PRICE_WITH_COMMA.matchEntire(cleaned)?.let { match ->
        match.groupValues[1].replace(".", "") to match.groupValues[3]
    } ?: PRICE_WITH_DOT.matchEntire(cleaned)?.let { match ->
        match.groupValues[1] to match.groupValues[2]
    } ?: PRICE_INTEGER.matchEntire(cleaned)?.let { cleaned to "00" }
        ?: return PriceParseResult.Invalid

    val normalizedInt = intPart.trimStart('0').ifEmpty { "0" }
    val cents = fracPart.padEnd(2, '0').toLongOrNull() ?: return PriceParseResult.Invalid
    val reais = normalizedInt.toLongOrNull() ?: return PriceParseResult.ExceedsMax
    if (reais > MAX_SERVICE_PRICE_CENTS / 100L) return PriceParseResult.ExceedsMax
    val total = reais * 100L + cents
    if (total > MAX_SERVICE_PRICE_CENTS) return PriceParseResult.ExceedsMax
    return PriceParseResult.Valid(total)
}

/**
 * Converte texto em reais ("35", "35,50", "35.50", "1.250,50", "R$ 35,00") para centavos não negativos
 * até R$ 99.999,99 (`9_999_999` centavos).
 * Retorna `null` se vazio, negativo, com mais de duas casas decimais, acima do teto ou malformado.
 */
internal fun parsePriceCents(raw: String): Long? =
    (parsePriceResult(raw) as? PriceParseResult.Valid)?.cents

/** Devolve a mensagem de erro do campo de preço, ou `null` se o valor for válido. */
internal fun servicePriceErrorMessage(raw: String): String? = when (parsePriceResult(raw)) {
    is PriceParseResult.Valid -> null
    PriceParseResult.ExceedsMax -> SERVICE_PRICE_MAX_MESSAGE
    PriceParseResult.Invalid -> SERVICE_PRICE_INVALID_MESSAGE
}

/**
 * Normaliza nome de serviço/profissional/cliente para detecção de duplicidade e validação de branco:
 * remove controles C0/DEL/C1 (exceto `\t`, `\n`, `\u000B`, `\u000C`, `\r`, `\u0085`), marcas
 * invisíveis/bidi e seletores de variação, colapsa espaços Unicode (inclusive nas pontas e
 * `\u000B`/`\u000C`/`\u0085`), remove acentos e ignora maiúsculas/minúsculas.
 */
internal fun normalizeCatalogName(name: String): String {
    val withoutInvisible = CATALOG_EXTRA_MARKS.replace(
        stripControlAndInvisibleMarks(name, preserveZwj = false),
        "",
    )
    val collapsed = SEARCH_WHITESPACE.replace(withoutInvisible.trimUnicodeSpaces(), " ")
    val decomposed = Normalizer.normalize(collapsed, Normalizer.Form.NFD)
    return CATALOG_COMBINING_DIACRITICS.replace(decomposed, "").lowercase(BARBEARIA_LOCALE_PT_BR)
}

/**
 * Remove controles C0/DEL/C1 (exceto espaços/quebras permitidos), marcas invisíveis/bidi
 * (preservando ZWJ quando há texto visível, para emojis compostos) e espaços Unicode nas pontas.
 * Devolve `""` se não restar conteúdo visível.
 */
internal fun trimCatalogName(raw: String): String {
    val cleaned = stripControlAndInvisibleMarks(raw, preserveZwj = true).trimUnicodeSpaces()
    if (cleaned.isEmpty()) return ""
    return if (hasCatalogNameText(cleaned)) cleaned else ""
}

/** Indica se o nome possui conteúdo visível após remover controles, marcas invisíveis/bidi, seletores de variação e espaços Unicode. */
internal fun hasCatalogNameText(name: String): Boolean = normalizeCatalogName(name).isNotEmpty()

/** Indica se já existe outro serviço com o mesmo nome normalizado (ignorando [excludingId] ao editar). */
internal fun hasDuplicateServiceName(
    candidateName: String,
    services: List<ServiceEntity>,
    excludingId: String? = null,
): Boolean {
    val normalized = normalizeCatalogName(candidateName)
    if (normalized.isEmpty()) return false
    return services.any { service ->
        service.id != excludingId && normalizeCatalogName(service.name) == normalized
    }
}

/** Indica se já existe outro profissional com o mesmo nome normalizado (ignorando [excludingId] ao editar). */
internal fun hasDuplicateProfessionalName(
    candidateName: String,
    professionals: List<ProfessionalEntity>,
    excludingId: String? = null,
): Boolean {
    val normalized = normalizeCatalogName(candidateName)
    if (normalized.isEmpty()) return false
    return professionals.any { professional ->
        professional.id != excludingId && normalizeCatalogName(professional.name) == normalized
    }
}

/** Conta agendamentos futuros `CONFIRMED` (`startsAtEpochMs > nowEpochMs`) de um serviço. */
internal fun countFutureConfirmedAppointmentsForService(
    serviceId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
): Int = appointments.count { appointment ->
    appointment.serviceId == serviceId &&
        appointment.status == STATUS_CONFIRMED &&
        appointment.startsAtEpochMs > nowEpochMs
}

/**
 * Conta agendamentos futuros `CONFIRMED` do serviço que têm preço GUARDADO (`priceFrozen || priceCents > 0`): são os que continuam
 * com o preço antigo quando o serviço é reajustado. Os demais seguem o preço atual (`effectivePriceCents`).
 * Com [newPriceCents], ficam de fora os que já estão guardados com esse mesmo valor (não mudam para o cliente).
 */
internal fun countFutureFrozenPriceAppointmentsForService(
    serviceId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
    newPriceCents: Long? = null,
): Int = appointments.count { appointment ->
    appointment.serviceId == serviceId &&
        appointment.status == STATUS_CONFIRMED &&
        appointment.startsAtEpochMs > nowEpochMs &&
        (appointment.priceFrozen || appointment.priceCents > 0L) &&
        appointment.priceCents != newPriceCents
}

/** Conta agendamentos futuros `CONFIRMED` (`startsAtEpochMs > nowEpochMs`) de um profissional. */
internal fun countFutureConfirmedAppointmentsForProfessional(
    professionalId: String,
    appointments: List<AppointmentEntity>,
    nowEpochMs: Long,
): Int = appointments.count { appointment ->
    appointment.professionalId == professionalId &&
        appointment.status == STATUS_CONFIRMED &&
        appointment.startsAtEpochMs > nowEpochMs
}

/** Mensagem do diálogo de confirmação ao desativar serviço ou pausar profissional com horários futuros. */
internal fun deactivateWithFutureAppointmentsMessage(name: String, futureCount: Int): String =
    if (futureCount == 1) {
        "$name tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?"
    } else {
        "$name tem $futureCount horários marcados. Eles continuam valendo, mas não poderão ser remarcados enquanto estiver desativado. Desativar mesmo assim?"
    }

/** Aviso simples exibido ao alterar o preço de um serviço que já possui horários futuros confirmados. */
internal fun servicePriceChangedWithFutureAppointmentsMessage(futureCount: Int): String =
    if (futureCount == 1) {
        "Serviço salvo. 1 horário já marcado continua com o preço antigo."
    } else {
        "Serviço salvo. Os $futureCount horários já marcados continuam com o preço antigo."
    }

/** Valida a duração de um serviço (1 a 1440 minutos, mesma regra de `domain.Service`). */
internal fun parseDurationMinutes(raw: String): Int? =
    stripControlAndInvisibleMarks(raw, preserveZwj = false)
        .trimUnicodeSpaces()
        .toIntOrNull()
        ?.takeIf { it in 1..1440 }

/** Formata a duração em minutos para exibição nos cartões ("30 min"). */
internal fun formatDuration(durationMinutes: Int): String = "$durationMinutes min"

/** Formata um minuto do dia (0..1440) no padrão do desenho ("9h", "9h30", "18h", "24h"). */
internal fun formatShortHour(minute: Int): String {
    val clamped = minute.coerceIn(0, 1440)
    val hours = clamped / 60
    val mins = clamped % 60
    return if (mins == 0) "${hours}h" else "${hours}h${mins.toString().padStart(2, '0')}"
}

/**
 * Compacta dias ISO (1=Seg..7=Dom) em forma legível com minúscula após o primeiro dia:
 * "Ter a sex", "Sex e sáb", "Seg, qua e sex", "Sáb".
 */
internal fun formatDaysCompact(days: Collection<Int>): String {
    val sorted = days.filter { it in 1..7 }.distinct().sorted()
    if (sorted.isEmpty()) return ""
    val runs = mutableListOf<IntRange>()
    var runStart = sorted.first()
    var runEnd = runStart
    for (index in 1 until sorted.size) {
        val day = sorted[index]
        if (day == runEnd + 1) {
            runEnd = day
        } else {
            runs += runStart..runEnd
            runStart = day
            runEnd = day
        }
    }
    runs += runStart..runEnd

    val parts = mutableListOf<String>()
    fun dayLabel(day: Int, isFirst: Boolean): String =
        if (isFirst) SHORT_WEEKDAYS_UPPER[day - 1] else SHORT_WEEKDAYS_LOWER[day - 1]

    for (range in runs) {
        val size = range.last - range.first + 1
        if (size >= 3) {
            val first = dayLabel(range.first, parts.isEmpty())
            val last = dayLabel(range.last, isFirst = false)
            parts += "$first a $last"
        } else {
            for (day in range) {
                parts += dayLabel(day, parts.isEmpty())
            }
        }
    }

    return when (parts.size) {
        1 -> parts[0]
        2 -> "${parts[0]} e ${parts[1]}"
        else -> "${parts.dropLast(1).joinToString(", ")} e ${parts.last()}"
    }
}

internal const val EMPTY_WORKING_HOURS_SUMMARY = "Sem expediente configurado"

/**
 * Resume o expediente semanal de um profissional para o cartão da Equipe
 * (ex.: "Ter a sex · 9h às 18h", "Horários variados", "Sem expediente configurado").
 */
internal fun formatWorkingHoursSummary(
    professionalId: String,
    workingHours: List<WorkingHoursEntity>,
): String {
    val own = workingHours.filter { it.professionalId == professionalId && it.dayOfWeek in 1..7 }
    return formatWorkingHoursSummaryFromOwn(own)
}

/**
 * Resume em uma única passada (`O(W)`) o expediente semanal de todos os profissionais com registros válidos em [workingHours].
 * Profissionais ausentes do mapa não têm expediente configurado ([EMPTY_WORKING_HOURS_SUMMARY]).
 */
internal fun buildWorkingHoursSummaries(
    workingHours: List<WorkingHoursEntity>,
): Map<String, String> {
    if (workingHours.isEmpty()) return emptyMap()
    return workingHours
        .filter { it.dayOfWeek in 1..7 }
        .groupBy { it.professionalId }
        .mapValues { (_, own) -> formatWorkingHoursSummaryFromOwn(own) }
}

private fun formatWorkingHoursSummaryFromOwn(own: List<WorkingHoursEntity>): String {
    if (own.isEmpty()) return EMPTY_WORKING_HOURS_SUMMARY

    val byDay = own
        .groupBy { it.dayOfWeek }
        .toSortedMap()
        .mapValues { (_, rows) -> mergeContiguousRanges(rows) }

    val groups = LinkedHashMap<List<Pair<Int, Int>>, MutableList<Int>>()
    for ((day, ranges) in byDay) {
        groups.getOrPut(ranges) { mutableListOf() }.add(day)
    }

    if (groups.size == 1) {
        val (ranges, days) = groups.entries.first()
        return "${formatDaysCompact(days)} · ${formatRanges(ranges)}"
    }

    if (groups.size == 2 && groups.keys.all { it.size == 1 }) {
        return groups.entries.joinToString(" · ") { (ranges, days) ->
            "${formatDaysCompact(days)} ${formatRanges(ranges)}"
        }
    }

    return "Horários variados"
}

private fun mergeContiguousRanges(rows: List<WorkingHoursEntity>): List<Pair<Int, Int>> {
    val sorted = rows.sortedWith(compareBy<WorkingHoursEntity>({ it.startMinute }, { it.endMinute }))
    val merged = mutableListOf<Pair<Int, Int>>()
    for (row in sorted) {
        val last = merged.lastOrNull()
        if (last != null && row.startMinute <= last.second) {
            merged[merged.lastIndex] = last.first to maxOf(last.second, row.endMinute)
        } else {
            merged += row.startMinute to row.endMinute
        }
    }
    return merged
}

private fun formatRanges(ranges: List<Pair<Int, Int>>): String =
    ranges.joinToString(", ") { (start, end) ->
        "${formatShortHour(start)} às ${formatShortHour(end)}"
    }

private fun formatThousandsPtBr(value: Long): String {
    val digits = value.toString()
    if (digits.length <= 3) return digits
    return buildString(digits.length + digits.length / 3) {
        val firstGroup = digits.length % 3
        if (firstGroup > 0) {
            append(digits, 0, firstGroup)
            append('.')
        }
        var index = firstGroup
        while (index < digits.length) {
            if (index > firstGroup) append('.')
            append(digits, index, index + 3)
            index += 3
        }
    }
}
