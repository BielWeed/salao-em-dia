package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.ui.shell.Destination
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Acessibilidade (`liveRegion` em estados de carregamento) e estabilidade de `remember`
 * sem staleness em `AgendaScreen`, `NovoAgendamentoScreen` e `RemarcarSheet` (lote 0.5.103).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class AgendaAgendamentoPerfA11y05103Test : ClientesTelaHarness() {
    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")

    @Before
    fun preparaRelogioAgenda() {
        agendaNowEpochMs = { agora }
    }

    @After
    fun restauraRelogioAgenda() {
        agendaNowEpochMs = System::currentTimeMillis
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

    @Test(timeout = 30_000)
    fun `agendaScreen em modo Dia e Semana expoe LiveRegionMode Polite em Carregando e null no vazio`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                appointmentsLoaded = false,
                workingHoursLoaded = true,
                timeBlocksLoaded = true,
            ),
        )
        mostrar {
            AgendaScreen(db = db, data = state, host = hostTela())
        }

        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )

        state = state.copy(appointmentsLoaded = true)
        settle()
        assertNull(
            nodeWithText("Nenhum agendamento neste dia.")
                .config.getOrNull(SemanticsProperties.LiveRegion),
        )

        clicar("Semana")
        state = state.copy(appointmentsLoaded = false)
        settle()
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )

        state = state.copy(appointmentsLoaded = true)
        settle()
        assertNull(
            nodeWithText("Nenhum agendamento nesta semana.")
                .config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test(timeout = 30_000)
    fun `novoAgendamentoScreen expoe LiveRegionMode Polite nos 4 Carregando e null nas dicas normais`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                clientsLoaded = false,
                servicesLoaded = false,
                professionalsLoaded = false,
                professionalServicesLoaded = true,
                workingHoursLoaded = true,
                timeBlocksLoaded = true,
                appointmentsLoaded = true,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostTela(),
                args = Destination.NovoAgendamento(date = "2026-12-20"),
                onBack = {},
            )
        }

        val loadingInitial = allNodes().filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Carregando…" }
        }
        assertEquals("esperava 3 Carregando… iniciais (clientes, serviços, profissionais)", 3, loadingInitial.size)
        loadingInitial.forEach { node ->
            assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
        }
        assertNull(
            nodeWithText("Escolha o serviço e o profissional para ver os horários livres.")
                .config.getOrNull(SemanticsProperties.LiveRegion),
        )

        state = state.copy(
            clientsLoaded = true,
            servicesLoaded = true,
            professionalsLoaded = true,
        )
        settle()
        naoMostra("Carregando…")
        assertNull(
            nodeWithText("Nenhum cliente cadastrado ainda.")
                .config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertNull(
            nodeWithText("Nenhum serviço ativo cadastrado. Cadastre em Salão.")
                .config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertNull(
            nodeWithText("Nenhum profissional ativo cadastrado. Cadastre em Salão.")
                .config.getOrNull(SemanticsProperties.LiveRegion),
        )

        state = state.copy(
            services = listOf(corte),
            professionals = listOf(ana),
            professionalServices = listOf(vinculoAnaCorte),
            workingHoursLoaded = false,
        )
        esperar("aguarda seleção automática de Ana e Corte para carregar horários") {
            texts().contains("Horários livres de Ana")
        }
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("Carregando…").config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test(timeout = 30_000)
    fun `novoAgendamentoScreen atualiza selecoes e validacoes sem staleness quando AppData muda`() {
        var state by mutableStateOf(
            appDataVazio().copy(
                clients = listOf(andre, bruno),
                services = listOf(corte),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                workingHours = emptyList(),
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostTela(),
                args = Destination.NovoAgendamento(
                    date = "2026-12-20",
                    time = "10:00",
                    professionalId = "p1",
                ),
                onBack = {},
            )
        }

        esperar("aguarda seleção automática de Ana e Corte") {
            texts().contains("Horários livres de Ana")
        }
        clicar("André Souza")
        mostra("André Souza", "Sem horários livres neste dia. Escolha outra data ou outro profissional.")
        assertTrue(desligado("Confirmar agendamento"))

        // Atualiza workingHours dinamicamente: selectedProfessionalHasHours deve acompanhar e liberar o horário.
        state = state.copy(
            workingHours = listOf(WorkingHoursEntity("wh1", "p1", 7, 9 * 60, 11 * 60)),
        )
        settle()
        naoMostra("Sem horários livres neste dia. Escolha outra data ou outro profissional.")
        clicar("10:00")
        assertFalse(desligado("Confirmar agendamento"))

        // Renomeia cliente, serviço e profissional em AppData: selectedClient, selectedService,
        // selectedActiveProfessional e selectedProfessional devem refletir imediatamente.
        state = state.copy(
            clients = listOf(andre.copy(name = "André Renomeado"), bruno),
            services = listOf(corte.copy(name = "Corte Premium")),
            professionals = listOf(ana.copy(name = "Ana Paula")),
        )
        settle()
        mostra("André Renomeado", "Corte Premium · 30 min · R$ 35", "Horários livres de Ana Paula")
        naoMostra("André Souza", "Horários livres de Ana")

        // Verifica anti-staleness de duplicateNewClient quando o cliente duplicado é renomeado.
        clicar("Trocar")
        clicar("Cadastrar novo cliente")
        mostra("Novo cliente")
        digitar("Nome do cliente", "Outro Cliente")
        digitar("Telefone", "34998112020")
        clicar("Salvar cliente")
        mostra("Já existe um cliente com esse telefone: André Renomeado.")

        state = state.copy(
            clients = listOf(andre.copy(name = "André Final"), bruno),
        )
        settle()
        mostra("Já existe um cliente com esse telefone: André Final.")
        naoMostra("Já existe um cliente com esse telefone: André Renomeado.")
        clicar("Cancelar")

        // Desativa profissional e serviço: seleções devem limpar sem estado obsoleto.
        state = state.copy(
            professionals = listOf(ana.copy(name = "Ana Paula", active = false)),
            services = listOf(corte.copy(name = "Corte Premium", active = false)),
        )
        settle()
        mostra(
            "Nenhum serviço ativo cadastrado. Cadastre em Salão.",
            "Nenhum profissional ativo cadastrado. Cadastre em Salão.",
        )
        naoMostra("Horários livres de Ana Paula")
    }

    @Test(timeout = 30_000)
    fun `remarcarSheet atualiza cliente servico profissional canReschedule e pendingNewClient sem staleness`() {
        val agendamento = AppointmentEntity(
            id = "a1",
            clientId = andre.id,
            professionalId = ana.id,
            serviceId = corte.id,
            startsAtEpochMs = at("10:00"),
            endsAtEpochMs = at("10:30"),
            status = "CONFIRMED",
        )
        var state by mutableStateOf(
            appDataVazio().copy(
                clients = listOf(andre, bruno),
                services = listOf(corte),
                professionals = listOf(ana),
                professionalServices = listOf(vinculoAnaCorte),
                workingHours = listOf(WorkingHoursEntity("wh1", "p1", 7, 9 * 60, 12 * 60)),
                appointments = listOf(agendamento),
            ),
        )
        mostrar {
            RemarcarSheet(
                db = db,
                data = state,
                host = hostTela(),
                appointmentId = "a1",
                onDismiss = {},
            )
        }

        mostra("André Souza", "Corte · Ana · R$ 35", "Hoje, 20 de dez · 10:00 às 10:30")
        assertFalse(desligado("Remarcar horário"))

        // Renomeia cliente, serviço e profissional em AppData.
        state = state.copy(
            clients = listOf(andre.copy(name = "André Atualizado"), bruno),
            services = listOf(corte.copy(name = "Corte Vip")),
            professionals = listOf(ana.copy(name = "Ana Beatriz")),
        )
        settle()
        mostra("André Atualizado", "Corte Vip · Ana Beatriz · R$ 35")
        naoMostra("André Souza", "Corte · Ana · R$ 35")

        // Desativa profissional e confere canReschedule atualizado.
        state = state.copy(
            professionals = listOf(ana.copy(name = "Ana Beatriz", active = false)),
        )
        settle()
        assertTrue(desligado("Remarcar horário"))
        mostra("Serviço ou profissional inativo — não é possível remarcar.")

        // Reativa profissional, desativa serviço e confere canReschedule atualizado.
        state = state.copy(
            professionals = listOf(ana.copy(name = "Ana Beatriz", active = true)),
            services = listOf(corte.copy(name = "Corte Vip", active = false)),
        )
        settle()
        assertTrue(desligado("Remarcar horário"))
        mostra("Serviço ou profissional inativo — não é possível remarcar.")

        // Reativa serviço e atualiza horário do agendamento em AppData.
        state = state.copy(
            services = listOf(corte.copy(name = "Corte Vip", active = true)),
            appointments = listOf(
                agendamento.copy(
                    startsAtEpochMs = at("11:00"),
                    endsAtEpochMs = at("11:30"),
                ),
            ),
        )
        settle()
        assertFalse(desligado("Remarcar horário"))
        mostra("Hoje, 20 de dez · 11:00 às 11:30")
        naoMostra("Serviço ou profissional inativo — não é possível remarcar.")

        // Abre Trocar cliente e confirma que pendingNewClient acompanha renomeação em AppData.
        clicar("Trocar cliente")
        clicar("Bruno Lima")
        mostra("Trocar cliente?", "Passar o horário de 20/12 às 10:00 de André Atualizado para Bruno Lima?")

        state = state.copy(
            clients = listOf(andre.copy(name = "André Atualizado"), bruno.copy(name = "Bruno Renomeado")),
        )
        settle()
        mostra("Passar o horário de 20/12 às 10:00 de André Atualizado para Bruno Renomeado?")
        naoMostra("Passar o horário de 20/12 às 10:00 de André Atualizado para Bruno Lima?")
    }
}
