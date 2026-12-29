package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.phonesMatchForComparison
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.scopedReminderRequestKey
import java.text.Collator
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContatosPerfBidi05100Test {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private val queries = CopyOnWriteArrayList<String>()
    private var sequencia = 0
    private val agora = 1_000_000L

    private val dao get() = db.dao()

    private class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        override suspend fun ler(): LeituraContatos = leitura
    }

    @Before
    fun setUp() {
        queries.clear()
        sequencia = 0
        ContatosProviderFalso.zerar()
        Robolectric.setupContentProvider(ContatosProviderFalso::class.java, ContactsContract.AUTHORITY)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ -> queries += sql },
                Executor { it.run() },
            )
            .build()
        db.openHelper.writableDatabase
        fonte = FonteFalsa(LeituraContatos.Lidos(emptyList(), truncado = false))
        importacao = ContatosImportacao(db, fonte, agora = { agora }, novoId = { "novo-${++sequencia}" })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun norm(sql: String): String = sql.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    private fun contar(log: List<String>, predicado: (String) -> Boolean): Int =
        log.count { predicado(norm(it)) }

    private fun ehScanMessagingBindings(s: String): Boolean =
        s == "select * from messaging_bindings" || s.startsWith("select * from messaging_bindings order by")

    private fun ehScanSessions(s: String): Boolean =
        s.startsWith("select * from conversation_sessions order by")

    private fun ehSessionClientIds(s: String): Boolean =
        s == "select distinct clientid from conversation_sessions"

    private fun ehMessagingBindingsByIds(s: String): Boolean =
        s.startsWith("select * from messaging_bindings where conversationid in")

    private fun ehBindingClientIdsForClients(s: String): Boolean =
        s.startsWith("select distinct clientid from messaging_bindings where clientid in")

    private fun ehBindingsForClientsBatch(s: String): Boolean =
        s.startsWith("select * from messaging_bindings where clientid in") && s.contains("blocked = 0")

    private fun ehClientPorId(s: String): Boolean =
        s.startsWith("select * from clients where id =") || s.startsWith("select * from clients where id=?")

    private fun ehClientsByIds(s: String): Boolean =
        s.startsWith("select * from clients where id in")

    private fun ehBindingsOfClientAll(s: String): Boolean =
        s.startsWith("select * from messaging_bindings where clientid") && !s.contains("blocked")

    private fun ehBindingsForClient(s: String): Boolean =
        (
            s.startsWith("select * from messaging_bindings where clientid = ?") ||
                s.startsWith("select * from messaging_bindings where clientid=?")
            ) && s.contains("blocked")

    private fun ehSessionCount(s: String): Boolean =
        s.startsWith("select count(*) from conversation_sessions where clientid")

    private fun linha(
        id: Long,
        lookup: String,
        nome: String,
        numero: String?,
        normalizado: String? = null,
    ): Map<String, Any?> = mapOf(
        Phone.CONTACT_ID to id,
        Phone.LOOKUP_KEY to lookup,
        Phone.DISPLAY_NAME_PRIMARY to nome,
        Phone.NUMBER to numero,
        Phone.NORMALIZED_NUMBER to normalizado,
        Phone.TYPE to Phone.TYPE_MOBILE,
        Phone.LABEL to null,
    )

    private fun num(texto: String, normalizado: String? = null): NumeroContato =
        NumeroContato(texto, normalizado, Phone.TYPE_MOBILE, null)

    private fun contato(id: Long, chave: String, nome: String, vararg numeros: NumeroContato): ContatoCelular =
        ContatoCelular(id, chave, nome, numeros.toList())

    private fun cliente(id: String, nome: String, telefone: String): ClientEntity =
        ClientEntity(id = id, name = nome, phone = telefone, source = null, nameConfirmed = true)

    private fun conversa(id: String, rotulo: String, clientId: String? = null, bloqueada: Boolean = false): MessagingBindingEntity =
        MessagingBindingEntity(
            conversationId = id,
            displayLabel = rotulo,
            clientId = clientId,
            paused = bloqueada,
            lastSeenAt = 5_000L,
            automationSince = 7L,
            blocked = bloqueada,
        )

    private fun daTela(
        contatos: List<ContatoCelular>,
        vararg marcas: Pair<ContatoCelular, MarcaContato>,
    ): ContatosEscolhas = runBlocking {
        val lista = reconhecerContatos(
            contatos,
            db.clientesDao().allClients(),
            db.clientesDao().allMessagingBindings(),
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

    private fun gravar(escolhas: ContatosEscolhas, agenda: List<ContatoCelular>): ReciboImportacao = runBlocking {
        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)
        (importacao.gravar(escolhas) as ResultadoGravacao.Gravado).recibo
    }

    private fun prever(recibo: ReciboImportacao): EfeitoDesfazer =
        runBlocking { importacao.preverDesfazer(recibo) }

    private fun desfazer(recibo: ReciboImportacao): EfeitoDesfazer =
        runBlocking { (importacao.desfazer(recibo) as ResultadoDesfazer.Desfeito).efeito }

    private fun semearAgendamentoDeOutro(outroId: String, appointmentId: String) = runBlocking {
        dao.saveClient(cliente(outroId, "Outro Dono", "(34) 98800-0001"))
        dao.saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
        dao.saveProfessional(ProfessionalEntity("p1", "Ana"))
        dao.saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
        dao.insertAppointment(
            AppointmentEntity(
                id = appointmentId,
                clientId = outroId,
                professionalId = "p1",
                serviceId = "s1",
                startsAtEpochMs = agora + 3_600_000L,
                endsAtEpochMs = agora + 5_400_000L,
                status = "CONFIRMED",
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `numeroNormalizadoConfiavel strips bidi marks and rejects invalid plus 55`() {
        assertNull(numeroNormalizadoConfiavel("\u200E+55 99999-1234"))
        assertNull(numeroNormalizadoConfiavel("\u202A+55 99999-1234\u202C"))
        assertEquals("+1 555 123 4567", numeroNormalizadoConfiavel("\u200E+1 555 123 4567"))
        val marcas = "\u200B\u200C\u200D\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2060\u2066\u2067\u2068\u2069\uFEFF"
        assertEquals("+1 555 123 4567", numeroNormalizadoConfiavel("  $marcas+1 555 123 4567$marcas  "))
        assertNull(numeroNormalizadoConfiavel(marcas))
    }

    @Test(timeout = 30_000)
    fun `reader rejects bidi prefixed plus 55 without ddd and cleans foreign phone`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1L, "k-br-invalido", "Sem DDD", "\u200E+55 99999-1234", null),
            linha(2L, "k-br-invalido-norm", "Sem DDD Norm", "\u200E+55 99999-1234", "\u200F+55 99999-1234"),
            linha(3L, "k-estrangeiro", "Estrangeiro", "\u200E+1 555 123 4567", "\u2066+15551234567\u2069"),
        )
        val leitor = AndroidContatosFonte(ApplicationProvider.getApplicationContext<Context>().contentResolver)
        val lidos = runBlocking { leitor.ler() } as LeituraContatos.Lidos

        assertEquals(listOf("k-estrangeiro"), lidos.contatos.map { it.chave })
        val numero = lidos.contatos.single().numeros.single()
        assertEquals("+1 555 123 4567", numero.numero)
        assertEquals("+15551234567", numero.numeroNormalizado)
        assertTrue(phonesMatchForComparison(numero.numero, "+1 555 123 4567"))
        val esperado = num("+1 555 123 4567")
        assertTrue(mesmoTelefone(numero, esperado))
        assertTrue(mesmoTelefoneSemDuvidaDeDdd(numero, esperado))
    }

    @Test(timeout = 30_000)
    fun `reader drops bidi only phone and cleans marks inside valid brazilian phone`() {
        ContatosProviderFalso.linhas = listOf(
            linha(1L, "k-so-bidi", "So Bidi", "\u200E\u200F\u2060\u2066\u2069\uFEFF", null),
            linha(2L, "k-limpo", "Valido", " \u202A+55 \u200B\u200D34 99811-2020\u202C ", "\uFEFF+5534998112020\u200E"),
        )
        val leitor = AndroidContatosFonte(ApplicationProvider.getApplicationContext<Context>().contentResolver)
        val lidos = runBlocking { leitor.ler() } as LeituraContatos.Lidos

        assertEquals(listOf("k-limpo"), lidos.contatos.map { it.chave })
        val numero = lidos.contatos.single().numeros.single()
        assertEquals("+55 34 99811-2020", numero.numero)
        assertEquals("+5534998112020", numero.numeroNormalizado)
        assertTrue(phonesMatchForComparison(numero.numero, "(34) 99811-2020"))
    }

    @Test(timeout = 30_000)
    fun `telefoneSemConflitoNosMarcados blocks when all match or same person`() {
        val chat = "wa:" + "1".repeat(64)
        val joao = contato(1L, "k-joao", "Joao", num("(34) 99000-1111"))
        val amigo = contato(2L, "k-amigo", "Amigo Joao", num("+55 34 99000-1111"))
        runBlocking { dao.saveMessagingBinding(conversa(chat, "+55 34 99000-1111")) }

        val recibo = gravar(
            daTela(listOf(joao, amigo), joao to MarcaContato(TipoEscolha.BLOQUEAR), amigo to MarcaContato(TipoEscolha.BLOQUEAR)),
            listOf(joao, amigo),
        )
        assertEquals(2, recibo.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding(chat) }!!.blocked)

        val chat2 = "wa:" + "2".repeat(64)
        val joao1 = contato(10L, "k-j1", "Joao Mesmo", num("(34) 99111-2222"))
        val joao2 = contato(11L, "k-j2", "Joao Mesmo", num("+55 34 99111-2222"))
        runBlocking { dao.saveMessagingBinding(conversa(chat2, "+55 34 99111-2222")) }
        val r2 = gravar(
            daTela(listOf(joao1, joao2), joao1 to MarcaContato(TipoEscolha.BLOQUEAR), joao2 to MarcaContato(TipoEscolha.BLOQUEAR)),
            listOf(joao1, joao2),
        )
        assertEquals(1, r2.bloqueados)
        assertTrue(runBlocking { dao.messagingBinding(chat2) }!!.blocked)
    }

    @Test(timeout = 30_000)
    fun `telefoneSemConflitoNosMarcados handles no ddd conflict and distinct ddd`() {
        // Sem DDD em outro contato marcado como Cliente gera conflito com (34) 99000-1111.
        val chatConflito = "wa:" + "3".repeat(64)
        val joao = contato(1L, "k-joao-b", "Joao", num("(34) 99000-1111"))
        val outroSemDdd = contato(2L, "k-outro-sem-ddd", "Outro", num("99000-1111"))
        runBlocking { dao.saveMessagingBinding(conversa(chatConflito, "+55 34 99000-1111")) }
        gravar(
            daTela(
                listOf(joao, outroSemDdd),
                joao to MarcaContato(TipoEscolha.BLOQUEAR),
                outroSemDdd to MarcaContato(TipoEscolha.CLIENTE, 0),
            ),
            listOf(joao, outroSemDdd),
        )
        assertFalse(runBlocking { dao.messagingBinding(chatConflito) }!!.blocked)

        // Com numeroNormalizado de DDD 11 no outro contato, nao conflita com (34) 99222-3333.
        val chatLivre = "wa:" + "4".repeat(64)
        val maria = contato(3L, "k-maria-b", "Maria", num("(34) 99222-3333"))
        val outroDdd11 = contato(4L, "k-outro-11", "Outro Onze", num("99222-3333", "+5511992223333"))
        runBlocking { dao.saveMessagingBinding(conversa(chatLivre, "+55 34 99222-3333")) }
        gravar(
            daTela(
                listOf(maria, outroDdd11),
                maria to MarcaContato(TipoEscolha.BLOQUEAR),
                outroDdd11 to MarcaContato(TipoEscolha.CLIENTE, 0),
            ),
            listOf(maria, outroDdd11),
        )
        assertTrue(runBlocking { dao.messagingBinding(chatLivre) }!!.blocked)
    }

    @Test(timeout = 30_000)
    fun `telefoneSemConflitoNosMarcados rejects contact without ddd against phone label`() {
        val chat = "wa:" + "5".repeat(64)
        val bruno = contato(1L, "k-bruno", "Bruno Sem Ddd", num("99333-4444"))
        runBlocking { dao.saveMessagingBinding(conversa(chat, "+55 34 99333-4444")) }

        val recibo = gravar(daTela(listOf(bruno), bruno to MarcaContato(TipoEscolha.BLOQUEAR)), listOf(bruno))

        assertEquals(1, recibo.bloqueados)
        assertFalse(runBlocking { dao.messagingBinding(chat) }!!.blocked)
        assertNotNull(runBlocking { dao.messagingBinding(preBlockId("k-bruno")) })
    }

    @Test(timeout = 30_000)
    fun `telefoneSemConflitoNosMarcados handles 1000 marked contacts and 50 phone chats`() {
        val agenda = (0 until 1000).map { i ->
            val bloco = "%04d".format(i)
            contato(i.toLong() + 1L, "k-perf-$bloco", "Contato $bloco", num("(34) 99810-$bloco"))
        }
        val chats = (0 until 50).map { i ->
            val bloco = "%04d".format(i * 20)
            val id = "wa:" + "%064x".format(i + 1)
            id to "+55 34 99810-$bloco"
        }
        runBlocking {
            for ((id, rotulo) in chats) dao.saveMessagingBinding(conversa(id, rotulo))
        }
        val marcas = agenda.map { it to MarcaContato(TipoEscolha.BLOQUEAR) }.toTypedArray()
        val recibo = gravar(daTela(agenda, *marcas), agenda)

        assertEquals(1000, recibo.bloqueados)
        runBlocking {
            for ((id, _) in chats) {
                assertTrue("conversa $id deveria estar bloqueada", dao.messagingBinding(id)!!.blocked)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `preverDesfazer and desfazer align for isolated pending and done reminders`() {
        semearAgendamentoDeOutro("c-outro", "ap-1")
        val alice = contato(1L, "k-alice", "Alice Pendente", num("(34) 99400-0001"))
        val bia = contato(2L, "k-bia", "Bia Concluida", num("(34) 99400-0002"))
        val carla = contato(3L, "k-carla", "Carla Cancelada", num("(34) 99400-0003"))
        val agenda = listOf(alice, bia, carla)
        val recibo = gravar(
            daTela(
                agenda,
                alice to MarcaContato(TipoEscolha.CLIENTE, 0),
                bia to MarcaContato(TipoEscolha.CLIENTE, 0),
                carla to MarcaContato(TipoEscolha.CLIENTE, 0),
            ),
            agenda,
        )
        val idAlice = recibo.clientes.first { it.cliente.name == "Alice Pendente" }.cliente.id
        val idBia = recibo.clientes.first { it.cliente.name == "Bia Concluida" }.cliente.id
        val idCarla = recibo.clientes.first { it.cliente.name == "Carla Cancelada" }.cliente.id
        runBlocking {
            dao.insertReminder(ReminderEntity("r-p", "ap-1", agora + 10_000L, "PENDING", scopedReminderRequestKey("k1", idAlice)))
            dao.insertReminder(ReminderEntity("r-d", "ap-1", agora + 20_000L, "DONE", scopedReminderRequestKey("k2", idBia)))
            dao.insertReminder(ReminderEntity("r-c", "ap-1", agora + 30_000L, "CANCELLED", scopedReminderRequestKey("k3", idCarla)))
        }

        val previsao = prever(recibo)
        val efeito = desfazer(recibo)

        assertEquals(previsao, efeito)
        assertEquals(listOf("Carla Cancelada"), efeito.saem)
        assertEquals(listOf("Alice Pendente", "Bia Concluida"), efeito.ficamComoEstao)
        runBlocking {
            assertNotNull(dao.client(idAlice))
            assertNotNull(dao.client(idBia))
            assertNull(dao.client(idCarla))
        }
    }

    @Test(timeout = 30_000)
    fun `preverDesfazer and desfazer batch clients bindings sessions and photo groups`() {
        val novos = (1..20).map { i ->
            val s = "%02d".format(i)
            contato(i.toLong(), "k-cli-$s", "Novo $s", num("(34) 99500-00$s"))
        }
        val bloqs = (1..10).map { i ->
            val s = "%02d".format(i)
            contato(100L + i, "k-bloq-$s", "Bloq $s", num("(34) 99501-00$s"))
        }
        val zaps = (1..5).map { i ->
            val s = "%02d".format(i)
            contato(200L + i, "k-zap-$s", "Zap $s", num("(34) 99502-00$s"))
        }
        runBlocking {
            for (i in 1..10) {
                val s = "%02d".format(i)
                val cid = "c-bloq-$s"
                dao.saveClient(cliente(cid, "Bloq $s", "(34) 98701-00$s"))
                dao.saveMessagingBinding(conversa("wa:" + "a$s".repeat(21) + "a", "Bloq $s", clientId = cid))
            }
            for (i in 1..5) {
                val s = "%02d".format(i)
                val cid = "c-zap-$s"
                dao.saveClient(cliente(cid, "Zap $s", ""))
                dao.saveMessagingBinding(conversa("wa:" + "b$s".repeat(21) + "b", "Zap $s", clientId = cid))
            }
        }
        val agenda = novos + bloqs + zaps
        val marcas = novos.map { it to MarcaContato(TipoEscolha.CLIENTE, 0) } +
            bloqs.map { it to MarcaContato(TipoEscolha.BLOQUEAR) }
        val recibo = gravar(daTela(agenda, *marcas.toTypedArray()), agenda)
        // Sessao isolada em um dos clientes novos para exercitar clienteTemSessao em lote.
        val novoComSessao = recibo.clientes.first().cliente.id
        runBlocking {
            dao.saveConversation(
                ConversationSessionEntity("wa:" + "9".repeat(64), novoComSessao, "BOOK", null, null, null, null, false, agora, "bk"),
            )
        }

        queries.clear()
        val previsao = prever(recibo)
        val sqlPrevisao = queries.toList()
        assertEquals(0, contar(sqlPrevisao, ::ehScanMessagingBindings))
        assertEquals(0, contar(sqlPrevisao, ::ehScanSessions))
        assertEquals(1, contar(sqlPrevisao, ::ehSessionClientIds))
        assertEquals(1, contar(sqlPrevisao, ::ehMessagingBindingsByIds))
        assertEquals(1, contar(sqlPrevisao, ::ehBindingClientIdsForClients))
        assertEquals(1, contar(sqlPrevisao, ::ehBindingsForClientsBatch))
        assertEquals(1, contar(sqlPrevisao, ::ehClientsByIds))
        assertEquals(0, contar(sqlPrevisao, ::ehClientPorId))
        assertEquals(0, contar(sqlPrevisao, ::ehBindingsOfClientAll))
        assertEquals(0, contar(sqlPrevisao, ::ehBindingsForClient))
        assertEquals(0, contar(sqlPrevisao, ::ehSessionCount))

        queries.clear()
        val efeito = desfazer(recibo)
        val sqlDesfazer = queries.toList()
        assertEquals(previsao, efeito)
        assertEquals(19, efeito.saem.size)
        assertEquals(6, efeito.continuamSemTelefone.size)
        assertEquals(10, efeito.desbloqueados.size)
        assertEquals(0, contar(sqlDesfazer, ::ehScanMessagingBindings))
        assertEquals(0, contar(sqlDesfazer, ::ehScanSessions))
        assertEquals(1, contar(sqlDesfazer, ::ehSessionClientIds))
        assertEquals(1, contar(sqlDesfazer, ::ehMessagingBindingsByIds))
        assertEquals(1, contar(sqlDesfazer, ::ehBindingClientIdsForClients))
        assertEquals(1, contar(sqlDesfazer, ::ehBindingsForClientsBatch))
        assertEquals(1, contar(sqlDesfazer, ::ehClientsByIds))
        // 19 vindos de ClientesAcoes.removerCliente (0 de Desfazimento.desfazerCliente).
        assertEquals(19, contar(sqlDesfazer, ::ehBindingsOfClientAll))
        assertEquals(0, contar(sqlDesfazer, ::ehSessionCount))
        // Sem chamada dupla a podeDesfazerBloqueios: apenas 1 consulta de bindingsForClient por foto em desfazerBloqueios.
        assertEquals(10, contar(sqlDesfazer, ::ehBindingsForClient))
    }

    @Test(timeout = 30_000)
    fun `ordenarContatosPorNome matches pt br collator key and tie breaks`() {
        assertTrue(ordenarContatosPorNome(emptyList()).isEmpty())
        val unico = contato(1L, "k-1", "Unico", num("(34) 99000-0001"))
        assertEquals(listOf(unico), ordenarContatosPorNome(listOf(unico)))

        val entrada = listOf(
            contato(1L, "k-z", "Zeca", num("(34) 99000-0001")),
            contato(2L, "k-c1", "Cesar", num("(34) 99000-0002")),
            contato(3L, "k-c2", "César", num("(34) 99000-0003")),
            contato(4L, "k-ana-min", "ana", num("(34) 99000-0004")),
            contato(5L, "k-ana-b", "Ana", num("(34) 99000-0005")),
            contato(6L, "k-ana-a", "Ana", num("(34) 99000-0006")),
            contato(7L, "k-agata", "Ágata", num("(34) 99000-0007")),
            contato(8L, "k-andre", "André", num("(34) 99000-0008")),
            contato(9L, "k-bruno", "bruno", num("(34) 99000-0009")),
            contato(10L, "k-caio", "Caio", num("(34) 99000-0010")),
            contato(11L, "k-ced", "Çedro", num("(34) 99000-0011")),
            contato(12L, "k-erica", "Érica", num("(34) 99000-0012")),
        )
        val collator = Collator.getInstance(Locale.forLanguageTag("pt-BR")).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
        val esperado = entrada.sortedWith { a, b ->
            collator.compare(a.nome, b.nome).takeIf { it != 0 }
                ?: a.nome.compareTo(b.nome).takeIf { it != 0 }
                ?: a.chave.compareTo(b.chave)
        }
        val obtido = ordenarContatosPorNome(entrada)
        assertEquals(esperado.map { it.chave }, obtido.map { it.chave })
        assertEquals(listOf("k-agata", "k-ana-a", "k-ana-b", "k-ana-min", "k-andre", "k-bruno", "k-caio", "k-ced", "k-c1", "k-c2", "k-erica", "k-z"), obtido.map { it.chave })
    }

    @Test(timeout = 30_000)
    fun `escolhasValidas matches collided keys with escaped separators`() {
        val c1 = contato(1L, "k%#1", "Alice", num("(34) 99600-0001"))
        val c2 = contato(2L, "k%#1", "Bruno", num("(34) 99600-0002"))
        val lista = reconhecerContatos(listOf(c1, c2), emptyList(), emptyList(), truncado = false)
        val colididas = chavesColididas(lista)
        assertEquals(setOf("k%#1"), colididas)
        val marcas = mapOf(
            lista[0].chaveUi(colididas) to MarcaContato(TipoEscolha.CLIENTE, 0),
            lista[1].chaveUi(colididas) to MarcaContato(TipoEscolha.BLOQUEAR),
        )
        val validas = escolhasValidas(lista, marcas)
        assertEquals(listOf("Alice" to TipoEscolha.CLIENTE, "Bruno" to TipoEscolha.BLOQUEAR), validas.map { it.contato.contato.nome to it.tipo })
    }
}
