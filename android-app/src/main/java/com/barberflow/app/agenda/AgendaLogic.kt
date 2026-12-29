package com.barberflow.app.agenda

import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.isReadableContactName
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.effectivePriceCents
import com.barberflow.app.data.eligibleServicesForProfessional
import com.barberflow.app.domain.ProfessionalServiceLink
import com.barberflow.app.domain.performs
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale

internal val AGENDA_LOCALE: Locale = Locale.forLanguageTag("pt-BR")
internal val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", AGENDA_LOCALE)
internal val DATE_BR_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy", AGENDA_LOCALE)
private val MONTH_YEAR_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM 'de' yyyy", AGENDA_LOCALE)
internal val BOOKING_CHIP_A11Y_SAME_YEAR_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEEE, d 'de' MMMM", AGENDA_LOCALE)
internal val BOOKING_CHIP_A11Y_FULL_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEEE, d 'de' MMMM 'de' yyyy", AGENDA_LOCALE)

internal const val STATUS_CONFIRMED = "CONFIRMED"
internal const val DEFAULT_CLIENT_NAME = "Cliente"
internal const val DEFAULT_PROFESSIONAL_NAME = "Profissional"
internal const val DEFAULT_SERVICE_NAME = "Serviço"
internal const val PAST_SLOT_ERROR_MESSAGE = "Esse horário já passou. Escolha outro."

@Volatile
internal var agendaNowEpochMs: () -> Long = System::currentTimeMillis

private val WHITESPACE_REGEX = Regex("[\\s\\u00A0\\u2007\\u202F]+")

internal enum class AgendaViewMode { DAY, WEEK }

internal fun parseAgendaViewMode(raw: String?): AgendaViewMode =
    AgendaViewMode.entries.firstOrNull { it.name == raw } ?: AgendaViewMode.DAY

internal fun parseIsoDateOrNull(raw: String?): LocalDate? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

internal fun parseIsoDateOrDefault(raw: String?, fallback: LocalDate): LocalDate =
    parseIsoDateOrNull(raw) ?: fallback

/** Data inicial de Novo agendamento: nunca abre antes de [today] no fuso salvo. */
internal fun initialBookingDate(requestedDateIso: String?, today: LocalDate): LocalDate {
    val parsed = parseIsoDateOrNull(requestedDateIso) ?: return today
    return maxOf(today, parsed)
}

internal fun formatRescheduleSuccessMessage(cancelledPendingReminder: Boolean): String =
    if (cancelledPendingReminder) {
        "Agendamento atualizado. O lembrete que estava marcado foi cancelado; crie outro se quiser."
    } else {
        "Agendamento atualizado."
    }

internal fun parseIsoTimeOrNull(raw: String?): LocalTime? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalTime.parse(it) }.getOrNull() }

internal fun safeDisplayName(raw: String?, fallback: String): String {
    if (raw == null) return fallback
    return contactDisplayName(raw).takeIf(::isReadableContactName) ?: fallback
}

internal data class AgendaDayChip(
    val date: LocalDate,
    val weekdayInitial: String,
    val weekdayShort: String,
    val dayOfMonth: Int,
    val isSelected: Boolean,
    val isToday: Boolean,
    val isPast: Boolean,
    val hasAppointments: Boolean,
)

internal data class BookingDayChip(
    val date: LocalDate,
    val label: String,
    val isSelected: Boolean,
    val contentDescription: String? = null,
)

internal data class AgendaAppointmentItem(
    val id: String,
    val date: LocalDate,
    val startsAt: LocalTime,
    val endsAt: LocalTime,
    val startsAtEpochMs: Long,
    val endsAtEpochMs: Long,
    val durationMinutes: Int,
    val clientName: String,
    val serviceName: String,
    val professionalName: String,
    val priceCents: Long?,
    val isCancelled: Boolean,
    val isPast: Boolean,
    val isNextUp: Boolean,
    val professionalId: String = "",
)

internal sealed interface AgendaTimelineRow {
    val sortTime: LocalTime
    val sortEpochMs: Long

    data class Booked(val item: AgendaAppointmentItem) : AgendaTimelineRow {
        override val sortTime: LocalTime get() = item.startsAt
        override val sortEpochMs: Long get() = item.startsAtEpochMs
    }

    data class FreeSlot(
        val date: LocalDate,
        val time: LocalTime,
        val endTime: LocalTime,
        val professionalId: String,
        val bookingTime: LocalTime? = time,
        val endsAtNextDayMidnight: Boolean = (endTime == LocalTime.MIDNIGHT),
        override val sortEpochMs: Long = Long.MAX_VALUE,
    ) : AgendaTimelineRow {
        override val sortTime: LocalTime get() = time

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FreeSlot) return false
            return date == other.date &&
                time == other.time &&
                endTime == other.endTime &&
                professionalId == other.professionalId &&
                bookingTime == other.bookingTime &&
                endsAtNextDayMidnight == other.endsAtNextDayMidnight
        }

        override fun hashCode(): Int {
            var result = date.hashCode()
            result = 31 * result + time.hashCode()
            result = 31 * result + endTime.hashCode()
            result = 31 * result + professionalId.hashCode()
            result = 31 * result + (bookingTime?.hashCode() ?: 0)
            result = 31 * result + endsAtNextDayMidnight.hashCode()
            return result
        }
    }
}

internal data class FreeSlotRange(
    val start: LocalTime,
    val end: LocalTime,
    val endsAtNextDayMidnight: Boolean = (end == LocalTime.MIDNIGHT),
)

internal fun isNextDayMidnight(date: LocalDate, endEpochMs: Long, zone: ZoneId): Boolean {
    val endZoned = Instant.ofEpochMilli(endEpochMs).atZone(zone)
    return endZoned.toLocalDate() == date.plusDays(1) && endZoned.toLocalTime() == LocalTime.MIDNIGHT
}

