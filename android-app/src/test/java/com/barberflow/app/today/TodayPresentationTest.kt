package com.barberflow.app.today

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class TodayPresentationTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2025, 12, 16) // terça-feira

    private val cut = ServiceEntity("svc-cut", "Corte", 30, 3500L)
    private val beard = ServiceEntity("svc-beard", "Barba", 20, 2500L)
    private val combo = ServiceEntity("svc-combo", "Corte + barba", 45, 5500L)
    private val premium = ServiceEntity("svc-premium", "Combo completo", 60, 10000L)

    private val rafael = ProfessionalEntity("pro-rafael", "Rafael")
    private val bruno = ProfessionalEntity("pro-bruno", "Bruno")

    private val joao = ClientEntity("cli-joao", "João Pedro", "+5534991234567")
    private val marcos = ClientEntity("cli-marcos", "Marcos Silva", "+5534991234568")
    private val lucas = ClientEntity("cli-lucas", "Lucas Andrade", "+5534991234569")

    private val services = listOf(cut, beard, combo, premium)
    private val professionals = listOf(rafael, bruno)
    private val clients = listOf(joao, marcos, lucas)

    private fun epochMs(date: LocalDate, time: LocalTime, targetZone: ZoneId = zone): Long =
        LocalDateTime.of(date, time).atZone(targetZone).toInstant().toEpochMilli()

    private fun appointment(
        id: String,
        date: LocalDate = day,
        start: LocalTime,
        durationMinutes: Long = 30L,
        clientId: String = joao.id,
        professionalId: String = rafael.id,
        serviceId: String = cut.id,
        status: String = APPOINTMENT_STATUS_CONFIRMED,
        targetZone: ZoneId = zone,
    ): AppointmentEntity {
        val startMs = epochMs(date, start, targetZone)
        return AppointmentEntity(
            id = id,
            clientId = clientId,
            professionalId = professionalId,
            serviceId = serviceId,
            startsAtEpochMs = startMs,
            endsAtEpochMs = startMs + durationMinutes * 60_000L,
            status = status,
        )
    }

    @Test
    fun `formatTodayDateHeader formats all weekdays and months in pt-BR uppercase`() {
        assertEquals("SEGUNDA, 15 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 15)))
        assertEquals("TERÇA, 16 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 16)))
        assertEquals("QUARTA, 17 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 17)))
        assertEquals("QUINTA, 18 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 18)))
        assertEquals("SEXTA, 19 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 19)))
        assertEquals("SÁBADO, 20 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 20)))
        assertEquals("DOMINGO, 21 DE DEZEMBRO", formatTodayDateHeader(LocalDate.of(2025, 12, 21)))

        assertEquals("QUINTA, 1 DE JANEIRO", formatTodayDateHeader(LocalDate.of(2026, 1, 1)))
        assertEquals("DOMINGO, 1 DE FEVEREIRO", formatTodayDateHeader(LocalDate.of(2026, 2, 1)))
        assertEquals("DOMINGO, 1 DE MARÇO", formatTodayDateHeader(LocalDate.of(2026, 3, 1)))
        assertEquals("QUARTA, 1 DE ABRIL", formatTodayDateHeader(LocalDate.of(2026, 4, 1)))
        assertEquals("SEXTA, 1 DE MAIO", formatTodayDateHeader(LocalDate.of(2026, 5, 1)))
        assertEquals("SEGUNDA, 1 DE JUNHO", formatTodayDateHeader(LocalDate.of(2026, 6, 1)))
        assertEquals("QUARTA, 1 DE JULHO", formatTodayDateHeader(LocalDate.of(2026, 7, 1)))
        assertEquals("SÁBADO, 1 DE AGOSTO", formatTodayDateHeader(LocalDate.of(2026, 8, 1)))
        assertEquals("TERÇA, 1 DE SETEMBRO", formatTodayDateHeader(LocalDate.of(2026, 9, 1)))
        assertEquals("QUINTA, 1 DE OUTUBRO", formatTodayDateHeader(LocalDate.of(2026, 10, 1)))
        assertEquals("DOMINGO, 1 DE NOVEMBRO", formatTodayDateHeader(LocalDate.of(2026, 11, 1)))
    }

    @Test
    fun `greetingFor respects morning afternoon and evening boundaries`() {
        assertEquals("Bom dia", greetingFor(LocalTime.of(0, 0)))
        assertEquals("Bom dia", greetingFor(LocalTime.of(9, 10)))
        assertEquals("Bom dia", greetingFor(LocalTime.of(11, 59)))

        assertEquals("Boa tarde", greetingFor(LocalTime.of(12, 0)))
        assertEquals("Boa tarde", greetingFor(LocalTime.of(15, 30)))
        assertEquals("Boa tarde", greetingFor(LocalTime.of(17, 59)))

        assertEquals("Boa noite", greetingFor(LocalTime.of(18, 0)))
        assertEquals("Boa noite", greetingFor(LocalTime.of(21, 15)))
        assertEquals("Boa noite", greetingFor(LocalTime.of(23, 59)))
    }

    @Test
    fun `formatBrl omits cents on whole amounts and formats thousands and decimals in pt-BR`() {
        assertEquals("R$ 0", formatBrl(0L))
        assertEquals("R$ 25", formatBrl(2500L))
        assertEquals("R$ 315", formatBrl(31500L))
        assertEquals("R$ 315,50", formatBrl(31550L))
        assertEquals("R$ 35,05", formatBrl(3505L))
        assertEquals("R$ 0,50", formatBrl(50L))
        assertEquals("R$ 0,05", formatBrl(5L))
        assertEquals("R$ 1.000", formatBrl(100000L))
        assertEquals("R$ 1.250,75", formatBrl(125075L))
        assertEquals("R$ 1.000.000", formatBrl(100000000L))
        assertEquals("-R$ 35", formatBrl(-3500L))
        assertEquals("-R$ 35,50", formatBrl(-3550L))
    }

    @Test
    fun `formatCountdown formats now minutes and hours`() {
        assertEquals("agora", formatCountdown(-10L))
        assertEquals("agora", formatCountdown(0L))
        assertEquals("em 1 min", formatCountdown(1L))
        assertEquals("em 20 min", formatCountdown(20L))
        assertEquals("em 59 min", formatCountdown(59L))
        assertEquals("em 1 h", formatCountdown(60L))
        assertEquals("em 1 h 05", formatCountdown(65L))
        assertEquals("em 1 h 20", formatCountdown(80L))
        assertEquals("em 2 h", formatCountdown(120L))
        assertEquals("em 2 h 15", formatCountdown(135L))
    }

    @Test
    fun `formatDuration formats minutes and hours cleanly`() {
        assertEquals("", formatDuration(-5L))
        assertEquals("", formatDuration(0L))
        assertEquals("20 min", formatDuration(20L))
        assertEquals("45 min", formatDuration(45L))
        assertEquals("1 h", formatDuration(60L))
        assertEquals("1 h 05", formatDuration(65L))
        assertEquals("1 h 30", formatDuration(90L))
        assertEquals("2 h", formatDuration(120L))
    }

    @Test
    fun `formatConversationAttention ignores unlinked and formats needs-you counts`() {
        assertNull(formatConversationAttention(0, 0))
        assertNull(formatConversationAttention(-1, 0))
        assertNull(formatConversationAttention(3, 0))
        assertEquals("1 conversa precisa de você", formatConversationAttention(0, 1))
        assertEquals("4 conversas precisam de você", formatConversationAttention(0, 4))
        assertEquals("1 conversa precisa de você", formatConversationAttention(2, 1))
        assertEquals("2 conversas precisam de você", formatConversationAttention(1, 2))
    }

    @Test
    fun `computeDayProgress calculates fraction label and clamps invalid bounds`() {
        val empty = computeDayProgress(pastCount = 0, totalCount = 0)
        assertEquals(0f, empty.fraction, 0.0001f)
        assertEquals("Nenhum atendimento hoje", empty.label)

        val nonePast = computeDayProgress(pastCount = 0, totalCount = 6)
        assertEquals(0f, nonePast.fraction, 0.0001f)
        assertEquals(0, nonePast.pastCount)
        assertEquals(6, nonePast.upcomingCount)
        assertEquals("6 pela frente", nonePast.label)

        val onePast = computeDayProgress(pastCount = 1, totalCount = 7)
        assertEquals(1f / 7f, onePast.fraction, 0.0001f)
        assertEquals(1, onePast.pastCount)
        assertEquals(6, onePast.upcomingCount)
        assertEquals("1 já passou · 6 pela frente", onePast.label)

        val manyPast = computeDayProgress(pastCount = 3, totalCount = 7)
        assertEquals(3f / 7f, manyPast.fraction, 0.0001f)
        assertEquals("3 já passaram · 4 pela frente", manyPast.label)

        val allPastSingle = computeDayProgress(pastCount = 1, totalCount = 1)
        assertEquals(1f, allPastSingle.fraction, 0.0001f)
        assertEquals("1 já passou · nenhum pela frente", allPastSingle.label)

        val allPastMany = computeDayProgress(pastCount = 4, totalCount = 4)
        assertEquals(1f, allPastMany.fraction, 0.0001f)
        assertEquals("4 já passaram · nenhum pela frente", allPastMany.label)

        val clamped = computeDayProgress(pastCount = 10, totalCount = 3)
        assertEquals(3, clamped.pastCount)
        assertEquals(0, clamped.upcomingCount)
        assertEquals(1f, clamped.fraction, 0.0001f)
    }

    @Test
    fun `buildTodayPresentation reproduces day summary progress and upcoming cards`() {
        val entries = listOf(
            appointment("past-0830", start = LocalTime.of(8, 30), durationMinutes = 30L, serviceId = cut.id, clientId = lucas.id, professionalId = bruno.id),
            appointment("next-0930", start = LocalTime.of(9, 30), durationMinutes = 45L, serviceId = combo.id, clientId = joao.id, professionalId = rafael.id),
            appointment("cancelled-1000", start = LocalTime.of(10, 0), durationMinutes = 30L, serviceId = premium.id, status = APPOINTMENT_STATUS_CANCELLED),
            appointment("card-1030", start = LocalTime.of(10, 30), durationMinutes = 30L, serviceId = cut.id, clientId = marcos.id, professionalId = bruno.id),
            appointment("card-1100", start = LocalTime.of(11, 0), durationMinutes = 20L, serviceId = beard.id, clientId = lucas.id, professionalId = rafael.id),
            appointment("card-1400", start = LocalTime.of(14, 0), durationMinutes = 45L, serviceId = combo.id, clientId = joao.id, professionalId = rafael.id),
            appointment("card-1500", start = LocalTime.of(15, 0), durationMinutes = 45L, serviceId = combo.id, clientId = marcos.id, professionalId = bruno.id),
            appointment("card-1600", start = LocalTime.of(16, 0), durationMinutes = 45L, serviceId = combo.id, clientId = lucas.id, professionalId = rafael.id),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 10)),
            zone = zone,
        )

        assertEquals("TERÇA, 16 DE DEZEMBRO", view.dateHeader)
        assertEquals("Bom dia", view.greeting)
        assertEquals(7, view.totalAppointments)
        assertEquals("R$ 315", view.expectedRevenueLabel)
        assertEquals("1 já passou · 6 pela frente", view.progress.label)
        assertEquals(1f / 7f, view.progress.fraction, 0.0001f)

        assertEquals(DEFAULT_UPCOMING_LIMIT, view.upcoming.size)
        assertEquals(listOf("next-0930", "card-1030", "card-1100", "card-1400"), view.upcoming.map { it.appointmentId })

        val first = view.upcoming[0]
        assertTrue(first.isNext)
        assertEquals("09:30", first.timeLabel)
        assertEquals("45 min", first.durationLabel)
        assertEquals("João Pedro", first.clientName)
        assertEquals("Corte + barba · Rafael", first.subtitle)
        assertEquals("em 20 min", first.countdownLabel)
        assertNull(first.priceLabel)

        val second = view.upcoming[1]
        assertFalse(second.isNext)
        assertEquals("10:30", second.timeLabel)
        assertEquals("30 min", second.durationLabel)
        assertEquals("Marcos Silva", second.clientName)
        assertEquals("Corte · Bruno", second.subtitle)
        assertNull(second.countdownLabel)
        assertEquals("R$ 35", second.priceLabel)

        val third = view.upcoming[2]
        assertFalse(third.isNext)
        assertEquals("R$ 25", third.priceLabel)
    }

    @Test
    fun `buildTodayPresentation uses fallbacks for missing client professional and service`() {
        val entries = listOf(
            appointment("orphan-next", start = LocalTime.of(10, 0), durationMinutes = 30L, clientId = "missing", professionalId = "missing", serviceId = "missing"),
            appointment("orphan-later", start = LocalTime.of(11, 0), durationMinutes = 30L, clientId = "missing", professionalId = "missing", serviceId = "missing"),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 0)),
            zone = zone,
        )

        assertEquals(2, view.totalAppointments)
        assertEquals("R$ 0", view.expectedRevenueLabel)
        assertEquals(2, view.upcoming.size)

        val first = view.upcoming[0]
        assertEquals("Cliente", first.clientName)
        assertEquals("Profissional", first.subtitle)
        assertEquals("em 1 h", first.countdownLabel)
        assertNull(first.priceLabel)

        val second = view.upcoming[1]
        assertEquals("Cliente", second.clientName)
        assertEquals("Profissional", second.subtitle)
        assertNull(second.priceLabel)
    }

    @Test
    fun `buildTodayPresentation keeps appointment at current minute as now regardless of seconds`() {
        val entries = listOf(
            appointment("at-0930", start = LocalTime.of(9, 30), durationMinutes = 30L, serviceId = cut.id),
        )

        val duringMinute = buildTodayPresentation(
            appointments = entries,
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 30, 45)),
            zone = zone,
        )
        assertEquals(1, duringMinute.upcoming.size)
        assertEquals("agora", duringMinute.upcoming.first().countdownLabel)
        assertEquals("1 pela frente", duringMinute.progress.label)

        val nextMinute = buildTodayPresentation(
            appointments = entries,
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 31, 0)),
            zone = zone,
        )
        assertTrue(nextMinute.upcoming.isEmpty())
        assertEquals(1f, nextMinute.progress.fraction, 0.0001f)
        assertEquals("1 já passou · nenhum pela frente", nextMinute.progress.label)
    }

    @Test
    fun `buildTodayPresentation handles empty day midnight crossing duration same-time tie and timezone`() {
        val emptyView = buildTodayPresentation(
            appointments = emptyList(),
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(14, 0)),
            zone = zone,
        )
        assertEquals("Boa tarde", emptyView.greeting)
        assertEquals(0, emptyView.totalAppointments)
        assertEquals("R$ 0", emptyView.expectedRevenueLabel)
        assertEquals("Nenhum atendimento hoje", emptyView.progress.label)
        assertTrue(emptyView.upcoming.isEmpty())

        // 23:45 em Sao Paulo cruza a meia-noite terminando as 00:15 (30 min), e dois no mesmo horario.
        val lateA = appointment("a-late", start = LocalTime.of(23, 45), durationMinutes = 30L, serviceId = cut.id)
        val lateB = appointment("b-late", start = LocalTime.of(23, 45), durationMinutes = 20L, serviceId = beard.id, professionalId = bruno.id)
        val saoPauloView = buildTodayPresentation(
            appointments = listOf(lateB, lateA),
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(22, 25)),
            zone = zone,
        )
        assertEquals("Boa noite", saoPauloView.greeting)
        assertEquals(2, saoPauloView.upcoming.size)
        assertEquals("a-late", saoPauloView.upcoming[0].appointmentId)
        assertTrue(saoPauloView.upcoming[0].isNext)
        assertEquals("30 min", saoPauloView.upcoming[0].durationLabel)
        assertEquals("em 1 h 20", saoPauloView.upcoming[0].countdownLabel)
        assertFalse(saoPauloView.upcoming[1].isNext)
        assertEquals("R$ 25", saoPauloView.upcoming[1].priceLabel)

        // O mesmo instante (22:25 em Sao Paulo) ja e 01:25 do dia 17 em UTC.
        val utcView = buildTodayPresentation(
            appointments = listOf(lateA),
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(22, 25)),
            zone = ZoneId.of("UTC"),
        )
        assertEquals("QUARTA, 17 DE DEZEMBRO", utcView.dateHeader)
        assertEquals("Bom dia", utcView.greeting)
        assertEquals("02:45", utcView.upcoming.first().timeLabel)
    }

    @Test
    fun `buildTodayPresentation keeps snapshotted appointment price after service reprice and falls back when zero`() {
        val repricedCut = cut.copy(priceCents = 5000L)
        val entries = listOf(
            appointment("next-old", start = LocalTime.of(9, 30), serviceId = cut.id).copy(priceCents = 3500L),
            appointment("later-old", start = LocalTime.of(10, 30), serviceId = cut.id).copy(priceCents = 3500L),
            appointment("later-zero", start = LocalTime.of(11, 30), serviceId = cut.id).copy(priceCents = 0L),
            appointment("later-orphan-priced", start = LocalTime.of(12, 30), serviceId = "missing").copy(priceCents = 4200L),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = listOf(repricedCut),
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 0)),
            zone = zone,
        )

        assertEquals("R$ 162", view.expectedRevenueLabel)
        assertNull(view.upcoming[0].priceLabel) // próximo atendimento mostra contagem regressiva
        assertEquals("R$ 35", view.upcoming[1].priceLabel)
        assertEquals("R$ 50", view.upcoming[2].priceLabel)
        assertEquals("R$ 42", view.upcoming[3].priceLabel)
    }

    @Test
    fun `buildTodayPresentation hides priceLabel when existing service and appointment both have zero price`() {
        val zeroService = ServiceEntity("svc-zero", "Avaliação", 30, 0L)
        val entries = listOf(
            appointment("next-zero", start = LocalTime.of(9, 30), serviceId = zeroService.id).copy(priceCents = 0L),
            appointment("later-zero", start = LocalTime.of(10, 30), serviceId = zeroService.id).copy(priceCents = 0L),
            appointment("later-snap", start = LocalTime.of(11, 30), serviceId = zeroService.id).copy(priceCents = 3500L),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = listOf(zeroService),
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 0)),
            zone = zone,
        )

        assertEquals("R$ 35", view.expectedRevenueLabel)
        assertNull(view.upcoming[0].priceLabel)
        assertNull(view.upcoming[1].priceLabel)
        assertEquals("R$ 35", view.upcoming[2].priceLabel)
    }

    @Test
    fun `buildTodayPresentation keeps frozen zero price at zero after service reprice while legacy zero follows new price`() {
        val repricedService = ServiceEntity("svc-free", "Avaliação", 30, 5000L)
        val entries = listOf(
            appointment("frozen-zero", start = LocalTime.of(9, 30), serviceId = repricedService.id).copy(priceCents = 0L, priceFrozen = true),
            appointment("frozen-zero-later", start = LocalTime.of(10, 30), serviceId = repricedService.id).copy(priceCents = 0L, priceFrozen = true),
            appointment("legacy-zero", start = LocalTime.of(11, 30), serviceId = repricedService.id).copy(priceCents = 0L, priceFrozen = false),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = listOf(repricedService),
            clients = clients,
            professionals = professionals,
            nowEpochMs = epochMs(day, LocalTime.of(9, 0)),
            zone = zone,
        )

        assertEquals("R$ 50", view.expectedRevenueLabel)
        assertNull(view.upcoming[0].priceLabel)
        assertNull(view.upcoming[1].priceLabel)
        assertEquals("R$ 50", view.upcoming[2].priceLabel)
    }

    @Test
    fun `buildTodayPresentation preserves offset on second occurrence of DST fallback repeated hour`() {
        val nyZone = ZoneId.of("America/New_York")
        // 2026-11-01 em America/New_York: 01:30 ocorre duas vezes (05:30Z EDT e 06:30Z EST).
        val firstOccurrenceMs = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val secondOccurrenceNowMs = Instant.parse("2026-11-01T06:30:45Z").toEpochMilli()
        val nextStartMs = Instant.parse("2026-11-01T06:45:00Z").toEpochMilli()
        val entries = listOf(
            AppointmentEntity("dst-first", joao.id, rafael.id, cut.id, firstOccurrenceMs, firstOccurrenceMs + 30 * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("dst-next", marcos.id, rafael.id, beard.id, nextStartMs, nextStartMs + 20 * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = services,
            clients = clients,
            professionals = professionals,
            nowEpochMs = secondOccurrenceNowMs,
            zone = nyZone,
        )

        assertEquals(1, view.progress.pastCount)
        assertEquals(listOf("dst-next"), view.upcoming.map { it.appointmentId })
        assertTrue(view.upcoming[0].isNext)
        assertEquals("em 15 min", view.upcoming[0].countdownLabel)
    }

    @Test(timeout = 30_000)
    fun `buildTodayPresentation sanitizes bidi zwj filler and dirty composite emoji names`() {
        val hiddenClient = ClientEntity("cli-hidden", "\u200E\u200D\u3164\u2800\uFE0F", "+5534991110001")
        val dirtyClient = ClientEntity("cli-dirty", "\u200E\u00A0Maria\u0085\u200B \uD83D\uDC69\u200D\uD83D\uDCBB\u202E", "+5534991110002")
        val hiddenPro = ProfessionalEntity("pro-hidden", "\u200D\u3164\u2800")
        val dirtyPro = ProfessionalEntity("pro-dirty", "\u200F  Bruno\u0007 \uD83D\uDC69\u200D\uD83D\uDCBB\u2066")
        val hiddenSvc = ServiceEntity("svc-hidden", "\u200B\u200D\u3164", 30, 3500L)
        val dirtySvc = ServiceEntity("svc-dirty", "\u200EBarba\u00A0 \uD83D\uDC69\u200D\uD83D\uDCBB\uFEFF", 20, 2500L)

        val entries = listOf(
            appointment("a-hidden", start = LocalTime.of(10, 0), clientId = hiddenClient.id, professionalId = hiddenPro.id, serviceId = hiddenSvc.id),
            appointment("a-dirty", start = LocalTime.of(11, 0), clientId = dirtyClient.id, professionalId = dirtyPro.id, serviceId = dirtySvc.id),
        )

        val view = buildTodayPresentation(
            appointments = entries,
            services = listOf(hiddenSvc, dirtySvc),
            clients = listOf(hiddenClient, dirtyClient),
            professionals = listOf(hiddenPro, dirtyPro),
            nowEpochMs = epochMs(day, LocalTime.of(9, 0)),
            zone = zone,
        )

        assertEquals(2, view.upcoming.size)
        assertEquals("Cliente", view.upcoming[0].clientName)
        assertEquals("Profissional", view.upcoming[0].subtitle)

        assertEquals("Maria \uD83D\uDC69\u200D\uD83D\uDCBB", view.upcoming[1].clientName)
        assertEquals("Barba \uD83D\uDC69\u200D\uD83D\uDCBB · Bruno \uD83D\uDC69\u200D\uD83D\uDCBB", view.upcoming[1].subtitle)
    }

    @Test
    fun `buildTodaySummaryWithEntries matches buildTodaySummary and buildTodayPresentation for DST cancelled and missing service`() {
        val nyZone = ZoneId.of("America/New_York")
        // 2026-11-01 em America/New_York: 01:30 ocorre duas vezes (05:30Z EDT e 06:30Z EST).
        val firstOccurrenceMs = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val secondOccurrenceMs = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
        val secondOccurrenceNowMs = Instant.parse("2026-11-01T06:30:45Z").toEpochMilli()
        val nowMinuteEpochMs = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
        val dstDate = LocalDate.of(2026, 11, 1)
        val dstNowTime = LocalTime.of(1, 30)

        val entries = listOf(
            AppointmentEntity("dst-cancelled", marcos.id, bruno.id, cut.id, secondOccurrenceMs, secondOccurrenceMs + 30 * 60_000L, APPOINTMENT_STATUS_CANCELLED),
            AppointmentEntity("dst-orphan", joao.id, rafael.id, "missing-svc", secondOccurrenceMs + 45 * 60_000L, secondOccurrenceMs + 75 * 60_000L, APPOINTMENT_STATUS_CONFIRMED, priceCents = 4200L),
            AppointmentEntity("dst-first", joao.id, rafael.id, cut.id, firstOccurrenceMs, firstOccurrenceMs + 30 * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("dst-at-now", lucas.id, bruno.id, beard.id, secondOccurrenceMs, secondOccurrenceMs + 20 * 60_000L, APPOINTMENT_STATUS_CONFIRMED),
            AppointmentEntity("dst-zero-service", marcos.id, rafael.id, "missing-zero", secondOccurrenceMs + 90 * 60_000L, secondOccurrenceMs + 120 * 60_000L, APPOINTMENT_STATUS_CONFIRMED, priceCents = 0L),
        )

        val summary = buildTodaySummary(entries, services, clients, professionals, dstDate, dstNowTime, nyZone, nowMinuteEpochMs)
        val result = buildTodaySummaryWithEntries(entries, services, clients, professionals, dstDate, dstNowTime, nyZone, nowMinuteEpochMs)
        assertEquals(summary, result.summary)
        assertEquals(
            listOf("dst-first", "dst-at-now", "dst-orphan", "dst-zero-service"),
            result.activeEntries.map { it.appointment.id },
        )
        assertEquals(listOf(3500L, 2500L, 4200L, 0L), result.activeEntries.map { it.servicePriceCents })
        assertTrue(result.activeEntries.none { it.item.isCancelled })

        val view = buildTodayPresentation(entries, services, clients, professionals, secondOccurrenceNowMs, nyZone)
        assertEquals(4, view.totalAppointments)
        assertEquals("R$ 102", view.expectedRevenueLabel)
        assertEquals(1, view.progress.pastCount)
        assertEquals(listOf("dst-at-now", "dst-orphan", "dst-zero-service"), view.upcoming.map { it.appointmentId })
        assertEquals("agora", view.upcoming[0].countdownLabel)
        assertNull(view.upcoming[0].priceLabel)
        assertEquals("R$ 42", view.upcoming[1].priceLabel)
        assertEquals("Rafael", view.upcoming[1].subtitle)
        assertNull(view.upcoming[2].priceLabel)
    }
}
