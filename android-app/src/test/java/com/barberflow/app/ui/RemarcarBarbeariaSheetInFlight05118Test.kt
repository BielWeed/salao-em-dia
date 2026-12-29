package com.barberflow.app.ui

import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.RemarcarSheet
import com.barberflow.app.agenda.agendaNowEpochMs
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
import com.barberflow.app.ui.shell.Destination
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Regressoes do lote `05118g-sheet-busy-in-flight`:
 * - `BarbeariaServiceEditorSheet` e `BarbeariaNewProfessionalSheet` bloqueiam Cancelar/dismiss
 *   com `executionState.inFlight = true` (quadro 0) e `executionState.busy = true` sem congelar
 *   `enabled` nem `podeFechar`.
 * - `RemarcarSheet` bloqueia `onFechar`, `Voltar`, `confirmCancel`, `TrocarClienteConfirmDialog`
 *   e `onSelect` dos pickers com `inFlight = true` e `executionState.busy = true`, mantendo
 *   `onDismiss` dos pickers livre.
 * - `NovoAgendamentoScreen` mantem `onDismiss` de `AgendaDatePickerDialog` e
 *   `AgendaTimePickerDialog` livre durante `executionState.busy = true` sem mutar data nem hora.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class RemarcarBarbeariaSheetInFlight05118Test : ClientesSheetHarness() {
    private val testDate: LocalDate = LocalDate.of(2026, 12, 20)
    private val fixedNowMs: Long = at("08:00")
    private val clientAndre = ClientEntity("c-andre", "Andre Souza", "34991112222")
    private val clientBruno = ClientEntity("c-bruno", "Bruno Lima", "34993334444")
    private val profRafael = ProfessionalEntity("p1", "Rafael", active = true)
    private val serviceCorte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val linkRafaelCorte = ProfessionalServiceEntity("p1", "s1")
    private val dayHours = WorkingHoursEntity(
        id = "wh-1",
        professionalId = profRafael.id,
        dayOfWeek = testDate.dayOfWeek.value,
        startMinute = 9 * 60,
        endMinute = 18 * 60,
    )

    @Before
    fun preparaRelogio() {
        agendaNowEpochMs = { fixedNowMs }
        barbeariaNowEpochMs = { fixedNowMs }
    }

    @After
    fun restauraEDestroiUi() {
        agendaNowEpochMs = System::currentTimeMillis
        barbeariaNowEpochMs = System::currentTimeMillis
        // Destroi a Activity antes de ClientesSheetHarness.fechaBanco() fechar o Room em memoria.
        fechaHarness()
    }

    private fun barbeariaData(): AppData = AppData(
        services = listOf(serviceCorte),
        professionals = listOf(profRafael),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = listOf(dayHours),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(linkRafaelCorte),
    )

    private fun agendaData(status: String = "CONFIRMED"): Pair<AppData, AppointmentEntity> {
        val appointment = AppointmentEntity(
            id = "a1",
            clientId = clientAndre.id,
            professionalId = profRafael.id,
            serviceId = serviceCorte.id,
            startsAtEpochMs = at("11:00"),
            endsAtEpochMs = at("11:30"),
            status = status,
        )
        val data = AppData(
            services = listOf(serviceCorte),
            professionals = listOf(profRafael),
            clients = listOf(clientAndre, clientBruno),
            appointments = listOf(appointment),
            workingHours = listOf(dayHours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(linkRafaelCorte),
        )
        return data to appointment
    }

    private fun activeDialog(): ComponentDialog {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava dialogo ou folha aberto", dialog)
        return dialog!!
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun dismissSheetViaSemantics() {
        roots().last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
    }

    private fun tapOutsideSheet() {
        val scrim = roots().last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                !node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        } ?: error("nenhum scrim encontrado na janela da folha")
        val ret = scrim.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o toque fora da folha foi recusado" }
        settle()
    }

    private fun buttonByDescIn(root: SemanticsNode, description: String): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it == description }
        } ?: error("nenhum botao com descricao '$description' na janela")

    private fun topOf(label: String): Float = clickableWithText(label).boundsInWindow.top

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 80) {
            Thread.sleep(20)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun scrollDayStripToOutraData(root: SemanticsNode = roots().last()) {
        val rootBounds = root.boundsInRoot
        for (i in 0 until 20) {
            val outraData = root.walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                            .any { it.text == "Outra data" }
                    }
            }
            if (outraData != null) {
                val b = outraData.boundsInRoot
                if (b.width > 0f && b.left >= 0f && b.right <= rootBounds.right + 1f) break
            }
            val row = root.walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: break
            val axis = row.config[SemanticsProperties.HorizontalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) break
            val ok = row.config[SemanticsActions.ScrollBy].action!!.invoke(360f, 0f)
            if (!ok) break
            repeat(3) { settle() }
        }
    }

    @Test(timeout = 30_000)
    fun `BarbeariaServiceEditorSheet blocks Cancelar and dismiss during inFlight and busy`() {
        val exec = OperationalExecutionState()
        var tick by mutableIntStateOf(0)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                BarbeariaScreen(
                    db = db,
                    data = barbeariaData(),
                    host = ScreenHost(
                        busy = false,
                        execute = { if (tick < 0) error("inalcancavel") },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Corte")
        clicar("Corte")
        mostra("Editar serviço", "Salvar serviço", "Cancelar")
        repeat(3) { settle() }
        val sheetDialog = activeDialog()
        val topBefore = topOf("Salvar serviço")

        // Quadro 0: inFlight = true sem recompor mantem enabled e bloqueia acao/dismiss.
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        assertTrue(clickableWithText("Salvar serviço").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        dismissSheetViaSemantics()
        tapOutsideSheet()
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("folha de servico deve seguir aberta com inFlight=true", sheetDialog.isShowing)
        assertEquals(topBefore, topOf("Salvar serviço"), 1f)

        // Recomposicao alheia durante inFlight=true nao congela botoes em desabilitado.
        tick++
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText("Salvar serviço").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue(sheetDialog.isShowing)

        // Paridade visual: executionState.busy = true desabilita botoes e bloqueia dismiss.
        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(clickableWithText("Salvar serviço").isEnabled())
        assertFalse(clickableWithText("Cancelar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        dismissSheetViaSemantics()
        tapOutsideSheet()
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("folha de servico deve seguir aberta com busy=true", sheetDialog.isShowing)
        assertEquals(topBefore, topOf("Salvar serviço"), 1f)

        // Libera busy: reabilita e fecha pelo Cancelar.
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText("Salvar serviço").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())
        clicar("Cancelar")
        awaitCondition("Cancelar deve fechar BarbeariaServiceEditorSheet ao liberar busy") {
            texts().none { it == "Editar serviço" }
        }
    }

    @Test(timeout = 30_000)
    fun `BarbeariaNewProfessionalSheet blocks Cancelar and dismiss during inFlight and busy`() {
        val exec = OperationalExecutionState()
        var tick by mutableIntStateOf(0)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                BarbeariaScreen(
                    db = db,
                    data = barbeariaData(),
                    host = ScreenHost(
                        busy = false,
                        execute = { if (tick < 0) error("inalcancavel") },
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Equipe", "Rafael")
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Adicionar profissional", "Cancelar")
        repeat(3) { settle() }
        val sheetDialog = activeDialog()
        val topBefore = topOf("Adicionar profissional")

        // Quadro 0: inFlight = true sem recompor mantem enabled e bloqueia acao/dismiss.
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        assertTrue(clickableWithText("Adicionar profissional").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        dismissSheetViaSemantics()
        tapOutsideSheet()
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("folha de profissional deve seguir aberta com inFlight", sheetDialog.isShowing)
        assertEquals(topBefore, topOf("Adicionar profissional"), 1f)

        tick++
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText("Adicionar profissional").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(clickableWithText("Adicionar profissional").isEnabled())
        assertFalse(clickableWithText("Cancelar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        dismissSheetViaSemantics()
        tapOutsideSheet()
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("folha de profissional deve seguir aberta com busy=true", sheetDialog.isShowing)
        assertEquals(topBefore, topOf("Adicionar profissional"), 1f)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText("Adicionar profissional").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())
        clicar("Cancelar")
        awaitCondition("Cancelar deve fechar BarbeariaNewProfessionalSheet ao liberar busy") {
            texts().none { it == "Novo profissional" }
        }
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet blocks onFechar during inFlight and executionState busy`() {
        val (data, appointment) = agendaData(status = "CANCELLED")
        val exec = OperationalExecutionState()
        var open by mutableStateOf(true)
        var dismissCount = 0

        mostrar {
            CompositionLocalProvider(
                LocalStoreZoneLoaded provides true,
                LocalOperationalExecutionState provides exec,
            ) {
                if (open) {
                    RemarcarSheet(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = false,
                            execute = {},
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                        appointmentId = appointment.id,
                        onDismiss = {
                            dismissCount += 1
                            open = false
                        },
                        appointmentsLoaded = true,
                    )
                }
            }
        }

        mostra("Cancelado", "Fechar")
        repeat(3) { settle() }
        val sheetDialog = activeDialog()
        val topBefore = topOf("Fechar")

        exec.inFlight.set(true)
        assertTrue(clickableWithText("Fechar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Fechar"))
        dismissSheetViaSemantics()
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, dismissCount)
        assertTrue(open)
        assertEquals(topBefore, topOf("Fechar"), 1f)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(clickableWithText("Fechar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Fechar"))
        dismissSheetViaSemantics()
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, dismissCount)
        assertTrue(open)
        assertEquals(topBefore, topOf("Fechar"), 1f)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText("Fechar").isEnabled())
        clicar("Fechar")
        awaitCondition("Fechar deve encerrar RemarcarSheet ao liberar busy") {
            dismissCount == 1 && !open
        }
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet blocks Voltar and confirm dialogs during inFlight and busy`() {
        val (data, appointment) = agendaData(status = "CONFIRMED")
        val exec = OperationalExecutionState()
        var open by mutableStateOf(true)
        var tick by mutableIntStateOf(0)

        mostrar {
            CompositionLocalProvider(
                LocalStoreZoneLoaded provides true,
                LocalOperationalExecutionState provides exec,
            ) {
                if (open) {
                    RemarcarSheet(
                        db = db,
                        data = data,
                        host = ScreenHost(
                            busy = false,
                            execute = { if (tick < 0) error("inalcancavel") },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                        appointmentId = appointment.id,
                        onDismiss = { open = false },
                        appointmentsLoaded = true,
                    )
                }
            }
        }

        // Passo RESCHEDULE: botao Voltar e voltar do sistema.
        mostra("Confirmado", "Remarcar horário")
        clicar("Remarcar horário")
        mostra("NOVO DIA", "NOVO HORÁRIO")
        val sheetDialog = activeDialog()

        exec.inFlight.set(true)
        assertTrue(buttonByDescIn(roots().last(), "Voltar").isEnabled())
        invokeOnClickDirectly(buttonByDescIn(roots().last(), "Voltar"))
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("NOVO DIA", "NOVO HORÁRIO")

        tick++
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(buttonByDescIn(roots().last(), "Voltar").isEnabled())

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(buttonByDescIn(roots().last(), "Voltar").isEnabled())
        invokeOnClickDirectly(buttonByDescIn(roots().last(), "Voltar"))
        sheetDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("NOVO DIA", "NOVO HORÁRIO")

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        tocar(buttonByDescIn(roots().last(), "Voltar"), "Voltar")
        mostra("Confirmado", "Cancelar agendamento")

        // Dialogo confirmCancel.
        clicar("Cancelar agendamento")
        mostra("Cancelar este agendamento?", "Confirmar cancelamento", "Voltar")
        val cancelDialog = activeDialog()
        assertEquals(3, roots().size)

        exec.inFlight.set(true)
        assertTrue(clickableWithText("Confirmar cancelamento").isEnabled())
        assertTrue(clickableWithText("Voltar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Voltar"))
        invokeOnClickDirectly(clickableWithText("Confirmar cancelamento"))
        cancelDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(3, roots().size)
        mostra("Cancelar este agendamento?")

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(clickableWithText("Confirmar cancelamento").isEnabled())
        assertFalse(clickableWithText("Voltar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Voltar"))
        invokeOnClickDirectly(clickableWithText("Confirmar cancelamento"))
        cancelDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(3, roots().size)
        mostra("Cancelar este agendamento?")

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Voltar")
        assertEquals(2, roots().size)
        naoMostra("Cancelar este agendamento?")

        // Dialogo TrocarClienteConfirmDialog.
        clicar("Trocar cliente")
        mostra("Bruno Lima")
        clicar("Bruno Lima")
        mostra("Trocar cliente?", "Passar horário", "Cancelar")
        val changeDialog = activeDialog()
        assertEquals(3, roots().size)

        exec.inFlight.set(true)
        assertTrue(clickableWithText("Passar horário").isEnabled())
        assertTrue(clickableWithText("Cancelar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        invokeOnClickDirectly(clickableWithText("Passar horário"))
        changeDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(3, roots().size)
        mostra("Trocar cliente?")

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(clickableWithText("Passar horário").isEnabled())
        assertFalse(clickableWithText("Cancelar").isEnabled())
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        invokeOnClickDirectly(clickableWithText("Passar horário"))
        changeDialog.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(3, roots().size)
        mostra("Trocar cliente?")

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Cancelar")
        assertEquals(2, roots().size)
        naoMostra("Trocar cliente?")
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet pickers guard onSelect and keep onDismiss free while busy`() {
        val (data, appointment) = agendaData(status = "CONFIRMED")
        val exec = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(
                LocalStoreZoneLoaded provides true,
                LocalOperationalExecutionState provides exec,
            ) {
                RemarcarSheet(
                    db = db,
                    data = data,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    appointmentId = appointment.id,
                    onDismiss = {},
                    appointmentsLoaded = true,
                )
            }
        }

        mostra("Confirmado", "Remarcar horário")
        clicar("Remarcar horário")
        scrollDayStripToOutraData(roots().last())
        mostra("Outra data", "Outro horário")

        // DatePicker: onSelect bloqueado em inFlight e busy; onDismiss livre mesmo em busy.
        clicar("Outra data")
        mostra("Selecione a data", "Selecionar", "Cancelar")
        assertEquals(3, roots().size)

        exec.inFlight.set(true)
        clicar("Selecionar")
        assertEquals(3, roots().size)
        mostra("Selecione a data")

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Selecionar")
        assertEquals(3, roots().size)
        mostra("Selecione a data")

        clicar("Cancelar")
        assertEquals(2, roots().size)
        naoMostra("Selecione a data")

        // TimePicker: onSelect bloqueado em inFlight e busy; onDismiss livre mesmo em busy.
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Outro horário")
        awaitCondition("esperava AgendaTimePickerDialog aberto") {
            roots().size == 3 && texts().any { it.startsWith("Vai ficar ") }
        }

        exec.inFlight.set(true)
        clicar("Selecionar")
        assertEquals(3, roots().size)
        assertTrue(texts().any { it.startsWith("Vai ficar ") })

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Selecionar")
        assertEquals(3, roots().size)
        assertTrue(texts().any { it.startsWith("Vai ficar ") })

        clicar("Cancelar")
        assertEquals(2, roots().size)
        assertTrue(texts().none { it.startsWith("Vai ficar ") })
    }

    @Test(timeout = 30_000)
    fun `NovoAgendamentoScreen picker onDismiss stays free during busy without mutating`() {
        val exec = OperationalExecutionState()
        val data = AppData(
            services = listOf(serviceCorte),
            professionals = listOf(profRafael),
            clients = listOf(clientAndre),
            appointments = emptyList(),
            workingHours = listOf(dayHours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(linkRafaelCorte),
        )
        val args = Destination.NovoAgendamento(
            date = testDate.toString(),
            time = "10:00",
            professionalId = profRafael.id,
        )

        mostrar {
            CompositionLocalProvider(
                LocalStoreZoneLoaded provides true,
                LocalOperationalExecutionState provides exec,
            ) {
                NovoAgendamentoScreen(
                    db = db,
                    data = data,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                    args = args,
                    onBack = {},
                )
            }
        }

        awaitCondition("esperava resumo inicial 10:00 às 10:30") {
            texts().any { it.contains("10:00 às 10:30") }
        }
        val summaryBefore = texts().first { it.contains("10:00 às 10:30") }

        scrollDayStripToOutraData(roots().last())
        clicar("Outra data")
        mostra("Selecione a data", "Cancelar")
        assertEquals(2, roots().size)

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Cancelar")
        assertEquals(1, roots().size)
        naoMostra("Selecione a data")
        assertTrue(texts().any { it == summaryBefore })

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Outro horário")
        awaitCondition("esperava AgendaTimePickerDialog aberto em NovoAgendamento") {
            roots().size == 2 && texts().any { it.startsWith("Vai ficar ") }
        }

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Cancelar")
        assertEquals(1, roots().size)
        assertTrue(texts().none { it.startsWith("Vai ficar ") })
        assertTrue(texts().any { it == summaryBefore })
        assertTrue(texts().none { it.contains("· encaixe") })
    }
}