internal fun formatEndTimeLabel(endTime: LocalTime, endsAtNextDayMidnight: Boolean): String =
    if (endsAtNextDayMidnight && endTime == LocalTime.MIDNIGHT) "24:00" else endTime.format(TIME_FORMATTER)

/** Segunda-feira de referência usada para indexar páginas semanais na faixa de dias da Agenda. */
internal val AGENDA_WEEK_ANCHOR: LocalDate = LocalDate.of(1970, 1, 5)
internal const val AGENDA_WEEK_PAGE_COUNT: Int = 10_400

/** Faixa de anos do seletor da Agenda: cobre 1900..2100 e a última semana do pager (2169). */
internal val AGENDA_YEAR_RANGE: IntRange =
    1900..maxOf(
        2100,
        AGENDA_WEEK_ANCHOR.plusWeeks((AGENDA_WEEK_PAGE_COUNT - 1).toLong()).plusDays(6).year,
    )
internal val AGENDA_MIN_DATE: LocalDate = LocalDate.of(AGENDA_YEAR_RANGE.first, 1, 1)
internal val AGENDA_MAX_DATE: LocalDate = LocalDate.of(AGENDA_YEAR_RANGE.last, 12, 31)

internal fun clampAgendaDate(date: LocalDate): LocalDate = when {
    date.isBefore(AGENDA_MIN_DATE) -> AGENDA_MIN_DATE
    date.isAfter(AGENDA_MAX_DATE) -> AGENDA_MAX_DATE
    else -> date
}

/** Devolve o intervalo segunda-feira..domingo (inclusive) da semana que contém [date]. */
internal fun weekRange(date: LocalDate): Pair<LocalDate, LocalDate> {
    val monday = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    return monday to monday.plusDays(6)
}

internal fun weekPageForDate(date: LocalDate): Int {
    val monday = weekRange(date).first
    val weeks = ChronoUnit.WEEKS.between(AGENDA_WEEK_ANCHOR, monday).toInt()
    return weeks.coerceIn(0, AGENDA_WEEK_PAGE_COUNT - 1)
}

internal fun weekMondayForPage(page: Int): LocalDate =
    AGENDA_WEEK_ANCHOR.plusWeeks(page.coerceIn(0, AGENDA_WEEK_PAGE_COUNT - 1).toLong())

private fun formatGapEndForDisplay(
    date: LocalDate,
    endEpochMs: Long,
    zone: ZoneId,
    dayAfterNextStartEpochMs: Long,
): Pair<LocalTime, Boolean> =
    if (endEpochMs >= dayAfterNextStartEpochMs) {
        LocalTime.MIDNIGHT to true
    } else {
        Instant.ofEpochMilli(endEpochMs).atZone(zone).toLocalTime() to
            isNextDayMidnight(date, endEpochMs, zone)
    }

/**
 * Calcula os intervalos livres reais `[start, end)` de [professionalId] em [date] (no fuso [zone]):
 * janelas de expediente do profissional naquele dia (mesmo cálculo de `freeSlots`) menos folgas/bloqueios
 * e agendamentos `CONFIRMED` dele, cortando o início em [nowEpochMs] quando já tiver passado e descartando
 * buracos menores que [minDurationMs].
 */
internal fun freeGaps(
    date: LocalDate,
    professionalId: String,
    zone: ZoneId,
    nowEpochMs: Long,
    workingHours: List<WorkingHoursEntity>,
    timeBlocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    minDurationMs: Long,
): List<FreeSlotRange> {
    val ranges = freeGapEpochRanges(
        date = date,
        professionalId = professionalId,
        zone = zone,
        nowEpochMs = nowEpochMs,
        workingHours = workingHours,
        timeBlocks = timeBlocks,
        appointments = appointments,
        minDurationMs = minDurationMs,
    )
    if (ranges.isEmpty()) return emptyList()
    val dayAfterNextStartEpochMs = date.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
    return ranges.map { (startMs, endMs) ->
        val (endTime, endsAtNextDayMidnight) = formatGapEndForDisplay(
            date = date,
            endEpochMs = endMs,
            zone = zone,
            dayAfterNextStartEpochMs = dayAfterNextStartEpochMs,
        )
        FreeSlotRange(
            start = Instant.ofEpochMilli(startMs).atZone(zone).toLocalTime(),
            end = endTime,
            endsAtNextDayMidnight = endsAtNextDayMidnight,
        )
    }
}

private fun freeGapEpochRanges(
    date: LocalDate,
    professionalId: String,
    zone: ZoneId,
    nowEpochMs: Long,
    workingHours: List<WorkingHoursEntity>,
    timeBlocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    minDurationMs: Long,
): List<Pair<Long, Long>> {
    if (minDurationMs <= 0L || professionalId.isBlank()) return emptyList()

    val mergedWindows = mergedWorkingHourEpochRanges(workingHours, professionalId, date, zone)
    if (mergedWindows.isEmpty()) return emptyList()

    val nextDayStartEpochMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return freeGapEpochRangesFromWindows(
        mergedWindows = mergedWindows,
        professionalId = professionalId,
        nowEpochMs = nowEpochMs,
        timeBlocks = timeBlocks,
        appointments = appointments,
        minDurationMs = minDurationMs,
        nextDayStartEpochMs = nextDayStartEpochMs,
    )
}

