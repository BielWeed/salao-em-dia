package com.barberflow.app.contatos

import android.content.Context
import android.database.MatrixCursor
import android.os.Looper
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões do lote 0.5.90-contatos-residuos:
 * - #1 `contactNameKey120` compartilhado em reconhecimento, importação, renome, lista e leitor (e legado 0.5.71);
 * - #2a `preBlockId(chave)` pré-existente em colisão de `LOOKUP_KEY` não contamina o irmão nem renova `marcado:`;
 * - #2b `anotarOutrosQueEscreveram` inclui irmão com `LOOKUP_KEY` colidida e conversa aberta;
 * - #2c `chaveUi` escapa `%` e `#` para evitar colisão com `#contactId`;
 * - #3.1 `QualNumeroSheet` preserva o número selecionado na rotação durante releitura;
 * - #3.2 `ReconhecerNaPrimeiraMensagem` executa o passo 2 quando marcador homônimo é invalidado por `outra:`/`solta:`;
 * - #3.3 `ContatosResultadoTela` preserva a confirmação de Desfazer na rotação durante `previsao()`;
 * - #3.4 `ContatosFluxo` preserva `ultimasEscolhas` e exibe nova tentativa em `ResultadoGravacao.EmAndamento`.
 *
 * (Item `Log.w` em `ContatosImportacao.kt:333,345` foi segurado por violar `ContatosPrivacidadeTest`.)
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosResiduos0590Test : ClientesHarness() {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private var sequencia = 0
    private val agora = 2_000_000L

    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        override suspend fun ler(): LeituraContatos = leitura
    }

    private class FonteLenta : ContatosFonte {
        var proxima: CompletableDeferred<LeituraContatos> = CompletableDeferred()
        var entrou: CompletableDeferred<Unit> = CompletableDeferred()

        override suspend fun ler(): LeituraContatos {
            entrou.complete(Unit)
            return proxima.await()
        }
    }

    @Before
    fun setUpResiduos() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        fonte = FonteFalsa(LeituraContatos.Lidos(emptyList(), truncado = false))
        sequencia = 0
        importacao = ContatosImportacao(db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" })
        FonteDeContatos.atual = null
    }

    @After
    fun tearDownResiduos() {
        FonteDeContatos.atual = null
        ContatosProviderFalso.aoConsultar = { MatrixCursor(emptyArray()) }
        db.close()
    }

    private fun num(texto: String, normalizado: String? = null, tipo: Int = Phone.TYPE_MOBILE) =
        NumeroContato(texto, normalizado, tipo, null)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: NumeroContato) =
        ContatoCelular(id, chave, nome, numeros.toList())

    private fun conversa(
        id: String,
        rotulo: String,
        clientId: String? = null,
        bloqueada: Boolean = false,
        pausada: Boolean = bloqueada,
        pausedAt: Long = 0L,
        lastSeenAt: Long = 5_000L,
        automationSince: Long = 7L,
    ) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = pausada,
        lastSeenAt = lastSeenAt,
        automationSince = automationSince,
        blocked = bloqueada,
        pausedAt = pausedAt,
    )

    private fun marcador(id: String, rotulo: String, clientId: String? = null) =
        MessagingBindingEntity(
            conversationId = id,
            displayLabel = rotulo,
            clientId = clientId,
            paused = true,
            lastSeenAt = 0L,
            blocked = true,
            pausedAt = 0L,
        )

    private suspend fun daTela(contatos: List<ContatoCelular>, vararg marcas: Pair<ContatoCelular, MarcaContato>): ContatosEscolhas {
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

    private fun esperar(descricao: String, limiteMs: Long = 10_000L, condicao: () -> Boolean) {
        val fim = System.currentTimeMillis() + limiteMs
        while (!condicao()) {
            check(System.currentTimeMillis() < fim) { "tempo esgotado esperando: $descricao" }
            shadowOf(Looper.getMainLooper()).idle()
            settle()
            Thread.sleep(10)
        }
    }

    @Test
    fun `contactNameKey120 cleans invisible marks before 120-char cut and handles separator and surrogates`() {
        val prefixo = "A".repeat(120)
        assertEquals(contactNameKey(prefixo), contactNameKey120("\u200B\u200C$prefixo EXTRA"))
        assertEquals("a".repeat(119), contactNameKey120("a".repeat(119) + "\uD83D\uDE0E"))
        assertEquals("a".repeat(119), contactNameKey120("a".repeat(119) + " B"))
        assertEquals("a" + "b".repeat(119), contactNameKey120("a\u2063" + "b".repeat(120)))
        assertNotEquals(contactNameKey120("André Souza"), contactNameKey120("Andre Souza"))
    }

    @Test
    fun `reconhecerContatos matches truncated displayLabel and marks prefix-colliding over-120 contacts as homonyms`() {
        val prefixo = "A".repeat(120)
        val clienteSemTel = ClientEntity("c-sem-tel", prefixo, "", "whatsapp", nameConfirmed = true)
        val convTruncada = conversa("wa:trunc", prefixo, clientId = "c-sem-tel")
        val unico = contato(1L, "k-unico", "$prefixo Silva", num("(34) 99111-0001"))

        val recUnico = reconhecerContatos(listOf(unico), listOf(clienteSemTel), listOf(convTruncada), truncado = false).single()
        assertEquals(Reconhecimento.JaEClientePeloWhatsApp("c-sem-tel"), recUnico.reconhecimento)
        assertEquals("wa:trunc", recUnico.conversaId)

        val h1 = contato(2L, "k-h1", "$prefixo Um", num("(34) 99111-0002"))
        val h2 = contato(3L, "k-h2", "$prefixo Dois", num("(34) 99111-0003"))
        val recs = reconhecerContatos(listOf(h1, h2), listOf(clienteSemTel), listOf(convTruncada), truncado = false)
        assertTrue(recs.all { it.nomeRepetido })
        assertTrue(recs.all { !it.bloquearLiberado })
        assertTrue(recs.all { it.reconhecimento is Reconhecimento.JaConversou })
    }

    @Test
    fun `ContatosImportacao matches truncated displayLabel for blocked check, provisional confirmation and legacy pending name`() = runBlocking {
        // 1) Conversa bloqueada gravada com 120 chars impede virarCliente de contato > 120 chars.
        val prefBloq = "A".repeat(120)
        dao.saveMessagingBinding(conversa("wa:bloq", prefBloq, bloqueada = true))
        val cBloq = contato(1L, "k-bloq", "$prefBloq Silva", num("(34) 99111-0001"))
        fonte.leitura = LeituraContatos.Lidos(listOf(cBloq), truncado = false)
        val recBloq = (importacao.gravar(daTela(listOf(cBloq), cBloq to MarcaContato(TipoEscolha.CLIENTE))) as ResultadoGravacao.Gravado).recibo
        assertEquals(listOf(LinhaImportacao.Pulado(cBloq.nome, MotivoPulo.CONVERSA_BLOQUEADA)), recBloq.linhas)

        // 2) Provisório com displayLabel de 120 chars é confirmado pelo contato > 120 chars sem duplicar cliente.
        val prefProv = "B".repeat(120)
        dao.saveClient(ClientEntity("c-prov", "Cliente WhatsApp", "", "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(conversa("wa:prov", prefProv, clientId = "c-prov"))
        val cProv = contato(2L, "k-prov", "$prefProv Souza", num("(34) 99222-0002"))
        fonte.leitura = LeituraContatos.Lidos(listOf(cProv), truncado = false)
        val recProv = (importacao.gravar(daTela(listOf(cProv), cProv to MarcaContato(TipoEscolha.CLIENTE))) as ResultadoGravacao.Gravado).recibo
        val criadoProv = recProv.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertEquals("c-prov", criadoProv.clientId)
        assertEquals(ConversaDoNovo.LIGADA, criadoProv.conversa)

        // 3) Legado 0.5.71 com marcas invisíveis antes do corte (118 letras) barra nome pendente novo com as mesmas invisíveis.
        val prefLeg = "C".repeat(118)
        dao.saveClient(
            ClientEntity(
                "c-leg",
                "Legado",
                "(34) 99333-0000",
                encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "\u200B\u200B$prefLeg")),
                nameConfirmed = true,
            ),
        )
        val cLeg = contato(3L, "k-leg", "\u200B\u200B" + "C".repeat(120) + " Novo", num("(34) 99333-0003"))
        // 4) Contato novo > 120 chars com invisíveis grava nomeNoWhatsApp limpo (120 chars).
        val cLimpo = contato(4L, "k-limpo", "\u200B\u200B" + "D".repeat(120) + " Unico", num("(34) 99444-0004"))
        val agenda = listOf(cLeg, cLimpo)
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)
        val recNovos = (
            importacao.gravar(
                daTela(agenda, cLeg to MarcaContato(TipoEscolha.CLIENTE), cLimpo to MarcaContato(TipoEscolha.CLIENTE)),
            ) as ResultadoGravacao.Gravado
            ).recibo
        val linhasNovas = recNovos.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().associateBy { it.nome }
        val origemLeg = decodeOrigem(dao.client(linhasNovas.getValue(cLeg.nome).clientId)!!.source) as OrigemCliente.Contatos
        val origemLimpo = decodeOrigem(dao.client(linhasNovas.getValue(cLimpo.nome).clientId)!!.source) as OrigemCliente.Contatos
        assertNull("chave legada deve impedir nomeNoWhatsApp duplicado", origemLeg.nomeNoWhatsApp)
        assertEquals("D".repeat(120), origemLimpo.nomeNoWhatsApp)
    }

    @Test
    fun `ContatosRenomeSync uses contactNameKey120 and stores cleaned 120-char name`() = runBlocking {
        val hashEstavel = preBlockId("k-estavel")
        dao.saveClient(
            ClientEntity(
                "c-estavel",
                "A".repeat(120),
                "(34) 99111-0001",
                encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "A".repeat(120), chaveHash = hashEstavel)),
                nameConfirmed = true,
            ),
        )
        val hashRenome = preBlockId("k-renome")
        dao.saveClient(
            ClientEntity(
                "c-renome",
                "Antigo",
                "(34) 99222-0002",
                encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "Antigo", chaveHash = hashRenome)),
                nameConfirmed = true,
            ),
        )
        val estavel = contato(1L, "k-estavel", "\u200B\u200B" + "A".repeat(120) + " Extra", num("(34) 99111-0001"))
        val renome = contato(2L, "k-renome", "\u200B\u200B" + "B".repeat(120) + " Novo", num("(34) 99222-0002"))
        val sync = ContatosRenomeSync(db, FonteFalsa(LeituraContatos.Lidos(listOf(estavel, renome), truncado = false)))

        val res = sync.sincronizar() as ResultadoRenomeSync.Concluido
        assertEquals(1, res.clientesAtualizados)
        assertEquals(0, res.marcadoresAtualizados)
        val origemRenome = decodeOrigem(dao.client("c-renome")!!.source) as OrigemCliente.Contatos
        assertEquals("B".repeat(120), origemRenome.nomeNoWhatsApp)
        assertEquals("Antigo", origemRenome.apelido)
    }

    @Test
    fun `AndroidContatosFonte does not split over-120-char truncated homonyms at TETO_CONTATOS boundary`() = runBlocking {
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
        val prefixo = "Z".repeat(120)
        ContatosProviderFalso.aoConsultar = {
            MatrixCursor(arrayOf(Phone.CONTACT_ID, Phone.LOOKUP_KEY, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER)).apply {
                for (i in 1 until TETO_CONTATOS) {
                    addRow(arrayOf<Any?>(i.toLong(), "k-$i", "AAA${i.toString().padStart(5, '0')}", "(34) 99000-${(i % 10000).toString().padStart(4, '0')}"))
                }
                addRow(arrayOf<Any?>(5000L, "k-h1", "$prefixo Um", "(34) 99800-0001"))
                addRow(arrayOf<Any?>(5001L, "k-h2", "$prefixo Dois", "(34) 99800-0002"))
            }
        }
        val leitor = AndroidContatosFonte(RuntimeEnvironment.getApplication().contentResolver)
        val lidos = leitor.ler() as LeituraContatos.Lidos
        assertEquals(TETO_CONTATOS + 1, lidos.contatos.size)
        assertFalse(lidos.truncado)
        assertTrue(lidos.contatos.any { it.nome == "$prefixo Um" })
        assertTrue(lidos.contatos.any { it.nome == "$prefixo Dois" })
    }

    @Test
    fun `collided LOOKUP_KEY does not leak pre-existing preBlockId marker to sibling or renew it`() = runBlocking {
        val markerId = preBlockId("k-dup")
        dao.saveMessagingBinding(marcador(markerId, "Ana Silva"))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(markerId), 100L))

        val ana = contato(1L, "k-dup", "Ana Silva", num("(34) 99111-0001"))
        val bruno = contato(2L, "k-dup", "Bruno Souza", num("(34) 99222-0002"))
        val agenda = listOf(ana, bruno)
        val recs = reconhecerContatos(agenda, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        assertEquals(markerId, recs[0].marcadorId)
        assertNull("irmão colidido não pode herdar marcador da Ana", recs[1].marcadorId)
        assertTrue(recs[1].temSeletor())

        // Sem conversa real: Bruno recebe MUDOU e marcado: da Ana não é renovado.
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)
        val recSemConv = (importacao.gravar(daTela(agenda, bruno to MarcaContato(TipoEscolha.BLOQUEAR))) as ResultadoGravacao.Gravado).recibo
        assertEquals(listOf(LinhaImportacao.Pulado("Bruno Souza", MotivoPulo.MUDOU)), recSemConv.linhas)
        assertTrue(recSemConv.marcadoresRenovados.isEmpty())
        assertEquals(100L, dao.inboundEventAt(marcadoEventKey(markerId)))

        // Com conversa real: bloqueia a conversa do Bruno sem renovar marcado: da Ana.
        dao.saveMessagingBinding(conversa("wa:bruno", "Bruno Souza"))
        val recComConv = (importacao.gravar(daTela(agenda, bruno to MarcaContato(TipoEscolha.BLOQUEAR))) as ResultadoGravacao.Gravado).recibo
        assertEquals(1, recComConv.bloqueados)
        assertTrue(dao.messagingBinding("wa:bruno")!!.blocked)
        assertTrue(recComConv.marcadoresRenovados.isEmpty())
        assertEquals(100L, dao.inboundEventAt(marcadoEventKey(markerId)))
    }

    @Test
    fun `anotarOutrosQueEscreveram reports sibling sharing collided LOOKUP_KEY with open real conversation`() = runBlocking {
        dao.saveMessagingBinding(conversa("wa:bruno", "Bruno Souza"))
        val ana = contato(1L, "k-dup", "Ana Silva", num("(34) 99111-0001"))
        val bruno = contato(2L, "k-dup", "Bruno Souza", num("(34) 99111-0001"))
        val agenda = listOf(ana, bruno)
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(daTela(agenda, ana to MarcaContato(TipoEscolha.BLOQUEAR))) as ResultadoGravacao.Gravado).recibo
        val linhaBloq = recibo.linhas.filterIsInstance<LinhaImportacao.Bloqueado>().single()
        assertEquals(listOf("Bruno Souza"), linhaBloq.outrosQueEscreveram)
    }

    @Test
    fun `chaveUi escapes percent and hash so literal hash in LOOKUP_KEY does not collide with collided suffix`() {
        val dup1 = contato(2L, "k", "Ana", num("(34) 99111-0001"))
        val dup2 = contato(3L, "k", "Beto", num("(34) 99111-0002"))
        val literalHash = contato(10L, "k#2", "Carlos", num("(34) 99111-0003"))
        val literalPct = contato(11L, "k%232", "Davi", num("(34) 99111-0004"))
        val lista = reconhecerContatos(listOf(dup1, dup2, literalHash, literalPct), emptyList(), emptyList(), truncado = false)
        val colididas = chavesColididas(lista)

        val uiKeys = lista.map { it.chaveUi(colididas) }
        assertEquals(listOf("k#2", "k#3", "k%232", "k%25232"), uiKeys)
        assertEquals(4, uiKeys.toSet().size)

        val validas = escolhasValidas(
            lista,
            mapOf(
                "k#2" to MarcaContato(TipoEscolha.CLIENTE),
                "k%232" to MarcaContato(TipoEscolha.BLOQUEAR),
                "k%25232" to MarcaContato(TipoEscolha.CLIENTE),
            ),
        )
        assertEquals(listOf("Ana", "Carlos", "Davi"), validas.map { it.contato.contato.nome })
        assertEquals(listOf("k", "k#2", "k%232"), validas.map { it.contato.chave })
    }

    @Test(timeout = 60_000)
    fun `QualNumeroSheet preserves chosen index across rotation while ContatosListaDialogo rereads contacts`() {
        val paulo = contato(
            1L,
            "k-paulo",
            "Paulo Freitas",
            num("(34) 3211-0001", tipo = Phone.TYPE_WORK),
            num("(34) 99111-0001", tipo = Phone.TYPE_MOBILE),
        )
        val lenta = FonteLenta().apply { proxima.complete(LeituraContatos.Lidos(listOf(paulo), truncado = false)) }
        val salvos = mutableListOf<ContatosEscolhas>()
        mostrar { ContatosListaDialogo(lenta, emptyList(), emptyList(), onSalvar = { salvos += it }, onFechar = {}) }
        settle()

        tocar(nodeWithDescription("Cliente, Paulo Freitas"), "Cliente Paulo Freitas")
        mostra("Qual número é o do WhatsApp?")
        val opcaoFixo = allNodes().first { node ->
            node.role() == Role.RadioButton &&
                node.walk().any { c -> c.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "(34) 3211-0001" } }
        }
        tocar(opcaoFixo, "fixo Paulo")

        val releitura = CompletableDeferred<LeituraContatos>()
        lenta.proxima = releitura
        girar()
        mostra("Lendo os contatos do celular…")
        naoMostra("Qual número é o do WhatsApp?")

        releitura.complete(LeituraContatos.Lidos(listOf(paulo), truncado = false))
        settle()
        mostra("Qual número é o do WhatsApp?")
        clicar("Usar este número")
        clicar("Salvar escolhas")
        assertEquals("(34) 3211-0001", salvos.single().escolhas.single().numero!!.numero)
    }

    @Test
    fun `reconhecerNaPrimeiraMensagem and lerAgendaParaReconhecer run step 2 when homonym marker is invalidated by outra or solta`() = runBlocking {
        // Caso A: conversa reconhecível com marcador homônimo invalidado por `outra:`.
        val chatA = "wa:" + "a".repeat(64)
        val mMaria = preBlockId("k-maria-bloq")
        dao.saveMessagingBinding(
            conversa(chatA, "Maria", clientId = null, bloqueada = false, pausada = true, pausedAt = 100L, lastSeenAt = 200L, automationSince = 0L),
        )
        dao.saveMessagingBinding(marcador(mMaria, "Maria"))
        gravarMarcaComHora(dao, marcadoEventKey(mMaria), 100L)
        gravarMarcaComHora(dao, outraEventKey(mMaria, chatA), 100L)
        dao.saveClient(
            ClientEntity(
                "c-maria",
                "Maria",
                "(34) 99111-2222",
                encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "Maria", chaveHash = preBlockId("k-maria-cli"))),
                nameConfirmed = true,
            ),
        )
        FonteDeContatos.atual = FonteFalsa(LeituraContatos.Lidos(listOf(contato(1L, "k-maria-cli", "Maria", num("(34) 99111-2222"))), truncado = false))

        val agendaA = lerAgendaParaReconhecer(db, chatA, "Maria")
        assertNotNull("lerAgendaParaReconhecer deve ler agenda quando marcador está invalidado por outra:", agendaA)
        val okA = db.withTransaction { reconhecerNaPrimeiraMensagem(db, chatA, "Maria", 5_000L, dao.messagingBinding(chatA), agendaA) }
        assertTrue(okA)
        assertEquals("c-maria", dao.messagingBinding(chatA)!!.clientId)
        assertFalse(dao.messagingBinding(chatA)!!.blocked)
        assertNotNull(dao.messagingBinding(mMaria))
        assertNull((decodeOrigem(dao.client("c-maria")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)

        // Caso B: conversa nova com marcador homônimo invalidado por `solta:`.
        val chatB = "wa:" + "b".repeat(64)
        val mAna = preBlockId("k-ana-bloq")
        dao.saveMessagingBinding(marcador(mAna, "Ana"))
        gravarMarcaComHora(dao, marcadoEventKey(mAna), 50L)
        gravarEscolhaDoDono(dao, soltaEventKey(chatB), 100L)
        dao.saveClient(
            ClientEntity(
                "c-ana",
                "Ana",
                "(34) 99333-4444",
                encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "Ana", chaveHash = preBlockId("k-ana-cli"))),
                nameConfirmed = true,
            ),
        )
        FonteDeContatos.atual = FonteFalsa(LeituraContatos.Lidos(listOf(contato(2L, "k-ana-cli", "Ana", num("(34) 99333-4444"))), truncado = false))

        val agendaB = lerAgendaParaReconhecer(db, chatB, "Ana")
        assertNotNull("lerAgendaParaReconhecer deve ler agenda quando marcador está invalidado por solta:", agendaB)
        val okB = db.withTransaction { reconhecerNaPrimeiraMensagem(db, chatB, "Ana", 6_000L, atual = null, agenda = agendaB) }
        assertTrue(okB)
        assertEquals("c-ana", dao.messagingBinding(chatB)!!.clientId)
        assertFalse(dao.messagingBinding(chatB)!!.blocked)
        assertNotNull(dao.messagingBinding(mAna))
    }

    @Test(timeout = 60_000)
    fun `ContatosResultadoTela keeps undo confirmation open when rotated while previsao is running`() {
        val primeira = CompletableDeferred<Unit>()
        val segunda = CompletableDeferred<Unit>()
        var previsoes = 0
        val recibo = ReciboImportacao(listOf(LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU)))
        val efeito = EfeitoDesfazer(listOf("Carlos Mendes"), emptyList(), emptyList(), emptyList(), emptyList())
        mostrar {
            ContatosResultadoTela(
                recibo = recibo,
                previsao = {
                    val vez = ++previsoes
                    if (vez == 1) primeira.await() else segunda.await()
                    efeito
                },
                desfazer = { ResultadoDesfazer.Desfeito(efeito) },
                onVerClientes = {},
                onFechar = {},
            )
        }

        clicar("Desfazer esta importação")
        assertTrue("perguntaAberta precisa ser true antes do retorno de previsao()", recibo.perguntaAberta)
        assertEquals(1, previsoes)

        girar()
        assertTrue(recibo.perguntaAberta)
        segunda.complete(Unit)
        esperar("confirmação de desfazer abriu na tela nova") {
            texts().contains(ContatosTextos.DESFAZER_TITULO) && texts().contains(ContatosTextos.desfazerTexto(efeito))
        }
        assertEquals(2, previsoes)
    }

    @Test(timeout = 60_000)
    fun `ContatosFluxo keeps ultimasEscolhas and enables retry on ResultadoGravacao EmAndamento`() {
        val primeiro = contato(1L, "k-1", "Primeiro", num("(34) 99111-0001"))
        val segundo = contato(2L, "k-2", "Segundo", num("(34) 99222-0002"))
        val agenda = listOf(primeiro, segundo)
        val escPrimeiro = runBlocking { daTela(agenda, primeiro to MarcaContato(TipoEscolha.CLIENTE)) }
        val escSegundo = runBlocking { daTela(agenda, segundo to MarcaContato(TipoEscolha.CLIENTE)) }
        val lenta = FonteLenta()
        val imp = ContatosImportacao(db, lenta, agora = { agora }, novoId = { "fluxo-${++sequencia}" })
        mostrar {}
        val fluxo = ViewModelProvider(activity)[ContatosFluxo::class.java]

        val scopeTrava = CoroutineScope(Dispatchers.IO)
        val travaOcupada = scopeTrava.async { imp.gravar(escPrimeiro) }
        try {
            runBlocking { withTimeout(10_000L) { lenta.entrou.await() } }

            fluxo.abrir(ContatosCaminho.TRAZER, jaTemPermissao = true)
            fluxo.salvar(escSegundo, imp)
            esperar("tentativa concorrente voltou EmAndamento") { !fluxo.salvando }
            assertTrue("EmAndamento não pode ser engolido em silêncio", fluxo.falhouAoSalvar)
            assertEquals(EtapaContatos.LISTA, fluxo.etapa)

            lenta.proxima.complete(LeituraContatos.Lidos(agenda, truncado = false))
            runBlocking { withTimeout(10_000L) { travaOcupada.await() } }

            val impLivre = ContatosImportacao(db, FonteFalsa(LeituraContatos.Lidos(agenda, truncado = false)), agora = { agora }, novoId = { "fluxo-${++sequencia}" })
            fluxo.tentarDeNovo(impLivre)
            esperar("tentarDeNovo salvou ultimasEscolhas preservadas") { fluxo.etapa == EtapaContatos.RESULTADO }
            assertFalse(fluxo.falhouAoSalvar)
            val nomes = runBlocking { clientes.allClients().map { it.name } }
            assertTrue("Segundo deve ser salvo via tentarDeNovo", "Segundo" in nomes)
        } finally {
            lenta.proxima.complete(LeituraContatos.Falhou)
            travaOcupada.cancel()
            scopeTrava.cancel()
        }
    }
}
