package com.barberflow.app.barbearia

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class ClientPresentationTest {
    private val zone = ZoneId.of("America/Sao_Paulo")

    private fun epochMs(
        date: LocalDate,
        time: LocalTime,
        targetZone: ZoneId = zone,
    ): Long = LocalDateTime.of(date, time).atZone(targetZone).toInstant().toEpochMilli()

    private fun appointment(
        id: String,
        clientId: String = "cli-1",
        date: LocalDate,
        time: LocalTime = LocalTime.of(10, 0),
        status: String = "CONFIRMED",
        targetZone: ZoneId = zone,
    ): AppointmentEntity {
        val start = epochMs(date, time, targetZone)
        return AppointmentEntity(
            id = id,
            clientId = clientId,
            professionalId = "pro-1",
            serviceId = "svc-1",
            startsAtEpochMs = start,
            endsAtEpochMs = start + 30 * 60_000L,
            status = status,
        )
    }

    @Test
    fun `normalizeSearchText strips accents casing and outer whitespace`() {
        assertEquals("joao pedro", normalizeSearchText("  João Pedro  "))
        assertEquals("andre souza", normalizeSearchText("ANDRÉ SOUZA"))
        assertEquals("tiago goncalves", normalizeSearchText("Tiago Gonçalves"))
        assertEquals("erico muller", normalizeSearchText("Érico Müller"))
    }

    @Test
    fun `filterClients matches names ignoring accents and case and matches phones by digits`() {
        val clients = listOf(
            ClientEntity("1", "André Souza", "+5534998112020"),
            ClientEntity("2", "João Pedro", "(34) 99123-4567"),
            ClientEntity("3", "Tiago Gonçalves", "34997023344"),
            ClientEntity("4", "Bruno Lima", ""),
        )

        assertEquals(clients, filterClients(clients, ""))
        assertEquals(clients, filterClients(clients, "   "))

        assertEquals(listOf("2"), filterClients(clients, "joao").map { it.id })
        assertEquals(listOf("2"), filterClients(clients, "JOÃO").map { it.id })
        assertEquals(listOf("1"), filterClients(clients, "andre").map { it.id })
        assertEquals(listOf("3"), filterClients(clients, "goncalves").map { it.id })

        assertEquals(listOf("2"), filterClients(clients, "99123").map { it.id })
        assertEquals(listOf("2"), filterClients(clients, "34991234567").map { it.id })
        assertEquals(listOf("1"), filterClients(clients, "(34) 99811-2020").map { it.id })
        assertEquals(listOf("3"), filterClients(clients, "99702-3344").map { it.id })

        assertTrue(filterClients(clients, "zzz").isEmpty())
        assertTrue(filterClients(clients, "9999999").isEmpty())
    }

    @Test
    fun `formatPhone handles Brazilian formats country code empty and non-BR numbers`() {
        assertEquals("(34) 99123-4567", formatPhone("34991234567"))
        assertEquals("(34) 99123-4567", formatPhone("+5534991234567"))
        assertEquals("(34) 99123-4567", formatPhone("5534991234567"))
        assertEquals("(34) 99123-4567", formatPhone("(34) 99123-4567"))
        assertEquals("(34) 3212-4567", formatPhone("3432124567"))
        assertEquals("(34) 3212-4567", formatPhone("+553432124567"))
        assertEquals("99123-4567", formatPhone("991234567"))
        assertEquals("3212-4567", formatPhone("32124567"))
        assertEquals("", formatPhone(""))
        assertEquals("", formatPhone("   "))
        assertEquals("+1 202 555 0143", formatPhone("+1 202 555 0143"))
        assertEquals("1234", formatPhone(" 1234 "))
        assertEquals("ramal 12345678", formatPhone("ramal 12345678"))
    }

    @Test
    fun `isValidClientPhone allows empty and 8 to 15 digits without letters and rejects invalid inputs`() {
        assertTrue(isValidClientPhone(""))
        assertTrue(isValidClientPhone("   "))
        assertTrue(isValidClientPhone("32124567"))
        assertTrue(isValidClientPhone("3212-4567"))
        assertTrue(isValidClientPhone("(34) 99123-4567"))
        assertTrue(isValidClientPhone("+55 34 99123-4567"))
        assertTrue(isValidClientPhone("123456789012345"))

        assertFalse(isValidClientPhone("1"))
        assertFalse(isValidClientPhone("1234567"))
        assertFalse(isValidClientPhone("1234567890123456"))
        assertFalse(isValidClientPhone("---"))
        assertFalse(isValidClientPhone("() - +"))
        assertFalse(isValidClientPhone("abc"))
        assertFalse(isValidClientPhone("3499123456a"))
        assertFalse(isValidClientPhone("ramal 12345678"))
    }

    @Test
    fun `nameInitials builds one or two uppercase initials`() {
        assertEquals("AS", nameInitials("André Souza"))
        assertEquals("JP", nameInitials("João Pedro"))
        assertEquals("PS", nameInitials("Pedro da Silva"))
        assertEquals("M", nameInitials("Maria"))
        assertEquals("R", nameInitials("Rafael", maxChars = 1))
        assertEquals("B", nameInitials("Bruno Lima", maxChars = 1))
        assertEquals("?", nameInitials("   "))
    }

    @Test
    fun `nameInitials skips emojis and punctuation by code point and falls back to question mark`() {
        assertEquals("J", nameInitials("💈 João"))
        assertEquals("JS", nameInitials("João 💈 Silva"))
        assertEquals("?", nameInitials("💈"))
        assertEquals("J", nameInitials("💈João"))
        assertEquals("JS", nameInitials("💈João 🔥Silva"))
        assertEquals("AM", nameInitials("✂️ Ana Maria"))
        assertEquals("?", nameInitials("💈🔥"))
        assertEquals("?", nameInitials("---"))
        assertEquals("J", nameInitials("💈 João", maxChars = 1))
        assertEquals("51", nameInitials("+55 11"))
        assertEquals("𐐏S", nameInitials("𐐷 Silva"))
    }

    @Test
    fun `buildClientVisitSummary returns Novo cliente when there are no confirmed appointments`() {
        val now = epochMs(LocalDate.of(2026, 12, 16), LocalTime.of(9, 10))

        val empty = buildClientVisitSummary("cli-1", emptyList(), now, zone)
        assertEquals("Novo cliente", empty.text)
        assertFalse(empty.hasUpcoming)
        assertFalse(empty.isTodayUpcoming)

        val onlyCancelledAndOtherClient = listOf(
            appointment("a1", clientId = "cli-1", date = LocalDate.of(2026, 11, 28), status = "CANCELLED"),
            appointment("a2", clientId = "cli-1", date = LocalDate.of(2026, 12, 20), status = "CANCELLED"),
            appointment("a3", clientId = "cli-2", date = LocalDate.of(2026, 12, 20), status = "CONFIRMED"),
        )
        val ignored = buildClientVisitSummary("cli-1", onlyCancelledAndOtherClient, now, zone)
        assertEquals("Novo cliente", ignored.text)
        assertFalse(ignored.hasUpcoming)
    }

    @Test
    fun `buildClientVisitSummary picks latest past and earliest upcoming confirmed appointments`() {
        val now = epochMs(LocalDate.of(2026, 12, 16), LocalTime.of(9, 10))
        val entries = listOf(
            appointment("old-1", date = LocalDate.of(2026, 10, 14)),
            appointment("old-2", date = LocalDate.of(2026, 11, 28)),
            appointment("old-cancelled", date = LocalDate.of(2026, 12, 10), status = "CANCELLED"),
            appointment("next-1", date = LocalDate.of(2026, 12, 20)),
            appointment("next-2", date = LocalDate.of(2026, 12, 28)),
            appointment("next-cancelled", date = LocalDate.of(2026, 12, 17), status = "CANCELLED"),
        )

        val both = buildClientVisitSummary("cli-1", entries, now, zone)
        assertEquals("Veio 28 nov · volta 20 dez", both.text)
        assertTrue(both.hasUpcoming)
        assertFalse(both.isTodayUpcoming)

        val onlyPast = buildClientVisitSummary("cli-1", entries.take(2), now, zone)
        assertEquals("Veio 28 nov", onlyPast.text)
        assertFalse(onlyPast.hasUpcoming)

        val onlyFuture = buildClientVisitSummary("cli-1", entries.subList(3, 5), now, zone)
        assertEquals("Volta 20 dez", onlyFuture.text)
        assertTrue(onlyFuture.hasUpcoming)
    }

    @Test
    fun `buildClientVisitSummary treats exact now as upcoming and one ms earlier as past`() {
        val nowDate = LocalDate.of(2026, 12, 16)
        val nowTime = LocalTime.of(9, 30)
        val now = epochMs(nowDate, nowTime)

        val atNow = AppointmentEntity("a1", "cli-1", "pro-1", "svc-1", now, now + 1_800_000L, "CONFIRMED")
        val exact = buildClientVisitSummary("cli-1", listOf(atNow), now, zone)
        assertEquals("Volta 16 dez", exact.text)
        assertTrue(exact.hasUpcoming)
        assertTrue(exact.isTodayUpcoming)

        val justBefore = AppointmentEntity("a2", "cli-1", "pro-1", "svc-1", now - 1L, now + 1_800_000L, "CONFIRMED")
        val past = buildClientVisitSummary("cli-1", listOf(justBefore), now, zone)
        assertEquals("Veio 16 dez", past.text)
        assertFalse(past.hasUpcoming)
        assertFalse(past.isTodayUpcoming)
    }

    @Test
    fun `buildClientVisitSummary respects business timezone across midnight`() {
        // 2026-11-29T02:30:00Z = 28/11 23:30 em America/Sao_Paulo, mas 29/11 02:30 em UTC.
        val latePast = AppointmentEntity(
            id = "late",
            clientId = "cli-1",
            professionalId = "pro-1",
            serviceId = "svc-1",
            startsAtEpochMs = Instant.parse("2026-11-29T02:30:00Z").toEpochMilli(),
            endsAtEpochMs = Instant.parse("2026-11-29T03:00:00Z").toEpochMilli(),
            status = "CONFIRMED",
        )
        val now = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()

        assertEquals("Veio 28 nov", buildClientVisitSummary("cli-1", listOf(latePast), now, zone).text)
        assertEquals("Veio 29 nov", buildClientVisitSummary("cli-1", listOf(latePast), now, ZoneId.of("UTC")).text)
    }

    @Test
    fun `buildClientVisitSummaries batches multiple clients and formats all twelve months without dots`() {
        val now = epochMs(LocalDate.of(2026, 12, 16), LocalTime.of(9, 10))
        val entries = listOf(
            appointment("a1", clientId = "c1", date = LocalDate.of(2026, 11, 28)),
            appointment("a2", clientId = "c2", date = LocalDate.of(2026, 12, 20)),
            appointment("a3", clientId = "c3", date = LocalDate.of(2026, 12, 3), status = "CANCELLED"),
        )

        val map = buildClientVisitSummaries(entries, now, zone)
        assertEquals("Veio 28 nov", map["c1"]?.text)
        assertEquals("Volta 20 dez", map["c2"]?.text)
        assertFalse(map.containsKey("c3"))

        val allMonths = (1..12).map { month -> formatShortDayMonth(LocalDate.of(2026, month, 5)) }
        assertEquals(
            listOf(
                "5 jan", "5 fev", "5 mar", "5 abr", "5 mai", "5 jun",
                "5 jul", "5 ago", "5 set", "5 out", "5 nov", "5 dez",
            ),
            allMonths,
        )
    }

    @Test
    fun `buildClientStatus formats earliest upcoming appointment today`() {
        val today = LocalDate.of(2025, 12, 16) // terça-feira
        val now = epochMs(today, LocalTime.of(9, 10))
        val entries = listOf(
            appointment("past-today", date = today, time = LocalTime.of(8, 30)),
            appointment("later-today", date = today, time = LocalTime.of(15, 0)),
            appointment("next-today", date = today, time = LocalTime.of(12, 0)),
            appointment("tomorrow", date = today.plusDays(1), time = LocalTime.of(9, 30)),
        )

        val status = buildClientStatus("cli-1", entries, now, zone)
        assertEquals("Hoje, 12:00", status.text)
        assertTrue(status.isToday)

        val exactNow = buildClientStatus(
            "cli-1",
            listOf(appointment("exact", date = today, time = LocalTime.of(9, 10))),
            now,
            zone,
        )
        assertEquals("Hoje, 09:10", exactNow.text)
        assertTrue(exactNow.isToday)
    }

    @Test
    fun `buildClientStatus falls back to latest appointment today when all of today already passed`() {
        val today = LocalDate.of(2025, 12, 16)
        val now = epochMs(today, LocalTime.of(16, 0))
        val entries = listOf(
            appointment("first-past", date = today, time = LocalTime.of(8, 30)),
            appointment("last-past", date = today, time = LocalTime.of(11, 15)),
            appointment("tomorrow", date = today.plusDays(1), time = LocalTime.of(9, 30)),
        )

        val status = buildClientStatus("cli-1", entries, now, zone)
        assertEquals("Hoje, 11:15", status.text)
        assertTrue(status.isToday)
    }

    @Test
    fun `buildClientStatus formats tomorrow with time`() {
        val today = LocalDate.of(2025, 12, 16)
        val now = epochMs(today, LocalTime.of(9, 10))
        val entries = listOf(
            appointment("later-tomorrow", date = today.plusDays(1), time = LocalTime.of(14, 0)),
            appointment("first-tomorrow", date = today.plusDays(1), time = LocalTime.of(9, 30)),
        )

        val status = buildClientStatus("cli-1", entries, now, zone)
        assertEquals("Amanhã, 09:30", status.text)
        assertFalse(status.isToday)
    }

    @Test
    fun `buildClientStatus formats weekday and short date for next 2 to 6 days`() {
        val today = LocalDate.of(2025, 12, 16) // terça-feira
        val now = epochMs(today, LocalTime.of(9, 10))

        val in2Days = buildClientStatus("cli-1", listOf(appointment("d2", date = today.plusDays(2))), now, zone)
        assertEquals("Qui, 18 dez", in2Days.text)
        assertFalse(in2Days.isToday)

        val in3Days = buildClientStatus("cli-1", listOf(appointment("d3", date = today.plusDays(3))), now, zone)
        assertEquals("Sex, 19 dez", in3Days.text)
        assertFalse(in3Days.isToday)

        val in4Days = buildClientStatus("cli-1", listOf(appointment("d4", date = today.plusDays(4))), now, zone)
        assertEquals("Sáb, 20 dez", in4Days.text)
        assertFalse(in4Days.isToday)

        val in5Days = buildClientStatus("cli-1", listOf(appointment("d5", date = today.plusDays(5))), now, zone)
        assertEquals("Dom, 21 dez", in5Days.text)
        assertFalse(in5Days.isToday)

        val in6Days = buildClientStatus("cli-1", listOf(appointment("d6", date = today.plusDays(6))), now, zone)
        assertEquals("Seg, 22 dez", in6Days.text)
        assertFalse(in6Days.isToday)
    }

    @Test
    fun `buildClientStatus formats Volta for dates beyond 6 days`() {
        val today = LocalDate.of(2025, 12, 16)
        val now = epochMs(today, LocalTime.of(9, 10))

        val in7Days = buildClientStatus("cli-1", listOf(appointment("d7", date = today.plusDays(7))), now, zone)
        assertEquals("Volta 23 dez", in7Days.text)
        assertFalse(in7Days.isToday)

        val in10Days = buildClientStatus("cli-1", listOf(appointment("d10", date = today.plusDays(10))), now, zone)
        assertEquals("Volta 26 dez", in10Days.text)
        assertFalse(in10Days.isToday)
    }

    @Test
    fun `buildClientStatus returns empty when client has no today or future confirmed appointment`() {
        val today = LocalDate.of(2025, 12, 16)
        val now = epochMs(today, LocalTime.of(9, 10))

        val none = buildClientStatus("cli-1", emptyList(), now, zone)
        assertEquals("", none.text)
        assertFalse(none.isToday)

        val onlyPastDays = buildClientStatus(
            "cli-1",
            listOf(
                appointment("old-1", date = today.minusDays(1), time = LocalTime.of(18, 0)),
                appointment("old-2", date = today.minusDays(18), time = LocalTime.of(10, 0)),
            ),
            now,
            zone,
        )
        assertEquals("", onlyPastDays.text)
        assertFalse(onlyPastDays.isToday)
    }

    @Test
    fun `buildClientStatus ignores cancelled appointments and other clients`() {
        val today = LocalDate.of(2025, 12, 16)
        val now = epochMs(today, LocalTime.of(9, 10))
        val onlyCancelled = listOf(
            appointment("c-today", date = today, time = LocalTime.of(12, 0), status = "CANCELLED"),
            appointment("c-tomorrow", date = today.plusDays(1), time = LocalTime.of(9, 30), status = "CANCELLED"),
            appointment("other-client", clientId = "cli-2", date = today, time = LocalTime.of(10, 0)),
        )

        val empty = buildClientStatus("cli-1", onlyCancelled, now, zone)
        assertEquals("", empty.text)
        assertFalse(empty.isToday)

        val cancelledTodayConfirmedTomorrow = listOf(
            appointment("c-today", date = today, time = LocalTime.of(12, 0), status = "CANCELLED"),
            appointment("ok-tomorrow", date = today.plusDays(1), time = LocalTime.of(9, 30)),
        )
        val next = buildClientStatus("cli-1", cancelledTodayConfirmedTomorrow, now, zone)
        assertEquals("Amanhã, 09:30", next.text)
        assertFalse(next.isToday)
    }

    @Test
    fun `buildClientStatus and buildClientStatuses respect timezone across midnight`() {
        // 2025-12-17T01:30:00Z = 16/12 22:30 em America/Sao_Paulo (Hoje), mas 17/12 01:30 em UTC (Amanhã).
        val startMs = Instant.parse("2025-12-17T01:30:00Z").toEpochMilli()
        val entry = AppointmentEntity(
            id = "tz-1",
            clientId = "cli-1",
            professionalId = "pro-1",
            serviceId = "svc-1",
            startsAtEpochMs = startMs,
            endsAtEpochMs = startMs + 1_800_000L,
            status = "CONFIRMED",
        )
        val now = Instant.parse("2025-12-16T15:00:00Z").toEpochMilli()

        val inSaoPaulo = buildClientStatus("cli-1", listOf(entry), now, zone)
        assertEquals("Hoje, 22:30", inSaoPaulo.text)
        assertTrue(inSaoPaulo.isToday)

        val inUtc = buildClientStatus("cli-1", listOf(entry), now, ZoneId.of("UTC"))
        assertEquals("Amanhã, 01:30", inUtc.text)
        assertFalse(inUtc.isToday)

        val batch = buildClientStatuses(
            listOf(
                entry,
                appointment("c2", clientId = "cli-2", date = LocalDate.of(2025, 12, 26), time = LocalTime.of(10, 0)),
                appointment("c3", clientId = "cli-3", date = LocalDate.of(2025, 12, 16), time = LocalTime.of(12, 0), status = "CANCELLED"),
            ),
            now,
            zone,
        )
        assertEquals("Hoje, 22:30", batch["cli-1"]?.text)
        assertEquals("Volta 26 dez", batch["cli-2"]?.text)
        assertFalse(batch.containsKey("cli-3"))
    }

    @Test
    fun `shouldTintClientAvatar highlights only when next appointment status is visible`() {
        val today = LocalDate.of(2025, 12, 16)
        val now = epochMs(today, LocalTime.of(9, 10))

        val todayConfirmed = buildClientStatus("cli-1", listOf(appointment("a1", date = today, time = LocalTime.of(11, 0))), now, zone)
        assertTrue(shouldTintClientAvatar(todayConfirmed))

        val tomorrowConfirmed = buildClientStatus("cli-1", listOf(appointment("a2", date = today.plusDays(1), time = LocalTime.of(9, 30))), now, zone)
        assertTrue(shouldTintClientAvatar(tomorrowConfirmed))

        val cancelledToday = buildClientStatus(
            "cli-1",
            listOf(appointment("a3", date = today, time = LocalTime.of(11, 0), status = "CANCELLED")),
            now,
            zone,
        )
        assertEquals("", cancelledToday.text)
        assertFalse(shouldTintClientAvatar(cancelledToday))

        val pastOnly = buildClientStatus("cli-1", listOf(appointment("a4", date = today.minusDays(2), time = LocalTime.of(10, 0))), now, zone)
        assertEquals("", pastOnly.text)
        assertFalse(shouldTintClientAvatar(pastOnly))

        assertFalse(shouldTintClientAvatar(EMPTY_CLIENT_STATUS))
    }

    @Test
    fun `findDuplicateClientByPhone ignores mask and DDI 55 skips empty phones and respects edit state`() {
        val maria = ClientEntity("c1", "Maria", "(34) 99123-4567")
        val joao = ClientEntity("c2", "João", "+5534998112020")
        val fixo = ClientEntity("c3", "Barbearia Fixo", "(34) 3212-4567")
        val ddd55 = ClientEntity("c4", "Sulista", "(55) 99123-4567")
        val semTel = ClientEntity("c5", "Sem Telefone", "")
        val clients = listOf(maria, joao, fixo, ddd55, semTel)

        // Salvo sem DDI bate com consulta/entrada com DDI 55 (13 dígitos) e com máscara
        assertEquals(maria, findDuplicateClientByPhone("+55 34 99123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("+5534991234567", clients))
        assertEquals(maria, findDuplicateClientByPhone("5534991234567", clients))
        assertEquals(maria, findDuplicateClientByPhone("34991234567", clients))

        // Salvo com DDI 55 bate com entrada sem DDI
        assertEquals(joao, findDuplicateClientByPhone("(34) 99811-2020", clients))
        assertEquals(joao, findDuplicateClientByPhone("34998112020", clients))

        // Fixo (10 dígitos / 12 com DDI 55)
        assertEquals(fixo, findDuplicateClientByPhone("+55 34 3212-4567", clients))
        assertEquals(fixo, findDuplicateClientByPhone("553432124567", clients))

        // DDD 55 (11 dígitos) só tira o DDI quando tiver 12/13 dígitos
        assertEquals(ddd55, findDuplicateClientByPhone("+55 (55) 99123-4567", clients))
        assertNull(findDuplicateClientByPhone("(55) 99999-0000", clients))

        // Telefone vazio não compara com ninguém
        assertNull(findDuplicateClientByPhone("", clients))
        assertNull(findDuplicateClientByPhone("   ", clients))

        // Edição: nunca compara consigo mesmo; se não mudou o telefone, não avisa nem se pai e filho dividirem número
        val filho = ClientEntity("c6", "Filho da Maria", "34991234567")
        val withShared = clients + filho
        assertNull(findDuplicateClientByPhone("(34) 99123-4567", clients, excludeClientId = maria.id))
        assertNull(
            findDuplicateClientByPhone(
                phone = "(34) 99123-4567",
                clients = withShared,
                excludeClientId = filho.id,
                originalPhone = filho.phone,
            ),
        )
        assertEquals(
            joao,
            findDuplicateClientByPhone(
                phone = "(34) 99811-2020",
                clients = withShared,
                excludeClientId = filho.id,
                originalPhone = filho.phone,
            ),
        )

        assertEquals("Já existe um cliente com esse telefone: Maria.", formatDuplicatePhoneWarning(" Maria "))
    }

    @Test
    fun `filterClients matches phones with or without Brazilian DDI 55 in both directions`() {
        val semDdi = ClientEntity("c1", "João Pedro", "(34) 99123-4567")
        val comDdi = ClientEntity("c2", "André Souza", "+5534998112020")
        val fixoSemDdi = ClientEntity("c3", "Carlos Fixo", "(34) 3212-4567")
        val ddd55 = ClientEntity("c4", "Lucas RS", "(55) 99123-4567")
        val clients = listOf(semDdi, comDdi, fixoSemDdi, ddd55)

        // Salvo sem DDI achado por busca com +55
        assertEquals(listOf("c1"), filterClients(clients, "+55 34 99123-4567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "+5534991234567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "5534991234567").map { it.id })
        assertEquals(listOf("c3"), filterClients(clients, "+55 34 3212-4567").map { it.id })
        assertEquals(listOf("c4"), filterClients(clients, "+55 55 99123-4567").map { it.id })

        // Inverso: salvo com +55 achado por busca sem DDI
        assertEquals(listOf("c2"), filterClients(clients, "(34) 99811-2020").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "34998112020").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "+55 34 99811-2020").map { it.id })
    }

    @Test
    fun `findDuplicateClientByPhone matches trunk zero, missing ninth digit, and no-DDD phones while rejecting different numbers`() {
        val maria = ClientEntity("c1", "Maria", "(34) 99123-4567")
        val brunoSem9 = ClientEntity("c2", "Bruno", "(34) 8812-3456")
        val carlosTronco = ClientEntity("c3", "Carlos", "034 97654-3210")
        val fixo = ClientEntity("c4", "Barbearia Fixo", "(34) 3212-4567")
        val semDdd = ClientEntity("c5", "Pedro Local", "96111-2222")
        val fixoSemDdd = ClientEntity("c6", "Fixo Local", "3344-5566")
        val ddd55 = ClientEntity("c7", "Lucas RS", "(55) 99123-4567")
        val estrangeiro = ClientEntity("c8", "John", "+1 202 555 0143")
        val gratis = ClientEntity("c9", "SAC", "0800 123 4567")
        val clients = listOf(maria, brunoSem9, carlosTronco, fixo, semDdd, fixoSemDdd, ddd55, estrangeiro, gratis)

        // Zero de tronco antes do DDD (com ou sem DDI 55, celular ou fixo)
        assertEquals(maria, findDuplicateClientByPhone("034 99123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("(034) 99123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("+55 034 99123-4567", clients))
        assertEquals(fixo, findDuplicateClientByPhone("034 3212-4567", clients))
        assertEquals(fixo, findDuplicateClientByPhone("+55 034 3212-4567", clients))
        assertEquals(carlosTronco, findDuplicateClientByPhone("(34) 97654-3210", clients))
        assertEquals(ddd55, findDuplicateClientByPhone("055 99123-4567", clients))

        // Celular sem o 9º dígito (iniciando em 6..9) em ambas as direções
        assertEquals(maria, findDuplicateClientByPhone("34 9123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("034 9123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("+55 34 9123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("+55 034 9123-4567", clients))
        assertEquals(brunoSem9, findDuplicateClientByPhone("(34) 98812-3456", clients))
        assertEquals(brunoSem9, findDuplicateClientByPhone("+55 34 98812-3456", clients))
        assertEquals(carlosTronco, findDuplicateClientByPhone("34 7654-3210", clients))
        assertEquals(semDdd, findDuplicateClientByPhone("(34) 6111-2222", clients))

        // Número sem DDD (8–9 dígitos) compara com o final do outro em ambas as direções
        assertEquals(maria, findDuplicateClientByPhone("99123-4567", clients))
        assertEquals(maria, findDuplicateClientByPhone("9123-4567", clients))
        assertEquals(brunoSem9, findDuplicateClientByPhone("98812-3456", clients))
        assertEquals(brunoSem9, findDuplicateClientByPhone("8812-3456", clients))
        assertEquals(fixo, findDuplicateClientByPhone("3212-4567", clients))
        assertEquals(semDdd, findDuplicateClientByPhone("(34) 96111-2222", clients))
        assertEquals(semDdd, findDuplicateClientByPhone("+55 34 6111-2222", clients))
        assertEquals(fixoSemDdd, findDuplicateClientByPhone("(34) 3344-5566", clients))

        // Edição reformatando o próprio telefone equivalente não gera falso aviso mesmo com número compartilhado
        val filho = ClientEntity("c10", "Filho", "034 9123-4567")
        assertNull(
            findDuplicateClientByPhone(
                phone = "(34) 99123-4567",
                clients = clients + filho,
                excludeClientId = filho.id,
                originalPhone = filho.phone,
            ),
        )

        // Estrangeiro igual continua detectado
        assertEquals(estrangeiro, findDuplicateClientByPhone("+1 (202) 555-0143", clients))

        // Números realmente diferentes NÃO batem
        assertNull(findDuplicateClientByPhone("(11) 99123-4567", clients))
        assertNull(findDuplicateClientByPhone("(34) 99123-4568", clients))
        assertNull(findDuplicateClientByPhone("(34) 98123-4567", clients))
        assertNull(findDuplicateClientByPhone("(34) 93212-4567", clients))
        assertNull(findDuplicateClientByPhone("(34) 93344-5566", clients))
        assertNull(findDuplicateClientByPhone("(34) 5812-3456", clients))
        assertNull(findDuplicateClientByPhone("+1 202 555 0144", clients))
        assertNull(findDuplicateClientByPhone("(12) 02555-0143", clients))
        assertNull(findDuplicateClientByPhone("2555-0143", clients))
        assertNull(findDuplicateClientByPhone("0800 123 4568", clients))
        assertNull(findDuplicateClientByPhone("001234567", clients))

        // normalizedPhoneDigits mantém o comportamento existente sem alterar persistência ou outros usos
        assertEquals("034991234567", normalizedPhoneDigits("034 99123-4567"))
        assertEquals("3491234567", normalizedPhoneDigits("34 9123-4567"))
        assertEquals("34991234567", normalizedPhoneDigits("+55 34 99123-4567"))
    }

    @Test
    fun `filterClients and phoneMatchesDigitQuery handle partial +55, trunk zero, ninth digit and no-DDD without false matches`() {
        val maria = ClientEntity("c1", "Maria", "(34) 99123-4567")
        val brunoSem9 = ClientEntity("c2", "Bruno", "(34) 8812-3456")
        val carlosTronco = ClientEntity("c3", "Carlos", "034 97654-3210")
        val fixo = ClientEntity("c4", "Barbearia Fixo", "(34) 3212-4567")
        val ddd55 = ClientEntity("c5", "Lucas RS", "(55) 99123-4567")
        val outroDddCom34NoMeio = ClientEntity("c6", "Rafael SP", "(11) 95534-9910")
        val semDdd = ClientEntity("c7", "Pedro Local", "96111-2222")
        val estrangeiro = ClientEntity("c8", "John", "+1 202 555 0143")
        val clients = listOf(maria, brunoSem9, carlosTronco, fixo, ddd55, outroDddCom34NoMeio, semDdd, estrangeiro)

        // Busca parcial começando com "+55"
        assertEquals(listOf("c1"), filterClients(clients, "+55 34 991").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "+55 34 9123").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "+55 034 991").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "+55 34 988").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "+55 34 8812").map { it.id })
        assertEquals(listOf("c5"), filterClients(clients, "+55 55 991").map { it.id })
        assertEquals(listOf("c1", "c2", "c3", "c4"), filterClients(clients, "+55 34").map { it.id })

        // Zero de tronco
        assertEquals(listOf("c1"), filterClients(clients, "034 99123-4567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "034 991").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "034 9123-4567").map { it.id })
        assertEquals(listOf("c4"), filterClients(clients, "034 3212-4567").map { it.id })
        assertEquals(listOf("c1", "c2", "c3", "c4"), filterClients(clients, "034").map { it.id })
        assertEquals(listOf("c3"), filterClients(clients, "(34) 97654-3210").map { it.id })

        // Celular com e sem o 9º dígito
        assertEquals(listOf("c1"), filterClients(clients, "34 9123-4567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "34 9123").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "34 8812-3456").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "34 98812-3456").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "98812").map { it.id })
        assertEquals(listOf("c3"), filterClients(clients, "34 7654-3210").map { it.id })

        // Número sem DDD em ambas as direções
        assertEquals(listOf("c7"), filterClients(clients, "(34) 96111-2222").map { it.id })
        assertEquals(listOf("c7"), filterClients(clients, "+55 34 6111-2222").map { it.id })
        assertEquals(listOf("c7"), filterClients(clients, "6111-2222").map { it.id })
        assertEquals(listOf("c1", "c5"), filterClients(clients, "9123-4567").map { it.id })

        // Busca por DDD 55 sem "+" não é confundida com DDI
        assertEquals(listOf("c5"), filterClients(clients, "55 991").map { it.id })

        // Números realmente diferentes NÃO batem
        assertTrue(filterClients(clients, "+55 11 99123").isEmpty())
        assertTrue(filterClients(clients, "(34) 93212-4567").isEmpty())
        assertTrue(filterClients(clients, "(34) 99123-4568").isEmpty())
        assertFalse(phoneMatchesDigitQuery("(34) 3212-4567", "(34) 93212-4567"))
        assertFalse(phoneMatchesDigitQuery("(34) 93212-4567", "(34) 3212-4567"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "(11) 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("+1 202 555 0143", "+55 12 02"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "+1 34 991"))
        assertTrue(phoneMatchesDigitQuery("+1 202 555 0143", "+1 202"))
    }

    @Test
    fun `sortClientsForDisplay orders Brazilian Portuguese names ignoring case and grouping accents`() {
        val sqliteBinaryOrder = listOf(
            ClientEntity("1", "Carlos", ""),
            ClientEntity("2", "Zélia", ""),
            ClientEntity("3", "ana", ""),
            ClientEntity("4", "Átila", ""),
            ClientEntity("5", "Érico", ""),
        )

        val sorted = sortClientsForDisplay(sqliteBinaryOrder)
        assertEquals(
            listOf("ana", "Átila", "Carlos", "Érico", "Zélia"),
            sorted.map { it.name },
        )

        // Lista vazia e unitária continuam estáveis; espaços e desempates são determinísticos
        assertTrue(sortClientsForDisplay(emptyList()).isEmpty())
        assertEquals(listOf("Zélia"), sortClientsForDisplay(listOf(ClientEntity("1", "Zélia", ""))).map { it.name })
        val tieBreak = sortClientsForDisplay(
            listOf(
                ClientEntity("b", "Átila", ""),
                ClientEntity("a", "Atila", ""),
                ClientEntity("c", "  ana", ""),
            ),
        )
        assertEquals(listOf("c", "a", "b"), tieBreak.map { it.id })
    }

    @Test
    fun `explicit +55 requires area code and is never read as DDD 55 while preserving non-plus and foreign phones`() {
        val maria = ClientEntity("c1", "Maria", "(34) 99123-4567")
        val ddd55 = ClientEntity("c2", "Sulista", "(55) 99123-4567")
        val fixoDdd55 = ClientEntity("c3", "Fixo RS", "(55) 3212-4567")
        val legadoSemDdd = ClientEntity("c4", "Legado", "+55 99123-4567")

        // +55 sem DDD não vira DDD 55 em formatação, validação nem chave de comparação
        assertNotEquals("(55) 99123-4567", formatPhone("+55 99123-4567"))
        assertEquals("+55 99123-4567", formatPhone("+55 99123-4567"))
        assertNotEquals("(55) 3212-4567", formatPhone("+55 3212-4567"))
        assertEquals("+55 3212-4567", formatPhone("+55 3212-4567"))
        assertEquals("+55991234567", formatPhone("+55991234567"))

        assertFalse(isValidClientPhone("+55 99123-4567"))
        assertFalse(isValidClientPhone("+55991234567"))
        assertFalse(isValidClientPhone("+55 3212-4567"))
        assertFalse(isValidClientPhone("+55 123456"))
        assertFalse(isValidClientPhone("+55 034 123-4567"))
        assertFalse(isValidClientPhone("+55 00 99123-4567"))
        assertFalse(isValidClientPhone("+55 34 99123-45678"))
        assertFalse(isValidClientPhone("+55 004 99123-4567"))
        assertFalse(isValidClientPhone("+55 034 99123-45678"))

        // +55 com DDD (12–13 dígitos ou 13–14 com 0 de tronco) continua válido, formatado e comparável
        assertTrue(isValidClientPhone("+55 34 99123-4567"))
        assertTrue(isValidClientPhone("+55 34 3212-4567"))
        assertTrue(isValidClientPhone("+55 034 99123-4567"))
        assertTrue(isValidClientPhone("+55 034 3212-4567"))
        assertTrue(isValidClientPhone("+55 (55) 99123-4567"))
        assertEquals("(34) 99123-4567", formatPhone("+55 34 99123-4567"))
        assertEquals("(34) 99123-4567", formatPhone("+55 034 99123-4567"))
        assertEquals("(34) 3212-4567", formatPhone("+55 034 3212-4567"))
        assertEquals("(55) 99123-4567", formatPhone("+55 (55) 99123-4567"))

        assertNotEquals("55991234567", phoneComparisonKey("+55 99123-4567"))
        assertEquals("", phoneComparisonKey("+55 99123-4567"))
        assertEquals("", phoneComparisonKey("+55 3212-4567"))
        assertEquals(maria, findDuplicateClientByPhone("+55 34 99123-4567", listOf(maria)))
        assertEquals(maria, findDuplicateClientByPhone("+55 034 99123-4567", listOf(maria, ddd55)))
        assertNull(findDuplicateClientByPhone("+55 99123-4567", listOf(ddd55)))
        assertNull(findDuplicateClientByPhone("+55 99123-4567", listOf(maria, ddd55)))
        assertNull(findDuplicateClientByPhone("+55 3212-4567", listOf(fixoDdd55)))
        assertNull(findDuplicateClientByPhone("(55) 99123-4567", listOf(legadoSemDdd)))
        assertEquals(ddd55, findDuplicateClientByPhone("+55 55 99123-4567", listOf(maria, ddd55)))

        // Busca por dígitos não lê "+55" de registro legado como DDD 55, mas ainda encontra pelos dígitos locais
        assertTrue(phoneMatchesDigitQuery("+55 99123-4567", "991234567"))
        assertTrue(phoneMatchesDigitQuery("+55 99123-4567", "+55 991"))
        assertFalse(phoneMatchesDigitQuery("+55 99123-4567", "55 991"))
        assertFalse(phoneMatchesDigitQuery("+55 99123-4567", "+55 55 991"))

        // Regressão: telefones sem "+" e estrangeiros permanecem inalterados
        assertTrue(isValidClientPhone("(34) 99123-4567"))
        assertTrue(isValidClientPhone("34991234567"))
        assertTrue(isValidClientPhone("5534991234567"))
        assertTrue(isValidClientPhone("(55) 99123-4567"))
        assertTrue(isValidClientPhone("55991234567"))
        assertTrue(isValidClientPhone("+1 202 555 0143"))
        assertEquals("(34) 99123-4567", formatPhone("(34) 99123-4567"))
        assertEquals("(34) 99123-4567", formatPhone("34991234567"))
        assertEquals("(34) 99123-4567", formatPhone("5534991234567"))
        assertEquals("(55) 99123-4567", formatPhone("(55) 99123-4567"))
        assertEquals("(55) 99123-4567", formatPhone("55991234567"))
        assertEquals("+1 202 555 0143", formatPhone("+1 202 555 0143"))
        assertEquals(maria, findDuplicateClientByPhone("5534991234567", listOf(maria, ddd55)))
        assertEquals(ddd55, findDuplicateClientByPhone("55991234567", listOf(maria, ddd55)))
    }

    @Test fun `phone error text tells the owner to add the area code after +55`() {
        assertEquals("Com +55, coloque o DDD: por exemplo +55 34 99999-9999.", clientPhoneErrorText("+55 99123-4567"))
        assertEquals("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.", clientPhoneErrorText("12a"))
        assertEquals("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.", clientPhoneErrorText("123"))
    }

    @Test
    fun `phoneComparisonKey normalizes carrier code and 0055 for complete Brazilian numbers only`() {
        // Celular com 9 dígitos: normal, operadora (0 + 2 dígitos) e 0055 viram a mesma chave
        assertEquals("34991234567", phoneComparisonKey("(34) 99123-4567"))
        assertEquals("34991234567", phoneComparisonKey("015 34 99123-4567"))
        assertEquals("34991234567", phoneComparisonKey("0055 34 99123-4567"))
        assertEquals("34991234567", phoneComparisonKey("0055 034 99123-4567"))

        // Celular de 8 dígitos (sem o 9º) com operadora e 0055
        assertEquals("34991234567", phoneComparisonKey("015 34 9123-4567"))
        assertEquals("34991234567", phoneComparisonKey("0055 34 9123-4567"))
        assertEquals("34988123456", phoneComparisonKey("021 34 8812-3456"))
        assertEquals("34988123456", phoneComparisonKey("0055 34 8812-3456"))

        // Fixo (8 dígitos) com operadora e 0055
        assertEquals("3432124567", phoneComparisonKey("(34) 3212-4567"))
        assertEquals("3432124567", phoneComparisonKey("015 34 3212-4567"))
        assertEquals("3432124567", phoneComparisonKey("0055 34 3212-4567"))
        assertEquals("3432124567", phoneComparisonKey("0055 034 3212-4567"))

        // DDD 55 com operadora e 0055
        assertEquals("55991234567", phoneComparisonKey("041 55 99123-4567"))
        assertEquals("55991234567", phoneComparisonKey("0055 55 99123-4567"))

        // Duplicidade em ambas as direções (salvo com operadora/0055 ou sem)
        val salvoComOperadora = ClientEntity("c1", "Maria", "015 34 99123-4567")
        val salvoCom0055Fixo = ClientEntity("c2", "Barbearia Fixo", "0055 34 3212-4567")
        val salvoNormalSem9 = ClientEntity("c3", "Bruno", "(34) 8812-3456")
        val clients = listOf(salvoComOperadora, salvoCom0055Fixo, salvoNormalSem9)

        assertEquals(salvoComOperadora, findDuplicateClientByPhone("(34) 99123-4567", clients))
        assertEquals(salvoComOperadora, findDuplicateClientByPhone("0055 34 99123-4567", clients))
        assertEquals(salvoComOperadora, findDuplicateClientByPhone("021 34 9123-4567", clients))
        assertEquals(salvoCom0055Fixo, findDuplicateClientByPhone("(34) 3212-4567", clients))
        assertEquals(salvoCom0055Fixo, findDuplicateClientByPhone("031 34 3212-4567", clients))
        assertEquals(salvoNormalSem9, findDuplicateClientByPhone("015 34 98812-3456", clients))
        assertEquals(salvoNormalSem9, findDuplicateClientByPhone("0055 34 8812-3456", clients))

        // Casos que precisam continuar recusando (0800, curtos, DDD inválido, longos, estrangeiros, +55 015)
        assertEquals("08001234567", phoneComparisonKey("0800 123 4567"))
        assertEquals("0800123456789", phoneComparisonKey("0800 123 456789"))
        assertEquals("01500991234567", phoneComparisonKey("015 00 99123-4567"))
        assertEquals("01530991234567", phoneComparisonKey("015 30 99123-4567"))
        assertEquals("0055991234567", phoneComparisonKey("0055 99123-4567"))
        assertEquals("005500991234567", phoneComparisonKey("0055 00 99123-4567"))
        assertEquals("0055341234", phoneComparisonKey("0055 34 1234"))
        assertEquals("015349912345678", phoneComparisonKey("015 34 99123-45678"))
        assertEquals("0055349912345678", phoneComparisonKey("0055 34 99123-45678"))
        assertEquals("0012125550143", phoneComparisonKey("001 212 555 0143"))
        assertEquals("00351912345678", phoneComparisonKey("00351 912 345 678"))
        assertEquals("12025550143", phoneComparisonKey("+1 202 555 0143"))
        assertEquals("", phoneComparisonKey("+55 015 34 99123-4567"))

        assertFalse(phonesMatchForComparison("(34) 99123-4567", "015 11 99123-4567"))
        assertFalse(phonesMatchForComparison("(34) 99123-4567", "0055 11 99123-4567"))
        assertFalse(phonesMatchForComparison("(34) 99123-4567", "015 99123-4567"))
        assertFalse(phonesMatchForComparison("(34) 99123-4567", "0055 99123-4567"))
        assertFalse(phonesMatchForComparison("(55) 99123-4567", "0055 99123-4567"))
        assertFalse(phonesMatchForComparison("(34) 99123-4567", "+0055 34 99123-4567"))
        assertFalse(phonesMatchForComparison("(51) 91234-5678", "00351 912 345 678"))
        assertFalse(phonesMatchForComparison("(21) 2555-0143", "001 212 555 0143"))
        assertFalse(phonesMatchForComparison("(34) 3212-4567", "015 34 93212-4567"))

        // normalizedPhoneDigits não altera o que existe fora da chave de comparação
        assertEquals("01534991234567", normalizedPhoneDigits("015 34 99123-4567"))
        assertEquals("005534991234567", normalizedPhoneDigits("0055 34 99123-4567"))
    }

    @Test
    fun `phoneMatchesDigitQuery handles carrier code and 0055 in both directions without false matches`() {
        val comOperadora = ClientEntity("c1", "Maria", "015 34 99123-4567")
        val com0055Sem9 = ClientEntity("c2", "Carlos", "0055 34 8812-3456")
        val fixoNormal = ClientEntity("c3", "Barbearia Fixo", "(34) 3212-4567")
        val ddd15 = ClientEntity("c4", "Sorocaba", "(15) 3222-1234")
        val clients = listOf(comOperadora, com0055Sem9, fixoNormal, ddd15)

        // Salvo com operadora ou 0055 achado por busca normal, +55, sem 9º ou prefixo original
        assertEquals(listOf("c1"), filterClients(clients, "(34) 99123-4567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "+55 34 991").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "34 9123-4567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "0055 34 99123-4567").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "015 34").map { it.id })

        assertEquals(listOf("c2"), filterClients(clients, "(34) 98812-3456").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "+55 34 988").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "015 34 8812-3456").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "+55").map { it.id })

        // Salvo normal achado por busca completa com operadora ou 0055
        assertEquals(listOf("c3"), filterClients(clients, "015 34 3212-4567").map { it.id })
        assertEquals(listOf("c3"), filterClients(clients, "0055 34 3212-4567").map { it.id })
        assertTrue(phoneMatchesDigitQuery("(34) 99123-4567", "015 34 9123-4567"))
        assertTrue(phoneMatchesDigitQuery("(34) 99123-4567", "0055 34 9123-4567"))

        // Busca parcial com zero de tronco + DDD 15 continua encontrando o cliente de DDD 15
        assertEquals(listOf("c4"), filterClients(clients, "015 3222").map { it.id })

        // Casos que precisam continuar recusando na busca
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "015 11 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "0055 11 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "0055 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(55) 99123-4567", "0055 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(51) 91234-5678", "00351 912 345 678"))
    }

    @Test
    fun `phone comparison ignores pause and extension after comma or semicolon without changing display or storage`() {
        assertEquals("1132456789", phoneComparisonKey("011 3245-6789,12"))
        assertEquals("1132456789", phoneComparisonKey("011 3245-6789;12"))
        assertEquals("3432456789", phoneComparisonKey("(34) 3245-6789,12,34"))
        assertEquals("3432456789", phoneComparisonKey("(34) 3245-6789;12,34"))
        assertEquals("3432456789", phoneComparisonKey("+55 34 3245-6789,12"))
        assertEquals("3432456789", phoneComparisonKey("+55 34 3245-6789"))
        assertEquals("12025550143", phoneComparisonKey("+1 202 555 0143,12"))
        assertEquals("", phoneComparisonKey(",12"))
        assertEquals("", phoneComparisonKey(";12"))

        assertTrue(phonesMatchForComparison("011 3245-6789,12", "(11) 3245-6789"))
        assertTrue(phonesMatchForComparison("011 3245-6789;12", "(11) 3245-6789"))
        assertTrue(phonesMatchForComparison("011 3245-6789,12", "011 3245-6789,99"))
        assertFalse(phonesMatchForComparison("011 3245-6789,12", "(34) 3245-6789"))
        assertTrue(phonesMatchForComparison("+1 202 555 0143,12", "+1 (202) 555-0143"))
        assertFalse(phonesMatchForComparison(",12", "12"))

        val fixoSp = ClientEntity("c1", "Fixo SP", "(11) 3245-6789")
        assertEquals(fixoSp, findDuplicateClientByPhone("011 3245-6789,12", listOf(fixoSp)))
        assertEquals(fixoSp, findDuplicateClientByPhone("011 3245-6789;12", listOf(fixoSp)))

        assertTrue(phoneMatchesDigitQuery("011 3245-6789,12", "(11) 3245-6789"))
        assertTrue(phoneMatchesDigitQuery("(11) 3245-6789", "011 3245-6789,12"))
        assertFalse(phoneMatchesDigitQuery("011 3245-6789,12", "678912"))

        // O que é gravado, validado e mostrado continua igual.
        assertEquals("011 3245-6789,12", formatPhone("011 3245-6789,12"))
        assertEquals("(34) 3245-6789", formatPhone("+55 34 3245-6789"))
        assertEquals("0113245678912", normalizedPhoneDigits("011 3245-6789,12"))
        assertTrue(isValidClientPhone("011 3245-6789,12"))
    }

    /** A conta de antes, com a data de cada horário no fuso: a de agora usa os limites do dia e tem de dar o mesmo. */
    private fun statusConvertingEveryDate(rows: List<AppointmentEntity>, now: Long, z: ZoneId): ClientStatusLabel {
        val today = Instant.ofEpochMilli(now).atZone(z).toLocalDate()
        fun dateOf(row: AppointmentEntity) = Instant.ofEpochMilli(row.startsAtEpochMs).atZone(z).toLocalDate()
        val ofToday = rows.filter { dateOf(it) == today }
        val chosen = ofToday.filter { it.startsAtEpochMs >= now }.minByOrNull { it.startsAtEpochMs }
            ?: ofToday.maxByOrNull { it.startsAtEpochMs }
            ?: rows.filter { dateOf(it).isAfter(today) }.minByOrNull { it.startsAtEpochMs }
            ?: return EMPTY_CLIENT_STATUS
        return buildClientStatus(chosen.clientId, listOf(chosen), now, z)
    }

    @Test
    fun `statuses by day limits match converting every date including midnight and clock changes`() {
        val random = java.util.Random(20261222L)
        // São Paulo teve horário de verão virando à meia-noite; Nova York vira de madrugada.
        val moments = listOf(
            zone to LocalDate.of(2026, 12, 22),
            zone to LocalDate.of(2018, 11, 4),
            zone to LocalDate.of(2018, 2, 17),
            ZoneId.of("America/New_York") to LocalDate.of(2026, 3, 8),
            ZoneId.of("America/New_York") to LocalDate.of(2026, 11, 1),
        )
        for ((z, day) in moments) {
            val midnight = day.atStartOfDay(z).toInstant().toEpochMilli()
            val nextMidnight = day.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli()
            val edges = listOf(midnight - 1, midnight, midnight + 1, nextMidnight - 1, nextMidnight, nextMidnight + 1)
            for (now in edges + (midnight + 12 * 3_600_000L)) {
                val rows = (0 until 300).map { i ->
                    val start = if (i < 60) edges[i % edges.size] else midnight + (random.nextInt(12 * 24 * 60) - 6 * 24 * 60) * 60_000L
                    AppointmentEntity("a$i", "c${random.nextInt(60)}", "p", "s", start, start + 60_000L, if (random.nextInt(5) == 0) "CANCELLED" else "CONFIRMED")
                }
                val expected = rows.filter { it.status == "CONFIRMED" }.groupBy { it.clientId }
                    .mapValues { (_, list) -> statusConvertingEveryDate(list, now, z) }
                assertEquals("$z $day $now", expected, buildClientStatuses(rows, now, z))
            }
        }
    }

    @Test
    fun `sorting with precomputed keys keeps the order of comparing names pair by pair`() {
        val random = java.util.Random(7L)
        val names = listOf("Álvaro", "alvaro", "Alvaro ", " ana", "Ana", "ANA", "Ângela", "José", "Jose", "João", "joao", "Zé", "ze", "Çelia", "Celia", "~x", "123", "D'Ávila", "Davila", "Ana Lú", "Ana-Lu")
        val clients = (0 until 400).map { ClientEntity("id${random.nextInt(100_000)}-$it", names[random.nextInt(names.size)] + if (random.nextBoolean()) "" else " ${names[random.nextInt(names.size)]}", "") }
        val collator = java.text.Collator.getInstance(java.util.Locale.forLanguageTag("pt-BR")).apply {
            strength = java.text.Collator.SECONDARY
            decomposition = java.text.Collator.CANONICAL_DECOMPOSITION
        }
        val expected = clients.sortedWith { a, b ->
            collator.compare(a.name.trim(), b.name.trim()).takeIf { it != 0 }
                ?: a.name.trim().compareTo(b.name.trim()).takeIf { it != 0 }
                ?: a.id.compareTo(b.id)
        }
        assertEquals(expected.map { it.id }, sortClientsForDisplay(clients).map { it.id })
    }

    @Test
    fun `formatShortDayMonth visit summaries and statuses include year only when it differs from today in the schedule timezone`() {
        assertEquals("15 dez 2025", formatShortDayMonth(LocalDate.of(2025, 12, 15), 2026))
        assertEquals("5 jan 2027", formatShortDayMonth(LocalDate.of(2027, 1, 5), 2026))
        assertEquals("3 dez", formatShortDayMonth(LocalDate.of(2026, 12, 3), 2026))

        val dec22 = epochMs(LocalDate.of(2026, 12, 22), LocalTime.of(10, 0))
        val past2025 = appointment("a-2025", "cli-ano", LocalDate.of(2025, 12, 15), LocalTime.of(14, 0))
        val future2027 = appointment("a-2027", "cli-ano", LocalDate.of(2027, 1, 5), LocalTime.of(9, 30))

        assertEquals(
            "Veio 15 dez 2025 · volta 5 jan 2027",
            buildClientVisitSummary("cli-ano", listOf(past2025, future2027), dec22, zone).text,
        )
        assertEquals(
            "Veio 15 dez 2025",
            buildClientVisitSummary("cli-ano", listOf(past2025), dec22, zone).text,
        )
        assertEquals(
            "Volta 5 jan 2027",
            buildClientVisitSummary("cli-ano", listOf(future2027), dec22, zone).text,
        )
        assertEquals(
            "Volta 5 jan 2027",
            buildClientStatus("cli-ano", listOf(future2027), dec22, zone).text,
        )

        // Virada de ano dentro da janela de 2..6 dias: dia da semana + data com ano novo.
        val dec29 = epochMs(LocalDate.of(2026, 12, 29), LocalTime.of(10, 0))
        val jan2 = appointment("a-jan2", "cli-ano", LocalDate.of(2027, 1, 2), LocalTime.of(11, 0))
        assertEquals("Sáb, 2 jan 2027", buildClientStatus("cli-ano", listOf(jan2), dec29, zone).text)

        // Mesmo instante: em São Paulo ainda é 31/12/2026 (2027 leva ano); em UTC já é 01/01/2027 (sem ano).
        val newYearEdge = Instant.parse("2027-01-01T01:30:00Z").toEpochMilli()
        val jan10Utc = appointment("a-fuso", "cli-fuso", LocalDate.of(2027, 1, 10), LocalTime.of(15, 0), targetZone = ZoneId.of("UTC"))
        assertEquals("Volta 10 jan 2027", buildClientStatus("cli-fuso", listOf(jan10Utc), newYearEdge, zone).text)
        assertEquals("Volta 10 jan", buildClientStatus("cli-fuso", listOf(jan10Utc), newYearEdge, ZoneId.of("UTC")).text)
    }

    @Test
    fun `normalizeSearchText and filterClients collapse NBSP, figure space, narrow NBSP and repeated whitespace`() {
        assertEquals("joao pedro", normalizeSearchText("\u00A0João\u00A0\u00A0Pedro\u202F"))
        assertEquals("andre souza", normalizeSearchText("  \u2007André\u00A0  \tSouza\u00A0 "))
        assertEquals("", normalizeSearchText("\u00A0\u2007\u202F   "))
        assertEquals("", normalizeSearchText("\u0301"))
        assertEquals("", normalizeSearchText("\u0301 \u0302"))
        assertEquals("joao pedro", normalizeSearchText("João \u0301 Pedro"))

        val clients = listOf(
            ClientEntity("1", "João Pedro", "(34) 99123-4567"),
            ClientEntity("2", "André\u00A0\u00A0Souza", "+55 34 99811-2020"),
        )
        assertEquals(clients, filterClients(clients, "\u00A0\u2007\u202F"))
        assertEquals(clients, filterClients(clients, "\u0301"))
        assertEquals(listOf("1"), filterClients(clients, "joao\u00A0\u00A0pedro").map { it.id })
        assertEquals(listOf("2"), filterClients(clients, "andre souza").map { it.id })
        assertEquals(listOf("2"), filterClients(clients, "\u00A0+55\u00A034\u00A099811").map { it.id })
    }

    @Test
    fun `explicit +55 with parentheses or NBSP requires area code and is never read as DDD 55`() {
        val ddd55 = ClientEntity("c1", "Sulista", "(55) 99123-4567")
        val maria = ClientEntity("c2", "Maria", "(34) 99123-4567")

        assertFalse(isValidClientPhone("+(55) 99123-4567"))
        assertFalse(isValidClientPhone("+ (55) 99123-4567"))
        assertFalse(isValidClientPhone("+\u00A0(55) 99123-4567"))
        assertFalse(isValidClientPhone("+\u00A055 99123-4567"))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+(55) 99123-4567"),
        )
        assertEquals("+(55) 99123-4567", formatPhone("+(55) 99123-4567"))
        assertEquals("", phoneComparisonKey("+(55) 99123-4567"))
        assertNull(findDuplicateClientByPhone("+(55) 99123-4567", listOf(ddd55)))
        assertFalse(phoneMatchesDigitQuery("+(55) 99123-4567", "55 991"))
        assertTrue(phoneMatchesDigitQuery("+(55) 99123-4567", "+55 991"))

        assertTrue(isValidClientPhone("+(55) 34 99123-4567"))
        assertTrue(isValidClientPhone("+(55) (55) 99123-4567"))
        assertEquals("(34) 99123-4567", formatPhone("+(55) 34 99123-4567"))
        assertEquals(maria, findDuplicateClientByPhone("+(55) 34 99123-4567", listOf(maria, ddd55)))
        assertEquals(ddd55, findDuplicateClientByPhone("+(55) 55 99123-4567", listOf(maria, ddd55)))
    }

    @Test
    fun `explicit +5 5 split by whitespace is treated as +55 Brazil DDI across validation formatting and queries`() {
        val ddd55 = ClientEntity("c1", "Sulista", "(55) 99123-4567")
        val maria = ClientEntity("c2", "Maria", "(34) 99999-9999")

        assertFalse(isValidClientPhone("+5 5 99123-4567"))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+5 5 99123-4567"),
        )
        assertEquals("", phoneComparisonKey("+5 5 99123-4567"))
        assertNull(findDuplicateClientByPhone("+5 5 99123-4567", listOf(ddd55)))
        assertEquals("(34) 99999-9999", formatPhone("+5 5 34 99999-9999"))
        assertTrue(phoneMatchesDigitQuery("(34) 99999-9999", "+5 5 34"))
        assertTrue(isValidClientPhone("+5 5 34 99999-9999"))
        assertEquals(maria, findDuplicateClientByPhone("+5 5 34 99999-9999", listOf(maria, ddd55)))
    }

    @Test
    fun `nameInitials normalizes NFD decomposed accented letters before extracting initials`() {
        assertEquals("É", nameInitials("e\u0301rico"))
        assertEquals("ÉÁ", nameInitials("e\u0301rico a\u0301lvarez"))
        assertEquals("É", nameInitials("✂️ e\u0301rico", maxChars = 1))
        assertEquals("Ç", nameInitials("c\u0327elia"))
        assertEquals("AS", nameInitials("Ana\u00A0Silva"))
    }

    @Test
    fun `international 00 prefix matches plus prefix in comparisons and digit queries without breaking 0055 or domestic rules`() {
        assertTrue(phonesMatchForComparison("00 351 912 345 678", "+351 912 345 678"))
        assertTrue(phonesMatchForComparison("00351 912 345 678", "+351 912 345 678"))
        assertTrue(phonesMatchForComparison("001 212 555 0143", "+1 212 555 0143"))
        assertTrue(phonesMatchForComparison("00 351 912 345 678,12", "+351 912 345 678"))
        assertFalse(phonesMatchForComparison("00 351 912 345 678", "+351 912 345 679"))
        assertFalse(phonesMatchForComparison("00 351 912 345 678", "351 912 345 678"))
        assertFalse(phonesMatchForComparison("00 351 912 345 678", "+00351 912 345 678"))
        assertFalse(phonesMatchForComparison("00 351 912 345 678", "0055 34 99123-4567"))
        assertFalse(phonesMatchForComparison("00 1234567", "+1234567"))
        assertFalse(phonesMatchForComparison("0001234567", "+01234567"))

        assertTrue(phonesMatchForComparison("0055 34 99123-4567", "+55 34 99123-4567"))
        assertTrue(phonesMatchForComparison("00 55 34 99123-4567", "+55 34 99123-4567"))
        assertTrue(phonesMatchForComparison("00 55 34 99123-4567", "(34) 99123-4567"))
        assertTrue(phonesMatchForComparison("0055 34 99123-4567", "34 9123-4567"))

        val pedroPt = ClientEntity("pt", "Pedro PT", "+351 912 345 678")
        assertEquals(pedroPt, findDuplicateClientByPhone("00 351 912 345 678", listOf(pedroPt)))

        assertTrue(phoneMatchesDigitQuery("00 351 912 345 678", "+351 912"))
        assertTrue(phoneMatchesDigitQuery("+351 912 345 678", "00 351 912 345"))
        assertTrue(phoneMatchesDigitQuery("+351 912 345 678", "00 351 912"))
        assertTrue(phoneMatchesDigitQuery("+351 912 345 678", "003"))
        assertTrue(phoneMatchesDigitQuery("+54 911 5555-1234", "0054 911"))
        assertTrue(phoneMatchesDigitQuery("00 351 912 345 678", "00 351 912"))
        assertFalse(phoneMatchesDigitQuery("+351 912 345 678", "005"))
        assertFalse(phoneMatchesDigitQuery("+54 911 5555-1234", "005"))
        assertFalse(phoneMatchesDigitQuery("+351 912 345 678", "0055"))
        assertFalse(phoneMatchesDigitQuery("+351 912 345 678", "000"))
        assertFalse(phoneMatchesDigitQuery("+351 912 345 678", "00 0351"))
        assertFalse(phoneMatchesDigitQuery("00 351 912 345 678", "+00351 912"))
        assertFalse(phoneMatchesDigitQuery("00 351 912 345 678", "+55 51 912"))
        assertTrue(phoneMatchesDigitQuery("(34) 90012-3456", "0012"))
        assertTrue(phoneMatchesDigitQuery("00 55 34 99123-4567", "+55 34 991"))
        assertTrue(phoneMatchesDigitQuery("00 55 34 99123-4567", "0055"))
        assertTrue(phoneMatchesDigitQuery("+55 34 99123-4567", "00 55 34 99123-4567"))
    }

    @Test
    fun `isValidClientPhone and clientPhoneErrorText strip pause or extension before checking explicit +55 DDD`() {
        assertTrue(isValidClientPhone("+55 34 99123-4567,12"))
        assertTrue(isValidClientPhone("+55 34 3245-6789,12"))
        assertTrue(isValidClientPhone("+55 34 3245-6789;12"))
        assertTrue(isValidClientPhone("+55 034 3245-6789,12"))
        assertTrue(isValidClientPhone("+55 34 99123-4567,"))

        assertFalse(isValidClientPhone("+55 99123-4567,12"))
        assertFalse(isValidClientPhone("+55 99123-4567;12"))
        assertFalse(isValidClientPhone("+55 3245-6789,12"))
        assertFalse(isValidClientPhone("+55,1234567890"))
        assertEquals("Com +55, coloque o DDD: por exemplo +55 34 99999-9999.", clientPhoneErrorText("+55 99123-4567,12"))
        assertEquals("Com +55, coloque o DDD: por exemplo +55 34 99999-9999.", clientPhoneErrorText("+55 99123-4567;12"))
        assertEquals("Com +55, coloque o DDD: por exemplo +55 34 99999-9999.", clientPhoneErrorText("+55,1234567890"))

        assertTrue(isValidClientPhone("+55 34 99123-4567,123"))
        assertTrue(isValidClientPhone("+55 34 3245-6789,12,34"))
        assertFalse(isValidClientPhone("+55 34 99123-4567,abc"))
        assertFalse(isValidClientPhone("1234567890123456,12"))
        assertEquals("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.", clientPhoneErrorText("1234567890123456,12"))
        assertEquals("Informe de 8 a 15 dígitos, sem letras, ou deixe em branco.", clientPhoneErrorText("+55 34 99123-4567,abc"))
    }

    @Test
    fun `phoneMatchesDigitQuery and filterClients support partial 0055 queries without false matches`() {
        val local = ClientEntity("c1", "Maria", "(34) 99123-4567")
        val plus55 = ClientEntity("c2", "André", "+55 34 99123-4567")
        val zeroZero55 = ClientEntity("c3", "Carla", "0055 34 99123-4567")
        val sem9 = ClientEntity("c4", "Bruno", "(34) 8812-3456")
        val ddd55 = ClientEntity("c5", "Lucas RS", "(55) 99123-4567")
        val contains0055 = ClientEntity("c6", "Pedro", "(34) 90055-1234")
        val foreign = ClientEntity("c7", "Ana PT", "+351 912 345 678")
        val clients = listOf(local, plus55, zeroZero55, sem9, ddd55, contains0055, foreign)

        assertEquals(listOf("c1", "c2", "c3"), filterClients(clients, "0055 34 991").map { it.id })
        assertEquals(listOf("c1", "c2", "c3"), filterClients(clients, "00 55 34 991").map { it.id })
        assertEquals(listOf("c1", "c2", "c3"), filterClients(clients, "0055 034 991").map { it.id })
        assertEquals(listOf("c1", "c2", "c3"), filterClients(clients, "0055 34 9123").map { it.id })
        assertEquals(listOf("c4"), filterClients(clients, "0055 34 988").map { it.id })
        assertEquals(listOf("c1", "c2", "c3", "c4", "c6"), filterClients(clients, "0055 34").map { it.id })
        assertTrue(phoneMatchesDigitQuery("(34) 99123-4567", "0055 34 99123-4567,12"))

        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "0055 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(55) 99123-4567", "0055 99123-4567"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "0055 11 991"))
        assertFalse(phoneMatchesDigitQuery("+351 912 345 678", "0055 351 912"))
        assertFalse(phoneMatchesDigitQuery("(34) 99123-4567", "0055"))
        assertFalse(phoneMatchesDigitQuery("(34) 90055-1234", "0055"))
        assertFalse(phoneMatchesDigitQuery("+55 34 99123-4567", "0055 34 99123-4568"))

        assertTrue(phoneMatchesDigitQuery("0055 99123-4567", "0055 99123-4567"))
        assertTrue(phoneMatchesDigitQuery("0055 99123-4567", "0055 991"))
    }
}
