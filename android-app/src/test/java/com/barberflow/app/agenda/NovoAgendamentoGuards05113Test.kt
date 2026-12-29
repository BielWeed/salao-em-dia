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
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Guardas cirúrgicas de `professionalServicesLoaded` (#3a) e `storeZoneLoaded` (#3b)
 * em `NovoAgendamentoScreen` (lote `05113-novo-agendamento-guards`).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class NovoAgendamentoGuards05113Test : ClientesTelaHarness() {
    private val ana = ProfessionalEntity("p1", "Ana", active = true)
    private val bia = ProfessionalEntity("p2", "Bia", active = true)
    private val corte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val barba = ServiceEntity("s2", "Barba", 30, 2_500L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")
    private val vinculoAnaBarba = ProfessionalServiceEntity("p1", "s2")
    private val vinculoBiaCorte = ProfessionalServiceEntity("p2", "s1")
    private val vinculoBiaBarba = ProfessionalServiceEntity("p2", "s2")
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
        workingHours = expedientesCompletos,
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

    @Test(timeout = 30_000)
    fun `professionalServicesLoaded false com args professionalId mostra carregando na secao servico`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                professionalServices = emptyList(),
                professionalServicesLoaded = false,
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
                args = Destination.NovoAgendamento(date = "2026-12-20", professionalId = "p1"),
                onBack = {},
            )
        }

        mostra("Carregando…")
        naoMostra(
            "Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.",
            "Corte · 30 min · R$ 35",
        )

        // Quando os vínculos terminam de carregar vazios, o aviso real de lista vazia aparece.
        state = state.copy(professionalServicesLoaded = true)
        settle()
        naoMostra("Carregando…")
        mostra("Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.")

        // Quando o vínculo chega depois, o chip do serviço substitui o aviso.
        state = state.copy(professionalServices = listOf(vinculoAnaCorte))
        settle()
        mostra("Corte · 30 min · R$ 35")
        naoMostra("Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.")
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `serviceId selecionado com filterByProfessional false e professionalServicesLoaded false mostra carregando e nao limpa profissional nem horario`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                services = listOf(corte, barba),
                professionals = listOf(ana, bia),
                // Apenas Ana faz Corte (auto-seleciona Ana com filterByProfessional = false); ambas fazem Barba.
                professionalServices = listOf(vinculoAnaCorte, vinculoAnaBarba, vinculoBiaBarba),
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

        esperar("aguarda catálogo de serviços carregado") {
            texts().contains("Corte · 30 min · R$ 35") && texts().contains("Barba · 30 min · R$ 25")
        }
        clicar("André Souza")
        clicar("Corte · 30 min · R$ 35")
        mostra("Horários livres de Ana")
        clicar("10:00")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))

        state = state.copy(
            professionalServices = emptyList(),
            professionalServicesLoaded = false,
        )
        settle()

        mostra("Carregando…")
        naoMostra("Ninguém da equipe faz este serviço. Ajuste em Salão › Serviços.")

        // Trocar para Barba enquanto os vínculos não carregaram não pode apagar Ana nem o horário 10:00.
        clicar("Barba · 30 min · R$ 25")
        mostra("Carregando…")
        naoMostra("Ninguém da equipe faz este serviço. Ajuste em Salão › Serviços.")

        state = state.copy(
            professionalServices = listOf(vinculoAnaCorte, vinculoAnaBarba, vinculoBiaBarba),
            professionalServicesLoaded = true,
        )
        settle()

        naoMostra("Carregando…")
        mostra("Horários livres de Ana", "Hoje, 20 de dez · 10:00 às 10:30 · R$ 25")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `filterByProfessional true com professionalServicesLoaded false preserva serviceId e horario ao clicar em outro profissional`() {
        val execucoes = AtomicInteger()
        var state by mutableStateOf(
            baseBookingData().copy(
                services = listOf(corte, barba),
                professionals = listOf(ana, bia),
                professionalServices = listOf(
                    vinculoAnaCorte,
                    vinculoAnaBarba,
                    vinculoBiaCorte,
                    vinculoBiaBarba,
                ),
            ),
        )
        mostrar {
            NovoAgendamentoScreen(
                db = db,
                data = state,
                host = hostContandoExecucoes(execucoes),
                args = Destination.NovoAgendamento(date = "2026-12-20", professionalId = "p1"),
                onBack = {},
            )
        }

        esperar("aguarda catálogo completo com Ana selecionada") {
            texts().contains("Corte · 30 min · R$ 35") && texts().contains("Barba · 30 min · R$ 25")
        }
        clicar("André Souza")
        clicar("Corte · 30 min · R$ 35")
        mostra("Horários livres de Ana")
        clicar("10:00")
        mostra("Hoje, 20 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))

        // Vínculos parciais sem Bia enquanto professionalServicesLoaded = false: clicar em Bia não deve limpar Corte nem 10:00.
        state = state.copy(
            professionalServices = listOf(vinculoAnaCorte, vinculoAnaBarba),
            professionalServicesLoaded = false,
        )
        settle()
        mostra("Carregando…")
        naoMostra("Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.")

        clicar("Bia")
        mostra("Carregando…")
        naoMostra("Este profissional não faz nenhum serviço ativo. Ajuste em Salão › Equipe.")

        state = state.copy(
            professionalServices = listOf(
                vinculoAnaCorte,
                vinculoAnaBarba,
                vinculoBiaCorte,
                vinculoBiaBarba,
            ),
            professionalServicesLoaded = true,
        )
        settle()

        naoMostra("Carregando…")
        mostra("Horários livres de Bia", "Hoje, 20 de dez · 10:00 às 10:30 · R$ 35")
        assertFalse(desligado("Confirmar agendamento"))
        assertEquals(0, execucoes.get())
    }

    @Test(timeout = 30_000)
    fun `virada do dia com storeZoneLoaded false oculta faixa de dias e libera 29 de dez ao chegar Rio Branco`() {
        // 2026-12-30T03:30:00Z separa a data real: São Paulo (UTC-3) já é 30/12 00:30, Rio Branco (UTC-5) ainda é 29/12 22:30.
        val virada = Instant.parse("2026-12-30T03:30:00Z").toEpochMilli()
        assertEquals(LocalDate.of(2026, 12, 30), Instant.ofEpochMilli(virada).atZone(zone).toLocalDate())
        assertEquals(LocalDate.of(2026, 12, 29), Instant.ofEpochMilli(virada).atZone(rioBranco).toLocalDate())
        agendaNowEpochMs = { virada }

        val execucoes = AtomicInteger()
        var state by mutableStateOf(baseBookingData().copy(zone = zone))
        var zoneLoaded by mutableStateOf(false)
        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides zoneLoaded) {
                NovoAgendamentoScreen(
                    db = db,
                    data = state,
                    host = hostContandoExecucoes(execucoes),
                    args = Destination.NovoAgendamento(date = "2026-12-29"),
                    onBack = {},
                )
            }
        }

        // Enquanto o fuso real não chega, não expõe rótulos nem DatePicker calculados sobre o fallback 30/12 de São Paulo.
        mostra("Carregando…")
        naoMostra("Hoje", "Amanhã", "Outra data", "Selecione a data", "Selecionar")
        assertNull(nodeWithTextOrNull("Hoje"))
        assertNull(nodeWithTextOrNull("Amanhã"))
        assertNull(nodeWithTextOrNull("Outra data"))

        // Quando Rio Branco chega, userSelectedDate não foi gravado contra 30/12: 29/12 volta como Hoje e fica selecionável.
        state = state.copy(zone = rioBranco)
        zoneLoaded = true
        settle()

        naoMostra("Carregando…")
        mostra("Hoje", "Amanhã")
        assertEquals(true, nodeWithText("Hoje").config.getOrNull(SemanticsProperties.Selected))

        clicarOutraData()
        mostra("Selecione a data", "Selecionar", "29/12/2026")
        val dia29 = awaitDatePickerDay(dayOfMonth = 29, year = 2026)
        assertTrue("29/12/2026 deve estar habilitado no fuso Rio Branco", dia29.isEnabled())
        assertEquals(true, dia29.config.getOrNull(SemanticsProperties.Selected))

        // Se o fuso voltar a não carregado com o DatePicker aberto, o diálogo fecha e a faixa volta a aguardar.
        zoneLoaded = false
        settle()
        naoMostra("Selecione a data", "Selecionar", "Hoje", "Amanhã", "Outra data")
        mostra("Carregando…")

        zoneLoaded = true
        settle()
        mostra("Selecione a data", "Selecionar", "29/12/2026")
        clicar("Selecionar")
        naoMostra("Selecione a data")
        assertEquals(true, nodeWithText("Hoje").config.getOrNull(SemanticsProperties.Selected))
        assertEquals(0, execucoes.get())
    }
}
