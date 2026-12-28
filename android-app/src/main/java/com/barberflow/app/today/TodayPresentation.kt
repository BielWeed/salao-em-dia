package com.barberflow.app.today

import com.barberflow.app.agenda.safeDisplayName
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.effectivePriceCents
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.Month
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.abs

internal const val DEFAULT_UPCOMING_LIMIT = 4

private const val DEFAULT_CLIENT_NAME = "Cliente"
private const val DEFAULT_PROFESSIONAL_NAME = "Profissional"
private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

internal data class DayProgress(
    val pastCount: Int,
    val upcomingCount: Int,
    val totalCount: Int,
    val fraction: Float,
    val label: String,
)

internal data class UpcomingAppointmentCardModel(
    val appointmentId: String,
    val timeLabel: String,
    val durationLabel: String,
    val clientName: String,
    val subtitle: String,
    val isNext: Boolean,
    val countdownLabel: String?,
    val priceLabel: String?,
)

internal data class TodayPresentation(
    val dateHeader: String,
    val greeting: String,
    val totalAppointments: Int,
    val expectedRevenueLabel: String,
    val progress: DayProgress,
    val upcoming: List<UpcomingAppointmentCardModel>,
)

/**
 * Formata a data do topo da tela Hoje em português do Brasil, em caixa alta e sem "-feira"
 * (ex.: "TERÇA, 16 DE DEZEMBRO"), de forma independente do locale da JVM.
 */
internal fun formatTodayDateHeader(date: LocalDate): String {
    val weekday = when (date.dayOfWeek) {
        DayOfWeek.MONDAY -> "SEGUNDA"
        DayOfWeek.TUESDAY -> "TERÇA"
        DayOfWeek.WEDNESDAY -> "QUARTA"
        DayOfWeek.THURSDAY -> "QUINTA"
        DayOfWeek.FRIDAY -> "SEXTA"
        DayOfWeek.SATURDAY -> "SÁBADO"
        DayOfWeek.SUNDAY -> "DOMINGO"
    }
    val month = when (date.month) {
        Month.JANUARY -> "JANEIRO"
        Month.FEBRUARY -> "FEVEREIRO"
        Month.MARCH -> "MARÇO"
        Month.APRIL -> "ABRIL"
        Month.MAY -> "MAIO"
        Month.JUNE -> "JUNHO"
        Month.JULY -> "JULHO"
        Month.AUGUST -> "AGOSTO"
        Month.SEPTEMBER -> "SETEMBRO"
        Month.OCTOBER -> "OUTUBRO"
        Month.NOVEMBER -> "NOVEMBRO"
        Month.DECEMBER -> "DEZEMBRO"
    }
    return "$weekday, ${date.dayOfMonth} DE $month"
}

/** Saudação conforme o horário local do salão: até 11:59 Bom dia, até 17:59 Boa tarde, depois Boa noite. */
internal fun greetingFor(time: LocalTime): String = when {
    time.hour < 12 -> "Bom dia"
    time.hour < 18 -> "Boa tarde"
    else -> "Boa noite"
}

/**
 * Formata centavos em reais (pt-BR), omitindo centavos quando o valor é inteiro
 * (ex.: 31500 -> "R$ 315"; 31550 -> "R$ 315,50"; 125000 -> "R$ 1.250").
 */
internal fun formatBrl(cents: Long): String {
    val negative = cents < 0L
    val absCents = if (cents == Long.MIN_VALUE) Long.MAX_VALUE else abs(cents)
    val reais = absCents / 100L
    val remainder = absCents % 100L
    val reaisFormatted = formatThousandsPtBr(reais)
    val prefix = if (negative) "-R$ " else "R$ "
    return if (remainder == 0L) {
        "$prefix$reaisFormatted"
    } else {
        "$prefix$reaisFormatted,${remainder.toString().padStart(2, '0')}"
    }
}

/**
 * Selo de contagem regressiva do próximo atendimento:
 * <= 0 min -> "agora"; 1..59 min -> "em N min"; >= 60 min -> "em H h" ou "em H h MM" (ex.: "em 1 h 20").
 */
internal fun formatCountdown(minutesUntil: Long): String = when {
    minutesUntil <= 0L -> "agora"
    minutesUntil < 60L -> "em $minutesUntil min"
    else -> {
        val hours = minutesUntil / 60L
        val remainingMinutes = minutesUntil % 60L
        if (remainingMinutes == 0L) {
            "em $hours h"
        } else {
            "em $hours h ${remainingMinutes.toString().padStart(2, '0')}"
        }
    }
}

/** Duração legível de um atendimento (ex.: "45 min", "1 h", "1 h 30"). */
internal fun formatDuration(minutes: Long): String = when {
    minutes <= 0L -> ""
    minutes < 60L -> "$minutes min"
    else -> {
        val hours = minutes / 60L
        val remainingMinutes = minutes % 60L
        if (remainingMinutes == 0L) {
            "$hours h"
        } else {
            "$hours h ${remainingMinutes.toString().padStart(2, '0')}"
        }
    }
}

/**
 * Resumo em linguagem simples das conversas do WhatsApp que precisam de atenção da dona do salão,
 * ou `null` quando não há nenhuma pendente. Aguardando vínculo não gera mais alerta.
 */
