package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.clientPhoneErrorText
import com.barberflow.app.barbearia.filterClients
import com.barberflow.app.barbearia.formatPhone
import com.barberflow.app.barbearia.hasCompletePhoneKey
import com.barberflow.app.barbearia.isValidClientPhone
import com.barberflow.app.barbearia.limitClientPhone
import com.barberflow.app.barbearia.nameInitials
import com.barberflow.app.barbearia.normalizeSearchText
import com.barberflow.app.barbearia.phoneComparisonKey
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.barbearia.stripInvisibleFormatMarks
import com.barberflow.app.barbearia.stripPhoneInvisibleAndControls
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.105-phone-international-and-display:
 * - [stripPhoneInvisibleAndControls] por code point (`\u2028`, `\u2029`, `ISOControl`, `FORMAT` incluindo
 *   ZWJ/`\u2061..\u2064`/tags suplementares `U+E0001..U+E007F`, e surrogates soltos preservando pares válidos);
 * - [formatPhone] limitado a 256 chars via `safeTake` em todos os fallbacks sem quebrar `legacyPhone` de 90 chars;
 * - [hasCompletePhoneKey] unificando estrangeiros completos (>= 8 dígitos úteis) e brasileiros com DDD (>= 10)
 *   em [ContatosLeitor], [ContatosReconhecimento], [ContatosImportacao] e [ContatosRenomeSync].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
internal class PhoneInternationalAndDisplay05105Test {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private var sequencia = 0
    private val agora = 4_000_000L