private fun freeGapEpochRangesFromWindows(
    mergedWindows: List<Pair<Long, Long>>,
    professionalId: String,
    nowEpochMs: Long,
    timeBlocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    minDurationMs: Long,
    nextDayStartEpochMs: Long,
): List<Pair<Long, Long>> {
    val dayStart = mergedWindows.first().first
    val dayEnd = mergedWindows.last().second
    if (nowEpochMs >= nextDayStartEpochMs) return emptyList()
    val remainderMs = Math.floorMod(nowEpochMs, 60_000L)
    val cutoffMs = nowEpochMs + (60_000L - remainderMs)
    if (cutoffMs >= nextDayStartEpochMs) return emptyList()

    val busy = buildList {
        for (block in timeBlocks) {
            if (block.professionalId == professionalId &&
                block.endsAtEpochMs > block.startsAtEpochMs &&
                block.startsAtEpochMs < dayEnd &&
                block.endsAtEpochMs > dayStart
            ) {
                add(block.startsAtEpochMs to block.endsAtEpochMs)
            }
        }
        for (appointment in appointments) {
            if (appointment.professionalId == professionalId &&
                appointment.status == STATUS_CONFIRMED &&
                appointment.endsAtEpochMs > appointment.startsAtEpochMs &&
                appointment.startsAtEpochMs < dayEnd &&
                appointment.endsAtEpochMs > dayStart
            ) {
                add(appointment.startsAtEpochMs to appointment.endsAtEpochMs)
            }
        }
    }.sortedWith(compareBy<Pair<Long, Long>>({ it.first }, { it.second }))

    val gaps = mutableListOf<Pair<Long, Long>>()
    for ((from, until) in mergedWindows) {
        if (from >= nextDayStartEpochMs) break
        var cursor = maxOf(from, cutoffMs)
        if (cursor >= nextDayStartEpochMs) break
        if (until - cursor < minDurationMs) continue

        for ((busyStart, busyEnd) in busy) {
            if (busyEnd <= cursor) continue
            if (busyStart >= until) break
            if (busyStart > cursor) {
                val gapEnd = minOf(busyStart, until)
                if (gapEnd - cursor >= minDurationMs) {
                    gaps.add(cursor to gapEnd)
                }
            }
            cursor = maxOf(cursor, busyEnd)
            if (cursor >= until || cursor >= nextDayStartEpochMs) break
        }
        if (cursor < nextDayStartEpochMs && until - cursor >= minDurationMs) {
            gaps.add(cursor to until)
        }
    }
    return gaps
}

internal fun agendaHeaderOverline(selectedDate: LocalDate): String =
    selectedDate.format(MONTH_YEAR_FORMATTER)

internal fun weekdayInitialPtBr(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
    DayOfWeek.MONDAY -> "S"
    DayOfWeek.TUESDAY -> "T"
    DayOfWeek.WEDNESDAY -> "Q"
    DayOfWeek.THURSDAY -> "Q"
    DayOfWeek.FRIDAY -> "S"
    DayOfWeek.SATURDAY -> "S"
    DayOfWeek.SUNDAY -> "D"
}

internal fun weekdayShortPtBr(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
    DayOfWeek.MONDAY -> "Seg"
    DayOfWeek.TUESDAY -> "Ter"
    DayOfWeek.WEDNESDAY -> "Qua"
    DayOfWeek.THURSDAY -> "Qui"
    DayOfWeek.FRIDAY -> "Sex"
    DayOfWeek.SATURDAY -> "Sáb"
    DayOfWeek.SUNDAY -> "Dom"
}

internal fun monthShortPtBr(monthValue: Int): String = when (monthValue) {
    1 -> "jan"
    2 -> "fev"
    3 -> "mar"
    4 -> "abr"
    5 -> "mai"
    6 -> "jun"
    7 -> "jul"
    8 -> "ago"
    9 -> "set"
    10 -> "out"
    11 -> "nov"
    12 -> "dez"
    else -> ""
}

/**
 * Calcula o conjunto de datas entre [weekStart] e `weekStart + daysCount` que têm ao menos um
 * agendamento `CONFIRMED` (respeitando [professionalFilterId]). Independente de `selectedDate` e `today`.
 */
internal fun confirmedDatesInWeek(
    weekStart: LocalDate,
    appointments: List<AppointmentEntity>,
    zone: ZoneId,
    professionalFilterId: String? = null,
    daysCount: Int = 7,
): Set<LocalDate> {
    if (daysCount <= 0) return emptySet()
    val endExclusive = weekStart.plusDays(daysCount.toLong())
    val filter = professionalFilterId?.takeIf { it.isNotBlank() }
    val weekStartMs = weekStart.atStartOfDay(zone).toInstant().toEpochMilli()
    // +1 dia alem de endExclusive cobre zonas IANA com fall-back cruzando meia-noite para tras.
    val weekEndMs = endExclusive.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    val datesWithConfirmed = HashSet<LocalDate>(daysCount.coerceAtMost(16))
    for (appointment in appointments) {
        val startsAtMs = appointment.startsAtEpochMs
        if (startsAtMs < weekStartMs || startsAtMs >= weekEndMs) continue
        if (appointment.status != STATUS_CONFIRMED) continue
        if (filter != null && appointment.professionalId != filter) continue
        val date = Instant.ofEpochMilli(startsAtMs).atZone(zone).toLocalDate()
        if (!date.isBefore(weekStart) && date.isBefore(endExclusive)) {
            datesWithConfirmed.add(date)
        }
    }
    return datesWithConfirmed
}

/**
 * Monta uma faixa horizontal de dias a partir de [weekStart] usando o conjunto pré-calculado [datesWithConfirmed].
 */
internal fun buildAgendaWeekStrip(
    weekStart: LocalDate,
    selectedDate: LocalDate,
    today: LocalDate,
    datesWithConfirmed: Set<LocalDate>,
    daysCount: Int = 7,
): List<AgendaDayChip> {
    if (daysCount <= 0) return emptyList()
    return (0 until daysCount).map { offset ->
        val date = weekStart.plusDays(offset.toLong())
        AgendaDayChip(
            date = date,
            weekdayInitial = weekdayInitialPtBr(date.dayOfWeek),
            weekdayShort = weekdayShortPtBr(date.dayOfWeek),
            dayOfMonth = date.dayOfMonth,
            isSelected = date == selectedDate,
            isToday = date == today,
            isPast = date.isBefore(today),
            hasAppointments = date in datesWithConfirmed,
        )
    }
}

/**
 * Monta uma faixa horizontal de dias a partir de [weekStart] (por padrão os 7 dias Seg..Dom).
 * O ponto indicador (`hasAppointments`) conta apenas agendamentos `CONFIRMED` (respeitando [professionalFilterId]).
 */
