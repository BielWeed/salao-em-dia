package com.barberflow.app.ui

import android.content.res.Configuration
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.barberflow.app.ScheduleDraft
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.saveScheduleDraft
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * Item 9 em TeamSchedulePanel e AgendaTimePickerDialog/AgendaDatePickerDialog:
 * - Botões Abertura/Fechamento e intervalos nunca partem palavras nem horários em 320 dp ou fonte 1.3x/2.0x.
 * - Seletor de horário usa entrada numérica que cabe inteira no diálogo em 320 dp e letra 1.3x/2.0x.
 * - Seletor de data rola verticalmente em paisagem (640x360) até a última semana (dia 31) em TeamSchedulePanel e NovoAgendamentoScreen.
 * - Em 360 dp e 1.0x, Abertura/Fechamento continuam lado a lado e o seletor mantém o mostrador circular.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
class TeamScheduleTelaCortadaTest : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    // 2031-03-03 é segunda-feira; 31/03/2031 cai na 6ª (última) linha do calendário.
    private val marchMonday = LocalDate.of(2031, 3, 3)
    private val fakeNow = LocalDateTime.of(marchMonday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun ShellTestActivity.findUnmergedTextNode(expected: String, onlyTopWindow: Boolean = false): SemanticsNode {
        val searchRoots = if (onlyTopWindow) listOf(unmergedRoots(this).last()) else unmergedRoots(this).asReversed()
        return searchRoots.flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("nenhum nó de texto exato '$expected'; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.findClickableOrNull(label: String, root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }

    private fun ShellTestActivity.findClickable(label: String, onlyTopWindow: Boolean = false): SemanticsNode {
        val searchRoots = if (onlyTopWindow) listOf(roots(this).last()) else roots(this).asReversed()
        return searchRoots.firstNotNullOfOrNull { findClickableOrNull(label, it) }
            ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.buttonTexts(label: String): List<String> =
        findClickable(label).walk()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
            .toList()

    private fun findVerticalScrollableOrNull(root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float, root: SemanticsNode) {
        val scrollable = findVerticalScrollableOrNull(root)
            ?: error("nenhum contêiner rolável vertical na janela; textos: ${texts(this)}")
        val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    private fun ShellTestActivity.scrollToTop(useTopWindow: Boolean = false) {
        val root = if (useTopWindow) roots(this).last() else roots(this).first()
        val axis = findVerticalScrollableOrNull(root)?.config?.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: return
        if (axis.value() > 1f) {
            scrollVerticallyBy(-axis.value(), root)
        }
    }

    private fun ShellTestActivity.scrollUntilVisible(label: String, useTopWindow: Boolean = false): SemanticsNode {
        for (i in 0 until 25) {
            val root = if (useTopWindow) roots(this).last() else roots(this).first()
            val unmerged = if (useTopWindow) unmergedRoots(this).last() else unmergedRoots(this).first()
            val maxBottom = root.boundsInRoot.bottom
            val found = unmerged.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == label
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val scrollable = findVerticalScrollableOrNull(root) ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            scrollVerticallyBy(minOf(160f, remaining), root)
        }
        return findUnmergedTextNode(label, onlyTopWindow = useTopWindow)
    }

    private fun ShellTestActivity.scrollUntilClickableVisible(label: String, useTopWindow: Boolean = false): SemanticsNode {
        for (i in 0 until 25) {
            val root = if (useTopWindow) roots(this).last() else roots(this).first()
            val maxBottom = root.boundsInRoot.bottom
            val found = findClickableOrNull(label, root)
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val scrollable = findVerticalScrollableOrNull(root) ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            scrollVerticallyBy(minOf(160f, remaining), root)
        }
        return findClickable(label, onlyTopWindow = useTopWindow)
    }

    private fun layoutMedido(node: SemanticsNode): TextLayoutResult {
        val target = if (node.config.contains(SemanticsActions.GetTextLayoutResult)) {
            node
        } else {
            node.walk().firstOrNull { it.config.contains(SemanticsActions.GetTextLayoutResult) } ?: node
        }
        val results = mutableListOf<TextLayoutResult>()
        val ok = target.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results) == true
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

    private fun assertDentroDaJanela(bounds: Rect, janela: Rect, onde: String) {
        assertTrue(
            "$onde: fora da janela ($bounds em $janela)",
            bounds.width > 0f &&
                bounds.height > 0f &&
                bounds.left >= janela.left - 1f &&
                bounds.right <= janela.right + 1f &&
                bounds.top >= janela.top - 1f &&
                bounds.bottom <= janela.bottom + 1f,
        )
    }

    private fun ShellTestActivity.dialogTimeInputFields(): List<SemanticsNode> =
        roots(this).last().walk()
            .filter { it.config.contains(SemanticsActions.SetText) }
            .sortedBy { it.boundsInRoot.left }
            .toList()

    private fun confereCampoHorario(field: SemanticsNode, dialogBounds: Rect, onde: String) {
        assertDentroDaJanela(field.boundsInRoot, dialogBounds, "$onde (caixa do campo)")
        val layout = layoutMedido(field)
        val linhas = 0 until layout.lineCount
        val maiorLinha = linhas.maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        assertTrue(
            "$onde: dígitos cortados na caixa ${field.boundsInRoot.size} (layout=${layout.size}, maiorLinha=$maiorLinha)",
            !layout.didOverflowHeight &&
                maiorLinha <= field.boundsInRoot.width + 1f &&
                layout.size.height <= field.boundsInRoot.height + 1f,
        )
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

    private fun ShellTestActivity.scrollDatePickerToDay(dayOfMonth: Int, year: Int, onde: String): SemanticsNode {
        val dialogRoot = roots(this).last()
        assertNotNull("$onde: DatePicker precisa ter rolagem vertical em paisagem", findVerticalScrollableOrNull(dialogRoot))
        awaitDatePickerDay(dayOfMonth, year)
        for (i in 0 until 25) {
            val currentRoot = roots(this).last()
            val scrollable = findVerticalScrollableOrNull(currentRoot)
                ?: error("$onde: contêiner rolável do DatePicker sumiu")
            val areaRolavel = scrollable.boundsInRoot
            val selecionar = findClickable("Selecionar", onlyTopWindow = true).boundsInRoot
            val day = awaitDatePickerDay(dayOfMonth, year)
            val bounds = day.boundsInRoot
            if (bounds.height > 0f &&
                bounds.top >= areaRolavel.top - 1f &&
                bounds.bottom <= areaRolavel.bottom + 1f &&
                bounds.bottom <= selecionar.top + 1f
            ) {
                return day
            }
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            scrollVerticallyBy(minOf(140f, remaining), currentRoot)
        }
        val currentRoot = roots(this).last()
        val areaRolavel = findVerticalScrollableOrNull(currentRoot)!!.boundsInRoot
        val selecionar = findClickable("Selecionar", onlyTopWindow = true).boundsInRoot
        val day = awaitDatePickerDay(dayOfMonth, year)
        val bounds = day.boundsInRoot
        assertTrue(
            "$onde: dia $dayOfMonth/$year não ficou visível acima de Selecionar (dia=$bounds, rolavel=$areaRolavel, selecionar=$selecionar)",
            bounds.height > 0f &&
                bounds.top >= areaRolavel.top - 1f &&
                bounds.bottom <= areaRolavel.bottom + 1f &&
                bounds.bottom <= selecionar.top + 1f,
        )
        return day
    }

    @Test
    fun `typed closing time left empty shows it becomes 24_00 and the open picker survives rotation from narrow to wide`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
        }
        var activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Ricardo Gomes")
        activity.click("Ricardo Gomes")
        activity.shows("Jornada semanal", "Fechamento")
        activity.scrollUntilClickableVisible("Fechamento")
        activity.click("Fechamento")
        activity.shows("Selecionar", "Vai ficar 18:00")

        val hora = activity.dialogTimeInputFields()[0]
        check(hora.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(""))) { "campo hora recusou ficar vazio" }
        settle()
        activity.shows("Vai ficar 24:00")
        check(activity.dialogTimeInputFields()[0].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("20")))
        settle()
        activity.shows("Vai ficar 20:00")

        // Deitado passa de 360 dp de largura: os botões trocam de empilhados para lado a lado com o seletor aberto.
        ShellTestActivity.initial = null
        RuntimeEnvironment.setQualifiers("w568dp-h320dp-land-xhdpi")
        val ativa = requireNotNull(controller)
        ativa.recreate()
        settle()
        activity = ativa.get()
        activity.shows("Vai ficar 20:00")
        activity.scrollUntilClickableVisible("Selecionar", useTopWindow = true)
        activity.click("Selecionar")
        activity.doesNotShow("Selecionar")
        assertTrue(
            "botão Fechamento deveria mostrar 20:00; veio ${activity.buttonTexts("Fechamento")}",
            activity.buttonTexts("Fechamento").contains("20:00"),
        )
    }

    @Test
    fun `item 9 at fontScale 1_0x on 320dp keeps schedule time buttons whole and TimeInput fits dialog and selects hour`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Ricardo Gomes")
        activity.click("Ricardo Gomes")
        activity.shows("Jornada semanal", "Abertura", "Fechamento")

        val density = activity.resources.displayMetrics.density
        confereInteiro(activity.scrollUntilVisible("Abertura"), "Abertura 320dp 1.0x")
        confereInteiro(activity.scrollUntilVisible("09:00"), "09:00 320dp 1.0x")
        confereInteiro(activity.scrollUntilVisible("Fechamento"), "Fechamento 320dp 1.0x")
        confereInteiro(activity.scrollUntilVisible("18:00"), "18:00 320dp 1.0x")

        val abertura = activity.findClickable("Abertura")
        val fechamento = activity.findClickable("Fechamento")
        assertTrue("em 320dp Abertura e Fechamento ficam empilhados", fechamento.boundsInRoot.top >= abertura.boundsInRoot.bottom - 1f)
        assertTrue("Abertura >= 48dp", abertura.size.height / density >= 47.5f)
        assertTrue("Fechamento >= 48dp", fechamento.size.height / density >= 47.5f)

        activity.scrollToTop()
        activity.scrollUntilClickableVisible("Abertura")
        activity.click("Abertura")
        activity.shows("Selecionar", "Cancelar")

        val dialogBounds = roots(activity).last().boundsInRoot
        val campos = activity.dialogTimeInputFields()
        assertEquals("em 320dp o seletor deve abrir TimeInput com 2 campos (hora e minuto)", 2, campos.size)
        confereCampoHorario(campos[0], dialogBounds, "campo hora 320dp 1.0x")
        confereCampoHorario(campos[1], dialogBounds, "campo minuto 320dp 1.0x")

        val cancelar = activity.scrollUntilClickableVisible("Cancelar", useTopWindow = true)
        val selecionar = activity.scrollUntilClickableVisible("Selecionar", useTopWindow = true)
        assertDentroDaJanela(cancelar.boundsInRoot, dialogBounds, "botão Cancelar 320dp 1.0x")
        assertDentroDaJanela(selecionar.boundsInRoot, dialogBounds, "botão Selecionar 320dp 1.0x")
        confereInteiro(activity.findUnmergedTextNode("Cancelar", onlyTopWindow = true), "texto Cancelar 320dp 1.0x")
        confereInteiro(activity.findUnmergedTextNode("Selecionar", onlyTopWindow = true), "texto Selecionar 320dp 1.0x")

        activity.scrollToTop(useTopWindow = true)
        val horaAtual = activity.dialogTimeInputFields()[0]
        check(horaAtual.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("08"))) { "campo hora recusou '08'" }
        settle()
        activity.scrollUntilClickableVisible("Selecionar", useTopWindow = true)
        activity.click("Selecionar")
        activity.doesNotShow("Selecionar")
        assertTrue(
            "botão Abertura deveria atualizar para 08:00; veio ${activity.buttonTexts("Abertura")}",
            activity.buttonTexts("Abertura").contains("08:00"),
        )
    }

    @Test
    fun `item 9 at fontScale 1_3x on 320dp keeps schedule and break buttons whole and updates Fechamento`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
        }
        ShellTestActivity.fontScale = 1.3f

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Ricardo Gomes")
        activity.click("Ricardo Gomes")
        activity.shows("Jornada semanal")

        confereInteiro(activity.scrollUntilVisible("Abertura"), "Abertura 320dp 1.3x")
        confereInteiro(activity.scrollUntilVisible("09:00"), "09:00 320dp 1.3x")
        confereInteiro(activity.scrollUntilVisible("Fechamento"), "Fechamento 320dp 1.3x")
        confereInteiro(activity.scrollUntilVisible("18:00"), "18:00 320dp 1.3x")

        activity.scrollUntilClickableVisible("Tem intervalo?")
        activity.click("Tem intervalo?")
        confereInteiro(activity.scrollUntilVisible("Início do intervalo"), "Início do intervalo 320dp 1.3x")
        confereInteiro(activity.scrollUntilVisible("12:00"), "12:00 320dp 1.3x")
        confereInteiro(activity.scrollUntilVisible("Fim do intervalo"), "Fim do intervalo 320dp 1.3x")
        confereInteiro(activity.scrollUntilVisible("13:00"), "13:00 320dp 1.3x")

        activity.scrollToTop()
        activity.scrollUntilClickableVisible("Fechamento")
        activity.click("Fechamento")
        activity.shows("Selecionar", "Cancelar")

        val dialogBounds = roots(activity).last().boundsInRoot
        val campos = activity.dialogTimeInputFields()
        assertEquals("em 1.3x o seletor deve abrir TimeInput com 2 campos", 2, campos.size)
        confereCampoHorario(campos[0], dialogBounds, "campo hora 320dp 1.3x")
        confereCampoHorario(campos[1], dialogBounds, "campo minuto 320dp 1.3x")

        check(campos[0].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("19"))) { "campo hora recusou '19'" }
        settle()
        activity.scrollUntilClickableVisible("Selecionar", useTopWindow = true)
        activity.click("Selecionar")
        activity.doesNotShow("Selecionar")
        assertTrue(
            "botão Fechamento deveria atualizar para 19:00; veio ${activity.buttonTexts("Fechamento")}",
            activity.buttonTexts("Fechamento").contains("19:00"),
        )
    }

    @Test
    fun `item 9 at fontScale 2_0x on 320dp stacks schedule buttons and keeps TimeInput digits and actions inside dialog`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
        }
        ShellTestActivity.fontScale = 2.0f

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Ricardo Gomes")
        activity.click("Ricardo Gomes")
        activity.shows("Jornada semanal")

        val density = activity.resources.displayMetrics.density
        confereInteiro(activity.scrollUntilVisible("Abertura"), "Abertura 320dp 2.0x")
        confereInteiro(activity.scrollUntilVisible("09:00"), "09:00 320dp 2.0x")
        confereInteiro(activity.scrollUntilVisible("Fechamento"), "Fechamento 320dp 2.0x")
        confereInteiro(activity.scrollUntilVisible("18:00"), "18:00 320dp 2.0x")

        val abertura = activity.findClickable("Abertura")
        val fechamento = activity.findClickable("Fechamento")
        assertTrue("em 2.0x Abertura e Fechamento ficam empilhados", fechamento.boundsInRoot.top >= abertura.boundsInRoot.bottom - 1f)
        assertTrue("Abertura >= 48dp", abertura.size.height / density >= 47.5f)
        assertTrue("Fechamento >= 48dp", fechamento.size.height / density >= 47.5f)

        activity.scrollToTop()
        activity.scrollUntilClickableVisible("Abertura")
        activity.click("Abertura")
        activity.shows("Selecionar", "Cancelar")

        val dialogBounds = roots(activity).last().boundsInRoot
        val campos = activity.dialogTimeInputFields()
        assertEquals("em 2.0x o seletor deve abrir TimeInput com 2 campos", 2, campos.size)
        confereCampoHorario(campos[0], dialogBounds, "campo hora 320dp 2.0x")
        confereCampoHorario(campos[1], dialogBounds, "campo minuto 320dp 2.0x")

        val cancelar = activity.scrollUntilClickableVisible("Cancelar", useTopWindow = true)
        val selecionar = activity.scrollUntilClickableVisible("Selecionar", useTopWindow = true)
        assertDentroDaJanela(cancelar.boundsInRoot, dialogBounds, "botão Cancelar 320dp 2.0x")
        assertDentroDaJanela(selecionar.boundsInRoot, dialogBounds, "botão Selecionar 320dp 2.0x")
        assertTrue("Cancelar >= 48dp", cancelar.size.height / density >= 47.5f)
        assertTrue("Selecionar >= 48dp", selecionar.size.height / density >= 47.5f)
        confereInteiro(activity.findUnmergedTextNode("Cancelar", onlyTopWindow = true), "texto Cancelar 320dp 2.0x")
        confereInteiro(activity.findUnmergedTextNode("Selecionar", onlyTopWindow = true), "texto Selecionar 320dp 2.0x")

        activity.scrollToTop(useTopWindow = true)
        val horaAtual = activity.dialogTimeInputFields()[0]
        check(horaAtual.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("10"))) { "campo hora recusou '10'" }
        settle()
        activity.scrollUntilClickableVisible("Selecionar", useTopWindow = true)
        activity.click("Selecionar")
        activity.doesNotShow("Selecionar")
        assertTrue(
            "botão Abertura deveria atualizar para 10:00; veio ${activity.buttonTexts("Abertura")}",
            activity.buttonTexts("Abertura").contains("10:00"),
        )
    }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `item 9 in landscape 640x360 scrolls DatePicker to last week in TeamSchedulePanel and NovoAgendamentoScreen`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "André Lima", "34994440001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", marchMonday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            // 1) ScheduleDate em TeamSchedulePanel
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Equipe")
            activity.scrollUntilClickableVisible("Ricardo Gomes")
            activity.click("Ricardo Gomes")
            activity.shows("Jornada semanal")

            activity.scrollUntilClickableVisible("Folgas e bloqueios")
            activity.click("Folgas e bloqueios")
            activity.scrollUntilClickableVisible("Data: 03/03/2031")
            activity.click("Data: 03/03/2031")
            activity.shows("Selecione a data", "Selecionar", "Cancelar")

            val diaTeam = activity.scrollDatePickerToDay(31, 2031, "ScheduleDate paisagem")
            check(diaTeam.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 31 recusou toque em ScheduleDate" }
            settle()
            val dialogTeamBounds = roots(activity).last().boundsInRoot
            val selecionarTeam = activity.findClickable("Selecionar", onlyTopWindow = true)
            assertDentroDaJanela(selecionarTeam.boundsInRoot, dialogTeamBounds, "Selecionar ScheduleDate paisagem")
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            activity.shows("Data: 31/03/2031")

            // 2) AgendaDatePickerDialog em NovoAgendamentoScreen
            val booking = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = marchMonday.toString())))
            booking.shows("Novo agendamento")

            // Rola verticalmente até a faixa de dias (LazyRow) ficar visível e depois horizontalmente até "Outra data".
            val mainBounds = roots(booking).first().boundsInRoot
            for (i in 0 until 25) {
                val row = roots(booking).first().walk().firstOrNull { node ->
                    node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                        node.config.contains(SemanticsActions.ScrollBy)
                }
                if (row != null && row.boundsInRoot.top >= 0f && row.boundsInRoot.bottom <= mainBounds.bottom + 1f) {
                    break
                }
                val root = roots(booking).first()
                val scrollable = findVerticalScrollableOrNull(root) ?: break
                val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
                val remaining = axis.maxValue() - axis.value()
                if (remaining <= 1f) break
                booking.scrollVerticallyBy(minOf(140f, remaining), root)
            }
            for (i in 0 until 20) {
                val outraData = booking.findClickableOrNull("Outra data", roots(booking).first())
                if (outraData != null) {
                    val b = outraData.boundsInRoot
                    if (b.width > 0f && b.left >= 0f && b.right <= mainBounds.right + 1f) {
                        break
                    }
                }
                val row = roots(booking).first().walk().firstOrNull { node ->
                    node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                        node.config.contains(SemanticsActions.ScrollBy)
                } ?: break
                val axis = row.config[SemanticsProperties.HorizontalScrollAxisRange]
                if (axis.maxValue() - axis.value() <= 0.01f) break
                val ok = row.config[SemanticsActions.ScrollBy].action!!.invoke(360f, 0f)
                if (!ok) break
                repeat(3) { settle() }
            }
            booking.click("Outra data")
            booking.shows("Selecione a data", "Selecionar", "Cancelar")

            val diaAgenda = booking.scrollDatePickerToDay(31, 2031, "AgendaDatePickerDialog paisagem")
            check(diaAgenda.config[SemanticsActions.OnClick].action!!.invoke()) { "dia 31 recusou toque em AgendaDatePickerDialog" }
            settle()
            val dialogAgendaBounds = roots(booking).last().boundsInRoot
            val selecionarAgenda = booking.findClickable("Selecionar", onlyTopWindow = true)
            assertDentroDaJanela(selecionarAgenda.boundsInRoot, dialogAgendaBounds, "Selecionar AgendaDatePickerDialog paisagem")
            booking.click("Selecionar")
            booking.doesNotShow("Selecione a data")
            booking.showsInDescription("segunda-feira, 31 de março")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `item 9 at fontScale 1_0x on 360dp keeps schedule buttons side by side and circular TimePicker`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Ricardo Gomes")
        activity.click("Ricardo Gomes")
        activity.shows("Jornada semanal", "Abertura", "Fechamento")

        activity.scrollUntilClickableVisible("Abertura")
        val abertura = activity.findClickable("Abertura").boundsInRoot
        val fechamento = activity.findClickable("Fechamento").boundsInRoot
        assertTrue(
            "em 360dp/1.0x Abertura e Fechamento continuam lado a lado: abertura=$abertura, fechamento=$fechamento",
            abs(abertura.top - fechamento.top) < 4f && fechamento.left >= abertura.right - 1f,
        )

        activity.click("Abertura")
        activity.shows("Selecionar", "Cancelar")
        assertTrue(
            "em 360dp/1.0x o seletor mantém o mostrador circular (sem campos de digitação)",
            activity.dialogTimeInputFields().isEmpty(),
        )
    }

    /** O horário de cada botão aparece inteiro DENTRO do botão: não basta o texto caber na própria caixa, o botão pode cortá-lo. */
    private fun confereBotoesDeHorario(fontScale: Float, ladoALado: Boolean = false) {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
        }
        RuntimeEnvironment.setQualifiers("w360dp-h740dp-xhdpi")
        ShellTestActivity.fontScale = fontScale
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Ricardo Gomes")
        activity.click("Ricardo Gomes")
        activity.shows("Jornada semanal")
        activity.scrollUntilClickableVisible("Tem intervalo?")
        activity.click("Tem intervalo?")
        activity.scrollToTop()
        val botoes = listOf(
            "Abertura" to "09:00",
            "Fechamento" to "18:00",
            "Início do intervalo" to "12:00",
            "Fim do intervalo" to "13:00",
        )
        for ((rotulo, hora) in botoes) {
            val onde = "$rotulo 360dp ${fontScale}x"
            confereInteiro(activity.scrollUntilVisible(rotulo), onde)
            val texto = activity.scrollUntilVisible(hora)
            confereInteiro(texto, "$hora em $onde")
            // Contra o botão, e não contra o visível: o que a rolagem ainda deixa fora da tela não é corte do botão.
            val botao = unmergedRoots(activity).first().walk().first { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == rotulo } }
            }
            val dentroX = texto.positionInRoot.x - botao.positionInRoot.x
            val dentroY = texto.positionInRoot.y - botao.positionInRoot.y
            assertTrue(
                "$onde: o botão esconde $hora (hora ${texto.size} em $dentroX,$dentroY, botão ${botao.size})",
                texto.size.height > 0 && dentroX >= -1f && dentroY >= -1f &&
                    dentroX + texto.size.width <= botao.size.width + 1f && dentroY + texto.size.height <= botao.size.height + 1f,
            )
        }
        if (ladoALado) {
            for ((esquerda, direita) in listOf("Abertura" to "Fechamento", "Início do intervalo" to "Fim do intervalo")) {
                val a = activity.scrollUntilClickableVisible(esquerda).boundsInRoot
                val b = activity.findClickable(direita).boundsInRoot
                assertTrue("com letra normal $esquerda e $direita seguem lado a lado ($a, $b)", b.left >= a.right && abs(a.top - b.top) <= 1f)
            }
        }
    }

    @Test
    fun `at normal letter on 360dp every schedule button shows its whole time`() = confereBotoesDeHorario(1.0f, ladoALado = true)

    @Test
    fun `at letter 1_15x on 360dp every schedule button shows its whole time`() = confereBotoesDeHorario(1.15f)

    @Test
    fun `at letter 1_29x on 360dp every schedule button shows its whole time`() = confereBotoesDeHorario(1.29f)

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `landscape typed hour dialog fits whole above the keyboard`() {
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p1", "Bruno Tavares")) }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.scrollUntilClickableVisible("Bruno Tavares")
        activity.click("Bruno Tavares")
        activity.scrollUntilClickableVisible("Abertura")
        activity.click("Abertura")
        activity.shows("Vai ficar 09:00", "Cancelar", "Selecionar")

        // É este pedido que faz o Android pôr a janela inteira acima do teclado; o Robolectric não simula esse passo.
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!
        @Suppress("DEPRECATION")
        assertEquals(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            janela.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
        )

        // Sobra medida no celular simulado: 360 dp menos o teclado (193) e a barra de status (24).
        val density = activity.resources.displayMetrics.density
        val dialogo = roots(activity).last().boundsInRoot
        assertTrue("o diálogo tem ${dialogo.height / density} dp e só cabem 143", dialogo.height / density <= 143f)
        val campos = activity.dialogTimeInputFields()
        assertEquals(2, campos.size)
        campos.forEach { confereCampoHorario(it, dialogo, "campo deitado") }
        confereInteiro(activity.findUnmergedTextNode("Vai ficar 09:00", onlyTopWindow = true), "Vai ficar deitado")
        for (texto in listOf("Cancelar", "Selecionar")) {
            val botao = activity.findClickable(texto, onlyTopWindow = true)
            assertDentroDaJanela(botao.boundsInRoot, dialogo, texto)
            assertEquals("$texto inteiro, sem corte pela rolagem", botao.size.height.toFloat(), botao.boundsInRoot.height, 1f)
            assertTrue("$texto com pelo menos 48 dp", botao.size.height / density >= 47.5f)
        }

        campos[0].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("10"))
        settle()
        activity.shows("Vai ficar 10:00")
        activity.click("Selecionar")
        assertTrue(activity.buttonTexts("Abertura").contains("10:00"))
    }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `negative hour or minute typed in landscape is ignored and rotating to portrait keeps the clock working`() {
        runBlocking { db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique Dias")) }
        var activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.scrollUntilClickableVisible("Henrique Dias")
        activity.click("Henrique Dias")
        activity.scrollUntilClickableVisible("Abertura")
        activity.click("Abertura")
        activity.shows("Vai ficar 09:00", "Cancelar", "Selecionar")

        check(activity.dialogTimeInputFields()[0].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("14")))
        settle()
        check(activity.dialogTimeInputFields()[1].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("30")))
        settle()
        activity.shows("Vai ficar 14:30")

        activity.dialogTimeInputFields()[0].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("-9"))
        settle()
        activity.dialogTimeInputFields()[1].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("-5"))
        settle()

        activity.shows("Vai ficar 14:30")
        val camposDepois = activity.dialogTimeInputFields()
        assertEquals("14", camposDepois[0].config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals("30", camposDepois[1].config.getOrNull(SemanticsProperties.EditableText)?.text)

        ShellTestActivity.initial = null
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-port-xhdpi")
        val ativa = requireNotNull(controller)
        ativa.recreate()
        settle()
        activity = ativa.get()
        activity.shows("Abertura", "Selecionar", "Cancelar")
        assertTrue(
            "em pé 360x800 o seletor deve trocar para o relógio circular",
            activity.dialogTimeInputFields().isEmpty(),
        )

        activity.click("Selecionar")
        activity.doesNotShow("Selecionar")
        assertTrue(
            "botão Abertura deveria manter 14:30 após girar; veio ${activity.buttonTexts("Abertura")}",
            activity.buttonTexts("Abertura").contains("14:30"),
        )
    }

    @Test
    fun `disabled save schedule button explains missing day above button at fontScale 2_0x and clears when a day is picked`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Caio Nogueira"))
        }
        ShellTestActivity.fontScale = 2.0f
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")
        activity.scrollUntilClickableVisible("Caio Nogueira")
        activity.click("Caio Nogueira")
        activity.shows("Jornada semanal", "Salvar jornada")

        val faltaDia = "Marque pelo menos um dia para salvar."
        val dica = activity.scrollUntilVisible(faltaDia)
        confereInteiro(dica, "dica de dia faltando 320dp 2.0x")
        val salvarJornada = activity.scrollUntilClickableVisible("Salvar jornada")
        assertTrue("Salvar jornada começa desligado sem dia escolhido", salvarJornada.config.contains(SemanticsProperties.Disabled))
        assertEquals(faltaDia, salvarJornada.config.getOrNull(SemanticsProperties.StateDescription))
        val dicaComBotao = activity.findUnmergedTextNode(faltaDia)
        assertTrue(
            "a dica precisa ficar visível acima de Salvar jornada (dica=${dicaComBotao.boundsInRoot}, botão=${salvarJornada.boundsInRoot})",
            dicaComBotao.boundsInRoot.height > 0f &&
                salvarJornada.boundsInRoot.height > 0f &&
                dicaComBotao.boundsInRoot.bottom <= salvarJornada.boundsInRoot.top + 1f,
        )

        // Marcar um dia liga o botão e remove a dica.
        activity.scrollToTop()
        val segunda = roots(activity).first().walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == "Segunda-feira" || desc.startsWith("Segunda-feira, ") }
                }
        }
        check(segunda.config[SemanticsActions.OnClick].action!!.invoke()) { "Segunda-feira recusou toque" }
        settle()
        activity.doesNotShow(faltaDia)
        val salvarLigado = activity.findClickable("Salvar jornada")
        assertFalse("Salvar jornada liga com dia marcado", salvarLigado.config.contains(SemanticsProperties.Disabled))
        assertEquals(null, salvarLigado.config.getOrNull(SemanticsProperties.StateDescription))

        // Desmarcar o único dia volta a mostrar a dica e desligar o botão.
        val segundaDeNovo = roots(activity).first().walk().first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { desc -> desc == "Segunda-feira" || desc.startsWith("Segunda-feira, ") }
                }
        }
        check(segundaDeNovo.config[SemanticsActions.OnClick].action!!.invoke()) { "Segunda-feira recusou desmarcar" }
        settle()
        activity.shows(faltaDia)
        assertTrue(activity.findClickable("Salvar jornada").config.contains(SemanticsProperties.Disabled))

        // Com profissional selecionado, Folgas e bloqueios mantém Salvar bloqueio ligado e sem aviso de falta.
        activity.scrollUntilClickableVisible("Folgas e bloqueios")
        activity.click("Folgas e bloqueios")
        val salvarBloqueio = activity.scrollUntilClickableVisible("Salvar bloqueio")
        assertFalse("Salvar bloqueio fica ligado com profissional escolhido", salvarBloqueio.config.contains(SemanticsProperties.Disabled))
        activity.doesNotShow("Cadastre um profissional para salvar.", "Escolha um profissional para salvar.")
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun `TeamSchedulePanel without professionals explains why Salvar jornada and Salvar bloqueio are disabled at fontScale 2_0x`() {
        val localController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val hostActivity = localController.get()
            hostActivity.setContent {
                val baseDensity = LocalDensity.current
                val scaledConfig = Configuration(LocalConfiguration.current).apply { fontScale = 2.0f }
                CompositionLocalProvider(
                    LocalConfiguration provides scaledConfig,
                    LocalDensity provides Density(baseDensity.density, 2.0f),
                ) {
                    BarberTheme {
                        ScreenColumn {
                            TeamSchedulePanel(
                                db = db,
                                professionals = emptyList(),
                                zone = zone,
                                busy = false,
                                execute = {},
                            )
                        }
                    }
                }
            }
            fun settleHost() {
                repeat(3) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                    findRoot(hostActivity.window.decorView)?.measureAndLayoutForTest()
                }
            }
            fun mergedRoot(): SemanticsNode =
                requireNotNull(findRoot(hostActivity.window.decorView)?.semanticsOwner?.rootSemanticsNode)
            fun unmergedRoot(): SemanticsNode =
                requireNotNull(findRoot(hostActivity.window.decorView)?.semanticsOwner?.unmergedRootSemanticsNode)
            fun findButton(label: String): SemanticsNode =
                mergedRoot().walk().first { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
                }
            fun scrollHostUntilButtonVisible(label: String): SemanticsNode {
                for (i in 0 until 25) {
                    val root = mergedRoot()
                    val maxBottom = root.boundsInRoot.bottom
                    val button = findButton(label)
                    val b = button.boundsInRoot
                    if (b.height > 0f && b.top >= 0f && b.bottom <= maxBottom + 1f) {
                        return button
                    }
                    val scrollable = findVerticalScrollableOrNull(root) ?: break
                    val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
                    val remaining = axis.maxValue() - axis.value()
                    if (remaining <= 1f) break
                    check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(160f, remaining)))
                    settleHost()
                }
                return findButton(label)
            }

            settleHost()
            val faltaPro = "Cadastre um profissional para salvar."

            val salvarJornada = scrollHostUntilButtonVisible("Salvar jornada")
            assertTrue("Salvar jornada desligado sem profissional", salvarJornada.config.contains(SemanticsProperties.Disabled))
            assertEquals(faltaPro, salvarJornada.config.getOrNull(SemanticsProperties.StateDescription))
            val dicaJornada = unmergedRoot().walk().first { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == faltaPro
            }
            confereInteiro(dicaJornada, "dica de profissional faltando na jornada 2.0x")
            assertTrue(
                "dica visível acima de Salvar jornada (dica=${dicaJornada.boundsInRoot}, botão=${salvarJornada.boundsInRoot})",
                dicaJornada.boundsInRoot.height > 0f &&
                    salvarJornada.boundsInRoot.height > 0f &&
                    dicaJornada.boundsInRoot.bottom <= salvarJornada.boundsInRoot.top + 1f,
            )

            // Expande Folgas e bloqueios e confere a mesma explicação acima de Salvar bloqueio.
            check(scrollHostUntilButtonVisible("Folgas e bloqueios").config[SemanticsActions.OnClick].action!!.invoke())
            settleHost()
            val salvarBloqueio = scrollHostUntilButtonVisible("Salvar bloqueio")
            assertTrue("Salvar bloqueio desligado sem profissional", salvarBloqueio.config.contains(SemanticsProperties.Disabled))
            assertEquals(faltaPro, salvarBloqueio.config.getOrNull(SemanticsProperties.StateDescription))
            val dicas = unmergedRoot().walk().filter { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == faltaPro
            }.toList()
            assertEquals("esperava a linha de falta acima de Salvar jornada e acima de Salvar bloqueio", 2, dicas.size)
            val dicaBloqueio = dicas.last()
            confereInteiro(dicaBloqueio, "dica de profissional faltando no bloqueio 2.0x")
            assertTrue(
                "dica visível acima de Salvar bloqueio (dica=${dicaBloqueio.boundsInRoot}, botão=${salvarBloqueio.boundsInRoot})",
                dicaBloqueio.boundsInRoot.height > 0f &&
                    salvarBloqueio.boundsInRoot.height > 0f &&
                    dicaBloqueio.boundsInRoot.bottom <= salvarBloqueio.boundsInRoot.top + 1f,
            )
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun `editing working hours does not revert draft when Room emits new Flow before workingDraftSaved runs`() {
        val professional = ProfessionalEntity("p1", "Ricardo Gomes")
        runBlocking {
            db.dao().saveProfessional(professional)
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
        }
        val busyState = mutableStateOf(false)
        var pendingSave: (suspend () -> String)? = null
        val localController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val hostActivity = localController.get()
            hostActivity.setContent {
                BarberTheme {
                    ScreenColumn {
                        TeamSchedulePanel(
                            db = db,
                            professionals = listOf(professional),
                            zone = zone,
                            busy = busyState.value,
                            execute = { block ->
                                busyState.value = true
                                pendingSave = block
                            },
                        )
                    }
                }
            }
            fun settleHost() {
                repeat(3) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                    findRoot(hostActivity.window.decorView)?.measureAndLayoutForTest()
                }
            }
            fun mergedRoot(): SemanticsNode =
                requireNotNull(findRoot(hostActivity.window.decorView)?.semanticsOwner?.rootSemanticsNode)
            fun unmergedRoot(): SemanticsNode =
                requireNotNull(findRoot(hostActivity.window.decorView)?.semanticsOwner?.unmergedRootSemanticsNode)
            fun dialogRoot(): SemanticsNode =
                requireNotNull(
                    findRoot(ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView)
                        ?.semanticsOwner?.rootSemanticsNode,
                )
            fun findButtonIn(root: SemanticsNode, label: String): SemanticsNode =
                root.walk().first { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
                }
            fun hasButton(label: String): Boolean =
                mergedRoot().walk().any { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
                }
            fun buttonLabels(label: String): List<String> =
                findButtonIn(mergedRoot(), label).walk()
                    .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
                    .toList()
            fun scrollHostToTop() {
                val scrollable = findVerticalScrollableOrNull(mergedRoot()) ?: return
                val value = scrollable.config[SemanticsProperties.VerticalScrollAxisRange].value()
                if (value > 1f) {
                    check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, -value))
                    settleHost()
                }
            }
            fun scrollHostUntilButtonVisible(label: String): SemanticsNode {
                for (i in 0 until 25) {
                    val root = mergedRoot()
                    val maxBottom = root.boundsInRoot.bottom
                    val button = findButtonIn(root, label)
                    val b = button.boundsInRoot
                    if (b.height > 0f && b.top >= 0f && b.bottom <= maxBottom + 1f) {
                        return button
                    }
                    val scrollable = findVerticalScrollableOrNull(root) ?: break
                    val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
                    val remaining = axis.maxValue() - axis.value()
                    if (remaining <= 1f) break
                    check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(160f, remaining)))
                    settleHost()
                }
                return findButtonIn(mergedRoot(), label)
            }

            fun findButtonByContentDescriptionIn(root: SemanticsNode, description: String): SemanticsNode =
                root.walk().first { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
                }
            fun hasButtonByContentDescription(description: String): Boolean =
                mergedRoot().walk().any { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
                }
            fun scrollHostUntilButtonByContentDescriptionVisible(description: String): SemanticsNode {
                for (i in 0 until 25) {
                    val root = mergedRoot()
                    val maxBottom = root.boundsInRoot.bottom
                    val button = findButtonByContentDescriptionIn(root, description)
                    val b = button.boundsInRoot
                    if (b.height > 0f && b.top >= 0f && b.bottom <= maxBottom + 1f) {
                        return button
                    }
                    val scrollable = findVerticalScrollableOrNull(root) ?: break
                    val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
                    val remaining = axis.maxValue() - axis.value()
                    if (remaining <= 1f) break
                    check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(160f, remaining)))
                    settleHost()
                }
                return findButtonByContentDescriptionIn(mergedRoot(), description)
            }

            val editMonDesc = "Editar horário de Segunda-feira, 09:00–18:00"
            var initialRowLoaded = false
            for (i in 0 until 80) {
                settleHost()
                if (hasButtonByContentDescription(editMonDesc)) {
                    initialRowLoaded = true
                    break
                }
                Thread.sleep(25)
            }
            assertTrue("o Flow inicial do Room deveria ter emitido '$editMonDesc'", initialRowLoaded)
            check(scrollHostUntilButtonByContentDescriptionVisible(editMonDesc).config[SemanticsActions.OnClick].action!!.invoke())
            settleHost()
            assertTrue("esperava entrar em modo de edição", hasButton("Salvar alteração"))

            scrollHostToTop()
            check(findButtonIn(mergedRoot(), "Abertura").config[SemanticsActions.OnClick].action!!.invoke())
            settleHost()
            val campos = dialogRoot().walk()
                .filter { it.config.contains(SemanticsActions.SetText) }
                .sortedBy { it.boundsInRoot.left }
                .toList()
            assertEquals("em 320dp o seletor deve abrir TimeInput com 2 campos", 2, campos.size)
            check(campos[0].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("08")))
            settleHost()
            check(findButtonIn(dialogRoot(), "Selecionar").config[SemanticsActions.OnClick].action!!.invoke())
            settleHost()
            assertTrue("Abertura deveria mostrar 08:00 antes de salvar", buttonLabels("Abertura").contains("08:00"))

            check(scrollHostUntilButtonVisible("Salvar alteração").config[SemanticsActions.OnClick].action!!.invoke())
            settleHost()
            assertTrue("execute deveria estar em voo com busy=true", busyState.value && pendingSave != null)

            // Simula o Room emitindo a nova jornada (w1 apagada, nova linha 08:00–18:00) ANTES de workingDraftSaved().
            runBlocking {
                saveScheduleDraft(db, "p1", ScheduleDraft(setOf(1), 8 * 60, 18 * 60), replacing = "w1")
            }
            var newRowVisible = false
            for (i in 0 until 80) {
                settleHost()
                newRowVisible = unmergedRoot().walk().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "08:00–18:00"
                }
                if (newRowVisible) break
                Thread.sleep(25)
            }
            assertTrue("o novo Flow do Room deveria ter emitido 08:00–18:00", newRowVisible)

            // Corrida protegida: não reverteu Abertura para 09:00 nem descartou o modo edição antes da hora.
            assertTrue("modo edição não deve resetar enquanto o save de edição está em voo", hasButton("Salvar alteração"))
            assertTrue(
                "Abertura não deve reverter para 09:00; veio ${buttonLabels("Abertura")}",
                buttonLabels("Abertura").contains("08:00") && !buttonLabels("Abertura").contains("09:00"),
            )

            // Simula conclusão após rotação (busy volta a false com a nova jornada já emitida e w1 removida).
            busyState.value = false
            settleHost()
            assertTrue("depois de concluir, deve voltar a 'Salvar jornada'", hasButton("Salvar jornada"))
            assertTrue(
                "Abertura deve preservar 08:00 como nova base; veio ${buttonLabels("Abertura")}",
                buttonLabels("Abertura").contains("08:00"),
            )
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }
}
