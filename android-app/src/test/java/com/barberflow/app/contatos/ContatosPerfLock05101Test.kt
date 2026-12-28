package com.barberflow.app.contatos

import android.content.Context
import android.os.Looper
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.clientesconversas.FotoBloqueio
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões do lote 0.5.101-contatos-perf-lock:
 * - ContatosReconhecimento: eliminação dos loops O(k²) em `saoMesmaPessoa`, `ProcuraPorRotuloDeTelefone.buscar`
 *   (e `outroContatoComMesmoNumero`), `provisorio` e `marcadorId` preservando 100% da semântica par a par;
 * - ContatosListaTela: cálculo pesado (`reconhecerContatos` + `IndiceBuscaContatos`) fora da Main thread acima do
 *   limiar e estado `!bancoCarregado` / `!listaPronta` mantendo subtítulo visível e anúncio TalkBack (portrait e landscape);
 * - ContatosRenomeSync: proteção de gravação sob `DataMaintenanceLock.withProcessingIfIdle` + `ManutencoesTerminadas`
 *   e cache de `nomeRepetido` em `IndiceContatos`;
 * - ContatosImportacao: indexação de `anotarOutrosQueEscreveram` por telefone normalizado e de
 *   `desfazerConversasPorGrupo` por mapa de clientes/conversas com fusão transitiva.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
internal class ContatosPerfLock05101Test : ClientesHarness() {
    private lateinit var db: AppDatabase
    private lateinit var fonte: FonteFalsa
    private lateinit var importacao: ContatosImportacao
    private var sequencia = 0
    private val agora = 3_000_000L
    private val lockObservadoNoUpdate = AtomicBoolean(false)

    private val dao get() = db.dao()
    private val clientesDao get() = db.clientesDao()

    private class FonteFalsa(
        var leitura: LeituraContatos,
        var aoLer: (suspend () -> Unit)? = null,
    ) : ContatosFonte {
        override suspend fun ler(): LeituraContatos {
            aoLer?.invoke()
            return leitura
        }
    }

    /** Dispatcher controlável que executa cada tarefa enfileirada em uma thread worker dedicada (fora da Main thread). */
    private class DispatcherControlado : CoroutineDispatcher() {
        private val fila = ArrayDeque<Runnable>()
        val ultimaThread = AtomicReference<Thread?>(null)
        var tarefasExecutadas = 0
            private set

        @Synchronized
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            fila.addLast(block)
        }

        @Synchronized
        fun pendentes(): Int = fila.size