internal fun buildAgendaWeekStrip(
    weekStart: LocalDate,
    selectedDate: LocalDate,
    today: LocalDate,
    appointments: List<AppointmentEntity>,
    zone: ZoneId,
    professionalFilterId: String? = null,
    daysCount: Int = 7,
): List<AgendaDayChip> {
    if (daysCount <= 0) return emptyList()
    val datesWithConfirmed = confirmedDatesInWeek(
        weekStart = weekStart,
        appointments = appointments,
        zone = zone,
        professionalFilterId = professionalFilterId,
        daysCount = daysCount,
    )
    return buildAgendaWeekStrip(
        weekStart = weekStart,
        selectedDate = selectedDate,
        today = today,
        datesWithConfirmed = datesWithConfirmed,
        daysCount = daysCount,
    )
}

/**
 * Monta a faixa horizontal de dias da Agenda começando na segunda-feira da semana de [selectedDate].
 * O ponto indicador (`hasAppointments`) conta apenas agendamentos `CONFIRMED` (respeitando [professionalFilterId]).
 */
internal fun buildAgendaDayStrip(
    selectedDate: LocalDate,
    today: LocalDate,
    appointments: List<AppointmentEntity>,
    zone: ZoneId,
    professionalFilterId: String? = null,
    daysCount: Int = 7,
): List<AgendaDayChip> = buildAgendaWeekStrip(
    weekStart = weekRange(selectedDate).first,
    selectedDate = selectedDate,
    today = today,
    appointments = appointments,
    zone = zone,
    professionalFilterId = professionalFilterId,
    daysCount = daysCount,
)

/**
 * Monta a faixa de dias tocáveis para Novo agendamento e Remarcar.
 * Garante que [selectedDate] apareça na lista mesmo quando escolhida no DatePicker para uma data distante.
 */
internal fun buildBookingDayStrip(
    selectedDate: LocalDate,
    today: LocalDate,
    daysCount: Int = 14,
): List<BookingDayChip> {
    if (daysCount <= 0) return emptyList()
    val effectiveSelected = maxOf(today, selectedDate)
    val dates = sortedSetOf<LocalDate>()
    for (offset in 0 until daysCount) {
        dates.add(today.plusDays(offset.toLong()))
    }
    dates.add(effectiveSelected)
    return dates.map { date ->
        BookingDayChip(
            date = date,
            label = formatBookingDayChipLabel(date, today),
            isSelected = date == effectiveSelected,
            contentDescription = formatBookingDayChipDescription(date, today),
        )
    }
}

internal fun formatBookingDayChipDescription(date: LocalDate, today: LocalDate): String? = when {
    date == today || date == today.plusDays(1) -> null
    date.year == today.year -> date.format(BOOKING_CHIP_A11Y_SAME_YEAR_FORMATTER)
    else -> date.format(BOOKING_CHIP_A11Y_FULL_FORMATTER)
}

internal fun formatBookingDayChipLabel(date: LocalDate, today: LocalDate): String = when {
    date == today -> "Hoje"
    date == today.plusDays(1) -> "Amanhã"
    date.year == today.year && date.month == today.month ->
        "${weekdayShortPtBr(date.dayOfWeek)}, ${date.dayOfMonth}"
    date.year == today.year ->
        "${weekdayShortPtBr(date.dayOfWeek)}, ${date.dayOfMonth} ${monthShortPtBr(date.monthValue)}"
    else -> date.format(DATE_BR_FORMATTER)
}

internal fun formatFriendlyDate(date: LocalDate, today: LocalDate): String = when {
    date == today -> "Hoje, ${date.dayOfMonth} de ${monthShortPtBr(date.monthValue)}"
    date == today.plusDays(1) -> "Amanhã, ${date.dayOfMonth} de ${monthShortPtBr(date.monthValue)}"
    date.year == today.year ->
        "${weekdayShortPtBr(date.dayOfWeek)}, ${date.dayOfMonth} de ${monthShortPtBr(date.monthValue)}"
    else ->
        "${weekdayShortPtBr(date.dayOfWeek)}, ${date.dayOfMonth} de ${monthShortPtBr(date.monthValue)} de ${date.year}"
}

internal fun formatWeekRangeLabel(selectedDate: LocalDate): String {
    val (start, end) = weekRange(selectedDate)
    return if (start.month == end.month) {
        "Semana de ${start.dayOfMonth} a ${end.dayOfMonth} de ${monthShortPtBr(end.monthValue)}"
    } else {
        "Semana de ${start.dayOfMonth} ${monthShortPtBr(start.monthValue)} a ${end.dayOfMonth} ${monthShortPtBr(end.monthValue)}"
    }
}

/**
 * Normaliza o filtro de profissional selecionado na Agenda: só vale quando há 2+ profissionais ativos
 * e o ID ainda pertence à lista ativa; caso contrário volta a `null` ("Todos").
 */
internal fun resolveEffectiveProfessionalFilter(
    activeProfessionals: List<ProfessionalEntity>,
    selectedFilterId: String?,
): String? {
    if (activeProfessionals.size < 2) return null
    val candidate = selectedFilterId?.takeIf { it.isNotBlank() } ?: return null
    return candidate.takeIf { id -> activeProfessionals.any { it.id == id } }
}

/**
 * Devolve o único profissional em foco na Agenda (único ativo cadastrado, ou filtrado por chip),
 * ou `null` quando não há exatamente um profissional em foco.
 */
internal fun resolveFocusedProfessionalId(
    activeProfessionals: List<ProfessionalEntity>,
    selectedFilterId: String?,
): String? = when (activeProfessionals.size) {
    0 -> null
    1 -> activeProfessionals.first().id
    else -> resolveEffectiveProfessionalFilter(activeProfessionals, selectedFilterId)
}

/**
 * Duração em ms do serviço ativo mais curto, usada como passo de horários livres na Agenda.
 * Quando [professionalId] é informado, considera apenas os serviços ativos que esse profissional realiza.
 */
