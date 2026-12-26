package com.barberflow.app.barbearia

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarbeariaPresentationTest {

    private fun hours(
        id: String,
        dayOfWeek: Int,
        startHour: Int,
        startMinute: Int = 0,
        endHour: Int,
        endMinute: Int = 0,
        professionalId: String = "pro-1",
    ) = WorkingHoursEntity(
        id = id,
        professionalId = professionalId,
        dayOfWeek = dayOfWeek,
        startMinute = startHour * 60 + startMinute,
        endMinute = endHour * 60 + endMinute,
    )

    @Test
    fun `formatPriceReais formats whole and fractional reais in pt-BR`() {
        assertEquals("R$ 0", formatPriceReais(0L))
        assertEquals("R$ 25", formatPriceReais(2500L))
        assertEquals("R$ 35", formatPriceReais(3500L))
        assertEquals("R$ 55", formatPriceReais(5500L))
        assertEquals("R$ 19,90", formatPriceReais(1990L))
        assertEquals("R$ 35,50", formatPriceReais(3550L))
        assertEquals("R$ 0,05", formatPriceReais(5L))
        assertEquals("R$ 1.250", formatPriceReais(125_000L))
        assertEquals("R$ 1.250,75", formatPriceReais(125_075L))
    }

    @Test
    fun `formatPriceInput outputs editable comma decimal without thousand separators`() {
        assertEquals("0,00", formatPriceInput(0L))
        assertEquals("35,00", formatPriceInput(3500L))
        assertEquals("19,90", formatPriceInput(1990L))
        assertEquals("0,05", formatPriceInput(5L))
        assertEquals("1250,75", formatPriceInput(125_075L))
    }

    @Test
    fun `parsePriceCents accepts valid Brazilian and dot formats and rejects malformed values`() {
        assertEquals(0L, parsePriceCents("0"))
        assertEquals(0L, parsePriceCents("0,00"))
        assertEquals(3500L, parsePriceCents("35"))
        assertEquals(3500L, parsePriceCents("35,00"))
        assertEquals(3550L, parsePriceCents("35,5"))
        assertEquals(3550L, parsePriceCents("35,50"))
        assertEquals(3550L, parsePriceCents("35.50"))
        assertEquals(3550L, parsePriceCents("35.5"))
        assertEquals(3500L, parsePriceCents("R$ 35,00"))
        assertEquals(3500L, parsePriceCents("  r$ 35  "))
        assertEquals(125_050L, parsePriceCents("1.250,50"))
        assertEquals(125L, parsePriceCents("1.25"))
        assertEquals(120L, parsePriceCents("1.2"))
        assertEquals(3_500L, parsePriceCents("R$\u00A035,00"))
        assertEquals(125_050L, parsePriceCents("\u00A0R$\u00A01.250,50\u00A0"))
        assertEquals(5L, parsePriceCents("0,05"))
        assertEquals(PriceParseResult.Valid(125_050L), parsePriceResult("1.250,50"))

        assertNull(parsePriceCents(""))
        assertNull(parsePriceCents("   "))
        assertNull(parsePriceCents("\u00A0\u00A0"))
        assertNull(parsePriceCents("-10"))
        assertNull(parsePriceCents("35,555"))
        assertNull(parsePriceCents("35.555"))
        assertNull(parsePriceCents("0.500"))
        assertNull(parsePriceCents("0.000"))
        assertNull(parsePriceCents("35.500"))
        assertNull(parsePriceCents("1.250"))
        assertNull(parsePriceCents("10.000"))
        assertNull(parsePriceCents("99.999"))
        assertNull(parsePriceCents("100.000"))
        assertNull(parsePriceCents("1.000.000"))
        assertNull(parsePriceCents("1\u00A0250"))
        assertNull(parsePriceCents("35,"))
        assertNull(parsePriceCents("35."))
        assertNull(parsePriceCents(",50"))
        assertNull(parsePriceCents("1.23,50"))
        assertNull(parsePriceCents("1.2.3"))
        assertNull(parsePriceCents("abc"))
        assertNull(parsePriceCents("99999999999999999999"))
    }

    @Test
    fun `parseDurationMinutes enforces domain bounds of 1 to 1440`() {
        assertEquals(1, parseDurationMinutes("1"))
        assertEquals(30, parseDurationMinutes(" 30 "))
        assertEquals(1440, parseDurationMinutes("1440"))

        assertNull(parseDurationMinutes("0"))
        assertNull(parseDurationMinutes("-15"))
        assertNull(parseDurationMinutes("1441"))
        assertNull(parseDurationMinutes("30.5"))
        assertNull(parseDurationMinutes(""))
    }

    @Test
    fun `formatShortHour formats whole hours and hours with minutes cleanly`() {
        assertEquals("0h", formatShortHour(0))
        assertEquals("0h30", formatShortHour(30))
        assertEquals("9h", formatShortHour(9 * 60))
        assertEquals("9h05", formatShortHour(9 * 60 + 5))
        assertEquals("9h30", formatShortHour(9 * 60 + 30))
        assertEquals("18h", formatShortHour(18 * 60))
        assertEquals("18h45", formatShortHour(18 * 60 + 45))
        assertEquals("24h", formatShortHour(24 * 60))
        assertEquals("0h", formatShortHour(-15))
        assertEquals("24h", formatShortHour(1500))
    }

    @Test
    fun `formatDaysCompact groups consecutive days with lowercase after first and joins non-consecutive with e`() {
        assertEquals("Sáb", formatDaysCompact(listOf(6)))
        assertEquals("Sex e sáb", formatDaysCompact(listOf(5, 6)))
        assertEquals("Seg e qua", formatDaysCompact(listOf(1, 3)))
        assertEquals("Ter a sex", formatDaysCompact(listOf(2, 3, 4, 5)))
        assertEquals("Seg a sáb", formatDaysCompact(listOf(1, 2, 3, 4, 5, 6)))
        assertEquals("Ter a sáb", formatDaysCompact(listOf(6, 4, 2, 5, 3, 2)))
        assertEquals("Seg a dom", formatDaysCompact(listOf(1, 2, 3, 4, 5, 6, 7)))
        assertEquals("Seg, qua e sex", formatDaysCompact(listOf(1, 3, 5)))
        assertEquals("Seg a qua e sex", formatDaysCompact(listOf(1, 2, 3, 5)))
        assertEquals("Seg a qua, sex e sáb", formatDaysCompact(listOf(1, 2, 3, 5, 6)))
        assertEquals("", formatDaysCompact(emptyList()))
    }

    @Test
    fun `formatWorkingHoursSummary handles empty uniform minutes non-consecutive single split two-pattern and varied schedules`() {
        assertEquals(
            "Sem expediente configurado",
            formatWorkingHoursSummary("pro-1", emptyList()),
        )

        val terASex = (2..5).map { day -> hours("d-$day", day, startHour = 9, endHour = 18) }
        assertEquals(
            "Ter a sex · 9h às 18h",
            formatWorkingHoursSummary("pro-1", terASex),
        )

        val withMinutes = (2..5).map { day ->
            hours("m-$day", day, startHour = 9, startMinute = 30, endHour = 18, endMinute = 30)
        }
        assertEquals(
            "Ter a sex · 9h30 às 18h30",
            formatWorkingHoursSummary("pro-1", withMinutes),
        )

        val nonConsecutive = listOf(1, 3, 5).map { day -> hours("nc-$day", day, startHour = 9, endHour = 18) }
        assertEquals(
            "Seg, qua e sex · 9h às 18h",
            formatWorkingHoursSummary("pro-1", nonConsecutive),
        )

        val singleDay = listOf(hours("sat", dayOfWeek = 6, startHour = 9, endHour = 14))
        assertEquals(
            "Sáb · 9h às 14h",
            formatWorkingHoursSummary("pro-1", singleDay),
        )

        val withLunch = (1..5).flatMap { day ->
            listOf(
                hours("am-$day", day, startHour = 9, endHour = 12),
                hours("pm-$day", day, startHour = 13, endHour = 19),
            )
        }
        assertEquals(
            "Seg a sex · 9h às 12h, 13h às 19h",
            formatWorkingHoursSummary("pro-1", withLunch),
        )

        val contiguous = listOf(
            hours("a", dayOfWeek = 1, startHour = 9, endHour = 12),
            hours("b", dayOfWeek = 1, startHour = 12, endHour = 18),
        )
        assertEquals(
            "Seg · 9h às 18h",
            formatWorkingHoursSummary("pro-1", contiguous),
        )

        val twoPatterns = (2..5).map { day -> hours("w-$day", day, startHour = 9, endHour = 19) } +
            hours("sat", dayOfWeek = 6, startHour = 9, endHour = 16)
        assertEquals(
            "Ter a sex 9h às 19h · Sáb 9h às 16h",
            formatWorkingHoursSummary("pro-1", twoPatterns),
        )

        val varied = listOf(
            hours("d1", dayOfWeek = 1, startHour = 8, endHour = 17),
            hours("d2", dayOfWeek = 2, startHour = 9, endHour = 18),
            hours("d3", dayOfWeek = 3, startHour = 10, endHour = 19),
        )
        assertEquals(
            "Horários variados",
            formatWorkingHoursSummary("pro-1", varied),
        )

        val endOfDay = listOf(
            hours("late", dayOfWeek = 5, startHour = 18, endHour = 24),
            hours("other", dayOfWeek = 1, startHour = 8, endHour = 12, professionalId = "pro-2"),
        )
        assertEquals(
            "Sex · 18h às 24h",
            formatWorkingHoursSummary("pro-1", endOfDay),
        )
    }

    @Test
    fun `parsePriceCents accepts exact ceiling and rejects one cent above with max price message`() {
        assertEquals(MAX_SERVICE_PRICE_CENTS, parsePriceCents("99999,99"))
        assertEquals(MAX_SERVICE_PRICE_CENTS, parsePriceCents("99.999,99"))
        assertEquals(MAX_SERVICE_PRICE_CENTS, parsePriceCents("99999.99"))
        assertEquals(MAX_SERVICE_PRICE_CENTS, parsePriceCents("R$ 99.999,99"))
        assertNull(servicePriceErrorMessage("99999,99"))
        assertNull(servicePriceErrorMessage("99.999,99"))

        for (overLimit in listOf("100000", "100000,00", "100.000,00", "100000.00", "R$ 100.000,00", "99999999999999999999")) {
            assertNull("valor acima do teto deveria ser recusado: $overLimit", parsePriceCents(overLimit))
            assertEquals("O preço máximo é R$ 99.999,99.", servicePriceErrorMessage(overLimit))
        }
        assertEquals(PriceParseResult.Invalid, parsePriceResult("100.000"))

        for (malformed in listOf("", "   ", "abc", "-10", "35,555")) {
            assertNull(parsePriceCents(malformed))
            assertEquals("Informe um preço válido (ex.: 35,00).", servicePriceErrorMessage(malformed))
        }
    }

    @Test
    fun `duplicate catalog name check ignores case accents collapsed spaces and own id`() {
        assertEquals("joao silva", normalizeCatalogName("  João   Silva  "))
        assertEquals("corte classico", normalizeCatalogName("CÓRTE\tClássico"))
        assertEquals("corte", normalizeCatalogName("\u00A0Corte\u00A0"))
        assertEquals("corte classico", normalizeCatalogName("\u00A0Corte\u00A0\u00A0Clássico\u00A0"))

        val services = listOf(
            ServiceEntity("s1", "Corte Clássico", 30, 3_500L, active = true),
            ServiceEntity("s2", "Pézinho", 15, 1_500L, active = false),
        )
        assertTrue(hasDuplicateServiceName("corte classico", services))
        assertTrue(hasDuplicateServiceName("  CORTE   CLÁSSICO  ", services))
        assertTrue(hasDuplicateServiceName("pezinho", services))
        assertFalse(hasDuplicateServiceName("Barba", services))
        assertFalse(hasDuplicateServiceName("corte classico", services, excludingId = "s1"))
        assertTrue(hasDuplicateServiceName("pezinho", services, excludingId = "s1"))

        val professionals = listOf(
            ProfessionalEntity("p1", "João", active = true),
            ProfessionalEntity("p2", "José   Carlos", active = false),
        )
        assertTrue(hasDuplicateProfessionalName("joao", professionals))
        assertTrue(hasDuplicateProfessionalName("  JOÃO ", professionals))
        assertTrue(hasDuplicateProfessionalName("Jose Carlos", professionals))
        assertFalse(hasDuplicateProfessionalName("João Pedro", professionals))
        assertFalse(hasDuplicateProfessionalName("joao", professionals, excludingId = "p1"))
        assertTrue(hasDuplicateProfessionalName("JOSE CARLOS", professionals, excludingId = "p1"))
    }

    @Test
    fun `catalog name normalization strips unicode spaces invisible marks and variation selectors without breaking real emojis or accents`() {
        assertEquals(3_500L, parsePriceCents("R$\u202F35,00"))
        assertEquals(3_500L, parsePriceCents("\u2007R$\u202F35,00\u2007"))
        assertNull(parsePriceCents("\u2007\u202F"))
        assertNull(parsePriceCents("1\u202F250"))

        val blankInputs = listOf(
            "",
            "   ",
            "\u00A0\u00A0",
            "\u2007",
            "\u202F",
            "\u200B",
            "\u200C\u200D\u200E\u200F",
            "\uFEFF",
            "\u202A\u202B\u202C\u202D\u202E",
            "\u2066\u2067\u2068\u2069",
            "\uFE0E\uFE0F\u20E3",
            " \u00A0\u2007\u202F\u200B\uFEFF\uFE0F\u20E3 ",
        )
        for (input in blankInputs) {
            assertEquals("deveria normalizar para vazio: ${input.map { it.code }}", "", normalizeCatalogName(input))
            assertFalse("não deveria aceitar nome invisível/vazio: ${input.map { it.code }}", hasCatalogNameText(input))
        }

        assertTrue(hasCatalogNameText("✂️"))
        assertTrue(hasCatalogNameText("😀"))
        assertTrue(hasCatalogNameText("João"))
        assertEquals("corte", normalizeCatalogName("Corte\u202F"))
        assertEquals("corte vip", normalizeCatalogName("\u200BCorte\u2007\u202FVIP\uFEFF"))
        assertEquals("corte \u2702", normalizeCatalogName("Corte ✂️"))
        assertEquals("corte \u2702", normalizeCatalogName("Corte ✂\uFE0E"))
        assertEquals("corte \u2702", normalizeCatalogName("Corte ✂"))
        assertEquals("combo 1", normalizeCatalogName("Combo 1️⃣"))
        assertEquals("combo 1", normalizeCatalogName("Combo 1\u20E3"))
        assertEquals("joao", normalizeCatalogName("\u202AJoão\u202C"))
        assertEquals("joao", normalizeCatalogName("\u2066Joao\u2069"))
        assertEquals("pezinho", normalizeCatalogName("P\u200Bézinho"))

        val services = listOf(
            ServiceEntity("s1", "Corte", 30, 3_500L, active = true),
            ServiceEntity("s2", "Corte ✂", 30, 4_000L, active = true),
            ServiceEntity("s3", "Combo 1\u20E3", 45, 6_000L, active = true),
            ServiceEntity("s4", "\u200B", 15, 1_000L, active = true),
        )
        assertTrue(hasDuplicateServiceName("Corte\u202F", services))
        assertTrue(hasDuplicateServiceName("\u200BCorte\u2007", services))
        assertTrue(hasDuplicateServiceName("Corte ✂️", services))
        assertTrue(hasDuplicateServiceName("Corte ✂\uFE0E", services))
        assertTrue(hasDuplicateServiceName("Combo 1️⃣", services))
        assertFalse(hasDuplicateServiceName("\u200B", services))
        assertFalse(hasDuplicateServiceName("Corte ✂️", services, excludingId = "s2"))

        val professionals = listOf(
            ProfessionalEntity("p1", "João", active = true),
            ProfessionalEntity("p2", "\u00A0\u200B", active = true),
        )
        assertTrue(hasDuplicateProfessionalName("João\u202F", professionals))
        assertTrue(hasDuplicateProfessionalName("\u202AJoao\u202C", professionals))
        assertTrue(hasDuplicateProfessionalName("\u2066JOÃO\u2069", professionals))
        assertTrue(hasDuplicateProfessionalName("\uFEFFJoão\u200B", professionals))
        assertFalse(hasDuplicateProfessionalName("\u00A0\u200B", professionals))
        assertFalse(hasDuplicateProfessionalName("João\u202F", professionals, excludingId = "p1"))
    }

    @Test
    fun `price change warning counts only future confirmed appointments with a stored price`() {
        val now = 1_700_000_000_000L
        val appointments = listOf(
            AppointmentEntity("frozen", "c1", "p1", "s1", now + 60_000L, now + 1_860_000L, "CONFIRMED", priceCents = 3_500),
            AppointmentEntity("no-price", "c1", "p1", "s1", now + 120_000L, now + 1_920_000L, "CONFIRMED", priceCents = 0),
            AppointmentEntity("past", "c1", "p1", "s1", now - 60_000L, now + 1_740_000L, "CONFIRMED", priceCents = 3_500),
            AppointmentEntity("cancelled", "c1", "p1", "s1", now + 300_000L, now + 2_100_000L, "CANCELLED", priceCents = 3_500),
            AppointmentEntity("other", "c1", "p1", "s2", now + 360_000L, now + 2_160_000L, "CONFIRMED", priceCents = 3_500),
        )

        assertEquals(1, countFutureFrozenPriceAppointmentsForService("s1", appointments, now))
        assertEquals(2, countFutureConfirmedAppointmentsForService("s1", appointments, now))
        // Reajuste para 40: o guardado a 35 continua a 35 → conta. Voltar para 35: nada muda para ninguém → 0.
        assertEquals(1, countFutureFrozenPriceAppointmentsForService("s1", appointments, now, newPriceCents = 4_000))
        assertEquals(0, countFutureFrozenPriceAppointmentsForService("s1", appointments, now, newPriceCents = 3_500))

        // R$ 0 congelado (priceFrozen = true) entra no aviso ao reajustar para R$ 40, e fica fora se o novo preço continuar R$ 0.
        val withFrozenZero = appointments + AppointmentEntity(
            "frozen-zero",
            "c1",
            "p1",
            "s1",
            now + 180_000L,
            now + 1_980_000L,
            "CONFIRMED",
            priceCents = 0L,
            priceFrozen = true,
        )
        assertEquals(2, countFutureFrozenPriceAppointmentsForService("s1", withFrozenZero, now, newPriceCents = 4_000))
        assertEquals(1, countFutureFrozenPriceAppointmentsForService("s1", withFrozenZero, now, newPriceCents = 0L))
    }

    @Test
    fun `future confirmed appointment counters ignore past exact-now cancelled and other ids`() {
        val now = 1_700_000_000_000L
        val appointments = listOf(
            AppointmentEntity("a-future-1", "c1", "p1", "s1", now + 60_000L, now + 1_860_000L, "CONFIRMED"),
            AppointmentEntity("a-future-2", "c1", "p2", "s1", now + 120_000L, now + 1_920_000L, "CONFIRMED"),
            AppointmentEntity("a-exact-now", "c1", "p1", "s1", now, now + 1_800_000L, "CONFIRMED"),
            AppointmentEntity("a-past", "c1", "p1", "s1", now - 60_000L, now + 1_740_000L, "CONFIRMED"),
            AppointmentEntity("a-cancelled", "c1", "p1", "s1", now + 300_000L, now + 2_100_000L, "CANCELLED"),
            AppointmentEntity("a-other-svc", "c1", "p1", "s2", now + 360_000L, now + 2_160_000L, "CONFIRMED"),
        )

        assertEquals(2, countFutureConfirmedAppointmentsForService("s1", appointments, now))
        assertEquals(1, countFutureConfirmedAppointmentsForService("s2", appointments, now))
        assertEquals(0, countFutureConfirmedAppointmentsForService("s3", appointments, now))

        assertEquals(2, countFutureConfirmedAppointmentsForProfessional("p1", appointments, now))
        assertEquals(1, countFutureConfirmedAppointmentsForProfessional("p2", appointments, now))
        assertEquals(0, countFutureConfirmedAppointmentsForProfessional("p3", appointments, now))

        assertEquals(
            "João tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?",
            deactivateWithFutureAppointmentsMessage("João", 1),
        )
        assertEquals(
            "Corte tem 2 horários marcados. Eles continuam valendo, mas não poderão ser remarcados enquanto estiver desativado. Desativar mesmo assim?",
            deactivateWithFutureAppointmentsMessage("Corte", 2),
        )
        assertEquals(
            "Serviço salvo. 1 horário já marcado continua com o preço antigo.",
            servicePriceChangedWithFutureAppointmentsMessage(1),
        )
        assertEquals(
            "Serviço salvo. Os 3 horários já marcados continuam com o preço antigo.",
            servicePriceChangedWithFutureAppointmentsMessage(3),
        )
    }
}
