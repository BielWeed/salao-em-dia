package com.barberflow.app.ui

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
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
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Regressões do lote `05117-barbearia-detail-busy`:
 * - `detailBackBlocked` lê apenas estado snapshot (`host.busy || executionState?.busy == true`)
 *   e não lê `inFlight.get()` na composição, evitando congelar `true` quando `inFlight` volta a
 *   `false` sem recomposição.
 * - `requestCloseProfessionalDetail` avalia `blockedNow` ao vivo (sem `!detailBackBlocked`),
 *   mantendo o detalhe aberto durante `inFlight = true` com `servicesSaveInFlight`,
 *   `activeSaveInFlight` ou `scheduleActionInFlight` e liberando imediatamente quando `inFlight`
 *   volta a `false` sem recomposição alheia.
 * - Preserva o contrato `c2a2a78de`: `Salvar nome` mantém Voltar e barra inferior livres.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class BarbeariaDetailBusy05117Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long =
        LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private var db: AppDatabase? = null

    @Before
    fun preparaRelogio() {
        barbeariaNowEpochMs = { fakeNow }
        agendaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaRecursos() {
        fechaHarness()
        barbeariaNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        db?.let { runCatching { it.close() } }
        db = null
    }

    private fun openInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }
    }

    private fun seedAndReadyAppData(database: AppDatabase): AppData {
        val service = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val professional = ProfessionalEntity("p1", "Rafael", active = true)
        val link = ProfessionalServiceEntity("p1", "s1")
        val hours = WorkingHoursEntity("w1", "p1", DayOfWeek.MONDAY.value, 9 * 60, 18 * 60)
        runBlocking {
            database.dao().saveService(service)
            database.dao().saveProfessional(professional)
            database.dao().saveProfessionalServices(listOf(link))
            database.dao().saveWorkingHours(hours)
        }
        return AppData(
            services = listOf(service),
            professionals = listOf(professional),
            clients = emptyList(),
            appointments = emptyList(),
            workingHours = listOf(hours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(link),
        )
    }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("$description; textos: ${texts()}", condition())
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                        it.text == label
                    }
                }
        } ?: error("campo '$label' não encontrado; textos: ${texts()}")

    private fun setTextField(label: String, value: String) {
        val node = findEditableField(label)
        node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        settle()
    }

    private fun bottomTab(tab: MainTab): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Tab &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                        it.text == tab.label
                    }
                }
        } ?: error("aba '${tab.label}' não encontrada; textos: ${texts()}")

    private fun assertBottomTabsEnabled() {
        for (tab in MainTab.entries) {
            assertTrue("aba '${tab.label}' deve ficar habilitada", bottomTab(tab).isEnabled())
        }
    }

    private fun assertBottomTabsBlocked(
        navProvider: () -> Destination,
        changesProvider: () -> Int,
        expectedChanges: Int,
    ) {
        for (tab in MainTab.entries) {
            val item = bottomTab(tab)
            assertFalse("aba '${tab.label}' deve ficar desabilitada", item.isEnabled())
            item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(Destination.Tab(MainTab.BARBEARIA), navProvider())
            assertEquals(expectedChanges, changesProvider())
        }
    }

    @Test(timeout = 30_000)
    fun `servicesSaveInFlight blocks back while inFlight true and releases live`() {
        val database = openInMemoryDb()
        val data = seedAndReadyAppData(database)
        val executionState = OperationalExecutionState()
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = false,
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = database,
                            data = data,
                            host = ScreenHost(
                                busy = false,
                                execute = { executionState.inFlight.set(true) },
                                navigate = {},
                                onOpenAppointment = {},
                            ),
                        )
                        else -> Text("Aba Hoje stub")
                    }
                }
            }
        }

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Salvar serviços", "Aceita novas reservas")

        clicar("Salvar serviços")
        assertTrue("executionState.inFlight deve estar true", executionState.inFlight.get())
        assertFalse("executionState.busy deve seguir false", executionState.busy)
        assertFalse(
            "detailBackBlocked não pode congelar localBottomBarBlocked em true por inFlight",
            localBlockRef?.value == true,
        )
        assertTrue(
            "Voltar não pode congelar desabilitado",
            nodeWithDescription("Voltar").isEnabled(),
        )
        assertBottomTabsEnabled()

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Salvar serviços")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)

        invokeOnClickDirectly(nodeWithDescription("Voltar"))
        mostra("Salvar serviços")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(0, navChanges)

        // Libera apenas o AtomicBoolean, sem recomposição alheia.
        executionState.inFlight.set(false)
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Equipe", "Rafael")
        naoMostra("Salvar serviços", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(0, navChanges)
    }

    @Test(timeout = 30_000)
    fun `activeSaveInFlight blocks back while inFlight is true and Voltar closes after release`() {
        val database = openInMemoryDb()
        val data = seedAndReadyAppData(database)
        val executionState = OperationalExecutionState()
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = false,
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = database,
                            data = data,
                            host = ScreenHost(
                                busy = false,
                                execute = { executionState.inFlight.set(true) },
                                navigate = {},
                                onOpenAppointment = {},
                            ),
                        )
                        else -> Text("Aba Hoje stub")
                    }
                }
            }
        }

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Aceita novas reservas")

        clicar("Aceita novas reservas")
        assertTrue(executionState.inFlight.get())
        assertFalse(executionState.busy)
        assertFalse(
            "detailBackBlocked não pode congelar localBottomBarBlocked em true por inFlight",
            localBlockRef?.value == true,
        )
        assertTrue(nodeWithDescription("Voltar").isEnabled())

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Aceita novas reservas")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")

        invokeOnClickDirectly(nodeWithDescription("Voltar"))
        mostra("Aceita novas reservas")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")

        // Libera apenas o AtomicBoolean, sem recomposição antes do toque em Voltar.
        executionState.inFlight.set(false)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("Equipe", "Rafael")
        naoMostra("Aceita novas reservas", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(0, navChanges)
    }

    @Test(timeout = 30_000)
    fun `servicesSaveInFlight with executionState busy blocks back while host busy false`() {
        val database = openInMemoryDb()
        val data = seedAndReadyAppData(database)
        val executionState = OperationalExecutionState()
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = false,
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = database,
                            data = data,
                            host = ScreenHost(
                                busy = false,
                                execute = {},
                                navigate = {},
                                onOpenAppointment = {},
                            ),
                        )
                        else -> Text("Aba Hoje stub")
                    }
                }
            }
        }

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Salvar serviços")

        // Arma servicesSaveInFlight mantendo host.busy = false e executionState.busy = false.
        clicar("Salvar serviços")
        assertFalse(localBlockRef?.value == true)
        assertTrue(nodeWithDescription("Voltar").isEnabled())

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(
            "detailBackBlocked deve incluir executionState.busy mesmo com host.busy = false",
            localBlockRef?.value == true,
        )
        assertFalse(
            "botão Voltar deve desabilitar com executionState.busy = true e servicesSaveInFlight",
            nodeWithDescription("Voltar").isEnabled(),
        )
        assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Salvar serviços")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(
            "localBottomBarBlocked deve liberar ao cair executionState.busy",
            localBlockRef?.value == true,
        )
        assertTrue(nodeWithDescription("Voltar").isEnabled())
        assertBottomTabsEnabled()

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Equipe", "Rafael")
        naoMostra("Salvar serviços", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(0, navChanges)
    }

    @Test(timeout = 30_000)
    fun `host busy false while executionState busy true keeps servicesSaveInFlight blocked`() {
        val database = openInMemoryDb()
        val data = seedAndReadyAppData(database)
        val executionState = OperationalExecutionState()
        var hostBusy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = false,
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = database,
                            data = data,
                            host = ScreenHost(
                                busy = hostBusy,
                                execute = {
                                    hostBusy = true
                                    executionState.onBusyChange(true)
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

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Salvar serviços")

        clicar("Salvar serviços")
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue("host.busy deve iniciar true", hostBusy)
        assertTrue("executionState.busy deve iniciar true", executionState.busy)
        assertTrue(localBlockRef?.value == true)
        assertFalse(nodeWithDescription("Voltar").isEnabled())
        assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        // host.busy cai para false enquanto executionState.busy permanece true.
        hostBusy = false
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(
            "detailBackBlocked deve seguir true quando executionState.busy segue true",
            localBlockRef?.value == true,
        )
        assertFalse(
            "botão Voltar não pode reabilitar antes de executionState.busy cair",
            nodeWithDescription("Voltar").isEnabled(),
        )
        assertBottomTabsBlocked({ nav.destination }, { navChanges }, expectedChanges = 0)

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Salvar serviços")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(
            "localBottomBarBlocked deve liberar ao cair host.busy e executionState.busy",
            localBlockRef?.value == true,
        )
        assertTrue(nodeWithDescription("Voltar").isEnabled())
        assertBottomTabsEnabled()

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Equipe", "Rafael")
        naoMostra("Salvar serviços", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(0, navChanges)
    }

    @Test(timeout = 30_000)
    fun `scheduleActionInFlight blocks back while inFlight true and releases live`() {
        val database = openInMemoryDb()
        val data = seedAndReadyAppData(database)
        val executionState = OperationalExecutionState()
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                AppShell(
                    state = nav,
                    onStateChange = {
                        navChanges += 1
                        nav = it
                    },
                    backBlocked = false,
                ) {
                    localBlockRef = LocalBottomBarBlocked.current
                    when (nav.destination) {
                        Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                            db = database,
                            data = data,
                            host = ScreenHost(
                                busy = false,
                                execute = { executionState.inFlight.set(true) },
                                navigate = {},
                                onOpenAppointment = {},
                            ),
                        )
                        else -> Text("Aba Hoje stub")
                    }
                }
            }
        }

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        awaitCondition("esperava expediente carregado") {
            texts().contains("Jornada semanal") && texts().contains("09:00–18:00")
        }

        tocar(
            nodeWithDescription("Remover horário de Segunda-feira, 09:00–18:00"),
            "Remover horário",
        )
        assertTrue(executionState.inFlight.get())
        assertFalse(executionState.busy)
        assertFalse(
            "detailBackBlocked não pode congelar localBottomBarBlocked em true por inFlight",
            localBlockRef?.value == true,
        )
        assertTrue(nodeWithDescription("Voltar").isEnabled())

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Jornada semanal")
        naoMostra("Equipe", "Sair sem salvar?", "Aba Hoje stub")

        // Libera apenas o AtomicBoolean, sem recomposição alheia.
        executionState.inFlight.set(false)
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Equipe", "Rafael")
        naoMostra("Jornada semanal", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(0, navChanges)
    }

    @Test(timeout = 30_000)
    fun `Salvar nome preserves c2a2a78de contract with Voltar and bottom bar enabled`() {
        val database = openInMemoryDb()
        val data = seedAndReadyAppData(database)
        val executionState = OperationalExecutionState()
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var navChanges = 0
        var localBlockRef: MutableState<Boolean>? = null

        mostrar {
            val busy = executionState.busy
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
                            db = database,
                            data = data,
                            host = ScreenHost(
                                busy = busy,
                                execute = {
                                    executionState.inFlight.set(true)
                                    executionState.onBusyChange(true)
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

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Nome do profissional", "Salvar nome")
        setTextField("Nome do profissional", "Rafael Lima")
        clicar("Salvar nome")
        awaitCondition("esperava executionState.busy = true durante Salvar nome") {
            executionState.busy
        }

        assertFalse(
            "contrato c2a2a78de: Salvar nome não bloqueia barra inferior",
            localBlockRef?.value == true,
        )
        assertTrue(
            "contrato c2a2a78de: Salvar nome mantém Voltar habilitado",
            nodeWithDescription("Voltar").isEnabled(),
        )
        assertBottomTabsEnabled()

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Equipe")
        naoMostra("Salvar nome", "Sair sem salvar?", "Aba Hoje stub")
        assertEquals(Destination.Tab(MainTab.BARBEARIA), nav.destination)
        assertEquals(0, navChanges)
    }
}
