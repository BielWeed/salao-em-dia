package com.barberflow.app.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.AgendaTimePickerDialog
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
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
 * Regressoes do lote `05118j-agenda-busy-parity`:
 * - `AgendaScreen`: guarda `inFlight` em lambdas e `executionState.busy` em `enabled` para
 *   `TabHeader`, cartao do dia, horario livre, cartao da semana e `NovoAgendamentoFab`.
 * - `NovoAgendamentoScreen`: aplica `executionState.busy` em `enabled`/`readOnly` (inclusive
 *   `confirmEnabled` dos pickers e dialogo "Novo cliente" com duplicata) mantendo `inFlight`
 *   clicavel na arvore e bloqueado na lambda.
 * - `AgendaDatePickerDialog` e `AgendaTimePickerDialog` (padrao e compacto): respeitam
 *   `confirmEnabled = false` apenas em "Selecionar", mantendo "Cancelar" habilitado.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class AgendaBusyParity05118Test : ClientesHarness() {
    private val saoPaulo: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val monday: LocalDate = LocalDate.of(2031, 2, 3)
    private val fakeNowMs: Long = epochAt(monday, 8, 0)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null

    private val clientRenato = ClientEntity("c1", "Renato Duarte", "34991110001")
    private val profRafael = ProfessionalEntity("p1", "Rafael", active = true)
    private val serviceCorte = ServiceEntity("s1", "Corte", 30, 4_500L, active = true)
    private val link = ProfessionalServiceEntity("p1", "s1")
    private val mondayHours = WorkingHoursEntity(
        "w1",
        "p1",
        monday.dayOfWeek.value,
        9 * 60,
        12 * 60,
    )

    @Before
    fun setUp() {
        agendaNowEpochMs = { fakeNowMs }
    }

    @After
    fun tearDown() {
        // Destroi a Activity antes de fechar o Room em memoria.
        fechaHarness()
        agendaNowEpochMs = System::currentTimeMillis
        db?.close()
        db = null
    }

    private fun openDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }

    private fun epochAt(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute))
            .atZone(saoPaulo)
            .toInstant()
            .toEpochMilli()

    private fun appData(appointments: List<AppointmentEntity> = emptyList()): AppData = AppData(
        services = listOf(serviceCorte),
        professionals = listOf(profRafael),
        clients = listOf(clientRenato),
        appointments = appointments,
        workingHours = listOf(mondayHours),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = saoPaulo,
        professionalServices = listOf(link),
    )

    private fun setBusy(exec: OperationalExecutionState, value: Boolean) {
        exec.inFlight.set(false)
        exec.onBusyChange(value)
        Snapshot.sendApplyNotifications()
        settle()
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun dialogRoot(): SemanticsNode {
        val current = roots()
        check(current.size >= 2) {
            "esperava dialogo aberto; janelas=${current.size}; textos=${texts()}"
        }
        return current.last()
    }

    private fun textsIn(root: SemanticsNode): List<String> =
        root.walk().toList().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun findButtonIn(root: SemanticsNode, label: String): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == label }
                }
        } ?: error("botao '$label' nao encontrado; textos=${textsIn(root)}")

    private fun findClickableByDescPrefix(prefix: String): SemanticsNode =
        allNodes().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it.startsWith(prefix) }
        } ?: error("no clicavel com prefixo '$prefix' nao encontrado; desc=${descriptions()}")

    private fun findEditableFieldIn(root: SemanticsNode, label: String): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == label }
                }
        } ?: error("campo '$label' nao encontrado; textos=${textsIn(root)}")

    private fun setTextFieldIn(root: SemanticsNode, label: String, value: String) {
        val field = findEditableFieldIn(root, label)
        val ok = field.config.getOrNull(SemanticsActions.SetText)?.action
            ?.invoke(AnnotatedString(value))
            ?: error("campo '$label' nao aceita SetText")
        assertTrue("campo '$label' recusou '$value'", ok)
        settle()
    }

    private fun scrollHorizontalToButton(label: String): SemanticsNode {
        repeat(15) {
            val found = roots().first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                            .any { it.text == label }
                    }
            }
            if (found != null) return found
            val row = roots().first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: error("faixa horizontal nao encontrada; textos=${texts()}")
            val ok = row.config[SemanticsActions.ScrollBy].action?.invoke(600f, 0f) == true
            if (!ok) return@repeat
            settle()
        }
        return clickableWithText(label)
    }

    @Test(timeout = 30_000)
    fun `AgendaScreen guards header day card free slot week card and FAB for busy and inFlight`() {
        val database = openDb()
        val appointment = AppointmentEntity(
            id = "a1",
            clientId = clientRenato.id,
            professionalId = profRafael.id,
            serviceId = serviceCorte.id,
            startsAtEpochMs = epochAt(monday, 10, 0),
            endsAtEpochMs = epochAt(monday, 10, 30),
            status = "CONFIRMED",
            priceCents = serviceCorte.priceCents,
        )
        val exec = OperationalExecutionState()
        val navigated = mutableListOf<Destination>()
        val opened = mutableListOf<String>()

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                AgendaScreen(
                    db = database,
                    data = appData(appointments = listOf(appointment)),
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = { navigated += it },
                        onOpenAppointment = { opened += it },
                    ),
                )
            }
        }

        assertTrue(clickableWithText("Instalação").isEnabled())
        assertTrue(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        assertTrue(findClickableByDescPrefix("09:00, livre até").isEnabled())
        assertTrue(clickableWithText("Novo agendamento").isEnabled())

        // Janela de 1 quadro: inFlight = true mantem clicavel e bloqueia nas lambdas.
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        assertTrue(clickableWithText("Instalação").isEnabled())
        assertTrue(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        assertTrue(findClickableByDescPrefix("09:00, livre até").isEnabled())
        assertTrue(clickableWithText("Novo agendamento").isEnabled())
        invokeOnClickDirectly(clickableWithText("Instalação"))
        invokeOnClickDirectly(findClickableByDescPrefix("10:00, Renato Duarte"))
        invokeOnClickDirectly(findClickableByDescPrefix("09:00, livre até"))
        invokeOnClickDirectly(clickableWithText("Novo agendamento"))
        assertTrue("nao pode navegar durante inFlight: $navigated", navigated.isEmpty())
        assertTrue("nao pode abrir agendamento durante inFlight: $opened", opened.isEmpty())

        // Paridade visual: executionState.busy = true desabilita os 4 controles da visao Dia.
        setBusy(exec, true)
        assertFalse(clickableWithText("Instalação").isEnabled())
        assertFalse(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        assertFalse(findClickableByDescPrefix("09:00, livre até").isEnabled())
        assertFalse(clickableWithText("Novo agendamento").isEnabled())
        invokeOnClickDirectly(clickableWithText("Instalação"))
        invokeOnClickDirectly(findClickableByDescPrefix("10:00, Renato Duarte"))
        invokeOnClickDirectly(findClickableByDescPrefix("09:00, livre até"))
        invokeOnClickDirectly(clickableWithText("Novo agendamento"))
        assertTrue(navigated.isEmpty())
        assertTrue(opened.isEmpty())

        // Libera executionState.busy e verifica a visao Semana.
        setBusy(exec, false)
        assertTrue(clickableWithText("Instalação").isEnabled())
        assertTrue(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        assertTrue(findClickableByDescPrefix("09:00, livre até").isEnabled())
        assertTrue(clickableWithText("Novo agendamento").isEnabled())

        clicar("Semana")
        assertTrue(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        exec.inFlight.set(true)
        assertTrue(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        invokeOnClickDirectly(findClickableByDescPrefix("10:00, Renato Duarte"))
        assertTrue(opened.isEmpty())

        setBusy(exec, true)
        assertFalse(findClickableByDescPrefix("10:00, Renato Duarte").isEnabled())
        invokeOnClickDirectly(findClickableByDescPrefix("10:00, Renato Duarte"))
        assertTrue(opened.isEmpty())

        setBusy(exec, false)
        tocar(findClickableByDescPrefix("10:00, Renato Duarte"), "cartao semana")
        assertEquals(listOf("a1"), opened)

        clicar("Dia")
        tocar(findClickableByDescPrefix("09:00, livre até"), "horario livre")
        clicar("Instalação")
        clicar("Novo agendamento")
        assertEquals(
            listOf<Destination>(
                Destination.NovoAgendamento(
                    date = monday.toString(),
                    time = "09:00",
                    professionalId = profRafael.id,
                ),
                Destination.Instalacao,
                Destination.NovoAgendamento(
                    date = monday.toString(),
                    professionalId = profRafael.id,
                ),
            ),
            navigated,
        )
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen applies executionState busy and keeps inFlight clickable`() {
        val database = openDb()
        val exec = OperationalExecutionState()
        var executeCalls = 0
        var backCalls = 0

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                NovoAgendamentoScreen(
                    db = database,
                    data = appData(),
                    host = ScreenHost(
                        busy = false,
                        execute = { executeCalls++ },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    args = Destination.NovoAgendamento(
                        date = monday.toString(),
                        time = "09:00",
                        professionalId = profRafael.id,
                    ),
                    onBack = { backCalls++ },
                )
            }
        }

        // Estado com seletor de cliente: inFlight mantem clicavel e bloqueia na lambda.
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        assertTrue(nodeWithDescription("Fechar").isEnabled())
        assertTrue(nodeWithDescription("Buscar cliente por nome ou telefone").isEnabled())
        assertTrue(clickableWithText("Cadastrar novo cliente").isEnabled())
        assertTrue(clickableWithText("Corte · 30 min · R$ 45").isEnabled())
        assertTrue(clickableWithText("Rafael").isEnabled())
        assertTrue(clickableWithText("Hoje").isEnabled())
        assertTrue(clickableWithText("09:00").isEnabled())
        assertTrue(clickableWithText("Outro horário").isEnabled())
        tocar(nodeWithDescription("Fechar"), "Fechar")
        clicar("Cadastrar novo cliente")
        clicar("Outro horário")
        assertEquals(0, backCalls)
        assertEquals(1, roots().size)

        // executionState.busy = true desabilita os controles de composicao.
        setBusy(exec, true)
        assertFalse(nodeWithDescription("Fechar").isEnabled())
        assertFalse(nodeWithDescription("Buscar cliente por nome ou telefone").isEnabled())
        assertFalse(clickableWithText("Cadastrar novo cliente").isEnabled())
        assertFalse(clickableWithText("Corte · 30 min · R$ 45").isEnabled())
        assertFalse(clickableWithText("Rafael").isEnabled())
        assertFalse(clickableWithText("Hoje").isEnabled())
        assertFalse(clickableWithText("09:00").isEnabled())
        assertFalse(clickableWithText("Outro horário").isEnabled())

        setBusy(exec, false)
        assertTrue(nodeWithDescription("Fechar").isEnabled())
        assertTrue(clickableWithText("Outro horário").isEnabled())

        // confirmEnabled em AgendaTimePickerDialog via NovoAgendamentoScreen.
        clicar("Outro horário")
        assertTrue(findButtonIn(dialogRoot(), "Selecionar").isEnabled())
        exec.inFlight.set(true)
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Selecionar"))
        assertTrue(roots().size >= 2)
        setBusy(exec, true)
        assertFalse(findButtonIn(dialogRoot(), "Selecionar").isEnabled())
        setBusy(exec, false)
        assertTrue(findButtonIn(dialogRoot(), "Selecionar").isEnabled())
        tocar(findButtonIn(dialogRoot(), "Cancelar"), "Cancelar")
        assertEquals(1, roots().size)

        // confirmEnabled em AgendaDatePickerDialog via NovoAgendamentoScreen.
        val outraData = scrollHorizontalToButton("Outra data")
        tocar(outraData, "Outra data")
        assertTrue(findButtonIn(dialogRoot(), "Selecionar").isEnabled())
        setBusy(exec, true)
        assertFalse(findButtonIn(dialogRoot(), "Selecionar").isEnabled())
        setBusy(exec, false)
        assertTrue(findButtonIn(dialogRoot(), "Selecionar").isEnabled())
        tocar(findButtonIn(dialogRoot(), "Cancelar"), "Cancelar")
        assertEquals(1, roots().size)

        // Cliente selecionado: Trocar e Confirmar agendamento.
        clicar("Renato Duarte")
        mostra("Trocar")
        assertTrue(clickableWithText("Confirmar agendamento").isEnabled())

        exec.inFlight.set(true)
        assertTrue(clickableWithText("Trocar").isEnabled())
        assertTrue(clickableWithText("Confirmar agendamento").isEnabled())
        clicar("Trocar")
        clicar("Confirmar agendamento")
        mostra("Trocar")
        assertEquals(0, executeCalls)

        setBusy(exec, true)
        assertFalse(nodeWithDescription("Fechar").isEnabled())
        assertFalse(clickableWithText("Trocar").isEnabled())
        assertFalse(clickableWithText("Confirmar agendamento").isEnabled())

        setBusy(exec, false)
        assertTrue(clickableWithText("Trocar").isEnabled())
        assertTrue(clickableWithText("Confirmar agendamento").isEnabled())

        // Dialogo "Novo cliente" (campos readOnly + duplicata).
        clicar("Trocar")
        clicar("Cadastrar novo cliente")
        setTextFieldIn(dialogRoot(), "Nome do cliente", "Carlos Silva")
        setTextFieldIn(dialogRoot(), "Telefone", "34991110001")

        exec.inFlight.set(true)
        val nomeInFlight = findEditableFieldIn(dialogRoot(), "Nome do cliente")
        assertTrue(nomeInFlight.config.contains(SemanticsActions.SetText))
        setTextFieldIn(dialogRoot(), "Nome do cliente", "Alterado")
        val nomeDepois = findEditableFieldIn(dialogRoot(), "Nome do cliente")
            .config.getOrNull(SemanticsProperties.EditableText)?.text
        assertEquals("Carlos Silva", nomeDepois)
        assertTrue(findButtonIn(dialogRoot(), "Cancelar").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Salvar cliente").isEnabled())
        tocar(findButtonIn(dialogRoot(), "Cancelar"), "Cancelar")
        tocar(findButtonIn(dialogRoot(), "Salvar cliente"), "Salvar cliente")
        assertTrue(roots().size >= 2)
        assertFalse(textsIn(dialogRoot()).contains("Usar esse cliente"))

        setBusy(exec, true)
        val nomeBusy = findEditableFieldIn(dialogRoot(), "Nome do cliente")
        val telBusy = findEditableFieldIn(dialogRoot(), "Telefone")
        assertTrue("Nome deve permanecer habilitado (readOnly)", nomeBusy.isEnabled())
        assertTrue("Telefone deve permanecer habilitado (readOnly)", telBusy.isEnabled())
        assertFalse(
            "Nome nao pode expor SetText com exec.busy=true",
            nomeBusy.config.contains(SemanticsActions.SetText),
        )
        assertFalse(
            "Telefone nao pode expor SetText com exec.busy=true",
            telBusy.config.contains(SemanticsActions.SetText),
        )
        assertFalse(findButtonIn(dialogRoot(), "Cancelar").isEnabled())
        assertFalse(findButtonIn(dialogRoot(), "Salvar cliente").isEnabled())

        setBusy(exec, false)
        assertTrue(findEditableFieldIn(dialogRoot(), "Nome do cliente")
            .config.contains(SemanticsActions.SetText))
        assertTrue(findEditableFieldIn(dialogRoot(), "Telefone")
            .config.contains(SemanticsActions.SetText))
        assertTrue(findButtonIn(dialogRoot(), "Cancelar").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Salvar cliente").isEnabled())

        tocar(findButtonIn(dialogRoot(), "Salvar cliente"), "Salvar cliente")
        assertTrue(textsIn(dialogRoot()).contains("Usar esse cliente"))
        assertTrue(textsIn(dialogRoot()).contains("Salvar mesmo assim"))

        setBusy(exec, true)
        assertFalse(findButtonIn(dialogRoot(), "Usar esse cliente").isEnabled())
        assertFalse(findButtonIn(dialogRoot(), "Salvar mesmo assim").isEnabled())
        assertFalse(findButtonIn(dialogRoot(), "Cancelar").isEnabled())

        setBusy(exec, false)
        assertTrue(findButtonIn(dialogRoot(), "Usar esse cliente").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Salvar mesmo assim").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Cancelar").isEnabled())
        tocar(findButtonIn(dialogRoot(), "Cancelar"), "Cancelar")
        assertEquals(1, roots().size)
    }

    @Test(timeout = 30_000)
    fun `pickers honor confirmEnabled false while keeping Cancelar enabled`() {
        assertPickerConfirmEnabled(showTime = false)
    }

    @Test(timeout = 30_000)
    fun `time picker honors confirmEnabled false while keeping Cancelar enabled`() {
        assertPickerConfirmEnabled(showTime = true)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `compact date picker honors confirmEnabled false while keeping Cancelar enabled`() {
        assertPickerConfirmEnabled(showTime = false)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `compact time picker honors confirmEnabled false while keeping Cancelar enabled`() {
        assertPickerConfirmEnabled(showTime = true)
    }

    private fun assertPickerConfirmEnabled(showTime: Boolean) {
        val targetTime = LocalTime.of(10, 15)
        var confirmEnabled by mutableStateOf(false)
        var dismissCalls = 0
        var pickedDate: LocalDate? = null
        var pickedTime: LocalTime? = null

        mostrar {
            if (showTime) {
                AgendaTimePickerDialog(
                    initialTime = targetTime,
                    onDismiss = { dismissCalls++ },
                    onSelect = { pickedTime = it },
                    confirmEnabled = confirmEnabled,
                )
            } else {
                AgendaDatePickerDialog(
                    initialDate = monday,
                    minDate = monday,
                    today = monday,
                    onDismiss = { dismissCalls++ },
                    onSelect = { pickedDate = it },
                    confirmEnabled = confirmEnabled,
                )
            }
        }

        val selectDisabled = findButtonIn(dialogRoot(), "Selecionar")
        val cancelEnabled = findButtonIn(dialogRoot(), "Cancelar")
        assertFalse("Selecionar deve iniciar desabilitado", selectDisabled.isEnabled())
        assertTrue("Cancelar deve permanecer habilitado", cancelEnabled.isEnabled())

        invokeOnClickDirectly(selectDisabled)
        assertNull(pickedDate)
        assertNull(pickedTime)

        tocar(cancelEnabled, "Cancelar")
        assertEquals(1, dismissCalls)

        confirmEnabled = true
        Snapshot.sendApplyNotifications()
        settle()

        val selectEnabled = findButtonIn(dialogRoot(), "Selecionar")
        assertTrue("Selecionar deve habilitar com confirmEnabled=true", selectEnabled.isEnabled())
        tocar(selectEnabled, "Selecionar")
        if (showTime) {
            assertEquals(targetTime, pickedTime)
        } else {
            assertEquals(monday, pickedDate)
        }
    }
}
