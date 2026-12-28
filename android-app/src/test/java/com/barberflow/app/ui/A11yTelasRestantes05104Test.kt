package com.barberflow.app.ui

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.DadosDanificadosTela
import com.barberflow.app.OnboardingPanel
import com.barberflow.app.OperationsHistoryPanel
import com.barberflow.app.SettingsPanel
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationPanel
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.RoboAgora
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.clientesconversas.montarDetalhe
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.LocalConversationSettings
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.instalacao.EstadoPasso
import com.barberflow.app.instalacao.FuncionamentoPanel
import com.barberflow.app.instalacao.GuiaProgressHeader
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Cobertura de acessibilidade do lote 05104-a11y-telas-restantes:
 * - heading() nos titulos de dialogo e secao (CopiaScreen, DadosDanificadosTela, SettingsPanel,
 *   FuncionamentoScreen, OperationsHistoryPanel).
 * - LiveRegionMode.Polite nos estados de carregamento/progresso e ausencia quando carregado/ativo
 *   (SettingsPanel, OperationsHistoryPanel, HojeScreen, RoboGeralCard, ClienteDetalheSheet,
 *   ActivationPanel, RoboGuiaScreen, GuiaProgressHeader, OnboardingPanel).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class A11yTelasRestantes05104Test : ClientesTelaHarness() {
    @Volatile
    private var pauseQueries = false
    private val pendingQueries = ConcurrentLinkedQueue<Runnable>()
    private var extraExecutor: ExecutorService? = null
    private var extraDb: AppDatabase? = null
    private var panelMounted by mutableStateOf(true)
    private val keysDirs = mutableListOf<File>()

    @Before
    fun preparaEstado05104() {
        pauseQueries = false
        pendingQueries.clear()
        panelMounted = true
        ActivationRuntime.resetForTest()
    }

    @After
    fun limpaEstado05104() {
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
        ActivationRuntime.resetForTest()
        val context = ApplicationProvider.getApplicationContext<Context>()
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        keysDirs.forEach { it.deleteRecursively() }
        keysDirs.clear()
    }

    private fun openPausableDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backingExecutor = Executors.newSingleThreadExecutor().also { extraExecutor = it }
        val pausableExecutor = Executor { command ->
            if (pauseQueries) {
                pendingQueries.add(command)
            } else {
                backingExecutor.execute(command)
            }
        }
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(pausableExecutor)
            .build()
            .also {
                it.openHelper.writableDatabase
                extraDb = it
            }
    }

    private fun drainPendingQueries() {
        val executor = requireNotNull(extraExecutor)
        pauseQueries = false
        while (true) {
            val task = pendingQueries.poll() ?: break
            executor.execute(task)
        }
    }

    private fun unmergedExact(text: String, nodes: List<SemanticsNode> = allUnmergedNodes()): SemanticsNode =
        nodes.firstOrNull {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == text
        } ?: error("esperava texto exato '$text'; textos=${nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }}")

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
            ?: error("nenhum dialogo aberto; textos=${texts()}")
        val root = findRootForTest(decor)?.semanticsOwner?.unmergedRootSemanticsNode
            ?: error("dialogo sem SemanticsOwner")
        return root.walk().toList()
    }

    private fun findProgressLiveNode(): SemanticsNode? =
        allNodes().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Em andamento…")
        }

    private fun appDataVazio(appointmentsLoaded: Boolean = true) = AppData(
        services = emptyList(),
        professionals = emptyList(),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        appointmentsLoaded = appointmentsLoaded,
        servicesLoaded = true,
    )

    // ---- 1. Headings em dialogos e secoes ----

    @Test(timeout = 30_000)
    fun `copia dados danificados settings funcionamento e historico expoem heading nos titulos`() {
        // 1a) CopiaDialogTitle ("Apagar todos os dados?")
        mostrar {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                CopiaPanel(
                    busy = false,
                    actions = CopiaActions(
                        restoreUri = null,
                        onExport = {},
                        onPickBackup = {},
                        onRestoreDismiss = {},
                        onRestoreConfirm = {},
                        onEraseConfirmed = {},
                    ),
                )
            }
        }
        clicar("Apagar todos os dados")
        val copiaDialogTitle = unmergedExact("Apagar todos os dados?")
        assertTrue(
            "CopiaDialogTitle deve ter heading()",
            copiaDialogTitle.config.contains(SemanticsProperties.Heading),
        )
        clicar("Cancelar")
        naoMostra("Apagar todos os dados?")
    }

    @Test(timeout = 30_000)
    fun `dados danificados dialog title expoe heading`() {
        mostrar {
            DadosDanificadosTela(
                db = db,
                dano = DanoNoBanco(hora = 1234L, arquivo = "barber-flow.db.danificado-1234"),
            )
        }
        clicar("Começar do zero")
        val titleNode = unmergedExact("Começar do zero?")
        assertTrue(
            "DadosDanificadosDialogTitle deve ter heading()",
            titleNode.config.contains(SemanticsProperties.Heading),
        )
    }

    @Test(timeout = 30_000)
    fun `settings panel expoe heading em Tom das respostas e SettingsDialogTitle e liveRegion em loading e busy`() {
        val openedDb = openPausableDb()
        runBlocking {
            LocalConversationSettings(openedDb).setMetricsConsent(true)
        }
        pauseQueries = true
        var hostBusy by mutableStateOf(false)

        mostrar {
            if (panelMounted) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SettingsPanel(
                        db = openedDb,
                        hostBusy = hostBusy,
                    )
                }
            }
        }

        val loadingNode = unmergedExact("Carregando mensagens…")
        assertEquals(
            LiveRegionMode.Polite,
            loadingNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertNull("nao deve anunciar Em andamento enquanto loading && !alreadyLoaded", findProgressLiveNode())

        drainPendingQueries()
        esperar("SettingsPanel deve carregar secoes") {
            texts().contains("Tom das respostas") && texts().contains("Autorizo guardar estas contagens neste aparelho.")
        }

        val tomNode = unmergedExact("Tom das respostas")
        assertTrue("Tom das respostas deve ter heading()", tomNode.config.contains(SemanticsProperties.Heading))

        hostBusy = true
        Snapshot.sendApplyNotifications()
        settle()
        assertNotNull(
            "LinearProgressIndicator do ramo else if (busy) deve anunciar LiveRegionMode.Polite + Em andamento…",
            findProgressLiveNode(),
        )

        hostBusy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertNull("progresso deve sumir quando busy volta para false", findProgressLiveNode())

        clicar("Autorizo guardar estas contagens neste aparelho.")
        val dialogTitle = unmergedExact("Desativar e apagar contagens?")
        assertTrue(
            "SettingsDialogTitle deve ter heading()",
            dialogTitle.config.contains(SemanticsProperties.Heading),
        )
    }

    @Test(timeout = 30_000)
    fun `funcionamento dialog Trocar o fuso expoe heading`() {
        val futureStart = System.currentTimeMillis() + 86_400_000L
        runBlocking {
            db.dao().insertAppointment(
                AppointmentEntity(
                    id = "a-tz-1",
                    clientId = "c-1",
                    professionalId = "p-1",
                    serviceId = "s-1",
                    startsAtEpochMs = futureStart,
                    endsAtEpochMs = futureStart + 1_800_000L,
                    status = "CONFIRMED",
                ),
            )
        }

        mostrar {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FuncionamentoPanel(
                    db = db,
                    zone = zone,
                    busy = false,
                    execute = { block -> escopoTela.launch { block() } },
                )
            }
        }

        clicar("Amazonas, Rondônia e Roraima")
        clicar("Salvar horário")
        esperar("esperava dialogo Trocar o fuso?") {
            nodeWithTextOrNull("Trocar o fuso?") != null
        }

        val titleNode = unmergedExact("Trocar o fuso?")
        assertTrue(
            "Trocar o fuso? deve ter heading()",
            titleNode.config.contains(SemanticsProperties.Heading),
        )
    }

    @Test(timeout = 30_000)
    fun `operations history expoe liveRegion sem anuncio duplo e heading no DialogTitleSemPartirPalavra`() {
        val openedDb = openPausableDb()
        val futureStart = System.currentTimeMillis() + 86_400_000L
        runBlocking {
            openedDb.dao().insertAppointment(
                AppointmentEntity(
                    id = "a-hist-1",
                    clientId = "c-1",
                    professionalId = "p-1",
                    serviceId = "s-1",
                    startsAtEpochMs = futureStart,
                    endsAtEpochMs = futureStart + 1_800_000L,
                    status = "CONFIRMED",
                ),
            )
        }
        pauseQueries = true
        var hostBusy by mutableStateOf(true)

        mostrar {
            if (panelMounted) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OperationsHistoryPanel(
                        db = openedDb,
                        hostBusy = hostBusy,
                    )
                }
            }
        }

        val loadingNode = unmergedExact("Carregando…")
        assertEquals(
            LiveRegionMode.Polite,
            loadingNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertNull(
            "LinearProgressIndicator nao deve anunciar Em andamento enquanto loading == true",
            findProgressLiveNode(),
        )

        drainPendingQueries()
        esperar("OperationsHistoryPanel deve sair de loading") {
            texts().contains("Lembretes de hoje e próximos") && texts().contains("Escolher horário")
        }

        assertNotNull(
            "LinearProgressIndicator deve anunciar LiveRegionMode.Polite + Em andamento… quando busy && !loading",
            findProgressLiveNode(),
        )

        hostBusy = false
        Snapshot.sendApplyNotifications()
        settle()
        assertNull("progresso deve sumir quando busy = false", findProgressLiveNode())

        clicar("Escolher horário")
        esperar("esperava dialogo Escolher horário") {
            roots().size > 1
        }
        val dialogTitle = unmergedExact("Escolher horário", unmergedNodesInTopDialog())
        assertTrue(
            "DialogTitleSemPartirPalavra deve ter heading()",
            dialogTitle.config.contains(SemanticsProperties.Heading),
        )
    }

    // ---- 2. LiveRegionMode.Polite em HojeScreen, RoboGeralCard e ClienteDetalheSheet ----

    @Test(timeout = 30_000)
    fun `hoje screen expoe polite liveRegion em CHECKING e progressLabel carregando e remove quando carregado`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "hoje-a11y-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
        val clockGate = CountDownLatch(1)
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { DeviceCode.deviceIdFor("0123456789abcdef", context.packageName) },
            clockStore = MemoryClockStore(),
            clock = {
                clockGate.await(5, TimeUnit.SECONDS)
                Instant.parse("2026-12-20T12:00:00Z")
            },
        )
        ActivationRuntime.setForTest(controller)
        var dataState by mutableStateOf(appDataVazio(appointmentsLoaded = false))

        try {
            mostrar {
                HojeScreen(
                    db = db,
                    data = dataState,
                    host = ScreenHost(busy = false, execute = {}, navigate = {}, onOpenAppointment = {}),
                )
            }

            val bannerNode = unmergedExact("Verificando o robô no WhatsApp…")
            assertEquals(
                LiveRegionMode.Polite,
                bannerNode.config.getOrNull(SemanticsProperties.LiveRegion),
            )

            val progressLoadingNode = unmergedExact("Carregando…")
            assertEquals(
                LiveRegionMode.Polite,
                progressLoadingNode.config.getOrNull(SemanticsProperties.LiveRegion),
            )

            dataState = dataState.copy(appointmentsLoaded = true)
            Snapshot.sendApplyNotifications()
            settle()

            val progressLoadedNode = unmergedExact("Nenhum atendimento hoje")
            assertNull(
                "progressLabel carregado nao deve manter liveRegion",
                progressLoadedNode.config.getOrNull(SemanticsProperties.LiveRegion),
            )
        } finally {
            clockGate.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `robo geral card expoe polite liveRegion apenas em Conferindo e remove em Ligado`() {
        var estado by mutableStateOf<RoboGeralEstado>(RoboGeralEstado.Conferindo)
        mostrar {
            RoboGeralCard(
                estado = estado,
                onLigar = {},
                onDesligar = {},
                onResolver = {},
            )
        }

        val conferindoNode = unmergedExact(ClientesTextos.ROBO_CONFERINDO)
        assertEquals(
            LiveRegionMode.Polite,
            conferindoNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )

        estado = RoboGeralEstado.Ligado(atendendoAgora = 2)
        Snapshot.sendApplyNotifications()
        settle()

        val ligadoNode = unmergedExact(ClientesTextos.roboLigadoAtendendo(2))
        assertNull(
            "RoboGeralEstado.Ligado nao deve ter liveRegion",
            ligadoNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test(timeout = 30_000)
    fun `cliente detalhe sheet expoe polite liveRegion em Carregando e remove em ComRobo`() {
        semear(
            clientes = listOf(bruno),
            conversas = listOf(conversa("b-det", "Bruno Lima", bruno, paused = false)),
        )
        val detalheCarregando = montarDetalhe(
            linhaDe("Bruno Lima"),
            clientesNoBanco,
            conversasNoBanco,
            sessoesNoBanco,
            horariosNoBanco,
            agora,
            zone,
            RoboAgora.RESPONDE,
            conversasCarregando = true,
        )
        val detalheComRobo = montarDetalhe(
            linhaDe("Bruno Lima"),
            clientesNoBanco,
            conversasNoBanco,
            sessoesNoBanco,
            horariosNoBanco,
            agora,
            zone,
            RoboAgora.RESPONDE,
            conversasCarregando = false,
        )
        var detalheAtual by mutableStateOf(detalheCarregando)

        mostrar {
            ClienteDetalheSheet(
                detalhe = detalheAtual,
                candidatos = emptyList(),
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        val carregandoNode = unmergedExact("Carregando…")
        assertEquals(
            LiveRegionMode.Polite,
            carregandoNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )

        detalheAtual = detalheComRobo
        Snapshot.sendApplyNotifications()
        settle()

        val respondendoNode = unmergedExact(ClientesTextos.STATUS_RESPONDE_TITULO)
        assertNull(
            "StatusDetalhe normal (ComRobo) nao deve ter liveRegion",
            respondendoNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    // ---- 3. ActivationPanel, RoboGuiaScreen, GuiaProgressHeader e OnboardingPanel ----

    @Test(timeout = 30_000)
    fun `activation panel expoe polite liveRegion enquanto le ativacao`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "act-a11y-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
        val clockGate = CountDownLatch(1)
        val controller = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { DeviceCode.deviceIdFor("0123456789abcdef", context.packageName) },
            clockStore = MemoryClockStore(),
            clock = {
                clockGate.await(5, TimeUnit.SECONDS)
                Instant.parse("2026-12-20T12:00:00Z")
            },
        )
        ActivationRuntime.setForTest(controller)

        try {
            mostrar {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ActivationPanel()
                }
            }

            val loadingNode = unmergedExact("Lendo a ativação deste aparelho…")
            assertEquals(
                LiveRegionMode.Polite,
                loadingNode.config.getOrNull(SemanticsProperties.LiveRegion),
            )
        } finally {
            clockGate.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `robo guia screen expoe polite liveRegion em Conferindo a conexao e Conferindo a ativacao`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "roboguia-a11y-keys-${System.nanoTime()}").apply { mkdirs() }
        keysDirs += keysDir
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)

        val clockGate1 = CountDownLatch(1)
        val clockGate2 = CountDownLatch(1)
        val controller1 = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = {
                clockGate1.await(5, TimeUnit.SECONDS)
                Instant.now()
            },
        )
        val controller2 = ActivationController(
            store = MemoryActivationStore(),
            verifier = keys.verifier,
            deviceId = { deviceId },
            clockStore = MemoryClockStore(),
            clock = {
                clockGate2.await(5, TimeUnit.SECONDS)
                Instant.now()
            },
        )

        val waInfo = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                enabled = true
            }
        }
        shadowOf(context.packageManager).installPackage(waInfo)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        settings.operationalEnabled = true
        settings.paused = true
        settings.setListenerConnected(false)

        try {
            ActivationRuntime.setForTest(controller1)
            mostrar { RoboGuiaScreen(onBack = {}) }

            val conexaoNode = unmergedExact("Conferindo a conexão…")
            assertEquals(
                LiveRegionMode.Polite,
                conexaoNode.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            clockGate1.countDown()

            fechaHarness()
            abreHarness()
            settings.setListenerConnected(true)
            ActivationRuntime.setForTest(controller2)
            mostrar { RoboGuiaScreen(onBack = {}) }

            val ativacaoNode = unmergedExact("Conferindo a ativação do aparelho…")
            assertEquals(
                LiveRegionMode.Polite,
                ativacaoNode.config.getOrNull(SemanticsProperties.LiveRegion),
            )
        } finally {
            clockGate1.countDown()
            clockGate2.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `guia progress header e onboarding panel expoem polite liveRegion durante carregamento e removem ao concluir`() {
        var headerLive by mutableStateOf<LiveRegionMode?>(LiveRegionMode.Polite)
        var headerLabel by mutableStateOf("Carregando…")
        mostrar {
            GuiaProgressHeader(
                states = List(5) { EstadoPasso.FUTURO },
                currentStep = null,
                label = headerLabel,
                liveRegion = headerLive,
            )
        }

        assertEquals(
            LiveRegionMode.Polite,
            unmergedExact("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        headerLive = null
        headerLabel = "0 de 5 prontos"
        Snapshot.sendApplyNotifications()
        settle()
        assertNull(
            "GuiaProgressHeader com liveRegion = null nao deve anunciar liveRegion",
            unmergedExact("0 de 5 prontos").config.getOrNull(SemanticsProperties.LiveRegion),
        )

        fechaHarness()
        abreHarness()

        val context = ApplicationProvider.getApplicationContext<Context>()
        val release = CountDownLatch(1)
        val blockingContext = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver {
                release.await(5, TimeUnit.SECONDS)
                return super.getContentResolver()
            }
        }
        try {
            mostrar {
                CompositionLocalProvider(LocalContext provides blockingContext) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        OnboardingPanel(
                            db = db,
                            onNavigate = {},
                            onOpenBarbearia = {},
                            onFinish = {},
                        )
                    }
                }
            }

            assertEquals(
                LiveRegionMode.Polite,
                unmergedExact("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
            )

            release.countDown()
            esperar("OnboardingPanel deve sair de Carregando…") {
                nodeWithTextOrNull("0 de 5 prontos") != null
            }
            assertNull(
                "OnboardingPanel carregado nao deve manter liveRegion no GuiaProgressHeader",
                unmergedExact("0 de 5 prontos").config.getOrNull(SemanticsProperties.LiveRegion),
            )
        } finally {
            release.countDown()
        }
    }
}
