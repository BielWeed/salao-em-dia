package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.FiltroClientes
import com.barberflow.app.clientesconversas.montarClientes
import com.barberflow.app.conversas.safeClientName
import com.barberflow.app.conversas.safeContactName
import com.barberflow.app.conversas.safeConversationName
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.sanitizeClientDisplayNameOrNull
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.103-contatos-renome-sync-marker-chavehash:
 * - Bug 1: marcador ligado a cliente trazido dos contatos usa `chaveOrigem` (`OrigemCliente.Contatos.chaveHash`)
 *   e NUNCA cai no fallback por telefone quando o cliente já tem `chaveOrigem`, evitando que mover o telefone de A
 *   para B faça o bloqueio de A passar a bloquear B;
 * - Bug 2: nomes só de ZWJ (`\u200D`), fillers invisíveis (`\u3164`, `\u2800`) ou seletores de variação (`\uFE0F`)
 *   são rejeitados em `isMatchableLabel`, `nomeParaOrigem`, `AndroidContatosFonte` e `ContatosImportacao`;
 * - Probe unificado `isReadableDisplayName`: compartilhado entre `ConversasPresentation`, `ClientesModelo` e
 *   `MessagingSettings`, preservando emojis válidos com ZWJ, `\uFE0F` e keycap `\u20E3`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class ContatosRenomeChaveAndZwj05103Test {
    private lateinit var db: AppDatabase
    private var sequencia = 0
    private val agoraMs = 1_766_232_000_000L
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")

    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        override suspend fun ler(): LeituraContatos = leitura
    }

    @Before
    fun setUp() {
        ContatosProviderFalso.zerar()
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
        sequencia = 0
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
    }

    @After
    fun tearDown() {
        ContatosProviderFalso.zerar()
        db.close()
    }

    private fun num(texto: String, normalizado: String? = null, tipo: Int = Phone.TYPE_MOBILE) =
        NumeroContato(texto, normalizado, tipo, null)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: String): ContatoCelular =
        ContatoCelular(id, chave, nome, numeros.map { num(it) })

    private fun lidos(vararg contatos: ContatoCelular, truncado: Boolean = false): LeituraContatos.Lidos =
        LeituraContatos.Lidos(contatos.toList(), truncado)

    private fun trazido(
        id: String,
        nome: String,
        telefone: String,
        nomeNoWhatsApp: String?,
        apelido: String? = null,
        chave: String? = null,
    ): ClientEntity = ClientEntity(
        id = id,
        name = nome,
        phone = telefone,
        source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp, apelido, chave?.let(::preBlockId))),
        nameConfirmed = true,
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

    private fun linha(
        id: Long,
        lookup: String?,
        nome: String?,
        numero: String?,
    ): Map<String, Any?> = mapOf(
        Phone.CONTACT_ID to id,
        Phone.LOOKUP_KEY to lookup,
        Phone.DISPLAY_NAME_PRIMARY to nome,
        Phone.NUMBER to numero,
        Phone.NORMALIZED_NUMBER to null,
        Phone.TYPE to Phone.TYPE_MOBILE,
        Phone.LABEL to null,
    )

    private suspend fun sincronizar(leitura: LeituraContatos): ResultadoRenomeSync.Concluido =
        ContatosRenomeSync(db, FonteFalsa(leitura), temPermissao = { true })
            .sincronizar() as ResultadoRenomeSync.Concluido

    private suspend fun daTela(
        contatos: List<ContatoCelular>,
        vararg marcas: Pair<ContatoCelular, MarcaContato>,
    ): ContatosEscolhas {
        val lista = reconhecerContatos(contatos, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        val colididas = chavesColididas(lista)
        val mapa = marcas.associate { (c, m) ->
            lista.first { it.contato.contactId == c.contactId && it.chave == c.chave }.chaveUi(colididas) to m
        }
        return ContatosEscolhas(
            escolhas = escolhasValidas(lista, mapa),
            completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
        )
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Bug 1: ContatosRenomeSync — marcador ligado a cliente com chaveOrigem nunca cai no fallback por telefone
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `phone moved from A to B with A still in agenda keeps or renames A and never turns marker into B`() = runBlocking {
        // Caso 1: Ana mantém o nome em outro número e Bia recebeu o número antigo da Ana.
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99111-0001", nomeNoWhatsApp = "Ana", chave = "k-ana"))
        val idMarcadorAna = preBlockId("cliente:c-ana")
        dao.saveMessagingBinding(marcador(idMarcadorAna, "Ana", clientId = "c-ana"))

        val rMantem = sincronizar(
            lidos(
                contato(1L, "k-ana", "Ana", "(34) 99999-0000"),
                contato(2L, "k-bia", "Bia", "(34) 99111-0001"),
            ),
        )
        assertEquals(0, rMantem.clientesAtualizados)
        assertEquals(0, rMantem.marcadoresAtualizados)
        assertEquals("Ana", dao.messagingBinding(idMarcadorAna)!!.displayLabel)
        assertTrue(dao.messagingBinding(idMarcadorAna)!!.blocked)

        // Caso 2: Ana é renomeada para "Ana Paula" em outro número, Bia está com o número antigo da Ana e
        // uma terceira pessoa (outro número) ainda se chama "Ana" (achadoPorChave usa outroComMesmoNumeroUsaNome).
        val leituraRenome = lidos(
            contato(1L, "k-ana", "Ana Paula", "(34) 99999-0000"),
            contato(2L, "k-bia", "Bia", "(34) 99111-0001"),
            contato(3L, "k-outra-ana", "Ana", "(34) 98888-7777"),
        )
        val rRenome = sincronizar(leituraRenome)
        assertEquals(1, rRenome.clientesAtualizados)
        assertEquals(1, rRenome.marcadoresAtualizados)
        val origemAna = decodeOrigem(dao.client("c-ana")!!.source) as OrigemCliente.Contatos
        assertEquals("Ana Paula", origemAna.nomeNoWhatsApp)
        assertEquals("Ana", origemAna.apelido)
        val marcadorAtualizado = requireNotNull(dao.messagingBinding(idMarcadorAna))
        assertEquals("Ana Paula", marcadorAtualizado.displayLabel)
        assertTrue(marcadorAtualizado.blocked)
        assertNull(dao.messagingBinding(preBlockId("k-bia")))

        // Idempotência: repetir não altera nada.
        val rRepetido = sincronizar(leituraRenome)
        assertEquals(0, rRepetido.clientesAtualizados)
        assertEquals(0, rRepetido.marcadoresAtualizados)
        assertEquals("Ana Paula", dao.messagingBinding(idMarcadorAna)!!.displayLabel)
    }

    @Test(timeout = 30_000)
    fun `phone moved from deleted or phoneless A to B keeps marker as Ana and never blocks B`() = runBlocking {
        // Ana foi apagada ou ficou sem número (ausente da leitura); Bia assumiu (34) 99111-0001.
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99111-0001", nomeNoWhatsApp = "Ana", chave = "k-ana"))
        val idPorCliente = preBlockId("cliente:c-ana")
        val idChaveVelha = preBlockId("k-ana-antiga")
        dao.saveMessagingBinding(marcador(idPorCliente, "Ana", clientId = "c-ana"))
        dao.saveMessagingBinding(marcador(idChaveVelha, "Ana", clientId = "c-ana"))

        val r = sincronizar(lidos(contato(2L, "k-bia", "Bia", "(34) 99111-0001")))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Ana", dao.messagingBinding(idPorCliente)!!.displayLabel)
        assertEquals("Ana", dao.messagingBinding(idChaveVelha)!!.displayLabel)
        assertNull("marcador nunca pode migrar para a chave de Bia", dao.messagingBinding(preBlockId("k-bia")))
    }

    @Test(timeout = 30_000)
    fun `collided chaveOrigem never falls back to client phone`() = runBlocking {
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99111-0001", nomeNoWhatsApp = "Ana", chave = "k-dup"))
        val idMarcadorAna = preBlockId("cliente:c-ana")
        dao.saveMessagingBinding(marcador(idMarcadorAna, "Ana", clientId = "c-ana"))

        val r = sincronizar(
            lidos(
                contato(1L, "k-dup", "Ana Nova", "(34) 99999-0001"),
                contato(2L, "k-dup", "Bruno", "(34) 99999-0002"),
                contato(3L, "k-bia", "Bia", "(34) 99111-0001"),
            ),
        )

        assertEquals(0, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Ana", dao.messagingBinding(idMarcadorAna)!!.displayLabel)
        assertNull(dao.messagingBinding(preBlockId("k-bia")))
    }

    @Test(timeout = 30_000)
    fun `chaveOrigem still guards duplicate same-phone contact and manual client preserves phone fallback`() = runBlocking {
        // Quando outro contato com o MESMO número de Ana ainda usa "Ana", outroComMesmoNumeroUsaNome segura o marcador.
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99111-0001", nomeNoWhatsApp = "Ana", chave = "k-ana"))
        val idMarcadorAna = preBlockId("cliente:c-ana")
        dao.saveMessagingBinding(marcador(idMarcadorAna, "Ana", clientId = "c-ana"))

        // Cliente manual (sem chaveOrigem) preserva fallback por telefone quando lista não foi cortada.
        dao.saveClient(ClientEntity("c-manual", "Marcos", "(34) 99222-0002", source = null, nameConfirmed = true))
        val idMarcadorManual = preBlockId("cliente:c-manual")
        dao.saveMessagingBinding(marcador(idMarcadorManual, "Marcos", clientId = "c-manual"))

        val r = sincronizar(
            lidos(
                contato(1L, "k-ana", "Ana Paula", "(34) 99111-0001"),
                contato(2L, "k-ana-dup", "Ana", "+55 34 99111-0001"),
                contato(3L, "k-marcos", "Marcos Silva", "(34) 99222-0002"),
            ),
        )

        assertEquals(1, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        assertEquals("Ana", dao.messagingBinding(idMarcadorAna)!!.displayLabel)
        assertEquals("Marcos Silva", dao.messagingBinding(idMarcadorManual)!!.displayLabel)
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Bug 2 + Probe unificado: NomeWhatsApp, ContatosLeitor, ContatosImportacao, MessagingSettings,
    // ClientesModelo e ConversasPresentation
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `isMatchableLabel, nomeParaOrigem and readable probes reject invisible fillers and preserve valid emojis`() {
        val invisiveis = listOf(
            "\u200D",
            " \u200D ",
            "\u3164",
            "\u2800",
            "\uFE0F",
            "\uFE0E\u20E3",
            "\u200D\u3164\u2800\uFE0F",
        )
        for (invalido in invisiveis) {
            assertFalse("isReadableContactName deve rejeitar '$invalido'", isReadableContactName(invalido))
            assertFalse("isReadableDisplayName deve rejeitar '$invalido'", isReadableDisplayName(invalido))
            assertFalse("isMatchableLabel deve rejeitar '$invalido'", isMatchableLabel(invalido))
            assertNull("nomeParaOrigem deve rejeitar '$invalido'", nomeParaOrigem(invalido))
        }

        // Prefixos mascarados por ZWJ/fillers não enganam isMatchableLabel nem isReadableDisplayName.
        val rotulosMascarados = listOf(
            "\u200D~Thiago",
            "\u3164~Thiago",
            "Con\u3164versa",
            "\u2800Conversa",
            "+55\u316434 99877-1203",
            "\u200D(34) 99811-2020",
        )
        for (mascarado in rotulosMascarados) {
            assertFalse("isMatchableLabel deve rejeitar '$mascarado'", isMatchableLabel(mascarado))
        }
        assertFalse(isReadableDisplayName("w\u3164a:123"))
        assertFalse(isReadableDisplayName("\u200Dwa:123"))
        assertFalse(isReadableDisplayName("\u2800WA:abc"))
        assertFalse(isReadableDisplayName("\uFE0Fwa:123"))

        // Truncamento em 120 chars que deixa só filler invisível vira null em nomeParaOrigem.
        assertNull(nomeParaOrigem("\u3164".repeat(120) + "Ana"))
        assertNull(nomeParaOrigem("\u200D".repeat(120) + "Ana"))

        // Compatibilidade 0.5.90: legado com \u200B antes de 118 letras continua preservado em encodeOrigem.
        val legado118 = "\u200B\u200B" + "C".repeat(118)
        assertEquals(legado118, nomeParaOrigem(legado118))

        // Nomes válidos com ZWJ, seletor de variação e keycap continuam legíveis e intactos.
        val validos = listOf(
            "Ana \uD83D\uDC69\u200D\uD83D\uDCBB",
            "Ana \u2702\uFE0F",
            "Combo 1\uFE0F\u20E3",
        )
        for (valido in validos) {
            assertTrue("isReadableContactName deve aceitar '$valido'", isReadableContactName(valido))
            assertTrue("isReadableDisplayName deve aceitar '$valido'", isReadableDisplayName(valido))
            assertTrue("isMatchableLabel deve aceitar '$valido'", isMatchableLabel(valido))
            assertEquals(valido, nomeParaOrigem(valido))
        }
    }

    @Test(timeout = 30_000)
    fun `AndroidContatosFonte ignores filler-only names, falls back to phone and preserves valid emojis`() = runBlocking {
        ContatosProviderFalso.linhas = listOf(
            // Contato 1: primeira linha só ZWJ, segunda linha com nome real -> nome real vence.
            linha(1L, "k-ana", "\u200D", "(34) 99111-0001"),
            linha(1L, "k-ana", "Ana Silva", "(34) 99111-0002"),
            // Contatos 2..5: apenas ZWJ/fillers/FE0F -> caem para o telefone.
            linha(2L, "k-zwj", "\u200D", "(34) 99222-0001"),
            linha(3L, "k-hangul", "\u3164", "(34) 99222-0002"),
            linha(4L, "k-braille", "\u2800", "(34) 99222-0003"),
            linha(5L, "k-fe0f", "\uFE0F", "(34) 99222-0004"),
            // Contatos 6..8: emojis válidos preservados.
            linha(6L, "k-dev", "Ana \uD83D\uDC69\u200D\uD83D\uDCBB", "(34) 99333-0001"),
            linha(7L, "k-tesoura", "Ana \u2702\uFE0F", "(34) 99333-0002"),
            linha(8L, "k-combo", "Combo 1\uFE0F\u20E3", "(34) 99333-0003"),
        )

        val leitor = AndroidContatosFonte(ApplicationProvider.getApplicationContext<Context>().contentResolver)
        val porChave = (leitor.ler() as LeituraContatos.Lidos).contatos.associateBy { it.chave }

        assertEquals("Ana Silva", porChave.getValue("k-ana").nome)
        assertEquals("(34) 99222-0001", porChave.getValue("k-zwj").nome)
        assertEquals("(34) 99222-0002", porChave.getValue("k-hangul").nome)
        assertEquals("(34) 99222-0003", porChave.getValue("k-braille").nome)
        assertEquals("(34) 99222-0004", porChave.getValue("k-fe0f").nome)
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", porChave.getValue("k-dev").nome)
        assertEquals("Ana \u2702\uFE0F", porChave.getValue("k-tesoura").nome)
        assertEquals("Combo 1\uFE0F\u20E3", porChave.getValue("k-combo").nome)
    }

    @Test(timeout = 30_000)
    fun `ContatosImportacao falls back to phone for CLIENTE and skips with NOME_NAO_SERVE for BLOQUEAR on invisible names`() = runBlocking {
        // Parte 1: CLIENTE com nomes só-invisíveis ou truncados para invisível cai no telefone e não grava nomeNoWhatsApp.
        val cZwjCli = contato(1L, "k-zwj-cli", "\u200D", "(34) 99100-0001")
        val cHangulCli = contato(2L, "k-hangul-cli", "\u3164", "(34) 99100-0002")
        val cBrailleCli = contato(3L, "k-braille-cli", "\u2800", "(34) 99100-0003")
        val cFe0fCli = contato(4L, "k-fe0f-cli", "\uFE0F", "(34) 99100-0004")
        val cTruncCli = contato(5L, "k-trunc-cli", "\u3164".repeat(120) + "Ana", "(34) 99100-0005")
        val cEmojiCli = contato(6L, "k-emoji-cli", "Ana \uD83D\uDC69\u200D\uD83D\uDCBB", "(34) 99300-0001")

        val agendaCli = listOf(cZwjCli, cHangulCli, cBrailleCli, cFe0fCli, cTruncCli, cEmojiCli)
        val fonteCli = FonteFalsa(LeituraContatos.Lidos(agendaCli, truncado = false))
        val importacaoCli = ContatosImportacao(db, fonteCli, agora = { agoraMs }, novoId = { "cli-${++sequencia}" })
        val escolhasCli = daTela(
            agendaCli,
            cZwjCli to MarcaContato(TipoEscolha.CLIENTE),
            cHangulCli to MarcaContato(TipoEscolha.CLIENTE),
            cBrailleCli to MarcaContato(TipoEscolha.CLIENTE),
            cFe0fCli to MarcaContato(TipoEscolha.CLIENTE),
            cTruncCli to MarcaContato(TipoEscolha.CLIENTE),
            cEmojiCli to MarcaContato(TipoEscolha.CLIENTE),
        )
        assertEquals(6, escolhasCli.escolhas.size)
        val reciboCli = (importacaoCli.gravar(escolhasCli) as ResultadoGravacao.Gravado).recibo
        assertEquals(6, reciboCli.clientesNovos)

        val clientesSalvos = clientes.allClients().associateBy { it.phone }
        val telefonesInvisiveis = listOf(
            "(34) 99100-0001",
            "(34) 99100-0002",
            "(34) 99100-0003",
            "(34) 99100-0004",
            "(34) 99100-0005",
        )
        for (tel in telefonesInvisiveis) {
            val salvo = clientesSalvos.getValue(tel)
            assertEquals("nome invisível deve cair no telefone", tel, salvo.name)
            val origem = decodeOrigem(salvo.source) as OrigemCliente.Contatos
            assertNull("nomeNoWhatsApp deve ser nulo para '$tel'", origem.nomeNoWhatsApp)
            assertNotNull("chaveHash continua gravada", origem.chaveHash)
        }
        val salvoEmoji = clientesSalvos.getValue("(34) 99300-0001")
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", salvoEmoji.name)
        val origemEmoji = decodeOrigem(salvoEmoji.source) as OrigemCliente.Contatos
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", origemEmoji.nomeNoWhatsApp)

        // Parte 2: BLOQUEAR com nomes só-invisíveis ou truncados para invisível pula com NOME_NAO_SERVE; emoji válido bloqueia.
        val cZwjBloq = contato(11L, "k-zwj-bloq", "\u200D", "(34) 99200-0001")
        val cHangulBloq = contato(12L, "k-hangul-bloq", "\u3164", "(34) 99200-0002")
        val cBrailleBloq = contato(13L, "k-braille-bloq", "\u2800", "(34) 99200-0003")
        val cFe0fBloq = contato(14L, "k-fe0f-bloq", "\uFE0F", "(34) 99200-0004")
        val cTruncBloq = contato(15L, "k-trunc-bloq", "\u3164".repeat(120) + "Ana", "(34) 99200-0005")
        val cEmojiBloq = contato(16L, "k-emoji-bloq", "Combo 1\uFE0F\u20E3", "(34) 99300-0002")

        val agendaBloq = listOf(cZwjBloq, cHangulBloq, cBrailleBloq, cFe0fBloq, cTruncBloq, cEmojiBloq)
        val fonteBloq = FonteFalsa(LeituraContatos.Lidos(agendaBloq, truncado = false))
        val importacaoBloq = ContatosImportacao(db, fonteBloq, agora = { agoraMs }, novoId = { "cli-${++sequencia}" })
        val escolhasBloq = daTela(
            agendaBloq,
            cZwjBloq to MarcaContato(TipoEscolha.BLOQUEAR),
            cHangulBloq to MarcaContato(TipoEscolha.BLOQUEAR),
            cBrailleBloq to MarcaContato(TipoEscolha.BLOQUEAR),
            cFe0fBloq to MarcaContato(TipoEscolha.BLOQUEAR),
            cTruncBloq to MarcaContato(TipoEscolha.BLOQUEAR),
            cEmojiBloq to MarcaContato(TipoEscolha.BLOQUEAR),
        )
        assertEquals(6, escolhasBloq.escolhas.size)
        val reciboBloq = (importacaoBloq.gravar(escolhasBloq) as ResultadoGravacao.Gravado).recibo

        val pulados = reciboBloq.linhas.filterIsInstance<LinhaImportacao.Pulado>()
        assertEquals(5, pulados.size)
        assertTrue(pulados.all { it.motivo == MotivoPulo.NOME_NAO_SERVE })
        for (chave in listOf("k-zwj-bloq", "k-hangul-bloq", "k-braille-bloq", "k-fe0f-bloq", "k-trunc-bloq")) {
            assertNull("não deve criar marcador para $chave", dao.messagingBinding(preBlockId(chave)))
        }
        val marcadorEmoji = requireNotNull(dao.messagingBinding(preBlockId("k-emoji-bloq")))
        assertEquals("Combo 1\uFE0F\u20E3", marcadorEmoji.displayLabel)
    }

    @Test(timeout = 30_000)
    fun `unified display name probe works consistently across MessagingSettings, ClientesModelo and ConversasPresentation`() {
        val rejeitados = listOf(
            "\u200D",
            "\u3164",
            "\u2800",
            "\uFE0F",
            "w\u3164a:123",
        )
        val validos = listOf(
            "Ana \uD83D\uDC69\u200D\uD83D\uDCBB",
            "Ana \u2702\uFE0F",
            "Combo 1\uFE0F\u20E3",
        )

        // 1) MessagingSettings.sanitizeClientDisplayNameOrNull (incluindo truncamento em 120 chars)
        for (invalido in rejeitados) {
            assertNull("sanitizeClientDisplayNameOrNull deve rejeitar '$invalido'", sanitizeClientDisplayNameOrNull(invalido))
        }
        assertNull(sanitizeClientDisplayNameOrNull("\u3164".repeat(120) + "Ana"))
        assertNull(sanitizeClientDisplayNameOrNull("\u200D".repeat(120) + "Ana"))
        for (valido in validos) {
            assertEquals(valido, sanitizeClientDisplayNameOrNull(valido))
        }

        // 2) ClientesModelo.montarClientes (sanitizarNomeCliente)
        val clientesRejeitados = rejeitados.mapIndexed { i, nome ->
            ClientEntity("c-rej-$i", nome, "(34) 99400-000$i", source = null, nameConfirmed = true)
        }
        val clientesValidos = validos.mapIndexed { i, nome ->
            ClientEntity("c-ok-$i", nome, "(34) 99500-000$i", source = null, nameConfirmed = true)
        }
        val modelo = montarClientes(
            clients = clientesRejeitados + clientesValidos,
            bindings = emptyList(),
            sessions = emptyList(),
            appointments = emptyList(),
            now = agoraMs,
            zone = zone,
            filtro = FiltroClientes.TODOS,
        )
        val nomesPorId = modelo.linhas.associate { it.clientId to it.nome }
        for (i in rejeitados.indices) {
            assertEquals("Cliente", nomesPorId.getValue("c-rej-$i"))
        }
        for (i in validos.indices) {
            assertEquals(validos[i], nomesPorId.getValue("c-ok-$i"))
        }

        // 3) ConversasPresentation (safeConversationName, safeContactName, safeClientName)
        for ((i, invalido) in rejeitados.withIndex()) {
            val client = ClientEntity("c-conv-rej-$i", invalido, "", nameConfirmed = true)
            val binding = MessagingBindingEntity("wa:rej-$i", invalido, client.id, paused = false, lastSeenAt = agoraMs)
            assertEquals("Contato", safeConversationName(binding, client))
            assertEquals("Contato", safeContactName(binding, client))
            assertEquals("atual", safeClientName(client))
        }
        for ((i, valido) in validos.withIndex()) {
            val client = ClientEntity("c-conv-ok-$i", valido, "", nameConfirmed = true)
            val binding = MessagingBindingEntity("wa:ok-$i", valido, client.id, paused = false, lastSeenAt = agoraMs)
            assertEquals(valido, safeConversationName(binding, client))
            assertEquals(valido, safeContactName(binding, client))
            assertEquals(valido, safeClientName(client))
        }
    }
}
