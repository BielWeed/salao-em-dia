package com.barberflow.app.ui

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalOperationalExecutionState
import com.barberflow.app.LocalStoreZoneLoaded
import com.barberflow.app.OperationalExecutionState
import com.barberflow.app.SettingsPanel
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.instalacao.FuncionamentoPanel
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.ScreenColumn
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Regressões de paridade de `executionState.busy` e janela de 1 quadro de `inFlight`
 * do lote `05118n-painel-telas-busy`:
 * - `RoboGeralCard`: `ConfirmarDesligarDialogo` e `FaltaPasso`.
 * - `FuncionamentoPanel`: diálogo `"Trocar o fuso?"`, ações e `BackHandler`.
 * - `CopiaPanel`: diálogos `"Apagar todos os dados?"` e `"Restaurar..."` e ações principais.
 * - `HojeScreen`: `TabHeader`, `UpcomingSectionHeader` e `NovoAgendamentoFab`.
 * - `SettingsPanel`: `canEdit` e `LinearProgressIndicator`.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class PainelTelasBusyParity05118Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val fakeNow: Long =
        LocalDateTime.of(2031, 7, 1, 9, 0).atZone(zone).toInstant().toEpochMilli()
    private var db: AppDatabase? = null

    @Before
    fun preparaRelogio() {
        hojeNowEpochMs = { fakeNow }
    }

    @After
    fun limpaRecursos() {
        hojeNowEpochMs = System::currentTimeMillis
        fechaHarness()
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

    private fun seedTimezoneImpact(database: AppDatabase) {
        val inicio = LocalDateTime.of(2031, 7, 10, 10, 0).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            database.dao().saveSettings(BotSettingsEntity(timezone = zone.id))
            database.dao().saveClient(ClientEntity("c-tz", "Aline Tavares", "34991112233"))
            database.dao().saveService(ServiceEntity("s-tz", "Corte", 30, 4_000L))
            database.dao().saveProfessional(ProfessionalEntity("p-tz", "Rodrigo"))
            database.dao().insertAppointment(
                AppointmentEntity(
                    "a-tz",
                    "c-tz",
                    "p-tz",
                    "s-tz",
                    inicio,
                    inicio + 1_800_000L,
                    "CONFIRMED",
                ),
            )
        }
    }

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("$description; textos=${texts()}", condition())
    }

    private fun mainRoot(): SemanticsNode = roots().first()

    private fun dialogRoot(): SemanticsNode {
        val current = roots()
        check(current.size >= 2) {
            "esperava diálogo aberto; janelas=${current.size}; textos=${texts()}"
        }
        return current.last()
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
            ?: error("botão '$label' não encontrado; textos=${textsIn(root)}")

    private fun findVerticalScrollableOrNull(root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun scrollMainToButton(label: String): SemanticsNode {
        for (i in 0 until 25) {
            val root = mainRoot()
            val maxBottom = root.boundsInRoot.bottom
            val found = findButtonInOrNull(root, label) ?: break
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
        return findButtonIn(mainRoot(), label)
    }

    private fun findEditableField(label: String): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty()
                        .any { it.text == label }
                }
        } ?: error("campo '$label' não encontrado; textos=${texts()}")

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

    private fun chaveDoRobo(): SemanticsNode =
        allNodes().firstOrNull { it.config.contains(SemanticsProperties.ToggleableState) }
            ?: error("chave do robô não encontrada; textos=${texts()}")

    @Test(timeout = 30_000)
    fun `RoboGeralCard ConfirmarDesligarDialogo blocks inFlight and closes on exec busy`() {
        val exec = OperationalExecutionState()
        var desligou = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                RoboGeralCard(
                    estado = RoboGeralEstado.Ligado(atendendoAgora = 2),
                    busy = false,
                    onLigar = {},
                    onDesligar = { desligou++ },
                    onResolver = {},
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        }

        tocar(chaveDoRobo(), "chave")
        awaitCondition("esperava diálogo ConfirmarDesligarDialogo") {
            roots().size >= 2 && textsIn(dialogRoot()).contains(ClientesTextos.DESLIGAR_TITULO)
        }

        exec.inFlight.set(true)
        val confirmInFlight = findButtonIn(dialogRoot(), ClientesTextos.DESLIGAR_CONFIRMAR)
        val cancelInFlight = findButtonIn(dialogRoot(), ClientesTextos.CANCELAR)
        assertTrue("inFlight não deve desabilitar Desligar", confirmInFlight.isEnabled())
        assertTrue("inFlight não deve desabilitar Cancelar", cancelInFlight.isEnabled())

        invokeOnClickDirectly(confirmInFlight)
        invokeOnClickDirectly(cancelInFlight)
        pressTopDialogBack()
        assertTrue("diálogo deve seguir aberto com inFlight=true", roots().size >= 2)
        assertEquals("não pode desligar com inFlight=true", 0, desligou)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertEquals("exec.busy deve fechar ConfirmarDesligarDialogo", 1, roots().size)
        naoMostra(ClientesTextos.DESLIGAR_TITULO)
        assertFalse("chave deve desabilitar com exec.busy=true", chaveDoRobo().isEnabled())
        invokeOnClickDirectly(chaveDoRobo())
        assertEquals(1, roots().size)
        assertEquals(0, desligou)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue("chave deve reabilitar ao liberar exec.busy", chaveDoRobo().isEnabled())
        tocar(chaveDoRobo(), "chave")
        awaitCondition("esperava diálogo reaberto") {
            roots().size >= 2 && textsIn(dialogRoot()).contains(ClientesTextos.DESLIGAR_TITULO)
        }
        tocar(findButtonIn(dialogRoot(), ClientesTextos.DESLIGAR_CONFIRMAR), "Desligar")
        assertEquals(1, desligou)
        assertEquals(1, roots().size)
    }

    @Test(timeout = 30_000)
    fun `RoboGeralCard FaltaPasso guards inFlight and disables actions on exec busy`() {
        val exec = OperationalExecutionState()
        val resolveu = mutableListOf<Destination>()

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                RoboGeralCard(
                    estado = RoboGeralEstado.FaltaPasso(
                        motivo = "Falta liberar as notificações no passo a passo.",
                        resolver = Destination.RoboGuia,
                        podeDesligar = true,
                    ),
                    busy = false,
                    onLigar = {},
                    onDesligar = {},
                    onResolver = { resolveu += it },
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        }

        exec.inFlight.set(true)
        assertTrue(clickableWithText(ClientesTextos.BOTAO_RESOLVER).isEnabled())
        assertTrue(clickableWithText(ClientesTextos.LINK_DESLIGAR_ROBO).isEnabled())
        invokeOnClickDirectly(clickableWithText(ClientesTextos.BOTAO_RESOLVER))
        invokeOnClickDirectly(clickableWithText(ClientesTextos.LINK_DESLIGAR_ROBO))
        assertTrue("Resolver deve ignorar toque com inFlight=true", resolveu.isEmpty())
        assertEquals("Desligar não deve abrir diálogo com inFlight=true", 1, roots().size)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(clickableWithText(ClientesTextos.BOTAO_RESOLVER).isEnabled())
        assertFalse(clickableWithText(ClientesTextos.LINK_DESLIGAR_ROBO).isEnabled())

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        clicar(ClientesTextos.BOTAO_RESOLVER)
        assertEquals(listOf<Destination>(Destination.RoboGuia), resolveu)
    }

    @Test(timeout = 30_000)
    fun `FuncionamentoPanel Trocar o fuso guards inFlight, exec busy and BackHandler`() {
        val database = openInMemoryDb()
        seedTimezoneImpact(database)
        val exec = OperationalExecutionState()
        var executeCalls = 0

        val launched = mostrar {
            val scope = rememberCoroutineScope()
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                ScreenColumn {
                    FuncionamentoPanel(
                        db = database,
                        zone = zone,
                        busy = false,
                        execute = { block ->
                            executeCalls++
                            scope.launch { block() }
                        },
                    )
                }
            }
        }

        awaitCondition("esperava opções de fuso") { textsIn(mainRoot()).contains("Acre") }
        tocar(scrollMainToButton("Acre"), "Acre")
        tocar(scrollMainToButton("Salvar horário"), "Salvar horário")
        awaitCondition("esperava diálogo Trocar o fuso?") {
            roots().size >= 2 && textsIn(dialogRoot()).contains("Trocar o fuso?")
        }
        val callsBefore = executeCalls

        exec.inFlight.set(true)
        val trocarInFlight = findButtonIn(dialogRoot(), "Trocar")
        val voltarInFlight = findButtonIn(dialogRoot(), "Voltar")
        assertTrue("inFlight não deve desabilitar Trocar", trocarInFlight.isEnabled())
        assertTrue("inFlight não deve desabilitar Voltar", voltarInFlight.isEnabled())

        invokeOnClickDirectly(trocarInFlight)
        invokeOnClickDirectly(voltarInFlight)
        pressTopDialogBack()
        assertTrue("diálogo Trocar o fuso? deve seguir aberto em inFlight", roots().size >= 2)
        assertEquals("Trocar não pode chamar execute em inFlight", callsBefore, executeCalls)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val trocarBusy = findButtonIn(dialogRoot(), "Trocar")
        val voltarBusy = findButtonIn(dialogRoot(), "Voltar")
        assertFalse("Trocar deve desabilitar com exec.busy=true", trocarBusy.isEnabled())
        assertFalse("Voltar deve desabilitar com exec.busy=true", voltarBusy.isEnabled())
        invokeOnClickDirectly(trocarBusy)
        invokeOnClickDirectly(voltarBusy)
        pressTopDialogBack()
        assertTrue("diálogo deve seguir aberto com exec.busy=true", roots().size >= 2)
        assertEquals(callsBefore, executeCalls)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(findButtonIn(dialogRoot(), "Trocar").isEnabled())
        tocar(findButtonIn(dialogRoot(), "Voltar"), "Voltar")
        awaitCondition("esperava diálogo Trocar o fuso? fechado") { roots().size == 1 }

        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()
        assertFalse(scrollMainToButton("Salvar horário").isEnabled())
        assertFalse(scrollMainToButton("Ferramentas de suporte").isEnabled())
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        assertFalse("BackHandler deve absorver voltar com exec.busy=true", launched.isFinishing)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("BackHandler deve liberar voltar com exec.busy=false", launched.isFinishing)
    }

    @Test(timeout = 30_000)
    fun `CopiaPanel Apagar todos os dados dialog and actions guard inFlight and exec busy`() {
        val exec = OperationalExecutionState()
        var exportCalls = 0
        var pickCalls = 0
        var eraseCalls = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    CopiaPanel(
                        busy = false,
                        actions = CopiaActions(
                            restoreUri = null,
                            onExport = { exportCalls++ },
                            onPickBackup = { pickCalls++ },
                            onRestoreDismiss = {},
                            onRestoreConfirm = {},
                            onEraseConfirmed = { eraseCalls++ },
                        ),
                    )
                }
            }
        }

        exec.inFlight.set(true)
        invokeOnClickDirectly(scrollMainToButton("Fazer cópia agora"))
        invokeOnClickDirectly(scrollMainToButton("Restaurar cópia"))
        assertEquals(0, exportCalls)
        assertEquals(0, pickCalls)

        exec.inFlight.set(false)
        tocar(scrollMainToButton("Apagar todos os dados"), "Apagar todos os dados")
        awaitCondition("esperava diálogo Apagar todos os dados?") {
            roots().size >= 2 && textsIn(dialogRoot()).contains("Apagar todos os dados?")
        }

        exec.inFlight.set(true)
        val confirmInFlight = findButtonIn(dialogRoot(), "Apagar tudo")
        val cancelInFlight = findButtonIn(dialogRoot(), "Cancelar")
        assertTrue("inFlight não deve desabilitar Apagar tudo", confirmInFlight.isEnabled())
        assertTrue("inFlight não deve desabilitar Cancelar", cancelInFlight.isEnabled())

        invokeOnClickDirectly(confirmInFlight)
        invokeOnClickDirectly(cancelInFlight)
        pressTopDialogBack()
        assertTrue("diálogo deve seguir aberto com inFlight=true", roots().size >= 2)
        assertEquals(0, eraseCalls)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val confirmBusy = findButtonIn(dialogRoot(), "Apagar tudo")
        val cancelBusy = findButtonIn(dialogRoot(), "Cancelar")
        assertFalse("Apagar tudo deve desabilitar com exec.busy=true", confirmBusy.isEnabled())
        assertFalse("Cancelar deve desabilitar com exec.busy=true", cancelBusy.isEnabled())
        invokeOnClickDirectly(confirmBusy)
        invokeOnClickDirectly(cancelBusy)
        pressTopDialogBack()
        assertTrue(roots().size >= 2)
        assertEquals(0, eraseCalls)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(findButtonIn(dialogRoot(), "Apagar tudo").isEnabled())
        tocar(findButtonIn(dialogRoot(), "Cancelar"), "Cancelar")
        awaitCondition("esperava diálogo fechado") { roots().size == 1 }
        assertTrue(scrollMainToButton("Fazer cópia agora").isEnabled())
    }

    @Test(timeout = 30_000)
    fun `CopiaPanel Restaurar dialog guards inFlight and disables buttons on exec busy`() {
        val exec = OperationalExecutionState()
        var dismissCalls = 0
        var confirmCalls = 0
        val uri = Uri.parse("content://barberflow/backup.json")

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    CopiaPanel(
                        busy = false,
                        actions = CopiaActions(
                            restoreUri = uri,
                            onExport = {},
                            onPickBackup = {},
                            onRestoreDismiss = { dismissCalls++ },
                            onRestoreConfirm = { confirmCalls++ },
                            onEraseConfirmed = {},
                        ),
                    )
                }
            }
        }

        val titulo = "Restaurar substitui a agenda atual. Continuar?"
        awaitCondition("esperava diálogo Restaurar") {
            roots().size >= 2 && textsIn(dialogRoot()).contains(titulo)
        }

        exec.inFlight.set(true)
        assertTrue(findButtonIn(dialogRoot(), "Restaurar").isEnabled())
        assertTrue(findButtonIn(dialogRoot(), "Cancelar").isEnabled())
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Restaurar"))
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Cancelar"))
        pressTopDialogBack()
        assertEquals(0, confirmCalls)
        assertEquals(0, dismissCalls)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(findButtonIn(dialogRoot(), "Restaurar").isEnabled())
        assertFalse(findButtonIn(dialogRoot(), "Cancelar").isEnabled())
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Restaurar"))
        invokeOnClickDirectly(findButtonIn(dialogRoot(), "Cancelar"))
        pressTopDialogBack()
        assertEquals(0, confirmCalls)
        assertEquals(0, dismissCalls)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        tocar(findButtonIn(dialogRoot(), "Cancelar"), "Cancelar")
        assertEquals(1, dismissCalls)
    }

    @Test(timeout = 30_000)
    fun `HojeScreen TabHeader and actions guard inFlight and disable on exec busy`() {
        val database = openInMemoryDb()
        val exec = OperationalExecutionState()
        val navigated = mutableListOf<Destination>()

        mostrar {
            CompositionLocalProvider(
                LocalOperationalExecutionState provides exec,
                LocalStoreZoneLoaded provides true,
            ) {
                HojeScreen(
                    db = database,
                    data = fakeAppData(zone = zone),
                    host = ScreenHost(
                        busy = false,
                        execute = {},
                        navigate = { navigated += it },
                        onOpenAppointment = {},
                    ),
                )
            }
        }

        awaitCondition("esperava cabeçalho e ações da HojeScreen") {
            val current = texts()
            "Instalação" in current && "Ver agenda" in current && "Novo agendamento" in current
        }

        exec.inFlight.set(true)
        val instalacaoInFlight = clickableWithText("Instalação")
        val agendaInFlight = clickableWithText("Ver agenda")
        val fabInFlight = clickableWithText("Novo agendamento")
        assertTrue("inFlight não deve desabilitar Instalação", instalacaoInFlight.isEnabled())
        assertTrue("inFlight não deve desabilitar Ver agenda", agendaInFlight.isEnabled())
        assertTrue("inFlight não deve desabilitar Novo agendamento", fabInFlight.isEnabled())

        invokeOnClickDirectly(instalacaoInFlight)
        invokeOnClickDirectly(agendaInFlight)
        invokeOnClickDirectly(fabInFlight)
        assertTrue(
            "toques com inFlight=true não podem navegar; veio=$navigated",
            navigated.isEmpty(),
        )

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        val instalacaoBusy = clickableWithText("Instalação")
        val agendaBusy = clickableWithText("Ver agenda")
        val fabBusy = clickableWithText("Novo agendamento")
        assertFalse("Instalação deve desabilitar com exec.busy=true", instalacaoBusy.isEnabled())
        assertFalse("Ver agenda deve desabilitar com exec.busy=true", agendaBusy.isEnabled())
        assertFalse("Novo agendamento deve desabilitar com exec.busy=true", fabBusy.isEnabled())

        invokeOnClickDirectly(instalacaoBusy)
        invokeOnClickDirectly(agendaBusy)
        invokeOnClickDirectly(fabBusy)
        assertTrue(
            "toques com exec.busy=true não podem navegar; veio=$navigated",
            navigated.isEmpty(),
        )

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(clickableWithText("Instalação").isEnabled())
        clicar("Instalação")
        assertEquals(listOf<Destination>(Destination.Instalacao), navigated)
    }

    @Test(timeout = 30_000)
    fun `SettingsPanel canEdit disables inputs and shows progress bar on exec busy`() {
        val database = openInMemoryDb()
        val exec = OperationalExecutionState()
        var executeCalls = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides exec) {
                ScreenColumn {
                    SettingsPanel(
                        db = database,
                        onBack = {},
                        hostBusy = false,
                        hostExecute = { executeCalls++ },
                    )
                }
            }
        }

        awaitCondition("esperava Mensagens carregada") {
            texts().contains("Salvar nome") && texts().contains("Nome do salão")
        }

        exec.inFlight.set(true)
        assertTrue(
            "inFlight não deve desabilitar Salvar nome",
            clickableWithText("Salvar nome").isEnabled(),
        )
        assertTrue(
            "inFlight não deve exibir barra de progresso",
            allNodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) },
        )
        invokeOnClickDirectly(clickableWithText("Salvar nome"))
        assertEquals(0, executeCalls)

        exec.inFlight.set(false)
        exec.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        settle()

        assertFalse(
            "canEdit deve desabilitar Salvar nome",
            clickableWithText("Salvar nome").isEnabled(),
        )
        assertFalse(
            "canEdit deve desabilitar Nome do salão",
            findEditableField("Nome do salão").isEnabled(),
        )
        assertTrue(
            "barra de progresso deve aparecer com exec.busy=true",
            allNodes().any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) },
        )
        assertNotNull(nodeWithDescriptionOrNull("Em andamento…"))
        invokeOnClickDirectly(clickableWithText("Salvar nome"))
        assertEquals(0, executeCalls)

        exec.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        settle()

        assertTrue(clickableWithText("Salvar nome").isEnabled())
        assertTrue(findEditableField("Nome do salão").isEnabled())
        assertNull(nodeWithDescriptionOrNull("Em andamento…"))
        assertTrue(allNodes().none { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) })
        clicar("Salvar nome")
        assertEquals(1, executeCalls)
    }
}
