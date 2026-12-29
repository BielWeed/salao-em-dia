package com.barberflow.app.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.candidatosDeCliente
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog

/**
 * Regressoes para `rememberUpdatedState(executionState)` e guarda de `currentExecutionState?.busy`
 * em `confirmValueChange`, `podeFechar`, `onFechar` e `podeFecharAoVivo` de [ClienteDetalheSheet]
 * e [ClienteEditarSheet].
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteSheetsUpdatedState05115Test : ClientesSheetHarness() {
    override val desabilitarAnimacoes: Boolean = false

    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")

    @After
    fun resetChoreographer() {
        ShadowChoreographer.setPaused(false)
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

    private fun dialogoDaFolha(): ComponentDialog {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava ModalBottomSheet aberto", dialog)
        return dialog!!
    }

    private fun alturaDe(texto: String): Float =
        roots().last().walk()
            .first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == texto } }
            .boundsInWindow.top

    private fun dispararDismiss() {
        val acoes = roots().last().walk()
            .mapNotNull { it.config.getOrNull(SemanticsActions.Dismiss)?.action }
            .toList()
        assertTrue("esperava no com SemanticsActions.Dismiss na folha", acoes.isNotEmpty())
        acoes.forEach { it.invoke() }
    }

    @Test(timeout = 30_000)
    fun `ClienteDetalheSheet libera fechamento quando executionState ocupado e trocado por instancia ociosa`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        val detalhe = detalheDe("Bruno Lima")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)

        val execOcupado = OperationalExecutionState().apply { onBusyChange(true) }
        val execOcioso = OperationalExecutionState()
        var execAtual by mutableStateOf<OperationalExecutionState?>(execOcupado)
        var aberta by mutableStateOf(true)
        var fechou = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides execAtual) {
                if (aberta) {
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

        folha.onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        assertEquals("voltar nao pode deslocar detalhe enquanto executionState.busy=true", topAntes, alturaDe("Bruno Lima"), 1f)
        assertTrue("voltar nao pode fechar detalhe enquanto executionState.busy=true", folha.isShowing)
        assertEquals(0, fechou)

        dispararDismiss()
        repeat(5) { settle() }
        assertEquals("dismiss nao pode deslocar detalhe enquanto executionState.busy=true", topAntes, alturaDe("Bruno Lima"), 1f)
        assertTrue("dismiss nao pode fechar detalhe enquanto executionState.busy=true", folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        // Mantem execOcupado.busy=true para discriminar confirmValueChange que capturou instancia antiga.
        execAtual = execOcioso
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }

        folha.onBackPressedDispatcher.onBackPressed()
        esperar("voltar deve fechar detalhe apos trocar executionState ocupado por ocioso") {
            fechou == 1 && !aberta
        }
        assertEquals(1, fechou)
        assertFalse(aberta)
    }

    @Test(timeout = 30_000)
    fun `ClienteDetalheSheet bloqueia dismiss e voltar quando executionState ocioso e trocado por instancia ocupada`() {
        val conversaBruno = conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))
        semear(listOf(bruno), listOf(conversaBruno))
        val detalhe = detalheDe("Bruno Lima")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)

        val execOcioso = OperationalExecutionState()
        val execOcupado = OperationalExecutionState().apply { onBusyChange(true) }
        var execAtual by mutableStateOf<OperationalExecutionState?>(execOcioso)
        var aberta by mutableStateOf(true)
        var fechou = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides execAtual) {
                if (aberta) {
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

        // Mantem execOcioso.busy=false e host.busy=false; apenas a nova instancia esta ocupada.
        execAtual = execOcupado
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }
        val topAntes = alturaDe("Bruno Lima")

        umQuadroPorVez()
        dispararDismiss()
        repeat(2) { avancar(20) }
        assertEquals("dismiss nao pode iniciar descida quando novo executionState esta ocupado", topAntes, alturaDe("Bruno Lima"), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        folha.onBackPressedDispatcher.onBackPressed()
        repeat(2) { avancar(20) }
        assertEquals("voltar nao pode iniciar descida quando novo executionState esta ocupado", topAntes, alturaDe("Bruno Lima"), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        ShadowChoreographer.setPaused(false)
        repeat(5) { settle() }

        // Pulso de busy na nova instancia durante hide() precisa cancelar o fechamento e reabrir.
        execOcupado.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }
        umQuadroPorVez()
        folha.onBackPressedDispatcher.onBackPressed()
        repeat(2) { avancar(20) }
        execOcupado.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        ShadowChoreographer.setPaused(false)
        repeat(12) { settle() }
        assertEquals("busy na nova instancia durante hide() deve impedir fechamento", 0, fechou)
        assertTrue(aberta)
        assertTrue(folha.isShowing)
        assertEquals("detalhe deve reabrir completamente ao ficar ocupado na descida", topAntes, alturaDe("Bruno Lima"), 1f)

        execOcupado.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }
        folha.onBackPressedDispatcher.onBackPressed()
        esperar("voltar deve fechar detalhe apos liberar novo executionState") {
            fechou == 1 && !aberta
        }
        assertEquals(1, fechou)
        assertFalse(aberta)
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet libera fechamento quando executionState ocupado e trocado por instancia ociosa`() {
        semear(listOf(bruno))
        val todos = clientesNoBanco.toList()

        val execOcupado = OperationalExecutionState().apply { onBusyChange(true) }
        val execOcioso = OperationalExecutionState()
        var execAtual by mutableStateOf<OperationalExecutionState?>(execOcupado)
        var aberta by mutableStateOf(true)
        var fechou = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides execAtual) {
                if (aberta) {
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
        val topAntes = alturaDe("Editar cliente")

        folha.onBackPressedDispatcher.onBackPressed()
        repeat(5) { settle() }
        assertEquals("voltar nao pode deslocar edicao enquanto executionState.busy=true", topAntes, alturaDe("Editar cliente"), 1f)
        assertTrue("voltar nao pode fechar edicao enquanto executionState.busy=true", folha.isShowing)
        assertEquals(0, fechou)

        dispararDismiss()
        repeat(5) { settle() }
        assertEquals("dismiss nao pode deslocar edicao enquanto executionState.busy=true", topAntes, alturaDe("Editar cliente"), 1f)
        assertTrue("dismiss nao pode fechar edicao enquanto executionState.busy=true", folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        // Mantem execOcupado.busy=true para discriminar confirmValueChange que capturou instancia antiga.
        execAtual = execOcioso
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }

        folha.onBackPressedDispatcher.onBackPressed()
        esperar("voltar deve fechar edicao apos trocar executionState ocupado por ocioso") {
            fechou == 1 && !aberta
        }
        assertEquals(1, fechou)
        assertFalse(aberta)
    }

    @Test(timeout = 30_000)
    fun `ClienteEditarSheet bloqueia dismiss e voltar quando executionState ocioso e trocado por instancia ocupada`() {
        semear(listOf(bruno))
        val todos = clientesNoBanco.toList()

        val execOcioso = OperationalExecutionState()
        val execOcupado = OperationalExecutionState().apply { onBusyChange(true) }
        var execAtual by mutableStateOf<OperationalExecutionState?>(execOcioso)
        var aberta by mutableStateOf(true)
        var fechou = 0

        mostrar {
            CompositionLocalProvider(LocalOperationalExecutionState provides execAtual) {
                if (aberta) {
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

        // Mantem execOcioso.busy=false e host.busy=false; apenas a nova instancia esta ocupada.
        execAtual = execOcupado
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }
        val topAntes = alturaDe("Editar cliente")

        umQuadroPorVez()
        dispararDismiss()
        repeat(2) { avancar(20) }
        assertEquals("dismiss nao pode iniciar descida quando novo executionState esta ocupado", topAntes, alturaDe("Editar cliente"), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        folha.onBackPressedDispatcher.onBackPressed()
        repeat(2) { avancar(20) }
        assertEquals("voltar nao pode iniciar descida quando novo executionState esta ocupado", topAntes, alturaDe("Editar cliente"), 1f)
        assertTrue(folha.isShowing)
        assertEquals(0, fechou)
        assertTrue(aberta)

        ShadowChoreographer.setPaused(false)
        repeat(5) { settle() }

        // Pulso de busy na nova instancia durante hide() precisa cancelar o fechamento e reabrir.
        execOcupado.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }
        umQuadroPorVez()
        folha.onBackPressedDispatcher.onBackPressed()
        repeat(2) { avancar(20) }
        execOcupado.onBusyChange(true)
        Snapshot.sendApplyNotifications()
        ShadowChoreographer.setPaused(false)
        repeat(12) { settle() }
        assertEquals("busy na nova instancia durante hide() deve impedir fechamento", 0, fechou)
        assertTrue(aberta)
        assertTrue(folha.isShowing)
        assertEquals("edicao deve reabrir completamente ao ficar ocupado na descida", topAntes, alturaDe("Editar cliente"), 1f)

        execOcupado.onBusyChange(false)
        Snapshot.sendApplyNotifications()
        repeat(5) { settle() }
        folha.onBackPressedDispatcher.onBackPressed()
        esperar("voltar deve fechar edicao apos liberar novo executionState") {
            fechou == 1 && !aberta
        }
        assertEquals(1, fechou)
        assertFalse(aberta)
    }
}
