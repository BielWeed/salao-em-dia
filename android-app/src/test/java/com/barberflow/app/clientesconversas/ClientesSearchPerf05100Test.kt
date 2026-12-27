package com.barberflow.app.clientesconversas

import com.barberflow.app.barbearia.buildClientStatuses
import com.barberflow.app.barbearia.buildClientStatusesFromGrouped
import com.barberflow.app.barbearia.digitsOnly
import com.barberflow.app.barbearia.filterClients
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.preparePhoneDigitQuery
import com.barberflow.app.barbearia.preparePhoneSearchKey
import com.barberflow.app.barbearia.sortClientsForDisplay
import com.barberflow.app.barbearia.stripInvisibleFormatMarks
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import com.barberflow.app.screens.calcularDelayProximoTick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ClientesSearchPerf05100Test {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    private fun at(dateTime: String): Long =
        LocalDateTime.parse(dateTime).atZone(zone).toInstant().toEpochMilli()

    private fun chat(id: String): String = "wa:" + id.padEnd(64, '0')

    private fun cliente(
        id: String,
        name: String,
        phone: String = "",
        source: String? = null,
        nameConfirmed: Boolean = true,
    ) = ClientEntity(
        id = id,
        name = name,
        phone = phone,
        source = source,
        nameConfirmed = nameConfirmed,
    )

    private fun binding(
        id: String,
        label: String,
        clientId: String?,
        lastSeenAt: Long,
        paused: Boolean = false,
        pausedAt: Long = 0L,
        invalidStreak: Int = 0,
        blocked: Boolean = false,
        conversationId: String = chat(id),
    ) = MessagingBindingEntity(
        conversationId = conversationId,
        displayLabel = label,
        clientId = clientId,
        paused = paused,
        lastSeenAt = lastSeenAt,
        blocked = blocked,
        invalidStreak = invalidStreak,
        pausedAt = pausedAt,
    )

    private fun sessao(
        conversationId: String,
        clientId: String?,
        step: String = "SERVICE",
        updatedAt: Long = 0L,
    ) = ConversationSessionEntity(
        conversationId = conversationId,
        clientId = clientId ?: "x",
        step = step,
        service = null,
        professional = null,
        date = null,
        time = null,
        paused = false,
        updatedAt = updatedAt,
        bookingKey = "bk-$conversationId",
    )

    private fun visita(
        id: String,
        clientId: String,
        dateTime: String,
        status: String = "CONFIRMED",
    ): AppointmentEntity {
        val start = at(dateTime)
        return AppointmentEntity(
            id = id,
            clientId = clientId,
            professionalId = "p1",
            serviceId = "s1",
            startsAtEpochMs = start,
            endsAtEpochMs = start + 1_800_000L,
            status = status,
        )
    }

    // Referencia independente do algoritmo anterior de phoneMatchesDigitQuery.
    private fun refTrim(raw: String): String {
        val clean = stripInvisibleFormatMarks(raw)
        val cut = clean.indexOfFirst { it == ',' || it == ';' || it == '#' }
        return (if (cut >= 0) clean.substring(0, cut) else clean).trim()
    }

    private fun refIsBrazilianDdd(digits: String, startIndex: Int = 0): Boolean =
        digits.length >= startIndex + 2 &&
            digits[startIndex] in '1'..'9' &&
            digits[startIndex + 1] in '1'..'9'

    private fun refIsDoubleZeroIntl(trimmed: String, digits: String): Boolean =
        trimmed.startsWith("00") && digits.length >= 10 && digits[2] != '0'

    private fun refIsDoubleZeroIntlQuery(trimmed: String, digits: String): Boolean =
        trimmed.startsWith("00") &&
            digits.length >= 3 &&
            digits[2] != '0' &&
            digits != "005" &&
            !digits.startsWith("0055")

    private fun refIsForeign(trimmed: String, digits: String): Boolean {
        val clean = stripInvisibleFormatMarks(trimmed).trim()
        return (clean.startsWith("+") && !digits.startsWith("55")) ||
            (refIsDoubleZeroIntl(clean, digits) && !digits.startsWith("0055"))
    }

    private fun refStartsWithPlus55(trimmed: String, digits: String): Boolean =
        trimmed.startsWith("+") &&
            digits.startsWith("55") &&
            trimmed.drop(1).trimStart {
                it.isWhitespace() || it == '(' || it == '\u00A0' || it == '\u2007' || it == '\u202F'
            }.startsWith("55")

    private fun refExplicitDdiLen(trimmed: String, digits: String): Int = when {
        refStartsWithPlus55(trimmed, digits) -> 2
        trimmed.startsWith("00") && digits.startsWith("0055") -> 4
        else -> 0
    }

    private fun refStripDdi(trimmed: String, digits: String): String = when {
        (digits.length == 12 || digits.length == 13) && digits.startsWith("55") -> digits.drop(2)
        digits.length == 14 && digits.startsWith("550") && refIsBrazilianDdd(digits, 3) -> digits.drop(2)
        (digits.length == 14 || digits.length == 15) && digits.startsWith("0055") && refIsBrazilianDdd(digits, 4) -> digits.drop(4)
        (digits.length == 15 || digits.length == 16) && digits.startsWith("00550") && refIsBrazilianDdd(digits, 5) -> digits.drop(4)
        else -> digits
    }

    private fun refStripCarrier(digits: String): String =
        if ((digits.length == 13 || digits.length == 14) &&
            digits.startsWith("0") &&
            digits[1] in '1'..'9' &&
            refIsBrazilianDdd(digits, 3)
        ) {
            digits.drop(3)
        } else {
            digits
        }

    private fun refStripTrunkZero(digits: String): String =
        if (digits.startsWith("0") && digits.length in 3..12 && refIsBrazilianDdd(digits, 1)) {
            digits.drop(1)
        } else {
            digits
        }

    private fun refNormalizeNinth(digits: String): String = when {
        digits.length == 10 && refIsBrazilianDdd(digits) && digits[2] in '6'..'9' ->
            digits.substring(0, 2) + "9" + digits.substring(2)
        digits.length == 8 && digits[0] in '6'..'9' -> "9" + digits
        else -> digits
    }

    private fun refStripNinth(key: String): String? =
        if (key.length == 11 && refIsBrazilianDdd(key) && key[2] == '9' && key[3] in '6'..'9') {
            key.substring(0, 2) + key.substring(3)
        } else {
            null
        }

    private fun refMatchOptDdd(first: String, second: String): Boolean {
        if (first == second) return true
        val fFull = (first.length == 10 || first.length == 11) && refIsBrazilianDdd(first)
        val sFull = (second.length == 10 || second.length == 11) && refIsBrazilianDdd(second)
        return when {
            fFull && (second.length == 8 || second.length == 9) -> first.substring(2) == second
            sFull && (first.length == 8 || first.length == 9) -> second.substring(2) == first
            else -> false
        }
    }

    private fun referencePhoneMatches(phone: String, queryDigits: String): Boolean {
        val trimmedQuery = refTrim(queryDigits)
        val rawQueryDigits = digitsOnly(trimmedQuery)
        if (rawQueryDigits.isEmpty()) return false
        val trimmedPhone = refTrim(phone)
        val rawPhoneDigits = digitsOnly(trimmedPhone)
        if (rawPhoneDigits.isEmpty()) return false

        val phoneForeign = refIsForeign(trimmedPhone, rawPhoneDigits)
        val queryForeign = refIsForeign(trimmedQuery, rawQueryDigits)
        val queryPartialDoubleZero = !queryForeign && refIsDoubleZeroIntlQuery(trimmedQuery, rawQueryDigits)
        if (phoneForeign || queryForeign) {
            if (phoneForeign && (queryForeign || queryPartialDoubleZero)) {
                val nq = if (queryForeign) {
                    if (refIsDoubleZeroIntl(trimmedQuery, rawQueryDigits)) rawQueryDigits.drop(2) else rawQueryDigits
                } else {
                    rawQueryDigits.drop(2)
                }
                val np = if (refIsDoubleZeroIntl(trimmedPhone, rawPhoneDigits)) rawPhoneDigits.drop(2) else rawPhoneDigits
                return np.contains(nq)
            }
            if (phoneForeign && !trimmedQuery.startsWith("+")) return rawPhoneDigits.contains(rawQueryDigits)
            return false
        }

        val phoneKey = phoneComparisonKey(trimmedPhone)
        val queryDdiLength = refExplicitDdiLen(trimmedQuery, rawQueryDigits)
        if (phoneKey.isEmpty()) {
            if (refStartsWithPlus55(trimmedPhone, rawPhoneDigits)) {
                val phoneAfterDdi = rawPhoneDigits.drop(2)
                if (phoneAfterDdi.isEmpty()) return false
                if (queryDdiLength > 0) {
                    val queryAfterDdi = rawQueryDigits.drop(queryDdiLength)
                    return queryAfterDdi.isEmpty() || phoneAfterDdi.startsWith(queryAfterDdi)
                }
                if (!trimmedQuery.startsWith("+")) return phoneAfterDdi.contains(rawQueryDigits)
            }
            return false
        }
        val phoneWithoutNinth = refStripNinth(phoneKey)
        if (queryDdiLength > 0) {
            val afterDdi = rawQueryDigits.drop(queryDdiLength)
            if (afterDdi.isEmpty()) {
                return refExplicitDdiLen(trimmedPhone, rawPhoneDigits) > 0 ||
                    refStripDdi(trimmedPhone, rawPhoneDigits) != rawPhoneDigits
            }
            if (queryDdiLength == 4 && refExplicitDdiLen(trimmedPhone, rawPhoneDigits) == 4 && rawPhoneDigits.startsWith(rawQueryDigits)) {
                return true
            }
            val localPrefix = refStripTrunkZero(afterDdi)
            if (localPrefix.isEmpty()) return false
            val normalizedLocal = refNormalizeNinth(localPrefix)
            if (phoneKey.startsWith(localPrefix) || phoneKey.startsWith(normalizedLocal)) return true
            if (phoneWithoutNinth != null && phoneWithoutNinth.startsWith(localPrefix)) return true
            return queryDdiLength == 2 && refMatchOptDdd(phoneKey, normalizedLocal)
        }
        if (rawPhoneDigits.contains(rawQueryDigits)) return true
        if (phoneKey.contains(rawQueryDigits)) return true
        val withoutDdi = refStripDdi(trimmedQuery, rawQueryDigits)
        val hadImplicitDdi = withoutDdi != rawQueryDigits
        val withoutCarrier = refStripCarrier(withoutDdi)
        val hadCarrierCode = withoutCarrier != withoutDdi
        val withoutTrunkZero = refStripTrunkZero(withoutCarrier)
        val hadTrunkZero = withoutTrunkZero != withoutCarrier
        val queryKey = refNormalizeNinth(withoutTrunkZero)
        if (hadImplicitDdi || hadCarrierCode || hadTrunkZero) {
            if (withoutTrunkZero.isEmpty()) return false
            if (phoneKey.startsWith(withoutTrunkZero) || phoneKey.startsWith(queryKey)) return true
            if (phoneWithoutNinth != null && phoneWithoutNinth.startsWith(withoutTrunkZero)) return true
            return refMatchOptDdd(phoneKey, queryKey)
        }
        if (phoneKey.contains(queryKey)) return true
        if (phoneWithoutNinth != null && phoneWithoutNinth.startsWith(rawQueryDigits)) return true
        return refMatchOptDdd(phoneKey, queryKey)
    }

    private val matrixPhones = listOf(
        "",
        "   ",
        ",99",
        ";99",
        "#99",
        "abc",
        "\u200E",
        "\u200F   ",
        "\u202E+55\u2069",
        "(34) 99123-4567",
        "(34) 9123-4567",
        "34991234567",
        "3491234567",
        "99123-4567",
        "9123-4567",
        "3214-5678",
        "(34) 3214-5678",
        "+55 34 99123-4567",
        "+55 (34) 9123-4567",
        "+55 034 99123-4567",
        "+55 (034) 3214-5678",
        "5534991234567",
        "553491234567",
        "55034991234567",
        "55 34 3214-5678",
        "0055 34 99123-4567",
        "0055 34 9123-4567",
        "0055 034 99123-4567",
        "005503491234567",
        "015 34 99123-4567",
        "0153491234567",
        "034 99123-4567",
        "03491234567",
        "+55 99999-9999",
        "+55",
        "+55 123",
        "\u200E+55 99999-9999",
        "\u200E+55 34 99123-4567",
        "\u200F0055 34 99123-4567\u202C",
        "\u200E0055 99999-9999",
        "34 99123-4567,12",
        "34 99123-4567;34",
        "34 99123-4567#56",
        "+55 34 99123-4567,9999",
        "+55 99999-9999,1234",
        "+1 555 123 4567",
        "\u200E+1 555 123 4567",
        "+351 912 345 678",
        "00351 912 345 678",
        "0054 911 2345-6789",
        "001 555 123 4567",
        "0800 725 0000",
        "5599999999",
        "(55) 99999-9999",
        "0055 55 99999-9999",
        "+55 55 99999-9999",
    )

    private val matrixQueries = listOf(
        "",
        "   ",
        ",12",
        ";34",
        "#56",
        "+",
        "+5",
        "+55",
        "+55 ",
        "+55 0",
        "+55 034",
        "+55 034 99",
        "+55 34",
        "+55 34 99123",
        "+55 34 9123",
        "+55 34 991234567",
        "+55 34 91234567",
        "+55 99123",
        "+55 991234567",
        "+55 91234567",
        "+55 99999",
        "+55 999999999",
        "+55 55",
        "00",
        "005",
        "0055",
        "0055 34",
        "0055 34 99123",
        "0055 034",
        "0055 034 9123",
        "0055 99999",
        "003",
        "0035",
        "00351",
        "00351 912",
        "001",
        "001 555",
        "0054",
        "0054 911",
        "000",
        "55",
        "5534",
        "5534991234567",
        "553491234567",
        "55034991234567",
        "01534991234567",
        "0153491234567",
        "01534",
        "034",
        "03499123",
        "03491234567",
        "034991234567",
        "0800",
        "34",
        "3499123",
        "349123",
        "34991234567",
        "3491234567",
        "991234567",
        "91234567",
        "99123",
        "4567",
        "3214",
        "12",
        "88",
        "+1",
        "+1 555",
        "+351",
        "+351 912",
        "+54",
        "1555",
        "351912",
        "\u200E+55 34",
        "\u200E+1 555",
        "\u200F00351",
        "\u20660055 34 99123\u2069",
        "34 99123,99",
        "034 99123;12",
        "+55 34 99123#56",
    )

    @Test(timeout = 30_000)
    fun `phone search keys match reference and wrapper exhaustively`() {
        for (phone in matrixPhones) {
            val key = preparePhoneSearchKey(phone)
            for (query in matrixQueries) {
                val prepared = preparePhoneDigitQuery(query)
                val viaPrepared = prepared != null && key != null && prepared.matches(key)
                val viaWrapper = phoneMatchesDigitQuery(phone, query)
                val expected = referencePhoneMatches(phone, query)
                assertEquals("wrapper phone='$phone' query='$query'", expected, viaWrapper)
                assertEquals("prepared phone='$phone' query='$query'", expected, viaPrepared)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `filterClients and ClientesBase match prepared phone keys`() {
        val clients = matrixPhones.mapIndexed { idx, phone ->
            cliente("c-$idx", "Cliente $idx", phone)
        }
        val base = prepararIndiceClientes(
            clients = clients,
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            zone = zone,
        ).paraInstante(at("2026-12-20T09:10:00"))

        val searchQueries = listOf(
            "+55 34 99123",
            "0055 34",
            "0153491234567",
            "034991234567",
            "\u200E+1 555",
            "00351",
            ",12",
            "34 99123,99",
            "34 99123;12",
            "+55 34 99123#56",
            "99999",
        )
        for (q in searchQueries) {
            val expectedIds = filterClients(clients, q).map { it.id }.toSet()
            val actualIds = base.montar(FiltroClientes.TODOS, q).linhas.mapNotNull { it.clientId }.toSet()
            assertEquals("query='$q'", expectedIds, actualIds)
        }
    }

    @Test(timeout = 30_000)
    fun `buildClientStatusesFromGrouped matches buildClientStatuses`() {
        val now = at("2026-12-31T23:50:00")
        val appointments = listOf(
            visita("a1", "c1", "2026-12-31T10:00:00"),
            visita("a2", "c1", "2026-12-31T23:55:00"),
            visita("a3", "c2", "2026-12-31T18:00:00"),
            visita("a4", "c3", "2027-01-01T09:00:00"),
            visita("a5", "c4", "2027-01-05T14:00:00"),
            visita("a6", "c5", "2027-02-10T10:00:00"),
            visita("a7", "c6", "2026-11-20T10:00:00"),
            visita("a8", "c6", "2027-01-01T10:00:00", status = "CANCELLED"),
        )
        val grouped = appointments.filter { it.status == "CONFIRMED" }.groupBy { it.clientId }
        assertEquals(
            buildClientStatuses(appointments, now, zone),
            buildClientStatusesFromGrouped(grouped, now, zone),
        )
        assertEquals(
            emptyMap<String, Any>(),
            buildClientStatusesFromGrouped(emptyMap(), now, zone),
        )
    }

    @Test(timeout = 30_000)
    fun `indice paraInstante matches montarClientes across time boundaries`() {
        val clients = listOf(
            cliente("c-andre", "André Souza", "(34) 99811-2020"),
            cliente("c-bruno", "Bruno Lima", "(34) 99100-0001"),
            cliente("c-felipe", "Felipe Ramos", "(34) 99100-0002"),
            cliente("c-prov", "Prov", "(34) 99777-8888", source = "whatsapp", nameConfirmed = false),
            cliente("c-rodrigo", "Rodrigo Alves", "(34) 99258-6610"),
            cliente("c-ana-1", "ana", "(34) 99000-0001"),
            cliente("c-ana-2", "Ana", "(34) 99000-0002"),
            cliente("c-ana-3", "Ána", "(34) 99000-0003"),
            cliente("c-dup", "Carlos", "(34) 99333-4444"),
            cliente("c-marc", "Marcado", "(34) 99555-6666"),
        )
        val tBase = at("2026-12-31T23:35:00")
        val bAndre = binding("a1", "André Souza", "c-andre", at("2026-12-31T23:20:00"))
        val bBruno = binding("b1", "Bruno Lima", "c-bruno", tBase, paused = true, pausedAt = tBase)
        val bFelipe = binding("f1", "Felipe Ramos", "c-felipe", at("2026-12-31T23:30:00"))
        val bProv = binding("p1", "wa:999", "c-prov", at("2026-12-31T23:10:00"))
        val bUnknown = binding("u1", "+55 34 99888-1234", null, at("2026-12-31T23:40:00"))
        val bRodrigo = binding("r1", "Rodrigo Alves", "c-rodrigo", at("2026-10-14T10:00:00"), paused = true, blocked = true)
        val bDup1 = binding("d1", "Carlos 1", "c-dup", tBase, paused = true, pausedAt = tBase)
        val bDup2 = binding("d2", "Carlos 2", "c-dup", tBase)
        val bMarc = binding("m1", "Marcado", null, 0L, paused = true, blocked = true, conversationId = preBlockId("m-1"))
        val bSemNome = binding("sn", "", null, at("2026-12-30T12:00:00"))
        val bindings = listOf(bAndre, bBruno, bFelipe, bProv, bUnknown, bRodrigo, bDup1, bDup2, bMarc, bSemNome)
        val sessions = listOf(sessao(bFelipe.conversationId, "c-felipe", "HUMAN", at("2026-12-31T23:30:00")))
        val appointments = listOf(
            visita("v1", "c-andre", "2026-12-31T23:00:00"),
            visita("v2", "c-bruno", "2027-01-01T09:30:00"),
            visita("v3", "c-felipe", "2027-01-02T10:00:00"),
            visita("v4", "c-rodrigo", "2026-12-20T15:00:00"),
        )

        val indice = prepararIndiceClientes(
            clients = clients,
            bindings = bindings,
            sessions = sessions,
            appointments = appointments,
            zone = zone,
        )

        val instants = listOf(
            at("2026-12-31T23:45:00"), // dentro de 30 min e pausa ativa
            at("2026-12-31T23:55:00"), // fora de 30 min para Andre, ainda 2026
            at("2027-01-01T00:05:00"), // virou meia-noite e ano novo
            tBase + PAUSE_AUTO_RESUME_MS, // pausa de 1h expira exatamente aqui
            at("2027-01-01T02:00:00"), // horas depois
        )
        val queries = listOf("", "ana", "prov", "99777", "99888", "+55 34", "bruno")

        for (t in instants) {
            val base = indice.paraInstante(t)
            for (filtro in FiltroClientes.entries) {
                for (q in queries) {
                    val expected = montarClientes(clients, bindings, sessions, appointments, t, zone, filtro, q)
                    val actual = base.montar(filtro, q)
                    assertEquals("t=$t filtro=$filtro q='$q'", expected, actual)
                }
            }
        }

        // Garante que os instantes exercitaram transicoes reais.
        val antesDaExpiracao = indice.paraInstante(tBase + PAUSE_AUTO_RESUME_MS - 1L).montar(FiltroClientes.COM_VOCE)
        val naExpiracao = indice.paraInstante(tBase + PAUSE_AUTO_RESUME_MS).montar(FiltroClientes.COM_VOCE)
        assertTrue(antesDaExpiracao.linhas.any { it.clientId == "c-bruno" })
        assertFalse(naExpiracao.linhas.any { it.clientId == "c-bruno" })
        assertEquals(
            2,
            indice.paraInstante(at("2026-12-31T23:45:00")).montar(FiltroClientes.TODOS).atendendoAgora,
        )
        assertEquals(
            1,
            indice.paraInstante(at("2026-12-31T23:55:00")).montar(FiltroClientes.TODOS).atendendoAgora,
        )
        assertEquals(
            0,
            indice.paraInstante(tBase + PAUSE_AUTO_RESUME_MS).montar(FiltroClientes.TODOS).atendendoAgora,
        )
    }

    @Test(timeout = 30_000)
    fun `indice preserves erro and conversasCarregando behavior`() {
        val clients = listOf(cliente("c1", "Maria", "(34) 99123-4567"))
        val t = at("2026-12-20T09:10:00")
        val bindings = listOf(binding("b1", "Maria", "c1", t, paused = true, pausedAt = t))
        val sessions = listOf(sessao(bindings[0].conversationId, "c1", "HUMAN", t))

        val idxErro = prepararIndiceClientes(clients, bindings, sessions, emptyList(), zone, erro = true)
        val idxLoad = prepararIndiceClientes(clients, bindings, sessions, emptyList(), zone, conversasCarregando = true)

        for (filtro in FiltroClientes.entries) {
            assertEquals(
                montarClientes(clients, bindings, sessions, emptyList(), t, zone, filtro, "maria", erro = true),
                idxErro.paraInstante(t).montar(filtro, "maria"),
            )
            assertEquals(
                montarClientes(clients, bindings, sessions, emptyList(), t, zone, filtro, "maria", conversasCarregando = true),
                idxLoad.paraInstante(t).montar(filtro, "maria"),
            )
        }
        assertNull(idxErro.proximoFimDePausaMs(t))
        assertNull(idxLoad.proximoFimDePausaMs(t))
    }

    @Test(timeout = 30_000)
    fun `proximoFimDePausaMs filters non expiring paused conversations`() {
        val t0 = at("2026-12-20T10:00:00")
        val bExpired = binding("exp", "Exp", "c1", t0 - 10_000L, paused = true, pausedAt = t0 - PAUSE_AUTO_RESUME_MS)
        val bBlocked = binding("blk", "Blk", "c2", t0, paused = true, pausedAt = t0 + 1_000L, blocked = true)
        val bManual = binding("man", "Man", "c3", t0, paused = true, pausedAt = 0L)
        val bSaturated = binding("sat", "Sat", "c4", t0, paused = true, pausedAt = Long.MAX_VALUE)
        val bShared1 = binding("sh1", "Sh1", "c-sh", t0, paused = true, pausedAt = t0 + 2_000L)
        val bShared2 = binding("sh2", "Sh2", "c-sh", t0)
        val bSoon = binding("soon", "Soon", "c5", t0, paused = true, pausedAt = t0 + 5_000L)
        val bLater = binding("later", "Later", "c6", t0, paused = true, pausedAt = t0 + 20_000L)
        val bHumanLimit = binding(
            "hl",
            "Hl",
            "c7",
            t0,
            paused = true,
            pausedAt = t0 + 3_000L,
            invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
        )
        val bHumanSemPausa = binding("hs", "Hs", "c8", t0, paused = false, pausedAt = t0 + 1_500L)
        val bLoopWait = binding(
            "lw",
            "Lw",
            "c9",
            t0,
            paused = false,
            pausedAt = t0 + 12_000L,
            invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
        )
        val sessions = listOf(
            sessao(bHumanLimit.conversationId, "c7", "HUMAN", t0),
            sessao(bHumanSemPausa.conversationId, "c8", "HUMAN", t0),
            sessao(bLoopWait.conversationId, "c9", "HUMAN", t0),
        )

        val indice = prepararIndiceClientes(
            clients = emptyList(),
            bindings = listOf(
                bExpired,
                bBlocked,
                bManual,
                bSaturated,
                bShared1,
                bShared2,
                bSoon,
                bLater,
                bHumanLimit,
                bHumanSemPausa,
                bLoopWait,
            ),
            sessions = sessions,
            appointments = emptyList(),
            zone = zone,
        )

        val soonExpiry = t0 + 5_000L + PAUSE_AUTO_RESUME_MS
        val loopExpiry = t0 + 12_000L + PAUSE_AUTO_RESUME_MS
        val laterExpiry = t0 + 20_000L + PAUSE_AUTO_RESUME_MS
        assertEquals(soonExpiry, indice.proximoFimDePausaMs(t0))
        assertEquals(loopExpiry, indice.proximoFimDePausaMs(soonExpiry))
        assertEquals(laterExpiry, indice.proximoFimDePausaMs(loopExpiry))
        assertNull(indice.proximoFimDePausaMs(laterExpiry))
    }

    @Test(timeout = 30_000)
    fun `calcularDelayProximoTick clamps bounds and guards overflow`() {
        assertEquals(30_000L, calcularDelayProximoTick(1_000L, null, 30_000L))
        assertEquals(30_000L, calcularDelayProximoTick(1_000L, 1_000L, 30_000L))
        assertEquals(30_000L, calcularDelayProximoTick(1_000L, 500L, 30_000L))
        assertEquals(1_000L, calcularDelayProximoTick(1_000L, 1_200L, 30_000L))
        assertEquals(14_000L, calcularDelayProximoTick(1_000L, 15_000L, 30_000L))
        assertEquals(30_000L, calcularDelayProximoTick(1_000L, 60_000L, 30_000L))
        assertEquals(30_000L, calcularDelayProximoTick(-10L, Long.MAX_VALUE, 30_000L))
        assertEquals(30_000L, calcularDelayProximoTick(Long.MIN_VALUE + 1L, Long.MAX_VALUE, 30_000L))
    }

    @Test(timeout = 30_000)
    fun `scale 2000 clients keeps sorting and search equivalent`() {
        val clients = (1..2_000).map { i ->
            val nome = when (i % 4) {
                0 -> "Álvaro Cliente %04d".format(i)
                1 -> "alvaro cliente %04d".format(i)
                2 -> "João Souza %04d".format(i)
                else -> "Bruno Lima %04d".format(i)
            }
            val phone = when (i % 3) {
                0 -> "+55 34 99%03d-%04d".format(i % 1000, i)
                1 -> "(34) 9%03d-%04d".format(i % 1000, i)
                else -> "00351 912 %03d %03d".format(i % 1000, (i * 7) % 1000)
            }
            cliente("c-%04d".format(i), nome, phone)
        }
        val t0 = at("2026-12-20T09:00:00")
        val t1 = at("2026-12-20T10:05:00")
        val bindings = (1..500).map { i ->
            binding(
                id = "b%04d".format(i),
                label = "Contato $i",
                clientId = if (i <= 300) "c-%04d".format(i) else null,
                lastSeenAt = t0 - i * 1_000L,
                paused = i % 10 == 0,
                pausedAt = if (i % 10 == 0) t0 else 0L,
            )
        }
        val indice = prepararIndiceClientes(clients, bindings, emptyList(), emptyList(), zone)
        val expectedSortedIds = sortClientsForDisplay(clients).map { it.id }
        val base0 = indice.paraInstante(t0)
        val actualSortedIds = base0.montar(FiltroClientes.TODOS).linhas.mapNotNull { it.clientId }
        assertEquals(expectedSortedIds, actualSortedIds)

        val phoneQuery = "+55 34 99003"
        val expectedPhoneIds = filterClients(clients, phoneQuery).map { it.id }.toSet()
        val actualPhoneIds = base0.montar(FiltroClientes.TODOS, phoneQuery).linhas.mapNotNull { it.clientId }.toSet()
        assertEquals(expectedPhoneIds, actualPhoneIds)
        assertNotNull(actualPhoneIds.firstOrNull())

        val base1 = indice.paraInstante(t1)
        assertEquals(
            montarClientes(clients, bindings, emptyList(), emptyList(), t1, zone, FiltroClientes.COM_VOCE),
            base1.montar(FiltroClientes.COM_VOCE),
        )
        assertEquals(
            montarClientes(clients, bindings, emptyList(), emptyList(), t1, zone, FiltroClientes.TODOS, "alvaro"),
            base1.montar(FiltroClientes.TODOS, "alvaro"),
        )
    }
}
