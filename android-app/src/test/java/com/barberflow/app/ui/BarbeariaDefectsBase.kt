package com.barberflow.app.ui

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

class BarbeariaDefectsFlowActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = requireNotNull(contentProvider)
        setContent { BarberTheme { content() } }
    }

    companion object {
        var contentProvider: (@Composable () -> Unit)? = null
    }
}

/**
 * Base compartilhada dos testes da Barbearia (sem `@RunWith` para não rodar sozinha).
 */
abstract class BarbeariaDefectsBase : ShellHarness() {
    override val semAnimacao = true


    protected var flowController: ActivityController<BarbeariaDefectsFlowActivity>? = null

    @After
    fun tearDownFlowActivity() {
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        flowController = null
        BarbeariaDefectsFlowActivity.contentProvider = null
    }

    internal fun launchWithFlows(
        state: AppNavigationState,
        flows: OperationalDataFlows,
        database: AppDatabase = db,
    ): BarbeariaDefectsFlowActivity {
        BarbeariaDefectsFlowActivity.contentProvider = {
            OperationalApp(db = database, initialState = state, dataFlows = flows)
        }
        val started = Robolectric.buildActivity(BarbeariaDefectsFlowActivity::class.java).setup()
        flowController = started
        flowSettle()
        return started.get()
    }

    protected fun recreateFlowActivity(): BarbeariaDefectsFlowActivity {
        val active = requireNotNull(flowController)
        active.recreate()
        flowSettle()
        return active.get()
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    protected fun flowSettle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val activity = flowController?.get() ?: return@repeat
            val windows = listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    protected fun flowRoots(activity: BarbeariaDefectsFlowActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    protected fun flowTexts(activity: BarbeariaDefectsFlowActivity): List<String> =
        flowRoots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    protected fun BarbeariaDefectsFlowActivity.flowShows(vararg expected: String) {
        var on = flowTexts(this)
        var tries = 0
        while (expected.any { text -> on.none { it.contains(text) } } && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            on = flowTexts(this)
        }
        for (text in expected) {
            assertTrue("esperava '$text' na tela; tem: $on", on.any { it.contains(text) })
        }
    }

    protected fun BarbeariaDefectsFlowActivity.flowDoesNotShow(vararg unexpected: String) {
        val on = flowTexts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    protected fun BarbeariaDefectsFlowActivity.flowClick(label: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        flowSettle()
    }

    protected fun BarbeariaDefectsFlowActivity.flowClickLast(label: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        flowSettle()
    }

    protected fun BarbeariaDefectsFlowActivity.flowClickByContentDescription(description: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == description || desc.startsWith("$description, ") }
                }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${flowTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        flowSettle()
    }

    protected fun BarbeariaDefectsFlowActivity.flowSetText(label: String, value: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${flowTexts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        flowSettle()
    }

    protected fun BarbeariaDefectsFlowActivity.flowAwaitEnabled(label: String) {
        var tries = 0
        while (tries++ < 40) {
            val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
                candidate.config.contains(SemanticsActions.OnClick) &&
                    candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            }
            if (node != null && !node.config.contains(SemanticsProperties.Disabled)) return
            Thread.sleep(25)
            flowSettle()
        }
    }

    protected fun BarbeariaDefectsFlowActivity.flowAssertShownOnlyInsideOverlay(expectedText: String) {
        flowShows(expectedText)
        var allRoots = flowRoots(this)
        var mainTexts = allRoots.first().allTexts()
        var overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        var tries = 0
        while (
            (allRoots.size < 2 || overlayTexts.none { it.contains(expectedText) } || mainTexts.any { it.contains(expectedText) }) &&
            tries++ < 40
        ) {
            Thread.sleep(25)
            flowSettle()
            allRoots = flowRoots(this)
            mainTexts = allRoots.first().allTexts()
            overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        }
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        assertTrue(
            "aviso '$expectedText' precisa aparecer dentro da folha/diálogo; overlay=$overlayTexts, main=$mainTexts",
            overlayTexts.any { it.contains(expectedText) },
        )
        assertFalse(
            "aviso '$expectedText' não pode aparecer atrás da folha/diálogo na janela principal; main=$mainTexts",
            mainTexts.any { it.contains(expectedText) },
        )
    }

    protected fun <T> awaitFlowDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            value = runBlocking { read() }
        }
        return value
    }

