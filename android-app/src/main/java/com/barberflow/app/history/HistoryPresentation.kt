package com.barberflow.app.history

import com.barberflow.app.agenda.safeDisplayName
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.reminderClientIdFromRequestKey
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val MIN_REMINDER_LEAD_MINUTES = 1
internal const val MAX_REMINDER_LEAD_MINUTES = 10_080
internal const val DEFAULT_REMINDER_LEAD_MINUTES = 60
internal const val MAX_VISIBLE_HISTORY_ITEMS = 100
internal const val AUTO_REFRESH_INTERVAL_MS = 60_000L

private const val DEFAULT_CLIENT_NAME = "Cliente"
private const val UNAVAILABLE_BOOKING_LABEL = "Agendamento indisponível"
private const val MINUTES_PER_HOUR = 60L
private const val MINUTES_PER_DAY = 1_440L
private const val MILLIS_PER_MINUTE = 60_000L

private val CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_MONTH_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM")
private val DAY_MONTH_YEAR_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
private val HISTORY_DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM HH:mm")
private val HISTORY_DATE_TIME_YEAR_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")

/** Opções rápidas de antecedência exibidas como chips ao criar um lembrete. */
internal enum class ReminderLeadOption(val label: String, val minutes: Int) {
    FIFTEEN_MINUTES("15 min antes", 15),
    THIRTY_MINUTES("30 min antes", 30),
    ONE_HOUR("1 hora antes", 60),
    ONE_DAY("1 dia antes", 1_440),
}

internal enum class ReminderStatusKind {
    PENDING,
    OVERDUE,
    DONE,
    CANCELLED,
}

internal data class RelativeReminderTime(
    val label: String,
    val isOverdue: Boolean,
)

internal data class ReminderCardModel(
    val id: String,
    val timeLabel: String,
    val dayLabel: String,
    val clientName: String,
    val appointmentLabel: String?,
    val statusLabel: String,
    val statusKind: ReminderStatusKind,
    val canAct: Boolean,
)

internal data class BookingChoiceModel(
    val appointmentId: String,
    val clientName: String,
    val dayLabel: String,
    val timeLabel: String,
    val summaryLabel: String,
)

internal data class HistoryEventModel(
    val id: String,
    val title: String,
    val clientName: String?,
    val dateTimeLabel: String,
)

internal data class HistoryScreenModel(
    val reminders: List<ReminderCardModel>,
    val hasMoreReminders: Boolean,
    val futureBookings: List<BookingChoiceModel>,
    val visibleBookings: List<BookingChoiceModel>,
    val hasMoreBookings: Boolean,
    val events: List<HistoryEventModel>,
    val hasMoreEvents: Boolean,
)

/** Valida se a antecedência em minutos está na faixa aceita (1 minuto a 7 dias). */
internal fun isValidReminderLeadMinutes(minutes: Int): Boolean =
    minutes in MIN_REMINDER_LEAD_MINUTES..MAX_REMINDER_LEAD_MINUTES

/**
 * Converte o texto digitado no campo "Outro" (em minutos antes) em um inteiro válido (1..10080),
 * ou `null` se estiver vazio, não numérico ou fora da faixa.
 */
internal fun parseCustomReminderLeadMinutes(raw: String): Int? =
    raw.trim().toIntOrNull()?.takeIf(::isValidReminderLeadMinutes)

/** Calcula o instante de vencimento do lembrete, ou `null` se a antecedência ou o resultado forem inválidos. */
internal fun computeReminderDueEpochMs(appointmentStartsAtEpochMs: Long, leadMinutes: Int): Long? {
    if (!isValidReminderLeadMinutes(leadMinutes)) return null
    val due = appointmentStartsAtEpochMs - leadMinutes.toLong() * MILLIS_PER_MINUTE
    return due.takeIf { it > 0L }
}

/**
 * Mensagem (e se é erro) depois de tocar em "Criar lembrete". [status] é o do lembrete devolvido (`null` = não criou);
 * [appointmentUnavailable] diz que o agendamento sumiu ou deixou de estar confirmado;
 * [appointmentMoved] diz que o agendamento mudou de horário depois que a tela o mostrou.
 */
