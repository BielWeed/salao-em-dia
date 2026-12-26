package com.barberflow.app.ui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.NO_ACTIVE_SERVICE_ROBOT_WARNING
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.scheduleBlockRange
import com.barberflow.app.screens.barbeariaNowEpochMs
import com.barberflow.app.screens.limitCatalogName
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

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
 * Testes de tela em Robolectric/Compose para os defeitos do cadastro da Barbearia:
 * - B1: preço acima de R$ 99.999,99 recusado dentro da folha e limite exato aceito.
 * - B2: nomes duplicados de serviços e profissionais recusados sem caixa/acento/espaços extras.
 * - B3: desativar serviço ou profissional com horários futuros confirmados pede confirmação.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class BarbeariaDefectsTest : ShellHarness() {
    override val semAnimacao = true


    private var flowController: ActivityController<BarbeariaDefectsFlowActivity>? = null

    @After
    fun tearDownFlowActivity() {
        flowController?.let { runCatching { it.pause().stop().destroy() } }
        flowController = null
        BarbeariaDefectsFlowActivity.contentProvider = null
    }

    private fun launchWithFlows(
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

    private fun recreateFlowActivity(): BarbeariaDefectsFlowActivity {
        val active = requireNotNull(flowController)
        active.recreate()
        flowSettle()
        return active.get()
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flowSettle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            val activity = flowController?.get() ?: return@repeat
            val windows = listOf(activity.window.decorView) +
                ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
            windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun flowRoots(activity: BarbeariaDefectsFlowActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.rootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun flowTexts(activity: BarbeariaDefectsFlowActivity): List<String> =
        flowRoots(activity).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    private fun BarbeariaDefectsFlowActivity.flowShows(vararg expected: String) {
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

    private fun BarbeariaDefectsFlowActivity.flowDoesNotShow(vararg unexpected: String) {
        val on = flowTexts(this)
        for (text in unexpected) {
            assertFalse("não esperava '$text' na tela; tem: $on", on.any { it == text })
        }
    }

    private fun BarbeariaDefectsFlowActivity.flowClick(label: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        flowSettle()
    }

    private fun BarbeariaDefectsFlowActivity.flowClickLast(label: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        flowSettle()
    }

    private fun BarbeariaDefectsFlowActivity.flowClickByContentDescription(description: String) {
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

    private fun BarbeariaDefectsFlowActivity.flowSetText(label: String, value: String) {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${flowTexts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        flowSettle()
    }

    private fun BarbeariaDefectsFlowActivity.flowAwaitEnabled(label: String) {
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

    private fun BarbeariaDefectsFlowActivity.flowAssertShownOnlyInsideOverlay(expectedText: String) {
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

    private fun <T> awaitFlowDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            flowSettle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun ShellTestActivity.editableText(label: String): String {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.SetText) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    }

    private fun ShellTestActivity.awaitEditableText(label: String, expected: String): String {
        var value = editableText(label)
        var tries = 0
        while (value != expected && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = editableText(label)
        }
        return value
    }

    private fun ShellTestActivity.clickByContentDescription(description: String) {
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

    private fun ShellTestActivity.isChipSelected(description: String): Boolean =
        roots(this).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.Selected) == true &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == description || desc.startsWith("$description, ") }
                }
        }

    private fun ShellTestActivity.buttonTexts(label: String): List<String> {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        return node.allTexts()
    }

    private fun ShellTestActivity.clickPrefix(prefix: String) {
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

    private fun ShellTestActivity.awaitDatePickerDay(dayOfMonth: Int, year: Int): SemanticsNode {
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

    private fun ShellTestActivity.pickHour(buttonLabel: String, hour: Int, expectedClock: String) {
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

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        var tries = 0
        while (!condition() && tries++ < 40) {
            Thread.sleep(25)
            settle()
        }
        return condition()
    }

    private fun SemanticsNode.allTexts(): List<String> =
        walk().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }.toList()

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun ShellTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.setText(label: String, value: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
        val ok = node.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo '$label' recusou o texto '$value'" }
        settle()
    }

    private fun ShellTestActivity.assertShownOnlyInsideOverlay(expectedText: String) {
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

    private fun ShellTestActivity.assertDoesNotContain(substring: String) {
        val on = texts(this)
        assertTrue(
            "não esperava trecho '$substring' na tela; tem: $on",
            on.none { it.contains(substring) },
        )
    }

    private fun ShellTestActivity.awaitEnabled(label: String) {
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

    private fun ShellTestActivity.tapOutsideSheet() {
        val scrim = roots(this).last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty() &&
                !node.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty()
        } ?: error("nenhum scrim encontrado na janela da folha")
        val ret = scrim.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o toque fora da folha foi recusado" }
        settle()
    }

    private fun ShellTestActivity.dismissSheet() {
        val dismissNodes = roots(this).last().walk()
            .filter { it.config.contains(SemanticsActions.Dismiss) }
            .toList()
        assertTrue("esperava ação Dismiss na janela da folha", dismissNodes.isNotEmpty())
        dismissNodes.forEach { it.config[SemanticsActions.Dismiss].action?.invoke() }
        settle()
    }

    private fun pressTopDialogBack() {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? ComponentDialog
        assertNotNull("esperava folha aberta para apertar Voltar", dialog)
        dialog!!.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    @Test
    fun `B1 service sheet rejects price above 99999_99 inside sheet and accepts exact ceiling`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "+ Adicionar")
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Nome do serviço", "Preço em reais", "Adicionar serviço")

        activity.setText("Nome do serviço", "Pacote VIP")
        activity.setText("Preço em reais", "100000,00")
        activity.click("Adicionar serviço")
        activity.assertShownOnlyInsideOverlay("O preço máximo é R$ 99.999,99.")
        Thread.sleep(100)
        settle()
        assertTrue("preço acima do teto não pode ser salvo", runBlocking { db.dao().services().first() }.isEmpty())

        activity.setText("Preço em reais", "99999,99")
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.", "Pacote VIP", "R$ 99.999,99")
        val saved = awaitDb({ db.dao().services().first() }, { it.size == 1 })
        assertEquals(9_999_999L, saved.single().priceCents)
    }

    @Test
    fun `B2 duplicate service and professional names are refused inside sheets and on rename`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte Clássico", 30, 3_500L))
            db.dao().saveService(ServiceEntity("s2", "Barba", 20, 2_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "João"))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte Clássico", "Barba", "João", "Lucas")

        // 1) Novo serviço com nome duplicado (sem caixa, sem acento, espaços extras)
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Adicionar serviço")
        activity.setText("Nome do serviço", "  corte   classico  ")
        activity.click("Adicionar serviço")
        activity.assertShownOnlyInsideOverlay("Já existe um serviço com esse nome.")
        Thread.sleep(100)
        settle()
        assertEquals(2, runBlocking { db.dao().services().first() }.size)
        activity.click("Cancelar")
        activity.shows("Sair sem salvar?", "Sair sem salvar")
        activity.click("Sair sem salvar")
        activity.doesNotShow("Novo serviço")

        // 2) Editar serviço: recusa nome de outro serviço, mas permite manter o próprio nome
        activity.click("Barba")
        activity.shows("Editar serviço", "Salvar serviço")
        activity.setText("Nome do serviço", "CORTE CLASSICO")
        activity.click("Salvar serviço")
        activity.assertShownOnlyInsideOverlay("Já existe um serviço com esse nome.")
        assertEquals("Barba", runBlocking { db.dao().service("s2") }?.name)

        activity.setText("Nome do serviço", "BARBA")
        activity.click("Salvar serviço")
        activity.shows("Serviço salvo.", "BARBA")
        assertEquals("BARBA", awaitDb({ db.dao().service("s2")?.name }, { it == "BARBA" }))
        settle()
        activity.doesNotShow("Editar serviço")

        // 3) Novo profissional com nome duplicado
        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional", "Adicionar profissional")
        activity.setText("Nome do profissional", "  joao  ")
        activity.click("Adicionar profissional")
        activity.assertShownOnlyInsideOverlay("Já existe um profissional com esse nome.")
        Thread.sleep(100)
        settle()
        assertEquals(2, runBlocking { db.dao().professionals().first() }.size)
        activity.click("Cancelar")
        activity.shows("Sair sem salvar?", "Sair sem salvar")
        activity.click("Sair sem salvar")
        activity.doesNotShow("Novo profissional")

        // 4) Renomear profissional: recusa nome de outro profissional, mas permite manter o próprio nome
        activity.click("Lucas")
        activity.shows("Salvar nome", "Aceita novas reservas")
        activity.setText("Nome do profissional", "JOAO")
        activity.click("Salvar nome")
        activity.shows("Já existe um profissional com esse nome.")
        Thread.sleep(100)
        settle()
        assertEquals("Lucas", runBlocking { db.dao().professional("p2") }?.name)

        activity.setText("Nome do profissional", "lucas")
        activity.click("Salvar nome")
        activity.shows("Profissional salvo.")
        assertEquals("lucas", awaitDb({ db.dao().professional("p2")?.name }, { it == "lucas" }))
    }

    @Test
    fun `B3 deactivating service or professional with future confirmed appointments asks confirmation and skips dialog otherwise`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        barbeariaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                db.dao().saveService(ServiceEntity("s2", "Barba", 20, 2_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p1", "João", active = true))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas", active = true))
                db.dao().saveProfessional(ProfessionalEntity("p3", "Carlos", active = true))

                val hourMs = 3_600_000L
                val halfHourMs = 1_800_000L
                // s1 ("Corte"): 2 futuros CONFIRMED (p1 e p3), 1 passado CONFIRMED, 1 futuro CANCELLED.
                // p1 ("João"): 1 futuro CONFIRMED (a1), 1 passado CONFIRMED (a3), 1 futuro CANCELLED (a4).
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", fakeNow + hourMs, fakeNow + hourMs + halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a2", "c1", "p3", "s1", fakeNow + 2 * hourMs, fakeNow + 2 * hourMs + halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a3", "c1", "p1", "s1", fakeNow - hourMs, fakeNow - halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a4", "c1", "p1", "s1", fakeNow + 3 * hourMs, fakeNow + 3 * hourMs + halfHourMs, "CANCELLED"))
                // s2 ("Barba") e p2 ("Lucas"): apenas 1 começando exatamente agora (== fakeNow) e 1 futuro CANCELLED -> 0 futuros CONFIRMED.
                db.dao().insertAppointment(AppointmentEntity("a5", "c1", "p2", "s2", fakeNow, fakeNow + halfHourMs, "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a6", "c1", "p2", "s2", fakeNow + 4 * hourMs, fakeNow + 4 * hourMs + halfHourMs, "CANCELLED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Corte", "Barba", "João", "Lucas", "Carlos")

            // 1) Serviço com 2 horários futuros: pede confirmação; cancelar mantém ativo; confirmar desativa; religar não abre diálogo.
            val expectedServiceMessage =
                "Corte tem 2 horários marcados. Eles continuam valendo, mas não poderão ser remarcados enquanto estiver desativado. Desativar mesmo assim?"
            activity.click("Corte")
            activity.shows("Editar serviço", "Serviço ativo", "Aparece para novos agendamentos.")
            activity.click("Serviço ativo")
            activity.shows("Desativar serviço?", expectedServiceMessage, "Desativar", "Cancelar")
            assertEquals(true, runBlocking { db.dao().service("s1")?.active })

            activity.click("Cancelar")
            activity.doesNotShow("Desativar serviço?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, runBlocking { db.dao().service("s1")?.active })

            activity.click("Serviço ativo")
            activity.shows("Desativar serviço?", expectedServiceMessage, "Desativar")
            activity.click("Desativar")
            activity.doesNotShow("Desativar serviço?")
            assertEquals(false, awaitDb({ db.dao().service("s1")?.active }, { it == false }))
            activity.shows("Desativado para novos agendamentos.", "Serviço atualizado. Agendamentos existentes foram preservados.")
            activity.awaitEnabled("Serviço ativo")

            activity.click("Serviço ativo")
            activity.doesNotShow("Desativar serviço?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, awaitDb({ db.dao().service("s1")?.active }, { it == true }))
            activity.shows("Aparece para novos agendamentos.")
            activity.awaitEnabled("Cancelar")
            activity.click("Cancelar")
            activity.doesNotShow("Editar serviço")

            // 2) Serviço sem horários futuros confirmados: desativa direto sem diálogo.
            activity.click("Barba")
            activity.shows("Editar serviço", "Serviço ativo", "Aparece para novos agendamentos.")
            activity.click("Serviço ativo")
            activity.doesNotShow("Desativar serviço?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(false, awaitDb({ db.dao().service("s2")?.active }, { it == false }))
            activity.shows("Desativado para novos agendamentos.")
            activity.awaitEnabled("Cancelar")
            activity.click("Cancelar")
            activity.doesNotShow("Editar serviço")

            // 3) Profissional com 1 horário futuro: pede confirmação; cancelar mantém ativo; confirmar pausa; religar não abre diálogo.
            val expectedProMessage =
                "João tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?"
            activity.click("João")
            activity.shows("Aceita novas reservas", "Disponível para novos agendamentos.")
            activity.click("Aceita novas reservas")
            activity.shows("Desativar profissional?", expectedProMessage, "Desativar", "Cancelar")
            assertEquals(true, runBlocking { db.dao().professional("p1")?.active })

            activity.click("Cancelar")
            activity.doesNotShow("Desativar profissional?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, runBlocking { db.dao().professional("p1")?.active })

            activity.click("Aceita novas reservas")
            activity.shows("Desativar profissional?", expectedProMessage, "Desativar")
            activity.click("Desativar")
            activity.doesNotShow("Desativar profissional?")
            assertEquals(false, awaitDb({ db.dao().professional("p1")?.active }, { it == false }))
            activity.shows("Pausado para novos agendamentos.", "Profissional atualizado. Agendamentos existentes foram preservados.")
            activity.awaitEnabled("Aceita novas reservas")

            activity.click("Aceita novas reservas")
            activity.doesNotShow("Desativar profissional?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(true, awaitDb({ db.dao().professional("p1")?.active }, { it == true }))
            activity.shows("Disponível para novos agendamentos.")
            activity.awaitEnabled("Aceita novas reservas")

            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Serviços", "Equipe", "Lucas")

            // 4) Profissional sem horários futuros confirmados: pausa direto sem diálogo.
            activity.click("Lucas")
            activity.shows("Aceita novas reservas", "Disponível para novos agendamentos.")
            activity.click("Aceita novas reservas")
            activity.doesNotShow("Desativar profissional?")
            activity.assertDoesNotContain("Desativar mesmo assim?")
            assertEquals(false, awaitDb({ db.dao().professional("p2")?.active }, { it == false }))
            activity.shows("Pausado para novos agendamentos.")
        } finally {
            barbeariaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `B4 saving time block with overlapping future appointments asks confirmation with count and skips dialog otherwise`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        fun at(date: LocalDate, hour: Int, minute: Int): Long =
            LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

        val fakeNow = at(monday, 8, 0)
        val a1 = AppointmentEntity("a1", "c1", "p1", "s1", at(monday, 10, 0), at(monday, 10, 30), "CONFIRMED")
        val a2 = AppointmentEntity("a2", "c1", "p1", "s1", at(monday, 14, 0), at(monday, 14, 30), "CONFIRMED")
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessional(ProfessionalEntity("p1", "João"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas"))
                db.dao().saveProfessional(ProfessionalEntity("p3", "Carlos"))

                // p1 ("João"): 2 futuros CONFIRMED no dia 03/02 (a1, a2), 1 passado, 1 cancelado e 1 em outro dia.
                db.dao().insertAppointment(a1)
                db.dao().insertAppointment(a2)
                db.dao().insertAppointment(AppointmentEntity("a3", "c1", "p1", "s1", at(monday, 7, 0), at(monday, 7, 30), "CONFIRMED"))
                db.dao().insertAppointment(AppointmentEntity("a4", "c1", "p1", "s1", at(monday, 15, 0), at(monday, 15, 30), "CANCELLED"))
                db.dao().insertAppointment(AppointmentEntity("a5", "c1", "p1", "s1", at(monday.plusDays(1), 10, 0), at(monday.plusDays(1), 10, 30), "CONFIRMED"))
                // Outro profissional no mesmo dia não pode entrar na contagem de João.
                db.dao().insertAppointment(AppointmentEntity("a6", "c1", "p2", "s1", at(monday, 11, 0), at(monday, 11, 30), "CONFIRMED"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("João", "Carlos")

            // 1) Bloqueio sobre 2 agendamentos -> diálogo com "2"; voltar não salva; confirmar salva e preserva os 2.
            val expectedBlockMessage =
                "2 clientes já marcados nesse período. Os agendamentos continuam marcados; avise os clientes ou remarque."
            activity.click("João")
            activity.shows("Folgas e bloqueios")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 03/02/2031", "Salvar bloqueio")
            activity.awaitEnabled("Salvar bloqueio")
            activity.click("Salvar bloqueio")
            activity.shows("Salvar bloqueio?", expectedBlockMessage, "Confirmar", "Voltar")
            assertTrue("bloqueio não pode ser salvo antes da confirmação", runBlocking { db.dao().allTimeBlocks() }.isEmpty())

            activity.click("Voltar")
            activity.doesNotShow("Salvar bloqueio?")
            activity.assertDoesNotContain("avise os clientes ou remarque.")
            Thread.sleep(100)
            settle()
            assertTrue("voltar não pode salvar o bloqueio", runBlocking { db.dao().allTimeBlocks() }.isEmpty())

            activity.awaitEnabled("Salvar bloqueio")
            activity.click("Salvar bloqueio")
            activity.shows("Salvar bloqueio?", expectedBlockMessage, "Confirmar")
            activity.awaitEnabled("Confirmar")
            activity.click("Confirmar")
            activity.doesNotShow("Salvar bloqueio?")
            val savedBlocks = awaitDb({ db.dao().allTimeBlocks().filter { it.professionalId == "p1" } }, { it.size == 1 })
            assertEquals(1, savedBlocks.size)
            activity.shows("Bloqueio salvo. Confira os agendamentos já marcados.")
            assertEquals(a1, runBlocking { db.dao().appointment("a1") })
            assertEquals(a2, runBlocking { db.dao().appointment("a2") })

            // 2) Profissional sem agendamentos no dia -> salva direto sem diálogo.
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Serviços", "Equipe", "Carlos")
            activity.click("Carlos")
            activity.shows("Folgas e bloqueios")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 03/02/2031", "Salvar bloqueio")
            activity.awaitEnabled("Salvar bloqueio")
            activity.click("Salvar bloqueio")
            val carlosBlocks = awaitDb({ db.dao().allTimeBlocks().filter { it.professionalId == "p3" } }, { it.size == 1 })
            assertEquals(1, carlosBlocks.size)
            activity.doesNotShow("Salvar bloqueio?")
            activity.assertDoesNotContain("avise os clientes ou remarque.")
            activity.shows("Bloqueio salvo. Confira os agendamentos já marcados.")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `B5 shortening or removing working hours with future appointments asks confirmation with count and saves directly otherwise`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        fun at(date: LocalDate, hour: Int, minute: Int): Long =
            LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

        val fakeNow = at(monday, 8, 0)
        val a1 = AppointmentEntity("a1", "c1", "p1", "s1", at(monday, 12, 0), at(monday, 12, 30), "CONFIRMED")
        val a2 = AppointmentEntity("a2", "c1", "p1", "s1", at(monday.plusWeeks(1), 12, 15), at(monday.plusWeeks(1), 12, 45), "CONFIRMED")
        val a3 = AppointmentEntity("a3", "c1", "p1", "s1", at(monday, 10, 0), at(monday, 10, 30), "CONFIRMED")
        val a6 = AppointmentEntity("a6", "c1", "p2", "s1", at(monday, 10, 0), at(monday, 10, 30), "CONFIRMED")
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessional(ProfessionalEntity("p1", "João"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Lucas"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 1, 9 * 60, 18 * 60))

                // p1 ("João"): a1 e a2 ficam fora ao inserir intervalo 12:00-13:00; a3 segue dentro; cancelado e passado ignorados.
                db.dao().insertAppointment(a1)
                db.dao().insertAppointment(a2)
                db.dao().insertAppointment(a3)
                db.dao().insertAppointment(AppointmentEntity("a4", "c1", "p1", "s1", at(monday, 12, 30), at(monday, 13, 0), "CANCELLED"))
                db.dao().insertAppointment(AppointmentEntity("a5", "c1", "p1", "s1", at(monday.minusWeeks(1), 12, 0), at(monday.minusWeeks(1), 12, 30), "CONFIRMED"))
                // p2 ("Lucas"): apenas 1 agendamento às 10:00 (fora do intervalo 12:00-13:00 -> 0 afetados).
                db.dao().insertAppointment(a6)
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("João", "Lucas")

            // 1) Encurtar jornada de João (inserindo intervalo 12:00-13:00) -> diálogo com "2"; voltar não salva; confirmar salva e preserva os 2.
            val expectedShortenMessage =
                "2 clientes já marcados fora da nova jornada. Os agendamentos continuam marcados; avise os clientes ou remarque."
            activity.click("João")
            activity.shows("Segunda-feira", "09:00–18:00", "Editar horário")
            activity.click("Editar horário")
            activity.shows("Tem intervalo?", "Salvar alteração")
            activity.click("Tem intervalo?")
            activity.shows("Início do intervalo", "Fim do intervalo")
            activity.click("Salvar alteração")
            activity.shows("Salvar jornada?", expectedShortenMessage, "Confirmar", "Voltar")
            assertEquals(
                listOf(9 * 60 to 18 * 60),
                runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p1" }.map { it.startMinute to it.endMinute } },
            )

            activity.click("Voltar")
            activity.doesNotShow("Salvar jornada?")
            activity.assertDoesNotContain("avise os clientes ou remarque.")
            Thread.sleep(100)
            settle()
            assertEquals(
                listOf(9 * 60 to 18 * 60),
                runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p1" }.map { it.startMinute to it.endMinute } },
            )

            activity.awaitEnabled("Salvar alteração")
            activity.click("Salvar alteração")
            activity.shows("Salvar jornada?", expectedShortenMessage, "Confirmar")
            activity.awaitEnabled("Confirmar")
            activity.click("Confirmar")
            activity.doesNotShow("Salvar jornada?")
            val splitHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p1" } }, { it.size == 2 })
            assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 18 * 60), splitHours.map { it.startMinute to it.endMinute })
            activity.shows("Jornada salva. Agendamentos existentes foram preservados.")
            assertEquals(a1, runBlocking { db.dao().appointment("a1") })
            assertEquals(a2, runBlocking { db.dao().appointment("a2") })
            assertEquals(a3, runBlocking { db.dao().appointment("a3") })

            // 2) Remover expediente 09:00-12:00 de João (tem 1 cliente marcado: a3) -> diálogo com "1"; voltar não remove; confirmar remove e preserva a3.
            val expectedRemoveMessage =
                "1 cliente já marcado nesse expediente. Os agendamentos continuam marcados; avise os clientes ou remarque."
            activity.shows("09:00–12:00", "13:00–18:00")
            activity.awaitEnabled("Remover")
            activity.click("Remover")
            activity.shows("Remover horário?", expectedRemoveMessage, "Confirmar", "Voltar")

            activity.click("Voltar")
            activity.doesNotShow("Remover horário?")
            assertEquals(2, runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p1" } }.size)

            activity.awaitEnabled("Remover")
            activity.click("Remover")
            activity.shows("Remover horário?", expectedRemoveMessage, "Confirmar")
            activity.awaitEnabled("Confirmar")
            activity.click("Confirmar")
            activity.doesNotShow("Remover horário?")
            val remainingHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p1" } }, { it.size == 1 })
            assertEquals(listOf(13 * 60 to 18 * 60), remainingHours.map { it.startMinute to it.endMinute })
            activity.shows("Horário removido.")
            assertEquals(a3, runBlocking { db.dao().appointment("a3") })

            // 3) Encurtar jornada de Lucas sem agendamentos afetados -> salva direto sem diálogo.
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Serviços", "Equipe", "Lucas")
            activity.click("Lucas")
            activity.shows("Segunda-feira", "09:00–18:00", "Editar horário")
            activity.click("Editar horário")
            activity.click("Tem intervalo?")
            activity.awaitEnabled("Salvar alteração")
            activity.click("Salvar alteração")
            val lucasHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p2" } }, { it.size == 2 })
            assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 18 * 60), lucasHours.map { it.startMinute to it.endMinute })
            activity.doesNotShow("Salvar jornada?")
            activity.assertDoesNotContain("avise os clientes ou remarque.")
            activity.shows("Jornada salva. Agendamentos existentes foram preservados.")
            assertEquals(a6, runBlocking { db.dao().appointment("a6") })
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `changing service price with future confirmed appointments shows non-blocking notice and omits it when count is zero`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        barbeariaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "11900000001"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L, active = true))
                db.dao().saveService(ServiceEntity("s2", "Barba", 20, 2_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p1", "João", active = true))

                val hourMs = 3_600_000L
                val halfHourMs = 1_800_000L
                // s1 ("Corte"): 2 futuros CONFIRMED + 1 passado + 1 cancelado -> N = 2.
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", fakeNow + hourMs, fakeNow + hourMs + halfHourMs, "CONFIRMED", priceCents = 3_500L))
                db.dao().insertAppointment(AppointmentEntity("a2", "c1", "p1", "s1", fakeNow + 2 * hourMs, fakeNow + 2 * hourMs + halfHourMs, "CONFIRMED", priceCents = 3_500L))
                db.dao().insertAppointment(AppointmentEntity("a3", "c1", "p1", "s1", fakeNow - hourMs, fakeNow - halfHourMs, "CONFIRMED", priceCents = 3_500L))
                db.dao().insertAppointment(AppointmentEntity("a4", "c1", "p1", "s1", fakeNow + 3 * hourMs, fakeNow + 3 * hourMs + halfHourMs, "CANCELLED", priceCents = 3_500L))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Corte", "Barba")

            // 1) Reajuste de Corte com 2 futuros confirmados -> aviso simples não-bloqueante; agendamentos mantêm 3500.
            activity.click("Corte")
            activity.shows("Editar serviço", "Salvar serviço")
            activity.setText("Preço em reais", "50,00")
            activity.click("Salvar serviço")
            assertEquals(5_000L, awaitDb({ db.dao().service("s1")?.priceCents }, { it == 5_000L }))
            activity.shows("Serviço salvo. Os 2 horários já marcados continuam com o preço antigo.")
            activity.doesNotShow("Editar serviço")
            assertEquals(3_500L, runBlocking { db.dao().appointment("a1")?.priceCents })
            assertEquals(3_500L, runBlocking { db.dao().appointment("a2")?.priceCents })

            // 2) Reajuste de Barba com 0 futuros confirmados -> mensagem normal sem aviso de preço antigo.
            activity.click("Barba")
            activity.shows("Editar serviço", "Salvar serviço")
            activity.setText("Preço em reais", "30,00")
            activity.click("Salvar serviço")
            assertEquals(3_000L, awaitDb({ db.dao().service("s2")?.priceCents }, { it == 3_000L }))
            activity.shows("R$ 30", "Serviço salvo.")
            settle()
            activity.assertDoesNotContain("continuam com o preço antigo")
            activity.doesNotShow("Editar serviço")
        } finally {
            barbeariaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `deactivating service or professional checks database appointments even when screen list is stale`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 3, 10)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val hourMs = 3_600_000L
        val halfHourMs = 1_800_000L
        barbeariaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c-stale", "Tiago Nunes", "11911112222"))
                db.dao().saveService(ServiceEntity("s-stale", "Corte Navalhado", 40, 4_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p-stale", "Diego Alves", active = true))
                db.dao().insertAppointment(
                    AppointmentEntity(
                        id = "a-stale-1",
                        clientId = "c-stale",
                        professionalId = "p-stale",
                        serviceId = "s-stale",
                        startsAtEpochMs = fakeNow + hourMs,
                        endsAtEpochMs = fakeNow + hourMs + halfHourMs,
                        status = "CONFIRMED",
                        priceCents = 4_500L,
                    ),
                )
            }

            // A tela já recebeu appointmentsLoaded = true com lista vazia (foto antiga antes do robô marcar).
            val flows = OperationalDataFlows(
                services = { db.dao().services() },
                professionals = { db.dao().professionals() },
                clients = { db.dao().clients() },
                appointments = { flowOf(emptyList()) },
                workingHours = { db.dao().workingHours() },
                timeBlocks = { db.dao().timeBlocks() },
                messagingBindings = { db.dao().messagingBindings() },
                settings = { db.dao().settings() },
            )
            val activity = launchWithFlows(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)), flows)
            activity.flowShows("Corte Navalhado", "Diego Alves")

            // 1) Desativar serviço precisa enxergar o agendamento real do banco e abrir confirmação.
            val expectedServiceMsg =
                "Corte Navalhado tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?"
            activity.flowClick("Corte Navalhado")
            activity.flowShows("Editar serviço", "Serviço ativo")
            activity.flowClick("Serviço ativo")
            activity.flowShows("Desativar serviço?", expectedServiceMsg, "Desativar", "Cancelar")
            assertEquals(true, runBlocking { db.dao().service("s-stale")?.active })

            activity.flowClick("Cancelar")
            activity.flowDoesNotShow("Desativar serviço?")
            assertEquals(true, runBlocking { db.dao().service("s-stale")?.active })

            activity.flowAwaitEnabled("Serviço ativo")
            activity.flowClick("Serviço ativo")
            activity.flowShows("Desativar serviço?", expectedServiceMsg, "Desativar")
            activity.flowClick("Desativar")
            activity.flowDoesNotShow("Desativar serviço?")
            assertEquals(false, awaitFlowDb({ db.dao().service("s-stale")?.active }, { it == false }))
            activity.flowShows("Serviço atualizado. Agendamentos existentes foram preservados.")
            activity.flowAwaitEnabled("Cancelar")
            activity.flowClick("Cancelar")
            activity.flowDoesNotShow("Editar serviço")

            // 2) Desativar profissional também precisa enxergar o agendamento real do banco e abrir confirmação.
            val expectedProMsg =
                "Diego Alves tem 1 horário marcado. Ele continua valendo, mas não poderá ser remarcado enquanto estiver desativado. Desativar mesmo assim?"
            activity.flowClick("Diego Alves")
            activity.flowShows("Aceita novas reservas")
            activity.flowClick("Aceita novas reservas")
            activity.flowShows("Desativar profissional?", expectedProMsg, "Desativar", "Cancelar")
            assertEquals(true, runBlocking { db.dao().professional("p-stale")?.active })

            activity.flowClick("Desativar")
            activity.flowDoesNotShow("Desativar profissional?")
            assertEquals(false, awaitFlowDb({ db.dao().professional("p-stale")?.active }, { it == false }))
            activity.flowShows("Profissional atualizado. Agendamentos existentes foram preservados.")
        } finally {
            barbeariaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `editing or toggling deleted service or professional refuses with notice without recreating while new creation still works`() {
        val staleService = ServiceEntity("s-gone", "Degradê", 35, 4_000L, active = true)
        val stalePro = ProfessionalEntity("p-gone", "Caio Rocha", active = true)
        // A tela mostra registros que já não existem no banco (ex.: apagados antes da tela receber a nova lista).
        val flows = OperationalDataFlows(
            services = { MutableStateFlow(listOf(staleService)) },
            professionals = { MutableStateFlow(listOf(stalePro)) },
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
        )

        val activity = launchWithFlows(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)), flows)
        activity.flowShows("Degradê", "Caio Rocha")

        // 1) Serviço apagado: alternar ativo e salvar edição recusam dentro da folha e não recriam o registro.
        val serviceDeletedMessage = "Este serviço foi apagado. Feche e confira a lista."
        activity.flowClick("Degradê")
        activity.flowShows("Editar serviço", "Serviço ativo", "Salvar serviço")
        activity.flowClick("Serviço ativo")
        activity.flowAssertShownOnlyInsideOverlay(serviceDeletedMessage)
        assertNull("alternar serviço apagado não pode recriá-lo", runBlocking { db.dao().service("s-gone") })

        activity.flowAwaitEnabled("Salvar serviço")
        activity.flowSetText("Nome do serviço", "Degradê Navalhado")
        activity.flowClick("Salvar serviço")
        activity.flowAssertShownOnlyInsideOverlay(serviceDeletedMessage)
        assertNull("salvar serviço apagado não pode recriá-lo", runBlocking { db.dao().service("s-gone") })
        activity.flowAwaitEnabled("Cancelar")
        activity.flowClick("Cancelar")
        activity.flowShows("Sair sem salvar?", "Sair sem salvar")
        activity.flowClick("Sair sem salvar")
        activity.flowDoesNotShow("Editar serviço")

        // 2) Cadastro novo de serviço continua salvando normalmente.
        activity.flowClick("+ Adicionar")
        activity.flowShows("Novo serviço", "Adicionar serviço")
        activity.flowSetText("Nome do serviço", "Platinado")
        activity.flowSetText("Duração em minutos", "60")
        activity.flowSetText("Preço em reais", "90,00")
        activity.flowClick("Adicionar serviço")
        activity.flowShows("Serviço salvo.")
        val created = awaitFlowDb({ db.dao().services().first() }, { it.size == 1 })
        assertEquals("Platinado", created.single().name)
        assertEquals(60, created.single().durationMinutes)
        assertEquals(9_000L, created.single().priceCents)
        assertTrue(created.single().active)

        // 3) Profissional apagado: salvar nome e alternar ativo recusam com aviso e não recriam o registro.
        val proDeletedMessage = "Este profissional foi apagado. Volte e confira a lista."
        activity.flowClick("Caio Rocha")
        activity.flowShows("Salvar nome", "Aceita novas reservas")
        activity.flowSetText("Nome do profissional", "Caio Mendes")
        activity.flowClick("Salvar nome")
        activity.flowShows(proDeletedMessage)
        assertNull("salvar nome de profissional apagado não pode recriá-lo", runBlocking { db.dao().professional("p-gone") })

        activity.flowClick(proDeletedMessage)
        activity.flowDoesNotShow(proDeletedMessage)

        activity.flowAwaitEnabled("Aceita novas reservas")
        activity.flowClick("Aceita novas reservas")
        activity.flowShows(proDeletedMessage)
        assertNull("desativar profissional apagado não pode recriá-lo", runBlocking { db.dao().professional("p-gone") })
    }

    @Test
    fun `professional detail follows external name change without wiping unsaved edits on unrelated updates or rotation`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Bruno Lima", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Henrique Dias", active = true))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Bruno Lima", "Henrique Dias")
        activity.click("Bruno Lima")
        activity.shows("Salvar nome", "Aceita novas reservas")
        assertEquals("Bruno Lima", activity.editableText("Nome do profissional"))

        // 1) Restauração de cópia (ou troca externa no banco) atualiza o campo para o nome restaurado.
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p1", "Otávio Silva", active = true)) }
        activity.shows("Otávio Silva")
        assertEquals("Otávio Silva", activity.awaitEditableText("Nome do profissional", "Otávio Silva"))

        activity.click("Salvar nome")
        activity.shows("Profissional salvo.")
        assertEquals("Otávio Silva", runBlocking { db.dao().professional("p1")?.name })

        // 2) Mudança sem relação com o nome (pausar o profissional ou renomear outro) não apaga o que o dono digita.
        activity.setText("Nome do profissional", "Otávio Rascunho")
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Otávio Silva", active = false))
            db.dao().saveProfessional(ProfessionalEntity("p2", "Henrique Souza", active = true))
        }
        activity.shows("Pausado para novos agendamentos.")
        Thread.sleep(100)
        settle()
        assertEquals("Otávio Rascunho", activity.editableText("Nome do profissional"))

        // 3) Rotação preserva o texto digitado em vez de trocá-lo pelo nome gravado no banco.
        val rotated = recreateActivity()
        rotated.shows("Salvar nome", "Pausado para novos agendamentos.")
        Thread.sleep(100)
        settle()
        assertEquals("Otávio Rascunho", rotated.editableText("Nome do profissional"))

        // 4) Nova troca externa do nome gravado após a rotação volta a atualizar o campo.
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p1", "Vinícius Prado", active = false)) }
        rotated.shows("Vinícius Prado")
        assertEquals("Vinícius Prado", rotated.awaitEditableText("Nome do profissional", "Vinícius Prado"))
    }

    @Test
    fun `what is typed while the professional name is being saved is not lost when the saved name arrives`() {
        val profissional = ProfessionalEntity("p-nome", "Bruno Lima", active = true)
        runBlocking { db.dao().saveProfessional(profissional) }
        val profissionais = MutableStateFlow(listOf(profissional))
        val flows = OperationalDataFlows(
            services = { db.dao().services() },
            professionals = { profissionais },
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
        )
        val activity = launchWithFlows(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)), flows)
        activity.flowShows("Bruno Lima")
        activity.flowClick("Bruno Lima")
        activity.flowShows("Salvar nome")
        activity.flowSetText("Nome do profissional", "Bruno Reis")

        // O banco fica ocupado: a gravação não termina enquanto o nome gravado já chega na tela.
        val segura = CountDownLatch(1)
        val segurando = CountDownLatch(1)
        val ocupado = thread { db.runInTransaction { segurando.countDown(); segura.segura() } }
        try {
            assertTrue(segurando.await(10, TimeUnit.SECONDS))
            activity.flowClick("Salvar nome")
            activity.flowSetText("Nome do profissional", "Bruno Reis Neto")
            profissionais.value = listOf(profissional.copy(name = "Bruno Reis"))
            repeat(4) { flowSettle() }
            assertTrue("o que foi digitado durante o salvar fica no campo", "Bruno Reis Neto" in flowFieldTexts(activity))
        } finally {
            segura.countDown()
            ocupado.join(10_000)
        }
        activity.flowShows("Profissional salvo.")
        assertTrue("e continua lá depois de gravar", "Bruno Reis Neto" in flowFieldTexts(activity))
        assertEquals("Bruno Reis", runBlocking { db.dao().professional("p-nome")?.name })
    }

    @Test
    fun `rotating while the professional name is being saved finishes saving and preserves text typed afterwards`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p-giro", "Bruno Lima", active = true))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Bruno Lima")
        activity.click("Bruno Lima")
        activity.shows("Salvar nome")
        activity.setText("Nome do profissional", "Bruno Reis")

        val rotated: ShellTestActivity
        val segura = CountDownLatch(1)
        val segurando = CountDownLatch(1)
        val ocupado = thread { db.runInTransaction { segurando.countDown(); segura.segura() } }
        try {
            assertTrue(segurando.await(10, TimeUnit.SECONDS))
            activity.click("Salvar nome")
            activity.setText("Nome do profissional", "Bruno Reis Neto")
            Thread.sleep(100)
            rotated = recreateActivity()
        } finally {
            segura.countDown()
            ocupado.join(10_000)
        }

        assertEquals(
            "a gravação do nome tem de sobreviver ao giro",
            "Bruno Reis",
            awaitDb({ db.dao().professional("p-giro")?.name }, { it == "Bruno Reis" }),
        )
        rotated.shows("Bruno Reis", "Salvar nome")
        Thread.sleep(100)
        settle()
        assertEquals("o que foi digitado depois de salvar não pode sumir ao girar", "Bruno Reis Neto", rotated.editableText("Nome do profissional"))

        // Depois que o nome salvo chegou, proNameBeingSaved foi limpo e trocas externas voltam a atualizar o campo.
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p-giro", "Otávio Prado", active = true)) }
        rotated.shows("Otávio Prado")
        assertEquals("Otávio Prado", rotated.awaitEditableText("Nome do profissional", "Otávio Prado"))
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p-giro", "Bruno Reis", active = true)) }
        rotated.shows("Bruno Reis")
        assertEquals("Bruno Reis", rotated.awaitEditableText("Nome do profissional", "Bruno Reis"))
    }

    private fun flowFieldTexts(activity: BarbeariaDefectsFlowActivity): List<String> =
        flowRoots(activity).flatMap { it.walk().toList() }.mapNotNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }

    @Test
    fun `TeamSchedulePanel editing hours follows external change and deletion without wiping unsaved edits on unrelated updates or rotation`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Renato Souza", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Renato Souza")
        activity.click("Renato Souza")
        activity.shows("Segunda-feira", "09:00–18:00", "Editar horário")
        activity.click("Editar horário")
        activity.shows("Salvar alteração", "Cancelar edição")
        assertTrue(activity.buttonTexts("Abertura").contains("09:00"))
        assertTrue(activity.buttonTexts("Fechamento").contains("18:00"))

        // 1) Restauração de cópia (troca externa de w1 no banco) atualiza os campos em edição.
        runBlocking { db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 2, 10 * 60, 17 * 60)) }
        activity.shows("Terça-feira", "10:00–17:00")
        assertTrue(
            "os campos em edição precisam acompanhar a mudança externa do horário gravado",
            awaitCondition {
                activity.buttonTexts("Abertura").contains("10:00") &&
                    activity.buttonTexts("Fechamento").contains("17:00") &&
                    activity.isChipSelected("Terça-feira") &&
                    !activity.isChipSelected("Segunda-feira")
            },
        )

        // 2) Mudança sem relação com w1 (outro horário w2) não apaga ajustes locais feitos pelo dono.
        activity.clickByContentDescription("Quarta-feira")
        activity.click("Tem intervalo?")
        activity.shows("Início do intervalo", "Fim do intervalo")
        assertTrue(activity.isChipSelected("Quarta-feira"))

        runBlocking { db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p1", 5, 8 * 60, 12 * 60)) }
        activity.shows("Sexta-feira", "08:00–12:00")
        Thread.sleep(100)
        settle()
        assertTrue("chip Terça-feira precisa continuar marcado", activity.isChipSelected("Terça-feira"))
        assertTrue("chip Quarta-feira precisa continuar marcado", activity.isChipSelected("Quarta-feira"))
        assertTrue(activity.buttonTexts("Abertura").contains("10:00"))
        assertTrue(activity.buttonTexts("Fechamento").contains("17:00"))
        activity.shows("Início do intervalo", "Salvar alteração")

        // 3) Rotação preserva os ajustes locais em edição sem trocá-los pelos valores gravados.
        val rotated = recreateActivity()
        rotated.shows("Sexta-feira", "08:00–12:00", "Salvar alteração", "Início do intervalo")
        Thread.sleep(100)
        settle()
        assertTrue("chip Terça-feira precisa sobreviver à rotação", rotated.isChipSelected("Terça-feira"))
        assertTrue("chip Quarta-feira precisa sobreviver à rotação", rotated.isChipSelected("Quarta-feira"))
        assertTrue(rotated.buttonTexts("Abertura").contains("10:00"))
        assertTrue(rotated.buttonTexts("Fechamento").contains("17:00"))

        // 4) Remoção externa do horário em edição sai do modo de edição.
        runBlocking { db.dao().deleteWorkingHours("w1") }
        rotated.shows("Salvar jornada")
        rotated.doesNotShow("Cancelar edição", "Salvar alteração", "10:00–17:00")
    }

    @Test
    fun `service and professional name inputs cap at 120 chars without splitting emoji while existing longer names stay stored`() {
        val legacyServiceName = "S".repeat(150)
        val legacyProName = "P".repeat(150)
        runBlocking {
            db.dao().saveService(ServiceEntity("s-legacy", legacyServiceName, 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p-legacy", legacyProName))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Equipe")

        // 1) Novo serviço: corta em 120 sem partir emoji ao meio e aceita 120 exatos.
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Nome do serviço", "Adicionar serviço")
        activity.setText("Nome do serviço", "A".repeat(119) + "😀" + "Z".repeat(50))
        assertEquals("A".repeat(119), activity.editableText("Nome do serviço"))
        activity.setText("Nome do serviço", "C".repeat(120))
        assertEquals("C".repeat(120), activity.editableText("Nome do serviço"))
        activity.setText("Nome do serviço", "D".repeat(150))
        assertEquals("D".repeat(120), activity.editableText("Nome do serviço"))
        activity.click("Adicionar serviço")
        activity.shows("Serviço salvo.", "D".repeat(120))
        val savedService = awaitDb({ db.dao().services().first() }, { it.size == 2 })
            .single { it.id != "s-legacy" }
        assertEquals("D".repeat(120), savedService.name)
        settle()
        activity.doesNotShow("Novo serviço")

        // 2) Editar serviço: emoji inteiro que termina no 120º char é preservado.
        activity.click("D".repeat(120))
        activity.shows("Editar serviço", "Salvar serviço")
        activity.setText("Nome do serviço", "E".repeat(118) + "😀" + "Z".repeat(20))
        assertEquals("E".repeat(118) + "😀", activity.editableText("Nome do serviço"))
        activity.click("Cancelar")
        activity.shows("Sair sem salvar?", "Sair sem salvar")
        activity.click("Sair sem salvar")
        activity.doesNotShow("Editar serviço")

        // 3) Novo profissional: corta em 120 sem partir emoji ao meio.
        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional", "Nome do profissional", "Adicionar profissional")
        activity.setText("Nome do profissional", "M".repeat(119) + "💈" + "Z".repeat(30))
        assertEquals("M".repeat(119), activity.editableText("Nome do profissional"))
        activity.setText("Nome do profissional", "N".repeat(150))
        assertEquals("N".repeat(120), activity.editableText("Nome do profissional"))
        activity.click("Adicionar profissional")
        activity.shows("Cadastro salvo. Toque no nome para configurar o expediente.", "N".repeat(120))
        val savedPro = awaitDb({ db.dao().professionals().first() }, { it.size == 2 })
            .single { it.id != "p-legacy" }
        assertEquals("N".repeat(120), savedPro.name)
        settle()
        activity.doesNotShow("Novo profissional")

        // 4) Editar nome do profissional no detalhe: corta em 120 sem partir emoji ao meio.
        activity.click("N".repeat(120))
        activity.shows("Salvar nome", "Aceita novas reservas")
        activity.setText("Nome do profissional", "R".repeat(119) + "💈" + "Z".repeat(30))
        assertEquals("R".repeat(119), activity.editableText("Nome do profissional"))
        activity.click("Salvar nome")
        activity.shows("Profissional salvo.")
        assertEquals("R".repeat(119), awaitDb({ db.dao().professional(savedPro.id)?.name }, { it == "R".repeat(119) }))

        // 5) Nomes já gravados maiores que 120 continuam gravados intactos no banco.
        assertEquals(legacyServiceName, runBlocking { db.dao().service("s-legacy")?.name })
        assertEquals(legacyProName, runBlocking { db.dao().professional("p-legacy")?.name })
    }

    @Test
    fun `service active switch reports pending edits honestly and keeps default message when nothing else changed`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte Clássico", 30, 3_500L, active = false))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte Clássico", "Inativo")

        // 1) Sem mudança pendente: ligar o interruptor mantém a mensagem atual e fechar fecha direto.
        activity.click("Corte Clássico")
        activity.shows("Editar serviço", "Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(true, awaitDb({ db.dao().service("s1")?.active }, { it == true }))
        activity.shows("Serviço atualizado. Agendamentos existentes foram preservados.")
        activity.assertDoesNotContain("Falta salvar as outras mudanças.")
        activity.awaitEnabled("Cancelar")
        activity.click("Cancelar")
        activity.doesNotShow("Sair sem salvar?", "Editar serviço")

        // 2) Com preço alterado: desligar e religar avisam que falta salvar as outras mudanças.
        activity.click("Corte Clássico")
        activity.shows("Editar serviço", "Serviço ativo")
        activity.setText("Preço em reais", "50,00")
        activity.click("Serviço ativo")
        assertEquals(false, awaitDb({ db.dao().service("s1")?.active }, { it == false }))
        assertEquals(3_500L, runBlocking { db.dao().service("s1")?.priceCents })
        activity.assertShownOnlyInsideOverlay("Serviço desativado. Falta salvar as outras mudanças.")
        activity.assertDoesNotContain("Serviço atualizado.")

        activity.awaitEnabled("Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(true, awaitDb({ db.dao().service("s1")?.active }, { it == true }))
        assertEquals(3_500L, runBlocking { db.dao().service("s1")?.priceCents })
        activity.assertShownOnlyInsideOverlay("Serviço ativado. Falta salvar as outras mudanças.")
        activity.assertDoesNotContain("Serviço atualizado.")

        // 3) Com duração alterada e preço restaurado: ainda avisa; salvar depois grava sem perguntar.
        activity.setText("Preço em reais", "35,00")
        activity.setText("Duração em minutos", "45")
        activity.awaitEnabled("Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(false, awaitDb({ db.dao().service("s1")?.active }, { it == false }))
        activity.assertShownOnlyInsideOverlay("Serviço desativado. Falta salvar as outras mudanças.")

        activity.awaitEnabled("Salvar serviço")
        activity.click("Salvar serviço")
        assertEquals(45, awaitDb({ db.dao().service("s1")?.durationMinutes }, { it == 45 }))
        assertEquals(false, runBlocking { db.dao().service("s1")?.active })
        activity.shows("Serviço salvo.")
        activity.doesNotShow("Sair sem salvar?", "Editar serviço")
    }

    @Test
    fun `service edit and new sheets confirm discard across all close paths and rotation while clean sheets close directly`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Barba Modelada", 25, 3_000L, active = true))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Barba Modelada")

        // 1) Folha de editar serviço intacta fecha direto em Cancelar, voltar, tocar fora e arrastar/Dismiss.
        activity.click("Barba Modelada")
        activity.shows("Editar serviço", "Cancelar")
        activity.click("Cancelar")
        activity.doesNotShow("Sair sem salvar?", "Editar serviço")

        activity.click("Barba Modelada")
        activity.shows("Editar serviço")
        pressTopDialogBack()
        assertTrue("folha intacta deve fechar no voltar", awaitCondition { texts(activity).none { it == "Editar serviço" } })
        activity.doesNotShow("Sair sem salvar?")

        activity.click("Barba Modelada")
        activity.shows("Editar serviço")
        activity.tapOutsideSheet()
        assertTrue("folha intacta deve fechar ao tocar fora", awaitCondition { texts(activity).none { it == "Editar serviço" } })
        activity.doesNotShow("Sair sem salvar?")

        activity.click("Barba Modelada")
        activity.shows("Editar serviço")
        activity.dismissSheet()
        assertTrue("folha intacta deve fechar no arrastar/Dismiss", awaitCondition { texts(activity).none { it == "Editar serviço" } })
        activity.doesNotShow("Sair sem salvar?")

        // 2) Folha de editar serviço com alteração não salva pergunta em todas as formas de fechar e sobrevive ao giro.
        activity.click("Barba Modelada")
        activity.shows("Editar serviço")
        activity.setText("Preço em reais", "42,00")

        activity.click("Cancelar")
        activity.shows(
            "Sair sem salvar?",
            "Você fez alterações que ainda não foram salvas. Se sair agora, elas serão perdidas.",
            "Continuar editando",
            "Sair sem salvar",
        )
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")
        assertEquals("42,00", activity.editableText("Preço em reais"))

        pressTopDialogBack()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")

        activity.tapOutsideSheet()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")

        activity.dismissSheet()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")

        val rotated = recreateActivity()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Sair sem salvar")
        rotated.doesNotShow("Sair sem salvar?", "Editar serviço")
        assertEquals(3_000L, runBlocking { db.dao().service("s1")?.priceCents })

        // 3) Novo serviço: folha intacta fecha direto; com texto preenchido pergunta; salvar não pergunta.
        rotated.click("+ Adicionar")
        rotated.shows("Novo serviço", "Adicionar serviço")
        rotated.click("Cancelar")
        rotated.doesNotShow("Sair sem salvar?", "Novo serviço")

        rotated.click("+ Adicionar")
        rotated.shows("Novo serviço")
        rotated.setText("Nome do serviço", "Sobrancelha")
        rotated.click("Cancelar")
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")
        assertEquals("Sobrancelha", rotated.editableText("Nome do serviço"))
        rotated.click("Adicionar serviço")
        assertEquals(2, awaitDb({ db.dao().services().first().size }, { it == 2 }))
        rotated.shows("Serviço salvo.", "Sobrancelha")
        rotated.doesNotShow("Sair sem salvar?", "Novo serviço")

        // Novo serviço com só o preço alterado do padrão também pergunta.
        rotated.click("+ Adicionar")
        rotated.shows("Novo serviço")
        rotated.setText("Preço em reais", "65,00")
        rotated.tapOutsideSheet()
        rotated.shows("Sair sem salvar?", "Sair sem salvar")
        rotated.click("Sair sem salvar")
        rotated.doesNotShow("Sair sem salvar?", "Novo serviço")
        assertEquals(2, runBlocking { db.dao().services().first().size })
    }

    @Test
    fun `professional detail guards back arrow and system back on unsaved name, selected days and open schedule edit, surviving rotation`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Eduardo Ramos", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Eduardo Ramos")

        // 1) Nada mudado (inclusive abrindo Folgas e bloqueios com os padrões da tela): seta do topo e voltar saem direto.
        activity.click("Eduardo Ramos")
        activity.shows("Salvar nome", "Jornada semanal", "Folgas e bloqueios")
        activity.click("Folgas e bloqueios")
        activity.shows("Dia inteiro", "Salvar bloqueio")
        activity.clickByContentDescription("Voltar")
        activity.shows("Serviços", "Equipe", "Eduardo Ramos")
        activity.doesNotShow("Sair sem salvar?")

        activity.click("Eduardo Ramos")
        activity.shows("Salvar nome")
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Serviços", "Equipe", "Eduardo Ramos")
        activity.doesNotShow("Sair sem salvar?")

        // 2) Nome alterado sem salvar: seta do topo e voltar perguntam; a pergunta sobrevive ao giro.
        activity.click("Eduardo Ramos")
        activity.shows("Salvar nome")
        activity.setText("Nome do profissional", "Eduardo Nogueira")
        activity.clickByContentDescription("Voltar")
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")
        assertEquals("Eduardo Nogueira", activity.editableText("Nome do profissional"))

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        val rotated = recreateActivity()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Sair sem salvar")
        rotated.shows("Serviços", "Equipe", "Eduardo Ramos")
        rotated.doesNotShow("Sair sem salvar?")
        assertEquals("Eduardo Ramos", runBlocking { db.dao().professional("p1")?.name })

        // 3) Dias marcados na jornada: pergunta ao sair; desmarcar volta a sair direto; salvar também sai direto.
        rotated.click("Eduardo Ramos")
        rotated.shows("Salvar nome", "Jornada semanal")
        rotated.clickByContentDescription("Terça-feira")
        assertTrue(rotated.isChipSelected("Terça-feira"))
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")
        assertTrue(rotated.isChipSelected("Terça-feira"))

        rotated.clickByContentDescription("Terça-feira")
        assertFalse(rotated.isChipSelected("Terça-feira"))
        rotated.clickByContentDescription("Voltar")
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")

        rotated.click("Eduardo Ramos")
        rotated.shows("Jornada semanal")
        rotated.clickByContentDescription("Terça-feira")
        rotated.click("Salvar jornada")
        assertEquals(2, awaitDb({ db.dao().allWorkingHours().size }, { it == 2 }))
        rotated.shows("Jornada salva.")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")

        // 4) Edição de horário aberta: sem alteração sai direto; com alteração pergunta ao sair e Cancelar edição volta a sair direto.
        rotated.click("Eduardo Ramos")
        rotated.shows("Segunda-feira", "Editar horário")
        rotated.click("Editar horário")
        rotated.shows("Salvar alteração", "Cancelar edição")
        rotated.clickByContentDescription("Voltar")
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")

        rotated.click("Eduardo Ramos")
        rotated.shows("Segunda-feira", "Editar horário")
        rotated.click("Editar horário")
        rotated.shows("Salvar alteração", "Cancelar edição")
        rotated.click("Tem intervalo?")
        rotated.clickByContentDescription("Voltar")
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")
        rotated.shows("Cancelar edição")

        rotated.click("Cancelar edição")
        rotated.doesNotShow("Cancelar edição")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")
    }

    @Test
    fun `professional detail does not ask to discard when the typed name is already being saved to the database`() {
        val proA = ProfessionalEntity("p-in-flight", "Fábio Costa", active = true)
        val proB = ProfessionalEntity("p-saved-lag", "Caio Martins", active = true)
        runBlocking {
            db.dao().saveProfessional(proA)
            db.dao().saveProfessional(proB)
        }
        val profissionais = MutableStateFlow(listOf(proA, proB))
        val flows = OperationalDataFlows(
            services = { db.dao().services() },
            professionals = { profissionais },
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
        )
        val activity = launchWithFlows(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)), flows)
        activity.flowShows("Fábio Costa", "Caio Martins")

        // 1) Nome acabou de ser gravado, mas o fluxo do banco ainda não emitiu o novo nome: sair não pergunta.
        activity.flowClick("Caio Martins")
        activity.flowShows("Salvar nome")
        activity.flowSetText("Nome do profissional", "Caio Tavares")
        activity.flowClick("Salvar nome")
        activity.flowShows("Profissional salvo.")
        assertEquals("Caio Tavares", awaitFlowDb({ db.dao().professional("p-saved-lag")?.name }, { it == "Caio Tavares" }))
        activity.flowClickByContentDescription("Voltar")
        activity.flowShows("Serviços", "Equipe")
        activity.flowDoesNotShow("Sair sem salvar?")

        // 2) Nome ainda sendo gravado (transação em andamento): digitação extra pergunta, mas o próprio nome em gravação sai direto.
        activity.flowClick("Fábio Costa")
        activity.flowShows("Salvar nome")
        activity.flowSetText("Nome do profissional", "Fábio Moura")

        val segura = CountDownLatch(1)
        val segurando = CountDownLatch(1)
        val ocupado = thread { db.runInTransaction { segurando.countDown(); segura.segura() } }
        try {
            assertTrue(segurando.await(10, TimeUnit.SECONDS))
            activity.flowClick("Salvar nome")
            activity.flowSetText("Nome do profissional", "Fábio Moura Junior")
            activity.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            activity.flowShows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            activity.flowClick("Continuar editando")
            activity.flowDoesNotShow("Sair sem salvar?")

            activity.flowSetText("Nome do profissional", "Fábio Moura")
            activity.onBackPressedDispatcher.onBackPressed()
            flowSettle()
            activity.flowShows("Serviços", "Equipe")
            activity.flowDoesNotShow("Sair sem salvar?")
        } finally {
            segura.countDown()
            ocupado.join(10_000)
        }
        assertEquals("Fábio Moura", awaitFlowDb({ db.dao().professional("p-in-flight")?.name }, { it == "Fábio Moura" }))
    }

    @Test
    fun `new professional sheet confirms discard when name is filled across close paths and rotation, and closes directly when empty or saved`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Equipe")

        // 1) Folha vazia fecha direto por Cancelar e voltar.
        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional", "Adicionar profissional")
        activity.click("Cancelar")
        activity.doesNotShow("Sair sem salvar?", "Novo profissional")

        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional")
        pressTopDialogBack()
        assertTrue("folha vazia deve fechar no voltar", awaitCondition { texts(activity).none { it == "Novo profissional" } })
        activity.doesNotShow("Sair sem salvar?")

        // 2) Com nome preenchido: pergunta em Cancelar, voltar, tocar fora e arrastar/Dismiss, e sobrevive ao giro.
        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional")
        activity.setText("Nome do profissional", "Gustavo Melo")

        activity.click("Cancelar")
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")
        assertEquals("Gustavo Melo", activity.editableText("Nome do profissional"))

        pressTopDialogBack()
        activity.shows("Sair sem salvar?", "Continuar editando")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")

        activity.tapOutsideSheet()
        activity.shows("Sair sem salvar?", "Continuar editando")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")

        activity.dismissSheet()
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        val rotated = recreateActivity()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Sair sem salvar")
        rotated.doesNotShow("Sair sem salvar?", "Novo profissional")
        assertTrue(runBlocking { db.dao().professionals().first() }.isEmpty())

        // 3) Depois de salvar, fecha direto sem perguntar.
        rotated.clickLast("+ Adicionar")
        rotated.shows("Novo profissional")
        rotated.setText("Nome do profissional", "Gustavo Melo")
        rotated.click("Adicionar profissional")
        assertEquals(1, awaitDb({ db.dao().professionals().first().size }, { it == 1 }))
        rotated.shows("Cadastro salvo. Toque no nome para configurar o expediente.", "Gustavo Melo")
        rotated.doesNotShow("Sair sem salvar?", "Novo profissional")
    }

    @Test
    fun `pasting multiline or tab-containing service and professional names replaces breaks with spaces while preserving 120-char emoji cap`() {
        assertEquals("Corte Barba", limitCatalogName("Corte\nBarba"))
        assertEquals("Corte Barba", limitCatalogName("Corte\r\nBarba"))
        assertEquals("Corte Barba", limitCatalogName("Corte\rBarba"))
        assertEquals("Corte Barba", limitCatalogName("Corte\tBarba"))
        assertEquals("Corte Barba VIP", limitCatalogName("Corte\r\n\tBarba\n\nVIP"))
        assertEquals("A".repeat(118) + " ", limitCatalogName("A".repeat(118) + "\r\n" + "😀"))
        assertEquals("A".repeat(117) + " " + "😀", limitCatalogName("A".repeat(117) + "\r\n" + "😀"))

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Equipe")

        // 1) Novo serviço com quebra de linha e tabulação coladas.
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Adicionar serviço")
        activity.setText("Nome do serviço", "Corte\nNavalhado\tVIP")
        assertEquals("Corte Navalhado VIP", activity.editableText("Nome do serviço"))
        activity.click("Adicionar serviço")
        val createdService = awaitDb({ db.dao().services().first() }, { it.size == 1 }).single()
        assertEquals("Corte Navalhado VIP", createdService.name)
        activity.shows("Serviço salvo.", "Corte Navalhado VIP")

        // 2) Editar serviço com CRLF colado.
        activity.click("Corte Navalhado VIP")
        activity.shows("Editar serviço", "Salvar serviço")
        activity.setText("Nome do serviço", "Barba\r\nTradicional")
        assertEquals("Barba Tradicional", activity.editableText("Nome do serviço"))
        activity.click("Salvar serviço")
        assertEquals("Barba Tradicional", awaitDb({ db.dao().service(createdService.id)?.name }, { it == "Barba Tradicional" }))
        activity.shows("Serviço salvo.", "Barba Tradicional")

        // 3) Novo profissional com quebra de linha colada.
        activity.clickLast("+ Adicionar")
        activity.shows("Novo profissional", "Adicionar profissional")
        activity.setText("Nome do profissional", "Matheus\nAlmeida")
        assertEquals("Matheus Almeida", activity.editableText("Nome do profissional"))
        activity.click("Adicionar profissional")
        val createdPro = awaitDb({ db.dao().professionals().first() }, { it.size == 1 }).single()
        assertEquals("Matheus Almeida", createdPro.name)
        activity.shows("Cadastro salvo. Toque no nome para configurar o expediente.", "Matheus Almeida")

        // 4) Detalhe do profissional com tabulação e quebra de linha coladas.
        activity.click("Matheus Almeida")
        activity.shows("Salvar nome")
        activity.setText("Nome do profissional", "Matheus\tRocha\r\nJr")
        assertEquals("Matheus Rocha Jr", activity.editableText("Nome do profissional"))
        activity.click("Salvar nome")
        assertEquals("Matheus Rocha Jr", awaitDb({ db.dao().professional(createdPro.id)?.name }, { it == "Matheus Rocha Jr" }))
        activity.shows("Profissional salvo.")
    }

    @Test
    fun `professional detail guards unsaved schedule time, break and time block edits without selected days and ignores defaults`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Vítor Alencar", active = true))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Vítor Alencar")

            // 1) Abrir "Folgas e bloqueios" sem mexer não conta como mudança.
            activity.click("Vítor Alencar")
            activity.shows("Jornada semanal", "Folgas e bloqueios")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 03/02/2031", "Dia inteiro", "Salvar bloqueio")
            activity.clickByContentDescription("Voltar")
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")

            // 2) Hora de abertura alterada sem nenhum dia marcado pergunta; voltar para 09:00 volta a sair direto.
            activity.click("Vítor Alencar")
            activity.shows("Abertura", "09:00")
            activity.pickHour("Abertura", 8, "08:00")
            activity.clickByContentDescription("Voltar")
            activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            activity.click("Continuar editando")
            activity.doesNotShow("Sair sem salvar?")
            assertTrue(activity.buttonTexts("Abertura").contains("08:00"))

            activity.pickHour("Abertura", 9, "09:00")
            activity.clickByContentDescription("Voltar")
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")

            // 3) Hora de fechamento alterada sem nenhum dia marcado pergunta; voltar para 18:00 volta a sair direto.
            activity.click("Vítor Alencar")
            activity.shows("Fechamento", "18:00")
            activity.pickHour("Fechamento", 19, "19:00")
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            activity.click("Continuar editando")
            activity.doesNotShow("Sair sem salvar?")

            activity.pickHour("Fechamento", 18, "18:00")
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")

            // 4) Intervalo marcado sem nenhum dia marcado pergunta; desmarcar volta a sair direto.
            activity.click("Vítor Alencar")
            activity.shows("Tem intervalo?")
            activity.click("Tem intervalo?")
            activity.shows("Início do intervalo", "Fim do intervalo")
            activity.clickByContentDescription("Voltar")
            activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            activity.click("Continuar editando")
            activity.doesNotShow("Sair sem salvar?")

            activity.click("Tem intervalo?")
            activity.doesNotShow("Início do intervalo")
            activity.clickByContentDescription("Voltar")
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")

            // 4b) Salvar um dia mantém as horas escolhidas para o próximo dia, e sair depois não pergunta.
            activity.click("Vítor Alencar")
            activity.pickHour("Abertura", 8, "08:00")
            activity.clickByContentDescription("Segunda-feira")
            activity.click("Salvar jornada")
            assertEquals(1, awaitDb({ db.dao().workingHours().first().size }, { it == 1 }))
            activity.shows("08:00–18:00")
            assertTrue("a abertura escolhida continua pronta para o próximo dia", activity.buttonTexts("Abertura").contains("08:00"))
            activity.clickByContentDescription("Voltar")
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")

            // 5) Data de folga diferente de hoje pergunta; voltar para hoje sai direto.
            activity.click("Vítor Alencar")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 03/02/2031")
            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "Selecionar")
            val day10 = activity.awaitDatePickerDay(10, 2031)
            check(day10.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 10 recusou o toque" }
            settle()
            activity.click("Selecionar")
            activity.shows("Data: 10/02/2031")

            activity.clickByContentDescription("Voltar")
            activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            activity.click("Continuar editando")
            activity.doesNotShow("Sair sem salvar?")
            activity.shows("Data: 10/02/2031")

            activity.clickPrefix("Data: ")
            activity.shows("Selecione a data", "Selecionar")
            val day3 = activity.awaitDatePickerDay(3, 2031)
            check(day3.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 3 recusou o toque" }
            settle()
            activity.click("Selecionar")
            activity.shows("Data: 03/02/2031")
            activity.clickByContentDescription("Voltar")
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")

            // 6) Desmarcar "Dia inteiro" e alterar horário de folga pergunta; salvar limpa o rascunho e sai direto.
            activity.click("Vítor Alencar")
            activity.click("Folgas e bloqueios")
            activity.shows("Dia inteiro")
            activity.click("Dia inteiro")
            activity.shows("Início", "Fim")
            activity.pickHour("Início", 10, "10:00")
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
            activity.click("Continuar editando")
            activity.doesNotShow("Sair sem salvar?")

            activity.click("Salvar bloqueio")
            assertEquals(1, awaitDb({ db.dao().allTimeBlocks().size }, { it == 1 }))
            activity.shows("Bloqueio salvo. Confira os agendamentos já marcados.")
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Serviços", "Equipe")
            activity.doesNotShow("Sair sem salvar?")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `professional detail editing working hours skips discard prompt when unchanged and asks only when differing from database`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Sérgio Paiva", active = true))
            // Horário propositalmente diferente do padrão (09:00–18:00) para provar comparação com o banco.
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 2, 10 * 60, 17 * 60))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Sérgio Paiva")

        // 1) Abrir "Editar horário" sem alterar nada sai direto.
        activity.click("Sérgio Paiva")
        activity.shows("Terça-feira", "10:00–17:00", "Editar horário")
        activity.click("Editar horário")
        activity.shows("Salvar alteração", "Cancelar edição")
        assertTrue(activity.buttonTexts("Abertura").contains("10:00"))
        assertTrue(activity.buttonTexts("Fechamento").contains("17:00"))
        activity.clickByContentDescription("Voltar")
        activity.shows("Serviços", "Equipe")
        activity.doesNotShow("Sair sem salvar?")

        // 2) Mesmo após girar com a edição intacta aberta, sair não pergunta.
        activity.click("Sérgio Paiva")
        activity.click("Editar horário")
        activity.shows("Salvar alteração")
        val rotated = recreateActivity()
        rotated.shows("Salvar alteração", "Cancelar edição")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")

        // 3) Mudar a abertura para 09:00 (padrão de criação, mas diferente de 10:00 do banco) pergunta; voltar para 10:00 sai direto.
        rotated.click("Sérgio Paiva")
        rotated.click("Editar horário")
        rotated.pickHour("Abertura", 9, "09:00")
        rotated.clickByContentDescription("Voltar")
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")

        rotated.pickHour("Abertura", 10, "10:00")
        rotated.clickByContentDescription("Voltar")
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")

        // 4) Marcar outro dia pergunta; cancelar edição limpa (inclusive abertura/fechamento) e volta a sair direto.
        rotated.click("Sérgio Paiva")
        rotated.click("Editar horário")
        rotated.clickByContentDescription("Quarta-feira")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")

        rotated.click("Cancelar edição")
        rotated.doesNotShow("Cancelar edição")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Serviços", "Equipe")
        rotated.doesNotShow("Sair sem salvar?")
    }

    @Test
    fun `opening Barbearia from onboarding guide asks to discard when professional detail has unsaved edits and survives rotation`() {
        runBlocking {
            for (index in 1..6) {
                db.dao().saveService(ServiceEntity("s$index", "Serviço $index", 30, 3_500L))
            }
            db.dao().saveProfessional(ProfessionalEntity("p1", "Danilo Faria", active = true))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviço 1", "Danilo Faria")

        // 1) Nome alterado sem salvar: abrir Barbearia pelo passo a passo (Ajuda) pergunta em vez de zerar calado.
        activity.click("Danilo Faria")
        activity.shows("Salvar nome")
        activity.setText("Nome do profissional", "Danilo Faria Jr")

        activity.click("Hoje")
        activity.shows("PREVISTO NO DIA")
        activity.click("Instalação")
        activity.shows("Ajuda")
        activity.click("Ajuda")
        activity.shows("Vamos preparar seu salão", "Cadastrar equipe")
        activity.click("Cadastrar equipe")

        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar", "Salvar nome")
        activity.click("Continuar editando")
        activity.doesNotShow("Sair sem salvar?")
        assertEquals("Danilo Faria Jr", activity.editableText("Nome do profissional"))

        // 2) Repetindo o caminho, a pergunta sobrevive ao giro e "Sair sem salvar" fecha o detalhe descartando a edição.
        activity.click("Hoje")
        activity.click("Instalação")
        activity.click("Ajuda")
        activity.shows("Cadastrar equipe")
        activity.click("Cadastrar equipe")
        activity.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")

        val rotated = recreateActivity()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Sair sem salvar")
        rotated.shows("Salão", "Serviços", "Equipe", "Danilo Faria")
        rotated.doesNotShow("Sair sem salvar?", "Salvar nome")
        assertEquals("Danilo Faria", runBlocking { db.dao().professional("p1")?.name })

        // 3) Mudança apenas na jornada também passa pela pergunta ao abrir "Serviços" pelo passo a passo.
        rotated.click("Danilo Faria")
        rotated.shows("Jornada semanal")
        rotated.clickByContentDescription("Quinta-feira")
        assertTrue(rotated.isChipSelected("Quinta-feira"))

        rotated.click("Hoje")
        rotated.click("Instalação")
        rotated.click("Ajuda")
        rotated.shows("Serviços")
        rotated.click("Serviços")
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")
        assertTrue("Continuar editando precisa manter Quinta-feira marcada", rotated.isChipSelected("Quinta-feira"))

        rotated.click("Hoje")
        rotated.click("Instalação")
        rotated.click("Ajuda")
        rotated.shows("Serviços")
        rotated.click("Serviços")
        rotated.shows("Sair sem salvar?", "Sair sem salvar")
        rotated.click("Sair sem salvar")
        rotated.shows("Salão", "Serviço 1")
        rotated.doesNotShow("Sair sem salvar?", "Salvar nome")
    }

    @Test
    fun `rotating while saving a new or edited service finishes saving and closes the sheet`() {
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "+ Adicionar")

        // 1) Novo serviço: girar durante a gravação conclui o salvamento no banco e fecha a folha na tela recriada.
        activity.click("+ Adicionar")
        activity.shows("Novo serviço", "Adicionar serviço")
        activity.setText("Nome do serviço", "Corte Navalhado")
        activity.setText("Duração em minutos", "40")
        activity.setText("Preço em reais", "55,00")

        val rotatedAfterCreate: ShellTestActivity
        val holdCreate = CountDownLatch(1)
        val holdingCreate = CountDownLatch(1)
        val createBlocker = thread { db.runInTransaction { holdingCreate.countDown(); holdCreate.segura() } }
        try {
            assertTrue(holdingCreate.await(10, TimeUnit.SECONDS))
            activity.click("Adicionar serviço")
            Thread.sleep(100)
            rotatedAfterCreate = recreateActivity()
        } finally {
            holdCreate.countDown()
            createBlocker.join(10_000)
        }

        val createdList = awaitDb({ db.dao().services().first() }, { it.size == 1 })
        assertEquals("a gravação do novo serviço tem de sobreviver ao giro", 1, createdList.size)
        val created = createdList.single()
        assertEquals("Corte Navalhado", created.name)
        assertEquals(40, created.durationMinutes)
        assertEquals(5_500L, created.priceCents)
        rotatedAfterCreate.shows("Corte Navalhado", "R$ 55")
        assertTrue("a folha de novo serviço deve fechar após o dado salvo chegar", awaitCondition { texts(rotatedAfterCreate).none { it == "Novo serviço" } })

        // 2) Editar serviço: girar durante a gravação conclui o novo preço no banco e fecha a folha na tela recriada.
        rotatedAfterCreate.click("Corte Navalhado")
        rotatedAfterCreate.shows("Editar serviço", "Salvar serviço")
        rotatedAfterCreate.setText("Preço em reais", "65,00")

        val rotatedAfterEdit: ShellTestActivity
        val holdEdit = CountDownLatch(1)
        val holdingEdit = CountDownLatch(1)
        val editBlocker = thread { db.runInTransaction { holdingEdit.countDown(); holdEdit.segura() } }
        try {
            assertTrue(holdingEdit.await(10, TimeUnit.SECONDS))
            rotatedAfterEdit = run {
                rotatedAfterCreate.click("Salvar serviço")
                Thread.sleep(100)
                recreateActivity()
            }
        } finally {
            holdEdit.countDown()
            editBlocker.join(10_000)
        }

        assertEquals(
            "a edição do serviço tem de sobreviver ao giro",
            6_500L,
            awaitDb({ db.dao().service(created.id)?.priceCents }, { it == 6_500L }),
        )
        rotatedAfterEdit.shows("Corte Navalhado", "R$ 65")
        assertTrue("a folha de editar serviço deve fechar após o dado salvo chegar", awaitCondition { texts(rotatedAfterEdit).none { it == "Editar serviço" } })
    }

    @Test
    fun `rotating while saving an unchanged service closes the sheet on success and keeps it open with error on failure`() {
        val original = ServiceEntity("s-unchanged-ok", "Corte clássico", 30, 4_000L, active = true)
        runBlocking {
            db.dao().saveService(original)
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte clássico", "R$ 40")

        // 1) Sucesso sem alterar nenhum campo nem vínculo: após rotação a folha precisa fechar com "Serviço salvo.".
        activity.click("Corte clássico")
        activity.shows("Editar serviço", "Salvar serviço")
        val rotatedSuccess: ShellTestActivity
        val holdOk = CountDownLatch(1)
        val holdingOk = CountDownLatch(1)
        val okBlocker = thread { db.runInTransaction { holdingOk.countDown(); holdOk.segura() } }
        try {
            assertTrue(holdingOk.await(10, TimeUnit.SECONDS))
            activity.click("Salvar serviço")
            Thread.sleep(100)
            rotatedSuccess = recreateActivity()
        } finally {
            holdOk.countDown()
            okBlocker.join(10_000)
        }
        rotatedSuccess.shows("Serviço salvo.", "Corte clássico", "R$ 40")
        assertTrue(
            "a folha de editar serviço sem alterações deve fechar após rotação com sucesso",
            awaitCondition { texts(rotatedSuccess).none { it == "Editar serviço" } },
        )

        // 2) Falha sem alterar nada (outro serviço recebe o mesmo nome antes do lock soltar): não fecha e exibe o erro na folha.
        rotatedSuccess.click("Corte clássico")
        rotatedSuccess.shows("Editar serviço", "Salvar serviço")
        val rotatedFailure: ShellTestActivity
        val holdFail = CountDownLatch(1)
        val holdingFail = CountDownLatch(1)
        val failBlocker = thread {
            runBlocking {
                db.withTransaction {
                    holdingFail.countDown()
                    holdFail.segura()
                    db.dao().saveService(ServiceEntity("s-unchanged-dup", "Corte clássico", 45, 5_000L, active = true))
                }
            }
        }
        try {
            assertTrue(holdingFail.await(10, TimeUnit.SECONDS))
            rotatedSuccess.click("Salvar serviço")
            Thread.sleep(100)
            rotatedFailure = recreateActivity()
        } finally {
            holdFail.countDown()
            failBlocker.join(10_000)
        }

        assertNotNull(awaitDb({ db.dao().service("s-unchanged-dup") }, { it != null }))
        val expectedError = "Já existe um serviço com esse nome."
        rotatedFailure.assertShownOnlyInsideOverlay(expectedError)
        rotatedFailure.shows("Editar serviço", "Salvar serviço")
        val errorCount = roots(rotatedFailure).sumOf { root ->
            root.walk().count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
            }
        }
        assertEquals("o erro precisa aparecer uma vez só", 1, errorCount)
    }

    @Test
    fun `rotating while saving working hours or a time block finishes saving and clears the draft`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 2, 3)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-jornada", "Fábio Neves", active = true))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Fábio Neves")
            activity.click("Fábio Neves")
            activity.shows("Jornada semanal")

            // 1) Salvar jornada: girar no meio conclui a gravação no banco, limpa o rascunho e sair não pergunta.
            activity.clickByContentDescription("Quarta-feira")
            assertTrue(activity.isChipSelected("Quarta-feira"))

            val rotatedHours: ShellTestActivity
            val holdHours = CountDownLatch(1)
            val holdingHours = CountDownLatch(1)
            val hoursBlocker = thread { db.runInTransaction { holdingHours.countDown(); holdHours.segura() } }
            try {
                assertTrue(holdingHours.await(10, TimeUnit.SECONDS))
                activity.click("Salvar jornada")
                Thread.sleep(100)
                rotatedHours = recreateActivity()
            } finally {
                holdHours.countDown()
                hoursBlocker.join(10_000)
            }

            val savedHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p-jornada" } }, { it.size == 1 })
            assertEquals("a gravação da jornada tem de sobreviver ao giro", 1, savedHours.size)
            assertEquals(3, savedHours.single().dayOfWeek)
            rotatedHours.shows("Quarta-feira", "09:00–18:00")
            assertTrue("o chip precisa desmarcar quando a jornada salva chega", awaitCondition { !rotatedHours.isChipSelected("Quarta-feira") })
            rotatedHours.onBackPressedDispatcher.onBackPressed()
            settle()
            rotatedHours.shows("Serviços", "Equipe")
            rotatedHours.doesNotShow("Sair sem salvar?")

            // 2) Salvar bloqueio: girar no meio conclui a gravação no banco, limpa o rascunho e sair não pergunta.
            rotatedHours.click("Fábio Neves")
            rotatedHours.click("Folgas e bloqueios")
            rotatedHours.shows("Dia inteiro", "Salvar bloqueio")
            rotatedHours.click("Dia inteiro")
            rotatedHours.shows("Início", "Fim")

            val rotatedBlock: ShellTestActivity
            val holdBlock = CountDownLatch(1)
            val holdingBlock = CountDownLatch(1)
            val blockBlocker = thread { db.runInTransaction { holdingBlock.countDown(); holdBlock.segura() } }
            try {
                assertTrue(holdingBlock.await(10, TimeUnit.SECONDS))
                rotatedHours.click("Salvar bloqueio")
                Thread.sleep(100)
                rotatedBlock = recreateActivity()
            } finally {
                holdBlock.countDown()
                blockBlocker.join(10_000)
            }

            val savedBlocks = awaitDb({ db.dao().allTimeBlocks().filter { it.professionalId == "p-jornada" } }, { it.size == 1 })
            assertEquals("a gravação do bloqueio tem de sobreviver ao giro", 1, savedBlocks.size)
            rotatedBlock.shows("09:00 até 03/02/2031 18:00", "Bloqueio salvo. Confira os agendamentos já marcados.")
            assertTrue("os campos de período devem voltar para Dia inteiro após salvar", awaitCondition { texts(rotatedBlock).none { it == "Início" } })
            rotatedBlock.onBackPressedDispatcher.onBackPressed()
            settle()
            rotatedBlock.shows("Serviços", "Equipe")
            rotatedBlock.doesNotShow("Sair sem salvar?")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotating while a professional name save fails clears the pending marker so leaving warns and restoring the real name leaves directly`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p-giro-falha", "Mateus Vieira", active = true))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Mateus Vieira")
        activity.click("Mateus Vieira")
        activity.shows("Salvar nome")
        activity.setText("Nome do profissional", "Mateus Braga")

        val rotated: ShellTestActivity
        val hold = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val blocker = thread {
            runBlocking {
                db.withTransaction {
                    holding.countDown()
                    hold.segura()
                    // Outro profissional recebe o mesmo nome antes de o lock soltar -> a gravação em andamento falha por duplicidade após o giro.
                    db.dao().saveProfessional(ProfessionalEntity("p-duplicado", "Mateus Braga", active = true))
                }
            }
        }
        try {
            assertTrue(holding.await(10, TimeUnit.SECONDS))
            activity.click("Salvar nome")
            Thread.sleep(100)
            rotated = recreateActivity()
        } finally {
            hold.countDown()
            blocker.join(10_000)
        }

        assertNotNull(awaitDb({ db.dao().professional("p-duplicado") }, { it != null }))
        rotated.shows("Salvar nome")
        Thread.sleep(200)
        settle()
        assertEquals("Mateus Vieira", runBlocking { db.dao().professional("p-giro-falha")?.name })
        assertEquals("Mateus Braga", rotated.editableText("Nome do profissional"))

        // 1) Sair com o nome não salvo precisa perguntar "Sair sem salvar?".
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")
        assertEquals("Mateus Braga", rotated.editableText("Nome do profissional"))

        // 2) Digitar de volta o nome verdadeiro do banco precisa sair direto sem perguntar.
        rotated.setText("Nome do profissional", "Mateus Vieira")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Serviços", "Equipe", "Mateus Vieira")
        rotated.doesNotShow("Sair sem salvar?")
    }

    @Test
    fun `rotating while a professional name save succeeds still preserves extra typing and leaves directly when unchanged`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p-giro-ok-1", "Marcos Silva", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p-giro-ok-2", "Renan Costa", active = true))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Marcos Silva", "Renan Costa")

        // 1) Gira no meio da gravação com digitação extra: preserva o texto digitado e sai direto ao voltar para o nome salvo.
        activity.click("Marcos Silva")
        activity.shows("Salvar nome")
        activity.setText("Nome do profissional", "Marcos Prado")

        val rotated: ShellTestActivity
        val holdFirst = CountDownLatch(1)
        val holdingFirst = CountDownLatch(1)
        val firstBlocker = thread { db.runInTransaction { holdingFirst.countDown(); holdFirst.segura() } }
        try {
            assertTrue(holdingFirst.await(10, TimeUnit.SECONDS))
            activity.click("Salvar nome")
            activity.setText("Nome do profissional", "Marcos Prado Jr")
            Thread.sleep(100)
            rotated = recreateActivity()
        } finally {
            holdFirst.countDown()
            firstBlocker.join(10_000)
        }

        assertEquals("Marcos Prado", awaitDb({ db.dao().professional("p-giro-ok-1")?.name }, { it == "Marcos Prado" }))
        rotated.shows("Marcos Prado", "Salvar nome")
        Thread.sleep(100)
        settle()
        assertEquals("Marcos Prado Jr", rotated.editableText("Nome do profissional"))

        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Sair sem salvar?", "Continuar editando", "Sair sem salvar")
        rotated.click("Continuar editando")
        rotated.doesNotShow("Sair sem salvar?")

        rotated.setText("Nome do profissional", "Marcos Prado")
        rotated.onBackPressedDispatcher.onBackPressed()
        settle()
        rotated.shows("Serviços", "Equipe", "Marcos Prado")
        rotated.doesNotShow("Sair sem salvar?")

        // 2) Sem giro, enquanto a gravação ainda está em andamento, digitar e voltar ao nome em gravação continua saindo direto.
        rotated.click("Renan Costa")
        rotated.shows("Salvar nome")
        rotated.setText("Nome do profissional", "Renan Souza")

        val holdSecond = CountDownLatch(1)
        val holdingSecond = CountDownLatch(1)
        val secondBlocker = thread { db.runInTransaction { holdingSecond.countDown(); holdSecond.segura() } }
        try {
            assertTrue(holdingSecond.await(10, TimeUnit.SECONDS))
            rotated.click("Salvar nome")
            rotated.setText("Nome do profissional", "Renan Souza Neto")
            rotated.setText("Nome do profissional", "Renan Souza")
            rotated.onBackPressedDispatcher.onBackPressed()
            settle()
            rotated.shows("Serviços", "Equipe")
            rotated.doesNotShow("Sair sem salvar?")
        } finally {
            holdSecond.countDown()
            secondBlocker.join(10_000)
        }
        assertEquals("Renan Souza", awaitDb({ db.dao().professional("p-giro-ok-2")?.name }, { it == "Renan Souza" }))
    }

    @Test
    fun `deactivating the last active service appends robot booking gap sentence without firing while another stays active`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s-gap-1", "Corte tesoura", 30, 4_000L, active = true))
            db.dao().saveService(ServiceEntity("s-gap-2", "Barba completa", 20, 3_000L, active = true))
        }
        val warning = "Sem nenhum serviço ativo, o robô não consegue marcar horário."

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Corte tesoura", "Barba completa")

        // 1) Ainda resta outro serviço ativo: desativar o primeiro não acrescenta aviso.
        activity.click("Corte tesoura")
        activity.shows("Editar serviço", "Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(false, awaitDb({ db.dao().service("s-gap-1")?.active }, { it == false }))
        activity.shows("Serviço atualizado. Agendamentos existentes foram preservados.")
        activity.assertDoesNotContain(warning)
        activity.awaitEnabled("Cancelar")
        activity.click("Cancelar")
        activity.doesNotShow("Editar serviço")

        // 2) Desativar o último serviço ativo acrescenta a frase de atenção do robô.
        activity.click("Barba completa")
        activity.shows("Editar serviço", "Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(false, awaitDb({ db.dao().service("s-gap-2")?.active }, { it == false }))
        activity.shows("Serviço atualizado. Agendamentos existentes foram preservados. $warning")

        // 3) Reativar não mostra a frase de falta.
        activity.awaitEnabled("Serviço ativo")
        activity.click("Serviço ativo")
        assertEquals(true, awaitDb({ db.dao().service("s-gap-2")?.active }, { it == true }))
        activity.awaitEnabled("Serviço ativo")
        activity.shows("Serviço atualizado. Agendamentos existentes foram preservados.")
        activity.assertDoesNotContain(warning)

        // 4) Com edição pendente na folha, desativar o último serviço ativo também acrescenta a frase.
        activity.setText("Nome do serviço", "Barba navalhada")
        activity.click("Serviço ativo")
        assertEquals(false, awaitDb({ db.dao().service("s-gap-2")?.active }, { it == false }))
        activity.awaitEnabled("Serviço ativo")
        activity.shows("Serviço desativado. Falta salvar as outras mudanças. $warning")
    }

    @Test
    fun `pausing the last active professional or last scheduled active professional appends the right robot warning`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p-gap-1", "Felipe Rocha", active = true))
            db.dao().saveProfessional(ProfessionalEntity("p-gap-2", "Bruno Lima", active = true))
            db.dao().saveWorkingHours(WorkingHoursEntity("w-gap-1", "p-gap-1", 1, 9 * 60, 18 * 60))
        }
        val noProWarning = "Sem nenhum profissional ativo, o robô não consegue marcar horário."
        val noHoursWarning = "Sem nenhum horário na jornada, o robô não consegue marcar horário."

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Felipe Rocha", "Bruno Lima")

        // 1) Pausar o único profissional ativo que tinha jornada deixa outro ativo, mas sem nenhum horário na jornada.
        activity.click("Felipe Rocha")
        activity.shows("Aceita novas reservas")
        activity.click("Aceita novas reservas")
        assertEquals(false, awaitDb({ db.dao().professional("p-gap-1")?.active }, { it == false }))
        activity.awaitEnabled("Aceita novas reservas")
        activity.shows("Profissional atualizado. Agendamentos existentes foram preservados. $noHoursWarning")
        activity.assertDoesNotContain(noProWarning)

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.shows("Serviços", "Equipe", "Bruno Lima")

        // 2) Pausar o último profissional ativo avisa que não há profissional ativo.
        activity.click("Bruno Lima")
        activity.shows("Aceita novas reservas")
        activity.click("Aceita novas reservas")
        assertEquals(false, awaitDb({ db.dao().professional("p-gap-2")?.active }, { it == false }))
        activity.awaitEnabled("Aceita novas reservas")
        activity.shows("Profissional atualizado. Agendamentos existentes foram preservados. $noProWarning")

        // 3) Reativar não mostra aviso de falta.
        activity.click("Aceita novas reservas")
        assertEquals(true, awaitDb({ db.dao().professional("p-gap-2")?.active }, { it == true }))
        activity.awaitEnabled("Aceita novas reservas")
        activity.shows("Profissional atualizado. Agendamentos existentes foram preservados.")
        activity.assertDoesNotContain("o robô não consegue marcar horário.")

        // 4) Com jornada no outro profissional ativo, pausar Felipe não gera aviso.
        runBlocking {
            db.dao().saveWorkingHours(WorkingHoursEntity("w-gap-2", "p-gap-2", 2, 9 * 60, 18 * 60))
            db.dao().saveProfessional(ProfessionalEntity("p-gap-1", "Felipe Rocha", active = true))
        }
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        activity.click("Felipe Rocha")
        activity.shows("Aceita novas reservas", "Disponível para novos agendamentos.")
        activity.click("Aceita novas reservas")
        assertEquals(false, awaitDb({ db.dao().professional("p-gap-1")?.active }, { it == false }))
        activity.awaitEnabled("Aceita novas reservas")
        activity.shows("Profissional atualizado. Agendamentos existentes foram preservados.")
        activity.assertDoesNotContain("o robô não consegue marcar horário.")
    }

    @Test
    fun `removing the last working hours slot appends robot booking gap sentence both directly and after conflict confirmation`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 3, 3)
        val tuesday = LocalDate.of(2031, 3, 4)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val tuesdayApptStart = LocalDateTime.of(tuesday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val warning = "Sem nenhum horário na jornada, o robô não consegue marcar horário."
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c-gap", "Renata", ""))
                db.dao().saveService(ServiceEntity("s-gap", "Corte", 30, 3_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p-gap", "Eduardo", active = true))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-mon", "p-gap", 1, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-tue", "p-gap", 2, 9 * 60, 18 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-tue", "c-gap", "p-gap", "s-gap", tuesdayApptStart, tuesdayApptStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Eduardo")
            activity.click("Eduardo")
            activity.shows("Segunda-feira", "Terça-feira", "Remover")

            // 1) Remove segunda enquanto terça ainda existe: mensagem simples, sem aviso do robô.
            activity.click("Remover")
            activity.shows("Confirmar remoção", "Remover")
            activity.click("Remover")
            assertEquals(1, awaitDb({ db.dao().allWorkingHours().size }, { it == 1 }))
            activity.shows("Horário removido.")
            activity.assertDoesNotContain(warning)

            // 2) Remove terça (último horário da jornada, com agendamento futuro): confirma e mostra aviso do robô.
            activity.click("Remover")
            activity.shows("Remover horário?", "Confirmar", "Voltar")
            activity.click("Confirmar")
            assertEquals(0, awaitDb({ db.dao().allWorkingHours().size }, { it == 0 }))
            activity.shows("Horário removido. $warning")
            activity.click("Horário removido. $warning")
            activity.assertDoesNotContain("Horário removido.")

            // 3) Caminho direto (sem conflito): adiciona quarta e remove o último horário -> também mostra aviso do robô.
            runBlocking {
                db.dao().saveWorkingHours(WorkingHoursEntity("w-wed", "p-gap", 3, 9 * 60, 18 * 60))
            }
            activity.shows("Quarta-feira", "Remover")
            activity.click("Remover")
            activity.shows("Confirmar remoção", "Remover")
            activity.click("Remover")
            assertEquals(0, awaitDb({ db.dao().allWorkingHours().size }, { it == 0 }))
            activity.shows("Horário removido. $warning")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotating while saving time block clears draft and shows block notice once`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 4, 7)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val expectedNotice = "Bloqueio salvo. Confira os agendamentos já marcados."
        val segurarBloqueio = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarBloqueio.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-bloq-giro", "Mário Duarte", active = true))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Mário Duarte")
            activity.click("Mário Duarte")
            activity.click("Folgas e bloqueios")
            activity.shows("Dia inteiro", "Salvar bloqueio")
            activity.click("Dia inteiro")
            activity.shows("Início", "Fim")

            val rotated: ShellTestActivity
            try {
                segurarBloqueio.set(true)
                activity.click("Salvar bloqueio")
                assertTrue("esperava a gravação do bloqueio entrar em NonCancellable", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            val savedBlocks = awaitDb({ db.dao().allTimeBlocks().filter { it.professionalId == "p-bloq-giro" } }, { it.size == 1 })
            assertEquals(1, savedBlocks.size)
            rotated.shows("09:00 até 07/04/2031 18:00", expectedNotice)
            assertTrue("os campos de período devem voltar para Dia inteiro após salvar", awaitCondition { texts(rotated).none { it == "Início" } })
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedNotice }
                }
            }
            assertEquals("a ressalva do bloqueio precisa aparecer uma vez só", 1, noticeCount)

            // Ressalva (WARNING) não fecha sozinha após 4s, e após dispensar não reaparece ao girar de novo.
            repeat(15) { settle() }
            rotated.shows(expectedNotice)
            rotated.click(expectedNotice)
            rotated.doesNotShow(expectedNotice)
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("09:00 até 07/04/2031 18:00")
            rotatedAgain.doesNotShow(expectedNotice)
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotating while repricing service with future appointments closes sheet and shows price notice once`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 4, 14)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val hourMs = 3_600_000L
        val halfHourMs = 1_800_000L
        val expectedNotice = "Serviço salvo. Os 2 horários já marcados continuam com o preço antigo."
        val segurarPreco = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        barbeariaNowEpochMs = {
            if (segurarPreco.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c-preco-giro", "Cláudio Lima", "34995556677"))
                db.dao().saveService(ServiceEntity("s-preco-giro", "Barba e bigode", 30, 3_500L, active = true))
                db.dao().saveProfessional(ProfessionalEntity("p-preco-giro", "Gerson", active = true))
                db.dao().insertAppointment(
                    AppointmentEntity("a-pg-1", "c-preco-giro", "p-preco-giro", "s-preco-giro", fakeNow + hourMs, fakeNow + hourMs + halfHourMs, "CONFIRMED", priceCents = 3_500L),
                )
                db.dao().insertAppointment(
                    AppointmentEntity("a-pg-2", "c-preco-giro", "p-preco-giro", "s-preco-giro", fakeNow + 2 * hourMs, fakeNow + 2 * hourMs + halfHourMs, "CONFIRMED", priceCents = 3_500L),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Barba e bigode")
            activity.click("Barba e bigode")
            activity.shows("Editar serviço", "Salvar serviço")
            activity.setText("Preço em reais", "50,00")

            val rotated: ShellTestActivity
            try {
                segurarPreco.set(true)
                activity.click("Salvar serviço")
                assertTrue("esperava a gravação do serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals(5_000L, awaitDb({ db.dao().service("s-preco-giro")?.priceCents }, { it == 5_000L }))
            assertEquals(3_500L, runBlocking { db.dao().appointment("a-pg-1")?.priceCents })
            assertEquals(3_500L, runBlocking { db.dao().appointment("a-pg-2")?.priceCents })
            rotated.shows("Barba e bigode", "R$ 50", expectedNotice)
            assertTrue("a folha de editar serviço precisa fechar sozinha após salvar", awaitCondition { texts(rotated).none { it == "Editar serviço" } })
            val noticeCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedNotice }
                }
            }
            assertEquals("a ressalva de preço antigo precisa aparecer uma vez só", 1, noticeCount)

            // Ressalva (WARNING) não fecha sozinha após 4s; ao dispensar e girar não reaparece, e abrir a folha depois não fecha sozinha.
            repeat(15) { settle() }
            rotated.shows(expectedNotice)
            rotated.click(expectedNotice)
            rotated.doesNotShow(expectedNotice)
            val rotatedAgain = recreateActivity()
            rotatedAgain.shows("Barba e bigode", "R$ 50")
            rotatedAgain.doesNotShow(expectedNotice)
            rotatedAgain.click("Barba e bigode")
            rotatedAgain.shows("Editar serviço", "Salvar serviço")
            settle()
            rotatedAgain.shows("Editar serviço", "Salvar serviço")
        } finally {
            soltar.countDown()
            barbeariaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotating while saving duplicate service name shows duplicate error once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val visivel = ServiceEntity("s-dup-giro-1", "Corte navalhado", 30, 4_000L, active = true)
            val jaNoBanco = ServiceEntity("s-dup-giro-2", "Platinado", 45, 8_000L, active = true)
            runBlocking {
                dbLocal.dao().saveService(visivel)
                dbLocal.dao().saveService(jaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(visivel)) },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Corte navalhado", "+ Adicionar")
            activity.flowClick("+ Adicionar")
            activity.flowShows("Novo serviço", "Adicionar serviço")
            activity.flowSetText("Nome do serviço", "Platinado")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Adicionar serviço")
                assertTrue("esperava a gravação do serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um serviço com esse nome."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Novo serviço", "Adicionar serviço")
            assertEquals(
                "serviço repetido não pode ter sido gravado",
                1,
                runBlocking { dbLocal.dao().services().first().count { it.name == "Platinado" } },
            )
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de serviço repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `saving duplicate service name without rotation keeps error only inside sheet once`() {
        val visivel = ServiceEntity("s-dup-folha-1", "Barba modelada", 25, 3_000L, active = true)
        val jaNoBanco = ServiceEntity("s-dup-folha-2", "Selagem", 60, 9_500L, active = true)
        runBlocking {
            db.dao().saveService(visivel)
            db.dao().saveService(jaNoBanco)
        }
        val flows = OperationalDataFlows(
            services = { MutableStateFlow(listOf(visivel)) },
            professionals = { MutableStateFlow(emptyList()) },
            clients = { MutableStateFlow(emptyList()) },
            appointments = { MutableStateFlow(emptyList()) },
            workingHours = { MutableStateFlow(emptyList()) },
            timeBlocks = { MutableStateFlow(emptyList()) },
            messagingBindings = { MutableStateFlow(emptyList()) },
            settings = { MutableStateFlow(null) },
        )
        val activity = launchWithFlows(
            state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
            flows = flows,
        )
        activity.flowShows("Barba modelada", "+ Adicionar")
        activity.flowClick("+ Adicionar")
        activity.flowShows("Novo serviço", "Adicionar serviço")
        activity.flowSetText("Nome do serviço", "Selagem")
        activity.flowClick("Adicionar serviço")

        val expectedError = "Já existe um serviço com esse nome."
        activity.flowAssertShownOnlyInsideOverlay(expectedError)
        val errorCount = flowRoots(activity).sumOf { root ->
            root.walk().count { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
            }
        }
        assertEquals("sem giro o erro precisa aparecer uma vez só, dentro da folha", 1, errorCount)
        assertEquals(
            "serviço repetido não pode ter sido gravado",
            1,
            runBlocking { db.dao().services().first().count { it.name == "Selagem" } },
        )
    }

    @Test
    fun `rotating while saving duplicate professional name shows duplicate error once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("professionals", ignoreCase = true) &&
                        sql.contains("ORDER BY", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val proVisivel = ProfessionalEntity("p-nome-giro-1", "Davi Moura", active = true)
            val proJaNoBanco = ProfessionalEntity("p-nome-giro-2", "Luan Teles", active = true)
            runBlocking {
                dbLocal.dao().saveProfessional(proVisivel)
                dbLocal.dao().saveProfessional(proJaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(emptyList()) },
                professionals = { MutableStateFlow(listOf(proVisivel)) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Davi Moura")
            activity.flowClick("Davi Moura")
            activity.flowShows("Salvar nome")
            activity.flowSetText("Nome do profissional", "Luan Teles")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Salvar nome")
                assertTrue("esperava a gravação do nome entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um profissional com esse nome."
            rotated.flowShows(expectedError)
            assertEquals("Davi Moura", runBlocking { dbLocal.dao().professional("p-nome-giro-1")?.name })
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de profissional repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `rotating while saving refused overlapping time block shows error once`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 5, 5)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val (existingStart, existingEnd) = scheduleBlockRange(monday, zone, allDay = true, start = 0, end = 0)
        val expectedError = "Já existe um bloqueio nesse período."
        val segurarBloqueio = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarBloqueio.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-bloq-recusa", "Otávio Cunha", active = true))
                db.dao().saveTimeBlock(TimeBlockEntity("b-bloq-recusa", "p-bloq-recusa", existingStart, existingEnd, "Folga — dia inteiro"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Otávio Cunha")
            activity.click("Otávio Cunha")
            activity.click("Folgas e bloqueios")
            activity.shows("Data: 05/05/2031", "Dia inteiro", "Salvar bloqueio")

            val rotated: ShellTestActivity
            try {
                segurarBloqueio.set(true)
                activity.click("Salvar bloqueio")
                assertTrue("esperava a gravação do bloqueio entrar em NonCancellable", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            rotated.shows(expectedError)
            assertEquals(
                "bloqueio recusado não pode ter sido gravado",
                1,
                runBlocking { db.dao().allTimeBlocks().count { it.professionalId == "p-bloq-recusa" } },
            )
            val errorCount = roots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de bloqueio recusado precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotating while checking working hours conflict warns nothing was saved and the next tap asks again`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 5, 12)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(monday, LocalTime.of(12, 15)).atZone(zone).toInstant().toEpochMilli()
        val expectedMsg =
            "1 cliente já marcado fora da nova jornada. Os agendamentos continuam marcados; avise os clientes ou remarque."
        val segurarJornada = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarJornada.compareAndSet(true, false)) {
                gravando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-jorn-conf", "Henrique Bastos", active = true))
                db.dao().saveService(ServiceEntity("s-jorn-conf", "Corte clássico", 30, 4_500L, active = true))
                db.dao().saveClient(ClientEntity("c-jorn-conf", "Rômulo Dias", "34992223344"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-jorn-conf", "p-jorn-conf", 1, 9 * 60, 18 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-jorn-conf", "c-jorn-conf", "p-jorn-conf", "s-jorn-conf", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Henrique Bastos")
            activity.click("Henrique Bastos")
            activity.shows("Segunda-feira", "09:00–18:00", "Editar horário")
            activity.click("Editar horário")
            activity.shows("Tem intervalo?", "Salvar alteração")
            activity.click("Tem intervalo?")
            activity.shows("Início do intervalo", "Fim do intervalo")

            val rotated: ShellTestActivity
            try {
                segurarJornada.set(true)
                activity.click("Salvar alteração")
                assertTrue("esperava a verificação da jornada entrar em NonCancellable", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            rotated.shows(QUESTION_LOST_NOTICE)
            rotated.doesNotShow("Salvar jornada?")
            assertEquals(
                "jornada não pode ter sido gravada antes de confirmar",
                listOf(9 * 60 to 18 * 60),
                runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p-jorn-conf" }.map { it.startMinute to it.endMinute } },
            )

            rotated.click("Salvar alteração")
            rotated.shows("Salvar jornada?", expectedMsg, "Confirmar", "Voltar")
            rotated.click("Confirmar")
            rotated.doesNotShow("Salvar jornada?")
            val savedHours = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p-jorn-conf" } }, { it.size == 2 })
            assertEquals(listOf(9 * 60 to 12 * 60, 13 * 60 to 18 * 60), savedHours.map { it.startMinute to it.endMinute })
            rotated.shows("Jornada salva. Agendamentos existentes foram preservados.")
            assertNotNull(runBlocking { db.dao().appointment("a-jorn-conf") })
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `rotating while saving duplicate new professional shows duplicate error only inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("professionals", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val proVisivel = ProfessionalEntity("p-novo-dup-1", "Sérgio Braga", active = true)
            val proJaNoBanco = ProfessionalEntity("p-novo-dup-2", "Murilo Teles", active = true)
            runBlocking {
                dbLocal.dao().saveProfessional(proVisivel)
                dbLocal.dao().saveProfessional(proJaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(emptyList()) },
                professionals = { MutableStateFlow(listOf(proVisivel)) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Serviços", "Equipe", "Sérgio Braga")
            activity.flowClickLast("+ Adicionar")
            activity.flowShows("Novo profissional", "Adicionar profissional")
            activity.flowSetText("Nome do profissional", "Murilo Teles")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Adicionar profissional")
                assertTrue("esperava a gravação do novo profissional entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um profissional com esse nome."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Novo profissional", "Adicionar profissional")
            assertEquals(
                "profissional repetido não pode ter sido gravado",
                1,
                runBlocking { dbLocal.dao().professionals().first().count { it.name == "Murilo Teles" } },
            )
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de profissional repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `rotating while editing service with duplicate name shows error only inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarLeitura = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurarLeitura.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val editado = ServiceEntity("s-edit-dup-1", "Corte social", 30, 4_000L, active = true)
            val jaNoBanco = ServiceEntity("s-edit-dup-2", "Hidratação", 40, 6_000L, active = true)
            runBlocking {
                dbLocal.dao().saveService(editado)
                dbLocal.dao().saveService(jaNoBanco)
            }
            val flows = OperationalDataFlows(
                services = { MutableStateFlow(listOf(editado)) },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Corte social")
            activity.flowClick("Corte social")
            activity.flowShows("Editar serviço", "Salvar serviço")
            activity.flowSetText("Nome do serviço", "Hidratação")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarLeitura.set(true)
                activity.flowClick("Salvar serviço")
                assertTrue("esperava a edição do serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            val expectedError = "Já existe um serviço com esse nome."
            rotated.flowAssertShownOnlyInsideOverlay(expectedError)
            rotated.flowShows("Editar serviço", "Salvar serviço")
            assertEquals("Corte social", runBlocking { dbLocal.dao().service("s-edit-dup-1")?.name })
            val errorCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedError }
                }
            }
            assertEquals("o erro de serviço repetido precisa aparecer uma vez só", 1, errorCount)
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `rotating while deactivating last active service and reactivating with pending edit keeps notices inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurarGravacao = AtomicBoolean(false)
        val gravando = AtomicReference(CountDownLatch(1))
        val soltar = AtomicReference(CountDownLatch(1))
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        (sql.startsWith("INSERT", ignoreCase = true) || sql.startsWith("UPDATE", ignoreCase = true)) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurarGravacao.compareAndSet(true, false)
                    ) {
                        gravando.get().countDown()
                        soltar.get().segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            val unico = ServiceEntity("s-ult-giro", "Barba desenhada", 25, 3_500L, active = true)
            runBlocking { dbLocal.dao().saveService(unico) }
            val flows = OperationalDataFlows(
                services = { dbLocal.dao().services() },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Barba desenhada")
            activity.flowClick("Barba desenhada")
            activity.flowShows("Editar serviço", "Serviço ativo")

            // 1) Desligar o último serviço ativo durante o giro: grava e mostra o alerta do robô dentro da folha.
            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarGravacao.set(true)
                activity.flowClick("Serviço ativo")
                assertTrue("esperava a desativação do serviço entrar no banco", gravando.get().await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.get().countDown()
            }

            assertEquals(false, awaitFlowDb({ dbLocal.dao().service("s-ult-giro")?.active }, { it == false }))
            val expectedDeactivate =
                "Serviço atualizado. Agendamentos existentes foram preservados. $NO_ACTIVE_SERVICE_ROBOT_WARNING"
            rotated.flowAssertShownOnlyInsideOverlay(expectedDeactivate)
            val deactivateCount = flowRoots(rotated).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedDeactivate }
                }
            }
            assertEquals("o aviso de desligar o último serviço precisa aparecer uma vez só", 1, deactivateCount)

            // 2) Com edição pendente, religar durante outro giro: grava active=true e avisa dentro da folha.
            rotated.flowAwaitEnabled("Serviço ativo")
            rotated.flowSetText("Nome do serviço", "Barba desenhada VIP")
            gravando.set(CountDownLatch(1))
            soltar.set(CountDownLatch(1))
            val rotatedAgain: BarbeariaDefectsFlowActivity
            try {
                segurarGravacao.set(true)
                rotated.flowClick("Serviço ativo")
                assertTrue("esperava a reativação do serviço entrar no banco", gravando.get().await(10, TimeUnit.SECONDS))
                rotatedAgain = recreateFlowActivity()
            } finally {
                soltar.get().countDown()
            }

            assertEquals(true, awaitFlowDb({ dbLocal.dao().service("s-ult-giro")?.active }, { it == true }))
            assertEquals("Barba desenhada", runBlocking { dbLocal.dao().service("s-ult-giro")?.name })
            val expectedReactivate = "Serviço ativado. Falta salvar as outras mudanças."
            rotatedAgain.flowAssertShownOnlyInsideOverlay(expectedReactivate)
            val reactivateCount = flowRoots(rotatedAgain).sumOf { root ->
                root.walk().count { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expectedReactivate }
                }
            }
            assertEquals("o aviso de reativar serviço precisa aparecer uma vez só", 1, reactivateCount)
        } finally {
            soltar.get().countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `rotating while checking deactivate service conflict does not deactivate and warns inside sheet`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val zone = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2031, 5, 15)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(day, LocalTime.of(11, 0)).atZone(zone).toInstant().toEpochMilli()
        val segurarConsulta = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("appointments", ignoreCase = true) &&
                        segurarConsulta.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        barbeariaNowEpochMs = { fakeNow }
        try {
            val servico = ServiceEntity("s-conf-giro", "Degradê navalhado", 30, 4_500L, active = true)
            runBlocking {
                dbLocal.dao().saveService(servico)
                dbLocal.dao().saveProfessional(ProfessionalEntity("p-conf-giro", "Renan Costa", active = true))
                dbLocal.dao().saveClient(ClientEntity("c-conf-giro", "Tiago Prado", "34993334455"))
                dbLocal.dao().insertAppointment(
                    AppointmentEntity("a-conf-giro", "c-conf-giro", "p-conf-giro", "s-conf-giro", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }
            val flows = OperationalDataFlows(
                services = { dbLocal.dao().services() },
                professionals = { MutableStateFlow(emptyList()) },
                clients = { MutableStateFlow(emptyList()) },
                appointments = { MutableStateFlow(emptyList()) },
                workingHours = { MutableStateFlow(emptyList()) },
                timeBlocks = { MutableStateFlow(emptyList()) },
                messagingBindings = { MutableStateFlow(emptyList()) },
                settings = { MutableStateFlow(null) },
            )
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = flows,
                database = dbLocal,
            )
            activity.flowShows("Degradê navalhado")
            activity.flowClick("Degradê navalhado")
            activity.flowShows("Editar serviço", "Serviço ativo")

            val rotated: BarbeariaDefectsFlowActivity
            try {
                segurarConsulta.set(true)
                activity.flowClick("Serviço ativo")
                assertTrue("esperava a consulta de horários futuros entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                rotated = recreateFlowActivity()
            } finally {
                soltar.countDown()
            }

            assertEquals(
                "serviço com horário futuro não pode desativar sem confirmação",
                true,
                runBlocking { dbLocal.dao().service("s-conf-giro")?.active },
            )
            rotated.flowAssertShownOnlyInsideOverlay(QUESTION_LOST_NOTICE)
            rotated.flowDoesNotShow("Desativar serviço?")

            rotated.flowAwaitEnabled("Serviço ativo")
            rotated.flowClick("Serviço ativo")
            rotated.flowShows("Desativar serviço?", "Desativar")
        } finally {
            soltar.countDown()
            barbeariaNowEpochMs = System::currentTimeMillis
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `rotating while checking working hours removal conflict warns nothing was saved and the next tap asks again`() {
        val zone = ZoneId.of("America/Sao_Paulo")
        val monday = LocalDate.of(2031, 5, 19)
        val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
        val apptStart = LocalDateTime.of(monday, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val expectedMsg =
            "1 cliente já marcado nesse expediente. Os agendamentos continuam marcados; avise os clientes ou remarque."
        val segurarContagem = AtomicBoolean(false)
        val contando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        agendaNowEpochMs = {
            if (Looper.myLooper() != Looper.getMainLooper() && segurarContagem.compareAndSet(true, false)) {
                contando.countDown()
                soltar.segura()
            }
            fakeNow
        }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p-rem-exp", "Cláudio Rezende", active = true))
                db.dao().saveService(ServiceEntity("s-rem-exp", "Corte navalhado", 30, 4_500L, active = true))
                db.dao().saveClient(ClientEntity("c-rem-exp", "Fábio Nogueira", "34994445566"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-rem-seg", "p-rem-exp", 1, 9 * 60, 18 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w-rem-ter", "p-rem-exp", 2, 9 * 60, 18 * 60))
                db.dao().insertAppointment(
                    AppointmentEntity("a-rem-exp", "c-rem-exp", "p-rem-exp", "s-rem-exp", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Cláudio Rezende")
            activity.click("Cláudio Rezende")
            activity.shows("Segunda-feira", "09:00–18:00", "Remover")

            val rotated: ShellTestActivity
            try {
                segurarContagem.set(true)
                activity.click("Remover")
                assertTrue("esperava a contagem da remoção entrar na transação", contando.await(10, TimeUnit.SECONDS))
                rotated = recreateActivity()
            } finally {
                soltar.countDown()
            }

            rotated.shows(QUESTION_LOST_NOTICE)
            rotated.doesNotShow("Remover horário?", "Confirmar remoção")
            assertEquals(
                "expediente não pode ter sido removido antes de confirmar",
                listOf("w-rem-seg", "w-rem-ter"),
                runBlocking { db.dao().allWorkingHours().filter { it.professionalId == "p-rem-exp" }.map { it.id }.sorted() },
            )

            rotated.click("Remover")
            rotated.shows("Remover horário?", expectedMsg, "Confirmar", "Voltar")
            rotated.click("Confirmar")
            rotated.doesNotShow("Remover horário?")
            val remaining = awaitDb({ db.dao().allWorkingHours().filter { it.professionalId == "p-rem-exp" } }, { it.size == 1 })
            assertEquals(listOf("w-rem-ter"), remaining.map { it.id })
            rotated.shows("Horário removido.")
            assertNotNull(runBlocking { db.dao().appointment("a-rem-exp") })
        } finally {
            soltar.countDown()
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    // Procura por EditableText (e não SetText) porque campos readOnly podem omitir a ação SetText.
    private fun BarbeariaDefectsFlowActivity.flowFindEditableField(label: String): SemanticsNode =
        flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${flowTexts(this)}")

    private fun BarbeariaDefectsFlowActivity.flowEditableText(label: String): String =
        flowFindEditableField(label).config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun BarbeariaDefectsFlowActivity.flowIsDisabled(label: String): Boolean {
        val node = flowRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${flowTexts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    private fun awaitFlowCondition(message: String, check: () -> Boolean) {
        var tries = 0
        while (!check() && tries++ < 200) {
            Thread.sleep(25)
            flowSettle()
        }
        assertTrue(message, check())
    }

    @Test
    fun `new service sheet fields stay read-only while saving and accept edits again after error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("services", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveService(ServiceEntity("s-trava-base", "Corte social", 30, 4_000L, active = true))
            }
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = OperationalDataFlows.from(dbLocal),
                database = dbLocal,
            )
            activity.flowShows("Serviços", "Corte social", "+ Adicionar")
            activity.flowClick("+ Adicionar")
            activity.flowShows("Novo serviço", "Nome do serviço", "Duração em minutos", "Preço em reais", "Adicionar serviço")

            // Antes da gravação os campos aceitam texto normalmente.
            activity.flowSetText("Nome do serviço", "Corte Degradê")
            activity.flowSetText("Duração em minutos", "45")
            activity.flowSetText("Preço em reais", "55,00")
            assertEquals("Corte Degradê", activity.flowEditableText("Nome do serviço"))
            assertEquals("45", activity.flowEditableText("Duração em minutos"))
            assertEquals("55,00", activity.flowEditableText("Preço em reais"))

            // A falha simulada mantém a mesma folha aberta ao acabar a gravação, para provar que os campos voltam a aceitar texto.
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_services_ins_busy BEFORE INSERT ON services BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_services_upd_busy BEFORE UPDATE ON services BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )

            try {
                segurar.set(true)
                activity.flowClick("Adicionar serviço")
                assertTrue("esperava a gravação do novo serviço entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                flowSettle()
                assertTrue("Adicionar serviço precisa ficar desabilitado enquanto grava", activity.flowIsDisabled("Adicionar serviço"))

                val aceitouNome = activity.flowFindEditableField("Nome do serviço").config
                    .getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(AnnotatedString("Corte Degradê Extra")) == true
                flowSettle()
                assertFalse("campo Nome do serviço não pode aceitar texto novo enquanto grava", aceitouNome)
                assertEquals("Corte Degradê", activity.flowEditableText("Nome do serviço"))

                val aceitouDuracao = activity.flowFindEditableField("Duração em minutos").config
                    .getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(AnnotatedString("90")) == true
                flowSettle()
                assertFalse("campo Duração em minutos não pode aceitar texto novo enquanto grava", aceitouDuracao)
                assertEquals("45", activity.flowEditableText("Duração em minutos"))

                val aceitouPreco = activity.flowFindEditableField("Preço em reais").config
                    .getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(AnnotatedString("99,00")) == true
                flowSettle()
                assertFalse("campo Preço em reais não pode aceitar texto novo enquanto grava", aceitouPreco)
                assertEquals("55,00", activity.flowEditableText("Preço em reais"))
            } finally {
                soltar.countDown()
            }

            activity.flowAssertShownOnlyInsideOverlay("Não foi possível salvar. Seus dados anteriores foram preservados.")
            awaitFlowCondition("Adicionar serviço precisa voltar a habilitar depois do erro") {
                !activity.flowIsDisabled("Adicionar serviço")
            }
            assertTrue(
                "serviço com falha no banco não pode ter sido gravado",
                runBlocking { dbLocal.dao().services().first() }.none { it.name == "Corte Degradê" },
            )

            // Depois do erro os campos voltam a aceitar texto e permitem concluir o cadastro.
            activity.flowSetText("Nome do serviço", "Barba Terapia")
            activity.flowSetText("Duração em minutos", "50")
            activity.flowSetText("Preço em reais", "65,00")
            assertEquals("Barba Terapia", activity.flowEditableText("Nome do serviço"))
            assertEquals("50", activity.flowEditableText("Duração em minutos"))
            assertEquals("65,00", activity.flowEditableText("Preço em reais"))

            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_services_ins_busy")
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_services_upd_busy")
            activity.flowClick("Adicionar serviço")
            val saved = awaitFlowDb(
                { dbLocal.dao().services().first() },
                { list -> list.any { it.name == "Barba Terapia" } },
            )
            val created = saved.single { it.name == "Barba Terapia" }
            assertEquals(50, created.durationMinutes)
            assertEquals(6_500L, created.priceCents)
            activity.flowShows("Serviço salvo.", "Barba Terapia")
            awaitFlowCondition("folha Novo serviço precisa fechar após salvar") {
                flowRoots(activity).size == 1 && flowTexts(activity).none { it == "Novo serviço" }
            }
            activity.flowDoesNotShow("Novo serviço", "Adicionar serviço")
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }

    @Test
    fun `new professional sheet field stays read-only while saving and accepts edits again after error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val segurar = AtomicBoolean(false)
        val gravando = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val dbLocal = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() != Looper.getMainLooper() &&
                        sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("professionals", ignoreCase = true) &&
                        segurar.compareAndSet(true, false)
                    ) {
                        gravando.countDown()
                        soltar.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
        dbLocal.openHelper.writableDatabase
        try {
            runBlocking {
                dbLocal.dao().saveProfessional(ProfessionalEntity("p-trava-base", "Diego Ramos", active = true))
            }
            val activity = launchWithFlows(
                state = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                flows = OperationalDataFlows.from(dbLocal),
                database = dbLocal,
            )
            activity.flowShows("Serviços", "Equipe", "Diego Ramos")
            activity.flowClickLast("+ Adicionar")
            activity.flowShows("Novo profissional", "Nome do profissional", "Adicionar profissional")

            // Antes da gravação o campo aceita texto normalmente.
            activity.flowSetText("Nome do profissional", "Caio Nogueira")
            assertEquals("Caio Nogueira", activity.flowEditableText("Nome do profissional"))

            // A falha simulada mantém a mesma folha aberta ao acabar a gravação, para provar que o campo volta a aceitar texto.
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_professionals_ins_busy BEFORE INSERT ON professionals BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )
            dbLocal.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_professionals_upd_busy BEFORE UPDATE ON professionals BEGIN SELECT RAISE(ABORT, 'disk full'); END",
            )

            try {
                segurar.set(true)
                activity.flowClick("Adicionar profissional")
                assertTrue("esperava a gravação do novo profissional entrar na transação", gravando.await(10, TimeUnit.SECONDS))
                flowSettle()
                assertTrue("Adicionar profissional precisa ficar desabilitado enquanto grava", activity.flowIsDisabled("Adicionar profissional"))

                val aceitouNome = activity.flowFindEditableField("Nome do profissional").config
                    .getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(AnnotatedString("Caio Nogueira Extra")) == true
                flowSettle()
                assertFalse("campo Nome do profissional não pode aceitar texto novo enquanto grava", aceitouNome)
                assertEquals("Caio Nogueira", activity.flowEditableText("Nome do profissional"))
            } finally {
                soltar.countDown()
            }

            activity.flowAssertShownOnlyInsideOverlay("Não foi possível salvar. Seus dados anteriores foram preservados.")
            awaitFlowCondition("Adicionar profissional precisa voltar a habilitar depois do erro") {
                !activity.flowIsDisabled("Adicionar profissional")
            }
            assertTrue(
                "profissional com falha no banco não pode ter sido gravado",
                runBlocking { dbLocal.dao().professionals().first() }.none { it.name == "Caio Nogueira" },
            )

            // Depois do erro o campo volta a aceitar texto e permite concluir o cadastro.
            activity.flowSetText("Nome do profissional", "Caio Teixeira")
            assertEquals("Caio Teixeira", activity.flowEditableText("Nome do profissional"))

            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_professionals_ins_busy")
            dbLocal.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_professionals_upd_busy")
            activity.flowClick("Adicionar profissional")
            val saved = awaitFlowDb(
                { dbLocal.dao().professionals().first() },
                { list -> list.any { it.name == "Caio Teixeira" } },
            )
            assertTrue("profissional deve ser salvo após liberar o erro", saved.any { it.name == "Caio Teixeira" })
            activity.flowShows("Cadastro salvo. Toque no nome para configurar o expediente.", "Caio Teixeira")
            awaitFlowCondition("folha Novo profissional precisa fechar após salvar") {
                flowRoots(activity).size == 1 && flowTexts(activity).none { it == "Novo profissional" }
            }
            activity.flowDoesNotShow("Novo profissional", "Adicionar profissional")
        } finally {
            soltar.countDown()
            flowController?.let { runCatching { it.pause().stop().destroy() } }
            shadowOf(Looper.getMainLooper()).idle()
            flowController = null
            BarbeariaDefectsFlowActivity.contentProvider = null
            dbLocal.close()
        }
    }
}
