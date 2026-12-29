package com.barberflow.app.ui

import android.content.res.Configuration
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.barberflow.app.agenda.AgendaAppointmentItem
import com.barberflow.app.agenda.AgendaDatePickerDialog
import com.barberflow.app.agenda.AppointmentCard
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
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
 * Acessibilidade e legibilidade em Agenda e Equipe (lote 0.5.99-agenda-equipe-a11y):
 * - TeamSchedulePanel: contentDescription diferenciador em Editar horário, Remover e Remover bloqueio.
 * - RemarcarSheet e BarbeariaScreen ("Novo profissional"): estiloSemPartirPalavra em headlineSmall.
 * - AppointmentCard, SelectedClientCard, ClientPickerRow e TrocarClienteStep: nome completo sem elipse em fontScale > 1f.
 * - AgendaDatePickerDialog: modo compacto em fontScale >= 1.3f mesmo em w360dp, e "Hoje" derivado do fuso do salão.
 * - AgendaScreen: selectableGroup() em AgendaModeSelector e .clearAndSetSemantics {} em chip.weekdayInitial.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class AgendaEquipeA11y0599Test : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val monday = LocalDate.of(2031, 3, 24)
    private val tuesday = LocalDate.of(2031, 3, 25)
    private val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

    private fun epoch(date: LocalDate, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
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

    private fun ShellTestActivity.scrollMainUntilClickable(label: String): SemanticsNode {
        fun findNode(): SemanticsNode? = roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }
        repeat(30) {
            findNode()?.let { node ->
                val maxBottom = roots(this).first().boundsInRoot.bottom
                if (node.boundsInRoot.height > 0f && node.boundsInRoot.top >= 0f && node.boundsInRoot.bottom <= maxBottom + 1f) {
                    return node
                }
            }
            val scrollable = findVerticalScrollableOrNull(roots(this).first()) ?: return@repeat
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 0.01f) return@repeat
            if (!scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(180f, remaining))) return@repeat
            repeat(3) { settle() }
        }
        return findNode() ?: error("nenhum nó clicável '$label' na tela; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.scrollMainUntilContentDescription(expected: String): SemanticsNode {
        fun findNode(): SemanticsNode? = roots(this).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(expected)
        }
        repeat(30) {
            findNode()?.let { node ->
                val maxBottom = roots(this).first().boundsInRoot.bottom
                if (node.boundsInRoot.height > 0f && node.boundsInRoot.top >= 0f && node.boundsInRoot.bottom <= maxBottom + 1f) {
                    return node
                }
            }
            val scrollable = findVerticalScrollableOrNull(roots(this).first()) ?: return@repeat
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 0.01f) return@repeat
            if (!scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(180f, remaining))) return@repeat
            repeat(3) { settle() }
        }
        return findNode() ?: error("nenhum nó com contentDescription '$expected'; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.scrollTopWindowUntilText(expected: String): SemanticsNode {
        val maxBottom = roots(this).last().boundsInRoot.bottom
        repeat(30) {
            val found = unmergedRoots(this).last().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val scrollable = findVerticalScrollableOrNull(roots(this).last()) ?: return@repeat
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 0.01f) return@repeat
            if (!scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(180f, remaining))) return@repeat
            repeat(3) { settle() }
        }
        return unmergedRoots(this).last().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("texto '$expected' não encontrado na janela de cima; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.scrollMainUntilText(expected: String): SemanticsNode {
        val maxBottom = roots(this).first().boundsInRoot.bottom
        repeat(30) {
            val found = unmergedRoots(this).first().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val scrollable = findVerticalScrollableOrNull(roots(this).first()) ?: return@repeat
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 0.01f) return@repeat
            if (!scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(180f, remaining))) return@repeat
            repeat(3) { settle() }
        }
        return unmergedRoots(this).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("texto '$expected' não encontrado na tela; textos: ${texts(this)}")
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

    private fun assertTextoInteiroSemPartirPalavra(node: SemanticsNode, onde: String): TextLayoutResult {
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
        return layout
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

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun settleHost(decorView: android.view.View) {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            findRoot(decorView)?.measureAndLayoutForTest()
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }.forEach { dlg ->
                findRoot(dlg)?.measureAndLayoutForTest()
            }
        }
    }

    @Test
    fun `TeamSchedulePanel exposes distinct contentDescriptions on repeated Editar horario Remover and Remover bloqueio buttons`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 12 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p1", 2, 14 * 60, 18 * 60))
                db.dao().saveTimeBlock(TimeBlockEntity("tb1", "p1", epoch(monday, 0), epoch(monday.plusDays(1), 0), "Feriado"))
                db.dao().saveTimeBlock(TimeBlockEntity("tb2", "p1", epoch(tuesday, 10), epoch(tuesday, 12), "Médico"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Equipe")
            check(activity.scrollMainUntilClickable("Lucas").config[SemanticsActions.OnClick].action!!.invoke())
            settle()
            activity.shows("Jornada semanal", "09:00–12:00", "14:00–18:00")

            val editMon = activity.scrollMainUntilContentDescription("Editar horário de Segunda-feira, 09:00–12:00")
            val remMon = activity.scrollMainUntilContentDescription("Remover horário de Segunda-feira, 09:00–12:00")
            val editTue = activity.scrollMainUntilContentDescription("Editar horário de Terça-feira, 14:00–18:00")
            val remTue = activity.scrollMainUntilContentDescription("Remover horário de Terça-feira, 14:00–18:00")

            val unmergedTexts: (SemanticsNode) -> List<String> = { merged ->
                unmergedRoots(activity).flatMap { it.walk().toList() }
                    .first { it.id == merged.id }
                    .walk()
                    .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
                    .toList()
            }

            assertTrue(editMon.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
            assertTrue(remMon.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
            assertTrue(editTue.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
            assertTrue(remTue.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
            assertEquals(listOf("Editar horário"), unmergedTexts(editMon))
            assertEquals(listOf("Remover"), unmergedTexts(remMon))
            assertEquals(listOf("Editar horário"), unmergedTexts(editTue))
            assertEquals(listOf("Remover"), unmergedTexts(remTue))

            check(activity.scrollMainUntilClickable("Folgas e bloqueios").config[SemanticsActions.OnClick].action!!.invoke())
            settle()
            activity.shows("24/03/2031", "25/03/2031")

            val remBlock1 = activity.scrollMainUntilContentDescription("Remover bloqueio de 24/03/2031, Dia inteiro")
            val remBlock2 = activity.scrollMainUntilContentDescription("Remover bloqueio de 25/03/2031, 10:00 até 25/03/2031 12:00")
            assertTrue(remBlock1.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
            assertTrue(remBlock2.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
            assertEquals(listOf("Remover bloqueio"), unmergedTexts(remBlock1))
            assertEquals(listOf("Remover bloqueio"), unmergedTexts(remBlock2))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `RemarcarSheet long client name in headlineSmall keeps words whole at w320dp 2_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val longClientName = "Maximiliano Constantinopla Albuquerque"
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveClient(ClientEntity("c1", longClientName, "34993330001"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10), epoch(monday, 10, 30), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription(longClientName)
            activity.clickByDescriptionContaining(longClientName)
            activity.shows("Confirmado", "Remarcar horário")

            val nameNode = activity.scrollTopWindowUntilText(longClientName)
            assertTrue("clientName precisa manter heading", nameNode.config.contains(SemanticsProperties.Heading))
            assertTextoInteiroSemPartirPalavra(nameNode, "RemarcarSheet clientName 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `BarbeariaScreen Novo profissional headlineSmall keeps words whole at w320dp 2_0x`() {
        ShellTestActivity.fontScale = 2.0f
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Equipe")

        val addProButton = activity.scrollMainUntilContentDescription("Adicionar profissional")
        check(addProButton.config[SemanticsActions.OnClick].action!!.invoke())
        settle()
        activity.shows("Novo profissional")

        val titleNode = activity.scrollTopWindowUntilText("Novo profissional")
        assertTrue("título 'Novo profissional' precisa manter heading", titleNode.config.contains(SemanticsProperties.Heading))
        assertTextoInteiroSemPartirPalavra(titleNode, "BarbeariaScreen Novo profissional 320dp 2.0x")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `AppointmentCard shows full long client name without ellipsis when fontScale is above 1_0x`() {
        val longName = "Ana Paula Beatriz Carolina Fernanda Gabriela Helena Isabela Juliana Larissa Mariana Oliveira"
        val item = AgendaAppointmentItem(
            id = "a1",
            date = monday,
            startsAt = LocalTime.of(10, 0),
            endsAt = LocalTime.of(11, 0),
            startsAtEpochMs = epoch(monday, 10),
            endsAtEpochMs = epoch(monday, 11),
            durationMinutes = 60,
            clientName = longName,
            serviceName = "Corte",
            professionalName = "Lucas",
            priceCents = 5_000L,
            isCancelled = false,
            isPast = false,
            isNextUp = true,
            professionalId = "p1",
        )
        // fontScale 1.2f < 1.3f exercita o ramo !stackTrailing em 360dp, mas ainda > 1.0f.
        val localController = hostWithScale(1.2f) {
            Box(modifier = Modifier.padding(16.dp)) {
                AppointmentCard(item = item, enabled = true, onClick = {})
            }
        }
        try {
            val decor = localController.get().window.decorView
            settleHost(decor)
            val unmerged = requireNotNull(findRoot(decor)?.semanticsOwner?.unmergedRootSemanticsNode)
            val textNode = unmerged.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == longName
            } ?: error("nome longo não encontrado em AppointmentCard")
            val layout = assertTextoInteiroSemPartirPalavra(textNode, "AppointmentCard 360dp 1.2x")
            assertTrue("nome longo deveria quebrar em mais de 3 linhas sem truncar (teve ${layout.lineCount})", layout.lineCount > 3)
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test
    fun `NovoAgendamentoScreen SelectedClientCard and ClientPickerRow show full long client name at 2_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val longName = "Ana Paula Beatriz Carolina Fernanda Gabriela Helena Isabela Juliana Larissa Mariana Oliveira"
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
                db.dao().saveClient(ClientEntity("c1", longName, "34993330001"))
            }
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(
                AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())),
            )
            activity.shows("Novo agendamento", longName)

            val pickerTextNode = activity.scrollMainUntilText(longName)
            val pickerLayout = assertTextoInteiroSemPartirPalavra(pickerTextNode, "ClientPickerRow 320dp 2.0x")
            assertTrue("ClientPickerRow deve mostrar > 3 linhas sem reticências (teve ${pickerLayout.lineCount})", pickerLayout.lineCount > 3)

            check(activity.scrollMainUntilClickable(longName).config[SemanticsActions.OnClick].action!!.invoke())
            settle()
            activity.shows("Trocar", longName)

            val selectedTextNode = activity.scrollMainUntilText(longName)
            val selectedLayout = assertTextoInteiroSemPartirPalavra(selectedTextNode, "SelectedClientCard 320dp 2.0x")
            assertTrue("SelectedClientCard deve mostrar > 3 linhas sem reticências (teve ${selectedLayout.lineCount})", selectedLayout.lineCount > 3)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `TrocarClienteStep shows full long client name at 2_0x without ellipsis`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val longName = "Ana Paula Beatriz Carolina Fernanda Gabriela Helena Isabela Juliana Larissa Mariana Oliveira"
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveClient(ClientEntity("c1", longName, "34993330001"))
                db.dao().saveClient(ClientEntity("c2", "Bruno Costa", "34993330002"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10), epoch(monday, 10, 30), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription(longName)
            activity.clickByDescriptionContaining(longName)
            activity.shows("Confirmado", "Trocar cliente")
            activity.click("Trocar cliente")
            activity.shows("ESCOLHA O CLIENTE")

            val node = activity.scrollTopWindowUntilText(longName)
            val layout = assertTextoInteiroSemPartirPalavra(node, "TrocarClienteStep 320dp 2.0x")
            assertTrue("TrocarClienteStep deve mostrar > 3 linhas sem reticências (teve ${layout.lineCount})", layout.lineCount > 3)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `AgendaDatePickerDialog uses CompactDatePickerDialog at w360dp when fontScale is 1_3x`() {
        val localController = hostWithScale(1.3f) {
            AgendaDatePickerDialog(
                initialDate = monday,
                minDate = monday,
                onDismiss = {},
                onSelect = {},
            )
        }
        try {
            val decor = localController.get().window.decorView
            settleHost(decor)
            val dlgDecor = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
            val dlgRoot = requireNotNull(findRoot(dlgDecor)?.semanticsOwner?.rootSemanticsNode)
            val dlgBounds = dlgRoot.boundsInRoot

            assertNull(
                "em w360dp com fontScale 1.3x deve usar CompactDatePickerDialog (sem LazyRow horizontal)",
                findHorizontalScrollableOrNull(dlgRoot),
            )
            listOf("Cancelar", "Selecionar").forEach { label ->
                val btn = dlgRoot.walk().firstOrNull { node ->
                    node.config.contains(SemanticsActions.OnClick) &&
                        node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
                } ?: error("botão '$label' não encontrado")
                assertTrue(
                    "botão '$label' deve caber dentro do diálogo compacto (${btn.boundsInRoot} em $dlgBounds)",
                    btn.boundsInRoot.left >= dlgBounds.left - 1f &&
                        btn.boundsInRoot.right <= dlgBounds.right + 1f &&
                        btn.boundsInRoot.bottom <= dlgBounds.bottom + 1f,
                )
            }
        } finally {
            runCatching { localController.pause().stop().destroy() }
        }
    }

    @Test
    fun `AgendaDatePickerDialog CompactDatePickerDialog derives today from salon zone and injected clock`() {
        // 2031-03-24 23:30 em America/Sao_Paulo = 2031-03-25 02:30 em UTC.
        val spZone = ZoneId.of("America/Sao_Paulo")
        val utcZone = ZoneId.of("UTC")
        val instantMs = LocalDateTime.of(monday, LocalTime.of(23, 30)).atZone(spZone).toInstant().toEpochMilli()
        agendaNowEpochMs = { instantMs }
        try {
            val spController = hostWithScale(1.0f) {
                AgendaDatePickerDialog(
                    initialDate = monday,
                    zone = spZone,
                    onDismiss = {},
                    onSelect = {},
                )
            }
            try {
                val decor = spController.get().window.decorView
                settleHost(decor)
                val dlgDecor = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
                val dlgRoot = requireNotNull(findRoot(dlgDecor)?.semanticsOwner?.rootSemanticsNode)
                val todayDescriptions = dlgRoot.walk()
                    .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().asSequence() }
                    .filter { it.startsWith("Hoje, ") }
                    .toList()
                assertEquals(1, todayDescriptions.size)
                assertTrue("no fuso America/Sao_Paulo Hoje deve ser dia 24; veio $todayDescriptions", "24 de março de 2031" in todayDescriptions.single())
            } finally {
                runCatching { spController.pause().stop().destroy() }
            }

            val utcController = hostWithScale(1.0f) {
                AgendaDatePickerDialog(
                    initialDate = tuesday,
                    zone = utcZone,
                    onDismiss = {},
                    onSelect = {},
                )
            }
            try {
                val decor = utcController.get().window.decorView
                settleHost(decor)
                val dlgDecor = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
                val dlgRoot = requireNotNull(findRoot(dlgDecor)?.semanticsOwner?.rootSemanticsNode)
                val todayDescriptions = dlgRoot.walk()
                    .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().asSequence() }
                    .filter { it.startsWith("Hoje, ") }
                    .toList()
                assertEquals(1, todayDescriptions.size)
                assertTrue("no fuso UTC Hoje deve ser dia 25; veio $todayDescriptions", "25 de março de 2031" in todayDescriptions.single())
            } finally {
                runCatching { utcController.pause().stop().destroy() }
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `AgendaModeSelector exposes selectableGroup and AgendaDayChipCard hides weekdayInitial from TalkBack`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda", "Dia", "Semana")
            activity.showsInDescription("Seg, dia 24")

            val modeGroup = roots(activity).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.SelectableGroup) &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Dia" } } &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Semana" } }
            }
            assertNotNull("AgendaModeSelector precisa expor SelectableGroup", modeGroup)

            val chip24Merged = roots(activity).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { it.startsWith("Seg, dia 24") }
            } ?: error("chip Seg, dia 24 não encontrado")
            val mergedTexts = chip24Merged.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            assertFalse("weekdayInitial 'S' não deve aparecer no TalkBack do chip; textos=$mergedTexts", "S" in mergedTexts)
            assertFalse("dayOfMonth '24' não deve duplicar no TalkBack do chip; textos=$mergedTexts", "24" in mergedTexts)

            val chip24Unmerged = unmergedRoots(activity).first().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it.startsWith("Seg, dia 24") }
            } ?: error("chip Seg, dia 24 unmerged não encontrado")
            val unmergedWeekdayInitial = chip24Unmerged.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "S"
            }
            assertNull("weekdayInitial 'S' deve ter semântica limpa por clearAndSetSemantics", unmergedWeekdayInitial)
            val unmergedDayOfMonth = chip24Unmerged.walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "24"
            }
            assertNotNull("dayOfMonth '24' precisa permanecer na árvore sem mesclar", unmergedDayOfMonth)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
