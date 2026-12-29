package com.barberflow.app.contatos

import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.clientesconversas.FotoBloqueio
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressoes de plano de consulta e equivalencia funcional do lote `05111-perf-dao-clientes-contatos`:
 * - `EXPLAIN QUERY PLAN` antes e depois de `ANALYZE` para as novas queries em `ClientesDao` e `contactSourcesWithNames`;
 * - `Desfazimento` com recibo vazio, IDs duplicados (cache de `aoApagarMarcador`/`aoDesbloquearFotos`) e lotes `> 500`;
 * - equivalencia de `ContatosRenomeSync.haOQueAprender()`, `ClientesAcoes.marcadoresComOutroBloqueado` e `devolver`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PerfDaoClientesContatos05111Test {
    private data class CapturedQuery(
        val sql: String,
        val bindArgs: List<Any?>,
    )

    private class FonteContada(
        private val leitura: LeituraContatos,
    ) : ContatosFonte {
        var chamadas = 0

        override suspend fun ler(): LeituraContatos {
            chamadas++
            return leitura
        }
    }

    private lateinit var db: AppDatabase
    private lateinit var acoes: ClientesAcoes
    private lateinit var importacao: ContatosImportacao
    private val capturedQueries = CopyOnWriteArrayList<CapturedQuery>()
    private val agora = 2_000_000L

    private val dao get() = db.dao()
    private val clientesDao get() = db.clientesDao()

    @Before
    fun setUp() {
        capturedQueries.clear()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, bindArgs ->
                    if (!sql.contains("room_table_modification_log", ignoreCase = true)) {
                        capturedQueries += CapturedQuery(sql, bindArgs.toList())
                    }
                },
                Executor { it.run() },
            )
            .build()
        db.openHelper.writableDatabase
        acoes = ClientesAcoes(db)
        importacao = ContatosImportacao(
            db = db,
            fonte = FonteContada(LeituraContatos.Lidos(emptyList(), truncado = false)),
            agora = { agora },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun norm(sql: String): String =
        sql.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT).removeSuffix(";")

    private fun chatId(seed: Int): String = "wa:" + "%064x".format(seed)

    private fun contato(chave: String, nome: String, numero: String): ContatoCelular =
        ContatoCelular(
            contactId = chave.hashCode().toLong(),
            chave = chave,
            nome = nome,
            numeros = listOf(NumeroContato(numero, null, Phone.TYPE_MOBILE, null)),
        )

    private fun binding(
        id: String,
        rotulo: String,
        clientId: String? = null,
        blocked: Boolean = false,
        paused: Boolean = blocked,
        lastSeenAt: Long = if (blocked) 5_000L else 10_000L,
        automationSince: Long = 7L,
        pausedAt: Long = 0L,
    ) = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = paused,
        lastSeenAt = lastSeenAt,
        automationSince = automationSince,
        blocked = blocked,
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
        assertEquals("Esperava exatamente 1 SELECT em $table: $selects", 1, selects.size)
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
                lines += cursor.getString(detailIdx)
            }
        }
        return lines.joinToString("\n")
    }

    @Test(timeout = 30_000)
    fun `EXPLAIN QUERY PLAN uses expected indices before and after ANALYZE without table scans`() = runBlocking {
        val writable = db.openHelper.writableDatabase
        val readable = db.openHelper.readableDatabase

        db.withTransaction {
            val clientsSeed = ArrayList<ClientEntity>(400)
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
            for (i in 0 until 10) {
                clientsSeed += ClientEntity(
                    "cn-$i",
                    "Contato Nome $i",
                    "34 99500-${"%04d".format(i)}",
                    source = encodeOrigem(OrigemCliente.Contatos("Contato Nome $i", null, preBlockId("lk-nome-$i"))),
                )
            }
            dao.saveClients(clientsSeed)

            val bindingsSeed = ArrayList<MessagingBindingEntity>(460)
            for (i in 0 until 400) {
                bindingsSeed += binding(
                    id = chatId(i),
                    rotulo = "Ativo $i",
                    clientId = "man-${i % 200}",
                    blocked = false,
                    lastSeenAt = 1_000L + i,
                )
            }
            for (i in 0 until 60) {
                bindingsSeed += binding(
                    id = "wa:b${"%063x".format(i)}",
                    rotulo = "Bloq $i",
                    clientId = if (i % 2 == 0) "wa-${i % 100}" else null,
                    blocked = true,
                    paused = true,
                    lastSeenAt = if (i < 20) 0L else 500L + i,
                )
            }
            dao.saveMessagingBindings(bindingsSeed)

            val sessionsSeed = (0 until 250).map { i ->
                ConversationSessionEntity(
                    conversationId = chatId(i),
                    clientId = "man-${i % 150}",
                    step = "SERVICE",
                    service = null,
                    professional = null,
                    date = null,
                    time = null,
                    paused = false,
                    updatedAt = 1_000L + i,
                    bookingKey = "bk-$i",
                )
            }
            dao.saveConversations(sessionsSeed)
        }

        val bindingsTableScan = Regex("""\bSCAN (?:TABLE )?messaging_bindings\b""")
        val sessionsTableScan = Regex("""\bSCAN (?:TABLE )?conversation_sessions\b(?!\s+USING\s+COVERING\s+INDEX)""")
        val clientsTableScan = Regex("""\bSCAN (?:TABLE )?clients\b""")
        val blockedIndexSeek = Regex("""\bSEARCH (?:TABLE )?messaging_bindings USING INDEX index_messaging_bindings_blocked_lastSeenAt\b.*\bblocked=\?""")
        val blockedLtIndexSeek = Regex("""\bSEARCH (?:TABLE )?messaging_bindings USING INDEX index_messaging_bindings_blocked_lastSeenAt \(blocked<(?:0|\?)\)""")
        val blockedGtIndexSeek = Regex("""\bSEARCH (?:TABLE )?messaging_bindings USING INDEX index_messaging_bindings_blocked_lastSeenAt \(blocked>(?:0|\?)\)""")
        val bindingsPkSeek = Regex("""\bSEARCH (?:TABLE )?messaging_bindings USING (?:COVERING )?(?:INDEX|PRIMARY KEY)\b.*\bconversationId=\?""")
        val clientBlockedCoveringSeek = Regex("""\bSEARCH (?:TABLE )?messaging_bindings USING COVERING INDEX index_messaging_bindings_clientId_blocked\b.*\bclientId=\?""")
        val clientBlockedIndexSeek = Regex("""\bSEARCH (?:TABLE )?messaging_bindings USING INDEX index_messaging_bindings_clientId_blocked\b.*\bclientId=\?.*\bblocked=\?""")

        val lookupBindingIds = listOf(chatId(1), chatId(2), "wa:b${"%063x".format(1)}")
        val lookupClientIds = listOf("man-1", "man-2", "wa-2")

        for (phase in listOf("before ANALYZE", "after ANALYZE")) {
            if (phase == "after ANALYZE") {
                writable.execSQL("ANALYZE")
            }

            var blockedRows: List<MessagingBindingEntity> = emptyList()
            val blockedCaptured = captureSingleSelectForTable("messaging_bindings") {
                blockedRows = clientesDao.blockedMessagingBindings()
            }
            assertEquals("blockedMessagingBindings ($phase)", 60, blockedRows.size)
            val blockedPlan = explainQueryPlan(readable, blockedCaptured)
            assertTrue("blockedMessagingBindings ($phase) UNION ALL: $blockedPlan", blockedPlan.contains("UNION ALL"))
            assertEquals("blockedMessagingBindings ($phase) blocked < 0: $blockedPlan", 1, blockedLtIndexSeek.findAll(blockedPlan).count())
            assertEquals("blockedMessagingBindings ($phase) blocked > 0: $blockedPlan", 1, blockedGtIndexSeek.findAll(blockedPlan).count())
            assertFalse("blockedMessagingBindings ($phase) sem SCAN: $blockedPlan", bindingsTableScan.containsMatchIn(blockedPlan))

            var activeRows: List<MessagingBindingEntity> = emptyList()
            val activeCaptured = captureSingleSelectForTable("messaging_bindings") {
                activeRows = clientesDao.activeMessagingBindings()
            }
            assertEquals("activeMessagingBindings ($phase)", 400, activeRows.size)
            val activePlan = explainQueryPlan(readable, activeCaptured)
            assertTrue("activeMessagingBindings ($phase): $activePlan", blockedIndexSeek.containsMatchIn(activePlan))
            assertFalse("activeMessagingBindings ($phase) sem SCAN: $activePlan", bindingsTableScan.containsMatchIn(activePlan))

            var sessionClients: List<String> = emptyList()
            val sessionsCaptured = captureSingleSelectForTable("conversation_sessions") {
                sessionClients = clientesDao.sessionClientIds()
            }
            assertEquals("sessionClientIds ($phase)", 150, sessionClients.size)
            val sessionsPlan = explainQueryPlan(readable, sessionsCaptured)
            assertTrue(
                "sessionClientIds ($phase) deve usar COVERING INDEX index_conversation_sessions_clientId: $sessionsPlan",
                sessionsPlan.contains("COVERING INDEX index_conversation_sessions_clientId"),
            )
            assertFalse("sessionClientIds ($phase) sem table scan: $sessionsPlan", sessionsTableScan.containsMatchIn(sessionsPlan))

            var byIds: List<MessagingBindingEntity> = emptyList()
            val byIdsCaptured = captureSingleSelectForTable("messaging_bindings") {
                byIds = clientesDao.messagingBindingsByIds(lookupBindingIds)
            }
            assertEquals("messagingBindingsByIds ($phase)", lookupBindingIds.toSet(), byIds.map { it.conversationId }.toSet())
            val byIdsPlan = explainQueryPlan(readable, byIdsCaptured)
            assertTrue("messagingBindingsByIds ($phase): $byIdsPlan", bindingsPkSeek.containsMatchIn(byIdsPlan))
            assertFalse("messagingBindingsByIds ($phase) sem SCAN: $byIdsPlan", bindingsTableScan.containsMatchIn(byIdsPlan))

            var clientIdsWithBinding: List<String> = emptyList()
            val clientIdsCaptured = captureSingleSelectForTable("messaging_bindings") {
                clientIdsWithBinding = clientesDao.bindingClientIdsForClients(lookupClientIds)
            }
            assertEquals("bindingClientIdsForClients ($phase)", lookupClientIds.toSet(), clientIdsWithBinding.toSet())
            val clientIdsPlan = explainQueryPlan(readable, clientIdsCaptured)
            assertTrue("bindingClientIdsForClients ($phase): $clientIdsPlan", clientBlockedCoveringSeek.containsMatchIn(clientIdsPlan))
            assertFalse("bindingClientIdsForClients ($phase) sem SCAN: $clientIdsPlan", bindingsTableScan.containsMatchIn(clientIdsPlan))

            var activeForClients: List<MessagingBindingEntity> = emptyList()
            val activeForClientsCaptured = captureSingleSelectForTable("messaging_bindings") {
                activeForClients = clientesDao.bindingsForClients(lookupClientIds)
            }
            assertEquals("bindingsForClients ($phase) deve excluir bloqueado de wa-2", 4, activeForClients.size)
            assertTrue(activeForClients.none { it.blocked || it.clientId == "wa-2" })
            val activeForClientsPlan = explainQueryPlan(readable, activeForClientsCaptured)
            assertTrue("bindingsForClients ($phase): $activeForClientsPlan", clientBlockedIndexSeek.containsMatchIn(activeForClientsPlan))
            assertFalse("bindingsForClients ($phase) sem SCAN: $activeForClientsPlan", bindingsTableScan.containsMatchIn(activeForClientsPlan))

            var sources: List<String> = emptyList()
            val sourcesCaptured = captureSingleSelectForTable("clients") {
                sources = clientesDao.contactSourcesWithNames()
            }
            assertEquals("contactSourcesWithNames ($phase)", 10, sources.size)
            val sourcesPlan = explainQueryPlan(readable, sourcesCaptured)
            assertTrue(
                "contactSourcesWithNames ($phase) deve usar COVERING INDEX index_clients_source: $sourcesPlan",
                sourcesPlan.contains("COVERING INDEX index_clients_source"),
            )
            assertFalse("contactSourcesWithNames ($phase) sem SCAN: $sourcesPlan", clientsTableScan.containsMatchIn(sourcesPlan))
        }
    }

    @Test(timeout = 30_000)
    fun `Desfazimento skips batch queries for empty receipt and deduplicates duplicate IDs`() = runBlocking {
        // Recibo vazio: 0 queries em messaging_bindings ou conversation_sessions.
        val vazio = ReciboImportacao(linhas = emptyList())
        capturedQueries.clear()
        val prevVazio = importacao.preverDesfazer(vazio)
        val desfVazio = (importacao.desfazer(vazio) as ResultadoDesfazer.Desfeito).efeito
        assertEquals(prevVazio, desfVazio)
        assertTrue(prevVazio.desbloqueados.isEmpty())
        assertTrue(prevVazio.saem.isEmpty())
        val queriesVazio = capturedQueries.map { norm(it.sql) }
        assertTrue(
            "Recibo vazio nao deve consultar messaging_bindings nem conversation_sessions: $queriesVazio",
            queriesVazio.none { it.contains("from messaging_bindings") || it.contains("from conversation_sessions") },
        )

        // IDs duplicados em marcadores, marcadoresRenovados e bloqueios.
        val idMarcadorApagado = preBlockId("k-dup-m1")
        val idMarcadorRenovado = preBlockId("k-dup-m2")
        val chatFoto = chatId(700)
        dao.saveClient(ClientEntity("c-dup-foto", "Foto Dup", "(34) 99000-1111"))
        val fotoAntes = binding(chatFoto, "Foto Dup", clientId = "c-dup-foto", blocked = false)
        dao.saveMessagingBindings(
            listOf(
                marcador(idMarcadorApagado, "Marcador Dup"),
                marcador(idMarcadorRenovado, "Marcador Renovado"),
                fotoAntes.copy(blocked = true, paused = true),
            ),
        )
        dao.insertEvent(InboundEventEntity(marcadoEventKey(idMarcadorApagado), 9_000L))
        dao.insertEvent(InboundEventEntity(marcadoEventKey(idMarcadorRenovado), 8_000L))

        val reciboDup = ReciboImportacao(
            linhas = listOf(
                LinhaImportacao.Bloqueado("Marcador Dup", jaEstava = false),
                LinhaImportacao.Bloqueado("Foto Dup A", jaEstava = false),
                LinhaImportacao.Bloqueado("Foto Dup B", jaEstava = false),
            ),
            marcadores = listOf(
                MarcadorGravado(idMarcadorApagado, "Marcador Dup", umNumeroSo = true),
                MarcadorGravado(idMarcadorApagado, "Marcador Dup", umNumeroSo = true),
            ),
            marcadoresRenovados = listOf(
                MarcadorRenovado(idMarcadorApagado, antesEm = 5_000L, gravadoEm = 9_000L),
                MarcadorRenovado(idMarcadorRenovado, antesEm = 4_000L, gravadoEm = 8_000L),
                MarcadorRenovado(idMarcadorRenovado, antesEm = 4_000L, gravadoEm = 8_000L),
            ),
            bloqueios = listOf(
                BloqueioGravado("Foto Dup A", FotoBloqueio(fotoAntes, null)),
                BloqueioGravado("Foto Dup B", FotoBloqueio(fotoAntes, null)),
            ),
        )

        capturedQueries.clear()
        val prevDup = importacao.preverDesfazer(reciboDup)
        val sqlPrev = capturedQueries.toList()
        val prevByIds = sqlPrev.filter { norm(it.sql).startsWith("select * from messaging_bindings where conversationid in") }
        val prevBindingsBatch = sqlPrev.filter { norm(it.sql).startsWith("select * from messaging_bindings where clientid in") }
        assertEquals(1, prevByIds.size)
        assertEquals(3, prevByIds.single().bindArgs.size)
        assertEquals(1, prevBindingsBatch.size)
        assertEquals(1, prevBindingsBatch.single().bindArgs.size)
        assertEquals(listOf("Marcador Dup", "Foto Dup A", "Foto Dup B"), prevDup.desbloqueados)

        capturedQueries.clear()
        val desfDup = (importacao.desfazer(reciboDup) as ResultadoDesfazer.Desfeito).efeito
        val sqlDesf = capturedQueries.toList()
        assertEquals(prevDup, desfDup)
        assertTrue(sqlDesf.none { norm(it.sql) == "select * from messaging_bindings" })
        assertTrue(sqlDesf.none { norm(it.sql).startsWith("select * from conversation_sessions order by") })
        assertNull("marcador apagado nao deve ter marca restaurada", dao.messagingBinding(idMarcadorApagado))
        assertNull("aoApagarMarcador impede restauracao de marcado: em marcador apagado", dao.inboundEventAt(marcadoEventKey(idMarcadorApagado)))
        assertTrue(
            "aoApagarMarcador evita SELECT em inbound_events para marcador apagado",
            sqlDesf.none {
                norm(it.sql).startsWith("select ") && it.bindArgs.contains(marcadoEventKey(idMarcadorApagado))
            },
        )
        assertEquals("marcador renovado vivo restaura antesEm", 4_000L, dao.inboundEventAt(marcadoEventKey(idMarcadorRenovado)))
        assertFalse(requireNotNull(dao.messagingBinding(chatFoto)).blocked)
    }

    @Test(timeout = 30_000)
    fun `Desfazimento deduplicates same marcador id across distinct case labels and removes it once`() = runBlocking {
        val idMarcadorMesmoId = preBlockId("k-dup-mesmo-id")
        dao.saveMessagingBinding(marcador(idMarcadorMesmoId, "Marcador Mesma Chave"))
        val reciboMarcadorMesmoId = ReciboImportacao(
            linhas = listOf(
                LinhaImportacao.Bloqueado("Marcador Mesma Chave", jaEstava = false),
                LinhaImportacao.Bloqueado("marcador mesma chave", jaEstava = false),
            ),
            marcadores = listOf(
                MarcadorGravado(idMarcadorMesmoId, "Marcador Mesma Chave", umNumeroSo = true),
                MarcadorGravado(idMarcadorMesmoId, "marcador mesma chave", umNumeroSo = true),
            ),
        )

        capturedQueries.clear()
        val desfeito = (importacao.desfazer(reciboMarcadorMesmoId) as ResultadoDesfazer.Desfeito).efeito
        val sqlDesf = capturedQueries.toList()
        val byIdsDesf = sqlDesf.filter { norm(it.sql).startsWith("select * from messaging_bindings where conversationid in") }
        assertEquals(1, byIdsDesf.size)
        assertEquals(listOf(idMarcadorMesmoId), byIdsDesf.single().bindArgs)
        assertNull(dao.messagingBinding(idMarcadorMesmoId))
        assertEquals(listOf("Marcador Mesma Chave"), desfeito.desbloqueados)
    }

    @Test(timeout = 30_000)
    fun `Desfazimento chunks batches above 500 IDs without full scans and keeps active sibling protection`() = runBlocking {
        val total = 505
        val novosGravados = ArrayList<ClienteGravado>(total)
        val bloqueiosGravados = ArrayList<BloqueioGravado>(total)
        val linhas = ArrayList<LinhaImportacao>(total)

        db.withTransaction {
            val clientsSeed = ArrayList<ClientEntity>(total * 2)
            val bindingsSeed = ArrayList<MessagingBindingEntity>(total + 1)
            for (i in 0 until total) {
                val sufixo = "%03d".format(i)
                val novo = ClientEntity("n-$sufixo", "Novo $sufixo", "(34) 99100-${"%04d".format(i)}", source = "contatos")
                clientsSeed += novo
                novosGravados += ClienteGravado(novo)

                val bloqCli = ClientEntity("b-$sufixo", "Bloq $sufixo", "(34) 99200-${"%04d".format(i)}")
                clientsSeed += bloqCli
                val foto = binding(chatId(1_000 + i), "Bloq $sufixo", clientId = bloqCli.id, blocked = false)
                bindingsSeed += foto.copy(blocked = true, paused = true)
                bloqueiosGravados += BloqueioGravado("Bloq $sufixo", FotoBloqueio(foto, null))
                linhas += LinhaImportacao.Bloqueado("Bloq $sufixo", jaEstava = false)
            }
            // Outra conversa ativa fora do grupo impede o desbloqueio de Bloq 000.
            bindingsSeed += binding(chatId(9_999), "Bloq 000 Extra", clientId = "b-000", blocked = false)
            dao.saveClients(clientsSeed)
            dao.saveMessagingBindings(bindingsSeed)
            dao.saveConversation(
                ConversationSessionEntity(
                    conversationId = chatId(8_888),
                    clientId = "n-000",
                    step = "BOOK",
                    service = null,
                    professional = null,
                    date = null,
                    time = null,
                    paused = false,
                    updatedAt = agora,
                    bookingKey = "bk-8888",
                ),
            )
        }

        val recibo = ReciboImportacao(
            linhas = linhas,
            clientes = novosGravados,
            bloqueios = bloqueiosGravados,
        )

        capturedQueries.clear()
        val previsao = importacao.preverDesfazer(recibo)
        val sqlPrev = capturedQueries.toList()
        val byIdsPrev = sqlPrev.filter { norm(it.sql).startsWith("select * from messaging_bindings where conversationid in") }
        val clientIdsPrev = sqlPrev.filter { norm(it.sql).startsWith("select distinct clientid from messaging_bindings where clientid in") }
        val bindingsPrev = sqlPrev.filter { norm(it.sql).startsWith("select * from messaging_bindings where clientid in") && norm(it.sql).contains("blocked = 0") }
        val clientsPrev = sqlPrev.filter { norm(it.sql).startsWith("select * from clients where id in") }

        assertEquals(listOf(500, 5), byIdsPrev.map { it.bindArgs.size })
        assertEquals(listOf(500, 5), clientIdsPrev.map { it.bindArgs.size })
        assertEquals(listOf(500, 5), bindingsPrev.map { it.bindArgs.size })
        assertEquals(listOf(500, 500, 10), clientsPrev.map { it.bindArgs.size })
        assertEquals(1, sqlPrev.count { norm(it.sql) == "select distinct clientid from conversation_sessions" })
        assertEquals(0, sqlPrev.count { norm(it.sql) == "select * from messaging_bindings" })
        assertEquals(0, sqlPrev.count { norm(it.sql).startsWith("select * from conversation_sessions order by") })

        capturedQueries.clear()
        val desfeito = (importacao.desfazer(recibo) as ResultadoDesfazer.Desfeito).efeito
        val sqlDesf = capturedQueries.toList()
        assertEquals(previsao, desfeito)
        assertEquals(504, desfeito.saem.size)
        assertEquals(listOf("Novo 000"), desfeito.continuamSemTelefone)
        assertEquals(504, desfeito.desbloqueados.size)
        assertEquals(listOf("Bloq 000"), desfeito.seguemBloqueados)
        assertEquals(0, sqlDesf.count { norm(it.sql) == "select * from messaging_bindings" })
        assertEquals(0, sqlDesf.count { norm(it.sql).startsWith("select * from conversation_sessions order by") })
        assertTrue(requireNotNull(dao.messagingBinding(chatId(1_000))).blocked)
        assertFalse(requireNotNull(dao.messagingBinding(chatId(1_001))).blocked)
    }

    @Test(timeout = 30_000)
    fun `haOQueAprender, marcadoresComOutroBloqueado and devolver preserve exact semantics`() = runBlocking {
        // 1) haOQueAprender(): ignora fontes sem nomeNoWhatsApp ou sem chaveHash e reconhece emoji > U+2063.
        val hashSemNome = preBlockId("k-hash-sem-nome")
        val hashApelido = preBlockId("k-apelido")
        dao.saveClients(
            listOf(
                ClientEntity("c-man", "Manual", "(34) 99000-0001", source = null),
                ClientEntity("c-wa", "Robo", "(34) 99000-0002", source = "whatsapp"),
                ClientEntity("c-puro", "Puro", "(34) 99000-0003", source = "contatos"),
                ClientEntity("c-so-hash", "SoHash", "(34) 99000-0004", source = encodeOrigem(OrigemCliente.Contatos(null, null, hashSemNome))),
                ClientEntity("c-apelido", "SoApelido", "(34) 99000-0005", source = encodeOrigem(OrigemCliente.Contatos(null, "Apelido", hashApelido))),
                ClientEntity("c-sem-hash", "SemHash", "(34) 99000-0006", source = encodeOrigem(OrigemCliente.Contatos("Nome Sem Hash", null, null))),
            ),
        )
        val fonteVazia = FonteContada(LeituraContatos.Lidos(emptyList(), truncado = false))
        capturedQueries.clear()
        val nada = ContatosRenomeSync(db, fonteVazia, temPermissao = { true }).sincronizar()
        assertEquals(ResultadoRenomeSync.Concluido(0, 0), nada)
        assertEquals("agenda nao deve ser lida sem candidato", 0, fonteVazia.chamadas)
        assertEquals(1, capturedQueries.count { norm(it.sql).startsWith("select source from clients where source > 'contatos\u2063'") })
        assertEquals(0, capturedQueries.count { norm(it.sql).contains("source = 'contatos'") })

        val emojiAntigo = "\uD83D\uDE0E VIP Antigo"
        val emojiNovo = "\uD83D\uDE0E VIP Novo"
        val hashEmoji = preBlockId("k-emoji-sync")
        dao.saveClient(
            ClientEntity(
                "c-emoji",
                "Cliente Emoji",
                "(34) 99000-0007",
                source = encodeOrigem(OrigemCliente.Contatos(emojiAntigo, null, hashEmoji)),
            ),
        )
        val fonteEmoji = FonteContada(LeituraContatos.Lidos(listOf(contato("k-emoji-sync", emojiNovo, "(34) 99000-0007")), truncado = false))
        val concluiu = ContatosRenomeSync(db, fonteEmoji, temPermissao = { true }).sincronizar()
        assertEquals(ResultadoRenomeSync.Concluido(1, 0), concluiu)
        assertEquals(1, fonteEmoji.chamadas)
        assertEquals(
            OrigemCliente.Contatos(emojiNovo, emojiAntigo, hashEmoji),
            decodeOrigem(requireNotNull(dao.client("c-emoji")).source),
        )

        // 2) marcadoresComOutroBloqueado: usa blockedMessagingBindings (blocked < 0 UNION ALL blocked > 0);
        // homonimo ativo nao protege marcador e valores crus nao-1 (2 e -1) tambem contam como bloqueados.
        val conv1 = chatId(2_001)
        val outraAtiva = chatId(2_002)
        val outraBloq = chatId(2_003)
        val marc1 = preBlockId("k-marc-bloq")
        dao.saveMessagingBindings(
            listOf(
                binding(conv1, "A".repeat(119) + "B", blocked = true),
                binding(outraAtiva, "A".repeat(119) + "B Ativa", blocked = false),
                binding(outraBloq, "A".repeat(119) + "B Bloq", blocked = true),
                marcador(marc1, "A".repeat(119) + "\u2063B Extra"),
            ),
        )
        capturedQueries.clear()
        assertEquals(1, acoes.desbloquearDoDesfazer(listOf(conv1, marc1), agora))
        assertNotNull("outra conversa bloqueada protege marcador", dao.messagingBinding(marc1))
        assertEquals(
            1,
            capturedQueries.count {
                norm(it.sql) == "select * from messaging_bindings where blocked < 0 union all select * from messaging_bindings where blocked > 0"
            },
        )
        assertEquals(0, capturedQueries.count { norm(it.sql) == "select * from messaging_bindings" })

        dao.saveMessagingBindings(
            listOf(
                binding(conv1, "A".repeat(119) + "B", blocked = true),
                binding(outraBloq, "A".repeat(119) + "B Bloq", blocked = false),
            ),
        )
        assertEquals(2, acoes.desbloquearDoDesfazer(listOf(conv1, marc1), agora + 10L))
        assertNull("com homonimos apenas ativos, marcador e removido", dao.messagingBinding(marc1))

        // Valores crus nao-1 (2 e -1) em blocked: blockedMessagingBindings() os retorna e protege o marcador.
        val convRaw = chatId(2_010)
        val outraRawDois = chatId(2_011)
        val outraRawNeg = chatId(2_012)
        val marcRaw = preBlockId("k-marc-raw")
        dao.saveMessagingBindings(
            listOf(
                binding(convRaw, "A".repeat(119) + "C", blocked = true),
                binding(outraRawDois, "A".repeat(119) + "C Raw2", blocked = true),
                binding(outraRawNeg, "A".repeat(119) + "C RawNeg", blocked = true),
                marcador(marcRaw, "A".repeat(119) + "\u2063C Extra"),
            ),
        )
        val writable = db.openHelper.writableDatabase
        writable.execSQL("UPDATE messaging_bindings SET blocked = 2 WHERE conversationId = ?", arrayOf<Any>(outraRawDois))
        writable.execSQL("UPDATE messaging_bindings SET blocked = -1 WHERE conversationId = ?", arrayOf<Any>(outraRawNeg))
        val idsBloqueados = clientesDao.blockedMessagingBindings().map { it.conversationId }.toSet()
        assertTrue("blockedMessagingBindings retorna blocked = 2", outraRawDois in idsBloqueados)
        assertTrue("blockedMessagingBindings retorna blocked = -1", outraRawNeg in idsBloqueados)

        writable.execSQL("UPDATE messaging_bindings SET blocked = 0 WHERE conversationId = ?", arrayOf<Any>(outraRawNeg))
        assertEquals(1, acoes.desbloquearDoDesfazer(listOf(convRaw, marcRaw), agora + 20L))
        assertNotNull("homonimo com blocked = 2 protege marcador", dao.messagingBinding(marcRaw))

        dao.saveMessagingBinding(binding(convRaw, "A".repeat(119) + "C", blocked = true))
        writable.execSQL("UPDATE messaging_bindings SET blocked = 0 WHERE conversationId = ?", arrayOf<Any>(outraRawDois))
        writable.execSQL("UPDATE messaging_bindings SET blocked = -1 WHERE conversationId = ?", arrayOf<Any>(outraRawNeg))
        assertEquals(1, acoes.desbloquearDoDesfazer(listOf(convRaw, marcRaw), agora + 30L))
        assertNotNull("homonimo com blocked = -1 protege marcador", dao.messagingBinding(marcRaw))

        dao.saveMessagingBinding(binding(convRaw, "A".repeat(119) + "C", blocked = true))
        writable.execSQL("UPDATE messaging_bindings SET blocked = 0 WHERE conversationId = ?", arrayOf<Any>(outraRawNeg))
        assertEquals(2, acoes.desbloquearDoDesfazer(listOf(convRaw, marcRaw), agora + 40L))
        assertNull("sem homonimo bloqueado (nem valor cru), marcador e removido", dao.messagingBinding(marcRaw))

        // 3) acaoConfirmadaNoBanco("devolver"): usa activeMessagingBindings (blocked = 0) para sharedClientIds.
        val devConv = chatId(3_001)
        val devBloqIrma = chatId(3_002)
        val devAtivaIrma = chatId(3_003)
        dao.saveClient(ClientEntity("c-dev", "Cliente Dev", "(34) 99000-9999"))
        dao.saveMessagingBindings(
            listOf(
                binding(devConv, "Cliente Dev", clientId = "c-dev", blocked = false, paused = true, pausedAt = 0L),
                binding(devBloqIrma, "Cliente Dev Bloq", clientId = "c-dev", blocked = true, paused = true, pausedAt = 0L),
            ),
        )
        capturedQueries.clear()
        assertFalse(
            "conversa irma bloqueada nao deve entrar em sharedClientIds nem confirmar devolver",
            acoes.acaoConfirmadaNoBanco("devolver", listOf(devConv), "c-dev", agora),
        )
        assertEquals(1, capturedQueries.count { norm(it.sql) == "select * from messaging_bindings where blocked = 0" })
        assertEquals(0, capturedQueries.count { norm(it.sql) == "select * from messaging_bindings" })

        // Com irma ativa compartilhando c-dev, estado vira DuasConversas (fora dos 4 estados pendentes de devolver).
        dao.saveMessagingBinding(
            binding(devAtivaIrma, "Cliente Dev Ativa", clientId = "c-dev", blocked = false, paused = false),
        )
        assertTrue(acoes.acaoConfirmadaNoBanco("devolver", listOf(devConv), "c-dev", agora))

        // Sem irma ativa e com pausa removida (RoboResponde), devolver esta confirmado.
        dao.saveMessagingBindings(
            listOf(
                binding(devAtivaIrma, "Cliente Dev Ativa", clientId = "c-dev", blocked = true, paused = true),
                binding(devConv, "Cliente Dev", clientId = "c-dev", blocked = false, paused = false),
            ),
        )
        assertTrue(acoes.acaoConfirmadaNoBanco("devolver", listOf(devConv), "c-dev", agora))
    }
}
