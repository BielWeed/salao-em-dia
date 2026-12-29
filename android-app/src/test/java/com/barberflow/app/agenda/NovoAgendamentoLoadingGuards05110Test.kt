package com.barberflow.app.agenda

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.ClientesTelaHarness
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Guardas de carregamento em `NovoAgendamentoScreen` (lote `05110-novo-agendamento-loading`):
 * - `slotsDataLoaded` (`workingHoursLoaded && timeBlocksLoaded && appointmentsLoaded`) e
 *   `storeZoneLoaded` protegem `readySlot`, reconciliação do `args.time`, `canSave`, `TimeSlotGrid`,
 *   `EncaixeSlotControls` e `AgendaTimePickerDialog`;
 * - `clientsLoaded` protege `"Cadastrar novo cliente"`, `onRequestNewClient`, `"Salvar cliente"`,
 *   `"Salvar mesmo assim"` e `saveNewClient()`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class NovoAgendamentoLoadingGuards05110Test : ClientesTelaHarness() {
    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val bia = ProfessionalEntity("p2", "Bia", active = true)
    private val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val barba = ServiceEntity("s2", "Barba", 30, 2_500L, active = true)
    private val exclusiva = ServiceEntity("s3", "Exclusiva", 30, 4_000L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")
    private val vinculoAnaBarba = ProfessionalServiceEntity("p1", "s2")
    private val vinculoBiaCorte = ProfessionalServiceEntity("p2", "s1")
    private val vinculoBiaBarba = ProfessionalServiceEntity("p2", "s2")
    private val vinculoBiaExclusiva = ProfessionalServiceEntity("p2", "s3")
    private val expedienteDomingo = WorkingHoursEntity("wh1", "p1", 7, 9 * 60, 12 * 60)
    private val expedientesCompletos = listOf(
        WorkingHoursEntity("wh-p1-dom", "p1", 7, 9 * 60, 12 * 60),
        WorkingHoursEntity("wh-p1-seg", "p1", 1, 9 * 60, 12 * 60),
        WorkingHoursEntity("wh-p1-ter", "p1", 2, 9 * 60, 12 * 60),
        WorkingHoursEntity("wh-p2-dom", "p2", 7, 9 * 60, 12 * 60),
        WorkingHoursEntity("wh-p2-seg", "p2", 1, 9 * 60, 12 * 60),
        WorkingHoursEntity("wh-p2-ter", "p2", 2, 9 * 60, 12 * 60),
    )
    private val rioBranco: ZoneId = ZoneId.of("America/Rio_Branco")

    @Before
    fun preparaRelogioAgenda() {
        agendaNowEpochMs = { agora }
    }

    @After
    fun restauraRelogioAgenda() {
        agendaNowEpochMs = System::currentTimeMillis
    }

    private fun baseBookingData() = AppData(
        services = listOf(corte),
        professionals = listOf(ana),
        clients = listOf(andre),
        appointments = emptyList(),
        workingHours = listOf(expedienteDomingo),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        servicesLoaded = true,
        professionalsLoaded = true,
        clientsLoaded = true,
        appointmentsLoaded = true,
        workingHoursLoaded = true,
        timeBlocksLoaded = true,
        messagingBindingsLoaded = true,
        professionalServices = listOf(vinculoAnaCorte),
        professionalServicesLoaded = true,
    )

    private fun hostContandoExecucoes(execucoes: AtomicInteger) = ScreenHost(
        busy = false,
        execute = { bloco ->
            execucoes.incrementAndGet()
            escopoTela.launch { bloco() }
        },
        navigate = {},
        onOpenAppointment = {},
    )

    private fun invocarCliqueMesmoDesabilitado(label: String) {
        clickableWithText(label).config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun multiCatalogData() = baseBookingData().copy(
        services = listOf(corte, barba),
        professionals = listOf(ana, bia),
        professionalServices = listOf(
            vinculoAnaCorte,
            vinculoAnaBarba,
            vinculoBiaCorte,
            vinculoBiaBarba,
        ),
        workingHours = expedientesCompletos,
    )

    private fun atRioBranco(hhmm: String, day: String): Long =
        LocalDateTime.parse("${day}T$hhmm:00").atZone(rioBranco).toInstant().toEpochMilli()

    /**
     * Ocupa 10:00..10:30 no fuso fallback (`America/Sao_Paulo`, UTC-3) = 13:00Z..13:30Z.
     * Em `America/Rio_Branco` (UTC-5) o mesmo intervalo cai às 08:00..08:30, deixando 10:00 (15:00Z) livre.
     */
    private fun ocupadosNoFallbackSaoPaulo(): List<AppointmentEntity> =
        listOf("2026-12-20", "2026-12-21", "2026-12-22").flatMap { day ->
            listOf(ana.id, bia.id).map { profId ->
                AppointmentEntity(
                    id = "fb-$profId-$day",
                    clientId = andre.id,
                    professionalId = profId,
                    serviceId = corte.id,
                    startsAtEpochMs = at("10:00", day),
                    endsAtEpochMs = at("10:30", day),
                    status = "CONFIRMED",
                )
            }
        }

    private fun clicarOutraData() {
        for (attempt in 0 until 20) {
            val existing = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Outra data" } }
            }
            if (existing != null) {
                tocar(existing, "Outra data")
                return
            }
            val row = roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: error("faixa horizontal de dias não encontrada; textos: ${texts()}")
            val ok = row.config[SemanticsActions.ScrollBy].action!!.invoke(600f, 0f)
            if (!ok) break
            settle()
        }
        clicar("Outra data")
    }

    private fun awaitDatePickerDay(dayOfMonth: Int, year: Int): SemanticsNode {
        val dayRegex = Regex("(?<!\\d)$dayOfMonth(?!\\d)")
        val yearText = year.toString()
        fun find(): SemanticsNode? {
            val dialogRoot = roots().lastOrNull() ?: return null
            return dialogRoot.walk().firstOrNull { node ->
                if (!node.config.contains(SemanticsProperties.Selected) || !node.config.contains(SemanticsActions.OnClick)) {
                    return@firstOrNull false
                }
                val labels = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                labels.any { label -> yearText in label && dayRegex.containsMatchIn(label) }
            }
        }
        var found = find()
        var tries = 0
        while (found == null && tries++ < 40) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error("dia $dayOfMonth/$year não encontrado no DatePicker; textos: ${texts()}")
    }

    private fun selecionarDataNoDatePicker(dayOfMonth: Int, year: Int) {
        clicarOutraData()
        mostra("Selecione a data", "Selecionar")
        val dayNode = awaitDatePickerDay(dayOfMonth, year)
        tocar(dayNode, "$dayOfMonth/$year")
        clicar("Selecionar")
        naoMostra("Selecione a data")
    }

    private fun prepararSelecaoComArgsTime(
        initialState: () -> AppData,
        zoneLoadedState: (() -> Boolean)? = null,
        execucoes: AtomicInteger,
    ) {
        mostrar {
            if (zoneLoadedState != null) {
                CompositionLocalProvider(LocalStoreZoneLoaded provides zoneLoadedState()) {
                    NovoAgendamentoScreen(
                        db = db,
                        data = initialState(),
                        host = hostContandoExecucoes(execucoes),
                        args = Destination.NovoAgendamento(
                            date = "2026-12-20",
                            time = "10:00",
                            professionalId = "p1",
                        ),
                        onBack = {},
                    )
                }
            } else {
                NovoAgendamentoScreen(
                    db = db,
                    data = initialState(),
                    host = hostContandoExecucoes(execucoes),
                    args = Destination.NovoAgendamento(
                        date = "2026-12-20",
                        time = "10:00",
                        professionalId = "p1",
                    ),
                    onBack = {},
                )
            }
        }
        esperar("aguarda catálogo de serviços com Ana pré-selecionada") {
            texts().contains("Corte · 30 min · R$ 35") && texts().contains("Barba · 30 min · R$ 25")
        }
        clicar("André Souza")
        clicar("Corte · 30 min · R$ 35")
        mostra("Horários livres de Ana", "Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))
    }

    @Test(timeout = 30_000)
    fun `horarios parciais com appointmentsLoaded false preservam args time livre e habilitam ao carregar`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                workingHoursLoaded = true,
                timeBlocksLoaded = true,
                appointmentsLoaded = false,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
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

        mostra("Carregando…", "Falta escolher o horário")
        assertTrue("resumo não deve confirmar horário antes dos 3 fluxos", texts().none { "10:00 às 10:30" in it })
        assertTrue("Confirmar agendamento deve aguardar slotsReady", desligado("Confirmar agendamento"))
        assertTrue("Outro horário deve aguardar slotsReady", desligado("Outro horário"))

        invocarCliqueMesmoDesabilitado("Outro horário")
        naoMostra("Selecionar")
        invocarCliqueMesmoDesabilitado("Confirmar agendamento")
        assertEquals(0, execucoes.get())

        state = state.copy(appointmentsLoaded = true)
        settle()

        naoMostra("Carregando…", "Falta escolher o horário", "Selecionar")
        assertTrue("10:00 livre deve ser preservado ao concluir o carregamento", texts().any { "10:00 às 10:30" in it })
        assertFalse("Confirmar agendamento deve habilitar com 10:00 livre", desligado("Confirmar agendamento"))
        assertFalse("Outro horário deve habilitar com slotsReady", desligado("Outro horário"))
    }

    @Test(timeout = 30_000)
    fun `horarios parciais com appointmentsLoaded false limpam args time ocupado ao carregar`() {
        val execucoes = AtomicInteger()
        val ocupado10h = AppointmentEntity(
            id = "a1",
            clientId = andre.id,
            professionalId = ana.id,
            serviceId = corte.id,
            startsAtEpochMs = at("10:00"),
            endsAtEpochMs = at("10:30"),
            status = "CONFIRMED",
        )
        var state by mutableStateOf(
            baseBookingData().copy(
                workingHoursLoaded = true,
                timeBlocksLoaded = true,
                appointmentsLoaded = false,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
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

        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))
        assertTrue(desligado("Outro horário"))

        state = state.copy(
            appointments = listOf(ocupado10h),
            appointmentsLoaded = true,
        )
        settle()

        naoMostra("Carregando…")
        mostra("Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue("Confirmar agendamento deve permanecer desabilitado com 10:00 ocupado", desligado("Confirmar agendamento"))
        assertFalse("Outro horário deve habilitar após carregamento completo", desligado("Outro horário"))

        // Liberar o agendamento depois não ressuscita o 10:00: o lançamento inicial foi limpo na reconciliação.
        state = state.copy(appointments = emptyList())
        settle()
        mostra("Falta escolher o horário")
        assertTrue("10:00 já limpo não pode voltar selecionado sozinho", texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `horarios parciais com timeBlocksLoaded false preservam args time livre e limpam quando bloqueado`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                workingHoursLoaded = true,
                timeBlocksLoaded = false,
                appointmentsLoaded = true,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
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

        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))
        assertTrue(desligado("Outro horário"))

        state = state.copy(timeBlocksLoaded = true)
        settle()
        naoMostra("Carregando…", "Falta escolher o horário")
        assertTrue(texts().any { "10:00 às 10:30" in it })
        assertFalse(desligado("Confirmar agendamento"))
        assertFalse(desligado("Outro horário"))

        // Bloqueio chegando depois reconcilia e limpa o horário antes confirmado como livre.
        state = state.copy(
            timeBlocks = listOf(TimeBlockEntity("tb1", ana.id, at("10:00"), at("10:30"), "Almoço")),
        )
        settle()
        mostra("Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `storeZoneLoaded false mostra carregando trava botoes e dialog de encaixe e habilita ao virar true`() {
        val execucoes = AtomicInteger()
        val state = baseBookingData()
        var zoneLoaded by mutableStateOf(false)
        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides zoneLoaded) {
                NovoAgendamentoScreen(
                    db = db,
                    data = state,
                    host = hostContandoExecucoes(execucoes),
                    args = Destination.NovoAgendamento(
                        date = "2026-12-20",
                        time = "10:00",
                        professionalId = "p1",
                    ),
                    onBack = {},
                )
            }
        }

        esperar("aguarda seleção automática de Ana e Corte") {
            texts().contains("Horários livres de Ana")
        }
        clicar("André Souza")

        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue("Confirmar agendamento deve aguardar storeZoneLoaded", desligado("Confirmar agendamento"))
        assertTrue("Outro horário deve aguardar storeZoneLoaded", desligado("Outro horário"))

        invocarCliqueMesmoDesabilitado("Outro horário")
        naoMostra("Selecionar")
        invocarCliqueMesmoDesabilitado("Confirmar agendamento")
        assertEquals(0, execucoes.get())

        zoneLoaded = true
        settle()

        naoMostra("Carregando…", "Falta escolher o horário", "Selecionar")
        assertTrue(texts().any { "10:00 às 10:30" in it })
        assertFalse(desligado("Confirmar agendamento"))
        assertFalse(desligado("Outro horário"))

        clicar("Outro horário")
        mostra("Selecionar")

        // Se o fuso voltar a não carregado, o diálogo de encaixe não deve permanecer visível.
        zoneLoaded = false
        settle()
        naoMostra("Selecionar")
        mostra("Carregando…")
        assertTrue(desligado("Confirmar agendamento"))
        assertTrue(desligado("Outro horário"))
    }

    @Test(timeout = 30_000)
    fun `clientsLoaded false bloqueia novo cliente e salvar no dialogo e exibe duplicado ao voltar true`() {
        semear(clientes = listOf(andre))
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                clients = emptyList(),
                clientsLoaded = false,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
                args = Destination.NovoAgendamento(date = "2026-12-20"),
                onBack = {},
            )
        }

        mostra("Carregando…")
        naoMostra("Nenhum cliente cadastrado ainda.")
        assertTrue("Cadastrar novo cliente deve ficar desabilitado enquanto clientsLoaded = false", desligado("Cadastrar novo cliente"))

        invocarCliqueMesmoDesabilitado("Cadastrar novo cliente")
        naoMostra("Novo cliente", "Salvar cliente")
        assertEquals(0, execucoes.get())

        state = state.copy(
            clients = listOf(andre),
            clientsLoaded = true,
        )
        settle()
        assertFalse("Cadastrar novo cliente deve habilitar quando clientsLoaded = true", desligado("Cadastrar novo cliente"))

        clicar("Cadastrar novo cliente")
        mostra("Novo cliente", "Salvar cliente")
        digitar("Nome do cliente", "Outro Cliente")
        digitar("Telefone", "34998112020")
        assertFalse(desligado("Salvar cliente"))

        // Volta clientsLoaded = false com o diálogo já aberto: Salvar cliente desabilita e não grava duplicado.
        state = state.copy(
            clients = emptyList(),
            clientsLoaded = false,
        )
        settle()
        assertTrue("Salvar cliente deve ficar desabilitado enquanto clientsLoaded = false", desligado("Salvar cliente"))
        invocarCliqueMesmoDesabilitado("Salvar cliente")
        assertEquals(0, execucoes.get())
        naoMostra("Já existe um cliente com esse telefone: André Souza.")
        assertEquals(1, clientesDoBanco().size)

        // Volta clientsLoaded = true com a lista real: reabilita e detecta telefone duplicado.
        state = state.copy(
            clients = listOf(andre),
            clientsLoaded = true,
        )
        settle()
        assertFalse(desligado("Salvar cliente"))
        clicar("Salvar cliente")
        mostra("Já existe um cliente com esse telefone: André Souza.", "Salvar mesmo assim")
        assertEquals(0, execucoes.get())
        assertEquals(1, clientesDoBanco().size)

        // Com aviso de duplicado já exibido, se clientsLoaded voltar a false, Salvar mesmo assim também trava.
        state = state.copy(clientsLoaded = false)
        settle()
        assertTrue("Salvar mesmo assim deve ficar desabilitado enquanto clientsLoaded = false", desligado("Salvar mesmo assim"))
        invocarCliqueMesmoDesabilitado("Salvar mesmo assim")
        assertEquals(0, execucoes.get())
        assertEquals(1, clientesDoBanco().size)
    }

    @Test(timeout = 30_000)
    fun `workingHoursLoaded false preserva args time ao trocar servico do mesmo profissional e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )
        prepararSelecaoComArgsTime(initialState = { state }, execucoes = execucoes)

        clicar("Barba · 30 min · R$ 25")
        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(
            workingHours = expedientesCompletos,
            workingHoursLoaded = true,
        )
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 25")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `workingHoursLoaded false preserva args time ao trocar profissional e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )
        prepararSelecaoComArgsTime(initialState = { state }, execucoes = execucoes)

        clicar("Bia")
        mostra("Horários livres de Bia", "Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(
            workingHours = expedientesCompletos,
            workingHoursLoaded = true,
        )
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `workingHoursLoaded false preserva args time ao trocar dia na faixa e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )
        prepararSelecaoComArgsTime(initialState = { state }, execucoes = execucoes)

        clicar("Amanhã")
        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(
            workingHours = expedientesCompletos,
            workingHoursLoaded = true,
        )
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Amanhã, 21 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `workingHoursLoaded false preserva args time ao trocar dia no AgendaDatePickerDialog e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )
        prepararSelecaoComArgsTime(initialState = { state }, execucoes = execucoes)

        selecionarDataNoDatePicker(dayOfMonth = 22, year = 2026)
        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(
            workingHours = expedientesCompletos,
            workingHoursLoaded = true,
        )
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Ter, 22 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `workingHoursLoaded false limpa args time ocupado ao carregar apos os 4 cliques manuais`() {
        val execucoes = AtomicInteger()
        val ocupadoBiaTerca = AppointmentEntity(
            id = "a-bia-ter",
            clientId = andre.id,
            professionalId = bia.id,
            serviceId = barba.id,
            startsAtEpochMs = at("10:00", "2026-12-22"),
            endsAtEpochMs = at("10:30", "2026-12-22"),
            status = "CONFIRMED",
        )
        var state by mutableStateOf(
            multiCatalogData().copy(
                workingHours = emptyList(),
                workingHoursLoaded = false,
            ),
        )
        prepararSelecaoComArgsTime(initialState = { state }, execucoes = execucoes)

        clicar("Barba · 30 min · R$ 25")
        clicar("Bia")
        clicar("Amanhã")
        selecionarDataNoDatePicker(dayOfMonth = 22, year = 2026)
        mostra("Horários livres de Bia", "Carregando…", "Falta escolher o horário")

        state = state.copy(
            workingHours = expedientesCompletos,
            appointments = listOf(ocupadoBiaTerca),
            workingHoursLoaded = true,
        )
        settle()

        naoMostra("Carregando…")
        mostra("Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))
        assertFalse(desligado("Outro horário"))

        // Liberar o agendamento depois não ressuscita o 10:00 limpo na reconciliação.
        state = state.copy(appointments = emptyList())
        settle()
        mostra("Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `storeZoneLoaded false preserva args time ao trocar servico do mesmo profissional e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                appointments = ocupadosNoFallbackSaoPaulo(),
            ),
        )
        var zoneLoaded by mutableStateOf(false)
        prepararSelecaoComArgsTime(
            initialState = { state },
            zoneLoadedState = { zoneLoaded },
            execucoes = execucoes,
        )

        clicar("Barba · 30 min · R$ 25")
        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(zone = rioBranco)
        zoneLoaded = true
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 25")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `storeZoneLoaded false preserva args time ao trocar profissional e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                appointments = ocupadosNoFallbackSaoPaulo(),
            ),
        )
        var zoneLoaded by mutableStateOf(false)
        prepararSelecaoComArgsTime(
            initialState = { state },
            zoneLoadedState = { zoneLoaded },
            execucoes = execucoes,
        )

        clicar("Bia")
        mostra("Horários livres de Bia", "Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(zone = rioBranco)
        zoneLoaded = true
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `storeZoneLoaded false preserva args time ao trocar dia na faixa e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                appointments = ocupadosNoFallbackSaoPaulo(),
            ),
        )
        var zoneLoaded by mutableStateOf(false)
        prepararSelecaoComArgsTime(
            initialState = { state },
            zoneLoadedState = { zoneLoaded },
            execucoes = execucoes,
        )

        mostra("Carregando…", "Falta escolher o horário")
        naoMostra("Hoje", "Amanhã", "Outra data")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(zone = rioBranco)
        zoneLoaded = true
        settle()

        clicar("Amanhã")
        settle()

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Amanhã, 21 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `storeZoneLoaded false preserva args time ao trocar dia no AgendaDatePickerDialog e mantem se livre`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            multiCatalogData().copy(
                appointments = ocupadosNoFallbackSaoPaulo(),
            ),
        )
        var zoneLoaded by mutableStateOf(false)
        prepararSelecaoComArgsTime(
            initialState = { state },
            zoneLoadedState = { zoneLoaded },
            execucoes = execucoes,
        )

        mostra("Carregando…", "Falta escolher o horário")
        naoMostra("Hoje", "Amanhã", "Outra data")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(zone = rioBranco)
        zoneLoaded = true
        settle()

        selecionarDataNoDatePicker(dayOfMonth = 22, year = 2026)

        naoMostra("Carregando…", "Falta escolher o horário")
        mostra("Ter, 22 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `storeZoneLoaded false limpa args time ocupado no fuso real ao virar true`() {
        val execucoes = AtomicInteger()
        val ocupadoNoFusoReal = AppointmentEntity(
            id = "a-bia-rb",
            clientId = andre.id,
            professionalId = bia.id,
            serviceId = barba.id,
            startsAtEpochMs = atRioBranco("10:00", "2026-12-22"),
            endsAtEpochMs = atRioBranco("10:30", "2026-12-22"),
            status = "CONFIRMED",
        )
        var state by mutableStateOf(
            multiCatalogData().copy(
                appointments = listOf(ocupadoNoFusoReal),
            ),
        )
        var zoneLoaded by mutableStateOf(false)
        prepararSelecaoComArgsTime(
            initialState = { state },
            zoneLoadedState = { zoneLoaded },
            execucoes = execucoes,
        )

        clicar("Barba · 30 min · R$ 25")
        clicar("Bia")
        mostra("Horários livres de Bia", "Carregando…", "Falta escolher o horário")
        naoMostra("Hoje", "Amanhã", "Outra data")
        assertTrue(desligado("Confirmar agendamento"))

        state = state.copy(zone = rioBranco)
        zoneLoaded = true
        settle()

        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 25")
        clicar("Amanhã")
        selecionarDataNoDatePicker(dayOfMonth = 22, year = 2026)

        naoMostra("Carregando…")
        mostra("Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))
        assertFalse(desligado("Outro horário"))

        // Liberar o agendamento depois não ressuscita o 10:00 limpo na reconciliação.
        state = state.copy(appointments = emptyList())
        settle()
        mostra("Falta escolher o horário")
        assertTrue(texts().none { "10:00 às 10:30" in it })
        assertTrue(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `trocar para servico sem profissional atual limpa horario imediatamente mesmo com slotsReady false`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                services = listOf(corte, exclusiva),
                professionals = listOf(ana, bia),
                professionalServices = listOf(vinculoAnaCorte, vinculoBiaExclusiva),
                workingHours = expedientesCompletos,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
                args = Destination.NovoAgendamento(date = "2026-12-20"),
                onBack = {},
            )
        }

        esperar("aguarda serviços visíveis sem profissional pré-selecionado") {
            texts().contains("Corte · 30 min · R$ 35") && texts().contains("Exclusiva · 30 min · R$ 40")
        }
        clicar("André Souza")
        clicar("Corte · 30 min · R$ 35")
        mostra("Horários livres de Ana")
        clicar("10:00")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))

        state = state.copy(workingHoursLoaded = false)
        settle()
        mostra("Carregando…", "Falta escolher o horário")
        assertTrue(desligado("Confirmar agendamento"))

        // Exclusiva pertence apenas a Bia (professionalChanged == true): limpa 10:00 imediatamente mesmo com slotsReady = false.
        clicar("Exclusiva · 30 min · R$ 40")
        mostra("Horários livres de Bia", "Carregando…", "Falta escolher o horário")

        state = state.copy(workingHoursLoaded = true)
        settle()

        naoMostra("Carregando…")
        mostra("Falta escolher o horário")
        assertTrue(
            "troca implícita de profissional deve limpar 10:00 imediatamente mesmo com slotsReady = false",
            texts().none { "10:00 às 10:30" in it },
        )
        assertTrue(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }
}