internal fun reminderCreateFeedback(
    status: String?,
    appointmentMoved: Boolean,
    appointmentUnavailable: Boolean = false,
): Pair<String, Boolean> = when {
    status == "PENDING" -> "Lembrete criado. Ele aparece nesta tela." to false
    status == "DONE" || status == "CANCELLED" -> "Já existe um lembrete encerrado para esse horário. Escolha outro tempo antes." to true
    appointmentUnavailable -> "Esse horário não está mais disponível. Escolha outro horário." to true
    appointmentMoved -> "O horário desse agendamento mudou agora há pouco. Confira o horário novo e crie o lembrete de novo." to true
    else -> "Não deu para criar o lembrete. O horário do lembrete precisa estar no futuro." to true
}

/** Chave determinística SHA-256 usada para evitar lembretes duplicados no mesmo vencimento. */
internal fun reminderRequestKey(appointmentId: String, dueAtEpochMs: Long): String =
    MessageDigest.getInstance("SHA-256")
        .digest("${appointmentId.length}:$appointmentId:$dueAtEpochMs".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Formata quanto falta para um lembrete pendente ou há quanto tempo venceu
 * (ex.: "em 40 min", "em 1 h 20", "vencido há 10 min").
 */
internal fun formatReminderRelativeTime(dueAtEpochMs: Long, nowEpochMs: Long): RelativeReminderTime {
    val diffMs = dueAtEpochMs - nowEpochMs
    if (diffMs <= 0L) {
        val elapsedMinutes = (nowEpochMs - dueAtEpochMs) / MILLIS_PER_MINUTE
        val label = when {
            elapsedMinutes == 0L -> "vencido agora"
            elapsedMinutes < MINUTES_PER_HOUR -> "vencido há $elapsedMinutes min"
            elapsedMinutes < MINUTES_PER_DAY -> {
                val hours = elapsedMinutes / MINUTES_PER_HOUR
                val rem = elapsedMinutes % MINUTES_PER_HOUR
                if (rem == 0L) "vencido há $hours h"
                else "vencido há $hours h ${rem.toString().padStart(2, '0')}"
            }
            else -> {
                val days = elapsedMinutes / MINUTES_PER_DAY
                if (days == 1L) "vencido há 1 dia" else "vencido há $days dias"
            }
        }
        return RelativeReminderTime(label = label, isOverdue = true)
    }

    val remainingMinutes = diffMs / MILLIS_PER_MINUTE
    val label = when {
        remainingMinutes == 0L -> "em menos de 1 min"
        remainingMinutes < MINUTES_PER_HOUR -> "em $remainingMinutes min"
        remainingMinutes < MINUTES_PER_DAY -> {
            val hours = remainingMinutes / MINUTES_PER_HOUR
            val rem = remainingMinutes % MINUTES_PER_HOUR
            if (rem == 0L) "em $hours h"
            else "em $hours h ${rem.toString().padStart(2, '0')}"
        }
        else -> {
            val days = remainingMinutes / MINUTES_PER_DAY
            val remHours = (remainingMinutes % MINUTES_PER_DAY) / MINUTES_PER_HOUR
            val dayPart = if (days == 1L) "1 dia" else "$days dias"
            if (remHours == 0L) "em $dayPart" else "em $dayPart e $remHours h"
        }
    }
    return RelativeReminderTime(label = label, isOverdue = false)
}

/** Traduz os códigos de auditoria para português simples; códigos desconhecidos mantêm o texto original. */
internal fun translateAuditKind(kind: String): String {
    val normalized = kind.trim()
    return when (normalized) {
        "BOOKED" -> "Horário marcado"
        "CANCELLED" -> "Horário cancelado"
        "RESCHEDULED" -> "Horário remarcado"
        "CLIENT_CHANGED" -> "Cliente trocado"
        "" -> "Operação local"
        else -> normalized
    }
}

/** Formata a data/hora curta do histórico no padrão "16/12 14:32" (ou "16/12/2025 14:32" em outro ano). */
internal fun formatHistoryDateTime(epochMs: Long, zone: ZoneId, nowEpochMs: Long = epochMs): String {
    val todayYear = Instant.ofEpochMilli(nowEpochMs).atZone(zone).year
    return formatHistoryDateTimeForYear(epochMs, zone, todayYear)
}

private fun formatHistoryDateTimeForYear(epochMs: Long, zone: ZoneId, todayYear: Int): String {
    val target = Instant.ofEpochMilli(epochMs).atZone(zone)
    val formatter = if (target.year == todayYear) HISTORY_DATE_TIME_FORMATTER else HISTORY_DATE_TIME_YEAR_FORMATTER
    return target.format(formatter)
}

/** Formata apenas a hora no padrão "14:32". */
internal fun formatClockTime(epochMs: Long, zone: ZoneId): String =
    Instant.ofEpochMilli(epochMs).atZone(zone).format(CLOCK_FORMATTER)

/** Formata o dia relativo ao momento atual ("Hoje", "Amanhã", "Ontem", "16/12" ou "05/01/2027" em outro ano). */
internal fun formatRelativeDay(epochMs: Long, nowEpochMs: Long, zone: ZoneId): String {
    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    return formatRelativeDayForDates(
        epochMs = epochMs,
        today = today,
        tomorrow = today.plusDays(1),
        yesterday = today.minusDays(1),
        zone = zone,
    )
}

private fun formatRelativeDayForDates(
    epochMs: Long,
    today: LocalDate,
    tomorrow: LocalDate,
    yesterday: LocalDate,
    zone: ZoneId,
): String {
    val targetDate = Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
    return when (targetDate) {
        today -> "Hoje"
        tomorrow -> "Amanhã"
        yesterday -> "Ontem"
        else -> targetDate.format(if (targetDate.year == today.year) DAY_MONTH_FORMATTER else DAY_MONTH_YEAR_FORMATTER)
    }
}

/** Coleta os IDs de agendamentos necessários para resolver lembretes visíveis e eventos sem `clientId`. */
internal fun collectHistoryReferencedAppointmentIds(
    visibleReminders: List<ReminderEntity>,
    visibleEvents: List<AuditEventEntity>,
): Set<String> {
    val neededAppointmentIds = HashSet<String>(visibleReminders.size + visibleEvents.size)
    for (reminder in visibleReminders) {
        neededAppointmentIds.add(reminder.appointmentId)
    }
    for (event in visibleEvents) {
        if (event.clientId.isNullOrBlank()) {
            event.appointmentId?.let { neededAppointmentIds.add(it) }
        }
    }
    return neededAppointmentIds
}

/** Coleta os IDs de clientes necessários para agendamentos futuros, lembretes visíveis e eventos visíveis. */
internal fun collectHistoryReferencedClientIds(
    visibleReminders: List<ReminderEntity>,
    visibleEvents: List<AuditEventEntity>,
    appointmentsById: Map<String, AppointmentEntity>,
    futureAppointments: List<AppointmentEntity>,
): Set<String> {
    val neededClientIds = HashSet<String>()
    for (booking in futureAppointments) {
        neededClientIds.add(booking.clientId)
    }
    for (reminder in visibleReminders) {
        val booking = appointmentsById[reminder.appointmentId] ?: continue
        val reminderClientId = reminderClientIdFromRequestKey(reminder.requestKey)
        neededClientIds.add(reminderClientId ?: booking.clientId)
    }
    for (event in visibleEvents) {
        val eventClientId = event.clientId?.takeIf { it.isNotBlank() }
            ?: event.appointmentId?.let { appointmentsById[it]?.clientId }
        if (eventClientId != null) {
            neededClientIds.add(eventClientId)
        }
    }
    return neededClientIds
}

/** Monta todo o estado de apresentação da tela de lembretes e histórico. */
internal fun buildHistoryScreenModel(
    appointments: List<AppointmentEntity>,
    reminders: List<ReminderEntity>,
    audit: List<AuditEventEntity>,
    clients: List<ClientEntity>,
    nowEpochMs: Long,
    zone: ZoneId,
): HistoryScreenModel {
    val visibleReminders = reminders.take(MAX_VISIBLE_HISTORY_ITEMS)
    val visibleEvents = audit
        .sortedByDescending { it.occurredAt }
        .take(MAX_VISIBLE_HISTORY_ITEMS)

    val neededAppointmentIds = collectHistoryReferencedAppointmentIds(visibleReminders, visibleEvents)

    val appointmentsByIdMap: HashMap<String, AppointmentEntity>? = if (neededAppointmentIds.isEmpty()) {
        null
    } else {
        HashMap(neededAppointmentIds.size * 2)
    }
    val futureCandidates = ArrayList<AppointmentEntity>()

    for (booking in appointments) {
        if (booking.id in neededAppointmentIds) {
            appointmentsByIdMap?.set(booking.id, booking)
        }
        if (booking.status == "CONFIRMED" && booking.startsAtEpochMs > nowEpochMs) {
            futureCandidates.add(booking)
        }
    }

    val neededClientIds = collectHistoryReferencedClientIds(
        visibleReminders = visibleReminders,
        visibleEvents = visibleEvents,
        appointmentsById = appointmentsByIdMap ?: emptyMap(),
        futureAppointments = futureCandidates,
    )

    val clientNamesById = if (neededClientIds.isEmpty()) {
        emptyMap()
    } else {
        HashMap<String, String>(neededClientIds.size * 2).apply {
            for (client in clients) {
                if (client.id in neededClientIds) {
                    put(client.id, safeDisplayName(client.name, DEFAULT_CLIENT_NAME))
                }
            }
        }
    }

    fun clientNameForId(clientId: String): String =
        clientNamesById[clientId] ?: DEFAULT_CLIENT_NAME

    val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
    val tomorrow = today.plusDays(1)
    val yesterday = today.minusDays(1)
    val todayYear = today.year

    val futureBookings = futureCandidates
        .sortedBy { it.startsAtEpochMs }
        .map { booking ->
            val clientName = clientNameForId(booking.clientId)
            val dayLabel = formatRelativeDayForDates(booking.startsAtEpochMs, today, tomorrow, yesterday, zone)
            val timeLabel = formatClockTime(booking.startsAtEpochMs, zone)
            BookingChoiceModel(
                appointmentId = booking.id,
                clientName = clientName,
                dayLabel = dayLabel,
                timeLabel = timeLabel,
                summaryLabel = "$dayLabel $timeLabel · $clientName",
            )
        }

    val reminderModels = visibleReminders.map { reminder ->
        val booking = appointmentsByIdMap?.get(reminder.appointmentId)
        val reminderClientId = reminderClientIdFromRequestKey(reminder.requestKey)
        val clientName = when {
            booking == null -> UNAVAILABLE_BOOKING_LABEL
            reminderClientId != null -> clientNameForId(reminderClientId)
            else -> clientNameForId(booking.clientId)
        }
        val effectiveStartsAt = reminder.appointmentStartsAtEpochMs.takeIf { it > 0L } ?: booking?.startsAtEpochMs
        val appointmentLabel = effectiveStartsAt?.let { startsAt ->
            val day = formatRelativeDayForDates(startsAt, today, tomorrow, yesterday, zone)
            val time = formatClockTime(startsAt, zone)
            "Horário: $day às $time"
        }
        val (statusLabel, statusKind) = when (reminder.status) {
            "PENDING" -> {
                val relative = formatReminderRelativeTime(reminder.dueAtEpochMs, nowEpochMs)
                relative.label to if (relative.isOverdue) ReminderStatusKind.OVERDUE else ReminderStatusKind.PENDING
            }
            "DONE" -> "Feito" to ReminderStatusKind.DONE
            else -> "Cancelado" to ReminderStatusKind.CANCELLED
        }
        ReminderCardModel(
            id = reminder.id,
            timeLabel = formatClockTime(reminder.dueAtEpochMs, zone),
            dayLabel = formatRelativeDayForDates(reminder.dueAtEpochMs, today, tomorrow, yesterday, zone),
            clientName = clientName,
            appointmentLabel = appointmentLabel,
            statusLabel = statusLabel,
            statusKind = statusKind,
            canAct = reminder.status == "PENDING",
        )
    }

    val eventModels = visibleEvents.map { event ->
        val clientName = (event.clientId?.takeIf { it.isNotBlank() }
            ?: event.appointmentId?.let { appointmentsByIdMap?.get(it)?.clientId })
            ?.let(::clientNameForId)
        HistoryEventModel(
            id = event.id,
            title = translateAuditKind(event.kind),
            clientName = clientName,
            dateTimeLabel = formatHistoryDateTimeForYear(event.occurredAt, zone, todayYear),
        )
    }

    return HistoryScreenModel(
        reminders = reminderModels,
        hasMoreReminders = reminders.size > MAX_VISIBLE_HISTORY_ITEMS,
        futureBookings = futureBookings,
        visibleBookings = futureBookings.take(MAX_VISIBLE_HISTORY_ITEMS),
        hasMoreBookings = futureBookings.size > MAX_VISIBLE_HISTORY_ITEMS,
        events = eventModels,
        hasMoreEvents = audit.size >= MAX_VISIBLE_HISTORY_ITEMS,
    )
}