internal fun shortestActiveServiceDurationMs(
    services: List<ServiceEntity>,
    professionalId: String? = null,
    professionalServices: Collection<ProfessionalServiceLink> = emptyList(),
): Long? {
    val candidates = if (professionalId == null) {
        services.filter { it.active }
    } else {
        eligibleServicesForProfessional(services, professionalId, professionalServices)
    }
    return candidates
        .filter { it.durationMinutes > 0 }
        .minOfOrNull { it.durationMinutes * 60_000L }
}

/**
 * Durações distintas em ms dos serviços ativos, em ordem crescente, para checar as grades livres da Agenda.
 * Quando [professionalId] é informado, considera apenas os serviços ativos que esse profissional realiza.
 */
internal fun activeServiceDurationsMs(
    services: List<ServiceEntity>,
    professionalId: String? = null,
    professionalServices: Collection<ProfessionalServiceLink> = emptyList(),
): List<Long> {
    val candidates = if (professionalId == null) {
        services.filter { it.active }
    } else {
        eligibleServicesForProfessional(services, professionalId, professionalServices)
    }
    return candidates.asSequence()
        .filter { it.durationMinutes > 0 }
        .map { it.durationMinutes * 60_000L }
        .distinct()
        .sorted()
        .toList()
}

/**
 * Filtra os agendamentos do período (Dia ou Semana no fuso [zone]), aplica filtro opcional de profissional,
 * resolve nomes com fallback seguro e marca cancelados, passados e o próximo atendimento de hoje.
 */
internal fun filterAgendaAppointments(
    appointments: List<AppointmentEntity>,
    clients: List<ClientEntity>,
    professionals: List<ProfessionalEntity>,
    services: List<ServiceEntity>,
    selectedDate: LocalDate,
    mode: AgendaViewMode,
    zone: ZoneId,
    nowEpochMs: Long,
    professionalFilterId: String? = null,
): List<AgendaAppointmentItem> {
    val (startDate, endDate) = when (mode) {
        AgendaViewMode.DAY -> selectedDate to selectedDate
        AgendaViewMode.WEEK -> weekRange(selectedDate)
    }
    val filter = professionalFilterId?.takeIf { it.isNotBlank() }
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    val periodStartMs = startDate.atStartOfDay(zone).toInstant().toEpochMilli()
    // +2 dias no limite superior cobre zonas IANA com fall-back cruzando meia-noite para tras.
    val periodEndMs = endDate.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()

    val clientsById = clients.associateBy { it.id }
    val professionalsById = professionals.associateBy { it.id }
    val servicesById = services.associateBy { it.id }

    val matching = appointments
        .mapNotNull { appointment ->
            if (filter != null && appointment.professionalId != filter) return@mapNotNull null
            val startsAtMs = appointment.startsAtEpochMs
            if (startsAtMs < periodStartMs || startsAtMs >= periodEndMs) return@mapNotNull null
            val startZoned = Instant.ofEpochMilli(startsAtMs).atZone(zone)
            val date = startZoned.toLocalDate()
            if (date.isBefore(startDate) || date.isAfter(endDate)) return@mapNotNull null
            val endZoned = Instant.ofEpochMilli(appointment.endsAtEpochMs).atZone(zone)
            val service = servicesById[appointment.serviceId]
            val durationMinutes = ((appointment.endsAtEpochMs - appointment.startsAtEpochMs) / 60_000L)
                .coerceIn(1L, Int.MAX_VALUE.toLong())
                .toInt()
            val isCancelled = appointment.status != STATUS_CONFIRMED
            val isPast = !isCancelled && appointment.endsAtEpochMs <= nowEpochMs
            AgendaAppointmentItem(
                id = appointment.id,
                date = date,
                startsAt = startZoned.toLocalTime(),
                endsAt = endZoned.toLocalTime(),
                startsAtEpochMs = appointment.startsAtEpochMs,
                endsAtEpochMs = appointment.endsAtEpochMs,
                durationMinutes = durationMinutes,
                clientName = safeDisplayName(clientsById[appointment.clientId]?.name, DEFAULT_CLIENT_NAME),
                serviceName = safeDisplayName(service?.name, DEFAULT_SERVICE_NAME),
                professionalName = safeDisplayName(professionalsById[appointment.professionalId]?.name, DEFAULT_PROFESSIONAL_NAME),
                priceCents = if (service != null || appointment.priceFrozen || appointment.priceCents > 0L) {
                    effectivePriceCents(appointment, service)
                } else {
                    null
                },
                isCancelled = isCancelled,
                isPast = isPast,
                isNextUp = false,
                professionalId = appointment.professionalId,
            )
        }
        .sortedWith(compareBy<AgendaAppointmentItem>({ it.startsAtEpochMs }, { it.id }))

    val nextUpId = matching.firstOrNull { !it.isCancelled && it.date == today && it.endsAtEpochMs > nowEpochMs }?.id
    return if (nextUpId == null) {
        matching
    } else {
        matching.map { if (it.id == nextUpId) it.copy(isNextUp = true) else it }
    }
}

/**
 * Combina os agendamentos do dia com os horários livres do único profissional em foco (quando houver
 * e o dia não misturar agendamentos de outro profissional, como um barbeiro pausado).
 */
