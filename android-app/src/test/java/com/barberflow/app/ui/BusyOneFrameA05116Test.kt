package com.barberflow.app.ui

import android.content.Context
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.SettingsPanel
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.ui.shell.ScreenColumn
import kotlinx.coroutines.runBlocking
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
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Regressões da janela síncrona de 1 quadro (`executionState.inFlight` / `executionState.busy`
 * enquanto `host.busy` / `busy` ainda é `false`) do lote `05116-busy-a`:
 * - `BarbeariaScreen`: `+ Adicionar` serviço, `ServiceRow`, `ProfessionalRow`,
 *   `ProfessionalDetailView.onToggleService` e `ConfirmDiscardChangesDialog`.
 * - `TeamSchedulePanel`: `FilterChip`, `Salvar jornada`, `Editar horário`, `Cancelar edição` e
 *   `Remover` horário.
 * - `SettingsPanel`: `Nome do salão`, `Salvar nome`, `Ver exemplo`, `ExemploConversaDialog` e
 *   `BackHandler` (com e sem alterações pendentes).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class BusyOneFrameA05116Test : ClientesHarness() {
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

    private fun readyAppData(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = listOf(
            WorkingHoursEntity("w1", "p1", DayOfWeek.MONDAY.value, 9 * 60, 18 * 60),
        ),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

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
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("campo '$label' não encontrado; textos: ${texts()}")

    private fun setTextField(label: String, value: String) {
        val node = findEditableField(label)
        node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        settle()
    }

    private fun editableText(label: String): String =
        findEditableField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun pressTopDialogBack() {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava diálogo aberto para acionar onDismissRequest", dialog)
        dialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen ignores add service, row opens and onToggleService during 1-frame inFlight window`() {
        val database = openInMemoryDb()
        val data = readyAppData()
        val executionState = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = data,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Corte", "Equipe", "Rafael")

        // Janela de 1 quadro: apenas inFlight = true (host.busy = false e executionState.busy = false).
        executionState.inFlight.set(true)

        invokeOnClickDirectly(nodeWithDescription("Adicionar serviço"))
        naoMostra("Novo serviço")

        invokeOnClickDirectly(clickableWithText("Corte"))
        naoMostra("Editar serviço")

        invokeOnClickDirectly(clickableWithText("Rafael"))
        naoMostra("Salvar serviços")

        // Controle: libera inFlight e entra no detalhe do profissional.
        executionState.inFlight.set(false)
        clicar("Rafael")
        mostra("Salvar serviços", "Serviços que faz")

        assertEquals(
            "serviço inicial deve começar marcado",
            ToggleableState.On,
            clickableWithText("Corte").config.getOrNull(SemanticsProperties.ToggleableState),
        )

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Corte"))
        assertEquals(
            "onToggleService não pode alternar enquanto executionState.inFlight=true",
            ToggleableState.On,
            clickableWithText("Corte").config.getOrNull(SemanticsProperties.ToggleableState),
        )
        naoMostra("Não faz nenhum serviço ainda")

        executionState.inFlight.set(false)
        clicar("Corte")
        assertEquals(
            "onToggleService deve alternar após liberar inFlight",
            ToggleableState.Off,
            clickableWithText("Corte").config.getOrNull(SemanticsProperties.ToggleableState),
        )
        mostra("Não faz nenhum serviço ainda")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaScreen ConfirmDiscardChangesDialog blocks dismiss and Continuar editando while inFlight or busy`() {
        val database = openInMemoryDb()
        val data = readyAppData()
        val executionState = OperationalExecutionState()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                BarbeariaScreen(
                    db = database,
                    data = data,
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Corte")
        clicar("Corte")
        mostra("Editar serviço")
        setTextField("Nome do serviço", "Corte navalhado")
        clicar("Cancelar")
        mostra("Sair sem salvar?", "Continuar editando", "Sair sem salvar")

        // Janela de 1 quadro: inFlight = true, host.busy = false, executionState.busy = false.
        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Continuar editando"))
        pressTopDialogBack()
        mostra("Sair sem salvar?", "Editar serviço")

        // executionState.busy = true (com host.busy ainda false): botão desabilita e ignora toque/dismiss.
        executionState.inFlight.set(false)
        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val continueBusy = clickableWithText("Continuar editando")
        assertFalse(
            "Continuar editando deve desabilitar quando executionState.busy=true",
            continueBusy.isEnabled(),
        )
        invokeOnClickDirectly(continueBusy)
        pressTopDialogBack()
        mostra("Sair sem salvar?", "Editar serviço")

        // Controle: ao liberar executionState.busy, Continuar editando reabilita e fecha só o diálogo.
        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue(clickableWithText("Continuar editando").isEnabled())
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")
        mostra("Editar serviço")
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel ignores chips, Salvar jornada, edit, cancel and remove during 1-frame inFlight window`() {
        val database = openInMemoryDb()
        val rafael = ProfessionalEntity("p1", "Rafael", active = true)
        val lucas = ProfessionalEntity("p2", "Lucas", active = true)
        runBlocking {
            database.dao().saveProfessionals(listOf(rafael, lucas))
            database.dao().saveWorkingHours(
                WorkingHoursEntity("w1", "p1", DayOfWeek.MONDAY.value, 9 * 60, 18 * 60),
            )
        }
        val executionState = OperationalExecutionState()
        var executeCalls = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                ScreenColumn {
                    TeamSchedulePanel(
                        db = database,
                        professionals = listOf(rafael, lucas),
                        zone = zone,
                        busy = false,
                        execute = { executeCalls++ },
                        initialProfessionalId = null,
                    )
                }
            }
        }

        awaitCondition("esperava expediente carregado") {
            texts().contains("09:00–18:00")
        }

        // Chip de dia: ignorado enquanto inFlight = true.
        executionState.inFlight.set(true)
        invokeOnClickDirectly(nodeWithDescription("Segunda-feira"))
        assertFalse(
            "Salvar jornada deve seguir desabilitado quando chip é tocado com inFlight=true",
            clickableWithText("Salvar jornada").isEnabled(),
        )

        // Editar horário e Remover: ignorados enquanto inFlight = true.
        invokeOnClickDirectly(nodeWithDescription("Editar horário de Segunda-feira, 09:00–18:00"))
        naoMostra("Cancelar edição", "Salvar alteração")
        invokeOnClickDirectly(nodeWithDescription("Remover horário de Segunda-feira, 09:00–18:00"))
        assertEquals(0, executeCalls)

        // Controle: libera inFlight, entra em edição e testa Cancelar edição com inFlight = true.
        executionState.inFlight.set(false)
        tocar(nodeWithDescription("Editar horário de Segunda-feira, 09:00–18:00"), "Editar horário")
        mostra("Cancelar edição", "Salvar alteração")

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Cancelar edição"))
        mostra("Cancelar edição", "Salvar alteração")

        executionState.inFlight.set(false)
        clicar("Cancelar edição")
        naoMostra("Cancelar edição")

        // Seleciona Segunda-feira e valida Salvar jornada com inFlight=true e executionState.busy=true.
        tocar(nodeWithDescription("Segunda-feira"), "Segunda-feira")
        assertTrue(clickableWithText("Salvar jornada").isEnabled())

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Salvar jornada"))
        assertEquals("Salvar jornada deve ignorar toque com inFlight=true", 0, executeCalls)

        executionState.inFlight.set(false)
        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        invokeOnClickDirectly(clickableWithText("Salvar jornada"))
        assertEquals("Salvar jornada deve ignorar toque com executionState.busy=true", 0, executeCalls)

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        clicar("Salvar jornada")
        assertEquals("Salvar jornada deve executar após liberar executionState", 1, executeCalls)
    }

    @Test(timeout = 30_000)
    fun `SettingsPanel ignores Salvar nome, Ver exemplo, edit, dialog actions and BackHandler during 1-frame inFlight window`() {
        val database = openInMemoryDb()
        val executionState = OperationalExecutionState()
        var executeCalls = 0
        var backCalls = 0

        val launched = mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                ScreenColumn {
                    SettingsPanel(
                        db = database,
                        onBack = { backCalls++ },
                        hostBusy = false,
                        hostExecute = { executeCalls++ },
                    )
                }
            }
        }

        awaitCondition("esperava Mensagens carregada") {
            texts().contains("Salvar nome") && texts().contains("Ver exemplo")
        }

        setTextField("Nome do salão", "Salão Teste")
        awaitCondition("esperava indicação de alteração não salva") {
            texts().contains("Alteração não salva")
        }

        executionState.inFlight.set(true)

        // Campo não deve aceitar mudança enquanto inFlight = true.
        setTextField("Nome do salão", "Outro nome")
        assertEquals("Salão Teste", editableText("Nome do salão"))

        // Botões e BackHandler ignoram toque durante a janela de 1 quadro.
        invokeOnClickDirectly(clickableWithText("Salvar nome"))
        assertEquals("Salvar nome deve ignorar toque com inFlight=true", 0, executeCalls)

        invokeOnClickDirectly(clickableWithText("Ver exemplo"))
        assertEquals("Ver exemplo não pode abrir diálogo com inFlight=true", 1, roots().size)

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        naoMostra("Sair sem salvar?")
        assertEquals(0, backCalls)
        assertFalse(launched.isFinishing)

        // Controle: libera inFlight e abre o diálogo de exemplo para validar Fechar e Usar este estilo.
        executionState.inFlight.set(false)
        clicar("Ver exemplo")
        awaitCondition("esperava diálogo de exemplo aberto") {
            roots().size >= 2 && texts().contains("Usar este estilo") && texts().contains("Fechar")
        }

        executionState.inFlight.set(true)
        invokeOnClickDirectly(clickableWithText("Usar este estilo"))
        assertEquals("Usar este estilo deve ignorar toque com inFlight=true", 0, executeCalls)
        assertTrue(roots().size >= 2)
        invokeOnClickDirectly(clickableWithText("Fechar"))
        assertTrue("Fechar deve ignorar toque com inFlight=true", roots().size >= 2)

        executionState.inFlight.set(false)
        clicar("Fechar")
        assertEquals(1, roots().size)

        // BackHandler volta a abrir "Sair sem salvar?" e Salvar nome volta a executar.
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Sair sem salvar?", "Continuar editando")
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")

        clicar("Salvar nome")
        assertEquals(1, executeCalls)
    }

    @Test(timeout = 30_000)
    fun `SettingsPanel BackHandler absorbs back without unsaved changes when executionState busy is true`() {
        val database = openInMemoryDb()
        val executionState = OperationalExecutionState()

        val launched = mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides executionState) {
                ScreenColumn {
                    SettingsPanel(
                        db = database,
                        onBack = null,
                        hostBusy = false,
                    )
                }
            }
        }

        awaitCondition("esperava Jeito de falar carregada") {
            texts().contains("Jeito de falar")
        }

        executionState.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        assertFalse("Voltar deve ser absorvido com executionState.busy=true mesmo sem alterações", launched.isFinishing)
        naoMostra("Sair sem salvar?")

        executionState.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("Voltar deve encerrar quando executionState.busy=false e sem alterações", launched.isFinishing)
    }
}
