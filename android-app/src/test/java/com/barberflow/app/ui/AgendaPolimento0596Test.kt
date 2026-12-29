package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Polimento da Agenda e DatePicker de bloqueio (lote 0.5.96-agenda-polimento):
 * - FreeSlotRow em 320dp fontScale 1.45f empilha "+ Agendar" e exibe "Livre até 10:30" completo sem reticências.
 * - LazyColumn da Agenda em 320dp fontScale 2.0f rola até o fim deixando o último item acima do FAB de 2 linhas.
 * - ScheduleDate em TeamSchedulePanel marca "Selecione a data" com SemanticsProperties.Heading.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
class AgendaPolimento0596Test : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val monday = LocalDate.of(2031, 3, 24)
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
            val scrollable = findVerticalScrollableOrNull(roots(this).first()) ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            val ok = scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(180f, remaining)) == true
            if (!ok) break
            repeat(3) { settle() }
        }
        return findUnmergedTextNode(label)
    }

    private fun ShellTestActivity.scrollUntilClickableVisible(label: String): SemanticsNode {
        for (i in 0 until 25) {
            val root = roots(this).first()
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
            val ok = scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(160f, remaining)) == true
            if (!ok) break
            repeat(3) { settle() }
        }
        return findClickableOrNull(label, roots(this).first())
            ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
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

    @Test
    fun `FreeSlotRow at 320dp fontScale 1_45f shows full Livre ate 10_30 without ellipsis`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 11 * 60))
                db.dao().saveClient(ClientEntity("c1", "João Marcelo", "34993330001"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10, 30), epoch(monday, 11, 0), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 1.45f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("João Marcelo")

            val freeLabel = activity.scrollUntilVisible("Livre até 10:30")
            confereInteiro(freeLabel, "FreeSlotRow 320dp 1.45x")

            val agendarLabel = activity.scrollUntilVisible("+ Agendar")
            confereInteiro(agendarLabel, "FreeSlotRow + Agendar 320dp 1.45x")
            assertTrue(
                "esperava descrição '09:00, livre até 10:30, agendar' na Agenda",
                roots(activity).first().walk().any { node ->
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .any { it == "09:00, livre até 10:30, agendar" }
                },
            )
            assertTrue(
                "em 320dp 1.45x '+ Agendar' deve empilhar abaixo de 'Livre até 10:30' (free=${freeLabel.boundsInRoot}, agendar=${agendarLabel.boundsInRoot})",
                agendarLabel.boundsInRoot.top >= freeLabel.boundsInRoot.bottom - 1f,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `AgendaScreen LazyColumn last item scrolls above two line NovoAgendamentoFab at 320dp fontScale 2_0f`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                listOf(
                    "Cliente 1",
                    "Cliente 2",
                    "Cliente 3",
                    "Cliente 4",
                    "Cliente 5",
                    "Cliente 6",
                    "Cliente 7",
                    "Último Cliente",
                ).forEachIndexed { index, name ->
                    val clientId = "c${index + 1}"
                    val start = epoch(monday, 9 + index, 0)
                    val end = epoch(monday, 9 + index, 30)
                    db.dao().saveClient(ClientEntity(clientId, name, "3499123456$index"))
                    db.dao().insertAppointment(
                        AppointmentEntity("a${index + 1}", clientId, "p1", "s1", start, end, "CONFIRMED"),
                    )
                }
            }
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Cliente 1")

            for (i in 0 until 30) {
                val scrollable = findVerticalScrollableOrNull(roots(activity).first()) ?: break
                val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
                val remaining = axis.maxValue() - axis.value()
                if (remaining <= 1f) break
                val ok = scrollable.config[SemanticsActions.ScrollBy].action?.invoke(0f, minOf(300f, remaining)) == true
                if (!ok) break
                repeat(3) { settle() }
            }

            val root = roots(activity).first()
            val lastCard = root.walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Último Cliente" } }
            } ?: error("último card de agendamento não encontrado; textos: ${texts(activity)}")
            val fab = root.walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Novo agendamento" } }
            } ?: error("FAB Novo agendamento não encontrado; textos: ${texts(activity)}")

            val cardBounds = lastCard.boundsInRoot
            val fabBounds = fab.boundsInRoot
            assertTrue("último item precisa ficar visível; bounds=$cardBounds", cardBounds.height > 0f)
            assertTrue("FAB precisa ficar visível; bounds=$fabBounds", fabBounds.height > 0f)
            assertTrue(
                "último item ($cardBounds) não pode ficar sob o FAB ($fabBounds)",
                cardBounds.bottom <= fabBounds.top + 0.5f,
            )

            val listBounds = findVerticalScrollableOrNull(root)!!.boundsInRoot
            val density = activity.resources.displayMetrics.density
            val bottomClearanceDp = (listBounds.bottom - cardBounds.bottom) / density
            assertTrue(
                "folga inferior do LazyColumn (${bottomClearanceDp}dp) precisa comportar FAB de 2 linhas em 320dp @ 2.0x (list=$listBounds, card=$cardBounds)",
                bottomClearanceDp >= 119.5f,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `ScheduleDate in TeamSchedulePanel marks Selecione a data with SemanticsProperties Heading`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Ricardo Gomes"))
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
            activity.shows("Equipe", "Ricardo Gomes")
            activity.scrollUntilClickableVisible("Ricardo Gomes")
            activity.click("Ricardo Gomes")
            activity.shows("Jornada semanal")

            activity.scrollUntilClickableVisible("Folgas e bloqueios")
            activity.click("Folgas e bloqueios")
            activity.scrollUntilClickableVisible("Data: 24/03/2031")
            activity.click("Data: 24/03/2031")
            activity.shows("Selecione a data", "Selecionar", "Cancelar")

            val titleNode = activity.findUnmergedTextNode("Selecione a data", onlyTopWindow = true)
            assertTrue(
                "'Selecione a data' em ScheduleDate precisa ter SemanticsProperties.Heading",
                titleNode.config.contains(SemanticsProperties.Heading),
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