        fun executarTudoForaDaMain() {
            while (true) {
                val proxima = synchronized(this) { fila.removeFirstOrNull() } ?: break
                var falha: Throwable? = null
                val worker = Thread({
                    ultimaThread.set(Thread.currentThread())
                    try {
                        proxima.run()
                    } catch (t: Throwable) {
                        falha = t
                    }
                }, "contatos-calc-worker")
                worker.start()
                worker.join(10_000L)
                falha?.let { throw it }
                tarefasExecutadas++
            }
        }
    }

    @Before
    fun setUp() {
        sequencia = 0
        lockObservadoNoUpdate.set(false)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (sql.trimStart().startsWith("UPDATE clients", ignoreCase = true) &&
                        DataMaintenanceLock.processingMutex.isLocked
                    ) {
                        lockObservadoNoUpdate.set(true)
                    }
                },
                Executor { it.run() },
            )
            .build()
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
        source = encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp, apelido, chave?.let { preBlockId(it) })),
        nameConfirmed = true,
    )

    private fun conversa(
        id: String,
        rotulo: String,
        clientId: String? = null,
        bloqueada: Boolean = false,
        automationSince: Long = 10L,
    ): MessagingBindingEntity = MessagingBindingEntity(
        conversationId = id,
        displayLabel = rotulo,
        clientId = clientId,
        paused = bloqueada,
        lastSeenAt = 5_000L,
        automationSince = automationSince,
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

    private fun saoMesmaPessoaReferenciaParAPar(contatos: List<ContatoCelular>): Boolean {
        if (contatos.isEmpty()) return false
        if (contatos.size == 1) return true
        val unicos = contatos.map { it.numeros.singleOrNull() ?: return false }
        for (i in unicos.indices) {
            for (j in i + 1 until unicos.size) {
                if (!mesmoTelefoneSemDuvidaDeDdd(unicos[i], unicos[j])) return false
            }
        }
        return true
    }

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

    // -----------------------------------------------------------------------------------------------------------------
    // 1. ContatosReconhecimento: saoMesmaPessoa O(k) e caches por grupo
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `saoMesmaPessoa matches pairwise semantics on distinct area codes, dual normalized forms, triangles and foreign numbers`() {
        assertFalse(saoMesmaPessoa(emptyList()))
        assertTrue(saoMesmaPessoa(listOf(contato(1L, "k1", "Ana"))))
        assertTrue(
            saoMesmaPessoa(
                listOf(contato(1L, "k1", "Ana", num("(34) 99000-1111"), num("(34) 3232-1100"))),
            ),
        )

        // Contra-exemplo não-transitivo: u0 tem DDD 34 e normalizado DDD 11; u1 tem 34 e u2 tem 11 -> u1 x u2 falha!
        val dual34e11 = contato(1L, "k1", "João", num("(34) 99000-1111", "+5511990001111"))
        val so34 = contato(2L, "k2", "João", num("(34) 99000-1111"))
        val so11 = contato(3L, "k3", "João", num("(11) 99000-1111"))
        assertFalse(saoMesmaPessoa(listOf(dual34e11, so34, so11)))
        assertEquals(
            saoMesmaPessoaReferenciaParAPar(listOf(dual34e11, so34, so11)),
            saoMesmaPessoa(listOf(dual34e11, so34, so11)),
        )

        // Triângulo K3 de pares de formas com DDD: todo par se intersecta -> true; adicionar 4ª chave disjunta -> false.
        val dual11e21 = contato(4L, "k4", "João", num("(11) 99000-1111", "+5521990001111"))
        val dual34e21 = contato(5L, "k5", "João", num("(34) 99000-1111", "+5521990001111"))
        val dual34e41 = contato(6L, "k6", "João", num("(34) 99000-1111", "+5541990001111"))
        assertTrue(saoMesmaPessoa(listOf(dual34e11, dual11e21, dual34e21)))
        assertFalse(saoMesmaPessoa(listOf(dual34e11, dual11e21, dual34e21, dual34e41)))

        // Estrela em DDD 34: todos compartilham DDD 34 -> true.
        assertTrue(saoMesmaPessoa(listOf(dual34e11, dual34e21, dual34e41)))

        // Estrangeiros +1 vs 001 (com 8+ dígitos úteis) e recusa abaixo de 8 dígitos úteis.
        val intlPlus = contato(7L, "k7", "Bob", num("+1 555 123 4567"))
        val intlZero = contato(8L, "k8", "Bob", num("001 555 123 4567"))
        assertTrue(saoMesmaPessoa(listOf(intlPlus, intlZero)))

        val intlCurtoPlus = contato(9L, "k9", "Bob", num("+1 555 1234"))
        val intlCurtoZero = contato(10L, "k10", "Bob", num("001 555 1234"))
        assertTrue(saoMesmaPessoa(listOf(intlCurtoPlus, intlCurtoZero)))

        val intlMenorQueOitoPlus = contato(13L, "k13", "Bob", num("+1 234567"))
        val intlMenorQueOitoZero = contato(14L, "k14", "Bob", num("001 234567"))
        assertFalse(saoMesmaPessoa(listOf(intlMenorQueOitoPlus, intlMenorQueOitoZero)))

        // Número inválido (+55 sem DDD) nunca casa.
        val invalido1 = contato(11L, "k11", "Inv", num("+55 99999-1234"))
        val invalido2 = contato(12L, "k12", "Inv", num("+55 99999-1234"))
        assertFalse(saoMesmaPessoa(listOf(invalido1, invalido2)))

        // Conferência sistemática 1:1 contra a referência par a par em várias combinações.
        val universo = listOf(
            contato(20L, "u0", "X", num("(34) 99000-1111")),
            contato(21L, "u1", "X", num("+55 34 99000-1111")),
            contato(22L, "u2", "X", num("015 34 9000-1111")),
            contato(23L, "u3", "X", num("(11) 99000-1111")),
            contato(24L, "u4", "X", num("99000-1111")),
            contato(25L, "u5", "X", num("9000-1111")),
            contato(26L, "u6", "X", num("99000-1111", "+5534990001111")),
            contato(27L, "u7", "X", num("(34) 99000-1111", "+5511990001111")),
            contato(28L, "u8", "X", num("(11) 99000-1111", "+5521990001111")),
            contato(29L, "u9", "X", num("(34) 99000-1111", "+5521990001111")),
            contato(30L, "u10", "X", num("+1 555 123 4567")),
            contato(31L, "u11", "X", num("001 555 123 4567")),
            contato(32L, "u12", "X", num("+376 123 456")),
            contato(33L, "u13", "X", num("00376 123 456")),
        )
        for (i in universo.indices) {
            for (j in i + 1 until universo.size) {
                val par = listOf(universo[i], universo[j])
                assertEquals("par ($i,$j)", saoMesmaPessoaReferenciaParAPar(par), saoMesmaPessoa(par))
                for (k in j + 1 until universo.size) {
                    val trio = listOf(universo[i], universo[j], universo[k])
                    assertEquals("trio ($i,$j,$k)", saoMesmaPessoaReferenciaParAPar(trio), saoMesmaPessoa(trio))
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun `reconhecerContatos handles large same-person group with provisional phone-label and marker in linear time`() {
        val k = 600
        val formatos = listOf("(34) 99000-1111", "+55 34 99000-1111", "015 34 99000-1111", "(34) 9000-1111")
        val grupo = (0 until k).map { i ->
            contato(i.toLong() + 1L, "k-dup-$i", "Maria Repetida", num(formatos[i % formatos.size]))
        }
        val provisorio = cliente("c-prov", "Cliente WhatsApp", "(34) 99000-1111", source = "whatsapp", nameConfirmed = false)
        val chatRotulo = conversa("wa:rotulo", "+55 34 99000-1111", "c-prov")
        val ultimoMarcadorId = preBlockId("k-dup-${k - 1}")
        val marcadorUltimo = marcador(ultimoMarcadorId, "Maria Repetida")

        val reconhecidos = reconhecerContatos(
            contatos = grupo,
            clientes = listOf(provisorio),
            conversas = listOf(chatRotulo, marcadorUltimo),
            truncado = false,
        )

        assertEquals(k, reconhecidos.size)
        assertTrue(reconhecidos.none { it.nomeRepetido })
        assertTrue(reconhecidos.all { it.bloquearLiberado })
        assertTrue(reconhecidos.all { it.reconhecimento == Reconhecimento.JaConversou("wa:rotulo") })
        assertTrue(reconhecidos.all { it.provisorioId == "c-prov" })
        assertTrue(reconhecidos.all { it.marcadorId == ultimoMarcadorId })

        // Outro contato com nome diferente e o mesmo número derruba a prova pelo rótulo para todo o grupo.
        val outroComMesmoNumero = contato(9999L, "k-outro", "Outro Nome", num("(34) 99000-1111"))
        val comConflito = reconhecerContatos(
            contatos = grupo + outroComMesmoNumero,
            clientes = listOf(provisorio.copy(phone = "")),
            conversas = listOf(chatRotulo, marcadorUltimo),
            truncado = false,
        )
        assertTrue(comConflito.take(k).all { it.reconhecimento == Reconhecimento.Livre && it.provisorioId == null })
    }

    // -----------------------------------------------------------------------------------------------------------------
    // 2. ContatosListaTela: cálculo off-main-thread + estado !bancoCarregado / !listaPronta
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `ContatosListaTela runs heavy recognition and search index off the main thread and keeps loading state coherent`() {
        val contatos = (1..80).map { i ->
            contato(i.toLong(), "k-$i", "Contato ${i.toString().padStart(2, '0')}", num("(34) 99100-${1000 + i}"))
        }
        val dispatcher = DispatcherControlado()
        val leitura = mutableStateOf<LeituraContatos?>(LeituraContatos.Lidos(contatos, truncado = false))
        val salvos = mutableListOf<ContatosEscolhas>()

        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = leitura.value,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = { salvos += it },
                onFechar = {},
                calculoDispatcher = dispatcher,
            )
        }

        // Enquanto o worker não terminou, não mostra "Nenhum contato com telefone" nem contagens, e mantém subtítulo + esqueleto.
        assertEquals("cálculo pesado deve ser despachado fora da Main thread", 1, dispatcher.pendentes())
        mostra(LISTA_CONFERINDO)
        naoMostra("Contato 01", ContatosTextos.VAZIO_TODOS_TITULO, ContatosTextos.LISTA_LENDO)
        assertFalse(clickableWithText(ContatosTextos.SALVAR_ESCOLHAS).isEnabled())
        assertTrue("Todos" in descriptions() && descriptions().none { it.startsWith("Todos, ") })

        dispatcher.executarTudoForaDaMain()
        settle()

        val mainThread = Looper.getMainLooper().thread
        assertNotEquals("reconhecimento e índice precisam rodar fora da Main thread", mainThread, dispatcher.ultimaThread.get())
        mostra("Contato 01", "80 contatos. Escolha só quem importa.")
        assertTrue("Todos, 80" in descriptions())

        // Índice de busca construído fora da Main thread encontra o último contato corretamente.
        val campoBusca = allNodes().first {
            it.config.contains(SemanticsActions.SetText) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(ContatosTextos.BUSCA_CONTATOS)
        }
        check(campoBusca.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Contato 80")))
        settle()
        mostra("Contato 80")
        naoMostra("Contato 01")
    }

    @Test(timeout = 30_000)
    fun `ContatosListaTela ignores stale off-main-thread calculation when inputs change mid-flight`() {
        val loteAntigo = (1..70).map { i ->
            contato(i.toLong(), "k-old-$i", "Antigo ${i.toString().padStart(2, '0')}", num("(34) 99300-${1000 + i}"))
        }
        val loteNovo = (1..70).map { i ->
            contato(200L + i, "k-new-$i", "Novo ${i.toString().padStart(2, '0')}", num("(34) 99400-${1000 + i}"))
        }
        val dispatcher = DispatcherControlado()
        val leitura = mutableStateOf<LeituraContatos?>(LeituraContatos.Lidos(loteAntigo, truncado = false))

        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = leitura.value,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                calculoDispatcher = dispatcher,
            )
        }
        assertEquals(1, dispatcher.pendentes())

        // Antes de o lote antigo terminar, chega uma leitura nova: o cálculo antigo é cancelado e nunca sobrescreve o novo.
        leitura.value = LeituraContatos.Lidos(loteNovo, truncado = false)
        settle()
        dispatcher.executarTudoForaDaMain()
        settle()

        mostra("Novo 01", "70 contatos. Escolha só quem importa.")
        naoMostra("Antigo 01", LISTA_CONFERINDO)
    }

    @Test(timeout = 30_000)
    fun `ContatosListaTela keeps list, scroll position and open dialog when conversas updates on large list`() {
        val contatos = (1..80).map { i ->
            contato(
                i.toLong(),
                "k-$i",
                "Contato ${i.toString().padStart(2, '0')}",
                num("(34) 99100-${1000 + i}"),
                num("(34) 99200-${1000 + i}"),
            )
        }
        val nomesDeContato = contatos.mapTo(HashSet(contatos.size)) { it.nome }
        val dispatcher = DispatcherControlado()
        val leitura = mutableStateOf<LeituraContatos?>(LeituraContatos.Lidos(contatos, truncado = false))
        val conversas = mutableStateOf<List<MessagingBindingEntity>>(emptyList())

        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = leitura.value,
                clientes = emptyList(),
                conversas = conversas.value,
                onSalvar = {},
                onFechar = {},
                calculoDispatcher = dispatcher,
            )
        }
        dispatcher.executarTudoForaDaMain()
        settle()

        fun nomesVisiveisNaLista(): List<String> {
            val lista = roots().first().walk().first {
                it.config.contains(SemanticsActions.ScrollBy) &&
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            }
            val listaBounds = lista.boundsInRoot
            return lista.walk()
                .filter { it.layoutInfo.isPlaced && !it.boundsInRoot.isEmpty && it.boundsInRoot.overlaps(listaBounds) }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().asSequence().map { text -> text.text } }
                .filter { it in nomesDeContato }
                .toList()
        }

        // Rola a lista e abre QualNumeroSheet em um contato atualmente visível.
        rolarLista(400f * density)
        val visiveisAntes = nomesVisiveisNaLista()
        assertTrue("a lista rolou para além do primeiro item: $visiveisAntes", visiveisAntes.isNotEmpty() && "Contato 01" !in visiveisAntes)
        assertTrue("Contato 80 está abaixo da área visível: $visiveisAntes", "Contato 80" !in visiveisAntes)
        val alvo = visiveisAntes.first()
        tocar(nodeWithDescription("Cliente, $alvo"), "Cliente $alvo")
        mostra(ContatosTextos.QUAL_NUMERO_TITULO, ContatosTextos.qualNumeroTexto(alvo, 2))

        // Room emite uma conversa nova em segundo plano com o mesmo lidos: mantém a lista atual, a rolagem e o diálogo aberto
        // sem voltar ao esqueleto nem anunciar LISTA_CONFERINDO enquanto o recálculo roda fora da Main thread.
        conversas.value = listOf(conversa("wa:nova", "Contato 80"))
        settle()
        assertEquals("novo cálculo assíncrono deve ficar enfileirado", 1, dispatcher.pendentes())
        naoMostra(LISTA_CONFERINDO)
        assertTrue(
            "sem anúncio Polite de conferência durante atualização de conversas",
            descriptions().none { it.contains(LISTA_CONFERINDO) },
        )
        mostra(ContatosTextos.QUAL_NUMERO_TITULO, ContatosTextos.qualNumeroTexto(alvo, 2))
        assertEquals(visiveisAntes, nomesVisiveisNaLista())

        // Quando o recálculo em segundo plano conclui, as contagens atualizam preservando rolagem e diálogo aberto.
        dispatcher.executarTudoForaDaMain()
        settle()
        naoMostra(LISTA_CONFERINDO)
        mostra(ContatosTextos.QUAL_NUMERO_TITULO, ContatosTextos.qualNumeroTexto(alvo, 2))
        assertEquals(visiveisAntes, nomesVisiveisNaLista())
        assertTrue("Já conversaram, 1" in descriptions())

        // O diálogo que sobreviveu à atualização continua funcional para concluir a escolha.
        clicar(ContatosTextos.USAR_ESTE_NUMERO)
        naoMostra(ContatosTextos.QUAL_NUMERO_TITULO)
        mostra("1 cliente")
        assertEquals(visiveisAntes, nomesVisiveisNaLista())

        // Quando chega uma NOVA leitura (lidos distinto), volta ao esqueleto + LISTA_CONFERINDO até o recálculo concluir.
        val loteNovo = (1..70).map { i ->
            contato(200L + i, "k-new-$i", "Novo ${i.toString().padStart(2, '0')}", num("(34) 99400-${1000 + i}"))
        }
        leitura.value = LeituraContatos.Lidos(loteNovo, truncado = false)
        settle()
        assertEquals(1, dispatcher.pendentes())
        mostra(LISTA_CONFERINDO)
        naoMostra(alvo)

        dispatcher.executarTudoForaDaMain()
        settle()
        mostra("Novo 01", "70 contatos. Escolha só quem importa.")
        naoMostra(LISTA_CONFERINDO)
    }

    @Test(timeout = 30_000)
    fun `ContatosListaTela when bancoCarregado is false keeps subtitle and polite liveRegion in portrait`() {
        val ana = contato(1L, "k-ana", "Ana Paula", num("(34) 99222-3333"))
        val carregado = mutableStateOf(false)
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(ana), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                bancoCarregado = carregado.value,
            )
        }

        mostra(LISTA_CONFERINDO)
        naoMostra("Ana Paula", ContatosTextos.LISTA_LENDO)
        assertEquals(LiveRegionMode.Polite, nodeWithText(LISTA_CONFERINDO).config.getOrNull(SemanticsProperties.LiveRegion))
        assertFalse(clickableWithText(ContatosTextos.SALVAR_ESCOLHAS).isEnabled())

        carregado.value = true
        settle()
        mostra("Ana Paula", "1 contato. Escolha só quem importa.")
        naoMostra(LISTA_CONFERINDO)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `ContatosListaTela when bancoCarregado is false in landscape announces loading on skeleton with polite liveRegion`() {
        val ana = contato(1L, "k-ana", "Ana Paula", num("(34) 99222-3333"))
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(ana), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                bancoCarregado = false,
            )
        }

        naoMostra("Ana Paula", LISTA_CONFERINDO, ContatosTextos.LISTA_LENDO)
        val anuncios = allNodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(LISTA_CONFERINDO)
        }
        assertEquals("esqueleto anuncia carregamento uma vez em paisagem", 1, anuncios.size)
        assertEquals(LiveRegionMode.Polite, anuncios.single().config.getOrNull(SemanticsProperties.LiveRegion))
    }

    // -----------------------------------------------------------------------------------------------------------------
    // 3. ContatosRenomeSync: DataMaintenanceLock, ManutencoesTerminadas e cache nomeRepetido
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `ContatosRenomeSync refuses to write during active maintenance and succeeds afterwards holding processingMutex`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", "Carlos Velho", chave = "k-carlos"))
        dao.saveMessagingBinding(marcador(preBlockId("k-gelo"), "Gelo Velho"))
        val agenda = LeituraContatos.Lidos(
            listOf(
                contato(1L, "k-carlos", "Carlos Novo", num("(34) 99877-1203")),
                contato(2L, "k-gelo", "Gelo Novo", num("(34) 3232-1100")),
            ),
            truncado = false,
        )
        val sync = ContatosRenomeSync(db, FonteFalsa(agenda), temPermissao = { true })

        val duranteManutencao = DataMaintenanceLock.withMaintenance { sync.sincronizar() }

        assertSame(ResultadoRenomeSync.Falhou, duranteManutencao)
        assertEquals("Carlos Velho", (decodeOrigem(dao.client("c-carlos")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)
        assertEquals("Gelo Velho", dao.messagingBinding(preBlockId("k-gelo"))!!.displayLabel)

        lockObservadoNoUpdate.set(false)
        val aposManutencao = sync.sincronizar()

        assertEquals(ResultadoRenomeSync.Concluido(1, 1), aposManutencao)
        assertTrue("UPDATE clients precisa rodar sob DataMaintenanceLock.processingMutex", lockObservadoNoUpdate.get())
        assertFalse("processingMutex deve ser liberado ao fim", DataMaintenanceLock.processingMutex.isLocked)
        assertEquals("Carlos Novo", (decodeOrigem(dao.client("c-carlos")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)
        assertEquals("Gelo Novo", dao.messagingBinding(preBlockId("k-gelo"))!!.displayLabel)
    }

    @Test(timeout = 30_000)
    fun `ContatosRenomeSync aborts without writing when maintenance completes while reading contacts`() = runBlocking {
        dao.saveClient(trazido("c-carlos", "Carlos", "(34) 99877-1203", "Carlos Velho", chave = "k-carlos"))
        dao.saveMessagingBinding(marcador(preBlockId("k-gelo"), "Gelo Velho"))
        val agenda = LeituraContatos.Lidos(
            listOf(
                contato(1L, "k-carlos", "Carlos Novo", num("(34) 99877-1203")),
                contato(2L, "k-gelo", "Gelo Novo", num("(34) 3232-1100")),
            ),
            truncado = false,
        )
        val fonteComRestauracaoNoMeio = FonteFalsa(agenda) {
            // Simula restauração de cópia concluída enquanto a leitura da agenda ainda acontecia.
            DataMaintenanceLock.withMaintenance { }
        }
        val resultado = ContatosRenomeSync(db, fonteComRestauracaoNoMeio, temPermissao = { true }).sincronizar()

        assertSame(ResultadoRenomeSync.Falhou, resultado)
        assertEquals("Carlos Velho", (decodeOrigem(dao.client("c-carlos")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)
        assertEquals("Gelo Velho", dao.messagingBinding(preBlockId("k-gelo"))!!.displayLabel)
    }

    @Test(timeout = 30_000)
    fun `ContatosRenomeSync caches nomeRepetido across repeated homonym checks and renames valid same-person group`() = runBlocking {
        val contatos = ArrayList<ContatoCelular>()
        for (i in 1..25) {
            dao.saveClient(trazido("c-hom-$i", "Cli $i", "(34) 99500-${1000 + i}", "Antigo $i", chave = "k-hom-$i"))
            contatos += contato(i.toLong(), "k-hom-$i", "Homônimo", num("(34) 99500-${1000 + i}"))
        }
        for (i in 1..250) {
            contatos += contato(1000L + i, "k-extra-$i", "Homônimo", num("(34) 99600-${1000 + i}"))
        }
        dao.saveClient(trazido("c-ok", "Ok", "(34) 99700-1111", "Ok Velho", chave = "k-ok-1"))
        for (i in 1..200) {
            contatos += contato(2000L + i, "k-ok-$i", "Ok Novo", num("(34) 99700-1111"))
        }

        val r = ContatosRenomeSync(
            db,
            FonteFalsa(LeituraContatos.Lidos(contatos, truncado = false)),
            temPermissao = { true },
        ).sincronizar()

        assertEquals(ResultadoRenomeSync.Concluido(1, 0), r)
        assertEquals("Ok Novo", (decodeOrigem(dao.client("c-ok")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)
        assertEquals("Antigo 1", (decodeOrigem(dao.client("c-hom-1")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)
        assertEquals("Antigo 25", (decodeOrigem(dao.client("c-hom-25")!!.source) as OrigemCliente.Contatos).nomeNoWhatsApp)
    }

    // -----------------------------------------------------------------------------------------------------------------
    // 4. ContatosImportacao: anotarOutrosQueEscreveram e desfazerConversasPorGrupo indexados
    // -----------------------------------------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `anotarOutrosQueEscreveram indexed lookup preserves order, dedup, collided key, no-ddd and foreign matching`() = runBlocking {
        // Conversas abertas de terceiros:
        // - Bruno e Carla compartilham (34) 99000-1111 (ordem alfabética: Bruno antes de Carla);
        // - Bruno tem 2 contatos da mesma pessoa (deve deduplicar);
        // - Davi sem DDD (99000-1111) também casa com (34) 99000-1111;
        // - Eduardo tem normalizado de DDD 11 (NÃO pode casar com DDD 34);
        // - Fábio tem a mesma LOOKUP_KEY de Ana (irmão colidido, deve aparecer);
        // - Gringo usa 001 555 123 4567 e casa com +1 555 123 4567.
        dao.saveMessagingBinding(conversa("wa:bruno", "Bruno"))
        dao.saveMessagingBinding(conversa("wa:carla", "Carla"))
        dao.saveMessagingBinding(conversa("wa:davi", "Davi Sem Ddd"))
        dao.saveMessagingBinding(conversa("wa:eduardo", "Eduardo Ddd11"))
        dao.saveMessagingBinding(conversa("wa:fabio", "Fábio Irmão"))
        dao.saveMessagingBinding(conversa("wa:gringo", "Gringo"))

        val ana = contato(1L, "k-colidida", "Ana Bloqueada", num("(34) 99000-1111"))
        val bruno1 = contato(2L, "k-bruno-1", "Bruno", num("+55 34 99000-1111"))
        val bruno2 = contato(3L, "k-bruno-2", "Bruno", num("(34) 99000-1111"))
        val carla = contato(4L, "k-carla", "Carla", num("(34) 9000-1111"))
        val davi = contato(5L, "k-davi", "Davi Sem Ddd", num("99000-1111"))
        val eduardo = contato(6L, "k-edu", "Eduardo Ddd11", num("99000-1111", "+5511990001111"))
        val fabio = contato(7L, "k-colidida", "Fábio Irmão", num("(34) 99000-1111"))
        val gringo = contato(8L, "k-gringo", "Gringo", num("001 555 123 4567"))
        val bloqGringo = contato(9L, "k-bloq-gringo", "Bloq Estrangeiro", num("+1 555 123 4567"))

        // Ruído em escala (120 conversas abertas + 120 bloqueios sem interseção) para exercitar os baldes.
        val ruidoAbertos = (1..120).map { i ->
            val nome = "Ruído Aberto ${i.toString().padStart(3, '0')}"
            dao.saveMessagingBinding(conversa("wa:ra-$i", nome))
            contato(100L + i, "k-ra-$i", nome, num("(34) 98100-${1000 + i}"))
        }
        val ruidoBloq = (1..120).map { i ->
            contato(500L + i, "k-rb-$i", "Ruído Bloq ${i.toString().padStart(3, '0')}", num("(34) 98200-${1000 + i}"))
        }

        val agenda = listOf(ana, bruno1, bruno2, carla, davi, eduardo, fabio, gringo, bloqGringo) + ruidoAbertos + ruidoBloq
        val marcas = buildList {
            add(ana to MarcaContato(TipoEscolha.BLOQUEAR))
            add(bloqGringo to MarcaContato(TipoEscolha.BLOQUEAR))
            for (rb in ruidoBloq) add(rb to MarcaContato(TipoEscolha.BLOQUEAR))
        }.toTypedArray()

        fonte.leitura = LeituraContatos.Lidos(agenda, truncado = false)
        val recibo = (importacao.gravar(daTela(agenda, *marcas)) as ResultadoGravacao.Gravado).recibo
        val linhasPorNome = recibo.linhas.filterIsInstance<LinhaImportacao.Bloqueado>().associateBy { it.nome }

        assertEquals(
            listOf("Bruno", "Carla", "Davi Sem Ddd", "Fábio Irmão"),
            linhasPorNome.getValue("Ana Bloqueada").outrosQueEscreveram,
        )
        assertEquals(
            listOf("Gringo"),
            linhasPorNome.getValue("Bloq Estrangeiro").outrosQueEscreveram,
        )
        assertTrue(ruidoBloq.all { linhasPorNome.getValue(it.nome).outrosQueEscreveram.isEmpty() })
    }

    @Test(timeout = 30_000)
    fun `desfazerConversasPorGrupo merges transitive client and conversation chains and isolates independent groups`() = runBlocking {
        // Cadeia transitiva:
        // - Nome A -> wa:1 (sem clientId) e wa:2 (c-2)
        // - Nome B -> wa:3 (c-2) e wa:4 (c-3)
        // - Nome C -> wa:5 (c-3) [modificada depois: automationSince mudou]
        // - Nome X -> compartilha wa:1 (sem clientId) com Nome A (fusão exclusivamente por grupoPorConversa)
        // Como A-B-C-X formam um único componente conexo e wa:5 mudou, NENHUM dos 4 pode ser desbloqueado.
        // Já os grupos independentes (Nome D e 60 grupos extras) devem voltar normalmente.
        val clientesIniciais = listOf(
            cliente("c-2", "Cli 2", "(34) 99100-0002"),
            cliente("c-3", "Cli 3", "(34) 99100-0003"),
            cliente("c-4", "Cli 4", "(34) 99100-0004"),
        )
        for (c in clientesIniciais) dao.saveClient(c)

        val fotoWa1 = conversa("wa:1", "Nome A", clientId = null, bloqueada = false, automationSince = 10L)
        val fotoWa2 = conversa("wa:2", "Nome A", "c-2", bloqueada = false, automationSince = 10L)
        val fotoWa3 = conversa("wa:3", "Nome B", "c-2", bloqueada = false, automationSince = 10L)
        val fotoWa4 = conversa("wa:4", "Nome B", "c-3", bloqueada = false, automationSince = 10L)
        val fotoWa5 = conversa("wa:5", "Nome C", "c-3", bloqueada = false, automationSince = 10L)
        val fotoWa6 = conversa("wa:6", "Nome D", "c-4", bloqueada = false, automationSince = 10L)

        // Estado atual no banco: todas bloqueadas, mas wa:5 teve automationSince alterado (invalida o grupo inteiro!).
        dao.saveMessagingBinding(fotoWa1.copy(blocked = true, paused = true))
        dao.saveMessagingBinding(fotoWa2.copy(blocked = true, paused = true))
        dao.saveMessagingBinding(fotoWa3.copy(blocked = true, paused = true))
        dao.saveMessagingBinding(fotoWa4.copy(blocked = true, paused = true))
        dao.saveMessagingBinding(fotoWa5.copy(blocked = true, paused = true, automationSince = 999L))
        dao.saveMessagingBinding(fotoWa6.copy(blocked = true, paused = true))

        val linhas = ArrayList<LinhaImportacao>()
        val bloqueios = ArrayList<BloqueioGravado>()
        linhas += LinhaImportacao.Bloqueado("Nome A", jaEstava = false)
        linhas += LinhaImportacao.Bloqueado("Nome B", jaEstava = false)
        linhas += LinhaImportacao.Bloqueado("Nome C", jaEstava = false)
        linhas += LinhaImportacao.Bloqueado("Nome X", jaEstava = false)
        linhas += LinhaImportacao.Bloqueado("Nome D", jaEstava = false)

        bloqueios += BloqueioGravado("Nome A", FotoBloqueio(fotoWa1, null))
        bloqueios += BloqueioGravado("Nome A", FotoBloqueio(fotoWa2, null))
        bloqueios += BloqueioGravado("Nome B", FotoBloqueio(fotoWa3, null))
        bloqueios += BloqueioGravado("Nome B", FotoBloqueio(fotoWa4, null))
        bloqueios += BloqueioGravado("Nome C", FotoBloqueio(fotoWa5, null))
        bloqueios += BloqueioGravado("Nome X", FotoBloqueio(fotoWa1, null))
        bloqueios += BloqueioGravado("Nome D", FotoBloqueio(fotoWa6, null))

        val extrasNomes = ArrayList<String>(60)
        for (i in 1..60) {
            val cid = "c-extra-$i"
            val nome = "Extra $i"
            extrasNomes += nome
            dao.saveClient(cliente(cid, nome, "(34) 99200-${1000 + i}"))
            val foto = conversa("wa:extra-$i", nome, cid, bloqueada = false, automationSince = 10L)
            dao.saveMessagingBinding(foto.copy(blocked = true, paused = true))
            linhas += LinhaImportacao.Bloqueado(nome, jaEstava = false)
            bloqueios += BloqueioGravado(nome, FotoBloqueio(foto, null))
        }

        val recibo = ReciboImportacao(linhas = linhas, bloqueios = bloqueios)
        val previa = importacao.preverDesfazer(recibo)
        assertEquals(listOf("Nome A", "Nome B", "Nome C", "Nome X"), previa.seguemBloqueados)
        assertEquals(listOf("Nome D") + extrasNomes, previa.desbloqueados)

        val desfeito = (importacao.desfazer(recibo) as ResultadoDesfazer.Desfeito).efeito
        assertEquals(previa, desfeito)
        assertTrue(dao.messagingBinding("wa:1")!!.blocked)
        assertTrue(dao.messagingBinding("wa:2")!!.blocked)
        assertTrue(dao.messagingBinding("wa:3")!!.blocked)
        assertTrue(dao.messagingBinding("wa:4")!!.blocked)
        assertTrue(dao.messagingBinding("wa:5")!!.blocked)
        assertFalse(dao.messagingBinding("wa:6")!!.blocked)
        assertFalse(dao.messagingBinding("wa:extra-60")!!.blocked)
    }
}
