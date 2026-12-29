package com.barberflow.app.ui

import android.content.res.Configuration
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.barberflow.app.TeamSchedulePanel
import com.barberflow.app.agenda.AGENDA_MAX_DATE
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.app.ui.shell.ScreenColumn
import com.barberflow.app.ui.theme.BarberTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Regressao do DatePicker em telas estreitas (lote 0.5.97-datepicker-w320):
 * - No Material3 1.3.1, DatePickerDialog fixa requiredWidth(360.dp) e o DatePicker exige 360.dp,
 *   cortando "Selecionar" e as colunas das pontas em w320dp.
 * - Abaixo de 360dp, AgendaDatePickerDialog (tambem reusado por ScheduleDate) usa BasicAlertDialog
 *   compacto com 7 colunas flexiveis, FlowRow de acoes (>= 48dp) e rolagem vertical.
 * - Em >= 360dp (e paisagem w640dp-h360dp), mantem o DatePickerDialog padrao do Material3.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class DatePickerW3200597Test : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    // 2031-03-01 cai no sabado (ultima coluna), 02 e 30 no domingo (primeira coluna) e 31 na 6a linha.
    private val marchMonday = LocalDate.of(2031, 3, 3)
    private val fakeNow = LocalDateTime.of(marchMonday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()
    private val weekDaysPtBr = listOf(
        "domingo",
        "segunda-feira",
        "terça-feira",
        "quarta-feira",
        "quinta-feira",
        "sexta-feira",
        "sábado",
    )

    private fun dialogDecorView() =
        ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView

    private fun mergedRoot(decorView: android.view.View): SemanticsNode =
        requireNotNull(findRoot(decorView)?.semanticsOwner?.rootSemanticsNode) { "Compose nao montou" }

    private fun unmergedRoot(decorView: android.view.View): SemanticsNode =
        requireNotNull(findRoot(decorView)?.semanticsOwner?.unmergedRootSemanticsNode) { "Compose nao montou" }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun settleView(decorView: android.view.View) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            findRoot(decorView)?.measureAndLayoutForTest()
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }.forEach { dlg ->
                findRoot(dlg)?.measureAndLayoutForTest()
            }
        }
    }

    private fun findVerticalScrollableOrNull(root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun findHorizontalScrollableOrNull(root: SemanticsNode): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        }

    private fun findButton(root: SemanticsNode, label: String): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botao '$label' encontrado; textos=${rootTexts(root)}")

    private fun findButtonOrNull(root: SemanticsNode, label: String): SemanticsNode? =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }

    private fun findByContentDescription(root: SemanticsNode, expected: String): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == expected }
        } ?: error("nenhum no com contentDescription '$expected'; textos=${rootTexts(root)}")

    private fun findExactText(unmerged: SemanticsNode, expected: String): SemanticsNode =
        unmerged.walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("nenhum texto exato '$expected'")

    private fun rootTexts(root: SemanticsNode): List<String> =
        root.walk()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
            .toList()

    private fun findDayNodeOrNull(root: SemanticsNode, dayOfMonth: Int, year: Int): SemanticsNode? {
        val dayRegex = Regex("(?<!\\d)$dayOfMonth(?!\\d)")
        val yearText = year.toString()
        return root.walk().firstOrNull { node ->
            if (!node.config.contains(SemanticsProperties.Selected) || !node.config.contains(SemanticsActions.OnClick)) {
                return@firstOrNull false
            }
            val labels = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            labels.any { label -> yearText in label && dayRegex.containsMatchIn(label) }
        }
    }

    private fun awaitDayNode(decorView: android.view.View, dayOfMonth: Int, year: Int): SemanticsNode {
        var found = findDayNodeOrNull(mergedRoot(dialogDecorView()), dayOfMonth, year)
        var tries = 0
        while (found == null && tries++ < 40) {
            Thread.sleep(25)
            settleView(decorView)
            found = findDayNodeOrNull(mergedRoot(dialogDecorView()), dayOfMonth, year)
        }
        return found ?: error("dia $dayOfMonth/$year nao encontrado no DatePicker")
    }

    private fun scrollDialogToDay(decorView: android.view.View, dayOfMonth: Int, year: Int, onde: String): SemanticsNode {
        awaitDayNode(decorView, dayOfMonth, year)
        for (i in 0 until 25) {
            val dlgRoot = mergedRoot(dialogDecorView())
            val day = awaitDayNode(decorView, dayOfMonth, year)
            val selecionar = findButton(dlgRoot, "Selecionar").boundsInRoot
            val area = findVerticalScrollableOrNull(dlgRoot)?.boundsInRoot ?: dlgRoot.boundsInRoot
            val b = day.boundsInRoot
            if (b.height > 0f && b.top >= area.top - 1f && b.bottom <= area.bottom + 1f && b.bottom <= selecionar.top + 1f) {
                return day
            }
            val scrollable = findVerticalScrollableOrNull(dlgRoot) ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(140f, remaining)))
            settleView(decorView)
        }
        val dlgRoot = mergedRoot(dialogDecorView())
        val day = awaitDayNode(decorView, dayOfMonth, year)
        val selecionar = findButton(dlgRoot, "Selecionar").boundsInRoot
        val area = findVerticalScrollableOrNull(dlgRoot)?.boundsInRoot ?: dlgRoot.boundsInRoot
        val b = day.boundsInRoot
        assertTrue(
            "$onde: dia $dayOfMonth/$year nao ficou visivel acima de Selecionar (dia=$b, area=$area, selecionar=$selecionar)",
            b.height > 0f && b.top >= area.top - 1f && b.bottom <= area.bottom + 1f && b.bottom <= selecionar.top + 1f,
        )
        return day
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

    private fun assertTextoInteiro(node: SemanticsNode, onde: String) {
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

    private fun assertHorizontalDentroDaJanela(bounds: Rect, janela: Rect, onde: String) {
        assertTrue(
            "$onde: fora horizontalmente da janela ($bounds em $janela)",
            bounds.width > 0f &&
                bounds.left >= janela.left - 1f &&
                bounds.right <= janela.right + 1f,
        )
    }

    private fun assertCompactDialogCabendo(
        mainBounds: Rect,
        density: Float,
        onde: String,
        requireAllDaysVerticallyVisible: Boolean,
    ) {
        val minTouchPx = 48f * density - 0.5f
        val dlgDecor = dialogDecorView()
        val dlgRoot = mergedRoot(dlgDecor)
        val dlgUnmerged = unmergedRoot(dlgDecor)
        val dlgBounds = dlgRoot.boundsInRoot

        assertNull("$onde: abaixo de 360dp deve usar o calendario compacto sem LazyRow", findHorizontalScrollableOrNull(dlgRoot))
        assertTrue(
            "$onde: janela do dialogo (${dlgBounds.width}x${dlgBounds.height}) excede a tela (${mainBounds.width}x${mainBounds.height})",
            dlgBounds.width <= mainBounds.width + 1f && dlgBounds.height <= mainBounds.height + 1f,
        )

        val titleNode = findExactText(dlgUnmerged, "Selecione a data")
        assertTrue(
            "$onde: 'Selecione a data' precisa ter SemanticsProperties.Heading",
            titleNode.config.contains(SemanticsProperties.Heading),
        )
        assertHorizontalDentroDaJanela(titleNode.boundsInRoot, dlgBounds, "$onde titulo")
        assertTextoInteiro(titleNode, "$onde titulo")

        val cancelar = findButton(dlgRoot, "Cancelar")
        val selecionar = findButton(dlgRoot, "Selecionar")
        listOf("Cancelar" to cancelar, "Selecionar" to selecionar).forEach { (label, node) ->
            assertDentroDaJanela(node.boundsInRoot, dlgBounds, "$onde botao $label")
            assertTrue(
                "$onde botao $label abaixo de 48dp (${node.boundsInRoot.width}x${node.boundsInRoot.height}, min=$minTouchPx)",
                node.boundsInRoot.width >= minTouchPx && node.boundsInRoot.height >= minTouchPx,
            )
            assertTextoInteiro(node, "$onde botao $label")
        }

        val prev = findByContentDescription(dlgRoot, "Mês anterior")
        val next = findByContentDescription(dlgRoot, "Próximo mês")
        assertHorizontalDentroDaJanela(prev.boundsInRoot, dlgBounds, "$onde Mes anterior")
        assertHorizontalDentroDaJanela(next.boundsInRoot, dlgBounds, "$onde Proximo mes")
        assertTrue("$onde Mes anterior abaixo de 48dp", prev.boundsInRoot.width >= minTouchPx && prev.boundsInRoot.height >= minTouchPx)
        assertTrue("$onde Proximo mes abaixo de 48dp", next.boundsInRoot.width >= minTouchPx && next.boundsInRoot.height >= minTouchPx)

        val weekdayNodes = weekDaysPtBr.map { fullName -> findByContentDescription(dlgUnmerged, fullName) }
        weekdayNodes.forEachIndexed { idx, node ->
            assertHorizontalDentroDaJanela(node.boundsInRoot, dlgBounds, "$onde coluna ${weekDaysPtBr[idx]}")
            assertTextoInteiro(node, "$onde coluna ${weekDaysPtBr[idx]}")
            if (idx > 0) {
                assertTrue(
                    "$onde colunas fora de ordem (${weekDaysPtBr[idx - 1]}=${weekdayNodes[idx - 1].boundsInRoot}, ${weekDaysPtBr[idx]}=${node.boundsInRoot})",
                    node.boundsInRoot.left >= weekdayNodes[idx - 1].boundsInRoot.right - 1f,
                )
            }
        }

        // Dias extremos de marco/2031: 1 (sabado, borda direita), 2 e 30 (domingo, borda esquerda), 8 (sabado) e 31 (6a linha).
        listOf(1, 2, 8, 30, 31).forEach { dayNum ->
            val day = findDayNodeOrNull(dlgRoot, dayNum, 2031)
                ?: error("$onde: dia $dayNum/2031 ausente")
            if (requireAllDaysVerticallyVisible) {
                assertDentroDaJanela(day.boundsInRoot, dlgBounds, "$onde dia $dayNum")
                assertTrue(
                    "$onde dia $dayNum abaixo de Selecionar (dia=${day.boundsInRoot}, selecionar=${selecionar.boundsInRoot})",
                    day.boundsInRoot.bottom <= selecionar.boundsInRoot.top + 1f,
                )
            } else {
                assertHorizontalDentroDaJanela(day.boundsInRoot, dlgBounds, "$onde dia $dayNum")
            }
            assertTrue(
                "$onde dia $dayNum com altura abaixo de 48dp (${day.boundsInRoot.height}, min=$minTouchPx)",
                day.boundsInRoot.height >= minTouchPx,
            )
            assertTrue(
                "$onde dia $dayNum não deve duplicar Text na árvore mesclada",
                day.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            val dayUnmergedText = dlgUnmerged.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == dayNum.toString() &&
                    node.boundsInRoot.center.let { c ->
                        c.x in day.boundsInRoot.left..day.boundsInRoot.right &&
                            c.y in day.boundsInRoot.top..day.boundsInRoot.bottom
                    }
            } ?: error("$onde: texto sem mesclar do dia $dayNum não encontrado dentro de ${day.boundsInRoot}")
            assertTextoInteiro(dayUnmergedText, "$onde dia $dayNum")
        }
    }

    private fun screenBounds(activity: ComponentActivity): Rect {
        val dm = activity.resources.displayMetrics
        return Rect(0f, 0f, dm.widthPixels.toFloat(), dm.heightPixels.toFloat())
    }

    private fun hostWithScale(
        fontScale: Float,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ): org.robolectric.android.controller.ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            val baseDensity = LocalDensity.current
            val scaledConfig = Configuration(LocalConfiguration.current).apply { this.fontScale = fontScale }
            CompositionLocalProvider(
                LocalConfiguration provides scaledConfig,
                LocalDensity provides Density(baseDensity.density, fontScale),
            ) {
                BarberTheme {
                    Box(modifier = Modifier.fillMaxSize()) {
                        content()
                    }
                }
            }
        }
        return controller
    }

    private fun scrollHostUntilButtonVisible(decorView: android.view.View, label: String): SemanticsNode {
        for (i in 0 until 40) {
            val root = mergedRoot(decorView)
            val maxBottom = root.boundsInRoot.bottom
            val button = findButtonOrNull(root, label)
            if (button != null) {
                val b = button.boundsInRoot
                if (b.height > 0f && b.top >= 0f && b.bottom <= maxBottom + 1f) {
                    return button
                }
            }
            val scrollable = findVerticalScrollableOrNull(root) ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(160f, remaining)))
            settleView(decorView)
        }
        return findButton(mergedRoot(decorView), label)
    }

    private fun openOutraDataInNovoAgendamento(activity: ShellTestActivity) {
        val mainBounds = roots(activity).first().boundsInRoot
        for (i in 0 until 25) {
            val row = findHorizontalScrollableOrNull(roots(activity).first())
            if (row != null && row.boundsInRoot.top >= 0f && row.boundsInRoot.bottom <= mainBounds.bottom + 1f) {
                break
            }
            val root = roots(activity).first()
            val scrollable = findVerticalScrollableOrNull(root) ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(140f, remaining)))
            repeat(4) { settle() }
        }
        for (i in 0 until 20) {
            val outraData = findButtonOrNull(roots(activity).first(), "Outra data")
            if (outraData != null) {
                val b = outraData.boundsInRoot
                if (b.width > 0f && b.left >= 0f && b.right <= mainBounds.right + 1f) break
            }
            val row = findHorizontalScrollableOrNull(roots(activity).first()) ?: break
            val axis = row.config[SemanticsProperties.HorizontalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) break
            if (!row.config[SemanticsActions.ScrollBy].action!!.invoke(360f, 0f)) break
            repeat(3) { settle() }
        }
        activity.click("Outra data")
        activity.shows("Selecione a data", "Selecionar", "Cancelar")
    }

    @Test
    fun `AgendaDatePickerDialog in NovoAgendamento fits inside w320dp-h640dp at 1_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Andre Lima", "34994440001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", marchMonday.dayOfWeek.value, 9 * 60, 18 * 60))
            }
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = marchMonday.toString())))
            activity.shows("Novo agendamento")
            openOutraDataInNovoAgendamento(activity)

            val density = activity.resources.displayMetrics.density
            val mainBounds = roots(activity).first().boundsInRoot
            assertCompactDialogCabendo(mainBounds, density, "AgendaDatePicker w320 1.0x", requireAllDaysVerticallyVisible = true)

            val day31 = awaitDayNode(activity.window.decorView, 31, 2031)
            check(day31.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(activity.window.decorView)
            activity.shows("31/03/2031")
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            activity.showsInDescription("segunda-feira, 31 de março")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `AgendaDatePickerDialog fits inside w320dp-h640dp at fontScale 2_0x`() {
        var picked: LocalDate? = null
        val localController = hostWithScale(2.0f) {
            AgendaDatePickerDialog(
                initialDate = marchMonday,
                minDate = marchMonday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }
        try {
            val decor = localController.get().window.decorView
            settleView(decor)
            val density = localController.get().resources.displayMetrics.density
            val mainBounds = screenBounds(localController.get())
            assertCompactDialogCabendo(mainBounds, density, "AgendaDatePicker w320 2.0x", requireAllDaysVerticallyVisible = false)

            val day31 = scrollDialogToDay(decor, 31, 2031, "AgendaDatePicker w320 2.0x")
            check(day31.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(findButton(mergedRoot(dialogDecorView()), "Selecionar").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertEquals(LocalDate.of(2031, 3, 31), picked)
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test
    fun `ScheduleDate in TeamSchedulePanel fits inside w320dp-h640dp at 1_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Equipe", "Ricardo Gomes")
            val decor = activity.window.decorView
            check(scrollHostUntilButtonVisible(decor, "Ricardo Gomes").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(scrollHostUntilButtonVisible(decor, "Folgas e bloqueios").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(scrollHostUntilButtonVisible(decor, "Data: 03/03/2031").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            activity.shows("Selecione a data", "Selecionar", "Cancelar")

            val density = activity.resources.displayMetrics.density
            val mainBounds = roots(activity).first().boundsInRoot
            assertCompactDialogCabendo(mainBounds, density, "ScheduleDate w320 1.0x", requireAllDaysVerticallyVisible = true)

            val day31 = awaitDayNode(decor, 31, 2031)
            check(day31.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            activity.shows("Data: 31/03/2031")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `ScheduleDate in TeamSchedulePanel fits inside w320dp-h640dp at fontScale 2_0x and disables past days`() {
        agendaNowEpochMs = { fakeNow }
        val professional = ProfessionalEntity("p1", "Ricardo Gomes")
        runBlocking {
            db.dao().saveProfessional(professional)
        }
        val localController = hostWithScale(2.0f) {
            ScreenColumn {
                TeamSchedulePanel(
                    db = db,
                    professionals = listOf(professional),
                    zone = zone,
                    busy = false,
                    execute = {},
                )
            }
        }
        try {
            val decor = localController.get().window.decorView
            settleView(decor)
            check(scrollHostUntilButtonVisible(decor, "Folgas e bloqueios").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(scrollHostUntilButtonVisible(decor, "Data: 03/03/2031").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)

            val density = localController.get().resources.displayMetrics.density
            val mainBounds = screenBounds(localController.get())
            assertCompactDialogCabendo(mainBounds, density, "ScheduleDate w320 2.0x", requireAllDaysVerticallyVisible = false)

            val pastDay2 = awaitDayNode(decor, 2, 2031)
            assertTrue("dia 02/03/2031 precisa estar desabilitado", pastDay2.config.contains(SemanticsProperties.Disabled))
            pastDay2.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settleView(decor)
            assertTrue(
                "forcar clique em dia passado nao deve trocar a data selecionada",
                rootTexts(mergedRoot(dialogDecorView())).contains("03/03/2031"),
            )
            check(findButton(mergedRoot(dialogDecorView()), "Cancelar").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test
    fun `compact picker navigates previous month when minDate is null and blocks forced past date`() {
        var dismissed = false
        var picked: LocalDate? = null
        val minDateState = mutableStateOf<LocalDate?>(null)
        val localController = hostWithScale(1.0f) {
            AgendaDatePickerDialog(
                initialDate = marchMonday,
                minDate = minDateState.value,
                onDismiss = { dismissed = true },
                onSelect = { picked = it },
            )
        }
        try {
            val decor = localController.get().window.decorView
            settleView(decor)

            val prev = findByContentDescription(mergedRoot(dialogDecorView()), "Mês anterior")
            assertFalse("com minDate null Mes anterior deve ficar habilitado", prev.config.contains(SemanticsProperties.Disabled))
            check(prev.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertTrue("esperava Fevereiro de 2031", rootTexts(mergedRoot(dialogDecorView())).contains("Fevereiro de 2031"))

            val feb15 = awaitDayNode(decor, 15, 2031)
            check(feb15.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(findButton(mergedRoot(dialogDecorView()), "Selecionar").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertEquals(LocalDate.of(2031, 2, 15), picked)

            picked = null
            minDateState.value = LocalDate.of(2031, 3, 10)
            settleView(decor)
            val mar9 = awaitDayNode(decor, 9, 2031)
            assertTrue("dia 09/03/2031 precisa ficar desabilitado", mar9.config.contains(SemanticsProperties.Disabled))
            mar9.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settleView(decor)
            check(findButton(mergedRoot(dialogDecorView()), "Cancelar").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertTrue("Cancelar deve acionar onDismiss", dismissed)
            assertNull("Cancelar nao deve acionar onSelect", picked)
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test
    fun `compact picker advances past selection and preserves future selection across midnight`() {
        var picked: LocalDate? = null
        val minDateState = mutableStateOf(LocalDate.of(2031, 3, 3))
        val localController = hostWithScale(1.0f) {
            AgendaDatePickerDialog(
                initialDate = LocalDate.of(2031, 3, 3),
                minDate = minDateState.value,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }
        try {
            val decor = localController.get().window.decorView
            settleView(decor)
            assertTrue(rootTexts(mergedRoot(dialogDecorView())).contains("03/03/2031"))

            minDateState.value = LocalDate.of(2031, 3, 4)
            settleView(decor)
            assertTrue(
                "apos virada, selecao passada deve avancar para 04/03/2031",
                rootTexts(mergedRoot(dialogDecorView())).contains("04/03/2031"),
            )
            assertTrue(
                "dia 03/03/2031 deve ficar desabilitado apos virada",
                awaitDayNode(decor, 3, 2031).config.contains(SemanticsProperties.Disabled),
            )
            assertFalse(
                "Selecionar deve continuar habilitado",
                findButton(mergedRoot(dialogDecorView()), "Selecionar").config.contains(SemanticsProperties.Disabled),
            )

            val day10 = awaitDayNode(decor, 10, 2031)
            check(day10.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertTrue(rootTexts(mergedRoot(dialogDecorView())).contains("10/03/2031"))

            minDateState.value = LocalDate.of(2031, 3, 5)
            settleView(decor)
            assertTrue(
                "data futura 10/03/2031 precisa ser preservada apos virada",
                rootTexts(mergedRoot(dialogDecorView())).contains("10/03/2031"),
            )
            assertTrue(
                "dia 04/03/2031 precisa ficar desabilitado",
                awaitDayNode(decor, 4, 2031).config.contains(SemanticsProperties.Disabled),
            )
            check(findButton(mergedRoot(dialogDecorView()), "Selecionar").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertEquals(LocalDate.of(2031, 3, 10), picked)
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test
    fun `compact picker disables month arrows at yearRange boundaries`() {
        val initial = mutableStateOf(LocalDate.of(1900, 1, 15))
        val localController = hostWithScale(1.0f) {
            androidx.compose.runtime.key(initial.value) {
                AgendaDatePickerDialog(
                    initialDate = initial.value,
                    onDismiss = {},
                    onSelect = {},
                )
            }
        }
        try {
            val decor = localController.get().window.decorView
            settleView(decor)
            val prevAtMin = findByContentDescription(mergedRoot(dialogDecorView()), "Mês anterior")
            assertTrue("Jan/1900 deve desabilitar Mes anterior", prevAtMin.config.contains(SemanticsProperties.Disabled))

            initial.value = LocalDate.of(2100, 12, 15)
            settleView(decor)
            val nextAt2100 = findByContentDescription(mergedRoot(dialogDecorView()), "Próximo mês")
            assertFalse(
                "Dez/2100 deve manter Proximo mes habilitado",
                nextAt2100.config.contains(SemanticsProperties.Disabled),
            )

            initial.value = AGENDA_MAX_DATE.withDayOfMonth(15)
            settleView(decor)
            val nextAtMax = findByContentDescription(mergedRoot(dialogDecorView()), "Próximo mês")
            assertTrue(
                "Dez/${AGENDA_MAX_DATE.year} deve desabilitar Proximo mes",
                nextAtMax.config.contains(SemanticsProperties.Disabled),
            )
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `AgendaDatePickerDialog at w360dp-h800dp keeps standard Material3 DatePickerDialog`() {
        var picked: LocalDate? = null
        val localController = hostWithScale(1.0f) {
            AgendaDatePickerDialog(
                initialDate = marchMonday,
                minDate = marchMonday,
                onDismiss = {},
                onSelect = { picked = it },
            )
        }
        try {
            val decor = localController.get().window.decorView
            settleView(decor)
            val density = localController.get().resources.displayMetrics.density
            val minTouchPx = 48f * density - 0.5f
            val dlgRoot = mergedRoot(dialogDecorView())
            val dlgBounds = dlgRoot.boundsInRoot
            val mainBounds = screenBounds(localController.get())

            assertNotNull("em 360dp deve manter DatePicker padrao com LazyRow horizontal", findHorizontalScrollableOrNull(dlgRoot))
            assertTrue("dialogo 360dp cabe na tela", dlgBounds.width <= mainBounds.width + 1f)
            assertTrue(
                "'Selecione a data' deve manter Heading",
                findExactText(unmergedRoot(dialogDecorView()), "Selecione a data").config.contains(SemanticsProperties.Heading),
            )
            listOf("Cancelar", "Selecionar").forEach { label ->
                val btn = findButton(dlgRoot, label)
                assertDentroDaJanela(btn.boundsInRoot, dlgBounds, "w360dp botao $label")
                assertTrue(
                    "w360dp botao $label abaixo de 48dp (${btn.boundsInRoot.width}x${btn.boundsInRoot.height})",
                    btn.boundsInRoot.width >= minTouchPx && btn.boundsInRoot.height >= minTouchPx,
                )
            }
            val day31 = awaitDayNode(decor, 31, 2031)
            check(day31.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(findButton(mergedRoot(dialogDecorView()), "Selecionar").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            assertEquals(LocalDate.of(2031, 3, 31), picked)
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `AgendaDatePickerDialog and ScheduleDate in w640dp-h360dp-land keep scroll and buttons inside window`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
            }
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Equipe", "Ricardo Gomes")
            val decor = activity.window.decorView
            val density = activity.resources.displayMetrics.density
            val minTouchPx = 48f * density - 0.5f

            check(scrollHostUntilButtonVisible(decor, "Ricardo Gomes").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(scrollHostUntilButtonVisible(decor, "Folgas e bloqueios").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            check(scrollHostUntilButtonVisible(decor, "Data: 03/03/2031").config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)

            val dlgRoot = mergedRoot(dialogDecorView())
            val dlgBounds = dlgRoot.boundsInRoot
            assertNotNull("paisagem precisa manter rolagem vertical", findVerticalScrollableOrNull(dlgRoot))
            assertTrue(
                "'Selecione a data' deve manter Heading em paisagem",
                findExactText(unmergedRoot(dialogDecorView()), "Selecione a data").config.contains(SemanticsProperties.Heading),
            )
            listOf("Cancelar", "Selecionar").forEach { label ->
                val btn = findButton(dlgRoot, label)
                assertDentroDaJanela(btn.boundsInRoot, dlgBounds, "paisagem botao $label")
                assertTrue(
                    "paisagem botao $label abaixo de 48dp",
                    btn.boundsInRoot.width >= minTouchPx && btn.boundsInRoot.height >= minTouchPx,
                )
            }
            val day31 = scrollDialogToDay(decor, 31, 2031, "ScheduleDate paisagem")
            check(day31.config[SemanticsActions.OnClick].action!!.invoke())
            settleView(decor)
            activity.click("Selecionar")
            activity.doesNotShow("Selecione a data")
            activity.shows("Data: 31/03/2031")

            var pickedDirect: LocalDate? = null
            val directController = hostWithScale(1.0f) {
                AgendaDatePickerDialog(
                    initialDate = marchMonday,
                    minDate = null,
                    onDismiss = {},
                    onSelect = { pickedDirect = it },
                )
            }
            try {
                val directDecor = directController.get().window.decorView
                settleView(directDecor)
                val directRoot = mergedRoot(dialogDecorView())
                val directBounds = directRoot.boundsInRoot
                assertNotNull("paisagem (AgendaDatePickerDialog) precisa manter rolagem vertical", findVerticalScrollableOrNull(directRoot))
                assertTrue(
                    "'Selecione a data' deve manter Heading em AgendaDatePickerDialog paisagem",
                    findExactText(unmergedRoot(dialogDecorView()), "Selecione a data").config.contains(SemanticsProperties.Heading),
                )
                listOf("Cancelar", "Selecionar").forEach { label ->
                    val btn = findButton(directRoot, label)
                    assertDentroDaJanela(btn.boundsInRoot, directBounds, "paisagem AgendaDatePickerDialog botao $label")
                    assertTrue(
                        "paisagem AgendaDatePickerDialog botao $label abaixo de 48dp",
                        btn.boundsInRoot.width >= minTouchPx && btn.boundsInRoot.height >= minTouchPx,
                    )
                }
                val directDay31 = scrollDialogToDay(directDecor, 31, 2031, "AgendaDatePickerDialog paisagem")
                check(directDay31.config[SemanticsActions.OnClick].action!!.invoke())
                settleView(directDecor)
                check(findButton(mergedRoot(dialogDecorView()), "Selecionar").config[SemanticsActions.OnClick].action!!.invoke())
                settleView(directDecor)
                assertEquals(LocalDate.of(2031, 3, 31), pickedDirect)
            } finally {
                runCatching { directController.pause().stop().destroy() }
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