internal fun buildDayTimeline(
    dayAppointments: List<AgendaAppointmentItem>,
    date: LocalDate,
    focusedProfessionalId: String?,
    activeServiceDurationsMs: List<Long>,
    nowEpochMs: Long,
    zone: ZoneId,
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    allAppointments: List<AppointmentEntity>,
    permitirEncaixe: Boolean = true,
): List<AgendaTimelineRow> {
    val bookedRows = dayAppointments.map { AgendaTimelineRow.Booked(it) }
    val hasOtherProfessionalAppointments = focusedProfessionalId != null &&
        dayAppointments.any { item ->
            if (item.isCancelled) return@any false
            val professionalId = item.professionalId.ifBlank {
                allAppointments.firstOrNull { it.id == item.id }?.professionalId.orEmpty()
            }
            professionalId.isNotEmpty() && professionalId != focusedProfessionalId
        }
    val distinctDurationsMs = activeServiceDurationsMs.asSequence()
        .filter { it > 0L }
        .distinct()
        .sorted()
        .toList()
    val shortestDurationMs = distinctDurationsMs.firstOrNull()
    val freeRows = if (
        focusedProfessionalId != null &&
        !hasOtherProfessionalAppointments &&
        shortestDurationMs != null
    ) {
        val dayOfWeek = date.dayOfWeek.value
        val nextDayOfWeek = date.plusDays(1).dayOfWeek.value
        val relevantWorkingHours = workingHours.filter {
            it.professionalId == focusedProfessionalId &&
                (it.dayOfWeek == dayOfWeek || it.dayOfWeek == nextDayOfWeek)
        }
        val dayWindows = mergedWorkingHourEpochRanges(relevantWorkingHours, focusedProfessionalId, date, zone)
        if (dayWindows.isEmpty()) {
            emptyList()
        } else {
            val dayStart = dayWindows.first().first
            val dayEnd = dayWindows.last().second
            val nextDayStartEpochMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            // Filtra bloqueios e agendamentos do dia (e eventual madrugada de D+1) uma única vez antes de checar as grades de cada duração.
            val dayBlocks = blocks.filter { block ->
                block.professionalId == focusedProfessionalId &&
                    block.startsAtEpochMs < dayEnd &&
                    block.endsAtEpochMs > dayStart
            }
            val dayConfirmedAppointments = allAppointments.filter { appointment ->
                appointment.professionalId == focusedProfessionalId &&
                    appointment.status == STATUS_CONFIRMED &&
                    appointment.startsAtEpochMs < dayEnd &&
                    appointment.endsAtEpochMs > dayStart
            }
            val gaps = freeGapEpochRangesFromWindows(
                mergedWindows = dayWindows,
                professionalId = focusedProfessionalId,
                nowEpochMs = nowEpochMs,
                timeBlocks = dayBlocks,
                appointments = dayConfirmedAppointments,
                minDurationMs = shortestDurationMs,
                nextDayStartEpochMs = nextDayStartEpochMs,
            )
            if (gaps.isEmpty()) {
                emptyList()
            } else {
                val maxGapMs = gaps.maxOf { (gapStartMs, gapEndMs) -> gapEndMs - gapStartMs }
                val firstGridSlotByGap = arrayOfNulls<LocalTime>(gaps.size)
                val firstGridEpochByGap = LongArray(gaps.size) { Long.MAX_VALUE }
                val index = FreeSlotsIndex(relevantWorkingHours, dayBlocks, dayConfirmedAppointments)
                val durationsToScan = if (permitirEncaixe) listOf(shortestDurationMs) else distinctDurationsMs
                for (durationMs in durationsToScan) {
                    if (durationMs > maxGapMs) continue
                    val slots = index.freeSlots(
                        date = date,
                        durationMs = durationMs,
                        nowEpochMs = nowEpochMs,
                        zone = zone,
                        professionalId = focusedProfessionalId,
                    )
                    var gapIndex = 0
                    for (slot in slots) {
                        val slotMs = LocalDateTime.of(date, slot).atZone(zone).toInstant().toEpochMilli()
                        while (gapIndex < gaps.size && gaps[gapIndex].second <= slotMs) {
                            gapIndex++
                        }
                        if (gapIndex >= gaps.size) break
                        val (gapStartMs, gapEndMs) = gaps[gapIndex]
                        if (slotMs >= gapStartMs && slotMs + durationMs <= gapEndMs) {
                            if (slotMs < firstGridEpochByGap[gapIndex]) {
                                firstGridEpochByGap[gapIndex] = slotMs
                                firstGridSlotByGap[gapIndex] = slot
                            }
                            gapIndex++
                        }
                    }
                }
                val dayAfterNextStartEpochMs = date.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
                gaps.mapIndexedNotNull { i, (gapStartMs, gapEndMs) ->
                    val startTime = Instant.ofEpochMilli(gapStartMs).atZone(zone).toLocalTime()
                    val (endTime, endsAtNextDayMidnight) = formatGapEndForDisplay(
                        date = date,
                        endEpochMs = gapEndMs,
                        zone = zone,
                        dayAfterNextStartEpochMs = dayAfterNextStartEpochMs,
                    )
                    val firstGridSlot = firstGridSlotByGap[i]
                    if (!permitirEncaixe && firstGridSlot == null) {
                        null
                    } else {
                        val bookingTime = resolveGapBookingTime(
                            date = date,
                            startTime = startTime,
                            gapStartMs = gapStartMs,
                            gapEndMs = gapEndMs,
                            shortestDurationMs = shortestDurationMs,
                            nextDayStartEpochMs = nextDayStartEpochMs,
                            zone = zone,
                            firstGridSlot = firstGridSlot,
                        )
                        AgendaTimelineRow.FreeSlot(
                            date = date,
                            time = startTime,
                            endTime = endTime,
                            professionalId = focusedProfessionalId,
                            bookingTime = bookingTime,
                            endsAtNextDayMidnight = endsAtNextDayMidnight,
                            sortEpochMs = gapStartMs,
                        )
                    }
                }
            }
        }
    } else {
        emptyList()
    }
    return (bookedRows + freeRows).sortedWith(
        compareBy<AgendaTimelineRow>(
            { it.sortEpochMs },
            { it.sortTime },
            { if (it is AgendaTimelineRow.Booked) 0 else 1 },
            { (it as? AgendaTimelineRow.Booked)?.item?.id.orEmpty() },
        ),
    )
}

