package com.barberflow.app.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HealthPanel
import com.barberflow.app.clientesconversas.BlocoWhatsApp
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.CorrigirConversaConteudo
import com.barberflow.app.clientesconversas.EscolherClienteConteudo
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.mensagens.textoParaTalkBackExemploConversa
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ClientesTela
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Regressões de performance (`remember` sem staleness), acessibilidade (`heading()`, `liveRegion`,
 * `contentDescription`) e conversão de dias da semana independentemente de locale do lote
 * `05104-perf-telas-restantes`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class PerfTelasRestantes05104Test : ClientesTelaHarness() {
    @Volatile
    private var pauseQueries = false
    private val pendingQueries = ConcurrentLinkedQueue<Runnable>()
    private var extraExecutor: ExecutorService? = null
    private var extraDb: AppDatabase? = null
    private var panelMounted by mutableStateOf(true)

    @Before
    fun preparaEstadoPausavel() {
        pauseQueries = false
        pendingQueries.clear()
        panelMounted = true
    }

    @After
    fun fechaBancoPausavel() {
        panelMounted = false
        if (extraDb != null) {
            runCatching { settle() }
        }
        pauseQueries = false
        val executor = extraExecutor
        while (true) {
            val task = pendingQueries.poll() ?: break
            if (executor != null && !executor.isShutdown) {
                runCatching { executor.execute(task) }
            }
        }
        pendingQueries.clear()
        extraDb?.let { runCatching { it.close() } }
        extraDb = null
        extraExecutor?.let { runCatching { it.shutdownNow() } }
        extraExecutor = null
    }

    private fun appDataVazio() = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun unmergedExact(texto: String, nodes: List<SemanticsNode> = allUnmergedNodes()): SemanticsNode =
        nodes.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto
        } ?: error("nenhum nó de texto '$texto'; textos=${texts()}")

    // ---- 1. ClientesTela ----

    @Test(timeout = 30_000)
    fun `clientesTela CarregandoIndicador expoe LiveRegionMode Polite`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                clientsLoaded = false,
                messagingBindingsLoaded = false,
                conversationsLoaded = false,
            ),
        )
        mostrar {
            ClientesTela(
                db = db,
                data = state,
                host = hostTela(),
                robot = robo,
                esperarAviso = { relogioDaFaixa(it) },
                abrirComVoce = pedidoComVoce,
                onComVoceAtendido = { pedidosAtendidos.incrementAndGet(); pedidoComVoce = false },
            )
        }

        assertEquals(
            LiveRegionMode.Polite,
            unmergedExact("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )

        // Carregamento específico do filtro "Com você" com conversas ainda pendentes.
        pedidoComVoce = true
        state = state.copy(
            clients = listOf(andre),
            clientsLoaded = true,
            messagingBindingsLoaded = true,
            conversationsLoaded = false,
        )
        settle()
        assertEquals(
            LiveRegionMode.Polite,
            unmergedExact("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )

        state = state.copy(conversationsLoaded = true)
        settle()
        naoMostra("Carregando…")
    }

    @Test(timeout = 30_000)
    fun `clientesTela atualiza itensCartao clienteEmEdicao e remocao sem staleness quando AppData muda`() {
        val andreRenomeado = andre.copy(name = "André Renomeado")
        var state by mutableStateOf(
            appDataVazio().copy(
                clients = listOf(andre),
                messagingBindings = listOf(estranho),
                appointments = emptyList(),
            ),
        )
        mostrar {
            ClientesTela(
                db = db,
                data = state,
                host = hostTela(),
                robot = robo,
                esperarAviso = { relogioDaFaixa(it) },
            )
        }

        mostra("André Souza", "+55 34 99877-1203")
        naoMostra("Bruno Lima")

        // itensCartao acompanha inclusão e renomeação em AppData sem staleness.
        state = state.copy(clients = listOf(andreRenomeado, bruno))
        settle()
        mostra("André Renomeado", "Bruno Lima")
        naoMostra("André Souza")

        // Abre detalhe -> editar: clienteEmEdicao e remocao devem refletir mudanças vivas em AppData.
        clicar("André Renomeado")
        mostra(ClientesTextos.BOTAO_EDITAR)
        clicar(ClientesTextos.BOTAO_EDITAR)
        mostra(ClientesTextos.EDITAR_TITULO, ClientesTextos.REMOVER_CLIENTE)

        // Muda nome e inclui conversa do cliente em AppData: nomeNoWhatsApp acompanha sem staleness.
        val andreFinal = andre.copy(name = "André Final")
        state = state.copy(
            clients = listOf(andreFinal, bruno),
            messagingBindings = listOf(estranho, conversaAndre.copy(displayLabel = "André Zap")),
        )
        settle()
        mostra(ClientesTextos.noWhatsAppApareceComo("André Zap"))

        // Confirma que clienteEmEdicao dentro da folha de confirmação recebeu o nome novo.
        clicar(ClientesTextos.REMOVER_CLIENTE)
        mostra(ClientesTextos.removerTitulo("André Final"))
        clicar(ClientesTextos.CANCELAR)
        naoMostra(ClientesTextos.removerTitulo("André Final"))

        // Inclui horário para André em AppData: remocao acompanha e troca o link pelo aviso de recusa.
        state = state.copy(
            appointments = listOf(horaDe(andre.id, "10:00", "2026-11-28")),
        )
        settle()
        naoMostra(ClientesTextos.REMOVER_CLIENTE)
        mostra(ClientesTextos.REMOVER_RECUSADO_HISTORICO)
    }

    // ---- 2. CorrigirConversaSheet ----

    @Test(timeout = 30_000)
    fun `corrigirConversaConteudo marca titulo da conversa com heading e EscolherClienteConteudo atualiza confirmarHabilitado`() {
        var candidatos by mutableStateOf(listOf(andre, bruno))
        var escolhido by mutableStateOf<String?>(bruno.id)
        var ocupadoSheet by mutableStateOf(false)
        var etapaCorrigir by mutableStateOf(true)

        mostrar {
            Column {
                if (etapaCorrigir) {
                    CorrigirConversaConteudo(
                        nomeDoCliente = "André Souza",
                        item = BlocoWhatsApp.Item(id = "wa:1", nomeNoWhatsApp = "André Zap", bloqueada = false),
                        duasConversas = false,
                        ocupado = false,
                        erro = null,
                        onVoltar = {},
                        onOutroCliente = {},
                        onSeparar = {},
                    )
                } else {
                    EscolherClienteConteudo(
                        titulo = ClientesTextos.OUTRO_CLIENTE,
                        candidatos = candidatos,
                        escolhido = escolhido,
                        ocupado = ocupadoSheet,
                        erro = null,
                        onEscolher = { escolhido = it },
                        onVoltar = {},
                        onConfirmar = {},
                    )
                }
            }
        }

        val tituloConversa = ClientesTextos.corrigirEstaConversa("André Zap")
        assertTrue(
            "'$tituloConversa' deve expor semantics heading()",
            unmergedExact(tituloConversa).config.contains(SemanticsProperties.Heading),
        )

        etapaCorrigir = false
        settle()
        assertFalse(desligado(ClientesTextos.CONFIRMAR))

        // Remove o cliente selecionado da lista: confirmarHabilitado deve desligar sem staleness.
        candidatos = listOf(andre)
        settle()
        assertTrue(desligado(ClientesTextos.CONFIRMAR))

        // Seleciona o cliente restante: confirmarHabilitado volta a ligar.
        escolhido = andre.id
        settle()
        assertFalse(desligado(ClientesTextos.CONFIRMAR))

        // Marca ocupado = true: confirmarHabilitado desliga.
        ocupadoSheet = true
        settle()
        assertTrue(desligado(ClientesTextos.CONFIRMAR))
    }

    // ---- 3. ContatosListaTela & DicaDaBusca ----

    @Test(timeout = 30_000)
    fun `contatosListaTela atualiza podeMarcarTodos sem staleness e DicaDaBusca reage a mudanca de texto`() {
        val c1 = ContatoCelular(1L, "k-1", "Carlos Silva", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
        val c2 = ContatoCelular(2L, "k-2", "Daniel Costa", listOf(NumeroContato("(34) 99222-2222", null, 2, null)))
        val leitura = LeituraContatos.Lidos(listOf(c1, c2), truncado = false)
        val conv1 = conversa("c1", "Carlos Silva", null)
        val conv2 = conversa("c2", "Daniel Costa", null)
        var clientesLista by mutableStateOf(emptyList<ClientEntity>())
        var dicaTexto by mutableStateOf("Ok")

        mostrar {
            val estado = rememberContatosListaEstado()
            Column {
                Box(Modifier.width(120.dp)) {
                    DicaDaBusca(texto = dicaTexto, curta = "Buscar")
                }
                ContatosListaTela(
                    estado = estado,
                    leitura = leitura,
                    clientes = clientesLista,
                    conversas = listOf(conv1, conv2),
                    onSalvar = {},
                    onFechar = {},
                )
            }
        }

        // DicaDaBusca começa com texto curto ("Ok") e ao trocar para texto longo muda para "Buscar".
        textoSolto("Ok")
        dicaTexto = "Buscar por nome ou telefone"
        settle()
        textoSolto("Buscar")
        assertTrue(
            "DicaDaBusca deve trocar para a versão curta quando o texto fica longo",
            allUnmergedNodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome ou telefone" }
            },
        )

        // Muda para filtro Já conversaram: mostra "Marcar os 2 como cliente".
        clicar("Já conversaram")
        mostra(ContatosTextos.marcarOsN(2))

        // Quando um dos contatos passa a ser cliente em `clientes`, podeMarcarTodos acompanha e remove o cartão.
        clientesLista = listOf(andre.copy(id = "c-carlos", name = "Carlos Silva", phone = "34991111111"))
        settle()
        naoMostra(ContatosTextos.marcarOsN(2))
    }

    // ---- 4. HealthPanel ----

    @Test(timeout = 30_000)
    fun `healthPanel LinearProgressIndicator em carregamento expoe LiveRegionMode Polite e contentDescription`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backingExecutor = Executors.newSingleThreadExecutor().also { extraExecutor = it }
        val pausableExecutor = Executor { command ->
            if (pauseQueries) {
                pendingQueries.add(command)
            } else {
                backingExecutor.execute(command)
            }
        }
        val openedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(pausableExecutor)
            .setTransactionExecutor(pausableExecutor)
            .build()
        extraDb = openedDb
        openedDb.openHelper.writableDatabase
        pauseQueries = true

        mostrar {
            if (panelMounted) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    HealthPanel(db = openedDb)
                }
            }
        }

        val progressNode = allUnmergedNodes().firstOrNull { node ->
            node.config.contains(SemanticsProperties.ProgressBarRangeInfo) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Carregando diagnóstico…")
        }
        assertNotNull(
            "LinearProgressIndicator do HealthPanel deve expor contentDescription = 'Carregando diagnóstico…'",
            progressNode,
        )
        assertEquals(
            LiveRegionMode.Polite,
            progressNode!!.config.getOrNull(SemanticsProperties.LiveRegion),
        )

        pauseQueries = false
        while (true) {
            val task = pendingQueries.poll() ?: break
            backingExecutor.execute(task)
        }
        esperar("HealthPanel deve concluir carregamento após liberar queries") {
            texts().any { it.contains("Banco v") }
        }
    }

    // ---- 5. ExemploConversaDialog (locale turco) ----

    @Test(timeout = 30_000)
    fun `textoParaTalkBackExemploConversa converte QUI sob locale turco sem quebrar`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            assertEquals(
                "quinta-feira, 17 de setembro",
                textoParaTalkBackExemploConversa("QUI. 17/09"),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }
}
