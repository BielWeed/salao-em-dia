package com.barberflow.app.messaging

import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.findDuplicateClientByPhone
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.limitClientPhone
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.barbearia.preparePhoneDigitQuery
import com.barberflow.app.barbearia.preparePhoneSearchKey
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.prepararIndiceClientes
import com.barberflow.app.contatos.contactDisplayName
import com.barberflow.app.contatos.contactNameKey
import com.barberflow.app.contatos.contactNameKey120
import com.barberflow.app.contatos.isMatchableLabel
import com.barberflow.app.contatos.pareceRotuloDeTelefone
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.mensagens.describePixKey
import com.barberflow.app.mensagens.isForeignPhoneKey
import com.barberflow.app.mensagens.isLandlinePixKey
import com.barberflow.app.mensagens.isUnpayableSavedPhone
import com.barberflow.app.mensagens.mayBeMissing55
import com.barberflow.app.mensagens.normalizePixKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Regressões do lote 0.5.101-nome-c0-sanitize:
 * 1. contactDisplayName/contactNameKey removem controles C0/DEL/C1 e convertem NEL (\u0085) em espaço, preservando ZWJ e whitespace.
 * 2. ClientPresentation remove controles C0/DEL/C1 e apara espaços Unicode em validação, erro, comparação, busca e formatação.
 * 3. OwnerNotices (deliverBooking sem binding + BookingAlerts.title) e MessagingSettings (unsentConfirmationWarningMessage) sanitizam nomes.
 * 4. ClientesModelo mantém mostraFiltros oculto sem cadastrados/bloqueados (regra de ClientesScreen), expõe PessoaEstatica como internal e sanitiza cliente.name em pessoaClienteEstatica.
 * 5. PixKey limpa marcas invisíveis/bidi, controles, espaços Unicode e NEL (\u0085) na borda preservando caracteres válidos de e-mail Pix.
 */
class NomeC0SanitizeAndLegacy05101Test {

    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    private fun at(hhmm: String, day: String = "2026-12-20"): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(zone).toInstant().toEpochMilli()

    private fun chatId(prefix: String): String = "wa:" + prefix.padEnd(64, '0')

    // ---- Eixo 1: contatos/NomeWhatsApp.kt -----------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `contactDisplayName strips C0 DEL C1 controls converts NEL and whitespace to single space and keeps ZWJ`() {
        assertEquals("Maria", contactDisplayName("Maria\u0007"))
        assertEquals("maria", contactNameKey("Maria\u0007"))
        assertEquals("maria", contactNameKey120("\u0000\u0007Maria\u007F\u009F"))
        assertEquals("MariaSilva", contactDisplayName("Maria\u0007Silva"))
        assertEquals("Maria Silva", contactDisplayName("Maria\u0085Silva"))
        assertEquals("Maria", contactDisplayName("\u0085Maria\u0085"))
        assertEquals("Maria Silva", contactDisplayName("Maria\t\n\r\u000B\u000CSilva"))
        assertEquals("Maria Silva", contactDisplayName("\u0007\tMaria\u00A0\u2007\u202F\u0085Silva\u007F\r\n"))
        assertEquals("", contactDisplayName("\u0000\u0007\u0008\u000E\u001B\u007F\u0080\u0084\u0086\u009F"))

        val withZwj = "Ana \uD83D\uDC69\u200D\uD83D\uDCBB"
        val cleanedZwj = contactDisplayName("\u0007\u202E$withZwj\u007F\u2066")
        assertEquals(withZwj, cleanedZwj)
        assertTrue(cleanedZwj.contains('\u200D'))

