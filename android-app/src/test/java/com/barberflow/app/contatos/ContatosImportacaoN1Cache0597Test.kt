package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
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

/**
 * Regressões de desempenho e coerência de cache intra-transação do lote `0.5.97-contatos-n1`:
 * - snapshot preguiçoso único em `Desfazimento.desfazerBloqueios()` (0 scans se desnecessário, <= 1 se necessário);
 * - preservação do contrato de `1187cc6dd` (`soApagaMarcador` e índice por `contactNameKey`, não `contactNameKey120`);
 * - eliminação de queries redundantes em `Gravacao.executar()` e sincronização exata de caches após cada escrita.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContatosImportacaoN1Cache0597Test {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private val queries = CopyOnWriteArrayList<String>()
    private var sequencia = 0
    private val agora = 1_000_000L

    private val dao get() = db.dao()
    private val clientes get() = db.clientesDao()

    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        override suspend fun ler(): LeituraContatos = leitura
    }

    private fun criarBanco(log: CopyOnWriteArrayList<String>): AppDatabase {
        val banco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ -> log += sql },
                Executor { it.run() },
            )
            .build()
        banco.openHelper.writableDatabase
        return banco
    }

    @Before
    fun setUp() {
        queries.clear()
        sequencia = 0
        db = criarBanco(queries)
        fonte = FonteFalsa(LeituraContatos.Lidos(emptyList(), truncado = false))
        importacao = ContatosImportacao(db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun norm(sql: String): String = sql.trim().replace(Regex("\\s+"), " ").lowercase()

    private fun contar(log: List<String>, predicado: (String) -> Boolean): Int =
        log.count { predicado(norm(it)) }

    private fun ehScanMessagingBindings(s: String): Boolean =
        s == "select * from messaging_bindings" || s.startsWith("select * from messaging_bindings order by")

    private fun ehScanClients(s: String): Boolean =
        s == "select * from clients"

    private fun ehClientPorId(s: String): Boolean =
        s.startsWith("select * from clients where id")

    private fun ehBindingPorId(s: String): Boolean =
        s.startsWith("select * from messaging_bindings where conversationid")

    private fun ehContactPreBlocks(s: String): Boolean =
        s.startsWith("select * from messaging_bindings where blocked") && s.contains("lastseenat")

    private fun ehBindingsOfClientAll(s: String): Boolean =
        s.startsWith("select * from messaging_bindings where clientid") && !s.contains("blocked")

    private fun num(texto: String, tipo: Int = Phone.TYPE_MOBILE) =
        NumeroContato(texto, null, tipo, null)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: NumeroContato) =
        ContatoCelular(id, chave, nome, numeros.toList())

    private fun cliente(id: String, nome: String, telefone: String, source: String? = null, confirmado: Boolean = true) =
        ClientEntity(id, nome, telefone, source, confirmado)

    private fun conversa(
        id: String,
        rotulo: String,
        clientId: String? = null,
        bloqueada: Boolean = false,
        pausada: Boolean = false,
    ) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = pausada || bloqueada,
        lastSeenAt = 5_000L,
        automationSince = 7L,
        blocked = bloqueada,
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

    private fun daTela(
        contatos: List<ContatoCelular>,
        vararg marcas: Pair<ContatoCelular, MarcaContato>,
        banco: AppDatabase = db,
    ): ContatosEscolhas = runBlocking {
        val lista = reconhecerContatos(
            contatos,
            banco.clientesDao().allClients(),
            banco.clientesDao().allMessagingBindings(),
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

    private fun gravar(
        escolhas: ContatosEscolhas,
        agenda: List<ContatoCelular>,
        imp: ContatosImportacao = importacao,
        f: FonteFalsa = fonte,
    ): ReciboImportacao = runBlocking {
        f.leitura = LeituraContatos.Lidos(agenda, truncado = false)
        (imp.gravar(escolhas) as ResultadoGravacao.Gravado).recibo
    }

    private fun prever(recibo: ReciboImportacao, imp: ContatosImportacao = importacao): EfeitoDesfazer =
        runBlocking { imp.preverDesfazer(recibo) }

    private fun desfazer(recibo: ReciboImportacao, imp: ContatosImportacao = importacao): EfeitoDesfazer =
        runBlocking { (imp.desfazer(recibo) as ResultadoDesfazer.Desfeito).efeito }

    @Test
    fun `desfazerBloqueios with 30 varios markers and pre-existing blocked conversation runs one full scan`() {
        val chatPre = "wa:" + "0".repeat(64)
        val chatAna = "wa:" + "1".repeat(64)
        val chatContato02 = "wa:" + "2".repeat(64)
        val chatBia1 = "wa:" + "3".repeat(64)
        val chatBia2 = "wa:" + "4".repeat(64)
        runBlocking { dao.saveMessagingBinding(conversa(chatPre, "Outra Pessoa", bloqueada = true)) }

        val contatos = (1..30).map { i ->
            val nome = when (i) {
                1 -> "Ana Materializada"
                3 -> "Bia Ambigua"
                else -> "Contato %02d".format(i)
            }
            val sufixo = "%02d".format(i)
            contato(i.toLong(), "k-$sufixo", nome, num("(34) 99001-00$sufixo"), num("(34) 99002-00$sufixo"))
        }
        val marcas = contatos.map { it to MarcaContato(TipoEscolha.BLOQUEAR) }.toTypedArray()
        val recibo = gravar(daTela(contatos, *marcas), contatos)

        // Simula materializações (T8): Ana (marcador + 1 conversa), Contato 02 (marcador apagado + 1 conversa), Bia (2 conversas).
        runBlocking {
            dao.saveMessagingBinding(conversa(chatAna, "Ana Materializada", bloqueada = true))
            clientes.deleteMessagingBinding(preBlockId("k-02"))
            dao.saveMessagingBinding(conversa(chatContato02, "Contato 02", bloqueada = true))
            dao.saveMessagingBinding(conversa(chatBia1, "Bia Ambigua", bloqueada = true))
            dao.saveMessagingBinding(conversa(chatBia2, "Bia Ambigua", bloqueada = true))
        }

        queries.clear()
        val previsao = prever(recibo)
        val sqlPrevisao = queries.toList()
        assertEquals(1, contar(sqlPrevisao, ::ehScanMessagingBindings))
        assertEquals(1, contar(sqlPrevisao, ::ehBindingPorId))

        queries.clear()
        val efeito = desfazer(recibo)
        val sqlDesfazer = queries.toList()
        assertEquals(1, contar(sqlDesfazer, ::ehScanMessagingBindings))

        assertEquals(previsao, efeito)
        assertEquals(29, efeito.desbloqueados.size)
        assertTrue("Ana Materializada" in efeito.desbloqueados)
        assertTrue("Contato 02" in efeito.desbloqueados)
        assertEquals(listOf("Bia Ambigua"), efeito.seguemBloqueados)
        assertTrue(efeito.desbloqueadosEmParte.isEmpty())

        runBlocking {
            assertFalse(dao.messagingBinding(chatAna)!!.blocked)
            assertFalse(dao.messagingBinding(chatContato02)!!.blocked)
            assertTrue(dao.messagingBinding(chatBia1)!!.blocked)
            assertTrue(dao.messagingBinding(chatBia2)!!.blocked)
            assertTrue(dao.messagingBinding(chatPre)!!.blocked)
            assertTrue(clientes.contactPreBlocks().isEmpty())
        }
    }

    @Test
    fun `desfazerBloqueios without pre-existing blocked conversations and single-number markers runs zero full scans`() {
        val contatos = (1..5).map { i ->
            contato(i.toLong(), "k-um-$i", "Unico $i", num("(34) 99010-000$i"))
        }
        val marcas = contatos.map { it to MarcaContato(TipoEscolha.BLOQUEAR) }.toTypedArray()
        val recibo = gravar(daTela(contatos, *marcas), contatos)
        assertTrue(recibo.jaBloqueadasAoGravar.isEmpty())

        queries.clear()
        val previsao = prever(recibo)
        val sqlPrevisao = queries.toList()
        assertEquals(0, contar(sqlPrevisao, ::ehScanMessagingBindings))

        queries.clear()
        val efeito = desfazer(recibo)
        val sqlDesfazer = queries.toList()
        assertEquals(0, contar(sqlDesfazer, ::ehScanMessagingBindings))

        assertEquals(previsao, efeito)
        assertEquals(contatos.map { it.nome }, efeito.desbloqueados)
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertTrue(efeito.desbloqueadosEmParte.isEmpty())
        assertTrue(runBlocking { clientes.contactPreBlocks() }.isEmpty())
    }

    @Test
    fun `desfazerBloqueios preserves 1187cc6dd soApagaMarcador for single-number marker with blocked homonym`() {
        val chatCaio = "wa:" + "c".repeat(64)
        runBlocking { dao.saveMessagingBinding(conversa(chatCaio, "+55 34 99100-9999", bloqueada = true)) }
        val caio = contato(1L, "k-caio", "Caio Unico", num("(34) 99100-0001"))
        val recibo = gravar(daTela(listOf(caio), caio to MarcaContato(TipoEscolha.BLOQUEAR)), listOf(caio))

        // Após a importação, a conversa pré-bloqueada passa a mostrar o mesmo nome do marcador de 1 número.
        runBlocking { dao.saveMessagingBinding(conversa(chatCaio, "Caio Unico", bloqueada = true)) }

        queries.clear()
        val previsao = prever(recibo)
        val sqlPrevisao = queries.toList()
        assertEquals(1, contar(sqlPrevisao, ::ehScanMessagingBindings))

        queries.clear()
        val efeito = desfazer(recibo)
        val sqlDesfazer = queries.toList()
        assertEquals(1, contar(sqlDesfazer, ::ehScanMessagingBindings))

        assertEquals(previsao, efeito)
        assertTrue(efeito.desbloqueados.isEmpty())
        assertTrue(efeito.desbloqueadosEmParte.isEmpty())
        assertEquals(listOf("Caio Unico"), efeito.seguemBloqueados)
        runBlocking {
            assertNull(dao.messagingBinding(preBlockId("k-caio")))
            assertTrue(dao.messagingBinding(chatCaio)!!.blocked)
        }
    }

    @Test
    fun `desfazerMarcador preserves 1187cc6dd over 120 chars using contactNameKey not contactNameKey120`() {
        val base120 = "BomPreco".repeat(15)
        assertEquals(120, base120.length)
        val nomeA = "$base120 Alpha"
        val nomeB = "$base120 Beta"

        // Caso A: conversa materializada cortada em 120 chars casa via chavesDoMarcador; outro sufixo >120 não colide.
        val chat120 = "wa:" + "1".repeat(64)
        val chatOutroA = "wa:" + "2".repeat(64)
        val longoA = contato(1L, "k-longo-a", nomeA, num("(34) 99200-0101"), num("(34) 99200-0102"))
        val reciboA = gravar(daTela(listOf(longoA), longoA to MarcaContato(TipoEscolha.BLOQUEAR)), listOf(longoA))
        runBlocking {
            dao.saveMessagingBinding(conversa(chat120, base120, bloqueada = true))
            dao.saveMessagingBinding(conversa(chatOutroA, nomeB, bloqueada = true))
        }

        queries.clear()
        val previsaoA = prever(reciboA)
        assertEquals(1, contar(queries.toList(), ::ehScanMessagingBindings))
        queries.clear()
        val efeitoA = desfazer(reciboA)
        assertEquals(1, contar(queries.toList(), ::ehScanMessagingBindings))

        assertEquals(previsaoA, efeitoA)
        assertEquals(listOf(nomeA), efeitoA.desbloqueados)
        assertTrue(efeitoA.seguemBloqueados.isEmpty())
        assertTrue(efeitoA.desbloqueadosEmParte.isEmpty())
        runBlocking {
            assertFalse(dao.messagingBinding(chat120)!!.blocked)
            assertTrue(dao.messagingBinding(chatOutroA)!!.blocked)
            assertNull(dao.messagingBinding(preBlockId("k-longo-a")))
        }

        // Caso B: conversa completa >120 chars solta, pré-bloqueada em jaBloqueadasAoGravar mantida e outro sufixo intacto.
        val logB = CopyOnWriteArrayList<String>()
        val bancoB = criarBanco(logB)
        try {
            val fonteB = FonteFalsa(LeituraContatos.Lidos(emptyList(), truncado = false))
            val impB = ContatosImportacao(bancoB, fonteB, agora = { agora }, novoId = { "b-${++sequencia}" })
            val chatPre = "wa:" + "3".repeat(64)
            val chatCompleta = "wa:" + "4".repeat(64)
            val chatOutroB = "wa:" + "5".repeat(64)
            runBlocking { bancoB.dao().saveMessagingBinding(conversa(chatPre, "+55 34 99200-9999", bloqueada = true)) }
            val reciboB = gravar(
                daTela(listOf(longoA), longoA to MarcaContato(TipoEscolha.BLOQUEAR), banco = bancoB),
                listOf(longoA),
                imp = impB,
                f = fonteB,
            )
            runBlocking {
                bancoB.dao().saveMessagingBinding(conversa(chatPre, nomeA, bloqueada = true))
                bancoB.dao().saveMessagingBinding(conversa(chatCompleta, nomeA, bloqueada = true))
                bancoB.dao().saveMessagingBinding(conversa(chatOutroB, nomeB, bloqueada = true))
            }

            logB.clear()
            val previsaoB = prever(reciboB, impB)
            assertEquals(1, contar(logB.toList(), ::ehScanMessagingBindings))
            logB.clear()
            val efeitoB = desfazer(reciboB, impB)
            assertEquals(1, contar(logB.toList(), ::ehScanMessagingBindings))

            assertEquals(previsaoB, efeitoB)
            assertTrue(efeitoB.desbloqueados.isEmpty())
            assertTrue(efeitoB.seguemBloqueados.isEmpty())
            assertEquals(listOf(nomeA), efeitoB.desbloqueadosEmParte)
            runBlocking {
                assertFalse(bancoB.dao().messagingBinding(chatCompleta)!!.blocked)
                assertTrue(bancoB.dao().messagingBinding(chatPre)!!.blocked)
                assertTrue(bancoB.dao().messagingBinding(chatOutroB)!!.blocked)
                assertNull(bancoB.dao().messagingBinding(preBlockId("k-longo-a")))
            }
        } finally {
            bancoB.close()
        }
    }

    @Test
    fun `desfazerMarcador syncs intra-transaction snapshot after unlocking materialized conversation`() {
        val chatEva = "wa:" + "e".repeat(64)
        runBlocking { dao.saveMessagingBinding(conversa(chatEva, "Eva Alpha", bloqueada = true)) }
        val recibo = ReciboImportacao(
            linhas = listOf(
                LinhaImportacao.Bloqueado("Eva Alpha", jaEstava = false),
                LinhaImportacao.Bloqueado("eva alpha", jaEstava = false),
            ),
            marcadores = listOf(
                MarcadorGravado(preBlockId("k-eva-1"), "Eva Alpha", umNumeroSo = false),
                MarcadorGravado(preBlockId("k-eva-2"), "eva alpha", umNumeroSo = false),
            ),
        )

        queries.clear()
        val efeito = desfazer(recibo)
        val sqls = queries.toList()

        assertEquals(listOf("Eva Alpha"), efeito.desbloqueados)
        assertTrue(efeito.seguemBloqueados.isEmpty())
        assertTrue(efeito.desbloqueadosEmParte.isEmpty())
        assertFalse(runBlocking { dao.messagingBinding(chatEva)!!.blocked })
        assertEquals(1, contar(sqls, ::ehScanMessagingBindings))
        assertTrue("segundo marcador não deve re-desbloquear conversa já solta", contar(sqls, ::ehBindingPorId) <= 3)
    }

    @Test
    fun `gravar mixed batch avoids redundant client, contactPreBlocks and bindingsOfClientAll queries`() {
        val contatosBloq = (1..10).map { i ->
            val s = "%02d".format(i)
            contato(i.toLong(), "k-bloq-$s", "Bloq $s", num("(34) 99801-00$s"))
        }
        val contatosRenov = (1..5).map { i ->
            contato(100L + i, "k-renov-$i", "Renov $i", num("(34) 99802-000$i"))
        }
        val contatosCli = (1..5).map { i ->
            contato(200L + i, "k-cli-$i", "Cli $i", num("(34) 99803-000$i"))
        }
        val contatosProv = (1..3).map { i ->
            contato(300L + i, "k-prov-$i", "Prov $i", num("(34) 99804-000$i"))
        }
        val contatosZap = (1..3).map { i ->
            contato(400L + i, "k-zap-$i", "Zap $i", num("(34) 99805-000$i"))
        }
        val chatRenata = "wa:" + "f1".repeat(32)
        val renata = contato(500L, "k-renata", "Renata Real", num("(34) 99806-0001"), num("(34) 99806-0002"))

        runBlocking {
            for (i in 1..3) {
                dao.saveClient(cliente("c-prov-$i", "Prov $i", "", source = "whatsapp", confirmado = false))
                dao.saveMessagingBinding(conversa("wa:" + "a$i".repeat(32), "Prov $i", clientId = "c-prov-$i"))
            }
            for (i in 1..3) {
                dao.saveClient(cliente("c-zap-$i", "Zap $i", "", source = "whatsapp", confirmado = true))
                dao.saveMessagingBinding(conversa("wa:" + "b$i".repeat(32), "Zap $i", clientId = "c-zap-$i"))
            }
            dao.saveMessagingBinding(conversa(chatRenata, "Renata Real", clientId = null, bloqueada = false))
        }

        val todos = contatosBloq + contatosRenov + contatosCli + contatosProv + contatosZap + renata
        val marcas = (contatosBloq + contatosRenov + renata).map { it to MarcaContato(TipoEscolha.BLOQUEAR) } +
            (contatosCli + contatosProv).map { it to MarcaContato(TipoEscolha.CLIENTE, 0) }
        val escolhas = daTela(todos, *marcas.toTypedArray())
        assertEquals(24, escolhas.escolhas.size)
        // Marcadores nascem entre a lista e o Salvar para os 5 entrarem em escolhas e passarem por renovarMarcadores.
        runBlocking {
            for (i in 1..5) {
                dao.saveMessagingBinding(marcador(preBlockId("k-renov-$i"), "Renov $i"))
            }
        }

        queries.clear()
        val recibo = gravar(escolhas, todos)
        val sqls = queries.toList()

        assertEquals(8, recibo.clientesNovos)
        assertEquals(3, recibo.telefonesCompletados)
        assertEquals(11, recibo.bloqueados)
        assertEquals(5, recibo.pulados)
        assertEquals(
            List(5) { MotivoPulo.TEM_MARCADOR },
            recibo.linhas.filterIsInstance<LinhaImportacao.Pulado>().map { it.motivo },
        )
        runBlocking {
            for (i in 1..5) {
                val hora = dao.inboundEventAt(marcadoEventKey(preBlockId("k-renov-$i")))
                assertNotNull(hora)
                assertTrue(hora!! >= agora)
            }
            assertNotNull(dao.inboundEventAt(juntoEventKey(preBlockId("k-renata"), chatRenata)))
        }

        assertEquals(1, contar(sqls, ::ehScanClients))
        assertEquals(0, contar(sqls, ::ehClientPorId))
        assertEquals(0, contar(sqls, ::ehContactPreBlocks))
        assertEquals(0, contar(sqls, ::ehBindingsOfClientAll))
        assertTrue(contar(sqls, ::ehScanMessagingBindings) <= 2)
        assertTrue(contar(sqls, ::ehBindingPorId) <= 2)
    }

    @Test
    fun `gravar completarTelefones updates client cache before bloquear cadastroDeOutroTelefone`() {
        val chatDiegoOficina = "wa:" + "d1".repeat(32)
        val chatDiego = "wa:" + "d2".repeat(32)
        val chatDiegoOutro = "wa:" + "d3".repeat(32)
        runBlocking {
            dao.saveClient(cliente("c-diego", "Diego", "", source = "whatsapp", confirmado = true))
            dao.saveMessagingBinding(conversa(chatDiegoOficina, "Diego Oficina", clientId = "c-diego"))
            dao.saveMessagingBinding(conversa(chatDiego, "Diego", clientId = "c-diego"))
            dao.saveMessagingBinding(conversa(chatDiegoOutro, "Diego", clientId = null))
        }
        val diegoOficina = contato(1L, "k-diego-1", "Diego Oficina", num("(34) 99111-2222"))
        val diegoDois = contato(2L, "k-diego-2", "Diego", num("(34) 99222-3333"), num("(34) 99333-4444"))
        val lista = listOf(diegoOficina, diegoDois)

        queries.clear()
        val recibo = gravar(daTela(lista, diegoDois to MarcaContato(TipoEscolha.BLOQUEAR)), lista)
        val sqls = queries.toList()

        assertEquals(1, recibo.telefonesCompletados)
        assertEquals(0, contar(sqls, ::ehClientPorId))
        assertEquals(0, contar(sqls, ::ehContactPreBlocks))
        runBlocking {
            assertEquals("(34) 99111-2222", dao.client("c-diego")!!.phone)
            // cadastroDeOutroTelefone precisa enxergar o telefone recém-completado e criar o marcador para o número restante.
            assertNotNull(dao.messagingBinding(preBlockId("k-diego-2")))
            assertEquals(0, dao.inboundEventCount(variosEventKey(preBlockId("k-diego-2"))))
            assertNull(dao.inboundEventAt(juntoEventKey(preBlockId("k-diego-2"), chatDiego)))
        }
    }

    @Test
    fun `gravar updates conversaPorId on gravarMarcador preventing LOOKUP_KEY collision overwrite`() {
        val contatoA = contato(1L, "k-colisao", "Fernanda A", num("(34) 99333-1111"))
        val contatoB = contato(2L, "k-colisao", "Gabriela B", num("(34) 99333-2222"))
        val lista = listOf(contatoA, contatoB)

        queries.clear()
        val recibo = gravar(
            daTela(lista, contatoA to MarcaContato(TipoEscolha.BLOQUEAR), contatoB to MarcaContato(TipoEscolha.BLOQUEAR)),
            lista,
        )
        val sqls = queries.toList()

        assertEquals(0, contar(sqls, ::ehBindingPorId))
        assertEquals(0, contar(sqls, ::ehClientPorId))
        assertTrue(LinhaImportacao.Bloqueado("Fernanda A", jaEstava = false) in recibo.linhas)
        assertTrue(LinhaImportacao.Pulado("Gabriela B", MotivoPulo.MUDOU) in recibo.linhas)
        assertEquals("Fernanda A", runBlocking { dao.messagingBinding(preBlockId("k-colisao"))?.displayLabel })
    }

    @Test
    fun `gravar updates conversaPorId on gravarMarcador with faltaOutroNumero so junto event is written`() {
        val chatHenrique = "wa:" + "c1".repeat(32)
        runBlocking { dao.saveMessagingBinding(conversa(chatHenrique, "Henrique", clientId = null, bloqueada = false)) }
        val henrique = contato(1L, "k-henrique", "Henrique", num("(34) 99444-1111"), num("(34) 99444-2222"))

        queries.clear()
        val recibo = gravar(daTela(listOf(henrique), henrique to MarcaContato(TipoEscolha.BLOQUEAR)), listOf(henrique))
        val sqls = queries.toList()

        assertEquals(1, recibo.bloqueados)
        assertEquals(0, contar(sqls, ::ehContactPreBlocks))
        assertEquals(0, contar(sqls, ::ehClientPorId))
        runBlocking {
            assertTrue(dao.messagingBinding(chatHenrique)!!.blocked)
            assertNotNull(dao.messagingBinding(preBlockId("k-henrique")))
            assertNotNull(dao.inboundEventAt(juntoEventKey(preBlockId("k-henrique"), chatHenrique)))
        }
    }

    @Test
    fun `gravar updates client cache when confirming provisional so later bloquear sees non-provisional`() {
        val chatLucas = "wa:" + "a1".repeat(32)
        runBlocking {
            dao.saveClient(cliente("c-prov", "Lucas", "", source = "whatsapp", confirmado = false))
            dao.saveMessagingBinding(conversa(chatLucas, "Lucas", clientId = "c-prov", bloqueada = false))
        }
        val lucasA = contato(1L, "k-lucas-1", "Lucas", num("(34) 99555-1111"))
        val lucasB = contato(2L, "k-lucas-2", "Lucas", num("(34) 99555-1111"))
        val lista = listOf(lucasA, lucasB)

        queries.clear()
        val recibo = gravar(
            daTela(lista, lucasA to MarcaContato(TipoEscolha.CLIENTE, 0), lucasB to MarcaContato(TipoEscolha.BLOQUEAR)),
            lista,
        )
        val sqls = queries.toList()

        assertEquals(1, recibo.clientesNovos)
        assertEquals(0, recibo.bloqueados)
        assertTrue(LinhaImportacao.Pulado("Lucas", MotivoPulo.JA_E_CLIENTE) in recibo.linhas)
        assertEquals(0, contar(sqls, ::ehClientPorId))
        assertEquals(0, contar(sqls, ::ehBindingPorId))
        runBlocking {
            assertTrue(dao.client("c-prov")!!.nameConfirmed)
            assertFalse(dao.messagingBinding(chatLucas)!!.blocked)
        }
    }

    @Test
    fun `gravar religarELimpar links conversation cleanly without redundant queries`() {
        val chatMarina = "wa:" + "b1".repeat(32)
        runBlocking { dao.saveMessagingBinding(conversa(chatMarina, "Marina", clientId = null, bloqueada = false)) }
        val marina = contato(1L, "k-marina", "Marina", num("(34) 99777-1111"))

        val escolhas = daTela(listOf(marina), marina to MarcaContato(TipoEscolha.CLIENTE, 0))
        queries.clear()
        val recibo = gravar(escolhas, listOf(marina))
        val sqls = queries.toList()

        assertEquals(listOf(LinhaImportacao.ClienteNovo("Marina", "novo-1", ConversaDoNovo.LIGADA)), recibo.linhas)
        assertEquals("novo-1", runBlocking { dao.messagingBinding(chatMarina)?.clientId })
        assertEquals(1, contar(sqls, ::ehScanClients))
        // 1 consulta vem de ConversationBindings.relinkInTransaction; 0 de Gravacao.
        assertEquals(1, contar(sqls, ::ehClientPorId))
        assertEquals(0, contar(sqls, ::ehContactPreBlocks))
        assertEquals(0, contar(sqls, ::ehBindingsOfClientAll))
    }

    @Test
    fun `gravar provisorioDoMesmoTelefone avoids bindingsOfClientAll when provisional has pre-block marker`() {
        val chatOpen = "wa:" + "e1".repeat(32)
        runBlocking {
            dao.saveClient(cliente("c-prov-bloq", "Nando", "", source = "whatsapp", confirmado = false))
            dao.saveMessagingBinding(conversa(chatOpen, "Nando", clientId = "c-prov-bloq", bloqueada = false))
            dao.saveMessagingBinding(marcador(preBlockId("cliente:c-prov-bloq"), "Outro Rotulo", clientId = "c-prov-bloq"))
        }
        val nando = contato(1L, "k-nando", "Nando", num("(34) 99666-1111"))
        val nandoNovo = contato(2L, "k-nando-novo", "Nando Novo", num("(34) 99666-1111"))
        val lista = listOf(nando, nandoNovo)

        queries.clear()
        val recibo = gravar(daTela(lista, nandoNovo to MarcaContato(TipoEscolha.CLIENTE, 0)), lista)
        val sqls = queries.toList()

        val criado = recibo.linhas.filterIsInstance<LinhaImportacao.ClienteNovo>().single()
        assertNotEquals("c-prov-bloq", criado.clientId)
        assertFalse(runBlocking { dao.client("c-prov-bloq")!!.nameConfirmed })
        assertEquals(0, contar(sqls, ::ehBindingsOfClientAll))
        assertEquals(0, contar(sqls, ::ehClientPorId))
    }
}
