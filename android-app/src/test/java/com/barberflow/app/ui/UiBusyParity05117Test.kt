package com.barberflow.app.ui

import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.ScheduleConflictKind
import com.barberflow.app.SettingsPanel
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.NovoAgendamentoScreen
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.formatTimeBlockForPanel
import com.barberflow.app.scheduleConflictMessage
import com.barberflow.app.scheduleConflictTitle
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.ScreenColumn
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Regressões de paridade visual e fechamento síncrono do lote `05117-busy-visual-parity` (L3a):
 * - `SettingsPanel`: `confirmRevoke` e `confirmDiscardExit` desabilitam botões com
 *   `executionState.busy = true` (mesmo com `hostBusy = false`), guardam `onDismissRequest` com
 *   `!isBusyNow()` e reabilitam ao liberar.
 * - `TeamSchedulePanel`: os 5 `AlertDialog`s (`RemoveWorkingHours` sem/com conflito, `SaveDraft`,
 *   `SaveBlock` e `ScheduleRemove`) desabilitam `confirmButton` e `dismissButton` com
 *   `executionState.busy = true`, bloqueiam `inFlight` no quadro 1 e reabilitam ao liberar.
 * - `ClienteDetalheSheet` e `ClienteEditarSheet`: guardas de fechamento do `ModalBottomSheet`
 *   (`confirmValueChange`, `podeFecharAoVivo`, `onFechar`, `passoAnterior`) bloqueiam janela de
 *   1 quadro com `executionState.inFlight = true` sem travar após recomposição alheia.
 * - `OperationalApp.kt` + `NovoAgendamentoScreen`: `key(destination)` preserva rascunho na
 *   rotação com os mesmos args e recria com o novo horário ao mudar `time` (`10:00` -> `14:00`).
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class UiBusyParity05117Test : ClientesSheetHarness() {

    private val monday: LocalDate = LocalDate.of(2031, 2, 3)
    private val bookingNowMs: Long = epoch(monday, 8, 0)
    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private val carlos = cliente("Carlos Souza", "(34) 99702-9999")
    private val professional = ProfessionalEntity("p1", "Rafael", active = true)
    private val service = ServiceEntity("s1", "Corte", 30, 4_500L, active = true)
    private val client = ClientEntity("c1", "Renato Duarte", "34991110001")
    private val mondayHours = WorkingHoursEntity(
        "w1",
        "p1",
        monday.dayOfWeek.value,
        9 * 60,
        18 * 60,
    )
    private val editMonDesc = "Editar horário de Segunda-feira, 09:00–18:00"
    private val removeMonDesc = "Remover horário de Segunda-feira, 09:00–18:00"

    @After
    fun restoreClockAndDestroyUiFirst() {
        agendaNowEpochMs = System::currentTimeMillis
        // Destroi a Activity antes de ClientesSheetHarness.fechaBanco() fechar o Room em memoria.
        fechaHarness()
    }

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private fun mainRoot(): SemanticsNode = roots().first()

    private fun dialogRoot(): SemanticsNode {
        val currentRoots = roots()
        check(currentRoots.size >= 2) {
            "esperava diálogo aberto; janelas=${currentRoots.size}; textos=${texts()}"
        }
        return currentRoots.last()
    }

    private fun textsIn(root: SemanticsNode): List<String> =
        root.walk().toList().flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }

    private fun findButtonInOrNull(root: SemanticsNode, label: String): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == label }
                }
        }

    private fun findButtonIn(root: SemanticsNode, label: String): SemanticsNode =
        findButtonInOrNull(root, label)
            ?: error("nenhum botão '$label' encontrado; textos=${textsIn(root)}")

    private fun findButtonByDescInOrNull(root: SemanticsNode, description: String): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it == description }
        }

    private fun findVerticalScrollableOrNull(root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun scrollMainToNode(find: (SemanticsNode) -> SemanticsNode?): SemanticsNode {
        for (i in 0 until 25) {
            val root = mainRoot()
            val maxBottom = root.boundsInRoot.bottom
            val found = find(root) ?: break
            val bounds = found.boundsInRoot
            if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                return found
            }
            val scrollable = findVerticalScrollableOrNull(root) ?: return found
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val delta = if (bounds.top < 0f) {
                -minOf(240f, axis.value())
            } else {
                minOf(240f, axis.maxValue() - axis.value())
            }
            if (delta == 0f) return found
            if (scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, delta) != true) {
                return found
            }
            repeat(3) { settle() }
        }
        return find(mainRoot())
            ?: error("botão não encontrado na janela principal; textos=${textsIn(mainRoot())}")
    }

    private fun scrollMainToButton(label: String): SemanticsNode =
        scrollMainToNode { root -> findButtonInOrNull(root, label) }

    private fun scrollMainToButtonByDesc(description: String): SemanticsNode =
        scrollMainToNode { root -> findButtonByDescInOrNull(root, description) }

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == label }
                }
        } ?: error("campo '$label' não encontrado; textos=${texts()}")

    private fun setTextField(label: String, value: String) {
        val node = findEditableField(label)
        val ok = node.config.getOrNull(SemanticsActions.SetText)?.action
            ?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        assertTrue("campo '$label' recusou '$value'", ok)
        settle()
    }

    private fun invokeOnClickDirectly(node: SemanticsNode) {
        node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
    }

    private fun pressTopDialogBack() {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava diálogo aberto para acionar onDismissRequest", dialog)
        dialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    private fun awaitDialogWithTitle(title: String) {
        esperar("diálogo '$title' abriu") {
            roots().size >= 2 && textsIn(dialogRoot()).contains(title)
        }
    }

    private fun dialogoDaFolha(): ComponentDialog {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", dialog)
        return dialog!!
    }

    private fun alturaDe(texto: String): Float =
        dialogRoot().walk()
            .first {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == texto }
            }
            .boundsInWindow.top

    private fun dispararDismiss() {
        val acoes = dialogRoot().walk()
            .mapNotNull { it.config.getOrNull(SemanticsActions.Dismiss)?.action }
            .toList()
        assertTrue("esperava nó com SemanticsActions.Dismiss na folha", acoes.isNotEmpty())
        acoes.forEach { it.invoke() }
        settle()
    }

    private fun assertDialogBusyParity(
        dialogTitle: String,
        confirmLabel: String,
        dismissLabel: String,
        exec: OperationalExecutionState,
        callsBefore: Int,
        callsCount: () -> Int,
        extraBusyCheck: ((Boolean) -> Unit)? = null,
    ) {
        assertTrue(
            "[$dialogTitle] '$confirmLabel' deve iniciar habilitado",
            findButtonIn(dialogRoot(), confirmLabel).isEnabled(),
        )
        assertTrue(
            "[$dialogTitle] '$dismissLabel' deve iniciar habilitado",
            findButtonIn(dialogRoot(), dismissLabel).isEnabled(),
        )

        // Janela de 1 quadro: apenas inFlight = true (host.busy/busy=false e exec.busy=false).
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        invokeOnClickDirectly(findButtonIn(dialogRoot(), confirmLabel))
        invokeOnClickDirectly(findButtonIn(dialogRoot(), dismissLabel))
        pressTopDialogBack()
        assertTrue("[$dialogTitle] deve seguir aberto com inFlight=true", roots().size >= 2)
        assertTrue(textsIn(dialogRoot()).contains(dialogTitle))
        assertEquals(
            "[$dialogTitle] não pode executar com inFlight=true",
            callsBefore,
            callsCount(),
        )

        // Paridade visual: executionState.busy = true desabilita ambos os botões.
        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val confirmBusy = findButtonIn(dialogRoot(), confirmLabel)
        val dismissBusy = findButtonIn(dialogRoot(), dismissLabel)
        assertFalse(
            "[$dialogTitle] '$confirmLabel' deve desabilitar com executionState.busy=true",
            confirmBusy.isEnabled(),
        )
        assertFalse(
            "[$dialogTitle] '$dismissLabel' deve desabilitar com executionState.busy=true",
            dismissBusy.isEnabled(),
        )
        extraBusyCheck?.invoke(true)

        invokeOnClickDirectly(confirmBusy)
        invokeOnClickDirectly(dismissBusy)
        pressTopDialogBack()
        assertTrue(
            "[$dialogTitle] deve seguir aberto com executionState.busy=true",
            roots().size >= 2,
        )
        assertTrue(textsIn(dialogRoot()).contains(dialogTitle))
        assertEquals(
            "[$dialogTitle] não pode executar com exec.busy=true",
            callsBefore,
            callsCount(),
        )

        // Libera executionState.busy: ambos reabilitam e dismiss fecha normalmente.
        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        val confirmIdle = findButtonIn(dialogRoot(), confirmLabel)
        val dismissIdle = findButtonIn(dialogRoot(), dismissLabel)
        assertTrue(
            "[$dialogTitle] '$confirmLabel' deve reabilitar ao liberar executionState.busy",
            confirmIdle.isEnabled(),
        )
        assertTrue(
            "[$dialogTitle] '$dismissLabel' deve reabilitar ao liberar executionState.busy",
            dismissIdle.isEnabled(),
        )
        extraBusyCheck?.invoke(false)

        tocar(dismissIdle, dismissLabel)
        esperar("[$dialogTitle] deve fechar após liberar executionState.busy") {
            roots().size == 1
        }
    }

    private fun showTeamPanel(
        exec: OperationalExecutionState,
        localBusyState: () -> Boolean,
        onLocalBusyChange: (Boolean) -> Unit,
        executeCalls: AtomicInteger,
    ) {
        mostrar {
            val scope = rememberCoroutineScope()
            val runExecute = remember(scope) {
                operationalExecute(
                    scope = scope,
                    onBusyChange = onLocalBusyChange,
                    onFeedback = { _, _ -> },
                )
            }
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                ScreenColumn {
                    TeamSchedulePanel(
                        db = db,
                        professionals = listOf(professional),
                        zone = zone,
                        busy = localBusyState(),
                        execute = { block ->
                            executeCalls.incrementAndGet()
                            runExecute(block)
                        },
                        initialProfessionalId = professional.id,
                    )
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun `SettingsPanel confirmRevoke disables both buttons when executionState busy is true`() {
        runBlocking {
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(metricsConsent = true),
            )
        }
        val exec = OperationalExecutionState()
        var executeCalls = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    SettingsPanel(
                        db = db,
                        onBack = {},
                        hostBusy = false,
                        hostExecute = { executeCalls++ },
                    )
                }
            }
        }

        esperar("esperava Mensagens carregada") {
            textsIn(mainRoot()).contains("Mais opções")
        }
        tocar(scrollMainToButton("Mais opções"), "Mais opções")
        val consentLabel = "Autorizo guardar estas contagens neste aparelho."
        esperar("esperava opção de contagens visível") {
            findButtonInOrNull(mainRoot(), consentLabel) != null
        }
        tocar(scrollMainToButton(consentLabel), consentLabel)
        awaitDialogWithTitle("Desativar e apagar contagens?")

        assertDialogBusyParity(
            dialogTitle = "Desativar e apagar contagens?",
            confirmLabel = "Desativar e apagar",
            dismissLabel = "Manter contagens",
            exec = exec,
            callsBefore = 0,
            callsCount = { executeCalls },
        )
    }

    @Test(timeout = 30_000)
    fun `SettingsPanel confirmDiscardExit disables buttons when executionState busy is true`() {
        val exec = OperationalExecutionState()
        var backCalls = 0

        val launched = mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    SettingsPanel(
                        db = db,
                        onBack = { backCalls++ },
                        hostBusy = false,
                        hostExecute = {},
                    )
                }
            }
        }

        esperar("esperava Mensagens carregada") {
            textsIn(mainRoot()).contains("Salvar nome")
        }
        setTextField("Nome do salão", "Salão Paridade")
        esperar("esperava indicação de alteração não salva") {
            textsIn(mainRoot()).contains("Alteração não salva")
        }
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitDialogWithTitle("Sair sem salvar?")

        assertDialogBusyParity(
            dialogTitle = "Sair sem salvar?",
            confirmLabel = "Sair sem salvar",
            dismissLabel = "Continuar editando",
            exec = exec,
            callsBefore = 0,
            callsCount = { backCalls },
        )
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel RemoveWorkingHours without conflict disables both buttons while busy`() {
        agendaNowEpochMs = { bookingNowMs }
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
        }
        val exec = OperationalExecutionState()
        var localBusy by mutableStateOf(false)
        val executeCalls = AtomicInteger(0)
        showTeamPanel(exec, { localBusy }, { localBusy = it }, executeCalls)

        esperar("botão de remover horário carregou") {
            findButtonByDescInOrNull(mainRoot(), removeMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(removeMonDesc), removeMonDesc)
        awaitDialogWithTitle("Confirmar remoção")
        esperar("consulta de conflito terminou") { !localBusy }

        assertDialogBusyParity(
            dialogTitle = "Confirmar remoção",
            confirmLabel = "Remover",
            dismissLabel = "Cancelar",
            exec = exec,
            callsBefore = executeCalls.get(),
            callsCount = executeCalls::get,
        )
        assertEquals(1, runBlocking { db.dao().allWorkingHours().size })
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel RemoveWorkingHours with conflict disables both buttons while busy`() {
        agendaNowEpochMs = { bookingNowMs }
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
            db.dao().insertAppointment(
                AppointmentEntity(
                    "a1",
                    client.id,
                    professional.id,
                    service.id,
                    epoch(monday, 10, 0),
                    epoch(monday, 10, 30),
                    "CONFIRMED",
                ),
            )
        }
        val exec = OperationalExecutionState()
        var localBusy by mutableStateOf(false)
        val executeCalls = AtomicInteger(0)
        showTeamPanel(exec, { localBusy }, { localBusy = it }, executeCalls)

        esperar("botão de remover horário carregou") {
            findButtonByDescInOrNull(mainRoot(), removeMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(removeMonDesc), removeMonDesc)
        val title = scheduleConflictTitle(ScheduleConflictKind.REMOVE_HOURS)
        awaitDialogWithTitle(title)
        assertTrue(
            textsIn(dialogRoot()).contains(
                scheduleConflictMessage(ScheduleConflictKind.REMOVE_HOURS, 1),
            ),
        )
        esperar("consulta de conflito terminou") { !localBusy }

        assertDialogBusyParity(
            dialogTitle = title,
            confirmLabel = "Confirmar",
            dismissLabel = "Voltar",
            exec = exec,
            callsBefore = executeCalls.get(),
            callsCount = executeCalls::get,
        )
        assertEquals(1, runBlocking { db.dao().allWorkingHours().size })
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel SaveDraft conflict dialog disables both buttons while busy`() {
        agendaNowEpochMs = { bookingNowMs }
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(mondayHours)
            db.dao().insertAppointment(
                AppointmentEntity(
                    "a1",
                    client.id,
                    professional.id,
                    service.id,
                    epoch(monday, 12, 0),
                    epoch(monday, 12, 30),
                    "CONFIRMED",
                ),
            )
        }
        val exec = OperationalExecutionState()
        var localBusy by mutableStateOf(false)
        val executeCalls = AtomicInteger(0)
        showTeamPanel(exec, { localBusy }, { localBusy = it }, executeCalls)

        esperar("botão de editar horário carregou") {
            findButtonByDescInOrNull(mainRoot(), editMonDesc) != null
        }
        tocar(scrollMainToButtonByDesc(editMonDesc), editMonDesc)
        tocar(scrollMainToButton("Tem intervalo?"), "Tem intervalo?")
        tocar(scrollMainToButton("Salvar alteração"), "Salvar alteração")
        val title = scheduleConflictTitle(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS)
        awaitDialogWithTitle(title)
        assertTrue(
            textsIn(dialogRoot()).contains(
                scheduleConflictMessage(ScheduleConflictKind.SHORTEN_OR_CHANGE_HOURS, 1),
            ),
        )
        esperar("consulta de conflito terminou") { !localBusy }

        assertDialogBusyParity(
            dialogTitle = title,
            confirmLabel = "Confirmar",
            dismissLabel = "Voltar",
            exec = exec,
            callsBefore = executeCalls.get(),
            callsCount = executeCalls::get,
        )
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel SaveBlock conflict dialog disables both buttons while busy`() {
        agendaNowEpochMs = { bookingNowMs }
        runBlocking {
            db.dao().saveClient(client)
            db.dao().saveService(service)
            db.dao().saveProfessional(professional)
            db.dao().insertAppointment(
                AppointmentEntity(
                    "a1",
                    client.id,
                    professional.id,
                    service.id,
                    epoch(monday, 10, 0),
                    epoch(monday, 10, 30),
                    "CONFIRMED",
                ),
            )
        }
        val exec = OperationalExecutionState()
        var localBusy by mutableStateOf(false)
        val executeCalls = AtomicInteger(0)
        showTeamPanel(exec, { localBusy }, { localBusy = it }, executeCalls)

        tocar(scrollMainToButton("Folgas e bloqueios"), "Folgas e bloqueios")
        esperar("time_blocks carregou") {
            textsIn(mainRoot()).contains("Nenhuma folga ou bloqueio cadastrado.")
        }
        tocar(scrollMainToButton("Salvar bloqueio"), "Salvar bloqueio")
        val title = scheduleConflictTitle(ScheduleConflictKind.BLOCK)
        awaitDialogWithTitle(title)
        assertTrue(
            textsIn(dialogRoot()).contains(scheduleConflictMessage(ScheduleConflictKind.BLOCK, 1)),
        )
        esperar("consulta de conflito terminou") { !localBusy }

        assertDialogBusyParity(
            dialogTitle = title,
            confirmLabel = "Confirmar",
            dismissLabel = "Voltar",
            exec = exec,
            callsBefore = executeCalls.get(),
            callsCount = executeCalls::get,
        )
        assertTrue(runBlocking { db.dao().allTimeBlocks() }.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `TeamSchedulePanel ScheduleRemove dialog and trigger disable while executionState busy`() {
        agendaNowEpochMs = { bookingNowMs }
        val block = TimeBlockEntity(
            id = "tb1",
            professionalId = professional.id,
            startsAtEpochMs = epoch(monday, 0, 0),
            endsAtEpochMs = epoch(monday.plusDays(1), 0, 0),
            reason = "Folga — dia inteiro",
        )
        val removeBlockDesc = formatTimeBlockForPanel(block, zone).removeContentDescription
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveTimeBlock(block)
        }
        val exec = OperationalExecutionState()
        var localBusy by mutableStateOf(false)
        val executeCalls = AtomicInteger(0)
        showTeamPanel(exec, { localBusy }, { localBusy = it }, executeCalls)

        tocar(scrollMainToButton("Folgas e bloqueios"), "Folgas e bloqueios")
        esperar("botão Remover bloqueio carregou") {
            findButtonByDescInOrNull(mainRoot(), removeBlockDesc) != null
        }
        tocar(scrollMainToButtonByDesc(removeBlockDesc), removeBlockDesc)
        awaitDialogWithTitle("Confirmar remoção")

        assertDialogBusyParity(
            dialogTitle = "Confirmar remoção",
            confirmLabel = "Remover",
            dismissLabel = "Cancelar",
            exec = exec,
            callsBefore = executeCalls.get(),
            callsCount = executeCalls::get,
            extraBusyCheck = { isBusy ->
                val trigger = findButtonByDescInOrNull(mainRoot(), removeBlockDesc)
                assertNotNull("esperava botão '$removeBlockDesc' atrás do diálogo", trigger)
                assertEquals(!isBusy, trigger!!.isEnabled())
            },
        )
        assertEquals(1, runBlocking { db.dao().allTimeBlocks().size })
    }

    @Test(timeout = 30_000)
    fun `ClienteDetalheSheet blocks dismiss, back and passoAnterior during 1-frame inFlight`() {
        val conversaBruno = conversa(
            "b1",
            "Bruno Lima",
            bruno,
            paused = true,
            pausedAt = at("08:58"),
        )
        semear(listOf(bruno, carlos), listOf(conversaBruno))
        val detalhe = detalheDe("Bruno Lima")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        val exec = OperationalExecutionState()
        var aberta by mutableStateOf(true)
        var fechou = 0
        var tick by mutableIntStateOf(0)

        mostrar {
            val recomposicaoExtra = tick
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                if (aberta && recomposicaoExtra >= 0) {
                    ClienteDetalheSheet(
                        detalhe = detalhe,
                        candidatos = candidatos,
                        acoes = acoes,
                        bindings = bindings,
                        host = hostAgora(),
                        onFechar = {
                            fechou++
                            aberta = false
                        },
                        onEditar = {},
                        onBloqueou = { _, _ -> },
                    )
                }
            }
        }

        repeat(5) { settle() }
        val folha = dialogoDaFolha()
        val topAntes = alturaDe("Bruno Lima")

        // Janela de 1 quadro em DETALHE: inFlight=true com host.busy=false e exec.busy=false.
        exec.inFlight.set(true)
        assertFalse(exec.busy)
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(topAntes, alturaDe("Bruno Lima"), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        dispararDismiss()
        assertEquals(topAntes, alturaDe("Bruno Lima"), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        // Recomposição alheia durante inFlight=true não pode travar fechamento após liberar.
        tick++
        Snapshot.sendApplyNotifications()
        settle()
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, fechou)
        assertTrue(aberta)

        // Libera e entra em CORRIGIR para validar passoAnterior com inFlight=true.
        exec.inFlight.set(false)
        tocar(nodeWithDescription("Corrigir conversa Bruno Lima"), "Corrigir")
        mostra(ClientesTextos.CORRIGIR_TITULO)

        exec.inFlight.set(true)
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra(ClientesTextos.CORRIGIR_TITULO)
        naoMostra(ClientesTextos.ESCOLHER_CLIENTE_TEXTO)

        // Libera e entra em ESCOLHER para validar passoAnterior com inFlight=true.
        exec.inFlight.set(false)
        clicar(ClientesTextos.OUTRO_CLIENTE)
        mostra(ClientesTextos.ESCOLHER_CLIENTE_TEXTO)

        exec.inFlight.set(true)
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra(ClientesTextos.ESCOLHER_CLIENTE_TEXTO)

        // Controle: libera inFlight e recua ESCOLHER -> CORRIGIR -> DETALHE -> fecha.
        exec.inFlight.set(false)
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra(ClientesTextos.CORRIGIR_TITULO)

        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        naoMostra(ClientesTextos.CORRIGIR_TITULO)
        mostra(ClientesTextos.SECAO_ROBO)

        folha.onBackPressedDispatcher.onBackPressed()
        esperar("voltar deve fechar ClienteDetalheSheet após liberar inFlight") {
            fechou == 1 && !aberta
        }
        assertEquals(1, fechou)
        assertFalse(aberta)
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet blocks dismiss and back during 1-frame inFlight without sticking`() {
        semear(listOf(bruno))
        val todos = clientesNoBanco.toList()
        val exec = OperationalExecutionState()
        var aberta by mutableStateOf(true)
        var fechou = 0
        var tick by mutableIntStateOf(0)

        mostrar {
            val recomposicaoExtra = tick
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                if (aberta && recomposicaoExtra >= 0) {
                    ClienteEditarSheet(
                        cliente = bruno,
                        clientes = todos,
                        nomeNoWhatsApp = null,
                        conversasDoCliente = emptyList(),
                        remocao = PodeRemover.Pode,
                        zone = zone,
                        db = db,
                        acoes = acoes,
                        host = hostAgora(),
                        onFechar = {
                            fechou++
                            aberta = false
                        },
                        onUsarCliente = {},
                    )
                }
            }
        }

        repeat(5) { settle() }
        val folha = dialogoDaFolha()
        val topAntes = alturaDe(ClientesTextos.EDITAR_TITULO)

        exec.inFlight.set(true)
        assertFalse(exec.busy)
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(topAntes, alturaDe(ClientesTextos.EDITAR_TITULO), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        dispararDismiss()
        assertEquals(topAntes, alturaDe(ClientesTextos.EDITAR_TITULO), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        // Recomposição alheia durante inFlight=true não pode deixar podeFecharAgora preso em false.
        tick++
        Snapshot.sendApplyNotifications()
        settle()
        folha.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(0, fechou)
        assertTrue(aberta)

        exec.inFlight.set(false)
        folha.onBackPressedDispatcher.onBackPressed()
        esperar("voltar deve fechar ClienteEditarSheet após liberar inFlight") {
            fechou == 1 && !aberta
        }
        assertEquals(1, fechou)
        assertFalse(aberta)
    }

    @Test(timeout = 30_000)
    fun `OperationalApp wraps NovoAgendamentoScreen in key(destination) and updates time`() {
        val moduleDir = listOf(File("."), File("android-app"))
            .first { File(it, "src/main/AndroidManifest.xml").isFile }
        val operationalApp = File(
            moduleDir,
            "src/main/java/com/barberflow/app/OperationalApp.kt",
        ).readText()
        val keyPattern = Regex(
            """is\s+Destination\.NovoAgendamento\s*->\s*""" +
                """key\(destination\)\s*\{\s*NovoAgendamentoScreen\(""",
        )
        assertTrue(
            "OperationalApp.kt deve envolver NovoAgendamentoScreen em key(destination)",
            keyPattern.containsMatchIn(operationalApp),
        )

        agendaNowEpochMs = { bookingNowMs }
        val fabio = ProfessionalEntity("p1", "Fabio", active = true)
        val link = ProfessionalServiceEntity("p1", "s1")
        val dataState = AppData(
            services = listOf(service),
            professionals = listOf(fabio),
            clients = listOf(client),
            appointments = emptyList(),
            workingHours = listOf(mondayHours),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(link),
        )
        var args by mutableStateOf(
            Destination.NovoAgendamento(
                date = monday.toString(),
                time = "10:00",
                professionalId = "p1",
            ),
        )

        mostrar {
            CompositionLocalProvider(LocalStoreZoneLoaded provides true) {
                key(args) {
                    NovoAgendamentoScreen(
                        db = db,
                        data = dataState,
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
        }

        esperar("esperava horário inicial 10:00 no resumo") {
            texts().any { it.contains("10:00 às 10:30") }
        }
        assertFalse(texts().any { it.contains("14:00 às 14:30") })

        clicar("Renato Duarte")
        mostra("Trocar")
        assertTrue(clickableWithText("Confirmar agendamento").isEnabled())

        // Rotação com o mesmo Destination preserva o rascunho.
        recriar()
        mostra("Trocar")
        assertTrue(texts().any { it.contains("10:00 às 10:30") })
        assertTrue(clickableWithText("Confirmar agendamento").isEnabled())

        // Troca de Destination (ex.: deep link) recria a tela com o novo horário inicial.
        args = Destination.NovoAgendamento(
            date = monday.toString(),
            time = "14:00",
            professionalId = "p1",
        )
        Snapshot.sendApplyNotifications()
        settle()

        esperar("esperava novo horário inicial 14:00 no resumo") {
            texts().any { it.contains("14:00 às 14:30") }
        }
        assertFalse(
            "resumo não deve manter 10:00 após trocar Destination.NovoAgendamento",
            texts().any { it.contains("10:00 às 10:30") },
        )
        naoMostra("Trocar")
    }
}
