package com.barberflow.app.activation

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Faixa, status e lembrete do teste grátis: a data no FUSO DO NEGÓCIO, em português, sem depender do idioma do celular. */
class TrialPresentationTest {
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private var previousLocale: Locale? = null

    /** O gerador do dono emite o fim do 7º dia às 23:59:59 de São Paulo = 02:59:59 UTC do dia seguinte. */
    private val endsAt = Instant.parse("2026-12-27T02:59:59Z")

    @Before fun foreignLocale() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After fun restoreLocale() {
        previousLocale?.let { Locale.setDefault(it) }
    }

    @Test fun `the date is the day in the business zone, not the UTC day`() {
        assertEquals("sábado, 26/12", formatTrialEndDay(endsAt, saoPaulo))
        // Controle: no UTC o mesmo instante já é o dia seguinte. A faixa errada diria "domingo, 27/12".
        assertEquals("domingo, 27/12", formatTrialEndDay(endsAt, ZoneOffset.UTC))
    }

    @Test fun `banner status and reminder texts`() {
        assertEquals("Teste grátis: termina sábado, 26/12", trialBannerText(endsAt, saoPaulo))
        assertEquals("Teste grátis até sábado, 26/12", trialStatusText(endsAt, saoPaulo))
        assertEquals("Seu teste grátis termina sábado, 26/12", trialReminderTitle(endsAt, saoPaulo))
        assertEquals("Teste grátis acabou", TRIAL_OVER_STATUS)
    }

    @Test fun `another business zone changes the day`() {
        val manaus = ZoneId.of("America/Manaus") // UTC-4, sem horário de verão
        assertEquals("sábado, 26/12", formatTrialEndDay(endsAt, manaus))
        assertEquals("sexta-feira, 25/12", formatTrialEndDay(Instant.parse("2026-12-26T01:00:00Z"), manaus))
    }

    @Test fun `all seven weekday names in Portuguese with two-digit day and month`() {
        val names = listOf("segunda-feira", "terça-feira", "quarta-feira", "quinta-feira", "sexta-feira", "sábado", "domingo")
        // 04/01/2027 é segunda-feira
        val monday = Instant.parse("2027-01-04T15:00:00Z")
        names.forEachIndexed { offset, name ->
            val day = (4 + offset).toString().padStart(2, '0')
            assertEquals("$name, $day/01", formatTrialEndDay(monday.plus(Duration.ofDays(offset.toLong())), saoPaulo))
        }
    }

    @Test fun `ending soon means two days or less and still valid`() {
        val window = Duration.ofDays(2)
        assertTrue(isTrialEndingSoon(endsAt, endsAt.minus(window)))
        assertTrue(isTrialEndingSoon(endsAt, endsAt.minusSeconds(1)))
        assertFalse(isTrialEndingSoon(endsAt, endsAt.minus(window).minusSeconds(1)))
        assertFalse(isTrialEndingSoon(endsAt, endsAt.minus(Duration.ofDays(6))))
        assertFalse("vencido nunca é 'termina logo'", isTrialEndingSoon(endsAt, endsAt))
        assertFalse(isTrialEndingSoon(endsAt, endsAt.plusSeconds(1)))
    }

    // ---- plano pago com prazo ----

    /** 23:59:59 de sábado, 18/04/2026 em São Paulo = 02:59:59 UTC de domingo, 19/04/2026. */
    private val paidEndsAt = Instant.parse("2026-04-19T02:59:59Z")

    @Test fun `paid texts use the business zone date word for word`() {
        assertEquals("Plano pago até sábado, 18/04", paidStatusText(paidEndsAt, saoPaulo))
        assertEquals("Seu plano termina sábado, 18/04. Fale com a gente para renovar.", paidBannerText(paidEndsAt, saoPaulo))
        assertEquals("Seu plano termina sábado, 18/04", paidReminderTitle(paidEndsAt, saoPaulo))
        assertEquals("Plano pago acabou", PAID_OVER_STATUS)
        assertEquals(
            "Seu plano terminou em 18/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente.",
            paidExpiredMessage(paidEndsAt, saoPaulo),
        )
        assertEquals(
            "Seu plano terminou. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente.",
            paidExpiredMessage(null, saoPaulo),
        )
        // Controle negativo: no UTC o mesmo instante já virou domingo, 19/04.
        assertEquals("Plano pago até domingo, 19/04", paidStatusText(paidEndsAt, ZoneOffset.UTC))
        assertEquals(
            "Seu plano terminou em 19/04. Seus dados estão salvos. O atendimento automático parou. Para continuar, fale com a gente.",
            paidExpiredMessage(paidEndsAt, ZoneOffset.UTC),
        )
    }

    @Test fun `paid ending soon means five days or less and still valid`() {
        val window = Duration.ofDays(5)
        assertTrue(isPaidEndingSoon(paidEndsAt, paidEndsAt.minus(window)))
        assertTrue(isPaidEndingSoon(paidEndsAt, paidEndsAt.minusSeconds(1)))
        assertFalse(isPaidEndingSoon(paidEndsAt, paidEndsAt.minus(window).minusSeconds(1)))
        assertFalse(isPaidEndingSoon(paidEndsAt, paidEndsAt.minus(Duration.ofDays(25))))
        assertFalse("vencido nunca é 'termina logo'", isPaidEndingSoon(paidEndsAt, paidEndsAt))
        assertFalse(isPaidEndingSoon(paidEndsAt, paidEndsAt.plusSeconds(1)))
    }
}
