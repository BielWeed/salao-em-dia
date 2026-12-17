package com.barberflow.app.instalacao

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.screens.CopiaActions
import com.barberflow.app.ui.FreshSandboxRunner
import com.barberflow.app.ui.theme.BarberTheme
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

class CopiaPanelTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BarberTheme {
                Column {
                    CopiaPanel(
                        busy = busyState.value,
                        actions = CopiaActions(
                            restoreUri = restoreUriState.value,
                            onExport = { exportCount++ },
                            onPickBackup = { pickCount++ },
                            onRestoreDismiss = { restoreDismissCount++ },
                            onRestoreConfirm = { restoreConfirmCount++ },
                            onEraseConfirmed = { eraseConfirmCount++ },
                        ),
                    )
                }
            }
        }
    }

    companion object {
        val busyState = mutableStateOf(false)
        val restoreUriState = mutableStateOf<Uri?>(null)
        var exportCount = 0
        var pickCount = 0
        var restoreDismissCount = 0
        var restoreConfirmCount = 0
        var eraseConfirmCount = 0

        fun reset() {
            busyState.value = false
            restoreUriState.value = null
            exportCount = 0
            pickCount = 0
            restoreDismissCount = 0
            restoreConfirmCount = 0
            eraseConfirmCount = 0
        }
    }
}

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class CopiaScreenTest {
    private var controller: ActivityController<CopiaPanelTestActivity>? = null

    @After
    fun tearDown() {
        controller?.let { runCatching { it.pause().stop().destroy() } }
        controller = null
        CopiaPanelTestActivity.reset()
    }

    private fun launch(): CopiaPanelTestActivity {
        val started = Robolectric.buildActivity(CopiaPanelTestActivity::class.java).setup()
        controller = started
        settle()
        return started.get()
    }

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            flushPendingLayout()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushPendingLayout() {
        val activity = controller?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRoot(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class)
    private fun roots(activity: ComponentActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    private fun findButton(activity: ComponentActivity, label: String): SemanticsNode =
        roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                }
        } ?: error("nenhum botão '$label' encontrado na tela")

    private fun isDisabled(activity: ComponentActivity, label: String): Boolean =
        findButton(activity, label).config.contains(SemanticsProperties.Disabled)

    private fun allTexts(activity: ComponentActivity): List<String> =
        roots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun click(activity: ComponentActivity, label: String) {
        val node = findButton(activity, label)
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    @Test(timeout = 30_000)
    fun `restore confirmation dialog accurately states that robot style and payment come from backup`() {
        CopiaPanelTestActivity.reset()
        CopiaPanelTestActivity.restoreUriState.value = Uri.parse("content://barberflow/backup.json")
        val activity = launch()

        val texts = allTexts(activity)
        val combined = texts.joinToString("\n")
        assertTrue(
            "Diálogo deve informar que jeito de falar e pagamento vêm da cópia; tinha: $texts",
            combined.contains("Lembretes, histórico e conversas atuais serão apagados. O jeito de falar do robô e o pagamento vêm da cópia, e o robô fica pausado."),
        )
        assertFalse(
            "Diálogo não pode mais dizer que as mensagens voltam ao padrão; tinha: $texts",
            combined.contains("voltam ao padrão", ignoreCase = true),
        )
    }

    @Test(timeout = 30_000)
    fun `restore confirmation dialog disables confirm and dismiss buttons while busy`() {
        CopiaPanelTestActivity.reset()
        CopiaPanelTestActivity.restoreUriState.value = Uri.parse("content://barberflow/backup.json")
        val activity = launch()

        assertFalse("Confirmar restaurar deve começar habilitado", isDisabled(activity, "Restaurar"))
        assertFalse("Cancelar restaurar deve começar habilitado", isDisabled(activity, "Cancelar"))

        CopiaPanelTestActivity.busyState.value = true
        settle()

        assertTrue("Confirmar restaurar deve ficar desabilitado enquanto busy", isDisabled(activity, "Restaurar"))
        assertTrue("Cancelar restaurar deve ficar desabilitado enquanto busy", isDisabled(activity, "Cancelar"))
        assertTrue("Botão Fazer cópia agora deve ficar desabilitado enquanto busy", isDisabled(activity, "Fazer cópia agora"))
        assertTrue("Botão Restaurar cópia deve ficar desabilitado enquanto busy", isDisabled(activity, "Restaurar cópia"))
        assertTrue("Botão Apagar todos os dados deve ficar desabilitado enquanto busy", isDisabled(activity, "Apagar todos os dados"))
    }

    @Test(timeout = 30_000)
    fun `erase confirmation dialog disables confirm and dismiss buttons while busy`() {
        CopiaPanelTestActivity.reset()
        val activity = launch()

        click(activity, "Apagar todos os dados")
        assertFalse("Confirmar apagar deve começar habilitado", isDisabled(activity, "Apagar tudo"))
        assertFalse("Cancelar apagar deve começar habilitado", isDisabled(activity, "Cancelar"))

        CopiaPanelTestActivity.busyState.value = true
        settle()

        assertTrue("Confirmar apagar deve ficar desabilitado enquanto busy", isDisabled(activity, "Apagar tudo"))
        assertTrue("Cancelar apagar deve ficar desabilitado enquanto busy", isDisabled(activity, "Cancelar"))
    }
}
