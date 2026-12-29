package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões do lote 0.5.97-contatos-renome-reads:
 * - leitura única de `clients` e `messaging_bindings` dentro de `db.withTransaction`;
 * - eliminação de `clientsFromContacts`, `contactPreBlocks`, `bindingsOfClientAll` e `dao.client` dentro da transação;
 * - consistência em memória entre `aprenderClientes` e `aprenderMarcadores` (tanto no `Catalogo` quanto em `clientesPorId`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
internal class ContatosRenomeSyncReads0597Test {
    private lateinit var db: AppDatabase
    private val queriesAntesDaLeitura = CopyOnWriteArrayList<String>()
    private val queriesNaTransacao = CopyOnWriteArrayList<String>()
    private val gravarQueries = AtomicBoolean(false)
    private val aposLeituraContatos = AtomicBoolean(false)

    private val dao get() = db.dao()

    private class FonteMarcada(
        private val leitura: LeituraContatos,
        private val aoLer: () -> Unit,
    ) : ContatosFonte {
        override suspend fun ler(): LeituraContatos {
            aoLer()
            return leitura
        }
    }

    @Before
    fun setUp() {
        queriesAntesDaLeitura.clear()
        queriesNaTransacao.clear()
        gravarQueries.set(false)
        aposLeituraContatos.set(false)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (!gravarQueries.get()) return@QueryCallback
                    val normalizada = normalizarSql(sql)
                    if (aposLeituraContatos.get()) {
                        queriesNaTransacao += normalizada
                    } else {
                        queriesAntesDaLeitura += normalizada
                    }
                },
                Executor { it.run() },
            )
            .build()
    }

    @After
    fun tearDown() {
        gravarQueries.set(false)
        db.close()
    }

    private fun normalizarSql(sql: String): String =
        sql.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT).removeSuffix(";")

    private fun lidos(vararg contatos: ContatoCelular, truncado: Boolean = false) =
        LeituraContatos.Lidos(contatos.toList(), truncado)

    private fun contato(chave: String, nome: String, vararg numeros: String) =
        ContatoCelular(
            chave.hashCode().toLong(),
            chave,
            nome,
            numeros.map { NumeroContato(it, null, Phone.TYPE_MOBILE, null) },
        )

    private fun trazido(
        id: String,
        nome: String,
        telefone: String,
        nomeNoWhatsApp: String?,
        apelido: String? = null,
        chave: String? = null,
    ) = ClientEntity(
        id,
        nome,
        telefone,
        encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp, apelido, chave?.let { preBlockId(it) })),
    )

    private fun marcador(id: String, rotulo: String, clientId: String? = null) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = true,
        lastSeenAt = 0L,
        blocked = true,
        pausedAt = 0L,
    )

    private fun conversa(id: String, rotulo: String, clientId: String?) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = false,
        lastSeenAt = 5_000L,
        blocked = false,
    )

    private fun origemDe(clientId: String): OrigemCliente.Contatos =
        decodeOrigem(runBlocking { dao.client(clientId) }!!.source) as OrigemCliente.Contatos

    private suspend fun sincronizarComColeta(leitura: LeituraContatos): ResultadoRenomeSync.Concluido =
        sincronizarBrutoComColeta(leitura) as ResultadoRenomeSync.Concluido

    private suspend fun sincronizarBrutoComColeta(leitura: LeituraContatos): ResultadoRenomeSync {
        queriesAntesDaLeitura.clear()
        queriesNaTransacao.clear()
        aposLeituraContatos.set(false)
        gravarQueries.set(true)
        return try {
            ContatosRenomeSync(
                db = db,
                fonte = FonteMarcada(leitura) { aposLeituraContatos.set(true) },
                temPermissao = { true },
            ).sincronizar()
        } finally {
            gravarQueries.set(false)
        }
    }

    private fun contarSelectAllClients(queries: List<String>): Int =
        queries.count { it == "select * from clients" }

    private fun contarSelectAllBindings(queries: List<String>): Int =
        queries.count { it == "select * from messaging_bindings" }

    private fun contarClientsFromContacts(queries: List<String>): Int =
        queries.count {
            it.startsWith("select ") &&
                it.contains("from clients") &&
                Regex("""source\s*=\s*'contatos'""").containsMatchIn(it)
        }

    private fun contarContactSourcesWithNames(queries: List<String>): Int =
        queries.count {
            it.startsWith("select source from clients") &&
                it.contains("where source > 'contatos\u2063'")
        }

    private fun contarContactPreBlocks(queries: List<String>): Int =
        queries.count {
            it.startsWith("select ") &&
                it.contains("from messaging_bindings") &&
                Regex("""blocked\s*=\s*1""").containsMatchIn(it) &&
                Regex("""lastseenat\s*=\s*0""").containsMatchIn(it)
        }

    private fun contarBindingsOfClientAll(queries: List<String>): Int =
        queries.count {
            it.startsWith("select ") &&
                it.contains("from messaging_bindings") &&
                Regex("""where\s+clientid\s*=""").containsMatchIn(it)
        }

    private fun contarClientById(queries: List<String>): Int =
        queries.count {
            it.startsWith("select ") &&
                it.contains("from clients") &&
                Regex("""where\s+id\s*=""").containsMatchIn(it)
        }

    private fun contarBindingById(queries: List<String>): Int =
        queries.count {
            it.startsWith("select ") &&
                it.contains("from messaging_bindings") &&
                Regex("""where\s+conversationid\s*=""").containsMatchIn(it)
        }

    @Test
    fun `sincronizar reads clients and messaging_bindings once each inside transaction`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", "Carlos Mendes", chave = "k-carlos"))
        dao.saveClient(trazido("c-diego", "Diego", "(34) 99811-2020", "Diego Costa", chave = "k-diego"))
        dao.saveClient(trazido("c-gustavo", "Gustavo", "(34) 99123-0000", "Gustavo Velho", chave = "k-gustavo"))
        dao.saveClient(ClientEntity("c-manual", "Marcos Silva", "(34) 99555-1010", null))
        dao.saveMessagingBinding(conversa("wa:conversa-gustavo", "Gustavo Velho", "c-gustavo"))
        dao.saveMessagingBinding(marcador(preBlockId("k-gelo"), "Distribuidora Gelo"))
        dao.saveMessagingBinding(marcador(preBlockId("k-diego-velho"), "Diego Costa", "c-diego"))
        dao.saveMessagingBinding(marcador(preBlockId("k-sem-dono"), "Cliente Apagado", "c-inexistente"))

        val r = sincronizarComColeta(
            lidos(
                contato("k-carlos", "Carlos Mendes Filho", "(34) 99877-1203"),
                contato("k-diego", "Diego Costa Jr", "(34) 99811-2020"),
                contato("k-gustavo", "Gustavo Outro", "(34) 99123-0000"),
                contato("k-gelo", "Gelo Distribuidora", "(34) 3232-1100"),
            ),
        )

        assertEquals(2, r.clientesAtualizados)
        assertEquals(2, r.marcadoresAtualizados)
        assertEquals("Carlos Mendes Filho", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Diego Costa Jr", origemDe("c-diego").nomeNoWhatsApp)
        assertEquals("Gustavo Velho", origemDe("c-gustavo").nomeNoWhatsApp)
        assertEquals("Gelo Distribuidora", dao.messagingBinding(preBlockId("k-gelo"))!!.displayLabel)
        assertNull(dao.messagingBinding(preBlockId("k-diego-velho")))
        assertEquals("Diego Costa Jr", dao.messagingBinding(preBlockId("k-diego"))!!.displayLabel)
        assertEquals("Cliente Apagado", dao.messagingBinding(preBlockId("k-sem-dono"))!!.displayLabel)

        // Gate pré-leitura continua rodando antes de fonte.ler().
        assertEquals(1, contarContactPreBlocks(queriesAntesDaLeitura))

        // Dentro de db.withTransaction: 1x allClients, 1x allMessagingBindings e 0x leituras redundantes.
        assertEquals(1, contarSelectAllClients(queriesNaTransacao))
        assertEquals(1, contarSelectAllBindings(queriesNaTransacao))
        assertEquals(0, contarClientsFromContacts(queriesNaTransacao))
        assertEquals(0, contarContactPreBlocks(queriesNaTransacao))
        assertEquals(0, contarBindingsOfClientAll(queriesNaTransacao))
        assertEquals(0, contarClientById(queriesNaTransacao))

        // Leituras ao vivo de messaging_bindings em aprenderMarcadores/gravarMarcador continuam ativas (3 + 1).
        assertEquals(4, contarBindingById(queriesNaTransacao))
    }

    @Test
    fun `clients only path runs one snapshot and skips marker queries`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", "Carlos Mendes", chave = "k-carlos"))

        val r = sincronizarComColeta(lidos(contato("k-carlos", "Carlos Novo", "(34) 99877-1203")))

        assertEquals(1, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Carlos Novo", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals(1, contarContactPreBlocks(queriesAntesDaLeitura))
        assertEquals(0, contarClientsFromContacts(queriesAntesDaLeitura))
        assertEquals(1, contarContactSourcesWithNames(queriesAntesDaLeitura))
        assertEquals(1, contarSelectAllClients(queriesNaTransacao))
        assertEquals(1, contarSelectAllBindings(queriesNaTransacao))
        assertEquals(0, contarClientsFromContacts(queriesNaTransacao))
        assertEquals(0, contarContactPreBlocks(queriesNaTransacao))
        assertEquals(0, contarBindingsOfClientAll(queriesNaTransacao))
        assertEquals(0, contarClientById(queriesNaTransacao))
        assertEquals(0, contarBindingById(queriesNaTransacao))
    }

    @Test
    fun `markers only path runs one snapshot and skips dao client lookup`() = runBlocking {
        dao.saveClient(ClientEntity("c-manual", "Marcos Silva", "(34) 99555-1010", null))
        val idVelho = preBlockId("k-velho")
        val idNovo = preBlockId("k-novo")
        dao.saveMessagingBinding(marcador(idVelho, "Marcos Silva", "c-manual"))

        val r = sincronizarComColeta(lidos(contato("k-novo", "Marcos Novo", "(34) 99555-1010")))

        assertEquals(0, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        assertNull(dao.messagingBinding(idVelho))
        assertEquals("Marcos Novo", dao.messagingBinding(idNovo)!!.displayLabel)
        assertEquals("c-manual", dao.messagingBinding(idNovo)!!.clientId)
        assertEquals(1, contarContactPreBlocks(queriesAntesDaLeitura))
        assertEquals(1, contarSelectAllClients(queriesNaTransacao))
        assertEquals(1, contarSelectAllBindings(queriesNaTransacao))
        assertEquals(0, contarClientsFromContacts(queriesNaTransacao))
        assertEquals(0, contarContactPreBlocks(queriesNaTransacao))
        assertEquals(0, contarBindingsOfClientAll(queriesNaTransacao))
        assertEquals(0, contarClientById(queriesNaTransacao))
    }

    @Test
    fun `aprenderClientes updating C1 to Rafael blocks unlinked marker M2 from taking Rafael`() = runBlocking {
        // Mesma pessoa nos contatos (mesmo número único): indice.nomeRepetido("rafael") é falso.
        // Logo, só o Catalogo reconstruído após aprenderClientes impede M2 de adotar "Rafael".
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99000-1111", "Carlos Antigo", chave = "k-c1"))
        val idM2 = preBlockId("k-m2")
        dao.saveMessagingBinding(marcador(idM2, "Gelo", clientId = null))

        val r = sincronizarComColeta(
            lidos(
                contato("k-c1", "Rafael", "(34) 99000-1111"),
                contato("k-m2", "Rafael", "+55 34 99000-1111"),
            ),
        )

        assertEquals(1, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals("Rafael", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Carlos Antigo", origemDe("c-carlos").apelido)
        assertEquals("Gelo", dao.messagingBinding(idM2)!!.displayLabel)
        assertTrue(dao.messagingBinding(idM2)!!.blocked)
        assertEquals(1, contarSelectAllClients(queriesNaTransacao))
        assertEquals(1, contarSelectAllBindings(queriesNaTransacao))
    }

    @Test
    fun `aprenderClientes updating C1 to Rafael blocks marker M2 of another client but allows own client marker`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99000-1111", "Carlos Antigo", chave = "k-c1"))
        dao.saveClient(ClientEntity("c-outro", "Outro", "(34) 98888-2222", null))
        val idM2Outro = preBlockId("k-m2-outro")
        dao.saveMessagingBinding(marcador(idM2Outro, "Gelo", clientId = "c-outro"))

        val rOutro = sincronizarComColeta(
            lidos(
                contato("k-c1", "Rafael", "(34) 99000-1111"),
                contato("k-m2-outro", "Rafael", "+55 34 99000-1111"),
            ),
        )

        assertEquals(1, rOutro.clientesAtualizados)
        assertEquals(0, rOutro.marcadoresAtualizados)
        assertEquals("Rafael", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Gelo", dao.messagingBinding(idM2Outro)!!.displayLabel)
        assertEquals("c-outro", dao.messagingBinding(idM2Outro)!!.clientId)

        // Quando o marcador pertence ao próprio cliente renomeado, o Catalogo atualizado não o bloqueia.
        dao.saveClient(trazido("c-ana", "Ana", "(34) 99111-2222", "Ana Antiga", chave = "k-a1"))
        val idM2Proprio = preBlockId("k-a2")
        dao.saveMessagingBinding(marcador(idM2Proprio, "Ana Antiga", clientId = "c-ana"))

        val rProprio = sincronizarComColeta(
            lidos(
                contato("k-a1", "Helena", "(34) 99111-2222"),
                contato("k-a2", "Helena", "+55 34 99111-2222"),
            ),
        )

        assertEquals(1, rProprio.clientesAtualizados)
        assertEquals(1, rProprio.marcadoresAtualizados)
        assertEquals("Helena", origemDe("c-ana").nomeNoWhatsApp)
        assertEquals("Helena", dao.messagingBinding(idM2Proprio)!!.displayLabel)
    }

    @Test
    fun `aprenderMarcadores uses updated client source from in-memory snapshot for phone fallback`() = runBlocking {
        // Antes de aprenderClientes, "Rafa Velho" é o apelido de c-carlos. Após atualizar c-carlos para
        // nomeNoWhatsApp="Rafael" e apelido="Carlos Antigo", "Rafa Velho" deixa de pertencer ao cliente.
        dao.saveClient(
            trazido("c-carlos", "Carlos", "(34) 99000-1111", "Carlos Antigo", apelido = "Rafa Velho", chave = "k-c1"),
        )
        val idVelho = preBlockId("k-velha")
        dao.saveMessagingBinding(marcador(idVelho, "Rafa Velho", clientId = "c-carlos"))

        val r = sincronizarComColeta(lidos(contato("k-c1", "Rafael", "(34) 99000-1111")))

        assertEquals(1, r.clientesAtualizados)
        assertEquals(0, r.marcadoresAtualizados)
        assertEquals(OrigemCliente.Contatos("Rafael", "Carlos Antigo", preBlockId("k-c1")), origemDe("c-carlos"))
        assertEquals("Rafa Velho", dao.messagingBinding(idVelho)!!.displayLabel)
        assertEquals(0, contarClientById(queriesNaTransacao))
        assertEquals(1, contarSelectAllClients(queriesNaTransacao))
        assertEquals(1, contarSelectAllBindings(queriesNaTransacao))
    }

    @Test
    fun `rollback after aprenderClientes leaves no stale in-memory state on retry`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99000-1111", "Carlos Antigo", chave = "k-c1"))
        val idM2 = preBlockId("k-m2")
        dao.saveMessagingBinding(marcador(idM2, "Carlos Antigo", clientId = "c-carlos"))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER aborta_renome_0597 BEFORE UPDATE ON messaging_bindings WHEN NEW.displayLabel = 'Rafael' " +
                "BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        val leitura = lidos(
            contato("k-c1", "Rafael", "(34) 99000-1111"),
            contato("k-m2", "Rafael", "+55 34 99000-1111"),
        )

        val falhou = sincronizarBrutoComColeta(leitura)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER aborta_renome_0597")

        assertEquals(ResultadoRenomeSync.Falhou, falhou)
        assertEquals("Carlos Antigo", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Carlos Antigo", dao.messagingBinding(idM2)!!.displayLabel)

        val r = sincronizarComColeta(leitura)
        assertEquals(1, r.clientesAtualizados)
        assertEquals(1, r.marcadoresAtualizados)
        assertEquals("Rafael", origemDe("c-carlos").nomeNoWhatsApp)
        assertEquals("Rafael", dao.messagingBinding(idM2)!!.displayLabel)
        assertEquals(1, contarSelectAllClients(queriesNaTransacao))
        assertEquals(1, contarSelectAllBindings(queriesNaTransacao))
    }
}
