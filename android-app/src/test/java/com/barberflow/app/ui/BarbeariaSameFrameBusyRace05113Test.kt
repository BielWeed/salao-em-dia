package com.barberflow.app.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.barbearia.DUPLICATE_PROFESSIONAL_NAME_MESSAGE
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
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
class BarbeariaSameFrameBusyRace05113Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long = LocalDateTime.of(day, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null
    private var testScope: CoroutineScope? = null

    @Before
    fun preparaAmbiente() {
        barbeariaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        testScope?.cancel()
        testScope = null
        fechaHarness()
        barbeariaNowEpochMs = System::currentTimeMillis
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun sampleData(
        services: List<ServiceEntity> = listOf(
            ServiceEntity("s1", "Corte", 30, 3_500L, active = true),
            ServiceEntity("s2", "Barba", 20, 2_500L, active = true),
        ),
        professionals: List<ProfessionalEntity> = listOf(
            ProfessionalEntity("p1", "Rafael", active = true),
        ),
        professionalServices: List<ProfessionalServiceEntity> = listOf(
            ProfessionalServiceEntity("p1", "s1"),
            ProfessionalServiceEntity("p1", "s2"),
        ),
        clients: List<ClientEntity> = emptyList(),
        appointments: List<AppointmentEntity> = emptyList(),
        workingHours: List<WorkingHoursEntity> = emptyList(),
    ): AppData = AppData(
        services = services,
        professionals = professionals,
        clients = clients,
        appointments = appointments,
        workingHours = workingHours,
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = professionalServices,
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 80) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun invokeOnClickWithoutSettle(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        invokeOnClickWithoutSettle(node)
        settle()
    }

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("campo '$label' não encontrado; textos: ${texts()}")

    private fun setTextField(label: String, value: String) {
        val node = findEditableField(label)
        val ok = node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        assertTrue("campo '$label' recusou texto '$value'", ok)
        settle()
    }

    @Test(timeout = 30_000)
    fun `same frame toggle Servico ativo and unchanged Salvar servico keeps sheet open with active updated notice`() {
        val database = openInMemoryDb()
        val initialServices = listOf(
            ServiceEntity("s1", "Corte", 30, 3_500L, active = true),
            ServiceEntity("s2", "Barba", 20, 2_500L, active = true),
        )
        val initialPros = listOf(ProfessionalEntity("p1", "Rafael", active = true))
        val initialLinks = listOf(
            ProfessionalServiceEntity("p1", "s1"),
            ProfessionalServiceEntity("p1", "s2"),
        )
        runBlocking {
            database.dao().saveServices(initialServices)
            database.dao().saveProfessionals(initialPros)
            database.dao().saveProfessionalServices(initialLinks)
        }

        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        val releaseToggle = CompletableDeferred<Unit>()
        var servicesState by mutableStateOf(initialServices)
        var executeInvocations = 0

        mostrar {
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
                BarbeariaScreen(
                    db = database,
                    data = sampleData(
                        services = servicesState,
                        professionals = initialPros,
                        professionalServices = initialLinks,
                    ),
                    host = ScreenHost(
                        busy = busy,
                        execute = { block ->
                            executeInvocations += 1
                            runExecute {
                                releaseToggle.await()
                                block()
                            }
                        },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Corte", "Barba")
        clicar("Corte")
        mostra("Editar serviço", "Serviço ativo", "Salvar serviço")

        // Captura ambos os controles antes de qualquer settle() para simular dois toques no mesmo quadro.
        val toggleNode = clickableWithText("Serviço ativo")
        val saveNode = clickableWithText("Salvar serviço")

        invokeOnClickWithoutSettle(toggleNode)
        invokeOnClickWithoutSettle(saveNode)

        assertTrue("toggle deve marcar executionState.inFlight imediatamente", executionState.inFlight.get())
        assertTrue("toggle deve marcar executionState.busy imediatamente", executionState.busy)
        settle()

        releaseToggle.complete(Unit)
        awaitCondition("esperava toggle concluir e liberar executionState") {
            !executionState.busy && !executionState.inFlight.get()
        }
        assertEquals(1, executeInvocations)
        assertEquals(false, runBlocking { database.dao().service("s1")?.active })

        // Propaga o resultado do banco como o Flow do app faria e dá chance aos LaunchedEffects rodarem.
        servicesState = runBlocking { database.dao().allServices() }
        Snapshot.sendApplyNotifications()
        repeat(4) { settle() }

        mostra(
            "Editar serviço",
            "Serviço ativo",
            "Desativado para novos agendamentos. Os já marcados continuam valendo.",
            SERVICE_ACTIVE_UPDATED_MESSAGE,
        )
    }

    @Test(timeout = 30_000)
    fun `deactivate confirmation dialogs ignore clicks while executionState inFlight is true without mutating togglingId`() {
        val database = openInMemoryDb()
        val hourMs = 3_600_000L
        val halfHourMs = 1_800_000L
        val initialServices = listOf(
            ServiceEntity("s1", "Corte", 30, 3_500L, active = true),
            ServiceEntity("s2", "Barba", 20, 2_500L, active = true),
        )
        val initialPros = listOf(ProfessionalEntity("p1", "Rafael", active = true))
        val initialLinks = listOf(
            ProfessionalServiceEntity("p1", "s1"),
            ProfessionalServiceEntity("p1", "s2"),
        )
        val client = ClientEntity("c1", "Bruno Lima", "34991234567")
        val futureAppt = AppointmentEntity(
            "a1",
            "c1",
            "p1",
            "s1",
            fakeNow + hourMs,
            fakeNow + hourMs + halfHourMs,
            "CONFIRMED",
            3_500L,
        )
        runBlocking {
            database.dao().saveServices(initialServices)
            database.dao().saveProfessionals(initialPros)
            database.dao().saveProfessionalServices(initialLinks)
            database.dao().saveClient(client)
            database.dao().insertAppointment(futureAppt)
        }

        val executionState = OperationalExecutionState()
        val originToken = Any()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        var servicesState by mutableStateOf(initialServices)
        var professionalsState by mutableStateOf(initialPros)
        var executeInvocations = 0

        mostrar {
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
                BarbeariaScreen(
                    db = database,
                    data = sampleData(
                        services = servicesState,
                        professionals = professionalsState,
                        professionalServices = initialLinks,
                        clients = listOf(client),
                        appointments = listOf(futureAppt),
                    ),
                    host = ScreenHost(
                        busy = busy,
                        execute = { block ->
                            executeInvocations += 1
                            runExecute(block)
                        },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        // 1) Diálogo "Desativar serviço?"
        mostra("Serviços", "Corte")
        clicar("Corte")
        mostra("Editar serviço", "Serviço ativo")
        clicar("Serviço ativo")
        awaitCondition("esperava diálogo Desativar serviço?") {
            texts().any { it == "Desativar serviço?" } && !executionState.busy && !executionState.inFlight.get()
        }

        executeInvocations = 0
        executionState.inFlight.set(true)
        assertFalse("snapshot host.busy/executionState.busy deve seguir false neste cenário", executionState.busy)

        invokeOnClickDirectly(clickableWithText("Desativar"))
        mostra("Desativar serviço?", "Desativar", "Editar serviço")
        assertEquals(0, executeInvocations)
        assertEquals(true, runBlocking { database.dao().service("s1")?.active })

        // Se togglingId tivesse sido mutado antes da guarda, este erro seria recolhido para dentro da folha.
        executionState.deliverFeedback(Any(), SIMULATED_FAILURE_MESSAGE, FeedbackKind.ERROR)
        repeat(3) { settle() }
        naoMostra(SIMULATED_FAILURE_MESSAGE)
        assertEquals(SIMULATED_FAILURE_MESSAGE, executionState.claimFailure())

        // Controle positivo: liberando inFlight, "Desativar" fecha o diálogo e desativa o serviço.
        executionState.inFlight.set(false)
        clicar("Desativar")
        awaitCondition("esperava desativação do serviço após liberar inFlight") {
            !executionState.busy &&
                !executionState.inFlight.get() &&
                texts().none { it == "Desativar serviço?" } &&
                runBlocking { database.dao().service("s1")?.active == false }
        }
        assertEquals(1, executeInvocations)
        servicesState = runBlocking { database.dao().allServices() }
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Cancelar")
        awaitCondition("esperava folha de serviço fechar") { texts().none { it == "Editar serviço" } }

        // 2) Diálogo "Desativar profissional?"
        mostra("Equipe", "Rafael")
        clicar("Rafael")
        mostra("Aceita novas reservas")
        clicar("Aceita novas reservas")
        awaitCondition("esperava diálogo Desativar profissional?") {
            texts().any { it == "Desativar profissional?" } && !executionState.busy && !executionState.inFlight.get()
        }

        executeInvocations = 0
        executionState.inFlight.set(true)
        assertFalse(executionState.busy)

        invokeOnClickDirectly(clickableWithText("Desativar"))
        mostra("Desativar profissional?", "Desativar", "Aceita novas reservas")
        assertEquals(0, executeInvocations)
        assertEquals(true, runBlocking { database.dao().professional("p1")?.active })

        // Controle positivo: liberando inFlight, "Desativar" fecha o diálogo e pausa o profissional.
        executionState.inFlight.set(false)
        clicar("Desativar")
        awaitCondition("esperava pausa do profissional após liberar inFlight") {
            !executionState.busy &&
                !executionState.inFlight.get() &&
                texts().none { it == "Desativar profissional?" } &&
                runBlocking { database.dao().professional("p1")?.active == false }
        }
        assertEquals(1, executeInvocations)
        professionalsState = runBlocking { database.dao().allProfessionals() }
        Snapshot.sendApplyNotifications()
        settle()
    }

    @Test(timeout = 30_000)
    fun `discard confirmation dialogs ignore Sair sem salvar while executionState inFlight is true`() {
        val database = openInMemoryDb()
        val executionState = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = sampleData(),
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        // 1) Descarte na folha de edição de serviço.
        mostra("Serviços", "Corte")
        clicar("Corte")
        mostra("Editar serviço")
        setTextField("Nome do serviço", "Corte Editado")
        clicar("Cancelar")
        mostra("Sair sem salvar?", "Sair sem salvar")

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Sair sem salvar"))
        mostra("Sair sem salvar?", "Sair sem salvar", "Editar serviço")

        executionState.inFlight.set(false)
        clicar("Sair sem salvar")
        awaitCondition("esperava fechar folha de serviço após liberar inFlight") {
            texts().none { it == "Editar serviço" }
        }

        // 2) Descarte na folha de novo profissional.
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional")
        setTextField("Nome do profissional", "Lucas Silva")
        clicar("Cancelar")
        mostra("Sair sem salvar?", "Sair sem salvar")

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Sair sem salvar"))
        mostra("Sair sem salvar?", "Sair sem salvar", "Novo profissional")

        executionState.inFlight.set(false)
        clicar("Sair sem salvar")
        awaitCondition("esperava fechar folha de novo profissional após liberar inFlight") {
            texts().none { it == "Novo profissional" }
        }

        // 3) Descarte no detalhe do profissional.
        clicar("Rafael")
        mostra("Salvar nome")
        setTextField("Nome do profissional", "Rafael Alterado")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("Sair sem salvar?", "Sair sem salvar")

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Sair sem salvar"))
        mostra("Sair sem salvar?", "Sair sem salvar", "Salvar nome")

        executionState.inFlight.set(false)
        clicar("Sair sem salvar")
        awaitCondition("esperava fechar detalhe do profissional após liberar inFlight") {
            texts().none { it == "Salvar nome" }
        }
    }

    @Test(timeout = 30_000)
    fun `confirmation dialogs block confirm buttons during 1-frame executionState busy window`() {
        val database = openInMemoryDb()
        val hourMs = 3_600_000L
        val halfHourMs = 1_800_000L
        val initialServices = listOf(
            ServiceEntity("s1", "Corte", 30, 3_500L, active = true),
            ServiceEntity("s2", "Barba", 20, 2_500L, active = true),
        )
        val initialPros = listOf(ProfessionalEntity("p1", "Rafael", active = true))
        val initialLinks = listOf(
            ProfessionalServiceEntity("p1", "s1"),
            ProfessionalServiceEntity("p1", "s2"),
        )
        val client = ClientEntity("c1", "Bruno Lima", "34991234567")
        val futureAppt = AppointmentEntity(
            "a1",
            "c1",
            "p1",
            "s1",
            fakeNow + hourMs,
            fakeNow + hourMs + halfHourMs,
            "CONFIRMED",
            3_500L,
        )
        runBlocking {
            database.dao().saveServices(initialServices)
            database.dao().saveProfessionals(initialPros)
            database.dao().saveProfessionalServices(initialLinks)
            database.dao().saveClient(client)
            database.dao().insertAppointment(futureAppt)
        }

        val executionState = OperationalExecutionState()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        var executeInvocations = 0

        mostrar {
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(Any(), message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = sampleData(
                        services = initialServices,
                        professionals = initialPros,
                        professionalServices = initialLinks,
                        clients = listOf(client),
                        appointments = listOf(futureAppt),
                    ),
                    // Mantém host.busy = false propositalmente para isolar a janela de 1 quadro de executionState.busy.
                    host = ScreenHost(
                        busy = false,
                        execute = { block ->
                            executeInvocations += 1
                            runExecute(block)
                        },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        // 1) "Desativar serviço?"
        clicar("Corte")
        clicar("Serviço ativo")
        awaitCondition("esperava diálogo Desativar serviço?") {
            texts().any { it == "Desativar serviço?" } && !executionState.busy && !executionState.inFlight.get()
        }
        executeInvocations = 0
        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val deactivateServiceButton = clickableWithText("Desativar")
        assertFalse("Desativar serviço deve desabilitar com executionState.busy=true", deactivateServiceButton.isEnabled())
        invokeOnClickDirectly(deactivateServiceButton)
        mostra("Desativar serviço?", "Editar serviço")
        assertEquals(0, executeInvocations)

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Cancelar")
        naoMostra("Desativar serviço?")

        // 2) "Sair sem salvar?" na folha de serviço.
        setTextField("Nome do serviço", "Corte Alterado")
        clicar("Cancelar")
        mostra("Sair sem salvar?", "Sair sem salvar")
        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val discardButton = clickableWithText("Sair sem salvar")
        assertFalse("Sair sem salvar deve desabilitar com executionState.busy=true", discardButton.isEnabled())
        invokeOnClickDirectly(discardButton)
        mostra("Sair sem salvar?", "Editar serviço")

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Sair sem salvar")
        awaitCondition("esperava fechar folha de serviço após liberar executionState.busy") {
            texts().none { it == "Editar serviço" }
        }
    }

    @Test(timeout = 30_000)
    fun `Salvar nome does not scroll detail view or set error while executionState inFlight is true`() {
        val database = openInMemoryDb()
        val services = (1..10).map { idx ->
            ServiceEntity("s$idx", "Serviço $idx", 30, 3_500L + idx * 100L, active = true)
        }
        val pros = listOf(
            ProfessionalEntity("p1", "Rafael", active = true),
            ProfessionalEntity("p2", "Lucas", active = true),
        )
        val links = services.map { ProfessionalServiceEntity("p1", it.id) }
        val hours = listOf(
            WorkingHoursEntity("w1", "p1", dayOfWeek = 1, startMinute = 9 * 60, endMinute = 18 * 60),
            WorkingHoursEntity("w2", "p1", dayOfWeek = 2, startMinute = 9 * 60, endMinute = 18 * 60),
        )
        runBlocking {
            database.dao().saveServices(services)
            database.dao().saveProfessionals(pros)
            database.dao().saveProfessionalServices(links)
            hours.forEach { database.dao().saveWorkingHours(it) }
        }

        val executionState = OperationalExecutionState()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { testScope = it }
        var executeInvocations = 0

        mostrar {
            val runExecute = remember(scope, executionState) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = executionState::onBusyChange,
                    onFeedback = { message, kind -> executionState.deliverFeedback(Any(), message, kind) },
                    inFlight = executionState.inFlight,
                )
            }
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = sampleData(
                        services = services,
                        professionals = pros,
                        professionalServices = links,
                        workingHours = hours,
                    ),
                    // Mantém host.busy = false para isolar o retorno precoce via executionState.inFlight.
                    host = ScreenHost(
                        busy = false,
                        execute = { block ->
                            executeInvocations += 1
                            runExecute(block)
                        },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        fun verticalScrollNode(): SemanticsNode =
            allNodes().firstOrNull {
                it.config.contains(SemanticsActions.ScrollBy) &&
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: error("nenhuma coluna rolável vertical encontrada; textos=${texts()}")

        fun scrollValue(): Float =
            verticalScrollNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

        fun scrollToBottom(): Float {
            val node = verticalScrollNode()
            val axis = node.config[SemanticsProperties.VerticalScrollAxisRange]
            val delta = axis.maxValue() - axis.value()
            assertTrue("esperava folga vertical na tela de detalhe; maxValue=${axis.maxValue()}", axis.maxValue() > 0f)
            if (delta > 0f) {
                check(node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, delta)) {
                    "rolagem vertical recusada ($delta)"
                }
                settle()
            }
            return scrollValue()
        }

        clicar("Rafael")
        awaitCondition("esperava detalhe de Rafael aberto") {
            texts().any { it == "Salvar nome" } && texts().any { it == "Serviço 10" }
        }

        // 1) Nome válido + executionState.inFlight = true (host.busy = false): não rola nem preenche erro.
        val scrollBeforeBusy = scrollToBottom()
        assertTrue("esperava detailScroll rolado para baixo; scroll=$scrollBeforeBusy", scrollBeforeBusy > 0f)
        executeInvocations = 0
        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Salvar nome"))
        repeat(3) { settle() }

        assertEquals("isBarbeariaBusy deveria retornar cedo sem executar", 0, executeInvocations)
        assertEquals(
            "Salvar nome ocupado não pode rolar detailScroll",
            scrollBeforeBusy,
            scrollValue(),
            0.5f,
        )
        naoMostra(PROFESSIONAL_NAME_REQUIRED_MESSAGE, DUPLICATE_PROFESSIONAL_NAME_MESSAGE)

        // 2) Livre + nome vazio: continua exibindo erro e rolando de volta para o campo "nome".
        executionState.inFlight.set(false)
        setTextField("Nome do profissional", "")
        val scrollBeforeEmpty = scrollToBottom()
        assertTrue("esperava detailScroll rolado para baixo antes do erro de vazio", scrollBeforeEmpty > 0f)
        invokeOnClickDirectly(clickableWithText("Salvar nome"))
        awaitCondition("esperava erro de nome vazio e rolagem até o topo") {
            texts().any { it == PROFESSIONAL_NAME_REQUIRED_MESSAGE } && scrollValue() < scrollBeforeEmpty
        }

        // 3) Livre + nome duplicado: continua exibindo erro e rolando de volta para o campo "nome".
        setTextField("Nome do profissional", "Lucas")
        naoMostra(PROFESSIONAL_NAME_REQUIRED_MESSAGE)
        val scrollBeforeDup = scrollToBottom()
        assertTrue("esperava detailScroll rolado para baixo antes do erro de duplicado", scrollBeforeDup > 0f)
        invokeOnClickDirectly(clickableWithText("Salvar nome"))
        awaitCondition("esperava erro de nome duplicado e rolagem até o topo") {
            texts().any { it == DUPLICATE_PROFESSIONAL_NAME_MESSAGE } && scrollValue() < scrollBeforeDup
        }
        assertEquals(0, executeInvocations)
    }

    companion object {
        private const val PROFESSIONAL_NAME_REQUIRED_MESSAGE =
            "Informe o nome do profissional."
        private const val SERVICE_ACTIVE_UPDATED_MESSAGE =
            "Serviço atualizado. Agendamentos existentes foram preservados."
        private const val SIMULATED_FAILURE_MESSAGE = "Erro simulado de teste."
    }
}