internal fun formatConversationAttention(awaitingLink: Int, pausedConversations: Int): String? {
    if (pausedConversations <= 0) return null
    return if (pausedConversations == 1) "1 conversa precisa de você"
    else "$pausedConversations conversas precisam de você"
}

/** Calcula a fração e o texto da barra de progresso do dia ("1 já passou · 6 pela frente"). */
internal fun computeDayProgress(pastCount: Int, totalCount: Int): DayProgress {
    val safeTotal = totalCount.coerceAtLeast(0)
    val safePast = pastCount.coerceIn(0, safeTotal)
    val upcoming = safeTotal - safePast
    val fraction = if (safeTotal == 0) 0f else (safePast.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
    val label = when {
        safeTotal == 0 -> "Nenhum atendimento hoje"
        safePast == 0 -> "$upcoming pela frente"
        upcoming == 0 -> "${pastPhrase(safePast)} · nenhum pela frente"
        else -> "${pastPhrase(safePast)} · $upcoming pela frente"
    }
    return DayProgress(
        pastCount = safePast,
        upcomingCount = upcoming,
        totalCount = safeTotal,
        fraction = fraction,
        label = label,
    )
}

/**
 * Monta todos os dados prontos para exibição na tela Hoje a partir de [buildTodaySummary],
 * usando o fuso [zone], o instante [nowEpochMs] e nomes de fallback ("Cliente"/"Profissional").
 */
internal fun buildTodayPresentation(
    appointments: List<AppointmentEntity>,
    services: List<ServiceEntity>,
    clients: List<ClientEntity>,
    professionals: List<ProfessionalEntity>,
    nowEpochMs: Long,
    zone: ZoneId = DEFAULT_BUSINESS_ZONE,
    maxUpcoming: Int = DEFAULT_UPCOMING_LIMIT,
): TodayPresentation {
    val zonedNow = Instant.ofEpochMilli(nowEpochMs).atZone(zone)
    val today = zonedNow.toLocalDate()
    val nowTime = zonedNow.toLocalTime().truncatedTo(ChronoUnit.MINUTES)
    val nowMinuteEpochMs = zonedNow.truncatedTo(ChronoUnit.MINUTES).toInstant().toEpochMilli()

    val summary = buildTodaySummary(
        appointments = appointments,
        services = services,
        clients = clients,
        professionals = professionals,
        today = today,
        now = nowTime,
        zone = zone,
        nowEpochMs = nowMinuteEpochMs,
    )

    val appointmentsById = appointments.associateBy { it.id }
    val servicesById = services.associateBy { it.id }
    val confirmedToday = summary.appointments.filter { !it.isCancelled }
    val upcomingAll = confirmedToday.filter { item ->
        val raw = appointmentsById[item.appointmentId]
        if (raw != null) raw.startsAtEpochMs >= nowMinuteEpochMs else !item.startsAt.isBefore(nowTime)
    }
    val pastCount = confirmedToday.size - upcomingAll.size
    val progress = computeDayProgress(pastCount = pastCount, totalCount = summary.totalAppointments)

    val nextId = summary.nextAppointment?.appointmentId
    val upcomingCards = upcomingAll.take(maxUpcoming.coerceAtLeast(0)).map { item ->
        val raw = appointmentsById[item.appointmentId]
        val service = raw?.let { servicesById[it.serviceId] }
        val durationMinutes = if (raw != null) {
            ((raw.endsAtEpochMs - raw.startsAtEpochMs) / 60_000L).coerceAtLeast(0L)
        } else {
            Duration.between(item.startsAt, item.endsAt).toMinutes().coerceAtLeast(0L)
        }
        val isNext = item.appointmentId == nextId
        val countdownLabel = if (isNext) {
            val minutesUntil = if (raw != null) {
                (raw.startsAtEpochMs - nowMinuteEpochMs) / 60_000L
            } else {
                Duration.between(nowTime, item.startsAt).toMinutes()
            }
            formatCountdown(minutesUntil)
        } else {
            null
        }
        val effectivePrice = raw?.let { effectivePriceCents(it, service) } ?: 0L
        val priceLabel = if (!isNext && effectivePrice > 0L) {
            formatBrl(effectivePrice)
        } else {
            null
        }
        val clientName = safeDisplayName(item.clientName, DEFAULT_CLIENT_NAME)
        val professionalName = safeDisplayName(item.professionalName, DEFAULT_PROFESSIONAL_NAME)
        val serviceName = safeDisplayName(item.serviceName, "")
        val subtitle = if (serviceName.isNotEmpty()) "$serviceName · $professionalName" else professionalName

        UpcomingAppointmentCardModel(
            appointmentId = item.appointmentId,
            timeLabel = item.startsAt.format(TIME_FORMATTER),
            durationLabel = formatDuration(durationMinutes),
            clientName = clientName,
            subtitle = subtitle,
            isNext = isNext,
            countdownLabel = countdownLabel,
            priceLabel = priceLabel,
        )
    }

    return TodayPresentation(
        dateHeader = formatTodayDateHeader(today),
        greeting = greetingFor(nowTime),
        totalAppointments = summary.totalAppointments,
        expectedRevenueLabel = formatBrl(summary.expectedRevenueCents),
        progress = progress,
        upcoming = upcomingCards,
    )
}

private fun pastPhrase(count: Int): String = if (count == 1) "1 já passou" else "$count já passaram"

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
