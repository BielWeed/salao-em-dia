package com.barberflow.app.ui

import android.content.Context
import androidx.activity.ComponentDialog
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
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.BarbeariaScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.barbeariaNowEpochMs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val OLD_FAILURE_05115 = "Falha da instância anterior"
private const val NEW_FAILURE_05115 = "Falha da nova instância"

/**
 * Regressões do achado `8aeea772` (lote `05115-barbearia-updatedstate`):
 * - `BarbeariaServiceEditorSheet` e `BarbeariaNewProfessionalSheet` precisam ler o
 *   `LocalOperationalExecutionState` vivo via `rememberUpdatedState` dentro de
 *   `confirmValueChange` (lambda retido por `rememberModalBottomSheetState`), `closeSheet`,
 *   `requestCloseSheet` e `podeFecharAoVivo`.
 * - `BarbeariaSheetEffects` precisa chamar `claimFailure()` na instância atual de
 *   `LocalOperationalExecutionState` após suspender em `withContext(Dispatchers.IO)` mesmo quando
 *   `failureSeq` permanece igual e o `LaunchedEffect` não é reiniciado.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class BarbeariaUpdatedState05115Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long =
        LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val queueLock = Any()
    private var pauseQueries = false
    private val pendingQueries = ConcurrentLinkedQueue<Runnable>()
    private val queryQueued = AtomicBoolean(false)

    private var db: AppDatabase? = null
    private var extraDb: AppDatabase? = null
    private var extraExecutor: ExecutorService? = null

    @Before
    fun preparaAmbiente() {
        synchronized(queueLock) {
            pauseQueries = false
            pendingQueries.clear()
        }
        queryQueued.set(false)
        barbeariaNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        drainPendingQueries(extraExecutor)
        fechaHarness()
        barbeariaNowEpochMs = System::currentTimeMillis
        db?.let { runCatching { it.close() } }
        db = null
        extraDb?.let { runCatching { it.close() } }
        extraDb = null
        extraExecutor?.let { runCatching { it.shutdownNow() } }
        extraExecutor = null
    }

    private fun openInMemoryDb(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }

    private fun openPausableDb(): Pair<AppDatabase, ExecutorService> {
        val backingExecutor = Executors.newSingleThreadExecutor().also { extraExecutor = it }
        val pausableExecutor = Executor { command ->
            val queued = synchronized(queueLock) {
                if (pauseQueries) {
                    pendingQueries.add(command)
                    queryQueued.set(true)
                    true
                } else {
                    false
                }
            }
            if (!queued) {
                backingExecutor.execute(command)
            }
        }
        val openedDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryExecutor(pausableExecutor)
            .setTransactionExecutor(pausableExecutor)
            .build()
        extraDb = openedDb
        openedDb.openHelper.writableDatabase
        return openedDb to backingExecutor
    }

    private fun drainPendingQueries(executor: ExecutorService?) {
        val drained = synchronized(queueLock) {
            pauseQueries = false
            buildList {
                while (true) {
                    add(pendingQueries.poll() ?: break)
                }
            }
        }
        if (executor != null && !executor.isShutdown) {
            drained.forEach { task -> runCatching { executor.execute(task) } }
        }
    }

    private fun readyAppData(): AppData = AppData(
        services = listOf(ServiceEntity("s1", "Corte", 30, 3_500L, active = true)),
        professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
        clients = emptyList(),
        appointments = emptyList(),
        workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)),
        timeBlocks = emptyList(),
        messagingBindings = emptyList(),
        botSettings = null,
        zone = zone,
        professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
    )

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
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
        val ok = node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(value))
            ?: error("campo '$label' não aceita SetText")
        assertTrue("campo '$label' recusou texto '$value'", ok)
        settle()
    }

    private fun activeSheetDialog(): ComponentDialog {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", dialog)
        return dialog!!
    }

    private fun topOf(label: String): Float = clickableWithText(label).boundsInWindow.top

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

    @Test(timeout = 30_000)
    fun `BarbeariaServiceEditorSheet confirmValueChange reads new busy LocalOperationalExecutionState`() {
        val database = openInMemoryDb()
        val stateA = OperationalExecutionState()
        val stateB = OperationalExecutionState().apply { onBusyChange(true) }
        val stateC = OperationalExecutionState().apply { onBusyChange(true) }
        val stateD = OperationalExecutionState()
        var currentState by mutableStateOf<OperationalExecutionState?>(stateA)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides currentState) {
                BarbeariaScreen(
                    db = database,
                    data = readyAppData(),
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
        mostra("Editar serviço", "Salvar serviço", "Cancelar")

        val sheetDialog = activeSheetDialog()
        repeat(3) { settle() }
        val topBefore = topOf("Salvar serviço")

        // Troca para nova instância ocupada mantendo stateA.busy=false e host.busy=false.
        currentState = stateB
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("Cancelar deve enxergar novo executionState.busy=true", sheetDialog.isShowing)
        mostra("Editar serviço", "Salvar serviço")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals(topBefore, topOf("Salvar serviço"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) deve enxergar novo executionState.busy=true", sheetDialog.isShowing)
        mostra("Editar serviço", "Salvar serviço")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals(topBefore, topOf("Salvar serviço"), 1f)

        // Com alterações não salvas: troca para outra instância ocupada não pode abrir "Sair sem salvar?".
        stateB.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        setTextField("Nome do serviço", "Corte degradê")
        val topAfterEdit = topOf("Salvar serviço")

        currentState = stateC
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue(sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Editar serviço", "Salvar serviço")
        assertEquals(topAfterEdit, topOf("Salvar serviço"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) não pode abrir Sair sem salvar com novo executionState.busy=true", sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Editar serviço", "Salvar serviço")
        assertEquals(topAfterEdit, topOf("Salvar serviço"), 1f)

        // Controle: trocando para stateD livre (enquanto stateC segue busy=true), o descarte volta a abrir e fechar.
        currentState = stateD
        Snapshot.sendApplyNotifications()
        settle()

        dismissSheetViaSemantics()
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")

        tapOutsideSheet()
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Sair sem salvar")
        awaitCondition("Sair sem salvar deve fechar folha de serviço após troca para executionState livre") {
            texts().none { it == "Editar serviço" }
        }
        naoMostra("Editar serviço", "Salvar serviço")
    }

    @Test(timeout = 30_000)
    fun `BarbeariaNewProfessionalSheet confirmValueChange reads new busy LocalOperationalExecutionState`() {
        val database = openInMemoryDb()
        val stateA = OperationalExecutionState()
        val stateB = OperationalExecutionState().apply { onBusyChange(true) }
        val stateC = OperationalExecutionState().apply { onBusyChange(true) }
        val stateD = OperationalExecutionState()
        var currentState by mutableStateOf<OperationalExecutionState?>(stateA)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides currentState) {
                BarbeariaScreen(
                    db = database,
                    data = readyAppData(),
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        mostra("Serviços", "Equipe", "Rafael")
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Adicionar profissional", "Cancelar")

        val sheetDialog = activeSheetDialog()
        repeat(3) { settle() }
        val topBefore = topOf("Adicionar profissional")

        // Troca para nova instância ocupada mantendo stateA.busy=false e host.busy=false.
        currentState = stateB
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("Cancelar deve enxergar novo executionState.busy=true", sheetDialog.isShowing)
        mostra("Novo profissional", "Adicionar profissional")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals(topBefore, topOf("Adicionar profissional"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) deve enxergar novo executionState.busy=true", sheetDialog.isShowing)
        mostra("Novo profissional", "Adicionar profissional")
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        assertEquals(topBefore, topOf("Adicionar profissional"), 1f)

        // Com alterações não salvas: troca para outra instância ocupada não pode abrir "Sair sem salvar?".
        stateB.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        setTextField("Nome do profissional", "Lucas Souza")
        val topAfterEdit = topOf("Adicionar profissional")

        currentState = stateC
        Snapshot.sendApplyNotifications()
        settle()

        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue(sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Novo profissional", "Adicionar profissional")
        assertEquals(topAfterEdit, topOf("Adicionar profissional"), 1f)

        dismissSheetViaSemantics()
        tapOutsideSheet()
        assertTrue("confirmValueChange(Hidden) não pode abrir Sair sem salvar com novo executionState.busy=true", sheetDialog.isShowing)
        naoMostra("Sair sem salvar?", "Sair sem salvar")
        mostra("Novo profissional", "Adicionar profissional")
        assertEquals(topAfterEdit, topOf("Adicionar profissional"), 1f)

        // Controle: trocando para stateD livre (enquanto stateC segue busy=true), o descarte volta a abrir e fechar.
        currentState = stateD
        Snapshot.sendApplyNotifications()
        settle()

        dismissSheetViaSemantics()
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")

        tapOutsideSheet()
        mostra("Sair sem salvar?", "Sair sem salvar", "Continuar editando")
        clicar("Sair sem salvar")
        awaitCondition("Sair sem salvar deve fechar folha de novo profissional após troca para executionState livre") {
            texts().none { it == "Novo profissional" }
        }
        naoMostra("Novo profissional", "Adicionar profissional")
    }

    @Test(timeout = 30_000)
    fun `sheets opened with null LocalOperationalExecutionState block dismiss after swap to busy state`() {
        val database = openInMemoryDb()
        val busyState = OperationalExecutionState().apply { onBusyChange(true) }
        var currentState by mutableStateOf<OperationalExecutionState?>(null)

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides currentState) {
                BarbeariaScreen(
                    db = database,
                    data = readyAppData(),
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = {},
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        // 1) Folha de edição de serviço aberta com executionState = null -> busyState -> null.
        mostra("Serviços", "Corte")
        clicar("Corte")
        mostra("Editar serviço", "Salvar serviço", "Cancelar")
        val serviceDialog = activeSheetDialog()
        repeat(3) { settle() }
        val serviceTopBefore = topOf("Salvar serviço")

        currentState = busyState
        Snapshot.sendApplyNotifications()
        settle()

        dismissSheetViaSemantics()
        tapOutsideSheet()
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("folha de serviço aberta com null precisa bloquear dismiss após troca para busyState", serviceDialog.isShowing)
        assertEquals(serviceTopBefore, topOf("Salvar serviço"), 1f)

        currentState = null
        Snapshot.sendApplyNotifications()
        settle()
        dismissSheetViaSemantics()
        awaitCondition("folha de serviço deve fechar após voltar executionState para null") {
            texts().none { it == "Editar serviço" }
        }

        // 2) Folha de novo profissional aberta com executionState = null -> busyState -> null.
        tocar(nodeWithDescription("Adicionar profissional"), "Adicionar profissional")
        mostra("Novo profissional", "Adicionar profissional", "Cancelar")
        val proDialog = activeSheetDialog()
        repeat(3) { settle() }
        val proTopBefore = topOf("Adicionar profissional")

        currentState = busyState
        Snapshot.sendApplyNotifications()
        settle()

        dismissSheetViaSemantics()
        tapOutsideSheet()
        invokeOnClickDirectly(clickableWithText("Cancelar"))
        assertTrue("folha de novo profissional aberta com null precisa bloquear dismiss após troca para busyState", proDialog.isShowing)
        assertEquals(proTopBefore, topOf("Adicionar profissional"), 1f)

        currentState = null
        Snapshot.sendApplyNotifications()
        settle()
        dismissSheetViaSemantics()
        awaitCondition("folha de novo profissional deve fechar após voltar executionState para null") {
            texts().none { it == "Novo profissional" }
        }
    }

    @Test(timeout = 30_000)
    fun `BarbeariaSheetEffects calls claimFailure on new LocalOperationalExecutionState after IO suspension`() {
        val (openedDb, backingExecutor) = openPausableDb()
        val initialService = ServiceEntity("s1", "Corte", 30, 3_500L, active = true)
        val initialPro = ProfessionalEntity("p1", "Rafael", active = true)
        val initialLink = ProfessionalServiceEntity("p1", "s1")
        runBlocking {
            openedDb.dao().saveServices(listOf(initialService))
            openedDb.dao().saveProfessionals(listOf(initialPro))
            openedDb.dao().saveProfessionalServices(listOf(initialLink))
        }

        val stateA = OperationalExecutionState()
        val stateB = OperationalExecutionState()
        var currentState by mutableStateOf<OperationalExecutionState?>(stateA)

        try {
            mostrar {
                CompositionLocalProvider(LocalOperationalExecutionState provides currentState) {
                    BarbeariaScreen(
                        db = openedDb,
                        data = readyAppData(),
                        host = ScreenHost(
                            busy = false,
                            execute = {
                                // Simula recriação antes da entrega local: savingInFlight permanece armado.
                            },
                            navigate = {},
                            onOpenAppointment = {},
                        ),
                    )
                }
            }

            mostra("Serviços", "Corte")
            clicar("Corte")
            mostra("Editar serviço", "Salvar serviço")
            setTextField("Nome do serviço", "Corte Novo")
            clicar("Salvar serviço")

            // Pausa consultas Room e dispara falha não entregue em stateA (failureSeq: 0 -> 1).
            synchronized(queueLock) {
                queryQueued.set(false)
                pauseQueries = true
            }
            stateA.deliverFeedback(Any(), OLD_FAILURE_05115, FeedbackKind.ERROR)
            assertEquals(1, stateA.failureSeq)
            Snapshot.sendApplyNotifications()

            awaitCondition("esperava LaunchedEffect de BarbeariaSheetEffects suspender em Dispatchers.IO") {
                queryQueued.get()
            }
            assertNull("stateA não pode ser consumido antes do retorno de IO", stateA.claimedFailure)
            naoMostra(OLD_FAILURE_05115, NEW_FAILURE_05115)

            // Troca para stateB com o MESMO failureSeq (= 1) para manter o LaunchedEffect vivo.
            stateB.deliverFeedback(Any(), NEW_FAILURE_05115, FeedbackKind.ERROR)
            assertEquals(1, stateB.failureSeq)
            currentState = stateB
            Snapshot.sendApplyNotifications()
            settle()

            assertNull("stateA não pode ter sido consumido durante a suspensão", stateA.claimedFailure)
            assertNull("stateB não pode ser consumido antes do retorno de IO", stateB.claimedFailure)
            naoMostra(OLD_FAILURE_05115, NEW_FAILURE_05115)

            // Libera IO: após retomar, claimFailure() deve atingir stateB e deixar stateA intacto.
            drainPendingQueries(backingExecutor)
            awaitCondition("esperava erro de stateB aparecer na folha após retorno de IO") {
                texts().any { it == NEW_FAILURE_05115 }
            }

            assertEquals(NEW_FAILURE_05115, stateB.claimedFailure)
            assertNull("claimFailure() de stateB deve ser consumido uma única vez", stateB.claimFailure())
            assertNull("stateA não pode ter claimFailure() chamado após a troca", stateA.claimedFailure)
            assertEquals("falha pendente de stateA deve permanecer intacta", OLD_FAILURE_05115, stateA.claimFailure())
            naoMostra(OLD_FAILURE_05115)
            mostra("Editar serviço", NEW_FAILURE_05115)
        } finally {
            drainPendingQueries(backingExecutor)
        }
    }
}
