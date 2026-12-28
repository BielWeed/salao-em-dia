package com.barberflow.app.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Regressões de performance (`remember` sem staleness) e acessibilidade (`heading()` e `liveRegion`)
 * do lote `05103-barbearia-equipe-historico-contatos-perf-a11y`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class BarbeariaEquipeContatosPerfA11y05103Test : ClientesTelaHarness() {
    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val bia = ProfessionalEntity("p2", "Bia", active = false)
    private val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val barba = ServiceEntity("s2", "Barba", 20, 2_500L, active = false)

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

    @OptIn(InternalComposeUiApi::class)
    private fun findRootForTest(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootForTest(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedNodesInTopDialog(): List<SemanticsNode> {
        val decor = ShadowDialog.getShownDialogs()
            .lastOrNull { it.isShowing }
            ?.window
            ?.decorView
            ?.takeIf { it.isAttachedToWindow }
            ?: error("nenhum diálogo aberto; textos=${texts()}")
        val root = findRootForTest(decor)?.semanticsOwner?.unmergedRootSemanticsNode
            ?: error("diálogo sem SemanticsOwner")
        return root.walk().toList()
    }

    private fun unmergedExact(texto: String, nodes: List<SemanticsNode> = allUnmergedNodes()): SemanticsNode =
        nodes.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto
        } ?: error("nenhum nó de texto '$texto'; textos=${texts()}")

    private fun clickableRowWithText(label: String): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhuma linha clicável com '$label'; textos=${texts()}")

    private fun SemanticsNode.hasDescendantText(expected: String): Boolean =
        walk().any { child ->
            child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expected }
        }

    private fun escreverBusca(texto: String) {
        val campo = allNodes().first {
            it.config.contains(SemanticsActions.SetText) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(ContatosTextos.BUSCA_CONTATOS)
        }
        check(campo.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(texto))) {
            "o campo de busca recusou o texto"
        }
        settle()
    }

    // ---- 1. BarbeariaScreen ----

    @Test(timeout = 30_000)
    fun `barbearia sheets mark section titles and suggestions title as headings`() {
        mostrar {
            BarbeariaScreen(
                db = db,
                data = appDataVazio().copy(
                    services = emptyList(),
                    professionals = listOf(ana),
                    servicesLoaded = true,
                    professionalsLoaded = true,
                    professionalServicesLoaded = true,
                    workingHoursLoaded = true,
                ),
                host = hostTela(),
            )
        }

        tocar(nodeWithDescription("Adicionar serviço"), "Adicionar serviço")
        mostra("Novo serviço", "SUGESTÕES PARA SALÃO", "Quem faz este serviço")
        val sheetServiceNodes = unmergedNodesInTopDialog()
        assertTrue(
            "'SUGESTÕES PARA SALÃO' deve ter heading()",
            unmergedExact("SUGESTÕES PARA SALÃO", sheetServiceNodes).config.contains(SemanticsProperties.Heading),
        )
        assertTrue(
            "'Quem faz este serviço' deve ter heading()",
            unmergedExact("Quem faz este serviço", sheetServiceNodes).config.contains(SemanticsProperties.Heading),
        )

        clicar("Cancelar")
        naoMostra("Novo serviço")

        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Serviços que faz")
        val sheetProNodes = unmergedNodesInTopDialog()
        assertTrue(
            "'Serviços que faz' na folha de novo profissional deve ter heading()",
            unmergedExact("Serviços que faz", sheetProNodes).config.contains(SemanticsProperties.Heading),
        )
    }

    @Test(timeout = 30_000)
    fun `barbearia sheets and detail mark empty link warnings with polite liveRegion keeping list rows untouched`() {
        mostrar {
            BarbeariaScreen(
                db = db,
                data = appDataVazio().copy(
                    services = listOf(corte),
                    professionals = listOf(ana),
                    professionalServices = emptyList(),
                    servicesLoaded = true,
                    professionalsLoaded = true,
                    professionalServicesLoaded = true,
                    workingHoursLoaded = true,
                ),
                host = hostTela(),
            )
        }

        // Homônimos dentro de ServiceRow e ProfessionalRow clicáveis não podem ter liveRegion.
        val avisoServicoTexto = "Ninguém faz este serviço — o robô não oferece"
        val avisoProTexto = "Não faz nenhum serviço ainda"
        assertNull(
            "ServiceRow clicável não deve ter liveRegion",
            unmergedExact(avisoServicoTexto).config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertNull(
            "ProfessionalRow clicável não deve ter liveRegion",
            unmergedExact(avisoProTexto).config.getOrNull(SemanticsProperties.LiveRegion),
        )

        // 1) Folha de editar serviço: aviso vermelho com LiveRegionMode.Polite; linha da lista segue null.
        clicar("Corte")
        mostra("Editar serviço", "Quem faz este serviço")
        val serviceWarningInSheet = unmergedExact(avisoServicoTexto, unmergedNodesInTopDialog())
        assertEquals(
            LiveRegionMode.Polite,
            serviceWarningInSheet.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        val allServiceWarnings = allUnmergedNodes().filter {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == avisoServicoTexto
        }
        assertEquals(2, allServiceWarnings.size)
        assertEquals(
            1,
            allServiceWarnings.count { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite },
        )
        assertEquals(
            1,
            allServiceWarnings.count { it.config.getOrNull(SemanticsProperties.LiveRegion) == null },
        )
        clicar("Cancelar")
        naoMostra("Editar serviço")

        // 2) Folha de novo profissional: desmarca Corte e valida LiveRegionMode.Polite no aviso; ProfessionalRow segue null.
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Serviços que faz")
        clicar("Corte")
        val newProWarningInSheet = unmergedExact(avisoProTexto, unmergedNodesInTopDialog())
        assertEquals(
            LiveRegionMode.Polite,
            newProWarningInSheet.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        val allProWarnings = allUnmergedNodes().filter {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == avisoProTexto
        }
        assertEquals(2, allProWarnings.size)
        assertEquals(
            1,
            allProWarnings.count { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite },
        )
        assertEquals(
            1,
            allProWarnings.count { it.config.getOrNull(SemanticsProperties.LiveRegion) == null },
        )
        clicar("Cancelar")
        if (nodeWithTextOrNull("Sair sem salvar?") != null) {
            clicar("Sair sem salvar")
        }
        naoMostra("Novo profissional")

        // 3) Detalhe do profissional: aviso vermelho em Serviços que faz tem LiveRegionMode.Polite.
        clicar("Ana")
        mostra("Serviços que faz", avisoProTexto)
        val detailWarning = unmergedExact(avisoProTexto)
        assertEquals(
            LiveRegionMode.Polite,
            detailWarning.config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test(timeout = 30_000)
    fun `barbearia loading states expose polite liveRegion and empty section cards keep null liveRegion`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                servicesLoaded = false,
                professionalsLoaded = false,
                professionalServicesLoaded = true,
                workingHoursLoaded = true,
            ),
        )
        mostrar {
            BarbeariaScreen(db = db, data = state, host = hostTela())
        }

        // Lista principal: os 2 "Carregando…" devem ter LiveRegionMode.Polite.
        val loadingMainNodes = allUnmergedNodes().filter {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "Carregando…"
        }
        assertEquals(2, loadingMainNodes.size)
        assertTrue(
            "os 2 EmptySectionCard de Carregando… devem ter LiveRegionMode.Polite",
            loadingMainNodes.all { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite },
        )

        // Quando termina de carregar vazio, os EmptySectionCard de vazio ficam com liveRegion = null.
        state = state.copy(servicesLoaded = true, professionalsLoaded = true)
        settle()
        val emptyServiceMsg = "Nenhum serviço ainda. Toque em + Adicionar e escolha um dos mais comuns."
        val emptyProMsg = "Nenhum profissional cadastrado ainda. Toque em + Adicionar para começar."
        assertNull(unmergedExact(emptyServiceMsg).config.getOrNull(SemanticsProperties.LiveRegion))
        assertNull(unmergedExact(emptyProMsg).config.getOrNull(SemanticsProperties.LiveRegion))

        // Folha novo serviço com professionalsLoaded = false.
        state = state.copy(servicesLoaded = true, professionalsLoaded = false)
        settle()
        tocar(nodeWithDescription("Adicionar serviço"), "Adicionar serviço")
        mostra("Novo serviço", "Quem faz este serviço")
        assertEquals(
            LiveRegionMode.Polite,
            unmergedExact("Carregando…", unmergedNodesInTopDialog()).config.getOrNull(SemanticsProperties.LiveRegion),
        )
        clicar("Cancelar")
        naoMostra("Novo serviço")

        // Folha novo profissional com servicesLoaded = false.
        state = state.copy(servicesLoaded = false, professionalsLoaded = true)
        settle()
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Serviços que faz")
        assertEquals(
            LiveRegionMode.Polite,
            unmergedExact("Carregando…", unmergedNodesInTopDialog()).config.getOrNull(SemanticsProperties.LiveRegion),
        )
        clicar("Cancelar")
        naoMostra("Novo profissional")

        // Detalhe do profissional com servicesLoaded = false.
        state = state.copy(
            professionals = listOf(ana),
            professionalsLoaded = true,
            servicesLoaded = false,
        )
        settle()
        clicar("Ana")
        mostra("Serviços que faz", "Horários de atendimento")
        val servicosTop = nodeWithText("Serviços que faz").boundsInRoot.top
        val horariosTop = nodeWithText("Horários de atendimento").boundsInRoot.top
        val loadingInDetail = allUnmergedNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "Carregando…" &&
                node.boundsInRoot.top > servicosTop &&
                node.boundsInRoot.top < horariosTop
        }
        assertNotNull("esperava Carregando… na seção Serviços que faz do detalhe", loadingInDetail)
        assertEquals(
            LiveRegionMode.Polite,
            loadingInDetail!!.config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test(timeout = 30_000)
    fun `barbearia updates servicesWithoutActivePro and professionalsWithoutActiveService parity when links or active flags change`() {
        val avisoServico = "Ninguém faz este serviço — o robô não oferece"
        val avisoPro = "Não faz nenhum serviço ainda"
        var state by mutableStateOf(
            appDataVazio().copy(
                services = listOf(corte, barba),
                professionals = listOf(ana, bia),
                professionalServices = emptyList(),
                servicesLoaded = true,
                professionalsLoaded = true,
                professionalServicesLoaded = true,
                workingHoursLoaded = true,
            ),
        )
        mostrar {
            BarbeariaScreen(db = db, data = state, host = hostTela())
        }

        // Inicial: Corte (ativo) sem pro ativo; Barba (inativo) sem aviso; Ana e Bia sem serviço ativo.
        assertTrue(clickableRowWithText("Corte").hasDescendantText(avisoServico))
        assertFalse(clickableRowWithText("Barba").hasDescendantText(avisoServico))
        assertTrue(clickableRowWithText("Ana").hasDescendantText(avisoPro))
        assertTrue(clickableRowWithText("Bia").hasDescendantText(avisoPro))

        // Vincula Bia (pausada) ao Corte (ativo): Bia deixa de ter "Não faz nenhum serviço ainda",
        // mas Corte continua sem profissional ATIVO.
        state = state.copy(professionalServices = listOf(ProfessionalServiceEntity("p2", "s1")))
        settle()
        assertTrue(clickableRowWithText("Corte").hasDescendantText(avisoServico))
        assertTrue(clickableRowWithText("Ana").hasDescendantText(avisoPro))
        assertFalse(clickableRowWithText("Bia").hasDescendantText(avisoPro))

        // Ativa Bia: agora Corte tem profissional ativo.
        state = state.copy(professionals = listOf(ana, bia.copy(active = true)))
        settle()
        assertFalse(clickableRowWithText("Corte").hasDescendantText(avisoServico))
        assertTrue(clickableRowWithText("Ana").hasDescendantText(avisoPro))

        // Vincula Ana à Barba (inativa): Ana continua sem serviço ATIVO.
        state = state.copy(
            professionalServices = listOf(
                ProfessionalServiceEntity("p2", "s1"),
                ProfessionalServiceEntity("p1", "s2"),
            ),
        )
        settle()
        assertTrue(clickableRowWithText("Ana").hasDescendantText(avisoPro))
        assertFalse(clickableRowWithText("Barba").hasDescendantText(avisoServico))

        // Ativa Barba: Ana passa a ter serviço ativo e Barba tem Ana ativa.
        state = state.copy(services = listOf(corte, barba.copy(active = true)))
        settle()
        assertFalse(clickableRowWithText("Ana").hasDescendantText(avisoPro))
        assertFalse(clickableRowWithText("Barba").hasDescendantText(avisoServico))

        // Remove vínculo (Bia, Corte): Corte volta a ficar sem pro ativo e Bia volta a ficar sem serviço ativo.
        state = state.copy(professionalServices = listOf(ProfessionalServiceEntity("p1", "s2")))
        settle()
        assertTrue(clickableRowWithText("Corte").hasDescendantText(avisoServico))
        assertTrue(clickableRowWithText("Bia").hasDescendantText(avisoPro))
    }

    // ---- 2. TeamSchedulePanel ----

    @Test(timeout = 30_000)
    fun `team schedule panel loading states expose polite liveRegion`() {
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
            .build()
        extraDb = openedDb
        openedDb.openHelper.writableDatabase
        runBlocking {
            openedDb.dao().saveProfessional(ana)
        }
        pauseQueries = true
        mostrar {
            if (panelMounted) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TeamSchedulePanel(
                        db = openedDb,
                        professionals = listOf(ana),
                        zone = zone,
                        busy = false,
                        execute = {},
                    )
                }
            }
        }

        // Jornada semanal já abre expandida; Folgas e bloqueios expande ao tocar.
        clicar("Folgas e bloqueios")
        val loadingNodes = allUnmergedNodes().filter {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "Carregando…"
        }
        assertEquals(2, loadingNodes.size)
        assertTrue(
            "os 2 Carregando… do TeamSchedulePanel devem ter LiveRegionMode.Polite",
            loadingNodes.all { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite },
        )

        pauseQueries = false
        while (true) {
            val task = pendingQueries.poll() ?: break
            backingExecutor.execute(task)
        }
        esperar("TeamSchedulePanel deve sair do estado Carregando… após liberar queries") {
            texts().none { it == "Carregando…" } &&
                texts().contains("Nenhum expediente cadastrado para este profissional.") &&
                texts().contains("Nenhuma folga ou bloqueio cadastrado.")
        }
    }

    @Test(timeout = 30_000)
    fun `team schedule panel formattedOwnBlocks updates on blocks and zone changes including DST all-day`() {
        val havana = ZoneId.of("America/Havana")
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val havanaDay = LocalDate.of(2026, 3, 8)
        val havanaStart = havanaDay.atStartOfDay(havana).toInstant().toEpochMilli()
        val havanaEnd = havanaDay.plusDays(1).atStartOfDay(havana).toInstant().toEpochMilli()
        val partialStart = LocalDateTime.of(havanaDay, LocalTime.of(14, 0)).atZone(havana).toInstant().toEpochMilli()
        val partialEnd = LocalDateTime.of(havanaDay, LocalTime.of(16, 0)).atZone(havana).toInstant().toEpochMilli()
        val brazilTime = DateTimeFormatter.ofPattern("HH:mm", Locale.forLanguageTag("pt-BR"))
        val brazilDateTime = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale.forLanguageTag("pt-BR"))
        val spFrom = Instant.ofEpochMilli(havanaStart).atZone(saoPaulo)
        val spTo = Instant.ofEpochMilli(havanaEnd).atZone(saoPaulo)
        val expectedSpRange = "${spFrom.format(brazilTime)} até ${spTo.format(brazilDateTime)}"

        agendaNowEpochMs = {
            LocalDateTime.of(havanaDay, LocalTime.of(10, 0)).atZone(havana).toInstant().toEpochMilli()
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ana)
                db.dao().saveTimeBlock(
                    TimeBlockEntity("b-dst", "p1", havanaStart, havanaEnd, "Folga — dia inteiro"),
                )
            }
            var panelZone by mutableStateOf(havana)
            mostrar {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TeamSchedulePanel(
                        db = db,
                        professionals = listOf(ana),
                        zone = panelZone,
                        busy = false,
                        execute = {},
                    )
                }
            }

            clicar("Folgas e bloqueios")
            esperar("bloqueio DST de 08/03/2026 deve aparecer como Dia inteiro em Havana") {
                texts().contains("08/03/2026") &&
                    texts().count { it == "Dia inteiro" } == 2 &&
                    nodeWithDescriptionOrNull("Remover bloqueio de 08/03/2026, Dia inteiro") != null
            }

            // Troca de fuso: não pode manter "Dia inteiro" nem descrição antiga em cache (anti-staleness por zone).
            panelZone = saoPaulo
            settle()
            assertEquals(
                "em São Paulo apenas o checkbox deve exibir 'Dia inteiro'",
                1,
                texts().count { it == "Dia inteiro" },
            )
            mostra(expectedSpRange)
            assertNull(nodeWithDescriptionOrNull("Remover bloqueio de 08/03/2026, Dia inteiro"))
            assertNotNull(nodeWithDescriptionOrNull("Remover bloqueio de 08/03/2026, $expectedSpRange"))

            // Volta para Havana e altera lista de blocos (adiciona e remove): deve atualizar formattedOwnBlocks.
            panelZone = havana
            settle()
            assertEquals(2, texts().count { it == "Dia inteiro" })

            runBlocking {
                db.dao().saveTimeBlock(
                    TimeBlockEntity("b-part", "p1", partialStart, partialEnd, "Bloqueio manual"),
                )
            }
            esperar("novo bloqueio parcial deve aparecer ao mudar blocks") {
                texts().contains("14:00 até 08/03/2026 16:00")
            }

            runBlocking {
                db.dao().deleteTimeBlock("b-dst")
            }
            esperar("remoção do bloqueio DST deve atualizar formattedOwnBlocks") {
                texts().count { it == "Dia inteiro" } == 1 &&
                    texts().contains("14:00 até 08/03/2026 16:00")
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    // ---- 3. ContatosListaTela ----

    @Test(timeout = 30_000)
    fun `contatos lista tela EstadoVazio exposes heading and appropriate liveRegion for Falhou SemPermissao and empty states`() {
        var leituraState by mutableStateOf<LeituraContatos>(LeituraContatos.Falhou)
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = leituraState,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                onTentarDeNovo = {},
            )
        }

        // Falhou -> Heading + Assertive
        val falhouNode = unmergedExact(ContatosTextos.ERRO_LEITURA_TITULO)
        assertTrue(falhouNode.config.contains(SemanticsProperties.Heading))
        assertEquals(LiveRegionMode.Assertive, falhouNode.config.getOrNull(SemanticsProperties.LiveRegion))

        // SemPermissao -> Heading + Polite
        leituraState = LeituraContatos.SemPermissao
        settle()
        val semPermissaoNode = unmergedExact(ContatosTextos.SEM_ACESSO_TITULO)
        assertTrue(semPermissaoNode.config.contains(SemanticsProperties.Heading))
        assertEquals(LiveRegionMode.Polite, semPermissaoNode.config.getOrNull(SemanticsProperties.LiveRegion))

        // Vazio normal (lista sem contatos) -> Heading + liveRegion = null
        leituraState = LeituraContatos.Lidos(emptyList(), truncado = false)
        settle()
        val vazioNode = unmergedExact(ContatosTextos.VAZIO_TODOS_TITULO)
        assertTrue(vazioNode.config.contains(SemanticsProperties.Heading))
        assertNull(vazioNode.config.getOrNull(SemanticsProperties.LiveRegion))

        // Vazio de busca -> Heading + liveRegion = null
        val contato = ContatoCelular(1L, "k-1", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null)))
        leituraState = LeituraContatos.Lidos(listOf(contato), truncado = false)
        settle()
        escreverBusca("zzz")
        val buscaVaziaNode = unmergedExact(ContatosTextos.nenhumContatoCom("zzz"))
        assertTrue(buscaVaziaNode.config.contains(SemanticsProperties.Heading))
        assertNull(buscaVaziaNode.config.getOrNull(SemanticsProperties.LiveRegion))
    }
}
