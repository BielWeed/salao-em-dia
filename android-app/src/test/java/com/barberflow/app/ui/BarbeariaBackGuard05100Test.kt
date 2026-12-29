package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.ScheduleConflictKind
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.barbearia.hasDuplicateServiceName
import com.barberflow.app.barbearia.salonServiceSuggestions
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.isBackBlocked
import com.barberflow.app.scheduleConflictMessage
import com.barberflow.app.scheduleConflictTitle
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

class BarbeariaBackGuard05100Activity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/**
 * Regressões do lote 0.5.100 (Barbearia back-guard e sugestões com marcas invisíveis):
 * - Bloqueia Voltar no detalhe do profissional durante ações do [TeamSchedulePanel] (`Remover`
 *   expediente, `Salvar bloqueio` dia inteiro hoje) para o diálogo de confirmação não sumir em
 *   silêncio.
 * - Garante que `teamScheduleActionInFlight` nunca fica preso após falha, descarte da composição ou
 *   queda de `busy` sem execução do bloco.
 * - Preserva o contrato `c2a2a78de`/`ddd2e8ddb` de manter Voltar habilitado durante `Salvar nome`.
 * - Alinha [salonServiceSuggestions] a [hasDuplicateServiceName] via `normalizeCatalogName`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BarbeariaBackGuard05100Test {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 3)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

    private lateinit var db: AppDatabase
    private var controller: ActivityController<BarbeariaBackGuard05100Activity>? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        db.openHelper.writableDatabase
        barbeariaNowEpochMs = { fakeNow }
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun tearDown() {
        barbeariaNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        BarbeariaBackGuard05100Activity.contentProvider = null
        db.close()
    }

    private fun seedProfessionalWithFutureAppointment(): Triple<ProfessionalEntity, WorkingHoursEntity, AppointmentEntity> {
        val startsAt = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        val client = ClientEntity("c1", "Maria", "34991234567")
        val hours = WorkingHoursEntity("wh1", "p1", day.dayOfWeek.value, 540, 1080)
        val appointment = AppointmentEntity("a1", "c1", "p1", "s1", startsAt, startsAt + 1_800_000L, "CONFIRMED")
        runBlocking {
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().saveClient(client)
            db.dao().saveWorkingHours(hours)
            db.dao().insertAppointment(appointment)
        }
        return Triple(professional, hours, appointment)
    }

    private fun sampleData(
        professional: ProfessionalEntity,
        hours: List<WorkingHoursEntity>,
        appointments: List<AppointmentEntity>,
    ): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(professional),
        clients = listOf(ClientEntity("c1", "Maria", "34991234567")),
        appointments = appointments,
        workingHours = hours,
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun launch(content: @Composable () -> Unit): BarbeariaBackGuard05100Activity {
        BarbeariaBackGuard05100Activity.contentProvider = content
        val started = Robolectric.buildActivity(BarbeariaBackGuard05100Activity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = controller?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: BarbeariaBackGuard05100Activity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun texts(activity: BarbeariaBackGuard05100Activity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun BarbeariaBackGuard05100Activity.shows(vararg expected: String) {
        var on = texts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    private fun BarbeariaBackGuard05100Activity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun BarbeariaBackGuard05100Activity.findButton(label: String): SemanticsNode {
        var found: SemanticsNode? = null
        var tries = 0
        while (found == null && tries++ < 40) {
            found = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            }
            if (found == null) {
                Thread.sleep(25)
                settle()
            }
        }
        return found ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
    }

    private fun BarbeariaBackGuard05100Activity.findButtonByContentDescription(description: String): SemanticsNode {
        var found: SemanticsNode? = null
        var tries = 0
        while (found == null && tries++ < 40) {
            found = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
            }
            if (found == null) {
                Thread.sleep(25)
                settle()
            }
        }
        return found ?: error("nenhum botão com descrição '$description' na tela; tem: ${texts(this)}")
    }

    private fun BarbeariaBackGuard05100Activity.clickByContentDescription(description: String) {
        val node = findButtonByContentDescription(description)
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun BarbeariaBackGuard05100Activity.click(label: String) {
        val node = findButton(label)
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun BarbeariaBackGuard05100Activity.findBackButton(): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == "Voltar" }
        } ?: error("esperava botão Voltar no cabeçalho do profissional")

    private fun BarbeariaBackGuard05100Activity.setEditableText(value: String) {
        val field = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText)
        } ?: error("esperava campo de texto")
        val ok = field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "campo recusou o texto '$value'" }
        settle()
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    @Test(timeout = 30_000)
    fun `removing working hours blocks header and system back while checking conflicts and shows dialog`() {
        val (professional, hours, appointment) = seedProfessionalWithFutureAppointment()
        val data = sampleData(professional, listOf(hours), listOf(appointment))
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        val releaseCheck = CompletableDeferred<Unit>()
        val expectedTitle = scheduleConflictTitle(ScheduleConflictKind.REMOVE_HOURS)
        val expectedMessage = scheduleConflictMessage(ScheduleConflictKind.REMOVE_HOURS, 1)

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            AppShell(
                state = nav,
                onStateChange = { nav = it },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (nav.destination) {
                    Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = { block ->
                                runExecute {
                                    releaseCheck.await()
                                    block()
                                }
                            },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                    )
                    else -> Text("Aba Hoje stub")
                }
            }
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Jornada semanal", "09:00–18:00")

        activity.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        awaitCondition("esperava host.busy = true ao consultar remoção de expediente") { busy }

        val backButton = activity.findBackButton()
        assertNotNull("esperava botão Voltar", backButton)
        assertTrue(
            "botão Voltar precisa ficar desabilitado enquanto consulta remoção de expediente",
            backButton.config.contains(SemanticsProperties.Disabled),
        )
        backButton.config[SemanticsActions.OnClick].action?.invoke()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Jornada semanal", "09:00–18:00")
        activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Jornada semanal", "09:00–18:00")
        activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

        releaseCheck.complete(Unit)
        activity.shows(expectedTitle, expectedMessage, "Confirmar", "Voltar")
        awaitCondition("esperava host.busy = false após abrir confirmação") { !busy }

        activity.click("Voltar")
        activity.doesNotShow(expectedTitle)
        assertFalse(
            "botão Voltar precisa reabilitar após abrir/fechar confirmação",
            activity.findBackButton().config.contains(SemanticsProperties.Disabled),
        )
        activity.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve fechar detalhe após fechar confirmação") {
            texts(activity).any { it == "Equipe" }
        }
    }

    @Test(timeout = 30_000)
    fun `saving all-day block for today blocks back during check and releases back after real db failure`() {
        val (professional, hours, appointment) = seedProfessionalWithFutureAppointment()
        val data = sampleData(professional, listOf(hours), listOf(appointment))
        var busy by mutableStateOf(false)
        var lastFeedback = ""
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var releaseGate = CompletableDeferred<Unit>()
        val expectedTitle = scheduleConflictTitle(ScheduleConflictKind.BLOCK)
        val expectedMessage = scheduleConflictMessage(ScheduleConflictKind.BLOCK, 1)

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { message, _ -> if (message.isNotEmpty()) lastFeedback = message },
                )
            }
            AppShell(
                state = nav,
                onStateChange = { nav = it },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (nav.destination) {
                    Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = { block ->
                                val gate = releaseGate
                                runExecute {
                                    gate.await()
                                    block()
                                }
                            },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                    )
                    else -> Text("Aba Hoje stub")
                }
            }
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.click("Folgas e bloqueios")
        activity.shows("Dia inteiro", "Salvar bloqueio")

        // 1) Consulta inicial de Salvar bloqueio (Dia inteiro hoje, sem alteração pendente): bloqueia Voltar e abre confirmação.
        activity.click("Salvar bloqueio")
        awaitCondition("esperava host.busy = true ao salvar bloqueio") { busy }
        assertTrue(
            "botão Voltar precisa ficar desabilitado durante Salvar bloqueio",
            activity.findBackButton().config.contains(SemanticsProperties.Disabled),
        )
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        activity.shows("Salvar bloqueio")
        activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

        val checkGate = releaseGate
        releaseGate = CompletableDeferred()
        checkGate.complete(Unit)
        activity.shows(expectedTitle, expectedMessage, "Confirmar", "Voltar")
        awaitCondition("esperava host.busy = false após diálogo de bloqueio") { !busy }

        // 2) Confirmar com falha real no Room: bloqueia durante escrita e finally libera Voltar após erro.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_time_blocks_ins_05100 BEFORE INSERT ON time_blocks BEGIN SELECT RAISE(ABORT, 'disk full'); END",
        )
        try {
            activity.click("Confirmar")
            awaitCondition("esperava host.busy = true ao confirmar bloqueio") { busy }
            assertTrue(
                "botão Voltar precisa ficar desabilitado durante gravação de bloqueio",
                activity.findBackButton().config.contains(SemanticsProperties.Disabled),
            )
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
            activity.shows("Salvar bloqueio")
            activity.doesNotShow("Sair sem salvar?", "Aba Hoje stub")

            releaseGate.complete(Unit)
            awaitCondition("esperava host.busy = false após falha real em Salvar bloqueio") { !busy }
            assertTrue(
                "esperava aviso de falha após trigger ABORT em time_blocks; recebeu='$lastFeedback'",
                lastFeedback.contains("Não foi possível salvar"),
            )
            assertTrue(
                "bloqueio com falha no banco não pode ter sido gravado",
                runBlocking { db.dao().allTimeBlocks() }.isEmpty(),
            )
            assertFalse(
                "botão Voltar não pode ficar preso desabilitado após falha real",
                activity.findBackButton().config.contains(SemanticsProperties.Disabled),
            )
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_time_blocks_ins_05100")
        }

        activity.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve fechar detalhe após falha real no bloqueio") {
            texts(activity).any { it == "Equipe" }
        }
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel clears action in-flight callback on synchronous throw and on dispose`() {
        val (professional, _, _) = seedProfessionalWithFutureAppointment()
        val events = mutableListOf<Boolean>()
        var showPanel by mutableStateOf(true)
        var busy by mutableStateOf(false)
        var throwSync = true

        val activity = launch {
            if (showPanel) {
                TeamSchedulePanel(
                    db = db,
                    professionals = listOf(professional),
                    zone = zone,
                    busy = busy,
                    execute = { _ ->
                        if (throwSync) {
                            throw IllegalStateException("falha síncrona")
                        }
                        busy = true
                    },
                    initialProfessionalId = professional.id,
                    onActionInFlightChange = { inFlight -> events.add(inFlight) },
                )
            } else {
                Text("Painel desmontado")
            }
        }

        activity.shows("Jornada semanal", "09:00–18:00")
        val removeButton = activity.findButtonByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        events.clear()

        // 1) Falha síncrona antes de lançar coroutine deve devolver false imediatamente.
        val failure = runCatching {
            removeButton.config[SemanticsActions.OnClick].action!!.invoke()
        }.exceptionOrNull()
        assertTrue("esperava IllegalStateException síncrona", failure is IllegalStateException)
        assertEquals(listOf(true, false), events)

        // 2) Ação iniciada cuja composição é desmontada antes do fim precisa limpar via onDispose.
        throwSync = false
        events.clear()
        activity.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        assertTrue("esperava callback true ao iniciar ação", events.contains(true))
        assertTrue("esperava busy = true no stub", busy)

        showPanel = false
        settle()
        activity.shows("Painel desmontado")
        assertFalse("onDispose precisa limpar callback mesmo com busy ainda true", events.last())
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel resets action in-flight callback when busy returns false without running block`() {
        val (professional, _, _) = seedProfessionalWithFutureAppointment()
        val events = mutableListOf<Boolean>()
        var busy by mutableStateOf(false)

        val activity = launch {
            TeamSchedulePanel(
                db = db,
                professionals = listOf(professional),
                zone = zone,
                busy = busy,
                execute = { _ ->
                    // Simula bloco descartado/cancelado sem chegar ao finally interno.
                    busy = true
                },
                initialProfessionalId = professional.id,
                onActionInFlightChange = { inFlight -> events.add(inFlight) },
            )
        }

        activity.shows("Jornada semanal", "09:00–18:00")
        events.clear()

        activity.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        assertTrue("esperava busy = true após disparo", busy)
        assertEquals(listOf(true), events)

        busy = false
        settle()
        assertFalse("LaunchedEffect(busy) precisa liberar callback quando busy volta a false", events.last())
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel holds action in-flight while executionState busy is true`() {
        val (professional, _, _) = seedProfessionalWithFutureAppointment()
        val execState = OperationalExecutionState()
        val events = mutableListOf<Boolean>()
        var busy by mutableStateOf(false)

        val activity = launch {
            CompositionLocalProvider(LocalOperationalExecutionState provides execState) {
                TeamSchedulePanel(
                    db = db,
                    professionals = listOf(professional),
                    zone = zone,
                    busy = busy,
                    execute = { _ -> execState.onBusyChange(true) },
                    initialProfessionalId = professional.id,
                    onActionInFlightChange = { inFlight -> events.add(inFlight) },
                )
            }
        }

        activity.shows("Jornada semanal", "09:00–18:00")
        events.clear()

        activity.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        assertFalse("host.busy segue false", busy)
        assertTrue("executionState.busy deve estar true", execState.busy)
        assertEquals(listOf(true), events)

        busy = true
        settle()
        busy = false
        settle()
        assertEquals(
            "não pode liberar callback enquanto executionState.busy seguir true",
            listOf(true),
            events,
        )

        execState.onBusyChange(false)
        settle()
        assertEquals(
            "precisa liberar callback quando busy e executionState.busy forem false",
            listOf(true, false),
            events,
        )
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen keeps back enabled during Salvar nome per c2a2a78de contract`() {
        val (professional, hours, appointment) = seedProfessionalWithFutureAppointment()
        val data = sampleData(professional, listOf(hours), listOf(appointment))
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = { busy = it },
                    onFeedback = { _, _ -> },
                )
            }
            AppShell(
                state = nav,
                onStateChange = { nav = it },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (nav.destination) {
                    Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = { block ->
                                runExecute {
                                    releaseSave.await()
                                    block()
                                }
                            },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                    )
                    else -> Text("Aba Hoje stub")
                }
            }
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Nome do profissional", "Salvar nome")

        activity.setEditableText("Rafael Lima")
        activity.click("Salvar nome")
        awaitCondition("esperava host.busy = true durante Salvar nome") { busy }

        assertFalse(
            "contrato c2a2a78de: Voltar segue habilitado durante Salvar nome",
            activity.findBackButton().config.contains(SemanticsProperties.Disabled),
        )
        activity.onBackPressedDispatcher.onBackPressed()
        awaitCondition("contrato c2a2a78de: voltar fecha detalhe durante Salvar nome") {
            texts(activity).any { it == "Equipe" }
        }
        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após concluir Salvar nome") { !busy }
        assertEquals("Rafael Lima", runBlocking { db.dao().professional("p1")?.name })
    }

    @Test(timeout = 30_000)
    fun `salonServiceSuggestions hides services saved with invisible marks matching normalizeCatalogName`() {
        val existingWithInvisible = listOf(
            "Co\u200Brte feminino",
            "\u200BColoração\uFEFF",
            "Mani\u00ADcure",
            "\u061CHidratação\u2060\u2063",
            "\u200B",
            " \u00AD\u2060 ",
        )
        val existingEntities = existingWithInvisible.mapIndexed { idx, name ->
            ServiceEntity("s-$idx", name, 30, 3_500L, active = true)
        }

        val suggestions = salonServiceSuggestions(existingWithInvisible)
        val remainingNames = suggestions.map { it.name }

        assertTrue("Corte feminino" !in remainingNames)
        assertTrue("Coloração" !in remainingNames)
        assertTrue("Manicure" !in remainingNames)
        assertTrue("Hidratação" !in remainingNames)
        assertTrue("Corte masculino" in remainingNames)
        assertTrue("Pedicure" in remainingNames)

        for (suggestion in suggestions) {
            assertFalse(
                "nenhuma sugestão visível pode conflitar com hasDuplicateServiceName: ${suggestion.name}",
                hasDuplicateServiceName(suggestion.name, existingEntities),
            )
        }
    }
}
