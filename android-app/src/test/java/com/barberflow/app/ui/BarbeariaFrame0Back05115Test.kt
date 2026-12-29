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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.isBackBlocked
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.LocalBottomBarBlocked
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class BarbeariaFrame0Back05115Activity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            onRecreated?.invoke()
        }
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var onRecreated: (() -> Unit)? = null
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/**
 * Regressões do lote 0.5.115 (`465a679e`):
 * - No quadro 0 pós-rotação dentro de Salão -> Equipe -> [Profissional] (`proDetail.selectedId != null`,
 *   `professionalsLoaded == false`, `derived.selectedProfessional == null`), `detailBackBlocked` e
 *   `BackHandler` precisam permanecer ativos enquanto `host.busy == true` com uma das flags
 *   `rememberSaveable` (`activeSaveInFlight`, `servicesSaveInFlight`, `scheduleActionInFlight`).
 * - Quando `professionalsLoaded` vira `true` sem o profissional (excluído durante o giro), o
 *   bloqueio precisa cair imediatamente mesmo com `host.busy == true`, sem prender o usuário.
 * - `Salvar nome` segue o contrato `c2a2a78de`: barra inferior livre e Voltar fecha o detalhe sem
 *   vazar para `Hoje`.
 * - `AppShell` lê `localBottomBarBlocked.value` ao vivo no `onClick` da barra inferior para fechar
 *   a janela entre o `SideEffect` do filho e a recomposição do pai.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BarbeariaFrame0Back05115Test {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.of(2031, 2, 3)
    private val fakeNow = LocalDateTime.of(day, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

    private lateinit var db: AppDatabase
    private var controller: ActivityController<BarbeariaFrame0Back05115Activity>? = null
    private var testScope: CoroutineScope? = null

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
        testScope?.cancel()
        testScope = null
        barbeariaNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        BarbeariaFrame0Back05115Activity.onRecreated = null
        BarbeariaFrame0Back05115Activity.contentProvider = null
        db.close()
    }

    private fun initialData(
        service: ServiceEntity = ServiceEntity("s1", "Corte", 30, 3_500L, active = true),
        professional: ProfessionalEntity = ProfessionalEntity("p1", "Rafael", active = true),
        workingHours: List<WorkingHoursEntity> = emptyList(),
        clients: List<ClientEntity> = emptyList(),
        appointments: List<AppointmentEntity> = emptyList(),
    ): AppData = AppData(
        services = listOf(service),
        professionals = listOf(professional),
        clients = clients,
        appointments = appointments,
        workingHours = workingHours,
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun launch(
        onRecreated: (() -> Unit)? = null,
        content: @Composable () -> Unit,
    ): BarbeariaFrame0Back05115Activity {
        BarbeariaFrame0Back05115Activity.onRecreated = onRecreated
        BarbeariaFrame0Back05115Activity.contentProvider = content
        val started = Robolectric.buildActivity(BarbeariaFrame0Back05115Activity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun recreateActivity(): BarbeariaFrame0Back05115Activity {
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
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
    private fun roots(activity: BarbeariaFrame0Back05115Activity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun SemanticsNode.isEnabled(): Boolean = !config.contains(SemanticsProperties.Disabled)

    private fun texts(activity: BarbeariaFrame0Back05115Activity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun BarbeariaFrame0Back05115Activity.shows(vararg expected: String) {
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

    private fun BarbeariaFrame0Back05115Activity.doesNotShow(vararg unexpected: String) {
        val on = texts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun BarbeariaFrame0Back05115Activity.findButton(label: String): SemanticsNode {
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

    private fun BarbeariaFrame0Back05115Activity.findButtonByContentDescription(description: String): SemanticsNode {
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

    private fun BarbeariaFrame0Back05115Activity.findBottomTab(tab: MainTab): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Tab &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == tab.label }
                }
        } ?: error("aba '${tab.label}' não encontrada na barra inferior; textos: ${texts(this)}")

    private fun BarbeariaFrame0Back05115Activity.click(label: String) {
        val node = findButton(label)
        val ok = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ok) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun BarbeariaFrame0Back05115Activity.clickByContentDescription(description: String) {
        val node = findButtonByContentDescription(description)
        val ok = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ok) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun BarbeariaFrame0Back05115Activity.setEditableText(value: String) {
        val field = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.SetText)
        } ?: error("esperava campo de texto")
        val ok = field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "campo recusou o texto '$value'" }
        settle()
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 80) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun BarbeariaFrame0Back05115Activity.assertBottomTabsBlocked(
        navProvider: () -> Destination,
        changesProvider: () -> Int,
        expectedChanges: Int,
    ) {
        for (tab in MainTab.entries) {
            val item = findBottomTab(tab)
            assertFalse("aba '${tab.label}' deve ficar desabilitada", item.isEnabled())
            item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(Destination.Tab(MainTab.BARBEARIA), navProvider())
            assertEquals(expectedChanges, changesProvider())
        }
    }

    private fun BarbeariaFrame0Back05115Activity.assertBottomTabsEnabled() {
        for (tab in MainTab.entries) {
            assertTrue("aba '${tab.label}' deve ficar habilitada", findBottomTab(tab).isEnabled())
        }
    }

    @Test(timeout = 30_000)
    fun `rotating during Aceita novas reservas keeps BackHandler and bottom bar blocked on frame 0 until loaded and idle`() {
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        runBlocking {
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
        }
        var dataState by mutableStateOf(initialData(service = service, professional = professional))
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null
        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch(
            onRecreated = {
                localBlockRef = null
                dataState = dataState.copy(
                    professionals = emptyList(),
                    professionalsLoaded = false,
                    professionalServices = emptyList(),
                    professionalServicesLoaded = false,
                )
            },
        ) {
            val busy = executionState.busy
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(originToken, message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = isBackBlocked(busy, nav.destination),
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = db,
                            data = dataState,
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
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Aceita novas reservas")
        activity.click("Aceita novas reservas")
        awaitCondition("esperava host.busy = true em Aceita novas reservas") { executionState.busy }
        assertTrue(localBlockRef?.value == true)

        val rotated = recreateActivity()
        assertFalse("frame 0 pós-rotação precisa iniciar sem professionalsLoaded", dataState.professionalsLoaded)
        assertTrue("host.busy precisa continuar true após rotação", executionState.busy)
        assertTrue("localBottomBarBlocked deve ser true no frame 0 pós-rotação", localBlockRef?.value == true)
        rotated.doesNotShow("Equipe", "Aceita novas reservas", "Aba Hoje stub")
        rotated.assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.doesNotShow("Equipe", "Aceita novas reservas", "Aba Hoje stub")

        // Profissional chega ainda com busy=true: segue bloqueado até concluir.
        dataState = dataState.copy(professionals = listOf(professional), professionalsLoaded = true, professionalServicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        rotated.shows("Aceita novas reservas")
        assertTrue(localBlockRef?.value == true)
        rotated.assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após concluir Aceita novas reservas") { !executionState.busy }
        dataState = dataState.copy(professionals = runBlocking { db.dao().allProfessionals() }, professionalsLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("localBottomBarBlocked deve liberar após !busy", localBlockRef?.value == true)
        rotated.assertBottomTabsEnabled()

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.shows("Equipe", "Rafael")

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        assertEquals(1, navChanges)
        rotated.shows("Aba Hoje stub")
    }

    @Test(timeout = 30_000)
    fun `rotating during Salvar servicos keeps BackHandler and bottom bar blocked on frame 0 until loaded and idle`() {
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        runBlocking {
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
        }
        var dataState by mutableStateOf(initialData(service = service, professional = professional))
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null
        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch(
            onRecreated = {
                localBlockRef = null
                dataState = dataState.copy(
                    professionals = emptyList(),
                    professionalsLoaded = false,
                    professionalServices = emptyList(),
                    professionalServicesLoaded = false,
                )
            },
        ) {
            val busy = executionState.busy
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(originToken, message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = isBackBlocked(busy, nav.destination),
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = db,
                            data = dataState,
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
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Corte", "Salvar serviços")
        activity.click("Corte")
        activity.click("Salvar serviços")
        awaitCondition("esperava host.busy = true em Salvar serviços") { executionState.busy }
        assertTrue(localBlockRef?.value == true)

        val rotated = recreateActivity()
        assertFalse(dataState.professionalsLoaded)
        assertTrue(executionState.busy)
        assertTrue("localBottomBarBlocked deve ser true no frame 0 pós-rotação", localBlockRef?.value == true)
        rotated.doesNotShow("Equipe", "Salvar serviços", "Aba Hoje stub")
        rotated.assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.doesNotShow("Equipe", "Salvar serviços", "Aba Hoje stub")

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após concluir Salvar serviços") { !executionState.busy }
        val savedLinks = runBlocking { db.dao().professionalServicesForProfessional("p1") }
        assertEquals(listOf("s1"), savedLinks.map { it.serviceId })
        dataState = dataState.copy(
            professionals = listOf(professional),
            professionalsLoaded = true,
            professionalServices = savedLinks,
            professionalServicesLoaded = true,
        )
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse("localBottomBarBlocked deve liberar após loaded e !busy", localBlockRef?.value == true)
        rotated.assertBottomTabsEnabled()
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.doesNotShow("Sair sem salvar?")
        rotated.shows("Equipe", "Rafael")
    }

    @Test(timeout = 30_000)
    fun `rotating during TeamSchedulePanel action keeps BackHandler and bottom bar blocked on frame 0 until loaded and idle`() {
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
        var dataState by mutableStateOf(
            initialData(
                service = service,
                professional = professional,
                workingHours = listOf(hours),
                clients = listOf(client),
                appointments = listOf(appointment),
            ),
        )
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null
        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch(
            onRecreated = {
                localBlockRef = null
                dataState = dataState.copy(
                    professionals = emptyList(),
                    professionalsLoaded = false,
                    professionalServices = emptyList(),
                    professionalServicesLoaded = false,
                )
            },
        ) {
            val busy = executionState.busy
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(originToken, message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = isBackBlocked(busy, nav.destination),
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = db,
                            data = dataState,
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
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Jornada semanal", "09:00–18:00")
        activity.clickByContentDescription("Remover horário de Segunda-feira, 09:00–18:00")
        awaitCondition("esperava host.busy = true em Remover horário") { executionState.busy }
        assertTrue(localBlockRef?.value == true)

        val rotated = recreateActivity()
        assertFalse(dataState.professionalsLoaded)
        assertTrue(executionState.busy)
        assertTrue("scheduleActionInFlight precisa manter localBottomBarBlocked=true no frame 0", localBlockRef?.value == true)
        rotated.doesNotShow("Equipe", "Jornada semanal", "Aba Hoje stub")
        rotated.assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.doesNotShow("Equipe", "Jornada semanal", "Aba Hoje stub")

        // Carrega profissional ainda com busy=true: segue bloqueado até concluir.
        dataState = dataState.copy(professionals = listOf(professional), professionalsLoaded = true, professionalServicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()
        rotated.shows("Jornada semanal")
        assertTrue(localBlockRef?.value == true)
        rotated.assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após concluir checagem de expediente") { !executionState.busy }
        settle()
        assertFalse("localBottomBarBlocked deve liberar após !busy", localBlockRef?.value == true)
        rotated.assertBottomTabsEnabled()

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.shows("Equipe", "Rafael")
    }

    @Test(timeout = 30_000)
    fun `rotating while saving releases BackHandler and bottom bar as soon as professionalsLoaded becomes true without the professional`() {
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        runBlocking {
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
        }
        var dataState by mutableStateOf(initialData(service = service, professional = professional))
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null
        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch(
            onRecreated = {
                localBlockRef = null
                dataState = dataState.copy(
                    professionals = emptyList(),
                    professionalsLoaded = false,
                    professionalServices = emptyList(),
                    professionalServicesLoaded = false,
                )
            },
        ) {
            val busy = executionState.busy
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(originToken, message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = isBackBlocked(busy, nav.destination),
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = db,
                            data = dataState,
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
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.click("Aceita novas reservas")
        awaitCondition("esperava host.busy = true em Aceita novas reservas") { executionState.busy }

        val rotated = recreateActivity()
        assertTrue(localBlockRef?.value == true)
        rotated.assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)

        // Profissional foi excluído enquanto girava: mesmo com host.busy ainda true, não pode prender o usuário.
        dataState = dataState.copy(professionals = emptyList(), professionalsLoaded = true, professionalServicesLoaded = true)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue("host.busy segue true neste ponto", executionState.busy)
        assertFalse("localBottomBarBlocked deve cair imediatamente sem o profissional", localBlockRef?.value == true)
        rotated.assertBottomTabsEnabled()
        rotated.shows("Equipe", "Nenhum profissional cadastrado ainda.")

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        assertEquals(1, navChanges)
        rotated.shows("Aba Hoje stub")

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após completar gravação") { !executionState.busy }
    }

    @Test(timeout = 30_000)
    fun `rotating during Salvar nome keeps bottom bar free and closes detail without leaking to Hoje on frame 0`() {
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        runBlocking {
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
        }
        var dataState by mutableStateOf(initialData(service = service, professional = professional))
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null
        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val releaseSave = CompletableDeferred<Unit>()

        val activity = launch(
            onRecreated = {
                localBlockRef = null
                dataState = dataState.copy(
                    professionals = emptyList(),
                    professionalsLoaded = false,
                    professionalServices = emptyList(),
                    professionalServicesLoaded = false,
                )
            },
        ) {
            val busy = executionState.busy
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(originToken, message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = isBackBlocked(busy, nav.destination),
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = db,
                            data = dataState,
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
        }

        activity.shows("Equipe", "Rafael")
        activity.click("Rafael")
        activity.shows("Nome do profissional", "Salvar nome")
        activity.setEditableText("Rafael Lima")
        activity.click("Salvar nome")
        awaitCondition("esperava host.busy = true em Salvar nome") { executionState.busy }
        assertFalse(localBlockRef?.value == true)

        val rotated = recreateActivity()
        assertFalse(dataState.professionalsLoaded)
        assertTrue(executionState.busy)
        assertFalse("contrato c2a2a78de: Salvar nome não bloqueia barra inferior no frame 0", localBlockRef?.value == true)
        rotated.assertBottomTabsEnabled()

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
        rotated.shows("Equipe")

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após Salvar nome") { !executionState.busy }
        assertEquals("Rafael Lima", runBlocking { db.dao().professional("p1")?.name })
    }

    @Test(timeout = 30_000)
    fun `AppShell onClick reads live localBottomBarBlocked before recomposition`() {
        var nav by mutableStateOf(AppNavigationState(destination = Destination.Tab(MainTab.BARBEARIA)))
        var changes = 0
        var localBlockRef: MutableState<Boolean>? = null

        val activity = launch {
            AppShell(
                state = nav,
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = false,
            ) {
                localBlockRef = LocalBottomBarBlocked.current
                Text("Salão stub")
            }
        }

        val blockRef = requireNotNull(localBlockRef)
        assertFalse(blockRef.value)
        val hojeTab = activity.findBottomTab(MainTab.HOJE)
        assertTrue(hojeTab.isEnabled())

        // Simula o SideEffect do filho gravando true antes de AppShell recompor enabled = false.
        blockRef.value = true
        hojeTab.config[SemanticsActions.OnClick].action?.invoke()
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, changes)

        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(activity.findBottomTab(MainTab.HOJE).isEnabled())
    }
}