private fun resolveGapBookingTime(
    date: LocalDate,
    startTime: LocalTime,
    gapStartMs: Long,
    gapEndMs: Long,
    shortestDurationMs: Long,
    nextDayStartEpochMs: Long,
    zone: ZoneId,
    firstGridSlot: LocalTime?,
): LocalTime? {
    if (firstGridSlot != null) return firstGridSlot
    val rem = Math.floorMod(gapStartMs, 60_000L)
    if (rem == 0L && startTime.second == 0 && startTime.nano == 0 &&
        unambiguousEpochMs(date, startTime, zone) != null
    ) {
        return startTime
    }
    var candidateMs = if (rem == 0L) gapStartMs + 60_000L else gapStartMs + (60_000L - rem)
    while (candidateMs < nextDayStartEpochMs && gapEndMs - candidateMs >= shortestDurationMs) {
        val candidateLocal = Instant.ofEpochMilli(candidateMs).atZone(zone).toLocalDateTime()
        if (candidateLocal.toLocalDate() == date &&
            candidateLocal.second == 0 &&
            candidateLocal.nano == 0 &&
            zone.rules.getValidOffsets(candidateLocal).size == 1
        ) {
            return candidateLocal.toLocalTime()
        }
        candidateMs += 60_000L
    }
    return null
}

/** Horários livres para Novo agendamento (recusa serviço/profissional inativo ou sem vínculo). */
internal fun bookingFreeSlots(
    date: LocalDate,
    service: ServiceEntity?,
    professional: ProfessionalEntity?,
    nowEpochMs: Long,
    zone: ZoneId,
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    professionalServices: Collection<ProfessionalServiceLink> = emptyList(),
): List<LocalTime> {
    if (service == null || !service.active || service.durationMinutes <= 0) return emptyList()
    if (professional == null || !professional.active) return emptyList()
    if (!performs(professional.id, service.id, professionalServices)) return emptyList()
    return freeSlots(
        date = date,
        durationMs = service.durationMinutes * 60_000L,
        nowEpochMs = nowEpochMs,
        zone = zone,
        workingHours = workingHours,
        blocks = blocks,
        appointments = appointments,
        professionalId = professional.id,
    )
}

sealed interface EncaixeResultado {
    data object Ok : EncaixeResultado
    data object NoPassado : EncaixeResultado
    data object ForaDoExpediente : EncaixeResultado
    data object NaFolga : EncaixeResultado
    data object Conflito : EncaixeResultado
}

/**
 * Converte [date] e [time] para epoch ms em [zone] somente quando o horário local existe
 * de forma única (não cai no pulo nem na hora repetida da troca do horário de verão),
 * espelhando `freeSlots` e `PersistentConversationCoordinator.slot`.
 */
internal fun unambiguousEpochMs(
    date: LocalDate,
    time: LocalTime,
    zone: ZoneId,
): Long? {
    val local = LocalDateTime.of(date, time)
    val offsets = zone.rules.getValidOffsets(local)
    return if (offsets.size == 1) local.toInstant(offsets.single()).toEpochMilli() else null
}

/**
 * Valida um encaixe fora da grade para [professionalId] na data [date] começando em [start]
 * com duração [durationMs], aplicando exatamente as mesmas regras de expediente, bloqueio e
 * sobreposição usadas por `freeSlots` e `BookingStore`.
 */
fun encaixeValido(
    date: LocalDate,
    start: LocalTime,
    durationMs: Long,
    nowEpochMs: Long,
    zone: ZoneId,
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    professionalId: String,
    excludeAppointmentId: String? = null,
): EncaixeResultado {
    if (durationMs <= 0L || professionalId.isBlank()) return EncaixeResultado.ForaDoExpediente

    val startEpochMs = unambiguousEpochMs(date, start, zone) ?: return EncaixeResultado.ForaDoExpediente
    if (startEpochMs <= nowEpochMs) return EncaixeResultado.NoPassado

    val fitsWorkingHours = mergedWorkingHourEpochRanges(workingHours, professionalId, date, zone).any { (from, until) ->
        startEpochMs >= from && until - startEpochMs >= durationMs
    }
    if (!fitsWorkingHours) return EncaixeResultado.ForaDoExpediente

    val endEpochMs = startEpochMs + durationMs
    val blocked = blocks.any { block ->
        block.professionalId == professionalId &&
            block.startsAtEpochMs < endEpochMs &&
            block.endsAtEpochMs > startEpochMs
    }
    if (blocked) return EncaixeResultado.NaFolga

    val hasConflict = appointments.any { appointment ->
        appointment.id != excludeAppointmentId &&
            appointment.professionalId == professionalId &&
            appointment.status == STATUS_CONFIRMED &&
            appointment.startsAtEpochMs < endEpochMs &&
            appointment.endsAtEpochMs > startEpochMs
    }
    if (hasConflict) return EncaixeResultado.Conflito

    return EncaixeResultado.Ok
}

fun encaixeMensagemErro(resultado: EncaixeResultado): String? = when (resultado) {
    EncaixeResultado.Ok -> null
    EncaixeResultado.NoPassado -> "Escolha um horário no futuro."
    EncaixeResultado.ForaDoExpediente -> "Horário fora do expediente deste profissional."
    EncaixeResultado.NaFolga -> "Horário cruza uma folga ou bloqueio."
    EncaixeResultado.Conflito -> "Já existe outro agendamento nesse horário."
}

/**
 * Mantém o horário selecionado se ainda estiver na grade livre OU se for um encaixe válido
 * quando [permitirEncaixe] estiver ligado.
 */
internal fun reconcileSelectedBookingTime(
    currentSelected: LocalTime?,
    availableSlots: List<LocalTime>,
    permitirEncaixe: Boolean,
    date: LocalDate,
    service: ServiceEntity?,
    professional: ProfessionalEntity?,
    nowEpochMs: Long,
    zone: ZoneId,
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    professionalServices: Collection<ProfessionalServiceLink> = emptyList(),
): LocalTime? {
    if (currentSelected == null) return null
    if (service == null || !service.active || service.durationMinutes <= 0) return null
    if (professional == null || !professional.active) return null
    if (!performs(professional.id, service.id, professionalServices)) return null
    if (currentSelected in availableSlots) return currentSelected
    if (!permitirEncaixe) return null
    val result = encaixeValido(
        date = date,
        start = currentSelected,
        durationMs = service.durationMinutes * 60_000L,
        nowEpochMs = nowEpochMs,
        zone = zone,
        workingHours = workingHours,
        blocks = blocks,
        appointments = appointments,
        professionalId = professional.id,
    )
    return currentSelected.takeIf { result == EncaixeResultado.Ok }
}