        assertFalse(isMatchableLabel("\u0007"))
        assertFalse(isMatchableLabel("\u0007~Thiago"))
        assertFalse(isMatchableLabel("\u0007+55\u008534\u00A099999-1234"))
        assertTrue(pareceRotuloDeTelefone("\u0007+55\u008534\u00A099999-1234"))
        assertTrue(isMatchableLabel("\u0007Maria\u0085Silva"))
    }

    // ---- Eixo 2: barbearia/ClientPresentation.kt ----------------------------------------------------------

    @Test(timeout = 30_000)
    fun `phone validation error formatting and comparison reject C0 DEL C1 and Unicode space bypasses on plus55`() {
        val plus55NoDddCases = listOf(
            "\u0007+5599999999",
            "\u0007+55 99999-9999",
            "+\u000755 99999-9999",
            "\u007F+55 99999-9999",
            "\u0085+55 99999-9999",
            "\u009F+55 99999-9999",
            "\u00A0+55 99999-9999",
            "\u2007+55 99999-9999",
            "\u202F+55 99999-9999",
        )
        val ddd55Client = ClientEntity("c-55", "Sulista", "(55) 99999-9999")
        for (raw in plus55NoDddCases) {
            assertFalse("deve recusar $raw", isValidClientPhone(raw))
            assertEquals(
                "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
                clientPhoneErrorText(raw),
            )
            assertEquals("", phoneComparisonKey(raw))
            assertFalse(phonesMatchForComparison(raw, "(55) 99999-9999"))
            assertNull(findDuplicateClientByPhone(raw, listOf(ddd55Client)))
            val formatted = formatPhone(raw)
            assertFalse("não pode virar DDD 55: $formatted", formatted.startsWith("(55)"))
            assertTrue("deve manter +55 visível: $formatted", formatted.startsWith("+55"))
        }

        for (raw in listOf("\u00070055 99999-9999", "\u00A00055 99999-9999", "\u202F0055 99999-9999")) {
            assertFalse(isValidClientPhone(raw))
            assertEquals(
                "Com 0055, coloque o DDD: por exemplo 0055 34 99999-9999.",
                clientPhoneErrorText(raw),
            )
        }

        // Controles C0/DEL/C1 isolados não passam como telefone em branco; espaços Unicode puros são em branco.
        assertFalse(isValidClientPhone("\u0007"))
        assertFalse(isValidClientPhone(" \u0007\u007F\u009F "))
        assertTrue(isValidClientPhone("\u00A0\u2007\u202F"))

        // Telefone válido com controles ou espaços Unicode na borda continua válido e formatado corretamente.
        assertTrue(isValidClientPhone("\u0007+55 34 99999-9999"))
        assertTrue(isValidClientPhone("\u00A0+55\u00A034\u00A099999-9999\u202F"))
        assertEquals("(34) 99999-9999", formatPhone("\u0007+55 34 99999-9999"))
        assertEquals("(34) 99999-9999", formatPhone("\u00A0+55 34 99999-9999\u202F"))
        assertEquals("+55 34 99999-9999", limitClientPhone("\u0007+55\u007F 34\u009F 99999-9999\n"))
        assertEquals("+1 555 123 4567", formatPhone("\u0007\u00A0+1 555 123 4567\u202F"))
    }

    @Test(timeout = 30_000)
    fun `preparePhoneSearchKey preparePhoneDigitQuery and phoneMatchesDigitQuery stay equivalent with controls and Unicode spaces`() {
        val phones = listOf(
            "\u0007+5599999999",
            "\u00A0+55 99999-9999",
            "\u0007+55 34 99123-4567",
            "\u00A0+55\u00A034\u00A099123-4567\u202F",
            "\u007F0055 34 99123-4567",
            "\u0007+1 555 123 4567",
            "\u00A000351 912 345 678\u2007",
            "(55) 99999-9999",
            "\u0007",
            "\u00A0\u2007\u202F",
        )
        val queries = listOf(
            "+55 34 991",
            "\u0007+55 34 991",
            "\u00A0+55 34 991\u202F",
            "55 999",
            "+55 999",
            "0055 34",
            "\u0007+1 555",
            "\u00A000351 912",
            "\u0007",
            "\u00A0",
        )
        for (phone in phones) {
            val key = preparePhoneSearchKey(phone)
            for (query in queries) {
                val prepared = preparePhoneDigitQuery(query)
                val viaPrepared = prepared != null && key != null && prepared.matches(key)
                val viaWrapper = phoneMatchesDigitQuery(phone, query)
                assertEquals("phone=$phone query=$query", viaWrapper, viaPrepared)
            }
        }
        assertFalse(phoneMatchesDigitQuery("\u0007+5599999999", "55 999"))
        assertFalse(phoneMatchesDigitQuery("\u00A0+55 99999-9999", "55 999"))
        assertTrue(phoneMatchesDigitQuery("\u00A0+55 99999-9999", "+55 999"))
        assertTrue(phoneMatchesDigitQuery("\u0007+55 34 99123-4567", "\u00A0+55 34 991"))
        assertTrue(phoneMatchesDigitQuery("\u0007+1 555 123 4567", "\u00A0+1 555"))
    }

    // ---- Eixo 3: messaging/OwnerNotices.kt e messaging/MessagingSettings.kt -------------------------------

    @Test(timeout = 30_000)
    fun `bookingNoticeClientName and BookingAlerts title sanitize bidi controls line breaks and technical ids when binding is null`() {
        val dirtyClient = ClientEntity("c1", "\u202EMaria\u0007\n\u0085Silva\u2066", "", nameConfirmed = true)
        assertEquals("Maria Silva", bookingNoticeClientName(binding = null, client = dirtyClient))
        assertEquals("Novo horário: Maria Silva", BookingAlerts.title(BookingChangeKind.BOOKED, dirtyClient.name))
        assertEquals("Horário cancelado: Maria Silva", BookingAlerts.title(BookingChangeKind.CANCELLED, dirtyClient.name))
        assertEquals("Horário remarcado: Maria Silva", BookingAlerts.title(BookingChangeKind.RESCHEDULED, dirtyClient.name))

        val invisibleOnly = ClientEntity("c2", "\u202E\u200B\u0007\u2066", "", nameConfirmed = true)
        assertEquals("Cliente", bookingNoticeClientName(binding = null, client = invisibleOnly))
        assertEquals("Novo horário: Cliente", BookingAlerts.title(BookingChangeKind.BOOKED, invisibleOnly.name))

        val zwjOnly = ClientEntity("c3", "\u200D", "", nameConfirmed = true)
        assertEquals("Cliente", bookingNoticeClientName(binding = null, client = zwjOnly))

        val technicalId = ClientEntity("c4", "\u200Ewa:123456", "", nameConfirmed = true)
        assertEquals("Cliente", bookingNoticeClientName(binding = null, client = technicalId))
        assertEquals("Novo horário: Cliente", BookingAlerts.title(BookingChangeKind.BOOKED, technicalId.name))

        val unconfirmed = ClientEntity("c5", "Pedro", "", nameConfirmed = false)
        assertEquals("Cliente", bookingNoticeClientName(binding = null, client = unconfirmed))
        assertEquals("Cliente", bookingNoticeClientName(binding = null, client = null))

        // Com emoji composto por ZWJ, preserva o ZWJ e remove bidi/controles.
        val withEmoji = ClientEntity("c6", "\u0007Ana \uD83D\uDC69\u200D\uD83D\uDCBB\u202E", "", nameConfirmed = true)
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", bookingNoticeClientName(binding = null, client = withEmoji))
    }

    @Test(timeout = 30_000)
    fun `unsentConfirmationWarningMessage sanitizes bidi controls line breaks technical ids and bounds length safely`() {
        assertEquals(
            "A resposta para Maria Silva já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
            unsentConfirmationWarningMessage("\u202EMaria\u0007\r\n\u0085Silva\u2066"),
        )
        assertEquals(
            "A resposta para cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
            unsentConfirmationWarningMessage(null),
        )
        assertEquals(
            "A resposta para cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
            unsentConfirmationWarningMessage("\u202E\u200B\u0007\u007F"),
        )
        assertEquals(
            "A resposta para cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
            unsentConfirmationWarningMessage("\u200D"),
        )
        assertEquals(
            "A resposta para cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
            unsentConfirmationWarningMessage("\u200Ewa:999999"),
        )

        // Truncamento em 120 chars sem partir surrogate pair na borda.
        val longName = "a".repeat(119) + "\uD83D\uDE0E" + "extra"
        val resolved = requireNotNull(sanitizeClientDisplayNameOrNull(longName))
        assertEquals("a".repeat(119), resolved)
        assertFalse(resolved.last().isHighSurrogate())
        assertEquals(
            "A resposta para ${"a".repeat(119)} já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp.",
            unsentConfirmationWarningMessage(longName),
        )
    }

    // ---- Eixo 4: clientesconversas/ClientesModelo.kt ------------------------------------------------------

    @Test(timeout = 30_000)
    fun `ClientesModelo keeps filter bar hidden without clients or blocked even when non-clients wait in Com voce`() {
        val now = at("09:10")
        val strangerPaused = MessagingBindingEntity(
            conversationId = chatId("s1"),
            displayLabel = "Thiago",
            clientId = null,
            paused = true,
            lastSeenAt = at("09:00"),
            pausedAt = at("09:00"),
        )
        val strangerHuman = MessagingBindingEntity(
            conversationId = chatId("s2"),
            displayLabel = "Amanda",
            clientId = null,
            paused = false,
            lastSeenAt = at("09:05"),
        )
        val humanSession = ConversationSessionEntity(
            conversationId = strangerHuman.conversationId,
            clientId = "x",
            step = "HUMAN",
            service = null,
            professional = null,
            date = null,
            time = null,
            paused = false,
            updatedAt = at("09:05"),
            bookingKey = "bk-s2",
        )

        val comNaoClientes = montarClientes(
            clients = emptyList(),
            bindings = listOf(strangerPaused, strangerHuman),
            sessions = listOf(humanSession),
            appointments = emptyList(),
            now = now,
            zone = zone,
            filtro = FiltroClientes.COM_VOCE,
        )
        assertEquals(0, comNaoClientes.cadastrados)
        assertEquals(0, comNaoClientes.bloqueados)
        assertEquals(2, comNaoClientes.comVoce)
        assertFalse(
            "sem cadastrados nem bloqueados, mostraFiltros fica falso para ClientesScreen cair em Todos abrindo Quem escreveu",
            comNaoClientes.mostraFiltros,
        )
        assertEquals(listOf("Amanda", "Thiago"), comNaoClientes.linhas.map { it.nome })

        // Quando só há não-cliente sendo atendido pelo robô (sem Com você, sem bloqueados, sem cadastrados), filtros ficam ocultos.
        val strangerRobo = strangerPaused.copy(paused = false, pausedAt = 0L)
        val soRobo = montarClientes(
            clients = emptyList(),
            bindings = listOf(strangerRobo),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
        )
        assertEquals(0, soRobo.cadastrados)
        assertEquals(0, soRobo.bloqueados)
        assertEquals(0, soRobo.comVoce)
        assertFalse(soRobo.mostraFiltros)

        // Garante também que prepararIndiceClientes (visibilidade interna de PessoaEstatica) produz o mesmo modelo.
        val viaIndice = prepararIndiceClientes(
            clients = emptyList(),
            bindings = listOf(strangerPaused, strangerHuman),
            sessions = listOf(humanSession),
            appointments = emptyList(),
            zone = zone,
        ).paraInstante(now).montar(filtro = FiltroClientes.COM_VOCE)
        assertEquals(comNaoClientes, viaIndice)
    }

    @Test(timeout = 30_000)
    fun `ClientesModelo sanitizes client name against bidi controls line breaks ZWJ-only and technical wa ids`() {
        val now = at("09:10")
        val clients = listOf(
            ClientEntity("c1", "\u202EMaria\u0007\n\u0085Silva\u2066", "(34) 99123-4567"),
            ClientEntity("c2", "\u202E\u200B\u0007", "(34) 99123-4568"),
            ClientEntity("c3", "\u200Ewa:123456", "(34) 99123-4569"),
            ClientEntity("c4", "\u200D", "(34) 99123-4570"),
            ClientEntity("c5", "\u0007Ana \uD83D\uDC69\u200D\uD83D\uDCBB\u2069", "(34) 99123-4571"),
        )
        val modelo = montarClientes(
            clients = clients,
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
        )
        val byId = modelo.linhas.associateBy { it.clientId }
        assertEquals("Maria Silva", byId.getValue("c1").nome)
        assertEquals("MS", byId.getValue("c1").iniciais)
        assertEquals("Cliente", byId.getValue("c2").nome)
        assertEquals("Cliente", byId.getValue("c3").nome)
        assertEquals("Cliente", byId.getValue("c4").nome)
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", byId.getValue("c5").nome)

        // Busca pelo código técnico cru não encontra o cliente cujo nome era wa:...
        val buscaWa = montarClientes(
            clients = clients,
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
            busca = "wa:123",
        )
        assertTrue(buscaWa.linhas.isEmpty())

        // Busca pelo nome sanitizado encontra Maria Silva.
        val buscaMaria = montarClientes(
            clients = clients,
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            now = now,
            zone = zone,
            busca = "maria silva",
        )
        assertEquals(listOf("c1"), buscaMaria.linhas.map { it.clientId })
    }

    // ---- Eixo 5: mensagens/PixKey.kt ----------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `PixKey cleans invisible bidi marks controls and Unicode spaces across all helpers while preserving email punctuation`() {
        // Telefone brasileiro colado com LRM/PDF e NBSP/NNBSP.
        assertEquals("+5534999991234", normalizePixKey("\u200E+55\u00A034\u00A099999-1234\u202C"))
        assertEquals("+5534999991234", normalizePixKey("\uFEFF(34)\u202F99999-1234\u200F"))
        assertEquals("+5534999991234", normalizePixKey("\u00AD\u2066+55\u200734\u00A099999-1234\u2069"))

        // CPF, CNPJ e UUID com marcas invisíveis e espaços Unicode.
        assertEquals("52998224725", normalizePixKey("\u200E529.982.247-25\u200F"))
        assertEquals("11144477735", normalizePixKey("\u00A0111\u00A0444\u2007777\u202F35\u00A0"))
        assertEquals("11222333000181", normalizePixKey("\u200B11.222.333/0001-81\uFEFF"))
        assertEquals("12ABC34501DE35", normalizePixKey("\u200E12.abc.345/01de-35\u202C"))
        assertEquals("550e8400-e29b-41d4-a716-446655440000", normalizePixKey("\u200E550E8400-E29B-41D4-A716-446655440000\u200F"))

        // E-mail Pix preserva integralmente _, *, ~, `, +, ., -, @.
        val emailEspecial = "joao_silva*vip~1`pix+loja.br-2@barbearia-centro.com.br"
        assertEquals(
            emailEspecial,
            normalizePixKey("\u200E\u00A0Joao_Silva*VIP~1`Pix+Loja.BR-2@Barbearia-Centro.com.BR\u202E\u202F"),
        )
        assertNull(normalizePixKey("a\u00A0b@exemplo.com"))
        assertNull(normalizePixKey("chave@x.com\noutra"))
        assertNull(normalizePixKey("chave@x.com\u0085outra"))
        assertNull(normalizePixKey("\u0085+5534999991234"))
        assertNull(normalizePixKey("+5534999991234\u0085"))
        assertNull(normalizePixKey("chave@x.com\u2028outra"))
        assertNull(normalizePixKey("\u200E\u200B\u00A0\u202F"))

        // Fixo, legado não pagável, possível falta de 55 e telefone estrangeiro com bidi/controles/NBSP/NEL.
        assertTrue(isLandlinePixKey("\u200E+55\u00A034\u00A03210-1234\u202C"))
        assertTrue(isLandlinePixKey("\u00A0(34)\u202F3210-1234\u00A0"))
        assertFalse(isLandlinePixKey("+55 34 3210-1234\n"))
        assertFalse(isLandlinePixKey("\u0085+553432101234"))
        assertFalse(isLandlinePixKey("+55 34 3210-1234\u0085"))

        assertTrue(isUnpayableSavedPhone("\u200E+553432101234"))
        assertTrue(isUnpayableSavedPhone("\u00A0+553478121234\u202F"))
        assertTrue(isUnpayableSavedPhone("\u0007+5520999991234"))
        assertTrue(isUnpayableSavedPhone("\u0085+553432101234"))
        assertTrue(isUnpayableSavedPhone("+553432101234\u0085"))
        assertTrue(isUnpayableSavedPhone("\u0085+5534999991234"))
        assertFalse(isUnpayableSavedPhone("\u200E+5534999991234\u00A0"))

        assertTrue(mayBeMissing55("\u200E+34999991234"))
        assertTrue(mayBeMissing55("\u00A0+34\u00A099999-1234\u202F"))
        assertTrue(mayBeMissing55("\u0085+34999991234"))
        assertTrue(mayBeMissing55("+34999991234\u0085"))
        assertFalse(mayBeMissing55("\u200E+351912345678\u00A0"))
        assertFalse(mayBeMissing55("\u200E+5534999991234"))

        assertTrue(isForeignPhoneKey(" \u200E+351912345678\u00A0 "))
        assertTrue(isForeignPhoneKey("\u00A0+15551234567\u202F"))
        assertTrue(isForeignPhoneKey("\u0085+351912345678\u0085"))
        assertFalse(isForeignPhoneKey("\u200E+5534999991234"))

        // describePixKey coerente com limpeza e trim.
        assertEquals("E-mail", describePixKey("\u200E\u00A0$emailEspecial\u200F"))
        assertEquals("Celular", describePixKey("\u200E\u00A0+5534999991234\u202F"))
        assertEquals("Celular", describePixKey("\u0085+5534999991234\u0085"))
        assertEquals("telefone de outro país", describePixKey("\u200E\u00A0+351912345678\u202F"))
        assertEquals("CPF", describePixKey("\u200E 529.982.247-25 \u00A0"))
        assertEquals("CPF", describePixKey("\u00A052998224725\u202F"))
        assertEquals("CNPJ", describePixKey("\u200E 11.222.333/0001-81 \u00A0"))
        assertEquals("CNPJ", describePixKey("\u200E12ABC34501DE35\u200F"))
        assertEquals("Chave aleatória", describePixKey("\u200E550e8400-e29b-41d4-a716-446655440000\u00A0"))
        assertEquals("Chave", describePixKey("\u200E\u200B\u00A0"))
        assertEquals("Chave", describePixKey("123456\u008578901"))
        assertNotEquals("CNPJ", describePixKey("(34)99999-1234"))
    }
}
