package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/**
 * Item 7 em OperationsHistoryPanel:
 * - Hora ("14:30") e data de outro ano ("05/01/YYYY") do lembrete nunca cortam em 1.0x, 1.3x ou 2.0x.
 * - Chips de antecedência ("30 min antes", "1 hora antes"...) e botões "Feito"/"Cancelar" ficam inteiros e clicáveis.
 * - Em 360 dp e 1.0x, os botões "Feito"/"Cancelar" e os chips seguem lado a lado como no desenho aprovado.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
class OperationsHistoryTelaCortadaTest : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private lateinit var targetDate: LocalDate
    private lateinit var expectedDayLabel: String

    @Before
    fun guardNotNearMidnight() {
        assumeNotNearMidnight(zone)
        targetDate = LocalDate.now(zone).plusYears(2).withMonth(1).withDayOfMonth(5)
        expectedDayLabel = targetDate.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))
    }

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun ShellTestActivity.findUnmergedTextNode(expected: String): SemanticsNode =
        unmergedRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("nenhum nó de texto exato '$expected'; textos: ${texts(this)}")

    private fun ShellTestActivity.findClickable(label: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.findVerticalScrollable(): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float) {
        val scrollable = findVerticalScrollable()
        val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    private fun ShellTestActivity.scrollToTop() {
        val axis = findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange]
        if (axis.value() > 1f) {
            scrollVerticallyBy(-axis.value())
        }
    }

    private fun ShellTestActivity.scrollUntilClickableVisible(label: String): SemanticsNode {
        val maxBottom = roots(this).first().boundsInRoot.bottom
        for (i in 0 until 25) {
            val found = roots(this).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val axis = findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            scrollVerticallyBy(minOf(180f, remaining))
        }
        return findClickable(label)
    }

    private fun ShellTestActivity.scrollUntilVisible(label: String): SemanticsNode {
        val maxBottom = roots(this).first().boundsInRoot.bottom
        for (i in 0 until 25) {
            val found = unmergedRoots(this).first().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == label
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val axis = findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            scrollVerticallyBy(minOf(180f, remaining))
        }
        return findUnmergedTextNode(label)
    }

    private fun layoutMedido(node: SemanticsNode): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val ok = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results) == true
        assertTrue("esperava obter TextLayoutResult", ok && results.isNotEmpty())
        return results.first()
    }

    private fun confereInteiro(node: SemanticsNode, onde: String) {
        val layout = layoutMedido(node)
        val texto = layout.layoutInput.text.text
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        assertTrue(
            "$onde: '$texto' cortado (caixa=${layout.size}, maiorLinha=$maiorLinha, linhas=${layout.lineCount})",
            !layout.didOverflowHeight &&
                maiorLinha <= layout.size.width + 1f &&
                linhas.none { layout.isLineEllipsized(it) } &&
                layout.getLineEnd(layout.lineCount - 1) == texto.length,
        )
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            assertFalse(
                "$onde: palavra partida em '$texto' na posição $fim",
                fim in 1 until texto.length && texto[fim - 1].isLetterOrDigit() && texto[fim].isLetterOrDigit(),
            )
        }
    }

    private fun seedReminder(clientName: String) {
        val apptStart = LocalDateTime.of(targetDate, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        val reminderDue = LocalDateTime.of(targetDate, LocalTime.of(14, 30)).atZone(zone).toInstant().toEpochMilli()
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            db.dao().saveClient(ClientEntity("c1", clientName, "34992220001"))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", apptStart, apptStart + 1_800_000L, "CONFIRMED"),
            )
            db.dao().insertReminder(
                ReminderEntity("r1", "a1", reminderDue, "PENDING", "req-hist-item7"),
            )
        }
    }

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

    @Test
    fun `item 7 at fontScale 1_3x on 320dp shows full reminder time, day, lead chips and action buttons`() {
        seedReminder("Patrícia Lemos")
        ShellTestActivity.fontScale = 1.3f

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes de hoje e próximos", "Patrícia Lemos", "14:30", expectedDayLabel)

        val density = activity.resources.displayMetrics.density
        confereInteiro(activity.findUnmergedTextNode("14:30"), "hora do lembrete 1.3x")
        confereInteiro(activity.findUnmergedTextNode(expectedDayLabel), "data de outro ano 1.3x")
        confereInteiro(activity.findUnmergedTextNode("Patrícia Lemos"), "cliente 1.3x")
        confereInteiro(activity.scrollUntilVisible("Feito"), "botão Feito 1.3x")
        confereInteiro(activity.scrollUntilVisible("Cancelar"), "botão Cancelar 1.3x")
        assertTrue("Feito >= 48dp", activity.findClickable("Feito").size.height / density >= 47.5f)
        assertTrue("Cancelar >= 48dp", activity.findClickable("Cancelar").size.height / density >= 47.5f)

        confereInteiro(activity.scrollUntilVisible("15 min antes"), "chip '15 min antes' 1.3x")
        activity.scrollUntilClickableVisible("30 min antes")
        activity.click("30 min antes")
        assertEquals(true, activity.findClickable("30 min antes").config.getOrNull(SemanticsProperties.Selected))
        confereInteiro(activity.findUnmergedTextNode("30 min antes"), "chip '30 min antes' selecionado 1.3x")

        for (chip in listOf("1 hora antes", "1 dia antes", "Outro")) {
            val node = activity.scrollUntilVisible(chip)
            confereInteiro(node, "chip '$chip' 1.3x")
        }
    }

    @Test
    fun `item 7 at fontScale 2_0x on 320dp keeps reminder time, day, client, lead chips and Feito Cancelar whole and clickable`() {
        seedReminder("Sérgio Alencar")
        ShellTestActivity.fontScale = 2.0f

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes de hoje e próximos", "Sérgio Alencar", "14:30", expectedDayLabel)

        val density = activity.resources.displayMetrics.density
        val janela = roots(activity).first().boundsInRoot
        confereInteiro(activity.findUnmergedTextNode("14:30"), "hora do lembrete 2.0x")
        confereInteiro(activity.findUnmergedTextNode(expectedDayLabel), "data de outro ano 2.0x")
        confereInteiro(activity.findUnmergedTextNode("Sérgio Alencar"), "cliente 2.0x")

        confereInteiro(activity.scrollUntilVisible("Feito"), "botão Feito 2.0x")
        confereInteiro(activity.scrollUntilVisible("Cancelar"), "botão Cancelar 2.0x")
        val feito = activity.findClickable("Feito")
        val cancelar = activity.findClickable("Cancelar")
        assertTrue("em 2.0x Feito e Cancelar ficam empilhados", cancelar.boundsInRoot.top >= feito.boundsInRoot.bottom - 1f)
        assertTrue("Feito >= 48dp", feito.size.height / density >= 47.5f)
        assertTrue("Cancelar >= 48dp", cancelar.size.height / density >= 47.5f)

        activity.scrollUntilVisible("30 min antes")
        activity.click("30 min antes")
        assertEquals(true, activity.findClickable("30 min antes").config.getOrNull(SemanticsProperties.Selected))
        confereInteiro(activity.findUnmergedTextNode("30 min antes"), "chip 30 min antes selecionado 2.0x")
        confereInteiro(activity.scrollUntilVisible("1 hora antes"), "chip 1 hora antes 2.0x")

        activity.scrollToTop()
        val feitoVisivel = activity.scrollUntilClickableVisible("Feito").boundsInRoot
        assertTrue(
            "botão Feito precisa estar inteiro dentro da janela: $feitoVisivel em $janela",
            feitoVisivel.top >= janela.top - 1f && feitoVisivel.bottom <= janela.bottom + 1f,
        )
        activity.click("Feito")
        activity.shows("Lembrete marcado como feito.")
        assertEquals("DONE", awaitDb({ db.dao().reminder("r1")?.status }, { it == "DONE" }))
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `item 7 at fontScale 1_0x on 360dp keeps side by side layout and full next year day`() {
        seedReminder("Camila Rocha")

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes de hoje e próximos", "Camila Rocha", "14:30", expectedDayLabel)

        confereInteiro(activity.findUnmergedTextNode("14:30"), "hora do lembrete 1.0x")
        confereInteiro(activity.findUnmergedTextNode(expectedDayLabel), "data de outro ano 1.0x")

        val feito = activity.findClickable("Feito").boundsInRoot
        val cancelar = activity.findClickable("Cancelar").boundsInRoot
        assertTrue("em 360dp/1.0x Feito e Cancelar continuam lado a lado", abs(feito.top - cancelar.top) < 4f && cancelar.left >= feito.right - 1f)

        activity.scrollUntilClickableVisible("30 min antes")
        val chip15 = activity.findClickable("15 min antes").boundsInRoot
        val chip30 = activity.findClickable("30 min antes").boundsInRoot
        assertTrue("em 360dp/1.0x chips 15 min e 30 min continuam lado a lado", abs(chip15.top - chip30.top) < 4f && chip30.left >= chip15.right - 1f)
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `item 7 at fontScale 1_15x and 1_29x on 360dp keeps client, appointment time and lead chips whole`() {
        val clientName = "Fernanda Albuquerque"
        val expectedApptLabel = "Horário: $expectedDayLabel às 15:00"
        seedReminder(clientName)

        for (scale in listOf(1.15f, 1.29f)) {
            ShellTestActivity.fontScale = scale
            val activity = if (controller == null) {
                launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
            } else {
                relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
            }
            activity.shows("Lembretes de hoje e próximos", clientName, "14:30", expectedDayLabel, expectedApptLabel)

            confereInteiro(activity.findUnmergedTextNode("14:30"), "hora do lembrete ${scale}x")
            confereInteiro(activity.findUnmergedTextNode(expectedDayLabel), "data do lembrete ${scale}x")
            confereInteiro(activity.findUnmergedTextNode(clientName), "cliente ${scale}x")
            confereInteiro(activity.findUnmergedTextNode(expectedApptLabel), "horário completo do agendamento ${scale}x")

            confereInteiro(activity.scrollUntilVisible("15 min antes"), "chip '15 min antes' ${scale}x")
            activity.scrollUntilClickableVisible("30 min antes")
            activity.click("30 min antes")
            assertEquals(true, activity.findClickable("30 min antes").config.getOrNull(SemanticsProperties.Selected))
            confereInteiro(activity.findUnmergedTextNode("30 min antes"), "chip '30 min antes' selecionado ${scale}x")
            for (chip in listOf("1 hora antes", "1 dia antes", "Outro")) {
                confereInteiro(activity.scrollUntilVisible(chip), "chip '$chip' ${scale}x")
            }
        }
    }
}
