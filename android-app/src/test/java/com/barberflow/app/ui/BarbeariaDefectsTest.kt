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
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
import java.util.concurrent.TimeUnit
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
    ): BarbeariaDefectsFlowActivity {
        BarbeariaDefectsFlowActivity.contentProvider = {
            OperationalApp(db = db, initialState = state, dataFlows = flows)
        }
        val started = Robolectric.buildActivity(BarbeariaDefectsFlowActivity::class.java).setup()
        flowController = started
        flowSettle()
        return started.get()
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
        val allRoots = flowRoots(this)
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        val mainTexts = allRoots.first().allTexts()
        val overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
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
        val allRoots = roots(this)
        assertTrue("esperava folha ou diálogo ainda aberto; janelas=${allRoots.size}", allRoots.size >= 2)
        val mainTexts = allRoots.first().allTexts()
        val overlayTexts = allRoots.drop(1).flatMap { it.allTexts() }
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
        val ocupado = thread { db.runInTransaction { segurando.countDown(); segura.await(20, TimeUnit.SECONDS) } }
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
        val ocupado = thread { db.runInTransaction { segurando.countDown(); segura.await(20, TimeUnit.SECONDS) } }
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

        // 4) Edição de horário aberta: pergunta ao sair; Cancelar edição volta a sair direto.
        rotated.click("Eduardo Ramos")
        rotated.shows("Segunda-feira", "Editar horário")
        rotated.click("Editar horário")
        rotated.shows("Salvar alteração", "Cancelar edição")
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
        val ocupado = thread { db.runInTransaction { segurando.countDown(); segura.await(20, TimeUnit.SECONDS) } }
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
}
