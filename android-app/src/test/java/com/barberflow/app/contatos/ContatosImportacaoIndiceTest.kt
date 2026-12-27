package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import kotlinx.coroutines.runBlocking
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Testes focados nos índices internos de [ContatosImportacao] (deduplicação, nomes pendentes, marcadores e escala). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContatosImportacaoIndiceTest {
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

    private fun contato(chave: String, nome: String, vararg numeros: NumeroContato) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.toList())

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(chave.hashCode().toLong(), chave, nome, numeros.map { num(it) })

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

    private fun marcador(id: String, rotulo: String) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = null,
        paused = true,
        lastSeenAt = 0L,
        blocked = true,
        pausedAt = 0L,
    )

    private suspend fun daTela(contatos: List<ContatoCelular>, vararg marcas: Pair<ContatoCelular, MarcaContato>): ContatosEscolhas {
        val lista = reconhecerContatos(contatos, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        return ContatosEscolhas(
            escolhas = escolhasValidas(lista, marcas.associate { it.first.chave to it.second }),
            completarTelefone = lista.filter { it.reconhecimento is Reconhecimento.JaEClientePeloWhatsApp },
        )
    }

    @Test
    fun `alcancadasParaBloquear deduplicates conversation reached by two forms sharing the same 8 digit suffix`() = runBlocking {
        dao.saveMessagingBinding(conversa("wa:tel-ddd34", "+55 34 99811-2020"))
        dao.saveMessagingBinding(conversa("wa:tel-ddd31", "+55 31 99811-2020"))
        val alvo = contato(
            "k-dup",
            "Carlos Vizinho",
            num("015 34 99811-2020", normalizado = "+5534998112020", tipo = Phone.TYPE_MOBILE),
            num("+55 34 99811-2020", normalizado = "+5534998112020", tipo = Phone.TYPE_WORK),
        )
        val escolhas = daTela(listOf(alvo), alvo to MarcaContato(TipoEscolha.BLOQUEAR))
        fonte.leitura = LeituraContatos.Lidos(listOf(alvo), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.bloqueados)
        assertEquals(1, recibo.bloqueios.size)
        assertEquals("wa:tel-ddd34", recibo.bloqueios.single().foto.binding.conversationId)
        assertTrue(dao.messagingBinding("wa:tel-ddd34")!!.blocked)
        assertFalse(dao.messagingBinding("wa:tel-ddd31")!!.blocked)

        val desfeito = importacao.desfazer(recibo) as ResultadoDesfazer.Desfeito
        assertEquals(listOf("Carlos Vizinho"), desfeito.efeito.desbloqueados)
        assertFalse(dao.messagingBinding("wa:tel-ddd34")!!.blocked)
    }

    @Test
    fun `candidatasPorTelefone merges buckets when raw and normalized forms have distinct 8 digit suffixes`() = runBlocking {
        dao.saveMessagingBinding(conversa("wa:tel-s1", "+55 34 99811-2020"))
        dao.saveMessagingBinding(conversa("wa:tel-s2", "+55 34 99822-3030"))
        dao.saveMessagingBinding(conversa("wa:tel-s3-ddd11", "+55 11 99822-3030"))
        val alvo = contato(
            "k-dois-sufixos",
            "Ana Dois Sufixos",
            num("015 34 99811-2020", normalizado = "+5534998223030", tipo = Phone.TYPE_MOBILE),
        )
        val escolhas = daTela(listOf(alvo), alvo to MarcaContato(TipoEscolha.BLOQUEAR))
        fonte.leitura = LeituraContatos.Lidos(listOf(alvo), truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(1, recibo.bloqueados)
        assertEquals(2, recibo.bloqueios.size)
        assertEquals(
            setOf("wa:tel-s1", "wa:tel-s2"),
            recibo.bloqueios.map { it.foto.binding.conversationId }.toSet(),
        )
        assertTrue(dao.messagingBinding("wa:tel-s1")!!.blocked)
        assertTrue(dao.messagingBinding("wa:tel-s2")!!.blocked)
        assertFalse(dao.messagingBinding("wa:tel-s3-ddd11")!!.blocked)

        val desfeito = importacao.desfazer(recibo) as ResultadoDesfazer.Desfeito
        assertEquals(listOf("Ana Dois Sufixos"), desfeito.efeito.desbloqueados)
        assertFalse(dao.messagingBinding("wa:tel-s1")!!.blocked)
        assertFalse(dao.messagingBinding("wa:tel-s2")!!.blocked)
    }

    @Test
    fun `nomePendenteDeOutro catches existing and newly saved pending names including over-120-char truncation`() = runBlocking {
        val origemExistente = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = "Maria Pendente", apelido = "Maria Antiga"))
        dao.saveClient(ClientEntity("c-maria", "Maria", "(34) 99000-0001", origemExistente, nameConfirmed = true))

        val prefixo = "A".repeat(120)
        val c1 = contato("k-m1", "Maria Pendente", "(34) 99100-0001")
        val c2 = contato("k-m2", "Maria Antiga", "(34) 99100-0002")
        val c3 = contato("k-l1", "$prefixo Primeiro", "(34) 99100-0003")
        val c4 = contato("k-l2", "$prefixo Segundo", "(34) 99100-0004")
        val c5 = contato("k-ok", "Pedro Novo", "(34) 99100-0005")
        val agenda = listOf(c1, c2, c3, c4, c5)
        val escolhas = daTela(agenda, *agenda.map { it to MarcaContato(TipoEscolha.CLIENTE) }.toTypedArray())
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(5, recibo.clientesNovos)
        val porNome = recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().associateBy { it.nome }
        val origemM1 = decodeOrigem(dao.client(porNome.getValue("Maria Pendente").clientId)!!.source) as OrigemCliente.Contatos
        val origemM2 = decodeOrigem(dao.client(porNome.getValue("Maria Antiga").clientId)!!.source) as OrigemCliente.Contatos
        val origemL1 = decodeOrigem(dao.client(porNome.getValue("$prefixo Primeiro").clientId)!!.source) as OrigemCliente.Contatos
        val origemL2 = decodeOrigem(dao.client(porNome.getValue("$prefixo Segundo").clientId)!!.source) as OrigemCliente.Contatos
        val origemOk = decodeOrigem(dao.client(porNome.getValue("Pedro Novo").clientId)!!.source) as OrigemCliente.Contatos

        assertNull(origemM1.nomeNoWhatsApp)
        assertNull(origemM2.nomeNoWhatsApp)
        // Com contactNameKey120, c3 e c4 colidem no rótulo de 120 chars do WhatsApp (nomeRepetido = true) e nenhum recebe nome pendente.
        assertNull(origemL1.nomeNoWhatsApp)
        assertNull(origemL2.nomeNoWhatsApp)
        assertEquals("Pedro Novo", origemOk.nomeNoWhatsApp)
    }

    @Test
    fun `marcadoresPorNome prevents virarCliente and renews existing marker including truncated label`() = runBlocking {
        val rotulo = "B".repeat(120)
        val markerId = preBlockId("outro-contato")
        dao.saveMessagingBinding(marcador(markerId, rotulo))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(markerId), 100L))

        val longo = contato("k-longo", "$rotulo Extra", "(34) 99200-0001")
        // Monta as escolhas como vindas de uma lista anterior ao marcador (sem depender de reconhecerContatos ignorar !repetido).
        val longoReconhecido = reconhecerContatos(listOf(longo), emptyList(), emptyList(), truncado = false).single()
        val escolhasCliente = ContatosEscolhas(
            escolhas = listOf(EscolhaContato(longoReconhecido, TipoEscolha.CLIENTE, longo.numeros.single())),
            completarTelefone = emptyList(),
        )
        val escolhasBloq = ContatosEscolhas(
            escolhas = listOf(EscolhaContato(longoReconhecido, TipoEscolha.BLOQUEAR, null)),
            completarTelefone = emptyList(),
        )
        fonte.leitura = LeituraContatos.Lidos(listOf(longo), truncado = false)

        val recCliente = (importacao.gravar(escolhasCliente) as ResultadoGravacao.Gravado).recibo
        assertEquals(MotivoPulo.TEM_MARCADOR, (recCliente.linhas.single() as LinhaImportacao.Pulado).motivo)
        assertEquals(100L, dao.inboundEventAt(marcadoEventKey(markerId)))

        val recBloq = (importacao.gravar(escolhasBloq) as ResultadoGravacao.Gravado).recibo
        assertEquals(MotivoPulo.TEM_MARCADOR, (recBloq.linhas.single() as LinhaImportacao.Pulado).motivo)
        assertEquals(1, recBloq.marcadoresRenovados.size)
        assertEquals(100L, recBloq.marcadoresRenovados.single().antesEm)
        assertEquals(agora, dao.inboundEventAt(marcadoEventKey(markerId)))

        importacao.desfazer(recBloq)
        assertEquals(100L, dao.inboundEventAt(marcadoEventKey(markerId)))
    }

    @Test
    fun `provisorioEhDoNumero and bloqueadaPeloTelefone respect DDD on same 8 digit suffix`() = runBlocking {
        val prov = ClientEntity("c-prov", "Cliente WhatsApp", "", "whatsapp", nameConfirmed = false)
        dao.saveClient(prov)
        dao.saveMessagingBinding(conversa("wa:prov-34", "+55 34 99811-2020", clientId = prov.id, bloqueada = false))
        dao.saveMessagingBinding(conversa("wa:bloq-11", "+55 11 99811-2020", clientId = null, bloqueada = true))

        val cProvOutroNumero = contato("k-p1", "Carlos Vizinho", "(34) 99811-2020", "(34) 99777-8888")
        val cBloqueado = contato("k-b1", "Desconhecido SP", "(11) 99811-2020")
        val agenda = listOf(cProvOutroNumero, cBloqueado)
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        // Escolher o 2º número do contato não confirma o provisório dono do 1º número.
        val recOutro = (importacao.gravar(
            daTela(
                agenda,
                cProvOutroNumero to MarcaContato(TipoEscolha.CLIENTE, indiceNumero = 1),
                cBloqueado to MarcaContato(TipoEscolha.CLIENTE),
            ),
        ) as ResultadoGravacao.Gravado).recibo
        val criado = recOutro.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertNotEquals(prov.id, criado.clientId)
        val pulado = recOutro.linhas.filterIsInstance<LinhaImportacao.Pulado>().single()
        assertEquals(MotivoPulo.CONVERSA_BLOQUEADA, pulado.motivo)

        // Desfaz o cliente criado com o 2º número para testar o 1º número no mesmo banco limpo.
        val desfeitoOutro = (importacao.desfazer(recOutro) as ResultadoDesfazer.Desfeito).efeito
        assertEquals(listOf("Carlos Vizinho"), desfeitoOutro.saem)

        // Escolher o 1º número (DDD 34) confirma o provisório mesmo havendo conversa bloqueada de DDD 11 com mesmo sufixo.
        val recCerto = (importacao.gravar(
            daTela(agenda, cProvOutroNumero to MarcaContato(TipoEscolha.CLIENTE, indiceNumero = 0)),
        ) as ResultadoGravacao.Gravado).recibo
        val confirmado = recCerto.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertEquals(prov.id, confirmado.clientId)
        assertNotNull(recCerto.clientes.single().antes)
    }

    @Test
    fun `scale import of hundreds of clients, phone labels and markers keeps exact counts and undoes cleanly`() = runBlocking {
        for (i in 0 until 100) {
            val origem = encodeOrigem(
                OrigemCliente.Contatos(
                    nomeNoWhatsApp = "Origem %03d".format(i),
                    apelido = "Apelido %03d".format(i),
                ),
            )
            dao.saveClient(ClientEntity("c-orig-%03d".format(i), "Origem Base %03d".format(i), "(34) 97000-%04d".format(i), origem, true))
        }
        for (i in 0 until 150) {
            dao.saveClient(ClientEntity("c-extra-%03d".format(i), "Extra %03d".format(i), "(34) 97400-%04d".format(i), null, true))
        }
        for (i in 0 until 50) {
            val id = "c-prov-%03d".format(i)
            dao.saveClient(ClientEntity(id, "Cliente WhatsApp", "", "whatsapp", nameConfirmed = false))
            dao.saveMessagingBinding(conversa("wa:prov-%03d".format(i), "Provisorio %03d".format(i), clientId = id))
        }
        for (i in 0 until 100) {
            dao.saveMessagingBinding(conversa("wa:tel-%03d".format(i), "+55 34 97200-%04d".format(i)))
            dao.saveMessagingBinding(conversa("wa:tel-sp-%03d".format(i), "+55 11 97300-%04d".format(i)))
        }
        for (i in 0 until 50) {
            val mId = preBlockId("k-marc-%03d".format(i))
            dao.saveMessagingBinding(marcador(mId, "Marcado %03d".format(i)))
            dao.insertEvent(InboundEventEntity(marcadoEventKey(mId), 50L))
        }

        val contatosProv = (0 until 50).map { i ->
            contato("k-prov-%03d".format(i), "Provisorio %03d".format(i), "(34) 97100-%04d".format(i))
        }
        val contatosNovos = (0 until 50).map { i ->
            val nome = when {
                i < 5 -> "Origem %03d".format(i)
                i < 10 -> "Apelido %03d".format(i)
                else -> "Novo %03d".format(i)
            }
            contato("k-novo-%03d".format(i), nome, "(34) 97500-%04d".format(i))
        }
        val contatosBloqTel = (0 until 50).map { i ->
            contato(
                "k-bloq-%03d".format(i),
                "BloqTel %03d".format(i),
                num("015 34 97200-%04d".format(i), normalizado = "+553497200%04d".format(i), tipo = Phone.TYPE_MOBILE),
                num("+55 34 97200-%04d".format(i), normalizado = "+553497200%04d".format(i), tipo = Phone.TYPE_WORK),
            )
        }
        val contatosMarcados = (0 until 50).map { i ->
            contato("k-marc-%03d".format(i), "Marcado %03d".format(i), "(34) 97600-%04d".format(i))
        }

        val agenda = contatosProv + contatosNovos + contatosBloqTel + contatosMarcados
        val marcas = buildList {
            contatosProv.forEach { add(it to MarcaContato(TipoEscolha.CLIENTE)) }
            contatosNovos.forEach { add(it to MarcaContato(TipoEscolha.CLIENTE)) }
            contatosBloqTel.forEach { add(it to MarcaContato(TipoEscolha.BLOQUEAR)) }
            contatosMarcados.forEach { add(it to MarcaContato(TipoEscolha.BLOQUEAR)) }
        }
        // Marcadores adicionados após a tela montar a lista ainda chegam em gravar() (escolhasValidas já os teria descartado).
        val baseEscolhas = daTela(agenda, *marcas.toTypedArray())
        val listaAgora = reconhecerContatos(agenda, clientes.allClients(), clientes.allMessagingBindings(), truncado = false)
        val chavesMarcados = contatosMarcados.mapTo(HashSet()) { it.chave }
        val escolhasMarcados = listaAgora
            .filter { it.chave in chavesMarcados }
            .map { EscolhaContato(it, TipoEscolha.BLOQUEAR, null) }
        val escolhas = ContatosEscolhas(
            escolhas = baseEscolhas.escolhas + escolhasMarcados,
            completarTelefone = baseEscolhas.completarTelefone,
        )
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)

        val recibo = (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo

        assertEquals(100, recibo.clientesNovos)
        assertEquals(50, recibo.clientes.count { it.antes != null })
        assertEquals(50, recibo.clientes.count { it.antes == null })
        assertEquals(100, recibo.clientes.map { it.cliente.id }.toSet().size)
        val novosCriados = recibo.clientes.filter { it.antes == null }
        assertEquals(10, novosCriados.count { (decodeOrigem(it.cliente.source) as OrigemCliente.Contatos).nomeNoWhatsApp == null })
        assertEquals(40, novosCriados.count { (decodeOrigem(it.cliente.source) as OrigemCliente.Contatos).nomeNoWhatsApp != null })
        assertEquals(50, recibo.bloqueados)
        assertEquals(50, recibo.bloqueios.size)
        assertEquals(50, recibo.bloqueios.map { it.foto.binding.conversationId }.toSet().size)
        assertEquals(50, recibo.pulados)
        assertEquals(50, recibo.marcadoresRenovados.size)
        assertTrue(recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>().all { it.motivo == MotivoPulo.TEM_MARCADOR })
        assertTrue((0 until 50).all { i -> dao.messagingBinding("wa:tel-%03d".format(i))!!.blocked })
        assertTrue((0 until 50).all { i -> !dao.messagingBinding("wa:tel-sp-%03d".format(i))!!.blocked })

        val desfeito = (importacao.desfazer(recibo) as ResultadoDesfazer.Desfeito).efeito
        assertEquals(50, desfeito.saem.size)
        assertEquals(50, desfeito.deixamDeSerCliente.size)
        assertEquals(50, desfeito.desbloqueados.size)
        assertTrue((0 until 50).all { i -> dao.inboundEventAt(marcadoEventKey(preBlockId("k-marc-%03d".format(i)))) == 50L })
    }
}
