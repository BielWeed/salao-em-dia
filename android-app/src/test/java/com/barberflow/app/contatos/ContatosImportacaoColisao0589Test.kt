package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.89-contatos: colisão de `LOOKUP_KEY` em [ContatosImportacao]
 * (`porChave: Map<String, List<ContatoReconhecido>>`, `resolverAtual` e identidade `Pair<String, Long>`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContatosImportacaoColisao0589Test {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private var sequencia = 0
    private val agora = 1_000_000L

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        fonte = FonteFalsa(LeituraContatos.Lidos(emptyList(), truncado = false))
        importacao = ContatosImportacao(db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" })
    }

    @After fun tearDown() = db.close()

    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        override suspend fun ler(): LeituraContatos = leitura
    }

    private fun num(texto: String, normalizado: String? = null, tipo: Int = Phone.TYPE_MOBILE) =
        NumeroContato(texto, normalizado, tipo, null)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(id, chave, nome, numeros.map { num(it) })

    private fun conversa(id: String, rotulo: String, clientId: String? = null, bloqueada: Boolean = false) =
        MessagingBindingEntity(
            conversationId = id,
            displayLabel = rotulo,
            clientId = clientId,
            paused = bloqueada,
            lastSeenAt = 5_000L,
            automationSince = 7L,
            blocked = bloqueada,
        )

    private suspend fun daTela(contatos: List<ContatoCelular>, vararg marcas: Pair<ContatoCelular, MarcaContato>): ContatosEscolhas {
        val lista = reconhecerContatos(contatos, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        val colididas = chavesColididas(lista)
        val mapaMarcas = marcas.associate { (item, marca) ->
            val chaveUi = if (item.chave in colididas) "${item.chave}#${item.contactId}" else item.chave
            chaveUi to marca
        }
        return ContatosEscolhas(
            escolhas = escolhasValidas(lista, mapaMarcas),
            completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
        )
    }

    @Test
    fun `two distinct contacts sharing LOOKUP_KEY selected together as clients are both created without MUDOU`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val agenda = listOf(c1, c2)
        val escolhas = daTela(agenda, c1 to MarcaContato(TipoEscolha.CLIENTE), c2 to MarcaContato(TipoEscolha.CLIENTE))
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(2, recibo.clientesNovos)
        assertEquals(0, recibo.pulados)
        assertTrue(recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>().isEmpty())
        assertEquals(
            mapOf("Ana Silva" to "(34) 99111-0001", "Bruno Souza" to "(34) 99222-0002"),
            clientes.allClients().associate { it.name to it.phone },
        )
    }

    @Test
    fun `two distinct contacts sharing LOOKUP_KEY in completarTelefones both complete distinct clients and deduplicate repeats`() = runBlocking {
        dao.saveClient(ClientEntity("c-ana", "Ana Silva", "", "whatsapp", nameConfirmed = true))
        dao.saveClient(ClientEntity("c-bruno", "Bruno Souza", "", "whatsapp", nameConfirmed = true))
        dao.saveMessagingBinding(conversa("wa:ana", "Ana Silva", clientId = "c-ana"))
        dao.saveMessagingBinding(conversa("wa:bruno", "Bruno Souza", clientId = "c-bruno"))
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val agenda = listOf(c1, c2)
        val lista = reconhecerContatos(agenda, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        assertEquals(2, lista.count { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp })
        val escolhas = ContatosEscolhas(escolhas = emptyList(), completarTelefone = lista + listOf(lista.first()))
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(2, recibo.telefonesCompletados)
        assertEquals(0, recibo.pulados)
        assertEquals("(34) 99111-0001", dao.client("c-ana")!!.phone)
        assertEquals("(34) 99222-0002", dao.client("c-bruno")!!.phone)
    }

    @Test
    fun `duplicate choice for the same contact is deduplicated without creating a duplicate client or extra skip`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val agenda = listOf(c1, c2)
        val base = daTela(agenda, c1 to MarcaContato(TipoEscolha.CLIENTE), c2 to MarcaContato(TipoEscolha.CLIENTE))
        val escolhas = base.copy(escolhas = base.escolhas + base.escolhas.first())
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(2, recibo.clientesNovos)
        assertEquals(0, recibo.pulados)
        assertEquals(2, clientes.allClients().size)
    }

    @Test
    fun `vanished contact in LOOKUP_KEY collision returns MUDOU while surviving sibling is saved`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val escolhas = daTela(listOf(c1, c2), c1 to MarcaContato(TipoEscolha.CLIENTE), c2 to MarcaContato(TipoEscolha.CLIENTE))
        fonte.leitura = LeituraContatos.Lidos(listOf(c2), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Ana Silva", MotivoPulo.MUDOU)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertEquals(listOf("Bruno Souza"), clientes.allClients().map { it.name })
    }

    @Test
    fun `renamed contact in LOOKUP_KEY collision returns MUDOU while unchanged sibling is saved`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val escolhas = daTela(listOf(c1, c2), c1 to MarcaContato(TipoEscolha.CLIENTE), c2 to MarcaContato(TipoEscolha.CLIENTE))
        fonte.leitura = LeituraContatos.Lidos(listOf(c1, c2.copy(nome = "Bruno Novo")), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Bruno Souza", MotivoPulo.MUDOU)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertEquals(listOf("Ana Silva"), clientes.allClients().map { it.name })
    }

    @Test
    fun `ambiguous collision with identical key, contactId, name and numbers returns MUDOU`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val escolhas = daTela(listOf(c1), c1 to MarcaContato(TipoEscolha.CLIENTE))
        fonte.leitura = LeituraContatos.Lidos(listOf(c1, c1.copy()), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Ana Silva", MotivoPulo.MUDOU)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertTrue(clientes.allClients().isEmpty())
    }

    @Test
    fun `collision where both contacts changed contactId returns MUDOU for both`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val escolhas = daTela(listOf(c1, c2), c1 to MarcaContato(TipoEscolha.CLIENTE), c2 to MarcaContato(TipoEscolha.CLIENTE))
        fonte.leitura = LeituraContatos.Lidos(listOf(c1.copy(contactId = 10L), c2.copy(contactId = 20L)), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(0, recibo.clientesNovos)
        assertEquals(listOf(MotivoPulo.MUDOU, MotivoPulo.MUDOU), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>().map { it.motivo })
        assertTrue(clientes.allClients().isEmpty())
    }

    @Test
    fun `contactId tie on same LOOKUP_KEY disambiguates by name and numbers when unique`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(1L, "k-dup", "Ana Silva", "(34) 99333-0003")
        val c3 = contato(1L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val agenda = listOf(c1, c2, c3)
        val lista = reconhecerContatos(agenda, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val escolhaC2 = ContatosEscolhas(listOf(EscolhaContato(lista[1], TipoEscolha.CLIENTE, c2.numeros.single())), emptyList())
        val recC2 = (importacao.gravar(escolhaC2) as ResultadoGravacao.Gravado).recibo
        assertEquals(1, recC2.clientesNovos)
        assertEquals(0, recC2.pulados)
        assertEquals("(34) 99333-0003", clientes.allClients().single().phone)

        val escolhaC3 = ContatosEscolhas(listOf(EscolhaContato(lista[2], TipoEscolha.CLIENTE, c3.numeros.single())), emptyList())
        val recC3 = (importacao.gravar(escolhaC3) as ResultadoGravacao.Gravado).recibo
        assertEquals(1, recC3.clientesNovos)
        assertEquals(0, recC3.pulados)
        assertEquals("(34) 99222-0002", clientes.allClients().first { it.name == "Bruno Souza" }.phone)
    }

    @Test
    fun `missing homonym sharing LOOKUP_KEY returns MUDOU without consuming surviving contact`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Ana", "(34) 99222-0002")
        val escolhas = daTela(listOf(c1, c2), c1 to MarcaContato(TipoEscolha.CLIENTE), c2 to MarcaContato(TipoEscolha.CLIENTE))
        fonte.leitura = LeituraContatos.Lidos(listOf(c2), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.clientesNovos)
        assertEquals(listOf(LinhaImportacao.Pulado("Ana", MotivoPulo.MUDOU)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertEquals("(34) 99222-0002", clientes.allClients().single().phone)
    }

    @Test
    fun `single contact whose contactId changed preserves LOOKUP_KEY match and updates chavesParaBloquear`() = runBlocking {
        dao.saveClient(ClientEntity("c-prov", "Cliente WhatsApp", "", "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(conversa("wa:joao", "João", clientId = "c-prov"))
        val cProv = contato(1L, "k-unico", "João", "(34) 99555-0001")
        val cAmigo = contato(2L, "k-amigo", "Amigo João", "(34) 99555-0001")
        val escolhas = daTela(
            listOf(cProv, cAmigo),
            cProv to MarcaContato(TipoEscolha.BLOQUEAR),
            cAmigo to MarcaContato(TipoEscolha.CLIENTE),
        )
        fonte.leitura = LeituraContatos.Lidos(listOf(cProv.copy(contactId = 99L), cAmigo), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        val criado = recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertNotEquals("c-prov", criado.clientId)
        assertTrue(dao.messagingBinding("wa:joao")!!.blocked)
    }

    @Test
    fun `blocking sibling sharing LOOKUP_KEY does not poison provisorioDoMesmoTelefone`() = runBlocking {
        dao.saveClient(ClientEntity("c-prov", "Cliente WhatsApp", "", "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(conversa("wa:joao", "João", clientId = "c-prov"))
        val cProv = contato(1L, "k-dup", "João", "(34) 99600-0001")
        val cBloq = contato(2L, "k-dup", "Outro Bloqueado", "(34) 99700-0002")
        val cAmigo = contato(3L, "k-amigo", "Amigo João", "(34) 99600-0001")
        val agenda = listOf(cProv, cBloq, cAmigo)
        val escolhas = daTela(
            agenda,
            cBloq to MarcaContato(TipoEscolha.BLOQUEAR),
            cAmigo to MarcaContato(TipoEscolha.CLIENTE),
        )
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        val criado = recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertEquals("c-prov", criado.clientId)
        assertEquals(ConversaDoNovo.LIGADA, criado.conversa)
        assertFalse(dao.messagingBinding("wa:joao")!!.blocked)
    }

    @Test
    fun `blocking sibling sharing LOOKUP_KEY does not trigger phone conflict exception against new client`() = runBlocking {
        dao.saveMessagingBinding(conversa("wa:tel", "+55 34 99800-0001"))
        val cCliente = contato(1L, "k-dup", "Ana", "(34) 99800-0001")
        val cBloq = contato(2L, "k-dup", "Bruno", "(34) 99800-0001")
        val agenda = listOf(cCliente, cBloq)
        val escolhas = daTela(
            agenda,
            cCliente to MarcaContato(TipoEscolha.CLIENTE),
            cBloq to MarcaContato(TipoEscolha.BLOQUEAR),
        )
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.clientesNovos)
        assertEquals(0, recibo.bloqueados)
        assertEquals(listOf(LinhaImportacao.Pulado("Bruno", MotivoPulo.JA_E_CLIENTE)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertFalse(dao.messagingBinding("wa:tel")!!.blocked)
    }

    @Test
    fun `two distinct contacts sharing LOOKUP_KEY keep vez priority when second has provisorio`() = runBlocking {
        dao.saveClient(ClientEntity("c-prov-2", "Cliente WhatsApp", "", "whatsapp", nameConfirmed = false))
        dao.saveMessagingBinding(conversa("wa:ana2", "Ana Dois", clientId = "c-prov-2"))
        val cSem = contato(1L, "k-dup", "Ana Um", "(34) 99900-0001")
        val cCom = contato(2L, "k-dup", "Ana Dois", "(34) 99900-0001")
        val agenda = listOf(cSem, cCom)
        val escolhas = daTela(
            agenda,
            cSem to MarcaContato(TipoEscolha.CLIENTE),
            cCom to MarcaContato(TipoEscolha.CLIENTE),
        )
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        val criado = recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertEquals("c-prov-2", criado.clientId)
        assertEquals("Ana Dois", criado.nome)
        assertEquals(ConversaDoNovo.LIGADA, criado.conversa)
        assertEquals(listOf(LinhaImportacao.Pulado("Ana Um", MotivoPulo.JA_E_CLIENTE)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
    }

    @Test
    fun `collided pair both marked BLOQUEAR without real conversations gives marker to first and returns MUDOU for second without renewing`() = runBlocking {
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val agenda = listOf(c1, c2)
        val escolhas = daTela(agenda, c1 to MarcaContato(TipoEscolha.BLOQUEAR), c2 to MarcaContato(TipoEscolha.BLOQUEAR))
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        val id = preBlockId("k-dup")
        val marcador = dao.messagingBinding(id)!!
        assertEquals(1, recibo.bloqueados)
        assertEquals(listOf(LinhaImportacao.Bloqueado("Ana Silva", jaEstava = false)), recibo.linhas.filterIsInstance<LinhaImportacao.Bloqueado>())
        assertEquals(1, recibo.pulados)
        assertEquals(listOf(LinhaImportacao.Pulado("Bruno Souza", MotivoPulo.MUDOU)), recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertTrue(recibo.marcadoresRenovados.isEmpty())
        assertTrue(isContactPreBlock(marcador))
        assertEquals("Ana Silva", marcador.displayLabel)
        assertEquals(agora, dao.inboundEventAt(marcadoEventKey(id)))
    }

    @Test
    fun `collided pair both marked BLOQUEAR where second has real conversation blocks conversation without renewing marker or creating junto`() = runBlocking {
        dao.saveMessagingBinding(conversa("wa:bruno", "Bruno Souza"))
        val c1 = contato(1L, "k-dup", "Ana Silva", "(34) 99111-0001")
        val c2 = contato(2L, "k-dup", "Bruno Souza", "(34) 99222-0002")
        val agenda = listOf(c1, c2)
        val escolhas = daTela(agenda, c1 to MarcaContato(TipoEscolha.BLOQUEAR), c2 to MarcaContato(TipoEscolha.BLOQUEAR))
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        val id = preBlockId("k-dup")
        val marcador = dao.messagingBinding(id)!!
        assertEquals(2, recibo.bloqueados)
        assertEquals(0, recibo.pulados)
        assertTrue(dao.messagingBinding("wa:bruno")!!.blocked)
        assertTrue(isContactPreBlock(marcador))
        assertEquals("Ana Silva", marcador.displayLabel)
        assertTrue(recibo.marcadoresRenovados.isEmpty())
        assertEquals(agora, dao.inboundEventAt(marcadoEventKey(id)))
        assertTrue(recibo.juntosCriados.isEmpty())
        assertEquals(0, dao.inboundEventCount(juntoEventKey(id, "wa:bruno")))
    }

    @Test
    fun `escolhas and completarTelefone on same LOOKUP_KEY handle 1L to 99L swap and 1L 2L collision with 2L vanished`() = runBlocking {
        // Caso 1: mesmo contactId (1L) em escolhas e completarTelefone tolera troca 1L -> 99L.
        dao.saveClient(ClientEntity("c-ana", "Ana Silva", "", "whatsapp", nameConfirmed = true))
        val cAna = contato(1L, "k-troca", "Ana Silva", "(34) 99111-0001")
        val itemAna = reconhecerContatos(listOf(cAna), clientes.allClients(), clientes.allMessagingBindings(), truncado = false).single()
        dao.saveMessagingBinding(conversa("wa:ana", "Ana Silva", clientId = "c-ana"))
        val escolhasTroca = ContatosEscolhas(
            escolhas = listOf(EscolhaContato(itemAna, TipoEscolha.CLIENTE, cAna.numeros.single())),
            completarTelefone = listOf(itemAna),
        )
        fonte.leitura = LeituraContatos.Lidos(listOf(cAna.copy(contactId = 99L)), truncado = false)

        val recTroca = (importacao.gravar(escolhasTroca) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recTroca.telefonesCompletados)
        assertEquals(0, recTroca.clientesNovos)
        assertEquals("(34) 99111-0001", dao.client("c-ana")!!.phone)
        assertEquals(listOf(LinhaImportacao.Pulado("Ana Silva", MotivoPulo.JA_E_CLIENTE)), recTroca.linhas.filterIsInstance<LinhaImportacao.Pulado>())

        // Caso 2: colisão 1L/2L (escolhas + completarTelefone) com 2L sumindo não completa c-bruno com o número de 1L.
        dao.saveClient(ClientEntity("c-bruno", "Bruno Souza", "", "whatsapp", nameConfirmed = true))
        dao.saveMessagingBinding(conversa("wa:bruno", "Bruno Souza", clientId = "c-bruno"))
        val cCarlos = contato(1L, "k-dup", "Carlos Lima", "(34) 99222-0002")
        val cBruno = contato(2L, "k-dup", "Bruno Souza", "(34) 99333-0003")
        val listaDup = reconhecerContatos(listOf(cCarlos, cBruno), clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        val itemCarlos = listaDup.first { it.contato.contactId == 1L }
        val itemBruno = listaDup.first { it.contato.contactId == 2L }
        assertTrue(itemBruno.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp)
        val escolhasDup = ContatosEscolhas(
            escolhas = listOf(EscolhaContato(itemCarlos, TipoEscolha.CLIENTE, cCarlos.numeros.single())),
            completarTelefone = listOf(itemBruno),
        )
        fonte.leitura = LeituraContatos.Lidos(listOf(cCarlos), truncado = false)

        val recDup = (importacao.gravar(escolhasDup) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recDup.clientesNovos)
        assertEquals(0, recDup.telefonesCompletados)
        assertEquals(0, recDup.pulados)
        assertEquals("", dao.client("c-bruno")!!.phone)
        assertEquals("(34) 99222-0002", clientes.allClients().first { it.name == "Carlos Lima" }.phone)

        // Caso 3: colisão 1L/2L com 2L sumindo e 1L trocando para 99L retorna MUDOU e não completa c-eva.
        dao.saveClient(ClientEntity("c-eva", "Eva Lima", "", "whatsapp", nameConfirmed = true))
        dao.saveMessagingBinding(conversa("wa:eva", "Eva Lima", clientId = "c-eva"))
        val cDavi = contato(1L, "k-dup-troca", "Davi Rocha", "(34) 99444-0004")
        val cEva = contato(2L, "k-dup-troca", "Eva Lima", "(34) 99555-0005")
        val listaDupTroca = reconhecerContatos(listOf(cDavi, cEva), clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        val itemDavi = listaDupTroca.first { it.contato.contactId == 1L }
        val itemEva = listaDupTroca.first { it.contato.contactId == 2L }
        assertTrue(itemEva.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp)
        val escolhasDupTroca = ContatosEscolhas(
            escolhas = listOf(EscolhaContato(itemDavi, TipoEscolha.CLIENTE, cDavi.numeros.single())),
            completarTelefone = listOf(itemEva),
        )
        fonte.leitura = LeituraContatos.Lidos(listOf(cDavi.copy(contactId = 99L)), truncado = false)

        val recDupTroca = (importacao.gravar(escolhasDupTroca) as ResultadoGravacao.Gravado).recibo

        assertEquals(0, recDupTroca.clientesNovos)
        assertEquals(0, recDupTroca.telefonesCompletados)
        assertEquals(listOf(LinhaImportacao.Pulado("Davi Rocha", MotivoPulo.MUDOU)), recDupTroca.linhas.filterIsInstance<LinhaImportacao.Pulado>())
        assertEquals("", dao.client("c-eva")!!.phone)
    }
}
