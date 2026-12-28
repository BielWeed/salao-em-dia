package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.filterClients
import com.barberflow.app.barbearia.findDuplicateClientByPhone
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phoneMatchesDigitQuery
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.barbearia.preparePhoneDigitQuery
import com.barberflow.app.barbearia.preparePhoneSearchKey
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.clientesconversas.prepararIndiceClientes
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.102-client-contatos-phone-search:
 * A. `SEARCH_WHITESPACE` inclui NEL (`\u0085`), e `normalizeSearchText` / `nameInitials` removem
 *    controles C0/DEL/C1 e marcas invisíveis/bidi preservando ZWJ (`\u200D`).
 * B. `trimForComparison` e `formatPhone` tratam `*` como separador de ramal/pausa (rejeitando
 *    prefixos USSD como `*31*...`, `*21*...#`, `123*...` sem corromper formatação nem comparação).
 * C. `numeroNormalizadoConfiavel` exige `isValidClientPhone`, evitando entrada de `NORMALIZED_NUMBER`
 *    corrompido (>15 dígitos, letras, >64 chars, USSD) e preservando fallback quando válido.
 * D. `pareceRotuloDeTelefone` / `isMatchableLabel` reconhecem pausa/ramal `,`, `;`, `#`, `*` com
 *    mínimo de 8 dígitos ASCII sem gerar falsos positivos em nomes ou números curtos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContatosPhoneSearch05102Test {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val nowMs: Long = 1_766_232_000_000L

    private val fonte: ContatosFonte
        get() = AndroidContatosFonte(ApplicationProvider.getApplicationContext<Context>().contentResolver)

    @Before
    fun preparar() {
        ContatosProviderFalso.zerar()
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
    }

    private fun linha(
        id: Long,
        lookup: String?,
        nome: String?,
        numero: String?,
        normalizado: String? = null,
        tipo: Int = Phone.TYPE_MOBILE,
        rotulo: String? = null,
    ): Map<String, Any?> = mapOf(
        Phone.CONTACT_ID to id,
        Phone.LOOKUP_KEY to lookup,
        Phone.DISPLAY_NAME_PRIMARY to nome,
        Phone.NUMBER to numero,
        Phone.NORMALIZED_NUMBER to normalizado,
        Phone.TYPE to tipo,
        Phone.LABEL to rotulo,
    )

    private fun lidos(): LeituraContatos.Lidos = runBlocking { fonte.ler() } as LeituraContatos.Lidos

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: String): ContatoCelular =
        ContatoCelular(id, chave, nome, numeros.map { NumeroContato(it, null, Phone.TYPE_MOBILE, null) })

    // -----------------------------------------------------------------------------------------------------------------
    // Bug A: NEL (\u0085), controles C0/DEL/C1, bidi/invisíveis e preservação de ZWJ em busca e iniciais
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `normalizeSearchText and filterClients clean NEL, controls and bidi marks while preserving ZWJ`() {
        assertEquals("maria silva", normalizeSearchText("Maria\u0085Silva"))
        assertEquals("maria silva", normalizeSearchText("\u0085Maria\u0085\u00A0Silva\u0085"))
        assertEquals("joao pedro", normalizeSearchText("\u0000\u0007\u202AJoão\u001F\u0085\u200BPedro\u007F\u009F\u202C"))
        assertEquals("andre souza", normalizeSearchText("\u00AD\u061C\u200EAndre\u0301\u200C\u2060\u0085Souza\u2063\u2066\u2069\uFEFF"))
        assertEquals("", normalizeSearchText("\u0085"))
        assertEquals("", normalizeSearchText("\u0000\u0007\u001F\u007F\u0084\u0086\u009F"))
        assertEquals("", normalizeSearchText("\u200B\u200C\u200E\u200F\u202A\u202E\u2060\u2063\u2066\u2069\uFEFF"))

        val withZwj = "Ana \uD83D\uDC69\u200D\uD83D\uDCBB"
        val normalizedZwj = normalizeSearchText("\u0007\u202A$withZwj\u007F\u202C")
        assertEquals("ana \uD83D\uDC69\u200D\uD83D\uDCBB", normalizedZwj)
        assertTrue(normalizedZwj.contains('\u200D'))

        val clients = listOf(
            ClientEntity("c1", "\u0007\u202AJoão\u0085Pedro\u202C", "(34) 99123-4567"),
            ClientEntity("c2", "Ana\u0085\uD83D\uDC69\u200D\uD83D\uDCBB", "+55 34 99811-2020"),
            ClientEntity("c3", "Maria\u001FSilva", "(11) 3333-4444"),
        )

        assertEquals(clients, filterClients(clients, "\u0085"))
        assertEquals(clients, filterClients(clients, "\u0007\u200B\u202E\u009F"))
        assertEquals(listOf("c1"), filterClients(clients, "joao pedro").map { it.id })
        assertEquals(listOf("c1"), filterClients(clients, "\u202Ajoão\u0085\u0007pedro\u202C").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "\uD83D\uDC69\u200D\uD83D\uDCBB").map { it.id })
        assertEquals(listOf("c3"), filterClients(clients, "mariasilva").map { it.id })
        assertEquals(listOf("c2"), filterClients(clients, "\u0085+55\u008534\u008599811").map { it.id })
    }

    @Test(timeout = 30_000)
    fun `nameInitials strips controls and invisible marks before NFC and splits on NEL while keeping ZWJ safe`() {
        assertEquals("AS", nameInitials("Ana\u0085Silva"))
        assertEquals("AS", nameInitials("\u0085Ana\u0085Silva\u0085"))
        assertEquals("JP", nameInitials("\u0007\u202AJoão\u0085\u009FPedro\u202C"))
        assertEquals("É", nameInitials("e\u0007\u0301rico"))
        assertEquals("É", nameInitials("e\u200B\u0301rico"))
        assertEquals("ÉÁ", nameInitials("\u200Ee\u200B\u0301rico\u0085a\u0007\u0301lvarez\u200F"))
        assertEquals("AM", nameInitials("\uD83D\uDC69\u200D\uD83D\uDCBB\u0085Ana\u0085Maria"))
        assertEquals("?", nameInitials("\u0085"))
        assertEquals("?", nameInitials("\u0000\u0007\u007F\u009F\u200B\u202E\uFEFF"))
        assertEquals("?", nameInitials("\uD83D\uDC69\u200D\uD83D\uDCBB"))
    }

    @Test(timeout = 30_000)
    fun `buscarContatos, IndiceBuscaContatos and ClientesModelo handle NEL, controls, bidi and ZWJ consistently`() {
        val contatos = listOf(
            contato(1L, "k-joao", "\u0007\u202AJoão\u0085Pedro\u202C", "(34) 99123-4567"),
            contato(2L, "k-ana", "Ana \uD83D\uDC69\u200D\uD83D\uDCBB", "+55 34 99811-2020"),
            contato(3L, "k-maria", "Maria\u200BSilva", "(11) 3333-4444"),
        )
        val reconhecidos = reconhecerContatos(contatos, emptyList(), emptyList(), truncado = false)
        val indiceContatos = IndiceBuscaContatos(reconhecidos)

        assertSame(reconhecidos, indiceContatos.buscar("\u0085"))
        assertSame(reconhecidos, indiceContatos.buscar("\u0007\u200B\u202E"))
        val consultasContatos = listOf(
            "joao pedro",
            "\u200Ejoão\u0085\u0007pedro\u200F",
            "ana \uD83D\uDC69\u200D\uD83D\uDCBB",
            "mariasilva",
            "\u0085+55\u008534\u008599811",
            "\u00073499123",
        )
        for (q in consultasContatos) {
            val viaFuncao = buscarContatos(reconhecidos, q)
            val viaIndice = indiceContatos.buscar(q)
            assertEquals("busca=[$q]", viaFuncao, viaIndice)
            assertEquals("esperava 1 resultado para [$q]", 1, viaIndice.size)
        }
        assertEquals(listOf("k-joao"), indiceContatos.buscar("joao pedro").map { it.chave })
        assertEquals(listOf("k-ana"), indiceContatos.buscar("\uD83D\uDC69\u200D\uD83D\uDCBB").map { it.chave })
        assertEquals(listOf("k-maria"), indiceContatos.buscar("mariasilva").map { it.chave })

        val clients = listOf(
            ClientEntity("c1", "\u0007\u202AJoão\u0085Pedro\u202C", "(34) 99123-4567"),
            ClientEntity("c2", "Ana\u0085\uD83D\uDC69\u200D\uD83D\uDCBB", "+55 34 99811-2020"),
            ClientEntity("c3", "e\u200B\u0301rico\u0085Silva", "(11) 3333-4444"),
        )
        val indiceClientes = prepararIndiceClientes(
            clients = clients,
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            zone = zone,
        ).paraInstante(nowMs)

        val todos = indiceClientes.montar(FiltroClientes.TODOS, "")
        val iniciaisPorId = todos.linhas.associate { it.clientId to it.iniciais }
        assertEquals("JP", iniciaisPorId["c1"])
        assertEquals("A", iniciaisPorId["c2"])
        assertEquals("ÉS", iniciaisPorId["c3"])

        for (q in listOf("\u0085", "\u0007\u200B\u202E")) {
            val viaIndice = indiceClientes.montar(FiltroClientes.TODOS, q)
            val viaAtalho = montarClientes(clients, emptyList(), emptyList(), emptyList(), nowMs, zone, FiltroClientes.TODOS, q)
            assertEquals(viaAtalho, viaIndice)
            assertEquals(3, viaIndice.linhas.size)
            assertNull(viaIndice.resultados)
        }
        for ((q, esperadoId) in listOf(
            "joao pedro" to "c1",
            "\u202Ajoão\u0085\u0007pedro\u202C" to "c1",
            "\uD83D\uDC69\u200D\uD83D\uDCBB" to "c2",
            "\u0085+55\u008534\u008599811" to "c2",
            "erico silva" to "c3",
        )) {
            val viaIndice = indiceClientes.montar(FiltroClientes.TODOS, q)
            val viaAtalho = montarClientes(clients, emptyList(), emptyList(), emptyList(), nowMs, zone, FiltroClientes.TODOS, q)
            assertEquals("busca=[$q]", viaAtalho, viaIndice)
            assertEquals("busca=[$q]", listOf(esperadoId), viaIndice.linhas.map { it.clientId })
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Bug B: '*' ramal vs USSD/prefixo em validação, comparação, formatação e busca
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `asterisk extension is stripped before validation, comparison, formatting and digit search while USSD prefixes are rejected`() {
        // Ramais com '*' após telefone válido continuam válidos, comparam só o tronco e não corrompem formatação.
        assertTrue(isValidClientPhone("(11) 3333-4444*12"))
        assertTrue(isValidClientPhone("(11) 3333-4444*1"))
        assertTrue(isValidClientPhone("+55 34 99123-4567*12"))
        assertTrue(isValidClientPhone("+1 202 555 0143*12"))
        assertEquals("1133334444", phoneComparisonKey("(11) 3333-4444*12"))
        assertEquals("1133334444", phoneComparisonKey("(11) 3333-4444*1"))
        assertEquals("34991234567", phoneComparisonKey("+55 34 99123-4567*12"))
        assertEquals("12025550143", phoneComparisonKey("+1 202 555 0143*12"))

        assertTrue(phonesMatchForComparison("(11) 3333-4444*12", "(11) 3333-4444"))
        assertTrue(phonesMatchForComparison("(11) 3333-4444*12", "(11) 3333-4444*99"))
        assertTrue(phonesMatchForComparison("(11) 3333-4444*12", "+55 11 3333-4444"))
        assertFalse(phonesMatchForComparison("(11) 3333-4444*12", "(34) 3333-4444"))

        val fixoSp = ClientEntity("c-sp", "Escritório SP", "(11) 3333-4444")
        assertEquals(fixoSp, findDuplicateClientByPhone("(11) 3333-4444*12", listOf(fixoSp)))

        assertEquals("(11) 3333-4444*1", formatPhone("(11) 3333-4444*1"))
        assertNotEquals("(11) 33334-4441", formatPhone("(11) 3333-4444*1"))
        assertEquals("(11) 3333-4444*12", formatPhone("(11) 3333-4444*12"))
        assertEquals("+55 34 99123-4567*12", formatPhone("+55 34 99123-4567*12"))

        assertTrue(phoneMatchesDigitQuery("(11) 3333-4444*12", "(11) 3333-4444"))
        assertTrue(phoneMatchesDigitQuery("(11) 3333-4444", "(11) 3333-4444*12"))
        assertFalse(phoneMatchesDigitQuery("(11) 3333-4444*12", "444412"))

        // Códigos USSD / prefixos com '*' viram "" ou prefixo curto e são rejeitados.
        val ussdCases = listOf(
            "*31*11999999999",
            "*21*11999999999#",
            "123*11999999999",
            "*12",
            "\u0007*31*11999999999",
        )
        for (ussd in ussdCases) {
            assertFalse("USSD deve ser rejeitado: $ussd", isValidClientPhone(ussd))
            assertFalse("USSD não pode casar com celular: $ussd", phonesMatchForComparison(ussd, "(11) 99999-9999"))
            assertFalse("USSD não pode casar na busca por dígitos: $ussd", phoneMatchesDigitQuery(ussd, "11999999999"))
            assertNull("USSD não pode dar falso duplicado: $ussd", findDuplicateClientByPhone(ussd, listOf(ClientEntity("c-cel", "Cel", "(11) 99999-9999"))))
        }
        assertEquals("", phoneComparisonKey("*31*11999999999"))
        assertEquals("", phoneComparisonKey("*21*11999999999#"))
        assertEquals("123", phoneComparisonKey("123*11999999999"))
        assertEquals("*31*11999999999", formatPhone("*31*11999999999"))
        assertEquals("*21*11999999999#", formatPhone("*21*11999999999#"))
        assertEquals("123*11999999999", formatPhone("123*11999999999"))
        assertNull(preparePhoneSearchKey("*31*11999999999"))
        assertNull(preparePhoneDigitQuery("*31*11999999999"))
        assertNotNull(preparePhoneSearchKey("(11) 3333-4444*12"))

        // +55 sem DDD ou letras depois de '*' continuam rejeitados com a mensagem certa.
        assertFalse(isValidClientPhone("+55 99123-4567*12"))
        assertEquals(
            "Com +55, coloque o DDD: por exemplo +55 34 99999-9999.",
            clientPhoneErrorText("+55 99123-4567*12"),
        )
        assertFalse(isValidClientPhone("(11) 3333-4444*abc"))
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Bug C: numeroNormalizadoConfiavel exige isValidClientPhone + fallback seguro no AndroidContatosFonte
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `numeroNormalizadoConfiavel rejects overlong, lettered, over-64-char and USSD values while keeping valid E164`() {
        val over64 = "+" + " ".repeat(55) + "15551234567"
        assertTrue(over64.length > 64)

        assertNull(numeroNormalizadoConfiavel("+1234567890123456"))
        assertNull(numeroNormalizadoConfiavel("+1 555 123 4567abc"))
        assertNull(numeroNormalizadoConfiavel("+55 34 99811-2020 ramal 12"))
        assertNull(numeroNormalizadoConfiavel(over64))
        assertNull(numeroNormalizadoConfiavel("*31*11999999999"))
        assertNull(numeroNormalizadoConfiavel("+*31*11999999999"))
        assertNull(numeroNormalizadoConfiavel("+55 34 99999-99999"))
        assertNull(numeroNormalizadoConfiavel("+55 99999-1234"))

        assertEquals("+5534998112020", numeroNormalizadoConfiavel("+5534998112020"))
        assertEquals("+1 555 123 4567", numeroNormalizadoConfiavel("\u200E+1 555 123 4567\u202C"))
        assertEquals("+55 34 99811-2020", numeroNormalizadoConfiavel("\uFEFF+55 34 99811-2020\u200F"))
    }

    @Test(timeout = 30_000)
    fun `AndroidContatosFonte discards invalid NORMALIZED_NUMBER and falls back when NUMBER is USSD with valid normalized`() {
        val over64 = "+" + " ".repeat(55) + "15551234567"
        ContatosProviderFalso.linhas = listOf(
            // NUMBER inválido + NORMALIZED_NUMBER inválido (>15 dígitos, letras, >64 chars, USSD): todos descartados.
            linha(1L, "k-16dig", "Longo Demais", "123", "+1234567890123456"),
            linha(2L, "k-letras", "Com Letras", "", "+1 555 123 4567abc"),
            linha(3L, "k-over64", "Mais 64 Chars", "abc", over64),
            linha(4L, "k-ussd-sem-norm", "Ussd Sem Norm", "*31*11999999999", null),
            linha(5L, "k-ussd-norm-ruim", "Ussd Norm Ruim", "*21*11999999999#", "+*31*11999999999"),
            // NUMBER USSD + NORMALIZED_NUMBER válido -> fallback seguro para o normalizado.
            linha(6L, "k-ussd-fallback", "Fallback Ussd", "*31*11999999999", "+5511999999999"),
            // NUMBER com ramal '*' válido + deduplicação com o número sem ramal.
            linha(7L, "k-ramal-star", "Ramal Asterisco", "(11) 3333-4444*12", "+551133334444"),
            linha(7L, "k-ramal-star", "Ramal Asterisco", "(11) 3333-4444", null),
            // NUMBER válido + NORMALIZED_NUMBER corrompido -> fica o NUMBER e limpa o normalizado para null.
            linha(8L, "k-bom-norm-ruim", "Bom Norm Ruim", "(34) 99811-2020", "+1234567890123456"),
        )

        val contatos = lidos().contatos.associateBy { it.chave }

        assertEquals(setOf("k-ussd-fallback", "k-ramal-star", "k-bom-norm-ruim"), contatos.keys)

        val fallback = contatos.getValue("k-ussd-fallback").numeros.single()
        assertEquals("+5511999999999", fallback.numero)
        assertEquals("+5511999999999", fallback.numeroNormalizado)

        val ramal = contatos.getValue("k-ramal-star").numeros.single()
        assertEquals("(11) 3333-4444*12", ramal.numero)
        assertEquals("+551133334444", ramal.numeroNormalizado)

        val bomNormRuim = contatos.getValue("k-bom-norm-ruim").numeros.single()
        assertEquals("(34) 99811-2020", bomNormRuim.numero)
        assertNull(bomNormRuim.numeroNormalizado)
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Bug D: pareceRotuloDeTelefone e isMatchableLabel com ',', ';', '#', '*' e mínimo de 8 dígitos ASCII
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `pareceRotuloDeTelefone and isMatchableLabel detect pause and USSD phone labels without false positives on names or short codes`() {
        val phoneLikeLabels = listOf(
            "(11) 3333-4444,12",
            "(11) 3333-4444;12",
            "(11) 3333-4444#12",
            "(11) 3333-4444*12",
            "*31*11999999999",
            "*21*11999999999#",
            "+55 99999-9999",
            "3212-4567",
            "\u0007\u202A(11)\u00853333-4444*12\u202C",
        )
        for (label in phoneLikeLabels) {
            assertTrue("deve parecer telefone: $label", pareceRotuloDeTelefone(label))
            assertFalse("não pode ser rótulo reconhecível por nome: $label", isMatchableLabel(label))
        }

        val matchableNonPhoneLabels = listOf(
            "Ana, 2",
            "Sala #3",
            "Bar * 1",
            "João; 2",
            "#1",
            "*2",
            "1, 2",
            "2026",
            "1234567",
        )
        for (label in matchableNonPhoneLabels) {
            assertFalse("não pode ser falso positivo de telefone: $label", pareceRotuloDeTelefone(label))
            assertTrue("deve continuar rótulo reconhecível: $label", isMatchableLabel(label))
        }

        // Fronteiras sem dígitos ASCII suficientes: nunca contam como telefone.
        assertFalse(pareceRotuloDeTelefone(""))
        assertFalse(pareceRotuloDeTelefone(",;#*"))
        assertFalse(pareceRotuloDeTelefone("\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668"))

        // Integração com reconhecerContatos: rótulo de telefone com '*' não casa por nome, mas "Sala #3" casa.
        val contatoUssd = contato(1L, "k-ussd", "*31*11999999999", "(11) 99999-9999")
        val contatoSala = contato(2L, "k-sala", "Sala #3", "(11) 3333-4444")
        val conversas = listOf(
            MessagingBindingEntity("wa:ussd", "*31*11999999999", null, paused = false, lastSeenAt = 1_000L),
            MessagingBindingEntity("wa:sala", "Sala #3", null, paused = false, lastSeenAt = 2_000L),
        )
        val reconhecidos = reconhecerContatos(listOf(contatoUssd, contatoSala), emptyList(), conversas, truncado = false)
            .associateBy { it.chave }

        assertEquals(Reconhecimento.Livre, reconhecidos.getValue("k-ussd").reconhecimento)
        assertEquals(Reconhecimento.JaConversou("wa:sala"), reconhecidos.getValue("k-sala").reconhecimento)
    }
}