    protected fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    protected fun ShellTestActivity.editableText(label: String): String {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.SetText) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    }

    protected fun ShellTestActivity.awaitEditableText(label: String, expected: String): String {
        var value = editableText(label)
        var tries = 0
        while (value != expected && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = editableText(label)
        }
        return value
    }

    protected fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == description || desc.startsWith("$description, ") }
                }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    protected fun ShellTestActivity.isChipSelected(description: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == description || desc.startsWith("$description, ") }
                }
        }

    protected fun ShellTestActivity.buttonTexts(label: String): List<String> {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        return node.allTexts()
    }

    protected fun ShellTestActivity.clickPrefix(prefix: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(prefix) }
                }
        } ?: error("nenhum botão começando com '$prefix' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$prefix' recusou o toque" }
        settle()
    }

    protected fun ShellTestActivity.awaitDatePickerDay(dayOfMonth: Int, year: Int): SemanticsNode {
        val dayRegex = Regex("(?<!\\d)$dayOfMonth(?!\\d)")
        val yearText = year.toString()
        fun find(): SemanticsNode? {
            val dialogRoot = roots(this).lastOrNull() ?: return null
            return dialogRoot.walk().firstOrNull { node ->
                if (!node.config.contains(SemanticsProperties.Selected) || !node.config.contains(SemanticsActions.OnClick)) {
                    return@firstOrNull false
                }
                val labels = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                labels.any { label -> yearText in label && dayRegex.containsMatchIn(label) }
            }
        }
        var found = find()
        var tries = 0
        while (found == null && tries++ < 40) {
            Thread.sleep(25)
            settle()
            found = find()
        }
        return found ?: error("dia $dayOfMonth/$year não encontrado no DatePicker; textos: ${texts(this)}")
    }

    protected fun ShellTestActivity.pickHour(buttonLabel: String, hour: Int, expectedClock: String) {
        click(buttonLabel)
        shows("Selecionar", "Cancelar")
        val hourRegex = Regex("(?<!\\d)0?$hour(?!\\d)")
        val dialogRoot = roots(this).last()
        val hourNode = dialogRoot.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.contains(SemanticsProperties.Selected) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { desc -> hourRegex.containsMatchIn(desc) }
        } ?: error(
            "hora $hour não encontrada no seletor '$buttonLabel'; descrições: " +
                dialogRoot.walk().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.toList(),
        )
        // Toque de verdade no mostrador: a ação de semântica do TimePicker calcula o ângulo sem a posição do número neste ambiente.
        val alvo = hourNode.boundsInWindow.center
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val agora = android.os.SystemClock.uptimeMillis()
        for (acao in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val evento = android.view.MotionEvent.obtain(agora, agora + 40L, acao, alvo.x, alvo.y, 0)
            janela.dispatchTouchEvent(evento)
            evento.recycle()
            settle()
        }
        repeat(6) { settle() }
        click("Selecionar")
        doesNotShow("Selecionar")
        assertTrue(
            "botão '$buttonLabel' deveria mostrar '$expectedClock'; veio ${buttonTexts(buttonLabel)}",
            buttonTexts(buttonLabel).contains(expectedClock),
        )
    }

    protected fun awaitCondition(condition: () -> Boolean): Boolean {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        return condition()
    }

    protected fun SemanticsNode.allTexts(): List<String> =
        walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }.toList()

    protected fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    protected fun ShellTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    protected fun ShellTestActivity.setText(label: String, value: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    protected fun ShellTestActivity.assertShownOnlyInsideOverlay(expectedText: String) {
        shows(expectedText)
        var allRoots = roots(this)
        var mainTexts = allRoots.first().allTexts()
        var overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        var tries = 0
        while (
            (allRoots.size < 2 || overlayTexts.none { it.contains(expectedText) } || mainTexts.any { it.contains(expectedText) }) &&
            tries++ < 40
        ) {
            Thread.sleep(25)
            settle()
            allRoots = roots(this)
            mainTexts = allRoots.first().allTexts()
            overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
        }
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        assertTrue(
            "aviso '$expectedText' precisa aparecer dentro da folha/diálogo; overlay=$overlayTexts, main=$mainTexts",
            overlayTexts.any { it.contains(expectedText) },
        )
        assertFalse(
            "aviso '$expectedText' não pode aparecer atrás da folha/diálogo na janela principal; main=$mainTexts",
            mainTexts.any { it.contains(expectedText) },
        )
    }

    protected fun ShellTestActivity.assertDoesNotContain(substring: String) {
        val on = texts(this)
        assertTrue(
            "não esperava trecho '$substring' na tela; tem: $on",
            on.none { it.contains(substring) },
        )
    }

    protected fun ShellTestActivity.awaitEnabled(label: String) {
        var tries = 0
        while (tries++ < 40) {
            val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
                candidate.config.contains(SemanticsActions.OnClick) &&
                    candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            }
            if (node != null && !node.config.contains(SemanticsProperties.Disabled)) return
            Thread.sleep(25)
            settle()
        }
    }

    protected fun ShellTestActivity.awaitEnabledByContentDescription(description: String) {
        var tries = 0
        while (tries++ < 40) {
            val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
                candidate.config.contains(SemanticsActions.OnClick) &&
                    candidate.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
            }
            if (node != null && !node.config.contains(SemanticsProperties.Disabled)) return
            Thread.sleep(25)
            settle()
        }
    }

    protected fun ShellTestActivity.tapOutsideSheet() {
        val scrim = roots(this).last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                !node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        } ?: error("nenhum scrim encontrado na janela da folha")
        val ret = scrim.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o toque fora da folha foi recusado" }
        settle()
    }

    protected fun ShellTestActivity.dismissSheet() {
        val dismissNodes = roots(this).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .toList()
        assertTrue("esperava ação Dismiss na janela da folha", dismissNodes.isNotEmpty())
        dismissNodes.forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
    }

    protected fun pressTopDialogBack() {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava folha aberta para apertar Voltar", dialog)
        dialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    protected fun flowFieldTexts(activity: BarbeariaDefectsFlowActivity): List<String> =
        flowRoots(activity).flatMap { it.walk().toList() }.mapNotNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }


    // Procura por EditableText (e não SetText) porque campos readOnly podem omitir a ação SetText.
    protected fun BarbeariaDefectsFlowActivity.flowFindEditableField(label: String): SemanticsNode =
        flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${flowTexts(this)}")

    protected fun BarbeariaDefectsFlowActivity.flowEditableText(label: String): String =
        flowFindEditableField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    protected fun BarbeariaDefectsFlowActivity.flowIsDisabled(label: String): Boolean {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    protected fun awaitFlowCondition(message: String, check: () -> Boolean) {
        var tries = 0
        while (!check() && tries++ < 200) {
            Thread.sleep(25)
            flowSettle()
        }
        assertTrue(message, check())
    }
}