/** Escolhe o horário inicial para abrir o seletor de encaixe. */
internal fun defaultEncaixePickerTime(
    selectedTime: LocalTime?,
    availableSlots: List<LocalTime>,
    date: LocalDate,
    workingHours: List<WorkingHoursEntity>,
    professionalId: String?,
): LocalTime {
    if (selectedTime != null) return selectedTime
    availableSlots.firstOrNull()?.let { return it }
    val firstStartMinute = professionalId?.let { id ->
        workingHours
            .filter { it.professionalId == id && it.dayOfWeek == date.dayOfWeek.value }
            .minOfOrNull { it.startMinute }
    }
    if (firstStartMinute != null) {
        return LocalTime.of((firstStartMinute / 60).coerceIn(0, 23), (firstStartMinute % 60).coerceIn(0, 59))
    }
    return LocalTime.of(9, 0)
}

/** Verifica se um agendamento atende às pré-condições de remarcação aceitas pelo `BookingStore`. */
internal fun canRescheduleAppointment(
    appointment: AppointmentEntity,
    services: List<ServiceEntity>,
    professionals: List<ProfessionalEntity>,
    clients: List<ClientEntity>,
): Boolean {
    if (appointment.status != STATUS_CONFIRMED) return false
    if (appointment.endsAtEpochMs <= appointment.startsAtEpochMs) return false
    val serviceActive = services.find { it.id == appointment.serviceId }?.active == true
    val professionalActive = professionals.find { it.id == appointment.professionalId }?.active == true
    val clientExists = clients.any { it.id == appointment.clientId }
    return serviceActive && professionalActive && clientExists
}

/**
 * Horários livres para remarcar [appointment] em [targetDate]:
 * usa a duração ORIGINAL (`endsAt - startsAt`), exclui o próprio agendamento da checagem de conflitos
 * e remove o exato instante original já ocupado por ele.
 */
internal fun rescheduleFreeSlots(
    appointment: AppointmentEntity,
    targetDate: LocalDate,
    nowEpochMs: Long,
    zone: ZoneId,
    workingHours: List<WorkingHoursEntity>,
    blocks: List<TimeBlockEntity>,
    appointments: List<AppointmentEntity>,
    services: List<ServiceEntity>,
    professionals: List<ProfessionalEntity>,
    clients: List<ClientEntity>,
): List<LocalTime> {
    if (!canRescheduleAppointment(appointment, services, professionals, clients)) return emptyList()
    val originalDurationMs = appointment.endsAtEpochMs - appointment.startsAtEpochMs
    val otherAppointments = appointments.filter { it.id != appointment.id }
    return freeSlots(
        date = targetDate,
        durationMs = originalDurationMs,
        nowEpochMs = nowEpochMs,
        zone = zone,
        workingHours = workingHours,
        blocks = blocks,
        appointments = otherAppointments,
        professionalId = appointment.professionalId,
    ).filter { slot ->
        val slotEpochMs = LocalDateTime.of(targetDate, slot).atZone(zone).toInstant().toEpochMilli()
        slotEpochMs != appointment.startsAtEpochMs
    }
}

/** Filtra clientes por nome ou telefone sem diferenciar acento, maiúscula, máscara, DDI 55, zero de tronco ou 9º dígito. */
internal fun filterClients(clients: List<ClientEntity>, query: String): List<ClientEntity> =
    com.barberflow.app.barbearia.filterClients(clients, query)

internal fun clientInitials(name: String): String {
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

    val initials = Normalizer.normalize(name, Normalizer.Form.NFC)
        .trim()
        .split(WHITESPACE_REGEX)
        .mapNotNull { firstLetterOrDigit(it) }
    if (initials.isEmpty()) return "C"
    return initials.take(2).joinToString("") { it.uppercase(AGENDA_LOCALE) }
}

internal fun formatPriceBrl(priceCents: Long): String {
    val negative = priceCents < 0L
    val absCents = if (priceCents == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(priceCents)
    val reais = formatThousandsPtBr(absCents / 100L)
    val cents = absCents % 100L
    val prefix = if (negative) "-R$ " else "R$ "
    return if (cents == 0L) {
        "$prefix$reais"
    } else {
        "$prefix$reais,${cents.toString().padStart(2, '0')}"
    }
}

private fun formatThousandsPtBr(value: Long): String {
    val digits = value.toString()
    if (digits.length <= 3) return digits
    val sb = StringBuilder(digits.length + digits.length / 3)
    val firstGroup = digits.length % 3
    for (i in digits.indices) {
        if (i > 0 && (i - firstGroup) % 3 == 0) sb.append('.')
        sb.append(digits[i])
    }
    return sb.toString()
}

internal fun formatBookingSummaryLine(
    date: LocalDate,
    today: LocalDate,
    startTime: LocalTime,
    durationMinutes: Int,
    priceCents: Long,
    zone: ZoneId,
): String {
    val endEpochMs = ZonedDateTime.of(date, startTime, zone)
        .toInstant()
        .plusMillis(durationMinutes.toLong() * 60_000L)
        .toEpochMilli()
    val endTime = Instant.ofEpochMilli(endEpochMs).atZone(zone).toLocalTime()
    val endLabel = formatEndTimeLabel(endTime, isNextDayMidnight(date, endEpochMs, zone))
    return "${formatFriendlyDate(date, today)} · ${startTime.format(TIME_FORMATTER)} às $endLabel · ${formatPriceBrl(priceCents)}"
}
