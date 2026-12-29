package com.barberflow.app.ui

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.barberflow.app.barbearia.DUPLICATE_PROFESSIONAL_NAME_MESSAGE
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.isBackBlocked
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ClientesTela
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.LabeledFab
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.screens.clientesNowEpochMs
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.AppShell
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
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
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class BusyGuardsClientesBarbearia05105Test : ClientesHarness() {
    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long = LocalDateTime.of(day, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var testScope: CoroutineScope? = null

    @Before
    fun preparaAmbiente() {
        hojeNowEpochMs = { fakeNow }
        agendaNowEpochMs = { fakeNow }
        clientesNowEpochMs = { fakeNow }
        barbeariaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        testScope?.cancel()
        testScope = null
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

    private fun epoch(hour: Int, minute: Int): Long =
        LocalDateTime.of(day, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun sampleData(
        services: List<ServiceEntity> = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals: List<ProfessionalEntity> = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients: List<ClientEntity> = emptyList(),
        appointments: List<AppointmentEntity> = emptyList(),
        workingHours: List<WorkingHoursEntity> = emptyList(),
        messagingBindings: List<MessagingBindingEntity> = emptyList(),
        professionalServices: List<ProfessionalServiceEntity> = emptyList(),
    ): AppData = AppData(
        services = services,
        professionals = professionals,
        clients = clients,
        appointments = appointments,
        workingHours = workingHours,
        timeBlocks = emptyList(),
        messagingBindings = messagingBindings,
        botSettings = null,
        zone = zone,
        professionalServices = professionalServices,
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 60) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun scrollUntilClickableWithText(texto: String): SemanticsNode {
        var tries = 0
        while (
            allNodes().none { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
                    }
            } && tries++ < 12
        ) {
            allNodes()
                .filter {
                    it.config.contains(SemanticsActions.ScrollBy) &&
                        it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                }
                .maxByOrNull { it.size.height }
                ?.config
                ?.getOrNull(SemanticsActions.ScrollBy)
                ?.action
                ?.invoke(0f, 300f)
            settle()
        }
        return clickableWithText(texto)
    }

    private fun scrollUntilClickableWithDescription(descricao: String): SemanticsNode {
        fun find() = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == descricao }
        }
        var tries = 0
        while (find() == null && tries++ < 12) {
            allNodes()
                .filter {
                    it.config.contains(SemanticsActions.ScrollBy) &&
                        it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                }
                .maxByOrNull { it.size.height }
                ?.config
                ?.getOrNull(SemanticsActions.ScrollBy)
                ?.action
                ?.invoke(0f, 300f)
            settle()
        }
        return find() ?: error("nenhum botão com descrição '$descricao'; descrições: ${descriptions()}")
    }

    private fun bottomTabNode(tab: MainTab): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.role() == Role.Tab &&
                node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == tab.label }
                }
        } ?: error("aba '${tab.label}' não encontrada na barra inferior; textos: ${texts()}")

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("campo '$label' não encontrado; textos: ${texts()}")

    private fun editableText(label: String): String =
        findEditableField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun setTextField(label: String, value: String) {
        val node = findEditableField(label)
        val ok = node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        assertTrue("campo '$label' recusou texto '$value'", ok)
        settle()
    }

    @Test(timeout = 30_000)
    fun `ClientesTela populated list disables ClienteLinha LinkContatos and LabeledFab while busy`() {
        val database = openInMemoryDb()
        val bruno = ClientEntity("c1", "Bruno Lima", "34991234567")
        val data = sampleData(clients = listOf(bruno))
        var busy by mutableStateOf(true)
        var dismissSeq by mutableIntStateOf(0)

        mostrar {
            ClientesTela(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                robot = null,
                dismissOverlaysSeq = dismissSeq,
            )
        }

        val linhaBusy = clickableWithText("Bruno Lima")
        val linkBusy = clickableWithText(ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
        val fabBusy = clickableWithText(ClientesTextos.BOTAO_NOVO_CLIENTE)

        assertFalse("ClienteLinha deve ficar desabilitada com host.busy=true", linhaBusy.isEnabled())
        assertFalse("LinkContatos deve ficar desabilitado com host.busy=true", linkBusy.isEnabled())
        assertFalse("LabeledFab Novo cliente deve ficar desabilitado com host.busy=true", fabBusy.isEnabled())

        invokeOnClickDirectly(linhaBusy)
        naoMostra(ClientesTextos.SECAO_ROBO)

        invokeOnClickDirectly(linkBusy)
        naoMostra(ContatosTextos.TRAZER_TITULO)

        invokeOnClickDirectly(fabBusy)
        naoMostra(ClientesTextos.ADICIONAR_CLIENTE)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val linhaIdle = clickableWithText("Bruno Lima")
        val linkIdle = clickableWithText(ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
        val fabIdle = clickableWithText(ClientesTextos.BOTAO_NOVO_CLIENTE)

        assertTrue("ClienteLinha deve reabilitar com host.busy=false", linhaIdle.isEnabled())
        assertTrue("LinkContatos deve reabilitar com host.busy=false", linkIdle.isEnabled())
        assertTrue("LabeledFab Novo cliente deve reabilitar com host.busy=false", fabIdle.isEnabled())

        tocar(linkIdle, ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
        mostra(ContatosTextos.TRAZER_TITULO)
        clicar(ContatosTextos.AGORA_NAO)
        naoMostra(ContatosTextos.TRAZER_TITULO)

        tocar(clickableWithText("Bruno Lima"), "Bruno Lima")
        mostra(ClientesTextos.SECAO_ROBO)
        dismissSeq += 1
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra(ClientesTextos.SECAO_ROBO)

        tocar(clickableWithText(ClientesTextos.BOTAO_NOVO_CLIENTE), ClientesTextos.BOTAO_NOVO_CLIENTE)
        mostra(ClientesTextos.ADICIONAR_CLIENTE)
    }

    @Test(timeout = 30_000)
    fun `ClientesTela empty states and Bloqueados LinkContatos follow host busy`() {
        val database = openInMemoryDb()
        var clientsState by mutableStateOf<List<ClientEntity>>(emptyList())
        var bindingsState by mutableStateOf<List<MessagingBindingEntity>>(emptyList())
        var busy by mutableStateOf(true)
        var dismissSeq by mutableIntStateOf(0)

        mostrar {
            ClientesTela(
                db = database,
                data = sampleData(clients = clientsState, messagingBindings = bindingsState),
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                robot = null,
                dismissOverlaysSeq = dismissSeq,
            )
        }

        // 1) ClientesVazioTodos: ambos os botões desabilitados com busy = true.
        val trazerTodosBusy = clickableWithText(ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
        val cadastrarBusy = clickableWithText(ClientesTextos.BOTAO_CADASTRAR_A_MAO)
        assertFalse("BotaoPrincipal em ClientesVazioTodos deve ficar desabilitado com busy=true", trazerTodosBusy.isEnabled())
        assertFalse("BotaoContorno em ClientesVazioTodos deve ficar desabilitado com busy=true", cadastrarBusy.isEnabled())

        invokeOnClickDirectly(trazerTodosBusy)
        naoMostra(ContatosTextos.TRAZER_TITULO)
        invokeOnClickDirectly(cadastrarBusy)
        naoMostra(ClientesTextos.ADICIONAR_CLIENTE)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val trazerTodosIdle = clickableWithText(ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
        val cadastrarIdle = clickableWithText(ClientesTextos.BOTAO_CADASTRAR_A_MAO)
        assertTrue("BotaoPrincipal em ClientesVazioTodos deve reabilitar com busy=false", trazerTodosIdle.isEnabled())
        assertTrue("BotaoContorno em ClientesVazioTodos deve reabilitar com busy=false", cadastrarIdle.isEnabled())

        tocar(trazerTodosIdle, ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
        mostra(ContatosTextos.TRAZER_TITULO)
        clicar(ContatosTextos.AGORA_NAO)
        naoMostra(ContatosTextos.TRAZER_TITULO)

        tocar(clickableWithText(ClientesTextos.BOTAO_CADASTRAR_A_MAO), ClientesTextos.BOTAO_CADASTRAR_A_MAO)
        mostra(ClientesTextos.ADICIONAR_CLIENTE)
        dismissSeq += 1
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra(ClientesTextos.ADICIONAR_CLIENTE)

        // 2) ClientesVazioBloqueados: ativa filtro Bloqueados vazio.
        clientsState = listOf(ClientEntity("c1", "Bruno Lima", "34991234567"))
        Snapshot.sendApplyNotifications()
        settle()

        clicarFiltro(ClientesTextos.FILTRO_BLOQUEADOS)
        mostra(ClientesTextos.VAZIO_BLOQUEADOS_TITULO)

        busy = true
        Snapshot.sendApplyNotifications()
        settle()

        val vazioBloqBusy = clickableWithText(ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        assertFalse("ClientesVazioBloqueados deve desabilitar botão com busy=true", vazioBloqBusy.isEnabled())
        invokeOnClickDirectly(vazioBloqBusy)
        naoMostra(ContatosTextos.BLOQUEAR_TITULO)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val vazioBloqIdle = clickableWithText(ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        assertTrue("ClientesVazioBloqueados deve reabilitar botão com busy=false", vazioBloqIdle.isEnabled())
        tocar(vazioBloqIdle, ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        mostra(ContatosTextos.BLOQUEAR_TITULO)
        clicar(ContatosTextos.AGORA_NAO)
        naoMostra(ContatosTextos.BLOQUEAR_TITULO)

        // 3) LinkContatos em Bloqueados com lista populada.
        bindingsState = listOf(
            MessagingBindingEntity(
                conversationId = "conv-bloq-1",
                displayLabel = "Fornecedor",
                clientId = null,
                paused = false,
                lastSeenAt = fakeNow,
                blocked = true,
            ),
        )
        busy = true
        Snapshot.sendApplyNotifications()
        settle()

        val linkBloqBusy = clickableWithText(ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        assertFalse("LinkContatos em Bloqueados deve desabilitar com busy=true", linkBloqBusy.isEnabled())
        invokeOnClickDirectly(linkBloqBusy)
        naoMostra(ContatosTextos.BLOQUEAR_TITULO)

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val linkBloqIdle = clickableWithText(ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        assertTrue("LinkContatos em Bloqueados deve reabilitar com busy=false", linkBloqIdle.isEnabled())
        tocar(linkBloqIdle, ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        mostra(ContatosTextos.BLOQUEAR_TITULO)
    }

    @Test(timeout = 30_000)
    fun `LabeledFab exposes Role Button disabled semantics ignores direct OnClick and reenables`() {
        var enabled by mutableStateOf(false)
        var clicks = 0

        mostrar {
            LabeledFab(
                label = "Novo cliente",
                icon = Icons.Filled.Add,
                onClick = { clicks += 1 },
                enabled = enabled,
            )
        }

        val disabledFab = clickableWithText("Novo cliente")
        assertEquals("LabeledFab deve manter Role.Button", Role.Button, disabledFab.role())
        assertFalse("LabeledFab deve expor Disabled quando enabled=false", disabledFab.isEnabled())
        invokeOnClickDirectly(disabledFab)
        assertEquals("OnClick direto com enabled=false deve ser ignorado", 0, clicks)

        enabled = true
        Snapshot.sendApplyNotifications()
        settle()

        val enabledFab = clickableWithText("Novo cliente")
        assertEquals("LabeledFab habilitado deve manter Role.Button", Role.Button, enabledFab.role())
        assertTrue("LabeledFab deve reabilitar quando enabled=true", enabledFab.isEnabled())
        tocar(enabledFab, "Novo cliente")
        assertEquals(1, clicks)
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen main list disables SectionHeaders ServiceRow and ProfessionalRow while busy`() {
        val database = openInMemoryDb()
        val data = sampleData()
        var busy by mutableStateOf(true)
        var sectionReq by mutableIntStateOf(0)

        mostrar {
            BarbeariaScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                sectionRequest = sectionReq,
            )
        }

        val addServiceBusy = nodeWithDescription("Adicionar serviço")
        val addProBusy = nodeWithDescription("Adicionar profissional")
        val serviceRowBusy = clickableWithText("Corte")
        val proRowBusy = clickableWithText("Rafael")

        assertFalse("Adicionar serviço deve ficar desabilitado com host.busy=true", addServiceBusy.isEnabled())
        assertFalse("Adicionar profissional deve ficar desabilitado com host.busy=true", addProBusy.isEnabled())
        assertFalse("ServiceRow deve ficar desabilitada com host.busy=true", serviceRowBusy.isEnabled())
        assertFalse("ProfessionalRow deve ficar desabilitada com host.busy=true", proRowBusy.isEnabled())

        invokeOnClickDirectly(addServiceBusy)
        naoMostra("Novo serviço")

        invokeOnClickDirectly(addProBusy)
        naoMostra("Novo profissional")

        invokeOnClickDirectly(serviceRowBusy)
        naoMostra("Editar serviço")

        invokeOnClickDirectly(proRowBusy)
        naoMostra("Salvar nome")

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val addServiceIdle = nodeWithDescription("Adicionar serviço")
        val addProIdle = nodeWithDescription("Adicionar profissional")
        val serviceRowIdle = clickableWithText("Corte")
        val proRowIdle = clickableWithText("Rafael")

        assertTrue("Adicionar serviço deve reabilitar com host.busy=false", addServiceIdle.isEnabled())
        assertTrue("Adicionar profissional deve reabilitar com host.busy=false", addProIdle.isEnabled())
        assertTrue("ServiceRow deve reabilitar com host.busy=false", serviceRowIdle.isEnabled())
        assertTrue("ProfessionalRow deve reabilitar com host.busy=false", proRowIdle.isEnabled())

        tocar(addServiceIdle, "Adicionar serviço")
        mostra("Novo serviço")
        sectionReq += 1
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Novo serviço")

        tocar(clickableWithText("Corte"), "Corte")
        mostra("Editar serviço")
        sectionReq += 1
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Editar serviço")

        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional")
        sectionReq += 1
        Snapshot.sendApplyNotifications()
        settle()
        naoMostra("Novo profissional")

        tocar(clickableWithText("Rafael"), "Rafael")
        mostra("Salvar nome")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen preserves c2a2a78de during Salvar nome and disables main list while busy`() {
        val database = openInMemoryDb()
        runBlocking {
            database.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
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
                    else -> Text("Outra aba")
                }
            }
        }

        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Salvar nome")

        setTextField("Nome do profissional", "Rafael Lima")
        clicar("Salvar nome")
        awaitCondition("esperava host.busy = true ao salvar nome") { busy }

        // Contrato c2a2a78de: Voltar, barra inferior e campo Nome do profissional seguem livres.
        val backNode = nodeWithDescription("Voltar")
        assertTrue("Voltar deve continuar habilitado durante Salvar nome", backNode.isEnabled())
        for (tab in MainTab.entries) {
            assertTrue("aba '${tab.label}' deve continuar habilitada durante Salvar nome", bottomTabNode(tab).isEnabled())
        }
        setTextField("Nome do profissional", "Rafael Lima Jr")
        assertEquals("Nome do profissional deve seguir editável durante host.busy", "Rafael Lima Jr", editableText("Nome do profissional"))
        setTextField("Nome do profissional", "Rafael Lima")

        // Volta para a lista principal ainda com host.busy = true: lista inteira fica desabilitada.
        tocar(backNode, "Voltar")
        mostra("Serviços", "Equipe")
        assertTrue("host.busy ainda deve estar true na lista principal", busy)

        val addServiceBusy = nodeWithDescription("Adicionar serviço")
        val addProBusy = nodeWithDescription("Adicionar profissional")
        val serviceRowBusy = clickableWithText("Corte")
        val proRowBusy = clickableWithText("Rafael")

        assertFalse("Adicionar serviço deve ficar desabilitado enquanto Salvar nome roda", addServiceBusy.isEnabled())
        assertFalse("Adicionar profissional deve ficar desabilitado enquanto Salvar nome roda", addProBusy.isEnabled())
        assertFalse("ServiceRow deve ficar desabilitada enquanto Salvar nome roda", serviceRowBusy.isEnabled())
        assertFalse("ProfessionalRow deve ficar desabilitada enquanto Salvar nome roda", proRowBusy.isEnabled())

        invokeOnClickDirectly(addServiceBusy)
        naoMostra("Novo serviço")
        invokeOnClickDirectly(addProBusy)
        naoMostra("Novo profissional")
        invokeOnClickDirectly(serviceRowBusy)
        naoMostra("Editar serviço")
        invokeOnClickDirectly(proRowBusy)
        naoMostra("Salvar nome")

        // Conclui Salvar nome: lista reabilita e banco recebe o novo nome.
        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false após concluir Salvar nome") { !busy }
        assertEquals("Rafael Lima", runBlocking { database.dao().professional("p1")?.name })

        assertTrue(nodeWithDescription("Adicionar serviço").isEnabled())
        assertTrue(nodeWithDescription("Adicionar profissional").isEnabled())
        assertTrue(clickableWithText("Corte").isEnabled())
        assertTrue(clickableWithText("Rafael").isEnabled())
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen clears proNameBeingSaved after failed save across rotation so later external rename updates field`() {
        val database = openInMemoryDb()
        val initialPro = ProfessionalEntity("p1", "Mateus Vieira", active = true)
        runBlocking {
            database.dao().saveProfessional(initialPro)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        var professionalsState by mutableStateOf(listOf(initialPro))
        var busy by mutableStateOf(false)
        val feedbackMessages = mutableListOf<String>()
        val releaseSave = CompletableDeferred<Unit>()
        val runExecute = operationalExecute(
            scope = scope,
            onBusyChange = { busy = it },
            onFeedback = { message, _ -> if (message.isNotBlank()) feedbackMessages += message },
        )

        mostrar {
            BarbeariaScreen(
                db = database,
                data = sampleData(professionals = professionalsState),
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
        }

        mostra("Equipe", "Mateus Vieira")
        clicar("Mateus Vieira")
        mostra("Salvar nome")

        setTextField("Nome do profissional", "Mateus Braga")
        clicar("Salvar nome")
        awaitCondition("esperava host.busy = true ao salvar nome") { busy }

        // Insere duplicidade no banco e gira a tela durante a gravação em voo.
        runBlocking {
            database.dao().saveProfessional(ProfessionalEntity("p-dup", "Mateus Braga", active = true))
        }
        recriar()
        mostra("Salvar nome")

        // Solta a gravação: falha por duplicidade após a tela original ter sido recriada.
        releaseSave.complete(Unit)
        awaitCondition("esperava host.busy = false e feedback de duplicidade") {
            !busy && feedbackMessages.contains(DUPLICATE_PROFESSIONAL_NAME_MESSAGE)
        }
        assertEquals("Mateus Vieira", runBlocking { database.dao().professional("p1")?.name })
        assertEquals("Mateus Braga", editableText("Nome do profissional"))

        // Aguarda o LaunchedEffect consultar o banco e limpar proNameBeingSaved.
        repeat(10) {
            Thread.sleep(25)
            settle()
        }

        // Usuário digita outro rascunho; em seguida ocorre renome externo para "Mateus Braga" (o nome que havia falhado).
        setTextField("Nome do profissional", "Mateus Rascunho")
        assertEquals("Mateus Rascunho", editableText("Nome do profissional"))

        val externallyRenamed = initialPro.copy(name = "Mateus Braga")
        runBlocking {
            database.dao().saveProfessional(externallyRenamed)
        }
        professionalsState = listOf(externallyRenamed)
        Snapshot.sendApplyNotifications()
        settle()

        awaitCondition("renome externo para o nome que falhou deve atualizar o campo Nome do profissional") {
            editableText("Nome do profissional") == "Mateus Braga"
        }
    }

    @Test(timeout = 30_000)
    fun `HojeScreen disables Ver agenda and NovoAgendamentoFab while host busy and reenables when idle`() {
        val database = openInMemoryDb()
        val data = sampleData(
            workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)),
            professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
        )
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

        val verAgendaBusy = scrollUntilClickableWithText("Ver agenda")
        val fabBusy = clickableWithText("Novo agendamento")

        assertFalse("Ver agenda deve ficar desabilitado com host.busy=true", verAgendaBusy.isEnabled())
        assertFalse("NovoAgendamentoFab em HojeScreen deve ficar desabilitado com host.busy=true", fabBusy.isEnabled())

        invokeOnClickDirectly(verAgendaBusy)
        invokeOnClickDirectly(fabBusy)
        assertTrue("cliques com host.busy=true não podem navegar; veio: $navigated", navigated.isEmpty())

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val verAgendaIdle = scrollUntilClickableWithText("Ver agenda")
        val fabIdle = clickableWithText("Novo agendamento")

        assertTrue("Ver agenda deve reabilitar com host.busy=false", verAgendaIdle.isEnabled())
        assertTrue("NovoAgendamentoFab em HojeScreen deve reabilitar com host.busy=false", fabIdle.isEnabled())

        tocar(verAgendaIdle, "Ver agenda")
        tocar(clickableWithText("Novo agendamento"), "Novo agendamento")
        assertEquals(
            listOf<Destination>(Destination.Tab(MainTab.AGENDA), Destination.NovoAgendamento()),
            navigated,
        )
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen disables FreeSlotRow and NovoAgendamentoFab while host busy and reenables when idle`() {
        val database = openInMemoryDb()
        val data = sampleData(
            clients = listOf(ClientEntity("c1", "João Marcelo", "34993330001")),
            appointments = listOf(
                AppointmentEntity("a1", "c1", "p1", "s1", epoch(10, 30), epoch(11, 0), "CONFIRMED", 3_500L),
            ),
            workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 11 * 60)),
            professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
        )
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

        val freeSlotBusy = scrollUntilClickableWithDescription("09:00, livre até 10:30, agendar")
        val fabBusy = clickableWithText("Novo agendamento")

        assertFalse("FreeSlotRow deve ficar desabilitada com host.busy=true", freeSlotBusy.isEnabled())
        assertFalse("NovoAgendamentoFab em AgendaScreen deve ficar desabilitado com host.busy=true", fabBusy.isEnabled())

        invokeOnClickDirectly(freeSlotBusy)
        invokeOnClickDirectly(fabBusy)
        assertTrue("cliques com host.busy=true não podem navegar; veio: $navigated", navigated.isEmpty())

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val freeSlotIdle = scrollUntilClickableWithDescription("09:00, livre até 10:30, agendar")
        val fabIdle = clickableWithText("Novo agendamento")

        assertTrue("FreeSlotRow deve reabilitar com host.busy=false", freeSlotIdle.isEnabled())
        assertTrue("NovoAgendamentoFab em AgendaScreen deve reabilitar com host.busy=false", fabIdle.isEnabled())

        tocar(freeSlotIdle, "09:00, livre até 10:30, agendar")
        tocar(clickableWithText("Novo agendamento"), "Novo agendamento")
        assertEquals(2, navigated.size)
        assertEquals(
            Destination.NovoAgendamento(date = day.toString(), time = "09:00", professionalId = "p1"),
            navigated[0],
        )
        assertEquals(
            Destination.NovoAgendamento(date = day.toString(), professionalId = "p1"),
            navigated[1],
        )
    }
}
