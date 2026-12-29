package com.barberflow.app.agenda

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.OperationalExecutionState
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
import com.barberflow.app.ui.rememberFechamentoDaFolha
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate

/**
 * Regressões de `0.5.115` sobre troca de [LocalOperationalExecutionState] com `RemarcarSheet` aberta.
 *
 * - O primeiro teste exercita a própria `RemarcarSheet`: após trocar `stateA` por `stateB` com `host.busy = false`,
 *   o fechamento segue `stateB.busy` e ignora `stateA.busy`.
 * - O segundo teste exercita `confirmValueChange` em `RemarcarSheet` real (criado uma vez em `rememberSaveable`),
 *   provando quadro a quadro que `SemanticsActions.Dismiss` e toque fora não iniciam `hide()` quando `stateB.busy` liga
 *   e passam a fechar quando `stateB` libera mesmo com `stateA.busy = true`.
 * - O terceiro teste captura dentro de um `SideEffect` da 1ª composição a lambda inicial `podeFecharAoVivo` (que
 *   permanece referenciada mesmo depois que o `SideEffect` de `rememberFechamentoDaFolha` troca
 *   `fechamento.podeFecharAoVivo`) e prova de forma discriminativa que `rememberUpdatedState` atualiza a instância
 *   lida sem ficar presa em `stateA`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class RemarcarUpdatedState05115Test : ClientesTelaHarness() {
    override val desabilitarAnimacoes: Boolean = false

    private val testDate = LocalDate.of(2026, 12, 20)
    private val clienteAndre = ClientEntity("c-andre", "André Souza", "34991112222")
    private val profAna = ProfessionalEntity("p1", "Ana", active = true)
    private val servCorte = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
    private val vinculoAnaCorte = ProfessionalServiceEntity("p1", "s1")

    @Before
    fun fixaRelogio() {
        agendaNowEpochMs = { agora }
    }

    @After
    fun restauraRelogio() {
        ShadowChoreographer.setPaused(false)
        agendaNowEpochMs = System::currentTimeMillis
    }

    private fun loadedAppointmentData(): Pair<AppData, AppointmentEntity> {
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
            clients = listOf(clienteAndre),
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

    private fun umQuadroPorVez() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun avancar(millis: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
        val janelas = (
            listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            ).filter { it.isAttachedToWindow }
        janelas.mapNotNull { encontrarRaiz(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun encontrarRaiz(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                encontrarRaiz(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun topOf(label: String): Float =
        roots().asReversed().flatMap { it.walk().toList() }
            .first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label } }
            .boundsInWindow.top

    private fun invokeDismissSemantics() {
        roots().last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
    }

    private fun invokeTapOutsideSheet() {
        val scrim = roots().last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                !node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        } ?: error("nenhum scrim encontrado na janela da folha")
        val ret = scrim.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o toque fora da folha foi recusado" }
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 40) {
            settle()
        }
        assertTrue(message, condition())
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet follows swapped LocalOperationalExecutionState busy state instead of stale instance`() {
        val (data, appointment) = loadedAppointmentData()
        val stateA = OperationalExecutionState()
        val stateB = OperationalExecutionState()
        var activeExecutionState by mutableStateOf<OperationalExecutionState?>(stateA)
        var open by mutableStateOf(true)
        var dismissCount = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides activeExecutionState) {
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

        mostra("Confirmado", "Remarcar horário")
        repeat(5) { settle() }
        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", sheetDialog)
        val topBeforeBack = topOf("Confirmado")

        // Troca o provedor para stateB ocupado mantendo host.busy = false (isola executionState.busy).
        stateB.onBusyChange(true)
        activeExecutionState = stateB
        Snapshot.sendApplyNotifications()
        repeat(3) { settle() }

        sheetDialog!!.onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        assertEquals(
            "a folha não pode deslizar no voltar quando novo executionState está ocupado",
            topBeforeBack,
            topOf("Confirmado"),
            1f,
        )
        assertEquals("voltar não pode fechar RemarcarSheet com novo executionState ocupado", 0, dismissCount)
        assertTrue(open)
        assertTrue(sheetDialog.isShowing)
        mostra("Confirmado", "Remarcar horário")

        invokeDismissSemantics()
        repeat(5) { settle() }
        assertEquals("dismiss não pode fechar RemarcarSheet com novo executionState ocupado", 0, dismissCount)
        assertTrue(open)
        assertTrue(sheetDialog.isShowing)
        mostra("Confirmado", "Remarcar horário")

        // Libera stateB e ocupa stateA: se a folha estivesse presa em stateA, bloquearia o fechamento.
        stateB.onBusyChange(false)
        stateA.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        repeat(3) { settle() }

        val activeDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet ainda aberto ao liberar stateB", activeDialog)
        activeDialog!!.onBackPressedDispatcher.onBackPressed()
        awaitCondition("voltar deve fechar RemarcarSheet quando stateB fica livre mesmo com stateA ocupado") {
            dismissCount == 1 && !open
        }
        naoMostra("Confirmado", "Remarcar horário")
    }

    @Test(timeout = 30_000)
    fun `RemarcarSheet confirmValueChange blocks dismiss and tap outside without starting hide when swapped executionState is busy`() {
        val (data, appointment) = loadedAppointmentData()
        val stateA = OperationalExecutionState()
        val stateB = OperationalExecutionState()
        var activeExecutionState by mutableStateOf<OperationalExecutionState?>(stateA)
        var open by mutableStateOf(true)
        var dismissCount = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides activeExecutionState) {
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

        mostra("Confirmado", "Remarcar horário")
        repeat(5) { settle() }
        val sheetDialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", sheetDialog)
        val topBefore = topOf("Confirmado")

        // confirmValueChange é criado uma vez em rememberSaveable; sem rememberUpdatedState ficaria preso em stateA.
        stateB.onBusyChange(true)
        activeExecutionState = stateB
        Snapshot.sendApplyNotifications()
        repeat(3) { settle() }

        umQuadroPorVez()
        try {
            invokeDismissSemantics()
            repeat(2) { avancar(20) }
            assertEquals(
                "confirmValueChange não pode iniciar hide() no SemanticsActions.Dismiss com stateB ocupado",
                topBefore,
                topOf("Confirmado"),
                1f,
            )
            assertEquals(0, dismissCount)
            assertTrue(open)
            assertTrue(sheetDialog!!.isShowing)

            invokeTapOutsideSheet()
            repeat(2) { avancar(20) }
            assertEquals(
                "confirmValueChange não pode iniciar hide() no toque fora com stateB ocupado",
                topBefore,
                topOf("Confirmado"),
                1f,
            )
            assertEquals(0, dismissCount)
            assertTrue(open)
            assertTrue(sheetDialog.isShowing)
        } finally {
            ShadowChoreographer.setPaused(false)
        }
        settle()
        mostra("Confirmado", "Remarcar horário")

        // Controle discriminativo: com stateB livre e stateA ocupado, toque fora deve fechar a folha.
        stateB.onBusyChange(false)
        stateA.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        repeat(3) { settle() }

        invokeTapOutsideSheet()
        awaitCondition("toque fora deve fechar RemarcarSheet quando stateB fica livre mesmo com stateA ocupado") {
            dismissCount == 1 && !open
        }
        naoMostra("Confirmado", "Remarcar horário")
    }

    @Test(timeout = 30_000)
    fun `captured podeFecharAoVivo reads swapped LocalOperationalExecutionState via rememberUpdatedState`() {
        val stateA = OperationalExecutionState()
        val stateB = OperationalExecutionState()
        val stateC = OperationalExecutionState()
        var activeExecutionState by mutableStateOf<OperationalExecutionState?>(stateA)
        var capturedPodeFecharAoVivo: (() -> Boolean)? = null

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides activeExecutionState) {
                val executionState = LocalOperationalExecutionState.current
                val currentExecutionState by rememberUpdatedState(executionState)
                val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                val fechamento = rememberFechamentoDaFolha(
                    sheetState = sheetState,
                    podeFechar = true,
                    onFechar = {},
                    podeFecharAoVivo = { canDismissRemarcarSheet(currentExecutionState?.busy == true) },
                )
                SideEffect {
                    if (capturedPodeFecharAoVivo == null) {
                        capturedPodeFecharAoVivo = fechamento.podeFecharAoVivo
                    }
                }
            }
        }

        val captured = requireNotNull(capturedPodeFecharAoVivo) { "esperava lambda podeFecharAoVivo inicial" }
        assertTrue("stateA começa livre", captured())

        stateB.onBusyChange(true)
        activeExecutionState = stateB
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("lambda retida deve enxergar stateB.busy == true sem depender do SideEffect", captured())

        activeExecutionState = null
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue("lambda retida deve enxergar null como não ocupado sem ficar presa em stateB", captured())

        activeExecutionState = stateC
        Snapshot.sendApplyNotifications()
        settle()
        assertTrue("lambda retida deve enxergar stateC livre mesmo com stateB ainda ocupado", captured())

        stateB.onBusyChange(false)
        stateC.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse("lambda retida deve enxergar stateC.busy == true", captured())
    }
}
