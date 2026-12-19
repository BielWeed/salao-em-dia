package com.barberflow.app.activation

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** Faltando 2 dias ou menos o teste grátis fica em destaque e o lembrete único sai (desenho 19/12/2026). */
internal val TRIAL_ENDING_SOON_WINDOW: Duration = Duration.ofDays(2)

/** O que o painel diz quando o teste acabou (texto do desenho; o dono pode trocar depois). */
internal const val TRIAL_EXPIRED_MESSAGE =
    "Seu teste acabou. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente."

/** Linha de estado da tela de Ativação com o teste vencido. */
internal const val TRIAL_OVER_STATUS = "Teste grátis acabou"

/**
 * Dia da semana e data no fuso do NEGÓCIO (`bot_settings.timezone`), em português do Brasil e sem depender do idioma
 * do celular: `"sábado, 26/12"`. O gerador marca o fim do teste às 23:59:59 de São Paulo, que no UTC já é o dia
 * seguinte; por isso o fuso nunca pode ser o do UTC.
 */
internal fun formatTrialEndDay(endsAt: Instant, zone: ZoneId): String {
    val date = endsAt.atZone(zone).toLocalDate()
    val weekday = when (date.dayOfWeek) {
        DayOfWeek.MONDAY -> "segunda-feira"
        DayOfWeek.TUESDAY -> "terça-feira"
        DayOfWeek.WEDNESDAY -> "quarta-feira"
        DayOfWeek.THURSDAY -> "quinta-feira"
        DayOfWeek.FRIDAY -> "sexta-feira"
        DayOfWeek.SATURDAY -> "sábado"
        DayOfWeek.SUNDAY -> "domingo"
    }
    val day = date.dayOfMonth.toString().padStart(2, '0')
    val month = date.monthValue.toString().padStart(2, '0')
    return "$weekday, $day/$month"
}

/** Faixa na tela inicial: `"Teste grátis: termina sábado, 26/12"`. */
internal fun trialBannerText(endsAt: Instant, zone: ZoneId): String =
    "Teste grátis: termina ${formatTrialEndDay(endsAt, zone)}"

/** Linha de estado da tela de Ativação durante o teste: `"Teste grátis até sábado, 26/12"`. */
internal fun trialStatusText(endsAt: Instant, zone: ZoneId): String =
    "Teste grátis até ${formatTrialEndDay(endsAt, zone)}"

/** Título do lembrete único: `"Seu teste grátis termina sábado, 26/12"`. */
internal fun trialReminderTitle(endsAt: Instant, zone: ZoneId): String =
    "Seu teste grátis termina ${formatTrialEndDay(endsAt, zone)}"

/** Lembrete só em horário de gente: das 9h às 20h59 no fuso do negócio (o canal do aviso toca alto). */
internal fun isReminderHour(now: Instant, zone: ZoneId): Boolean = now.atZone(zone).hour in 9..20

/** Verdadeiro só enquanto o teste ainda vale E faltam 2 dias (48 h) ou menos. */
internal fun isTrialEndingSoon(endsAt: Instant, now: Instant): Boolean {
    if (!endsAt.isAfter(now)) return false
    return Duration.between(now, endsAt) <= TRIAL_ENDING_SOON_WINDOW
}
