package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.decodeOrigem
import com.barberflow.app.contatos.devolvidaEventKey
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.reconhecerNaPrimeiraMensagem
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * Regressoes de performance, corretude e TOCTOU do lote 0.5.108 (`05108-perf-reconhecimento-e-batch-omp`):
 * - `EXPLAIN QUERY PLAN` (antes e depois de `ANALYZE`) das novas queries em `ClientesDao` e `BarberDao`;
 * - `ConversationBindings.observe` com 500 clientes importados (0 queries em `clients` dentro da transacao para
 *   desconhecido novo, apelido com emoji > U+2063, nome > 120 chars, ambiguidade entre homonimos com 1 vinculado
 *   e 1 livre, e corridas reais de TOCTOU durante `fonte.ler()`);
 * - `OperationalMessageProcessor.process` com lote de 25 mensagens (batch de `inbound_events` e `outbox` dentro da
 *   transacao), janela de cegueira (`blindActive`), chunking <= 500 em `resolveOperationalReceivedAt` e
 *   `recordFutureSkewSilence`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PerfReconhecimentoEBatchOmp05108Test {
    private data class CapturedQuery(
        val sql: String,
        val bindArgs: List<Any?>,
        val inTransaction: Boolean,
    )

    private inner class FonteControlada(
        private val aoLer: suspend () -> LeituraContatos,
    ) : ContatosFonte {
        var chamadas = 0
        var lidaDentroDeTransacao = false

        override suspend fun ler(): LeituraContatos {
            chamadas++
            if (db.inTransaction()) lidaDentroDeTransacao = true
            return aoLer()
        }
    }

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val capturedQueries = CopyOnWriteArrayList<CapturedQuery>()

    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var fake: FakeMessagingAdapter
    private var fonteAnterior: ContatosFonte? = null

    @Before
    fun setUp() = runBlocking {
        fonteAnterior = FonteDeContatos.atual
        capturedQueries.clear()
        lateinit var dbRef: AppDatabase
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, bindArgs ->
                    if (!sql.contains("room_table_modification_log", ignoreCase = true)) {
                        capturedQueries.add(CapturedQuery(sql, bindArgs.toList(), dbRef.inTransaction()))
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbRef = db
        db.openHelper.writableDatabase
        bindings = ConversationBindings(db)
        fake = FakeMessagingAdapter()
        FonteDeContatos.atual = FonteControlada { LeituraContatos.Lidos(emptyList(), truncado = false) }
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After
    fun tearDown() {
        FonteDeContatos.atual = fonteAnterior
        db.close()
    }

    private fun chatId(seed: Int): String = "wa:" + "%064x".format(seed)

    private fun celular(
        nome: String,
        numero: String,
        chave: String = "lk-$nome",
        id: Long = chave.hashCode().toLong(),
    ): ContatoCelular = ContatoCelular(
        contactId = id,
        chave = chave,
        nome = nome,
        numeros = listOf(NumeroContato(numero, null, 2, null)),
    )

    private suspend fun captureSingleSelectForTable(
        table: String,
        block: suspend () -> Unit,
    ): CapturedQuery {
        capturedQueries.clear()
        block()
        val tablePattern = Regex("""\bFROM\s+${Regex.escape(table)}\b""", RegexOption.IGNORE_CASE)
        val selects = capturedQueries.filter {
            val trimmed = it.sql.trimStart()
            trimmed.startsWith("SELECT", ignoreCase = true) && tablePattern.containsMatchIn(trimmed)
        }
        assertEquals("Esperava exatamente 1 SELECT em $table capturado: $selects", 1, selects.size)
        return selects.single()
    }

    private fun explainQueryPlan(sqlite: SupportSQLiteDatabase, captured: CapturedQuery): String {
        val nonNullArgs: Array<Any> = captured.bindArgs.map { requireNotNull(it) }.toTypedArray()
        val query = if (nonNullArgs.isEmpty()) {
            SimpleSQLiteQuery("EXPLAIN QUERY PLAN ${captured.sql}")
        } else {
            SimpleSQLiteQuery("EXPLAIN QUERY PLAN ${captured.sql}", nonNullArgs)
        }
        val lines = mutableListOf<String>()
        sqlite.query(query).use { cursor ->
            val detailIdx = cursor.getColumnIndexOrThrow("detail")
            while (cursor.moveToNext()) {
                lines.add(cursor.getString(detailIdx))
            }
        }
        return lines.joinToString("\n")
    }

    private fun countQueriesMatching(
        regex: Regex,
        inTransactionOnly: Boolean? = null,
    ): List<CapturedQuery> = capturedQueries.filter { q ->
        (inTransactionOnly == null || q.inTransaction == inTransactionOnly) &&
            regex.containsMatchIn(q.sql)
    }

    // ---- 1. EXPLAIN QUERY PLAN (antes e depois de ANALYZE) -----------------------------------------------------------

    @Test(timeout = 30_000)
    fun `EXPLAIN QUERY PLAN uses covering index, source seek and PK seeks before and after ANALYZE`() = runBlocking {
        val dao = db.dao()
        val clientesDao = db.clientesDao()
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        val targetSource = requireNotNull(
            encodeOrigem(OrigemCliente.Contatos("Alvo Plano", null, preBlockId("lk-alvo-plano"))),
        )
        db.withTransaction {
            val clientsSeed = mutableListOf<ClientEntity>()
            for (i in 0 until 200) {
                clientsSeed += ClientEntity("man-$i", "Manual $i", "34 99100-${"%04d".format(i)}", source = null)
            }
            for (i in 0 until 100) {
                clientsSeed += ClientEntity("wa-$i", "Robo $i", "34 99200-${"%04d".format(i)}", source = "whatsapp")
            }
            for (i in 0 until 50) {
                clientsSeed += ClientEntity("cp-$i", "Contato Puro $i", "34 99300-${"%04d".format(i)}", source = "contatos")
            }
            for (i in 0 until 40) {
                clientsSeed += ClientEntity(
                    "ch-$i",
                    "Contato Hash $i",
                    "34 99400-${"%04d".format(i)}",
                    source = encodeOrigem(OrigemCliente.Contatos(null, null, preBlockId("lk-hash-$i"))),
                )
            }
            for (i in 0 until 9) {
                clientsSeed += ClientEntity(
                    "cn-$i",
                    "Contato Nome $i",
                    "34 99500-${"%04d".format(i)}",
                    source = encodeOrigem(OrigemCliente.Contatos("Contato Nome $i", null, preBlockId("lk-nome-$i"))),
                )
            }
            clientsSeed += ClientEntity("cn-target", "Alvo Plano", "34 99500-9999", source = targetSource)
            dao.saveClients(clientsSeed)

            val inboundSeed = (0 until 400).map { i -> InboundEventEntity("ev-plan-$i", clock - i * 1_000L) }
            dao.insertEvents(inboundSeed)

            val chat = chatId(100)
            for (i in 0 until 400) {
                dao.enqueue(OutboxEntity("ob-plan-$i", chat, "Msg $i", "dk-plan-$i", state = "SENT", attempts = 1))
            }
        }

        val clientsScan = Regex("""\bSCAN (?:TABLE )?clients\b""")
        val inboundScan = Regex("""\bSCAN (?:TABLE )?inbound_events\b""")
        val outboxScan = Regex("""\bSCAN (?:TABLE )?outbox\b""")
        val inboundPkSeek = Regex("""\bSEARCH (?:TABLE )?inbound_events USING (?:COVERING )?(?:INDEX|PRIMARY KEY)\b.*\beventKey=\?""")
        val outboxPkSeek = Regex("""\bSEARCH (?:TABLE )?outbox USING (?:COVERING )?(?:INDEX|PRIMARY KEY)\b.*\bid=\?""")

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            var sources: List<String> = emptyList()
            val sourcesCaptured = captureSingleSelectForTable("clients") {
                sources = clientesDao.contactSourcesWithNames()
            }
            assertEquals("contactSourcesWithNames ($phase) deve retornar so os 10 com nome", 10, sources.size)
            assertTrue("contactSourcesWithNames ($phase) deve incluir targetSource", targetSource in sources)
            val sourcesPlan = explainQueryPlan(readable, sourcesCaptured)
            assertTrue(
                "contactSourcesWithNames ($phase) deve usar COVERING INDEX index_clients_source: $sourcesPlan",
                sourcesPlan.contains("COVERING INDEX index_clients_source"),
            )
            assertFalse(
                "contactSourcesWithNames ($phase) nao deve fazer SCAN em clients: $sourcesPlan",
                clientsScan.containsMatchIn(sourcesPlan),
            )

            var bySource: List<ClientEntity> = emptyList()
            val bySourceCaptured = captureSingleSelectForTable("clients") {
                bySource = clientesDao.clientsBySource(targetSource)
            }
            assertEquals("clientsBySource ($phase)", listOf("cn-target"), bySource.map { it.id })
            val bySourcePlan = explainQueryPlan(readable, bySourceCaptured)
            assertTrue(
                "clientsBySource ($phase) deve fazer index seek em index_clients_source: $bySourcePlan",
                Regex("""\bSEARCH (?:TABLE )?clients USING INDEX index_clients_source\b""").containsMatchIn(bySourcePlan),
            )
            assertFalse(
                "clientsBySource ($phase) nao deve fazer SCAN em clients: $bySourcePlan",
                clientsScan.containsMatchIn(bySourcePlan),
            )

            var inboundRows: List<InboundEventEntity> = emptyList()
            val inboundCaptured = captureSingleSelectForTable("inbound_events") {
                inboundRows = dao.inboundEventsByKeys(listOf("ev-plan-1", "ev-plan-200", "ev-plan-399"))
            }
            assertEquals("inboundEventsByKeys ($phase)", setOf("ev-plan-1", "ev-plan-200", "ev-plan-399"), inboundRows.map { it.eventKey }.toSet())
            val inboundPlan = explainQueryPlan(readable, inboundCaptured)
            assertTrue(
                "inboundEventsByKeys ($phase) deve fazer PK seek: $inboundPlan",
                inboundPkSeek.containsMatchIn(inboundPlan),
            )
            assertFalse(
                "inboundEventsByKeys ($phase) nao deve fazer SCAN em inbound_events: $inboundPlan",
                inboundScan.containsMatchIn(inboundPlan),
            )

            var outboxRows: List<OutboxEntity> = emptyList()
            val outboxCaptured = captureSingleSelectForTable("outbox") {
                outboxRows = dao.outboxMessagesByIds(listOf("ob-plan-1", "ob-plan-200", "ob-plan-399"))
            }
            assertEquals("outboxMessagesByIds ($phase)", setOf("ob-plan-1", "ob-plan-200", "ob-plan-399"), outboxRows.map { it.id }.toSet())
            val outboxPlan = explainQueryPlan(readable, outboxCaptured)
            assertTrue(
                "outboxMessagesByIds ($phase) deve fazer PK seek: $outboxPlan",
                outboxPkSeek.containsMatchIn(outboxPlan),
            )
            assertFalse(
                "outboxMessagesByIds ($phase) nao deve fazer SCAN em outbox: $outboxPlan",
                outboxScan.containsMatchIn(outboxPlan),
            )
        }
    }

    // ---- 2. ConversationBindings.observe (500 clientes, emoji > U+2063, >120 chars, ambiguidade, TOCTOU) -------------

    private suspend fun seed500ImportedClients() {
        db.withTransaction {
            val seed = ArrayList<ClientEntity>(500)
            for (i in 0 until 250) {
                seed += ClientEntity(
                    id = "imp-hash-$i",
                    name = "Importado Hash $i",
                    phone = "34 99600-${"%04d".format(i)}",
                    source = encodeOrigem(OrigemCliente.Contatos(null, null, preBlockId("lk-imp-hash-$i"))),
                )
            }
            for (i in 0 until 100) {
                seed += ClientEntity(
                    id = "imp-puro-$i",
                    name = "Importado Puro $i",
                    phone = "34 99700-${"%04d".format(i)}",
                    source = "contatos",
                )
            }
            for (i in 0 until 150) {
                seed += ClientEntity(
                    id = "imp-nome-$i",
                    name = "Importado Nome $i",
                    phone = "34 99800-${"%04d".format(i)}",
                    source = encodeOrigem(OrigemCliente.Contatos("Importado Nome $i", null, preBlockId("lk-imp-nome-$i"))),
                )
            }
            db.dao().saveClients(seed)
        }
    }

    @Test(timeout = 30_000)
    fun `observe unknown sender with 500 imported clients makes zero clients queries inside transaction`() = runBlocking {
        seed500ImportedClients()
        val fonte = FonteControlada { LeituraContatos.Lidos(emptyList(), truncado = false) }
        FonteDeContatos.atual = fonte

        capturedQueries.clear()
        val novoChat = chatId(201)
        bindings.observe(novoChat, "Desconhecido Total", clock)

        val binding = requireNotNull(bindings.get(novoChat))
        assertNull("desconhecido novo nao deve vincular a nenhum cliente", binding.clientId)
        assertFalse(binding.blocked)
        assertEquals("agenda nao deve ser lida para desconhecido sem candidato", 0, fonte.chamadas)

        val clientsTablePattern = Regex("""\b(?:FROM|JOIN|INTO|UPDATE)\s+clients\b""", RegexOption.IGNORE_CASE)
        val clientsInTx = countQueriesMatching(clientsTablePattern, inTransactionOnly = true)
        assertEquals(
            "Desconhecido novo deve fazer 0 queries em clients dentro da transacao: $clientsInTx",
            0,
            clientsInTx.size,
        )

        val clientsOutsideTx = countQueriesMatching(Regex("""\bFROM\s+clients\b""", RegexOption.IGNORE_CASE), inTransactionOnly = false)
        assertEquals("Fora da transacao deve haver apenas a consulta covering index em clients: $clientsOutsideTx", 1, clientsOutsideTx.size)
        assertTrue(
            "Consulta fora da transacao deve projetar somente source (contactSourcesWithNames): ${clientsOutsideTx.single().sql}",
            clientsOutsideTx.single().sql.trimStart().startsWith("SELECT source FROM clients", ignoreCase = true),
        )
    }

    @Test(timeout = 30_000)
    fun `observe recognizes emoji alias above U+2063 and name longer than 120 chars among 500 imported clients`() = runBlocking {
        seed500ImportedClients()
        val emojiAlias = "😎 Carlinhos VIP"
        val emojiHash = preBlockId("lk-emoji-vip")
        val longName128 = "Mariana " + "x".repeat(120)
        val longHash = preBlockId("lk-long-128")

        db.dao().saveClients(
            listOf(
                ClientEntity(
                    id = "cli-emoji-alias",
                    name = "Carlos Eduardo",
                    phone = "34 99123-4567",
                    source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = null, apelido = emojiAlias, chaveHash = emojiHash)),
                ),
                ClientEntity(
                    id = "cli-long-128",
                    name = "Mariana Longa",
                    phone = "34 99222-3344",
                    source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = longName128, apelido = null, chaveHash = longHash)),
                ),
            ),
        )

        val fonte = FonteControlada {
            LeituraContatos.Lidos(
                listOf(
                    celular(emojiAlias, "(34) 99123-4567", chave = "lk-emoji-vip", id = 9001L),
                    celular(longName128, "(34) 99222-3344", chave = "lk-long-128", id = 9002L),
                ),
                truncado = false,
            )
        }
        FonteDeContatos.atual = fonte

        val chatEmoji = chatId(202)
        bindings.observe(chatEmoji, emojiAlias, clock)
        val boundEmoji = requireNotNull(bindings.get(chatEmoji))
        assertEquals("apelido com emoji (> U+2063) deve ser reconhecido", "cli-emoji-alias", boundEmoji.clientId)
        assertFalse(boundEmoji.blocked)
        assertEquals(
            OrigemCliente.Contatos(nomeNoWhatsApp = null, apelido = emojiAlias, chaveHash = emojiHash),
            decodeOrigem(db.dao().client("cli-emoji-alias")!!.source),
        )

        val chatLong = chatId(203)
        bindings.observe(chatLong, longName128, clock)
        val boundLong = requireNotNull(bindings.get(chatLong))
        assertEquals("nome > 120 chars deve ser reconhecido", "cli-long-128", boundLong.clientId)
        assertFalse(boundLong.blocked)
        assertEquals(
            OrigemCliente.Contatos(nomeNoWhatsApp = null, apelido = null, chaveHash = longHash),
            decodeOrigem(db.dao().client("cli-long-128")!!.source),
        )
        assertFalse("agenda nunca pode ser lida dentro da transacao", fonte.lidaDentroDeTransacao)
    }

    @Test(timeout = 30_000)
    fun `homonym imported clients with one bound and one free refuse recognition due to ambiguity`() = runBlocking {
        val chatBound = chatId(204)
        db.dao().saveClients(
            listOf(
                ClientEntity(
                    id = "hom-bound",
                    name = "Fernanda Souza",
                    phone = "34 99333-0001",
                    source = encodeOrigem(OrigemCliente.Contatos("Fernanda Souza", null, preBlockId("lk-hom-1"))),
                ),
                ClientEntity(
                    id = "hom-free",
                    name = "Fernanda Souza",
                    phone = "34 99333-0002",
                    source = encodeOrigem(OrigemCliente.Contatos("Fernanda Souza", null, preBlockId("lk-hom-2"))),
                ),
                // Dois clientes com o MESMO source literal (sem hash) tambem devem recusar imediatamente no 2o match.
                ClientEntity(
                    id = "hom-same-src-1",
                    name = "Camila Dias",
                    phone = "34 99333-0011",
                    source = encodeOrigem(OrigemCliente.Contatos("Camila Dias")),
                ),
                ClientEntity(
                    id = "hom-same-src-2",
                    name = "Camila Dias",
                    phone = "34 99333-0012",
                    source = encodeOrigem(OrigemCliente.Contatos("Camila Dias")),
                ),
            ),
        )
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatBound,
                displayLabel = "Fernanda Souza",
                clientId = "hom-bound",
                paused = false,
                lastSeenAt = clock - 10_000L,
            ),
        )

        val contatoLivre = celular("Fernanda Souza", "(34) 99333-0002", chave = "lk-hom-2", id = 9101L)
        val contatoCamila = celular("Camila Dias", "(34) 99333-0012", chave = "lk-camila", id = 9102L)
        val fonte = FonteControlada { LeituraContatos.Lidos(listOf(contatoLivre, contatoCamila), truncado = false) }
        FonteDeContatos.atual = fonte

        val chatNovo = chatId(205)
        bindings.observe(chatNovo, "Fernanda Souza", clock)
        assertNull("homonimos (1 vinculado, 1 livre) devem recusar por ambiguidade", bindings.get(chatNovo)?.clientId)
        assertEquals("ambiguo nao precisa abrir a agenda", 0, fonte.chamadas)

        // Mesmo chamando reconhecerNaPrimeiraMensagem direto com agenda pronta dentro da transacao, continua recusando.
        val chatDireto = chatId(206)
        val reconheceuDireto = db.withTransaction {
            reconhecerNaPrimeiraMensagem(
                db = db,
                id = chatDireto,
                label = "Fernanda Souza",
                now = clock,
                atual = null,
                agenda = LeituraContatos.Lidos(listOf(contatoLivre), truncado = false),
            )
        }
        assertFalse("reconhecerNaPrimeiraMensagem deve recusar quando ha 2 homonimos (1 vinculado + 1 livre)", reconheceuDireto)

        // 2 clientes com o mesmo source identico tambem recusam imediatamente.
        val chatMesmoSource = chatId(207)
        val reconheceuMesmoSource = db.withTransaction {
            reconhecerNaPrimeiraMensagem(
                db = db,
                id = chatMesmoSource,
                label = "Camila Dias",
                now = clock,
                atual = null,
                agenda = LeituraContatos.Lidos(listOf(contatoCamila), truncado = false),
            )
        }
        assertFalse("2 clientes com mesmo source identico devem recusar por ambiguidade", reconheceuMesmoSource)
    }

    @Test(timeout = 30_000)
    fun `TOCTOU mutations during fonte ler are observed live inside observe transaction`() = runBlocking {
        // Caso A: novo marcador de bloqueio criado durante fonte.ler() -> conversa nasce bloqueada.
        val rafaelHash = preBlockId("lk-toctou-rafael")
        db.dao().saveClient(
            ClientEntity(
                id = "toctou-block",
                name = "Rafael Costa",
                phone = "34 99444-0001",
                source = encodeOrigem(OrigemCliente.Contatos("Rafael Costa", null, rafaelHash)),
            ),
        )
        FonteDeContatos.atual = FonteControlada {
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = rafaelHash,
                    displayLabel = "Rafael Costa",
                    clientId = "toctou-block",
                    paused = true,
                    lastSeenAt = 0L,
                    blocked = true,
                    pausedAt = 0L,
                ),
            )
            LeituraContatos.Lidos(listOf(celular("Rafael Costa", "(34) 99444-0001", chave = "lk-toctou-rafael")), truncado = false)
        }
        val chatA = chatId(210)
        bindings.observe(chatA, "Rafael Costa", clock)
        val boundA = requireNotNull(bindings.get(chatA))
        assertTrue("marcador criado durante fonte.ler() deve bloquear ao vivo na transacao", boundA.blocked)
        assertTrue(boundA.paused)
        assertEquals("toctou-block", boundA.clientId)
        assertNull("marcador consumido ao vivo na transacao", bindings.get(rafaelHash))

        // Caso B: 2o cliente homonimo inserido durante fonte.ler() -> transacao revalida e recusa por ambiguidade.
        db.dao().saveClient(
            ClientEntity(
                id = "toctou-hom-1",
                name = "Beatriz Alves",
                phone = "34 99444-0002",
                source = encodeOrigem(OrigemCliente.Contatos("Beatriz Alves", null, preBlockId("lk-toctou-bia-1"))),
            ),
        )
        FonteDeContatos.atual = FonteControlada {
            db.dao().saveClient(
                ClientEntity(
                    id = "toctou-hom-2",
                    name = "Beatriz Alves",
                    phone = "34 99444-0099",
                    source = encodeOrigem(OrigemCliente.Contatos("Beatriz Alves", null, preBlockId("lk-toctou-bia-2"))),
                ),
            )
            LeituraContatos.Lidos(listOf(celular("Beatriz Alves", "(34) 99444-0002", chave = "lk-toctou-bia-1")), truncado = false)
        }
        val chatB = chatId(211)
        bindings.observe(chatB, "Beatriz Alves", clock)
        val boundB = requireNotNull(bindings.get(chatB))
        assertNull("2o homonimo inserido durante fonte.ler() deve ser visto ao vivo e recusar vinculo", boundB.clientId)
        assertFalse(boundB.blocked)
        assertEquals(
            "Beatriz Alves",
            (decodeOrigem(db.dao().client("toctou-hom-1")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp,
        )

        // Caso C: telefone do cliente alterado durante fonte.ler() -> transacao revalida e recusa divergencia.
        db.dao().saveClient(
            ClientEntity(
                id = "toctou-phone",
                name = "Diego Martins",
                phone = "34 99444-0003",
                source = encodeOrigem(OrigemCliente.Contatos("Diego Martins", null, preBlockId("lk-toctou-diego"))),
            ),
        )
        FonteDeContatos.atual = FonteControlada {
            db.clientesDao().updateClientPhone("toctou-phone", "34 99999-8888")
            LeituraContatos.Lidos(listOf(celular("Diego Martins", "(34) 99444-0003", chave = "lk-toctou-diego")), truncado = false)
        }
        val chatC = chatId(212)
        bindings.observe(chatC, "Diego Martins", clock)
        val boundC = requireNotNull(bindings.get(chatC))
        assertNull("troca de telefone durante fonte.ler() deve ser vista ao vivo e recusar vinculo", boundC.clientId)
        assertFalse(boundC.blocked)
        assertEquals(
            "Diego Martins",
            (decodeOrigem(db.dao().client("toctou-phone")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp,
        )
    }

    @Test(timeout = 30_000)
    fun `observe skips duplicate devolvida and contactPreBlocks queries for devolvida recognizable conversation`() = runBlocking {
        val chat = chatId(213)
        val gen = clock - 5_000L
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Nome Antigo",
                clientId = null,
                paused = false,
                lastSeenAt = clock - 10_000L,
                automationSince = gen,
                lastProcessedAt = 0L,
                blocked = false,
            ),
        )
        db.dao().insertEvent(InboundEventEntity(devolvidaEventKey(chat, gen), gen))
        // Aquece o relogio de poda para esta instancia de banco.
        bindings.observe(chatId(299), "Aquecimento", clock - 1_000L)

        capturedQueries.clear()
        bindings.observe(chat, "Nome Novo Sem Match", clock)

        val devolvidaInTx = capturedQueries.filter { q ->
            q.inTransaction &&
                q.sql.contains("FROM inbound_events", ignoreCase = true) &&
                q.bindArgs.any { it == devolvidaEventKey(chat, gen) }
        }
        assertEquals(
            "observeEmTransacao deve consultar devolvida: apenas 1 vez dentro da transacao: $devolvidaInTx",
            1,
            devolvidaInTx.size,
        )
        val preBlocksInTx = countQueriesMatching(
            Regex("""FROM\s+messaging_bindings\s+WHERE\s+blocked\s*=\s*1\s+AND\s+lastSeenAt\s*=\s*0""", RegexOption.IGNORE_CASE),
            inTransactionOnly = true,
        )
        assertEquals(
            "Conversa reconhecivel que nao reconheceu nao deve reconsultar contactPreBlocks em bloquearAoMudarRotulo: $preBlocksInTx",
            1,
            preBlocksInTx.size,
        )
    }

    // ---- 3. OperationalMessageProcessor batching, blindActive, chunking >500, recordFutureSkewSilence ----------------

    @Test(timeout = 30_000)
    fun `process batch of 25 messages with 24 seen and 1 new executes 1 inbound IN and 1 outbox IN inside transaction`() = runBlocking {
        val chat = chatId(301)
        db.dao().saveClient(ClientEntity("cli-batch25", "Cliente Lote", "34 99501-0001"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Cliente Lote",
                clientId = "cli-batch25",
                paused = false,
                lastSeenAt = clock - 60_000L,
                automationSince = clock - 120_000L,
                lastProcessedAt = clock - 2_000L,
                blocked = false,
            ),
        )
        val batchEvents = ArrayList<OperationalEvent>(25)
        db.withTransaction {
            val seenInbound = ArrayList<InboundEventEntity>(24)
            for (i in 1..24) {
                val ts = clock - (26 - i).toLong() * 1_000L
                val key = "ev-b25-$i"
                seenInbound += InboundEventEntity(key, ts)
                db.dao().enqueue(
                    OutboxEntity(
                        id = "reply:$key",
                        conversationId = chat,
                        body = "Resposta $i",
                        deduplicationKey = "dedup:$key",
                        state = "SENT",
                        attempts = 1,
                    ),
                )
                batchEvents += OperationalEvent(key, "mensagem $i", ts, own = false)
            }
            db.dao().insertEvents(seenInbound)
        }
        batchEvents += OperationalEvent("ev-b25-new", "oi", clock - 500L, own = false)

        // Aquece a poda pesada do ConversationBindings.observe antes de medir o lote.
        bindings.observe(chat, "Cliente Lote", clock - 500L)

        val processor = OperationalMessageProcessor(db, fake, { true }, now = { clock })
        capturedQueries.clear()
        val result = processor.process(
            OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente Lote", batchEvents),
        )

        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
        assertEquals(chat, fake.sent.single().first)

        val inboundInRegex = Regex("""SELECT\b.*\bFROM\s+inbound_events\s+WHERE\s+eventKey\s+IN\s*\(""", RegexOption.IGNORE_CASE)
        val outboxInRegex = Regex("""SELECT\b.*\bFROM\s+outbox\s+WHERE\s+id\s+IN\s*\(""", RegexOption.IGNORE_CASE)

        val txInboundIn = countQueriesMatching(inboundInRegex, inTransactionOnly = true)
        val txOutboxIn = countQueriesMatching(outboxInRegex, inTransactionOnly = true)
        assertEquals("Deve haver exatamente 1 SELECT inbound_events WHERE eventKey IN (...) na transacao: $txInboundIn", 1, txInboundIn.size)
        assertEquals(25, txInboundIn.single().bindArgs.size)
        assertEquals("Deve haver exatamente 1 SELECT outbox WHERE id IN (...) na transacao: $txOutboxIn", 1, txOutboxIn.size)
        assertEquals(24, txOutboxIn.single().bindArgs.size)

        val seenKeysSet = (1..24).map { "ev-b25-$it" }.toSet()
        val seenOutboxIdsSet = seenKeysSet.map { "reply:$it" }.toSet()
        val singleInboundLookups = capturedQueries.filter { q ->
            Regex("""FROM\s+inbound_events\s+WHERE\s+eventKey\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(q.sql) &&
                q.bindArgs.any { it in seenKeysSet || it == "ev-b25-new" }
        }
        assertEquals("Nao pode haver N+1 de inbound_events WHERE eventKey = ?: $singleInboundLookups", 0, singleInboundLookups.size)

        val singleSeenOutboxLookups = capturedQueries.filter { q ->
            Regex("""FROM\s+outbox\s+WHERE\s+id\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(q.sql) &&
                q.bindArgs.any { it in seenOutboxIdsSet }
        }
        assertEquals("Nao pode haver N+1 de outbox WHERE id = ? para mensagens ja vistas: $singleSeenOutboxLookups", 0, singleSeenOutboxLookups.size)
    }

    @Test(timeout = 30_000)
    fun `blindActive batches outbox and inbound lookups and distinguishes storedAt from in-memory effectiveReceivedAt`() = runBlocking {
        val blindFrom = clock - 20L * 60_000L
        val blindUntil = clock - 60_000L

        // Parte A: 5 mensagens nascidas no escuro com receivedAt em RAM (effectiveReceivedAt != null), mas SEM linha em
        // inbound_events (storedAt == null => seenInDb == false): deve responder usando 1 query IN de outbox e 1 de inbound.
        val chatDark = chatId(302)
        db.dao().saveClient(ClientEntity("cli-dark", "Cliente Escuro", "34 99502-0001"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatDark,
                displayLabel = "Cliente Escuro",
                clientId = "cli-dark",
                paused = false,
                lastSeenAt = blindFrom,
                automationSince = blindFrom - 60_000L,
                lastProcessedAt = 0L,
                blocked = false,
            ),
        )
        val darkEvents = (1..5).map { i ->
            OperationalEvent("dark-new-$i", "oi", blindFrom + (i + 4).toLong() * 60_000L, own = false)
        }
        val inMemoryReceivedAt = darkEvents.associate { it.eventKey to blindUntil }
        val darkProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            blindWindow = { blindFrom to blindUntil },
        )

        capturedQueries.clear()
        val darkResult = darkProcessor.process(
            OperationalBatch(chatDark, OperationalIdentitySource.SHORTCUT, "Cliente Escuro", darkEvents),
            receivedAt = inMemoryReceivedAt,
        )
        assertEquals("mensagem nascida no escuro com receivedAt so em RAM deve responder (seenInDb=false)", SendResult.Sent, darkResult)
        assertEquals(1, fake.sent.size)

        val outboxInOutsideTx = countQueriesMatching(
            Regex("""SELECT\b.*\bFROM\s+outbox\s+WHERE\s+id\s+IN\s*\(""", RegexOption.IGNORE_CASE),
            inTransactionOnly = false,
        )
        assertEquals("blindRetryInProgress deve fazer 1 query outbox IN fora da transacao: $outboxInOutsideTx", 1, outboxInOutsideTx.size)
        assertEquals(5, outboxInOutsideTx.single().bindArgs.size)

        val singleInboundAll = capturedQueries.filter { q ->
            Regex("""FROM\s+inbound_events\s+WHERE\s+eventKey\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(q.sql)
        }
        assertEquals("Nao pode haver lookup individual em inbound_events sob blindActive: $singleInboundAll", 0, singleInboundAll.size)

        // Controle negativo da mesma regra: evento JA em inbound_events (storedAt != null, fora da janela de retry)
        // com receivedAt em RAM = blindUntil tem seenInDb = true e NAO pode responder como nascido no escuro.
        fake.sent.clear()
        val chatAlreadySeen = chatId(306)
        db.dao().saveClient(ClientEntity("cli-dark-seen", "Cliente Ja Visto", "34 99502-0009"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatAlreadySeen,
                displayLabel = "Cliente Ja Visto",
                clientId = "cli-dark-seen",
                paused = false,
                lastSeenAt = blindFrom,
                automationSince = blindFrom - 60_000L,
                lastProcessedAt = 0L,
                blocked = false,
            ),
        )
        val alreadySeenEvent = OperationalEvent("dark-already-seen", "oi", blindFrom + 5L * 60_000L, own = false)
        db.dao().insertEvent(InboundEventEntity(alreadySeenEvent.eventKey, blindUntil))
        val alreadySeenResult = darkProcessor.process(
            OperationalBatch(chatAlreadySeen, OperationalIdentitySource.SHORTCUT, "Cliente Ja Visto", listOf(alreadySeenEvent)),
            receivedAt = mapOf(alreadySeenEvent.eventKey to blindUntil),
        )
        assertNull("evento ja gravado em inbound_events (seenInDb=true) sem retry PENDING nao deve responder", alreadySeenResult)
        assertTrue(fake.sent.isEmpty())
        assertEquals(
            "seenInDb=true deve descartar antes de observe/transacao sem atualizar lastSeenAt",
            blindFrom,
            db.dao().messagingBinding(chatAlreadySeen)?.lastSeenAt,
        )

        // Parte B: retry sob blindActive quando a resposta da 4a mensagem ficou PENDING e todas ja estao em inbound_events.
        fake.sent.clear()
        val chatRetry = chatId(303)
        db.dao().saveClient(ClientEntity("cli-dark-retry", "Cliente Retry", "34 99502-0002"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatRetry,
                displayLabel = "Cliente Retry",
                clientId = "cli-dark-retry",
                paused = false,
                lastSeenAt = blindUntil,
                automationSince = blindFrom - 60_000L,
                lastProcessedAt = blindFrom + 5L * 60_000L,
                blocked = false,
            ),
        )
        val retryEvents = (1..4).map { i ->
            OperationalEvent("dark-retry-$i", "msg $i", blindFrom + (i + 1).toLong() * 60_000L, own = false)
        }
        db.withTransaction {
            db.dao().insertEvents(retryEvents.map { InboundEventEntity(it.eventKey, blindUntil) })
            for (i in 1..3) {
                db.dao().enqueue(
                    OutboxEntity("reply:dark-retry-$i", chatRetry, "Ok $i", "dedup:dark-retry-$i", state = "SENT", attempts = 1),
                )
            }
            db.dao().enqueue(
                OutboxEntity(
                    id = "reply:dark-retry-4",
                    conversationId = chatRetry,
                    body = "Resposta pendente da queda",
                    deduplicationKey = "reply:dark-retry-4",
                    state = "PENDING",
                    attempts = 0,
                ),
            )
        }

        capturedQueries.clear()
        val retryResult = darkProcessor.process(
            OperationalBatch(chatRetry, OperationalIdentitySource.SHORTCUT, "Cliente Retry", retryEvents),
        )
        assertEquals("retry de lote da janela de cegueira com outbox PENDING deve concluir envio", SendResult.Sent, retryResult)
        assertEquals(listOf(chatRetry to "Resposta pendente da queda"), fake.sent)
        assertEquals("SENT", db.dao().outboxMessage("reply:dark-retry-4")?.state)

        val retryOutboxInOutsideTx = countQueriesMatching(
            Regex("""SELECT\b.*\bFROM\s+outbox\s+WHERE\s+id\s+IN\s*\(""", RegexOption.IGNORE_CASE),
            inTransactionOnly = false,
        )
        assertEquals("blindRetryInProgress no retry deve usar 1 query outbox IN: $retryOutboxInOutsideTx", 1, retryOutboxInOutsideTx.size)
        assertEquals(4, retryOutboxInOutsideTx.single().bindArgs.size)
    }

    @Test(timeout = 30_000)
    fun `resolveOperationalReceivedAt chunks queries at most 500 keys and preserves minOf semantics`() = runBlocking {
        val total = 1_205
        val baseTs = clock - 10L * 60_000L
        val seededIndices = listOf(0, 499, 500, 999, 1_000, 1_204)
        db.dao().insertEvents(seededIndices.map { i -> InboundEventEntity("chunk-ev-$i", baseTs + i * 10L) })

        val events = ArrayList<OperationalEvent>(total + 3)
        for (i in 0 until total) {
            events += OperationalEvent("chunk-ev-$i", "oi", baseTs, own = false)
        }
        // Duplicata de chave ja incluida e evento em branco (deve ser ignorado).
        events += OperationalEvent("chunk-ev-0", "oi", baseTs, own = false)
        events += OperationalEvent("   ", "oi", baseTs, own = false)

        val freshKey = "chunk-ev-499"
        val staleMemOlderKey = "chunk-ev-500"
        val staleMemNewerKey = "chunk-ev-1000"
        val inMemory = mapOf(
            // Fresco (diferenca <= 5 min): nao deve consultar o banco nem sobrescrever.
            freshKey to (baseTs + 1_000L),
            // Stale (> 5 min), mas existente < stored: minOf(existing, stored) mantem existing.
            staleMemOlderKey to (baseTs + OperationalEventAge.ARRIVAL_LIMIT_MS + 1_000L),
            // Stale (> 5 min) e existente > stored: minOf(existing, stored) escolhe stored.
            staleMemNewerKey to (baseTs + OperationalEventAge.ARRIVAL_LIMIT_MS + 50_000L),
        )
        // Ajusta chunk-ev-500 para ter stored maior que staleMemOlderKey para testar ambos os lados de minOf.
        db.dao().deleteInboundEvent(staleMemOlderKey)
        db.dao().insertEvent(InboundEventEntity(staleMemOlderKey, baseTs + OperationalEventAge.ARRIVAL_LIMIT_MS + 9_000L))

        capturedQueries.clear()
        val resolved = resolveOperationalReceivedAt(db, events, inMemory)

        assertEquals(baseTs, resolved["chunk-ev-0"])
        assertEquals(baseTs + 1_000L, resolved[freshKey])
        assertEquals(baseTs + OperationalEventAge.ARRIVAL_LIMIT_MS + 1_000L, resolved[staleMemOlderKey])
        assertEquals(baseTs + 999 * 10L, resolved["chunk-ev-999"])
        assertEquals(baseTs + 1_000 * 10L, resolved[staleMemNewerKey])
        assertEquals(baseTs + 1_204 * 10L, resolved["chunk-ev-1204"])
        assertNull(resolved["chunk-ev-123"])

        val inboundInQueries = countQueriesMatching(
            Regex("""SELECT\b.*\bFROM\s+inbound_events\s+WHERE\s+eventKey\s+IN\s*\(""", RegexOption.IGNORE_CASE),
        )
        // 1205 chaves distintas - 1 chave fresca (chunk-ev-499) = 1204 chaves => 3 chunks (500, 500, 204).
        assertEquals("Esperava 3 chunks de <= 500 chaves para 1204 chaves pendentes: $inboundInQueries", 3, inboundInQueries.size)
        assertTrue(
            "Nenhum chunk pode exceder 500 bind args: ${inboundInQueries.map { it.bindArgs.size }}",
            inboundInQueries.all { it.bindArgs.size in 1..500 },
        )
        assertEquals(listOf(500, 500, 204), inboundInQueries.map { it.bindArgs.size })

        // Lista vazia ou todos frescos: 0 queries no banco.
        capturedQueries.clear()
        assertEquals(inMemory, resolveOperationalReceivedAt(db, emptyList(), inMemory))
        assertEquals(
            inMemory,
            resolveOperationalReceivedAt(db, listOf(OperationalEvent(freshKey, "oi", baseTs, own = false)), inMemory),
        )
        assertEquals("Sem chaves pendentes nao deve consultar o banco", 0, capturedQueries.size)
    }

    @Test(timeout = 30_000)
    fun `recordFutureSkewSilence batches seen check and skips database when no client text events`() = runBlocking {
        val settings = MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val chat = chatId(304)
            val processor = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            val seenEvents = (1..10).map { i ->
                OperationalEvent("skew-seen-$i", "oi $i", clock + 5_000L + i, own = false)
            }
            db.dao().insertEvents(seenEvents.map { InboundEventEntity(it.eventKey, clock) })

            val inboundInRegex = Regex("""SELECT\b.*\bFROM\s+inbound_events\s+WHERE\s+eventKey\s+IN\s*\(""", RegexOption.IGNORE_CASE)
            val inboundSingleRegex = Regex("""FROM\s+inbound_events\s+WHERE\s+eventKey\s*=""", RegexOption.IGNORE_CASE)

            // 1) Todos os 10 ja vistos: 1 query IN, 0 lookups individuais, diagnostico inalterado.
            settings.diagnostic("Nenhum evento")
            capturedQueries.clear()
            processor.recordFutureSkewSilence(
                OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", seenEvents),
            )
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            val allSeenIn = countQueriesMatching(inboundInRegex)
            assertEquals("Deve usar 1 query IN para os 10 eventos: $allSeenIn", 1, allSeenIn.size)
            assertEquals(10, allSeenIn.single().bindArgs.size)
            assertEquals(0, countQueriesMatching(inboundSingleRegex).size)

            // 2) 9 vistos + 1 novo: 1 query IN, grava diagnostico de horario adiantado.
            val mixedEvents = seenEvents.take(9) + OperationalEvent("skew-unseen-new", "oi", clock + 6_000L, own = false)
            capturedQueries.clear()
            processor.recordFutureSkewSilence(
                OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", mixedEvents),
            )
            assertEquals(OperationalMessageProcessor.FUTURE_TIMESTAMP_SILENCE_REASON, settings.lastDiagnostic)
            val mixedIn = countQueriesMatching(inboundInRegex)
            assertEquals("Deve usar 1 query IN no lote misto: $mixedIn", 1, mixedIn.size)
            assertEquals(10, mixedIn.single().bindArgs.size)
            assertEquals(0, countQueriesMatching(inboundSingleRegex).size)

            // 3) Somente own/media: guarda de vazio evita qualquer query.
            settings.diagnostic("Nenhum evento")
            val ownAndMediaOnly = listOf(
                OperationalEvent("skew-own-1", "fala dona", clock + 7_000L, own = true),
                OperationalEvent("skew-media-1", "📷 Foto", clock + 7_100L, own = false, media = true),
            )
            capturedQueries.clear()
            processor.recordFutureSkewSilence(
                OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", ownAndMediaOnly),
            )
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            assertEquals("Sem evento de texto do cliente deve fazer 0 queries", 0, capturedQueries.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test(timeout = 30_000)
    fun `canAutoResume batches seen check for multiple own speech candidates inside transaction`() = runBlocking {
        val chat = chatId(305)
        val pausedAt = clock - PAUSE_AUTO_RESUME_MS - 60_000L
        db.dao().saveClient(ClientEntity("cli-resume", "Cliente Retoma", "34 99505-0001"))
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Cliente Retoma",
                clientId = "cli-resume",
                paused = true,
                lastSeenAt = pausedAt,
                automationSince = pausedAt - 60_000L,
                lastProcessedAt = pausedAt - 10_000L,
                blocked = false,
                pausedAt = pausedAt,
            ),
        )
        // 5 falas proprias recentes ja vistas em inbound_events: nenhuma e nova, entao a pausa vencida retoma e responde.
        val ownEvents = (1..5).map { i ->
            OperationalEvent("own-seen-$i", "fala antiga $i", clock - (6 - i).toLong() * 60_000L, own = true)
        }
        db.dao().insertEvents(ownEvents.map { InboundEventEntity(it.eventKey, it.timestamp) })
        val inboundNew = OperationalEvent("resume-client-new", "oi", clock - 500L, own = false)

        val processor = OperationalMessageProcessor(db, fake, { true }, now = { clock })
        capturedQueries.clear()
        val result = processor.process(
            OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente Retoma", ownEvents + inboundNew),
        )

        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
        assertFalse("pausa vencida sem fala nova do dono deve auto-retomar", requireNotNull(bindings.get(chat)).paused)

        val txInboundIn = countQueriesMatching(
            Regex("""SELECT\b.*\bFROM\s+inbound_events\s+WHERE\s+eventKey\s+IN\s*\(""", RegexOption.IGNORE_CASE),
            inTransactionOnly = true,
        )
        assertEquals("Dentro da transacao deve haver 1 batch para ownSpeechCandidates (5) e 1 para inboundInWindow (1): $txInboundIn", 2, txInboundIn.size)
        assertEquals(listOf(5, 1), txInboundIn.map { it.bindArgs.size })

        val singleOwnLookups = capturedQueries.filter { q ->
            Regex("""FROM\s+inbound_events\s+WHERE\s+eventKey\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(q.sql)
        }
        assertEquals("canAutoResume nao deve fazer N+1 em inbound_events: $singleOwnLookups", 0, singleOwnLookups.size)
    }
}
