package com.barberflow.app.ui

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.isBackBlocked
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstalacaoPill
import com.barberflow.app.ui.shell.LocalBottomBarBlocked
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.TabHeader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class FrenteCBottomBar05100Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null

    @Before
    fun preparaAmbiente() {
        hojeNowEpochMs = { fakeNow }
        agendaNowEpochMs = { fakeNow }
        clientesNowEpochMs = { fakeNow }
        barbeariaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
        agendaNowEpochMs = System::currentTimeMillis
        clientesNowEpochMs = System::currentTimeMillis
        barbeariaNowEpochMs = System::currentTimeMillis
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun sampleData(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = emptyList(),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun bottomTabNode(tab: MainTab): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.role() == Role.Tab &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == tab.label }
                }
        } ?: error("aba '${tab.label}' não encontrada na barra inferior; textos: ${texts()}")

    private fun assertBottomTabsBlocked(
        expectedDestination: Destination,
        navProvider: () -> Destination,
        changesProvider: () -> Int,
        initialChanges: Int,
    ) {
        for (tab in MainTab.entries) {
            val item = bottomTabNode(tab)
            assertFalse("aba '${tab.label}' deve ficar desabilitada", item.isEnabled())
            item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals("aba '${tab.label}' não pode navegar enquanto bloqueada", expectedDestination, navProvider())
            assertEquals("nenhuma mudança de navegação esperada", initialChanges, changesProvider())
        }
    }

    private fun assertBottomTabsEnabled() {
        for (tab in MainTab.entries) {
            assertTrue("aba '${tab.label}' deve ficar habilitada", bottomTabNode(tab).isEnabled())
        }
    }

    private fun assertInstalacaoFollowsBusy(
        busySetter: (Boolean) -> Unit,
        navigated: MutableList<Destination>,
    ) {
        val disabledPill = clickableWithText("Instalação")
        assertFalse("pílula Instalação deve ficar desabilitada com host.busy=true", disabledPill.isEnabled())
        disabledPill.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertTrue("pílula Instalação não pode navegar com host.busy=true", navigated.isEmpty())

        busySetter(false)
        Snapshot.sendApplyNotifications()
        settle()

        val enabledPill = clickableWithText("Instalação")
        assertTrue("pílula Instalação deve reabilitar com host.busy=false", enabledPill.isEnabled())
        tocar(enabledPill, "Instalação")
        assertEquals(listOf<Destination>(Destination.Instalacao), navigated)
    }

    @Test(timeout = 30_000)
    fun `InstalacaoPill disables click and semantics while enabled is false`() {
        var enabled by mutableStateOf(false)
        var clicks = 0

        mostrar {
            InstalacaoPill(onClick = { clicks += 1 }, enabled = enabled)
        }

        val disabledNode = clickableWithText("Instalação")
        assertFalse("InstalacaoPill deve expor disabled quando enabled=false", disabledNode.isEnabled())
        disabledNode.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(0, clicks)

        enabled = true
        Snapshot.sendApplyNotifications()
        settle()

        val enabledNode = clickableWithText("Instalação")
        assertTrue("InstalacaoPill deve reabilitar quando enabled=true", enabledNode.isEnabled())
        tocar(enabledNode, "Instalação")
        assertEquals(1, clicks)
    }

    @Test(timeout = 30_000)
    fun `TabHeader disables InstalacaoPill when instalacaoEnabled is false`() {
        var instalacaoEnabled by mutableStateOf(false)
        var clicks = 0

        mostrar {
            TabHeader(
                overline = "HOJE",
                title = "Bom dia",
                onOpenInstalacao = { clicks += 1 },
                instalacaoEnabled = instalacaoEnabled,
            )
        }

        val disabledNode = clickableWithText("Instalação")
        assertFalse("TabHeader deve desabilitar InstalacaoPill com instalacaoEnabled=false", disabledNode.isEnabled())
        disabledNode.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(0, clicks)

        instalacaoEnabled = true
        Snapshot.sendApplyNotifications()
        settle()

        val enabledNode = clickableWithText("Instalação")
        assertTrue("TabHeader deve reabilitar InstalacaoPill com instalacaoEnabled=true", enabledNode.isEnabled())
        tocar(enabledNode, "Instalação")
        assertEquals(1, clicks)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables InstalacaoPill while host busy is true`() {
        val database = openInMemoryDb()
        val data = sampleData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        assertInstalacaoFollowsBusy(busySetter = { busy = it }, navigated = navigated)
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen disables InstalacaoPill while host busy is true`() {
        val database = openInMemoryDb()
        val data = sampleData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            AgendaScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        assertInstalacaoFollowsBusy(busySetter = { busy = it }, navigated = navigated)
    }

    @Test(timeout = 30_000)
    fun `ClientesTela disables InstalacaoPill while host busy is true`() {
        val database = openInMemoryDb()
        val data = sampleData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            ClientesTela(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
                robot = null,
            )
        }

        assertInstalacaoFollowsBusy(busySetter = { busy = it }, navigated = navigated)
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen disables InstalacaoPill while host busy is true`() {
        val database = openInMemoryDb()
        val data = sampleData()
        var busy by mutableStateOf(true)
        val navigated = mutableListOf<Destination>()

        mostrar {
            BarbeariaScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = { navigated += it },
                    onOpenAppointment = {},
                ),
            )
        }

        assertInstalacaoFollowsBusy(busySetter = { busy = it }, navigated = navigated)
    }

    @Test(timeout = 30_000)
    fun `AppShell bottomBarBlocked disables bottom bar without blocking BackHandler`() {
        var nav by mutableStateOf(AppNavigationState(destination = Destination.Tab(MainTab.AGENDA)))
        var bottomBarBlocked by mutableStateOf(true)
        var changes = 0

        mostrar {
            AppShell(
                state = nav,
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = false,
                bottomBarBlocked = bottomBarBlocked,
            ) {
                Text("Agenda stub")
            }
        }

        assertBottomTabsBlocked(
            expectedDestination = Destination.Tab(MainTab.AGENDA),
            navProvider = { nav.destination },
            changesProvider = { changes },
            initialChanges = 0,
        )

        // BackHandler segue backBlocked=false e volta para Hoje normalmente.
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        assertEquals(1, changes)

        bottomBarBlocked = false
        Snapshot.sendApplyNotifications()
        settle()

        assertBottomTabsEnabled()
        tocar(bottomTabNode(MainTab.AGENDA), MainTab.AGENDA.label)
        assertEquals(Destination.Tab(MainTab.AGENDA), nav.destination)
        assertEquals(2, changes)
    }

    @Test(timeout = 30_000)
    fun `AppShell LocalBottomBarBlocked blocks bottom bar and preserves backBlocked`() {
        var nav by mutableStateOf(AppNavigationState(destination = Destination.Tab(MainTab.BARBEARIA)))
        var blockLocal by mutableStateOf(false)
        var changes = 0

        mostrar {
            AppShell(
                state = nav,
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = isBackBlocked(busy = true, nav.destination),
            ) {
                val localBlock = LocalBottomBarBlocked.current
                val blocked = blockLocal
                SideEffect { localBlock?.value = blocked }
                Text("Salão stub")
            }
        }

        // Contrato de AppShellBackBlockedTest: com backBlocked=false e LocalBottomBarBlocked=false, abas seguem livres.
        assertBottomTabsEnabled()

        blockLocal = true
        Snapshot.sendApplyNotifications()
        settle()

        assertBottomTabsBlocked(
            expectedDestination = Destination.Tab(MainTab.BARBEARIA),
            navProvider = { nav.destination },
            changesProvider = { changes },
            initialChanges = 0,
        )

        // BackHandler continua seguindo apenas backBlocked=false.
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        assertEquals(1, changes)

        blockLocal = false
        Snapshot.sendApplyNotifications()
        settle()
        assertBottomTabsEnabled()
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen blocks bottom bar on active and services save but not name`() {
        val database = openInMemoryDb()
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
            database.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
        }
        val data = sampleData()
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        var changes = 0
        var releaseSave = CompletableDeferred<Unit>()

        mostrar {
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
                onStateChange = {
                    changes += 1
                    nav = it
                },
                backBlocked = isBackBlocked(busy, nav.destination),
            ) {
                when (nav.destination) {
                    Destination.Tab(MainTab.BARBEARIA) -> BarbeariaScreen(
                        db = database,
                        data = data,
                        host = ScreenHost(
                            busy = busy,
                            execute = { block ->
                                val gate = releaseSave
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

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Aceita novas reservas", "Salvar serviços", "Salvar nome")
        assertBottomTabsEnabled()

        // 1) proActiveSaveInFlight: bloqueia barra inferior ate concluir.
        clicar("Aceita novas reservas")
        awaitCondition("esperava host.busy = true em Aceita novas reservas") { busy }
        assertBottomTabsBlocked(
            expectedDestination = Destination.Tab(MainTab.BARBEARIA),
            navProvider = { nav.destination },
            changesProvider = { changes },
            initialChanges = changes,
        )

        val activeGate = releaseSave
        releaseSave = CompletableDeferred()
        activeGate.complete(Unit)
        awaitCondition("esperava host.busy = false apos Aceita novas reservas") { !busy }
        assertBottomTabsEnabled()

        // 2) proServicesSaveInFlight: bloqueia barra inferior ate concluir.
        clicar("Corte")
        clicar("Salvar serviços")
        awaitCondition("esperava host.busy = true ao salvar servicos") { busy }
        assertBottomTabsBlocked(
            expectedDestination = Destination.Tab(MainTab.BARBEARIA),
            navProvider = { nav.destination },
            changesProvider = { changes },
            initialChanges = changes,
        )

        val servicesGate = releaseSave
        releaseSave = CompletableDeferred()
        servicesGate.complete(Unit)
        awaitCondition("esperava host.busy = false apos salvar servicos") { !busy }
        assertBottomTabsEnabled()

        // 3) Salvar nome (contrato c2a2a78de): barra inferior permanece livre durante host.busy.
        val field = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText)
        } ?: error("esperava campo Nome do profissional")
        field.config[SemanticsActions.SetText].action?.invoke(AnnotatedString("Rafael Lima"))
        settle()

        clicar("Salvar nome")
        awaitCondition("esperava host.busy = true ao salvar nome") { busy }
        assertBottomTabsEnabled()

        tocar(bottomTabNode(MainTab.HOJE), MainTab.HOJE.label)
        assertEquals(Destination.Tab(MainTab.HOJE), nav.destination)
        mostra("Aba Hoje stub")
        assertBottomTabsEnabled()

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false apos concluir Salvar nome") { !busy }
        assertEquals("Rafael Lima", runBlocking { database.dao().professional("p1")?.name })
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen resets LocalBottomBarBlocked when leaving composition mid save`() {
        val database = openInMemoryDb()
        runBlocking {
            database.dao().saveProfessional(ProfessionalEntity("p1", "Rafael", active = true))
        }
        val data = sampleData()
        var busy by mutableStateOf(false)
        var nav by mutableStateOf(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        val releaseSave = CompletableDeferred<Unit>()

        mostrar {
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
                        db = database,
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

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        clicar("Aceita novas reservas")
        awaitCondition("esperava host.busy = true em Aceita novas reservas") { busy }
        assertFalse(bottomTabNode(MainTab.HOJE).isEnabled())

        // Navegação externa tira BarbeariaScreen da composição antes do término da gravação.
        nav = nav.navigate(Destination.Tab(MainTab.HOJE))
        Snapshot.sendApplyNotifications()
        settle()

        mostra("Aba Hoje stub")
        assertTrue("busy segue ativo enquanto gravação não termina", busy)
        assertBottomTabsEnabled()

        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após completar gravação") { !busy }
    }
}
