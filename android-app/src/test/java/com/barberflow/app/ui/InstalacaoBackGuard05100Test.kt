package com.barberflow.app.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalExecutionViewModel
import com.barberflow.app.SettingsPanel
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.screens.InstalacaoItemScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.ScreenColumn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class InstalacaoBackGuard05100Test : ClientesHarness() {
    private var db: AppDatabase? = null

    @After
    fun limpaBanco() {
        // Destrói a Activity antes de fechar o banco em memória para encerrar coletas de Flow sem corrida.
        fechaHarness()
        db?.close()
        db = null
    }

    private fun openInMemoryDb(): AppDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("completed", true)
            .commit()
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .build()
            .also {
                it.openHelper.writableDatabase
                db = it
            }
    }

    private fun emptyCopiaActions(): CopiaActions = CopiaActions(
        restoreUri = null,
        onExport = {},
        onPickBackup = {},
        onRestoreDismiss = {},
        onRestoreConfirm = {},
        onEraseConfirmed = {},
    )

    private fun findBackButton(): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar")
                }
        } ?: error("nenhum botão 'Voltar' encontrado na tela; textos: ${texts()}")

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("$description; textos: ${texts()}", condition())
    }

    @Test(timeout = 30_000)
    fun `mensagens item screen disables back arrow and ignores onBack while host is busy`() {
        val database = openInMemoryDb()
        var busy by mutableStateOf(false)
        var backCalls = 0

        mostrar {
            InstalacaoItemScreen(
                item = InstallItem.MENSAGENS,
                db = database,
                data = fakeAppData(),
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                copia = emptyCopiaActions(),
                onBack = { backCalls++ },
                onboardingNavigate = {},
                onOpenBarbearia = {},
                onboardingFinish = {},
                backBlocked = false,
            )
        }
        awaitCondition("esperava Mensagens do robô carregada") {
            texts().contains("Jeito de falar")
        }

        val initialBack = findBackButton()
        assertTrue("seta Voltar deve começar habilitada", initialBack.isEnabled())
        initialBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(1, backCalls)

        busy = true
        settle()
        val blockedBack = findBackButton()
        assertFalse("seta Voltar deve ficar desabilitada enquanto host.busy", blockedBack.isEnabled())
        blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals("onBack não pode rodar em MENSAGENS enquanto host.busy", 1, backCalls)

        busy = false
        settle()
        val reenabledBack = findBackButton()
        assertTrue("seta Voltar deve reabilitar quando host.busy termina", reenabledBack.isEnabled())
        reenabledBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(2, backCalls)
    }

    @Test(timeout = 30_000)
    fun `historico item screen disables back arrow and ignores onBack while host is busy`() {
        val database = openInMemoryDb()
        var busy by mutableStateOf(false)
        var backCalls = 0

        mostrar {
            InstalacaoItemScreen(
                item = InstallItem.HISTORICO,
                db = database,
                data = fakeAppData(),
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = {},
                ),
                copia = emptyCopiaActions(),
                onBack = { backCalls++ },
                onboardingNavigate = {},
                onOpenBarbearia = {},
                onboardingFinish = {},
                backBlocked = false,
            )
        }
        awaitCondition("esperava Histórico e lembretes carregado") {
            texts().contains("Lembretes e histórico")
        }

        val initialBack = findBackButton()
        assertTrue("seta Voltar deve começar habilitada", initialBack.isEnabled())
        initialBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(1, backCalls)

        busy = true
        settle()
        val blockedBack = findBackButton()
        assertFalse("seta Voltar deve ficar desabilitada enquanto host.busy", blockedBack.isEnabled())
        blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals("onBack não pode rodar em HISTORICO enquanto host.busy", 1, backCalls)

        busy = false
        settle()
        val reenabledBack = findBackButton()
        assertTrue("seta Voltar deve reabilitar quando host.busy termina", reenabledBack.isEnabled())
        reenabledBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals(2, backCalls)
    }

    @Test(timeout = 30_000)
    fun `operational app blocks system back and subheader back on mensagens while busy`() {
        val database = openInMemoryDb()
        val launched = mostrar {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)),
            )
        }
        awaitCondition("esperava Mensagens do robô carregada") {
            texts().contains("Jeito de falar")
        }
        assertTrue("seta Voltar deve começar habilitada", findBackButton().isEnabled())

        val execState = ViewModelProvider(launched)[OperationalExecutionViewModel::class.java].state
        execState.onBusyChange(true)
        settle()

        val blockedBack = findBackButton()
        assertFalse("seta Voltar deve ficar desabilitada enquanto busy", blockedBack.isEnabled())
        blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        mostra("Jeito de falar")
        naoMostra("Para o robô funcionar", "Sair sem salvar?")

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Jeito de falar")
        naoMostra("Para o robô funcionar", "Sair sem salvar?")
        assertFalse(launched.isFinishing)

        execState.onBusyChange(false)
        settle()
        assertTrue("seta Voltar deve reabilitar ao fim de busy", findBackButton().isEnabled())

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitCondition("esperava voltar para Instalação após busy terminar") {
            texts().contains("Para o robô funcionar")
        }
        naoMostra("Sair sem salvar?")
        assertFalse(launched.isFinishing)
    }

    @Test(timeout = 30_000)
    fun `operational app blocks system back and subheader back on historico while busy`() {
        val database = openInMemoryDb()
        val launched = mostrar {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)),
            )
        }
        awaitCondition("esperava Histórico e lembretes carregado") {
            texts().contains("Lembretes e histórico")
        }
        assertTrue("seta Voltar deve começar habilitada", findBackButton().isEnabled())

        val execState = ViewModelProvider(launched)[OperationalExecutionViewModel::class.java].state
        execState.onBusyChange(true)
        settle()

        val blockedBack = findBackButton()
        assertFalse("seta Voltar deve ficar desabilitada enquanto busy", blockedBack.isEnabled())
        blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        mostra("Lembretes e histórico")
        naoMostra("Para o robô funcionar")

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Lembretes e histórico")
        naoMostra("Para o robô funcionar")
        assertFalse(launched.isFinishing)

        execState.onBusyChange(false)
        settle()
        assertTrue("seta Voltar deve reabilitar ao fim de busy", findBackButton().isEnabled())

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitCondition("esperava voltar para Instalação após busy terminar") {
            texts().contains("Para o robô funcionar")
        }
        assertFalse(launched.isFinishing)
    }

    @Test(timeout = 30_000)
    fun `operational app on mensagens with unsaved changes absorbs back without discard dialog while busy`() {
        val database = openInMemoryDb()
        val launched = mostrar {
            OperationalApp(
                db = database,
                initialState = AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)),
            )
        }
        awaitCondition("esperava opções de tom carregadas") {
            texts().contains("Formal")
        }
        clicar("Formal")
        awaitCondition("esperava indicador de alteração não salva") {
            texts().contains("Alteração não salva")
        }

        val execState = ViewModelProvider(launched)[OperationalExecutionViewModel::class.java].state
        execState.onBusyChange(true)
        settle()

        val blockedBack = findBackButton()
        assertFalse("seta Voltar deve ficar desabilitada enquanto busy", blockedBack.isEnabled())
        blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        mostra("Jeito de falar", "Alteração não salva")
        naoMostra("Sair sem salvar?", "Para o robô funcionar")

        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Jeito de falar", "Alteração não salva")
        naoMostra("Sair sem salvar?", "Para o robô funcionar")
        assertFalse(launched.isFinishing)

        execState.onBusyChange(false)
        settle()
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
    }

    @Test(timeout = 30_000)
    fun `settings panel with unsaved changes absorbs back without opening discard dialog while busy`() {
        val database = openInMemoryDb()
        var busy by mutableStateOf(false)
        var backCalls = 0

        val launched = mostrar {
            ScreenColumn {
                SettingsPanel(
                    db = database,
                    onBack = { backCalls++ },
                    hostBusy = busy,
                )
            }
        }
        awaitCondition("esperava opções de tom carregadas") {
            texts().contains("Formal")
        }
        clicar("Formal")
        awaitCondition("esperava indicador de alteração não salva") {
            texts().contains("Alteração não salva")
        }

        // Controle com busy=false: Voltar abre o diálogo normalmente.
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        clicar("Continuar editando")
        naoMostra("Sair sem salvar?")
        assertEquals(0, backCalls)

        // Com busy=true: Voltar é absorvido e não abre "Sair sem salvar?".
        busy = true
        settle()
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        naoMostra("Sair sem salvar?")
        mostra("Alteração não salva")
        assertEquals(0, backCalls)
        assertFalse(launched.isFinishing)

        // Ao liberar busy=false, o diálogo abre novamente; se busy voltar a true com ele aberto, confirmar é bloqueado.
        busy = false
        settle()
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        mostra("Sair sem salvar?", "Sair sem salvar")

        busy = true
        settle()
        val confirmDiscard = clickableWithText("Sair sem salvar")
        assertFalse("Sair sem salvar deve ficar desabilitado enquanto busy", confirmDiscard.isEnabled())
        confirmDiscard.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        mostra("Sair sem salvar?")
        assertEquals(0, backCalls)

        busy = false
        settle()
        assertTrue("Sair sem salvar deve reabilitar ao fim de busy", clickableWithText("Sair sem salvar").isEnabled())
        clicar("Sair sem salvar")
        naoMostra("Sair sem salvar?")
        assertEquals(1, backCalls)
    }

    @Test(timeout = 30_000)
    fun `settings panel without unsaved changes absorbs back while busy and exits when idle`() {
        val database = openInMemoryDb()
        var busy by mutableStateOf(false)

        val launched = mostrar {
            ScreenColumn {
                SettingsPanel(
                    db = database,
                    onBack = null,
                    hostBusy = busy,
                )
            }
        }
        awaitCondition("esperava Mensagens do robô carregada") {
            texts().contains("Jeito de falar")
        }

        busy = true
        settle()
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        assertFalse("Voltar em uso standalone deve ser absorvido enquanto busy", launched.isFinishing)
        naoMostra("Sair sem salvar?")

        busy = false
        settle()
        launched.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("Voltar deve sair normalmente quando busy=false e sem alterações", launched.isFinishing)
    }
}