    private val dao get() = db.dao()
    private val clientesDao get() = db.clientesDao()

    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        override suspend fun ler(): LeituraContatos = leitura
    }

    @Before
    fun setUp() {
        sequencia = 0
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        fonte = FonteFalsa(LeituraContatos.Lidos(emptyList(), truncado = false))
        importacao = ContatosImportacao(db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun num(texto: String, normalizado: String? = null, tipo: Int = Phone.TYPE_MOBILE): NumeroContato =
        NumeroContato(texto, normalizado, tipo, null)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: NumeroContato): ContatoCelular =
        ContatoCelular(id, chave, nome, numeros.toList())

    private fun cliente(
        id: String,
        nome: String,
        telefone: String,
        source: String? = null,
        nameConfirmed: Boolean = true,
    ): ClientEntity = ClientEntity(id, nome, telefone, source, nameConfirmed)

    private fun conversa(
        id: String,
        rotulo: String,
        clientId: String? = null,
        bloqueada: Boolean = false,
    ): MessagingBindingEntity = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = bloqueada,
        lastSeenAt = 5_000L,
        automationSince = 10L,
        blocked = bloqueada,
    )

    private fun marcador(id: String, rotulo: String, clientId: String? = null): MessagingBindingEntity =
        MessagingBindingEntity(
            conversationId = id,
            displayLabel = rotulo,
            clientId = clientId,
            paused = true,
            lastSeenAt = 0L,
            blocked = true,
            pausedAt = 0L,
        )

    private fun daTela(
        contatos: List<ContatoCelular>,
        vararg marcas: Pair<ContatoCelular, MarcaContato>,
    ): ContatosEscolhas = runBlocking {
        val lista = reconhecerContatos(
            contatos,
            clientesDao.allClients(),
            clientesDao.allMessagingBindings(),
            truncado = false,
        )
        val colididas = chavesColididas(lista)
        val mapa = marcas.associate { (c, m) ->
            lista.first { it.contato.contactId == c.contactId && it.chave == c.chave }.chaveUi(colididas) to m
        }
        ContatosEscolhas(
            escolhas = escolhasValidas(lista, mapa),
            completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
        )
    }

    @Test(timeout = 30_000)
    fun `stripPhoneInvisibleAndControls removes line separators format marks supplementary tags and lone surrogates while keeping valid emoji and fast path`() {
        val clean = "+55 34 99123-4567"
        assertSame(clean, stripPhoneInvisibleAndControls(clean))

        val emoji = "\uD83D\uDE00"
        val cleanWithEmoji = "99999-1234 $emoji"
        assertSame(cleanWithEmoji, stripPhoneInvisibleAndControls(cleanWithEmoji))

        // \u2028 (Line Separator), \u2029 (Paragraph Separator), \u2061..\u2064 (Cf), ZWJ e controles C0/DEL/C1.
        assertEquals("+553499999-9999", stripPhoneInvisibleAndControls("+55\u202834\u202999999-9999"))
        assertEquals("+55 34 99999-9999", stripPhoneInvisibleAndControls("\u2061+55\u2062 34\u2063 99999\u2064-9999\u200D"))
        assertEquals("(34) 99999-9999", formatPhone("\u2028\u2061+55 34\u2029 99999-9999\u0007"))

        // Tags Unicode suplementares U+E0001 (0xDB40 0xDC01), U+E0020 (0xDB40 0xDC20) e U+E007F (0xDB40 0xDC7F).
        val tagStart = "\uDB40\uDC01"
        val tagSpace = "\uDB40\uDC20"
        val tagCancel = "\uDB40\uDC7F"
        assertEquals("+376 123 456", stripPhoneInvisibleAndControls("$tagStart+376$tagSpace 123 456$tagCancel"))
        assertEquals("+376 123 456", formatPhone("$tagStart+376 123 456$tagCancel"))
        assertEquals("", stripPhoneInvisibleAndControls("$tagStart$tagSpace$tagCancel"))

        // Surrogates soltos removidos sem corromper pares substitutos válidos adjacentes.
        assertEquals("AB", stripPhoneInvisibleAndControls("\uD800A\uDC00B\uD83D"))
        assertEquals("A${emoji}B", stripPhoneInvisibleAndControls("\uD800A\uD800${emoji}\uDC00B"))
        assertEquals("+55 34 99999-9999", limitClientPhone("\uD800\u2061$tagStart+55 34 99999-9999\u2028\uDC00"))

        // Bypasses de +55 sem DDD com \u2028, \u2061, tag suplementar ou surrogate solto continuam recusados.
        for (raw in listOf("+\u202855 99999-9999", "\u2061+55 99999-9999", "${tagStart}+55 99999-9999", "\uD800+55 99999-9999")) {
            assertFalse("deve recusar $raw", isValidClientPhone(raw))
            assertEquals("Com +55, coloque o DDD: por exemplo +55 34 99999-9999.", clientPhoneErrorText(raw))
            assertEquals("", phoneComparisonKey(raw))
        }
        assertFalse(isValidClientPhone("\u2061"))
        assertFalse(isValidClientPhone(tagStart))
        assertFalse(isValidClientPhone("\uD800"))

        // Contrato de stripInvisibleFormatMarks e phoneComparisonKey permanece inalterado.
        assertSame(clean, stripInvisibleFormatMarks(clean))
        assertEquals("0055991234567", phoneComparisonKey("0055 99123-4567"))
    }

    @Test(timeout = 30_000)
    fun `formatPhone preserves legacy 90 chars and 256 chars and truncates over 256 safely without splitting emoji across all fallbacks`() {
        val emoji = "\uD83D\uDE00"

        // Legado 0594: 90 chars preservados integralmente (teto é 256, nunca 64).
        val legacyPhone = "5511999999999 ou recado " + "1".repeat(66)
        assertEquals(90, legacyPhone.length)
        assertEquals(legacyPhone, formatPhone(legacyPhone))

        // Fronteira exata de 256 chars (incluindo emoji de 2 code units no fim) preservada integralmente.
        val atCap = "9".repeat(254) + emoji
        assertEquals(256, atCap.length)
        assertEquals(atCap, formatPhone(atCap))

        // Todos os 5 caminhos de fallback alcançáveis com emoji cruzando o limite 255..256 (total 257 chars):
        // 1) letras ou pausa/ramal
        val fallbackLetter = "ramal " + "1".repeat(249) + emoji
        assertEquals(257, fallbackLetter.length)
        val outLetter = formatPhone(fallbackLetter)
        assertEquals("ramal " + "1".repeat(249), outLetter)
        assertFalse(outLetter.last().isHighSurrogate())

        // 2) prefixo 00...
        val fallbackDoubleZero = "00376 " + "1".repeat(249) + emoji
        assertEquals(257, fallbackDoubleZero.length)
        val outDoubleZero = formatPhone(fallbackDoubleZero)
        assertEquals("00376 " + "1".repeat(249), outDoubleZero)
        assertFalse(outDoubleZero.last().isHighSurrogate())

        // 3) prefixo +... estrangeiro ou +55 inválido
        val fallbackPlus = "+376 " + "1".repeat(250) + emoji
        assertEquals(257, fallbackPlus.length)
        val outPlus = formatPhone(fallbackPlus)
        assertEquals("+376 " + "1".repeat(250), outPlus)
        assertFalse(outPlus.last().isHighSurrogate())

        // 4) 0800 / DDD inválido (11 dígitos começando com 0)
        val fallback0800 = "0800" + " ".repeat(244) + "1234567" + emoji
        assertEquals(257, fallback0800.length)
        val out0800 = formatPhone(fallback0800)
        assertEquals("0800" + " ".repeat(244) + "1234567", out0800)
        assertFalse(out0800.last().isHighSurrogate())

        // 5) else final (sequência longa de dígitos fora de 8..11)
        val fallbackDigits = "1".repeat(255) + emoji
        assertEquals(257, fallbackDigits.length)
        val outDigits = formatPhone(fallbackDigits)
        assertEquals("1".repeat(255), outDigits)
        assertFalse(outDigits.last().isHighSurrogate())
    }

    @Test(timeout = 30_000)
    fun `hasCompletePhoneKey covers 8 and 9 digit foreign phones with plus or 00 rejects short foreign and distinguishes Brazilian area code`() {
        // Estrangeiros de 9 dígitos úteis (Andorra) e 8 dígitos úteis com + e 00.
        assertTrue(hasCompletePhoneKey("+376 123 456"))
        assertTrue(hasCompletePhoneKey("00376 123 456"))
        assertTrue(hasCompletePhoneKey("+376 12345"))
        assertTrue(hasCompletePhoneKey("00376 12345"))
        assertTrue(hasCompletePhoneKey("+1 555 1234"))
        assertTrue(hasCompletePhoneKey("001 555 1234"))
        assertTrue(hasCompletePhoneKey("\u200E+376 123 456,12"))
        assertTrue(hasCompletePhoneKey("00 376 123 456;99"))

        // Estrangeiros com menos de 8 dígitos úteis (< MIN_PHONE_DIGITS).
        assertFalse(hasCompletePhoneKey("+376 1234"))
        assertFalse(hasCompletePhoneKey("00376 1234"))
        assertFalse(hasCompletePhoneKey("+1 234567"))
        assertFalse(hasCompletePhoneKey("001 234567"))
        assertFalse(hasCompletePhoneKey("+376 1234,9999"))

        // Brasileiros com DDD (>= 10 dígitos na chave de comparação).
        assertTrue(hasCompletePhoneKey("(34) 3212-4567"))
        assertTrue(hasCompletePhoneKey("(34) 99123-4567"))
        assertTrue(hasCompletePhoneKey("(34) 9123-4567"))
        assertTrue(hasCompletePhoneKey("+55 34 99123-4567"))
        assertTrue(hasCompletePhoneKey("0055 34 99123-4567"))
        assertTrue(hasCompletePhoneKey("015 34 99123-4567"))

        // Brasileiros sem DDD, inválidos e vazios.
        assertFalse(hasCompletePhoneKey("99123-4567"))
        assertFalse(hasCompletePhoneKey("3212-4567"))
        assertFalse(hasCompletePhoneKey("+55 99123-4567"))
        assertFalse(hasCompletePhoneKey(""))
        assertFalse(hasCompletePhoneKey("   "))
        assertFalse(hasCompletePhoneKey("sem numero"))
    }

    @Test(timeout = 30_000)
    fun `ContatosLeitor treats 8 and 9 digit foreign phones as complete in temDdd mesmoTelefoneSemDuvidaDeDdd and TelefonesVistos`() {
        val andorraPlus = num("+376 123 456")
        val andorraZero = num("00376 123 456")
        val andorraOutro = num("+376 123 457")
        val andorra8Plus = num("+376 12345")
        val andorra8Zero = num("00376 12345")
        val curtoPlus = num("+1 234567")
        val curtoZero = num("001 234567")

        assertTrue(andorraPlus.temDdd())
        assertTrue(andorraZero.temDdd())
        assertTrue(andorra8Plus.temDdd())
        assertTrue(andorra8Zero.temDdd())
        assertFalse(curtoPlus.temDdd())
        assertFalse(curtoZero.temDdd())

        assertTrue(phonesMatchForComparison("+376 123 456", "00376 123 456"))
        assertTrue(mesmoTelefoneSemDuvidaDeDdd(andorraPlus, andorraZero))
        assertTrue(mesmoTelefoneSemDuvidaDeDdd(andorraZero, andorraPlus))
        assertTrue(mesmoTelefoneSemDuvidaDeDdd(andorra8Plus, andorra8Zero))
        assertFalse(mesmoTelefoneSemDuvidaDeDdd(andorraPlus, andorraOutro))
        assertFalse(mesmoTelefoneSemDuvidaDeDdd(curtoPlus, curtoZero))

        val vistosPlus = TelefonesVistos().apply { adicionar(andorraPlus) }
        assertTrue(vistosPlus.contem(andorraZero))
        assertTrue(vistosPlus.contem(num("+376123456")))
        assertFalse(vistosPlus.contem(andorraOutro))

        val vistosZero = TelefonesVistos().apply { adicionar(andorraZero) }
        assertTrue(vistosZero.contem(andorraPlus))
        assertFalse(vistosZero.contem(andorraOutro))

        // Número misto (local sem DDD + normalizado estrangeiro de 9 dígitos) não dá falso positivo em brasileiro com DDD.
        val mistoAndorra = num("99877-1203", "+376123456")
        assertTrue(mistoAndorra.temDdd())
        val vistosMisto = TelefonesVistos().apply { adicionar(mistoAndorra) }
        assertTrue(vistosMisto.contem(andorraZero))
        assertFalse(vistosMisto.contem(num("(11) 99877-1203")))
    }

    @Test(timeout = 30_000)
    fun `ContatosReconhecimento matches short foreign phones in saoMesmaPessoa ProcuraPorTelefone and ProcuraPorRotuloDeTelefone`() {
        val cPlus = contato(1L, "k-plus", "Marc", num("+376 123 456"))
        val cZero = contato(2L, "k-zero", "Marc", num("00376 123 456"))
        val c8Plus = contato(3L, "k-8p", "Pau", num("+376 12345"))
        val c8Zero = contato(4L, "k-8z", "Pau", num("00376 12345"))
        val cCurtoPlus = contato(5L, "k-cp", "Curto", num("+1 234567"))
        val cCurtoZero = contato(6L, "k-cz", "Curto", num("001 234567"))

        assertTrue(saoMesmaPessoa(listOf(cPlus, cZero)))
        assertTrue(saoMesmaPessoa(listOf(c8Plus, c8Zero)))
        assertFalse(saoMesmaPessoa(listOf(cCurtoPlus, cCurtoZero)))

        // ProcuraPorTelefone: cliente salvo com +376 é reconhecido por contato 00376 e vice-versa.
        val cliPlus = cliente("cli-plus", "Marc Cliente", "+376 123 456")
        val cliZero = cliente("cli-zero", "Pau Cliente", "00376 12345")
        val porTel = reconhecerContatos(
            contatos = listOf(cZero, c8Plus),
            clientes = listOf(cliPlus, cliZero),
            conversas = emptyList(),
            truncado = false,
        )
        assertEquals(Reconhecimento.JaECliente("cli-plus"), porTel[0].reconhecimento)
        assertEquals(Reconhecimento.JaECliente("cli-zero"), porTel[1].reconhecimento)

        // ProcuraPorRotuloDeTelefone: conversa com rótulo +376 casa com contato 00376 (e vice-versa).
        val cliSemTel1 = cliente("cli-wa-1", "Marc Sem Tel", "")
        val cliSemTel2 = cliente("cli-wa-2", "Pau Sem Tel", "")
        val convPlus = conversa("wa:andorra-1", "+376 123 456", clientId = "cli-wa-1")
        val convZero = conversa("wa:andorra-2", "00376 12345", clientId = "cli-wa-2")
        val porRotulo = reconhecerContatos(
            contatos = listOf(cZero, c8Plus),
            clientes = listOf(cliSemTel1, cliSemTel2),
            conversas = listOf(convPlus, convZero),
            truncado = false,
        )
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("cli-wa-1"), porRotulo[0].reconhecimento)
        assertEquals("wa:andorra-1", porRotulo[0].conversaId)
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("cli-wa-2"), porRotulo[1].reconhecimento)
        assertEquals("wa:andorra-2", porRotulo[1].conversaId)

        // Conflito em outroContatoComMesmoNumero: outro contato com nome diferente e +376 123 456 derruba a prova pelo rótulo.
        val outroNome = contato(7L, "k-outro", "Outro Andorra", num("+376 123 456"))
        val comConflito = reconhecerContatos(
            contatos = listOf(cZero, outroNome),
            clientes = listOf(cliSemTel1),
            conversas = listOf(convPlus),
            truncado = false,
        )
        assertEquals(Reconhecimento.Livre, comConflito[0].reconhecimento)
        assertEquals(Reconhecimento.Livre, comConflito[1].reconhecimento)
    }

    @Test(timeout = 30_000)
    fun `ContatosImportacao matches short foreign phones in bloquear virarCliente and anotarOutrosQueEscreveram`() = runBlocking {
        // 1. bloquear: contato 00376 123 456 alcança e bloqueia conversa real com rótulo +376 123 456.
        dao.saveMessagingBinding(conversa("wa:andorra-bloq", "+376 123 456"))
        val marc = contato(1L, "k-marc", "Marc Bloquear", num("00376 123 456"))
        fonte.leitura = LeituraContatos.Lidos(listOf(marc), truncado = false)
        val recBloq = (importacao.gravar(daTela(listOf(marc), marc to MarcaContato(TipoEscolha.BLOQUEAR))) as ResultadoGravacao.Gravado).recibo
        assertEquals(listOf(LinhaImportacao.Bloqueado("Marc Bloquear", jaEstava = false)), recBloq.linhas)
        assertTrue(dao.messagingBinding("wa:andorra-bloq")!!.blocked)

        // 2. virarCliente: conversa bloqueada com rótulo +376 123 456 impede virarCliente do contato 00376 123 456.
        val joan = contato(2L, "k-joan", "Joan Cliente", num("00376 123 456"))
        fonte.leitura = LeituraContatos.Lidos(listOf(joan), truncado = false)
        val recPuladoBloq = (importacao.gravar(daTela(listOf(joan), joan to MarcaContato(TipoEscolha.CLIENTE))) as ResultadoGravacao.Gravado).recibo
        assertEquals(listOf(LinhaImportacao.Pulado("Joan Cliente", MotivoPulo.CONVERSA_BLOQUEADA)), recPuladoBloq.linhas)
        assertTrue(clientesDao.allClients().isEmpty())

        // 3. conflito nos marcados (Cliente +376 123 789 vs Bloquear 00376 123 789): Cliente vence e conversa pelo rótulo não é bloqueada.
        dao.saveMessagingBinding(conversa("wa:andorra-conflito", "+376 123 789"))
        val cliAndorra = contato(3L, "k-cli-a", "Laia Cliente", num("+376 123 789"))
        val bloqAndorra = contato(4L, "k-bloq-a", "Oriol Bloquear", num("00376 123 789"))
        val agendaConflito = listOf(cliAndorra, bloqAndorra)
        fonte.leitura = LeituraContatos.Lidos(agendaConflito, truncado = false)
        val recConflito = (
            importacao.gravar(
                daTela(
                    agendaConflito,
                    cliAndorra to MarcaContato(TipoEscolha.CLIENTE),
                    bloqAndorra to MarcaContato(TipoEscolha.BLOQUEAR),
                ),
            ) as ResultadoGravacao.Gravado
            ).recibo
        assertTrue(recConflito.linhas.any { it is LinhaImportacao.ClienteNovo && it.nome == "Laia Cliente" })
        assertTrue(recConflito.linhas.any { it == LinhaImportacao.Pulado("Oriol Bloquear", MotivoPulo.JA_E_CLIENTE) })
        assertFalse(dao.messagingBinding("wa:andorra-conflito")!!.blocked)

        // 4. anotarOutrosQueEscreveram: bloquear contato +376 12345 anota outro contato 00376 12345 com conversa aberta (e inverso).
        dao.saveMessagingBinding(conversa("wa:aberto-00", "Pau Aberto"))
        dao.saveMessagingBinding(conversa("wa:aberto-plus", "Nuria Aberta"))
        val bloqPlus = contato(5L, "k-bp", "Biel Bloqueado", num("+376 12345"))
        val abertoZero = contato(6L, "k-az", "Pau Aberto", num("00376 12345"))
        val bloqZero = contato(7L, "k-bz", "Sergi Bloqueado", num("00376 54321"))
        val abertoPlus = contato(8L, "k-ap", "Nuria Aberta", num("+376 54321"))
        val agendaOutros = listOf(bloqPlus, abertoZero, bloqZero, abertoPlus)
        fonte.leitura = LeituraContatos.Lidos(agendaOutros, truncado = false)
        val recOutros = (
            importacao.gravar(
                daTela(
                    agendaOutros,
                    bloqPlus to MarcaContato(TipoEscolha.BLOQUEAR),
                    bloqZero to MarcaContato(TipoEscolha.BLOQUEAR),
                ),
            ) as ResultadoGravacao.Gravado
            ).recibo
        val porNome = recOutros.linhas.filterIsInstance<LinhaImportacao.Bloqueado>().associateBy { it.nome }
        assertEquals(listOf("Pau Aberto"), porNome.getValue("Biel Bloqueado").outrosQueEscreveram)
        assertEquals(listOf("Nuria Aberta"), porNome.getValue("Sergi Bloqueado").outrosQueEscreveram)
    }

    @Test(timeout = 30_000)
    fun `ContatosRenomeSync matches short foreign phones via comTelefone and ignores foreign under 8 digits`() = runBlocking {
        // Clientes manuais (sem chaveHash) com telefone estrangeiro curto: o marcador deve achar o contato pelo telefone.
        dao.saveClient(cliente("c-andorra-plus", "Marc Andorra", "+376 123 456"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-andorra-plus"), "Marc Velho", clientId = "c-andorra-plus"))

        dao.saveClient(cliente("c-andorra-zero", "Laia Andorra", "00376 123 789"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-andorra-zero"), "Laia Velha", clientId = "c-andorra-zero"))

        // Estrangeiro com menos de 8 dígitos úteis (< MIN_PHONE_DIGITS) nunca casa pelo telefone.
        dao.saveClient(cliente("c-curto", "Curto", "+1 234567"))
        dao.saveMessagingBinding(marcador(preBlockId("cliente:c-curto"), "Curto Velho", clientId = "c-curto"))

        val agenda = LeituraContatos.Lidos(
            listOf(
                contato(1L, "k-marc", "Marc Novo", num("00376 123 456")),
                contato(2L, "k-laia", "Laia Nova", num("+376 123 789")),
                contato(3L, "k-curto", "Curto Novo", num("001 234567")),
            ),
            truncado = false,
        )

        val resultado = ContatosRenomeSync(db, FonteFalsa(agenda), temPermissao = { true }).sincronizar()
        assertEquals(ResultadoRenomeSync.Concluido(clientesAtualizados = 0, marcadoresAtualizados = 2), resultado)
        assertEquals("Marc Novo", dao.messagingBinding(preBlockId("cliente:c-andorra-plus"))!!.displayLabel)
        assertEquals("Laia Nova", dao.messagingBinding(preBlockId("cliente:c-andorra-zero"))!!.displayLabel)
        assertEquals("Curto Velho", dao.messagingBinding(preBlockId("cliente:c-curto"))!!.displayLabel)
        assertNull(dao.messagingBinding(preBlockId("k-curto")))
    }

    @Test(timeout = 30_000)
    fun `normalizeSearchText IndiceBuscaContatos and filterClients handle unicode spaces and treat invisible queries as empty`() {
        val unicodeSpaceQueries = listOf(
            "André\u2009Souza",
            "André\u2003Souza",
            "André\u3000Souza",
            "André\u205FSouza",
            "André\u1680Souza",
            "André\u2000\u200ASouza",
            "\u2009André\u2028Souza\u2029",
        )
        for (q in unicodeSpaceQueries) {
            assertEquals("deve normalizar espaços Unicode em $q", "andre souza", normalizeSearchText(q))
        }
        assertEquals("joao paulo", normalizeSearchText("João\u2003Paulo"))
        assertEquals("JP", nameInitials("João\u2009Paulo"))
        assertEquals("AS", nameInitials("André\u3000Souza"))

        val emptyLikeQueries = listOf(
            "\u00A0",
            "\u200B",
            "\u200E",
            "\u2009",
            "\u2003",
            "\u3000",
            "\u205F",
            "\u1680",
            "\u2028\u2029",
            "\u00A0\u200B\u200E\u2009",
        )
        for (q in emptyLikeQueries) {
            assertEquals("busca invisível ou espaço Unicode deve normalizar para vazio", "", normalizeSearchText(q))
        }

        val andre = contato(1L, "k-andre", "André Souza", num("(34) 99811-2020"))
        val joao = contato(2L, "k-joao", "João Paulo", num("(34) 99123-4567"))
        val reconhecidos = reconhecerContatos(listOf(andre, joao), emptyList(), emptyList(), truncado = false)
        val indice = IndiceBuscaContatos(reconhecidos)

        for (q in unicodeSpaceQueries) {
            assertEquals(listOf("k-andre"), indice.buscar(q).map { it.chave })
            assertEquals(listOf("k-andre"), buscarContatos(reconhecidos, q).map { it.chave })
        }
        assertEquals(listOf("k-joao"), indice.buscar("João\u2003Paulo").map { it.chave })
        assertEquals(listOf("k-joao"), indice.buscar("Joao\u2009Paulo").map { it.chave })

        for (q in emptyLikeQueries) {
            assertEquals(listOf("k-andre", "k-joao"), indice.buscar(q).map { it.chave })
            assertEquals(listOf("k-andre", "k-joao"), buscarContatos(reconhecidos, q).map { it.chave })
        }

        val clients = listOf(
            cliente("c-andre", "André Souza", "(34) 99811-2020"),
            cliente("c-joao", "João Paulo", "(34) 99123-4567"),
        )
        for (q in unicodeSpaceQueries) {
            assertEquals(listOf("c-andre"), filterClients(clients, q).map { it.id })
        }
        for (q in emptyLikeQueries) {
            assertEquals(listOf("c-andre", "c-joao"), filterClients(clients, q).map { it.id })
        }
    }
}
