package com.barberflow.app.agenda

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.ClientesTelaHarness
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regressoes dos guardas de carregamento da 0.5.113 em `RemarcarSheet`,
 * `TrocarClienteStep` e `TrocarClienteConfirmDialog`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class RemarcarTrocarClienteGuards05113Test : ClientesTelaHarness() {
    private val testDate = LocalDate.of(2026, 12, 20)
    private val clienteAndre = ClientEntity("c-andre", "André Souza", "34991112222")
    private val clienteAlvaro = ClientEntity("c-alvaro", "Álvaro Costa", "34993334444")
    private val profAna = ProfessionalEntity("p1", "Ana", active = true)
    private val servCorte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")

    @Before
    fun fixaRelogio() {
        agendaNowEpochMs = { agora }
    }

    @After
    fun restauraRelogio() {
        agendaNowEpochMs = System::currentTimeMillis
    }

    private fun countingHost(counter: AtomicInteger): ScreenHost = ScreenHost(
        busy = false,
        execute = { _ -> counter.incrementAndGet() },
        navigate = {},
        onOpenAppointment = {},
    )

    private fun loadedAppointmentData(
        clients: List<ClientEntity> = listOf(clienteAndre, clienteAlvaro),
    ): Pair<AppData, AppointmentEntity> {
        val appointment = AppointmentEntity(
            id = "a1",
            clientId = clienteAndre.id,
            professionalId = profAna.id,
            serviceId = servCorte.id,
            startsAtEpochMs = at("11:00"),
            endsAtEpochMs = at("11:30"),
            status = "CONFIRMED",
        )
        val hours = WorkingHoursEntity(
            id = "wh-1",
            professionalId = profAna.id,
            dayOfWeek = testDate.dayOfWeek.value,
            startMinute = 9 * 60,
            endMinute = 18 * 60,
        )
        val data = AppData(
            services = listOf(servCorte),
            professionals = listOf(profAna),
            clients = clients,
            appointments = listOf(appointment),
            workingHours = listOf(hours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(vinculoAnaCorte),
        )
        return data to appointment
    }

    private fun forceClickExpectingNoEffect(node: SemanticsNode, label: String) {
        assertFalse("esperava '$label' desabilitado", node.isEnabled())
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun searchField(): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            // Sem exigir SetText: quando desabilitado o campo remove essa ação.
            node.config.getOrNull(SemanticsProperties.ContentDescription)
                .orEmpty()
                .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; tem: ${texts()}")

    private fun setSearchQuery(value: String) {
        val field = searchField()
        check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "o campo de busca recusou '$value'"
        }
        settle()
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet nao monta nem fecha enquanto appointmentsLoaded for falso`() {
        val (base, appointment) = loadedAppointmentData()
        val executeCalls = AtomicInteger()
        var dismissCount = 0
        var sheetParamLoaded by mutableStateOf(false)
        var dataState by mutableStateOf(base)

        mostrar {
            RemarcarSheet(
                db = db,
                data = dataState,
                host = countingHost(executeCalls),
                appointmentId = appointment.id,
                onDismiss = { dismissCount += 1 },
                appointmentsLoaded = sheetParamLoaded,
            )
        }

        assertEquals(0, dismissCount)
        assertEquals(1, roots().size)
        naoMostra("Confirmado", "Remarcar horário", "Trocar cliente", "Cancelar agendamento")

        // appointment ausente com data.appointmentsLoaded = false tambem nao fecha a folha.
        sheetParamLoaded = true
        dataState = base.copy(appointments = emptyList(), appointmentsLoaded = false)
        settle()
        assertEquals(0, dismissCount)
        assertEquals(1, roots().size)

        // Quando tudo carrega, a folha monta normalmente.
        dataState = base
        settle()
        assertEquals(0, dismissCount)
        mostra("Confirmado", "Remarcar horário")
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet RESCHEDULE guarda slots encaixe e confirmar sem apagar escolha ao recarregar`() {
        val (base, appointment) = loadedAppointmentData()
        val executeCalls = AtomicInteger()
        var storeZoneLoaded by mutableStateOf(true)
        var dataState by mutableStateOf(base)

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                RemarcarSheet(
                    db = db,
                    data = dataState,
                    host = countingHost(executeCalls),
                    appointmentId = appointment.id,
                    onDismiss = {},
                )
            }
        }

        clicar("Remarcar horário")
        mostra("Confirmar novo horário", "10:00")
        clicar("10:00")
        assertTrue(clickableWithText("Confirmar novo horário").isEnabled())

        val unloadedStates: List<Pair<String, () -> Unit>> = listOf(
            "storeZoneLoaded=false" to {
                storeZoneLoaded = false
                dataState = base
            },
            "workingHoursLoaded=false" to {
                storeZoneLoaded = true
                dataState = base.copy(workingHoursLoaded = false, workingHours = emptyList())
            },
            "timeBlocksLoaded=false" to {
                storeZoneLoaded = true
                dataState = base.copy(timeBlocksLoaded = false)
            },
            "appointmentsLoaded=false" to {
                storeZoneLoaded = true
                dataState = base.copy(appointmentsLoaded = false)
            },
            "clientsLoaded=false" to {
                storeZoneLoaded = true
                dataState = base.copy(clientsLoaded = false, clients = emptyList())
            },
        )

        for ((label, applyState) in unloadedStates) {
            applyState()
            settle()
            mostra("Carregando…", "Confirmar novo horário")
            naoMostra("Sem horários livres neste dia. Escolha outra data.", "10:00")
            assertFalse("[$label] 'Outro horário' deve ficar desabilitado", clickableWithText("Outro horário").isEnabled())
            forceClickExpectingNoEffect(clickableWithText("Confirmar novo horário"), "$label Confirmar novo horário")
            assertEquals("[$label] clique semantico nao pode executar", 0, executeCalls.get())
            assertTrue("[$label] 'Voltar' deve continuar livre", nodeWithDescription("Voltar").isEnabled())
        }

        // Ao terminar o carregamento, a escolha "10:00" continua selecionada e o botao volta a habilitar.
        storeZoneLoaded = true
        dataState = base
        settle()
        naoMostra("Carregando…")
        mostra("10:00")
        assertTrue(clickableWithText("Outro horário").isEnabled())
        assertTrue(
            "escolha '10:00' nao pode ter sido apagada durante carregamento",
            clickableWithText("Confirmar novo horário").isEnabled(),
        )
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet SUMMARY e confirmCancel guardam fuso e dados mantendo Voltar livre`() {
        val (base, appointment) = loadedAppointmentData()
        val executeCalls = AtomicInteger()
        var storeZoneLoaded by mutableStateOf(false)
        var dataState by mutableStateOf(base)
        val expectedSummaryDate = "${formatFriendlyDate(testDate, testDate)} · 11:00 às 11:30"

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                RemarcarSheet(
                    db = db,
                    data = dataState,
                    host = countingHost(executeCalls),
                    appointmentId = appointment.id,
                    onDismiss = {},
                )
            }
        }

        mostra("Confirmado", "Carregando…")
        naoMostra(expectedSummaryDate)

        storeZoneLoaded = true
        dataState = base.copy(clientsLoaded = false, clients = emptyList())
        settle()
        mostra("Carregando…")
        naoMostra(
            "Cliente não encontrado — não é possível remarcar.",
            "Serviço, profissional ou cliente indisponível — não é possível remarcar.",
        )
        assertFalse(clickableWithText("Remarcar horário").isEnabled())

        dataState = base
        settle()
        mostra(expectedSummaryDate)
        assertTrue(clickableWithText("Remarcar horário").isEnabled())

        clicar("Cancelar agendamento")
        mostra("Cancelar este agendamento?", "O horário será liberado na agenda.")
        assertTrue(clickableWithText("Confirmar cancelamento").isEnabled())

        storeZoneLoaded = false
        settle()
        mostra("Carregando…")
        naoMostra("O horário será liberado na agenda.")
        forceClickExpectingNoEffect(clickableWithText("Confirmar cancelamento"), "Confirmar cancelamento sem fuso")
        assertEquals(0, executeCalls.get())
        assertTrue(clickableWithText("Voltar").isEnabled())

        storeZoneLoaded = true
        dataState = base.copy(appointmentsLoaded = false)
        settle()
        mostra("Carregando…")
        naoMostra("O horário será liberado na agenda.")
        forceClickExpectingNoEffect(clickableWithText("Confirmar cancelamento"), "Confirmar cancelamento sem appointments")
        assertEquals(0, executeCalls.get())
        assertTrue(clickableWithText("Voltar").isEnabled())

        dataState = base
        settle()
        mostra("O horário será liberado na agenda.")
        assertTrue(clickableWithText("Confirmar cancelamento").isEnabled())
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet TrocarCliente preserva busca e cliente pendente e guarda confirmacao`() {
        val extras = (1..8).map { index ->
            val label = index.toString().padStart(2, '0')
            ClientEntity("c-extra-$label", "Cliente $label", "349920000$label")
        }
        val (base, appointment) = loadedAppointmentData(clients = listOf(clienteAndre, clienteAlvaro) + extras)
        val executeCalls = AtomicInteger()
        var storeZoneLoaded by mutableStateOf(true)
        var dataState by mutableStateOf(base)
        val confirmMessage = "Passar o horário de 20/12 às 11:00 de André Souza para Álvaro Costa?"

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                RemarcarSheet(
                    db = db,
                    data = dataState,
                    host = countingHost(executeCalls),
                    appointmentId = appointment.id,
                    onDismiss = {},
                )
            }
        }

        clicar("Trocar cliente")
        setSearchQuery("alvaro")
        clicar("Álvaro Costa")
        mostra("Trocar cliente?", confirmMessage)
        assertTrue(clickableWithText("Passar horário").isEnabled())

        // Sem storeZoneLoaded o dialogo mostra "Carregando…", bloqueia "Passar horário" e mantem "Cancelar" livre.
        storeZoneLoaded = false
        settle()
        mostra("Trocar cliente?", "Carregando…")
        naoMostra(confirmMessage)
        forceClickExpectingNoEffect(clickableWithText("Passar horário"), "Passar horário sem fuso")
        assertEquals(0, executeCalls.get())
        assertTrue(clickableWithText("Cancelar").isEnabled())

        // Sem appointmentsLoaded o mesmo guarda vale.
        storeZoneLoaded = true
        dataState = base.copy(appointmentsLoaded = false)
        settle()
        mostra("Trocar cliente?", "Carregando…")
        naoMostra(confirmMessage)
        forceClickExpectingNoEffect(clickableWithText("Passar horário"), "Passar horário sem appointments")
        assertEquals(0, executeCalls.get())
        assertTrue(clickableWithText("Cancelar").isEnabled())

        // Sem clientsLoaded a lista mostra "Carregando…" (sem falso vazio) e preserva pendingNewClientId/busca.
        dataState = base.copy(clientsLoaded = false, clients = emptyList())
        settle()
        mostra("Carregando…")
        naoMostra("Nenhum cliente cadastrado ainda.")

        dataState = base
        settle()
        mostra("Trocar cliente?", confirmMessage)
        assertTrue(clickableWithText("Passar horário").isEnabled())

        clicar("Cancelar")
        assertEquals(
            "busca nao pode ter sido apagada durante carregamento",
            "alvaro",
            searchField().config.getOrNull(SemanticsProperties.EditableText)?.text,
        )

        // Sem messagingBindingsLoaded a selecao e busca ficam bloqueadas, mantendo Voltar livre.
        dataState = base.copy(messagingBindingsLoaded = false)
        settle()
        mostra("Carregando…")
        assertFalse(searchField().isEnabled())
        forceClickExpectingNoEffect(clickableWithText("Álvaro Costa"), "Álvaro Costa sem bindings")
        naoMostra("Trocar cliente?")
        assertTrue(nodeWithDescription("Voltar").isEnabled())
    }

    @Test(timeout = 30_000)
    fun `TrocarClienteStep com clientsLoaded false mostra Carregando sem falso vazio e desabilita selecao`() {
        val extras = (1..8).map { index ->
            val label = index.toString().padStart(2, '0')
            ClientEntity("c-extra-$label", "Cliente $label", "349920000$label")
        }
        var clients by mutableStateOf<List<ClientEntity>>(emptyList())
        var searchQuery by mutableStateOf("")
        var clientsLoaded by mutableStateOf(false)
        var selectedCount = 0

        mostrar {
            TrocarClienteStep(
                clients = clients,
                currentClientId = clienteAndre.id,
                currentClientName = clienteAndre.name,
                serviceName = servCorte.name,
                professionalName = profAna.name,
                searchQuery = searchQuery,
                errorMessage = null,
                enabled = true,
                onSearchChange = { searchQuery = it },
                onSelectClient = { selectedCount += 1 },
                onBack = {},
                clientsLoaded = clientsLoaded,
            )
        }

        // Lista vazia carregando: sem "Nenhum cliente cadastrado ainda.".
        mostra("Carregando…")
        naoMostra("Nenhum cliente cadastrado ainda.")
        assertTrue(nodeWithDescription("Voltar").isEnabled())

        // Apenas cliente atual carregando: sem aviso "Cadastre outro cliente...".
        clients = listOf(clienteAndre)
        settle()
        mostra("Carregando…")
        naoMostra("Cadastre outro cliente na aba Clientes para poder trocar.")

        // Lista com outro cliente carregando: mostra "Carregando…" e bloqueia selecao.
        clients = listOf(clienteAndre, clienteAlvaro)
        settle()
        mostra("Carregando…")
        forceClickExpectingNoEffect(clickableWithText("Álvaro Costa"), "Álvaro Costa carregando")
        assertEquals(0, selectedCount)
        assertTrue(nodeWithDescription("Voltar").isEnabled())

        // Busca sem resultado carregando: sem "Nenhum cliente encontrado..." e campo desabilitado.
        clients = listOf(clienteAndre, clienteAlvaro) + extras
        searchQuery = "zzz"
        settle()
        mostra("Carregando…")
        naoMostra("Nenhum cliente encontrado para \"zzz\".")
        assertFalse(searchField().isEnabled())

        // Apos carregar, selecao volta a funcionar normalmente.
        clients = listOf(clienteAndre, clienteAlvaro)
        searchQuery = ""
        clientsLoaded = true
        settle()
        naoMostra("Carregando…")
        clicar("Álvaro Costa")
        assertEquals(1, selectedCount)
    }

    @Test(timeout = 30_000)
    fun `TrocarClienteConfirmDialog com LocalStoreZoneLoaded false mostra Carregando e mantem Cancelar livre`() {
        var storeZoneLoaded by mutableStateOf(false)
        var confirmCount = 0
        var dismissCount = 0
        val confirmMessage = "Passar o horário de 20/12 às 11:00 de André Souza para Álvaro Costa?"

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides storeZoneLoaded) {
                TrocarClienteConfirmDialog(
                    startsAtEpochMs = at("11:00"),
                    zone = zone,
                    currentClientName = clienteAndre.name,
                    newClientName = clienteAlvaro.name,
                    enabled = true,
                    onConfirm = { confirmCount += 1 },
                    onDismiss = { dismissCount += 1 },
                    nowEpochMs = agora,
                )
            }
        }

        mostra("Trocar cliente?", "Carregando…")
        naoMostra(confirmMessage)
        forceClickExpectingNoEffect(clickableWithText("Passar horário"), "Passar horário sem fuso")
        assertEquals(0, confirmCount)
        clicar("Cancelar")
        assertEquals(1, dismissCount)

        storeZoneLoaded = true
        settle()
        naoMostra("Carregando…")
        mostra(confirmMessage)
        clicar("Passar horário")
        assertEquals(1, confirmCount)
    }
}
