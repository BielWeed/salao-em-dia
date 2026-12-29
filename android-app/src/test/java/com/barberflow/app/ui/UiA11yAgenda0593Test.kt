package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.Role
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
class UiA11yAgenda0593Test : ShellHarness() {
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

    private fun ShellTestActivity.findUnmergedTextInTopWindow(expected: String): SemanticsNode =
        unmergedRoots(this).last().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("texto '$expected' não encontrado na janela de cima; textos: ${texts(this)}")

    private fun ShellTestActivity.scrollTopWindowUntilVisible(label: String): SemanticsNode {
        val maxBottom = roots(this).last().boundsInRoot.bottom
        repeat(25) {
            val found = unmergedRoots(this).last().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == label
            }
            if (found != null) {
                val bounds = found.boundsInRoot
                if (bounds.height > 0f && bounds.top >= 0f && bounds.bottom <= maxBottom + 1f) {
                    return found
                }
            }
            val scrollable = roots(this).last().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: return@repeat
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) return@repeat
            val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 180f)
            if (!ok) return@repeat
            repeat(3) { settle() }
        }
        return findUnmergedTextInTopWindow(label)
    }

    private fun ShellTestActivity.findDayChip(prefix: String): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it == prefix || it.startsWith("$prefix, ") }
        } ?: error("chip de dia '$prefix' não encontrado na tela")

    private fun ShellTestActivity.dayStripHorizontalScrollables(): List<SemanticsNode> {
        fun SemanticsNode.containsMondayChip(): Boolean = walk().any { child ->
            child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it == "Seg, dia 24" || it.startsWith("Seg, dia 24, ") }
        }
        return roots(this).first().walk()
            .filter { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy) &&
                    node.containsMondayChip()
            }
            .toList()
    }

    private fun ShellTestActivity.scrollDayStripToChip(prefix: String): SemanticsNode {
        val strip = dayStripHorizontalScrollables().lastOrNull()
        assertNotNull("esperava faixa de dias rolável horizontalmente", strip)
        val stripBounds = strip!!.boundsInRoot
        repeat(15) {
            val chip = findDayChip(prefix)
            val bounds = chip.boundsInRoot
            if (bounds.width >= chip.size.width - 1f && bounds.left >= stripBounds.left - 1f && bounds.right <= stripBounds.right + 1f) {
                return chip
            }
            val currentStrip = dayStripHorizontalScrollables().last()
            val axis = currentStrip.config[SemanticsProperties.HorizontalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) return@repeat
            val ok = currentStrip.config[SemanticsActions.ScrollBy].action!!.invoke(minOf(140f, remaining), 0f)
            if (!ok) return@repeat
            repeat(3) { settle() }
        }
        return findDayChip(prefix)
    }

    private fun ShellTestActivity.scrollMainUntilClickable(label: String): SemanticsNode {
        fun findNode(): SemanticsNode? = roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }
        repeat(25) {
            findNode()?.let { return it }
            val scrollable = roots(this).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: return@repeat
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) return@repeat
            val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 180f)
            if (!ok) return@repeat
            repeat(3) { settle() }
        }
        return findNode() ?: error("nenhum nó clicável '$label' na tela; tem: ${texts(this)}")
    }

    private fun ShellTestActivity.scrollHorizontalRowUntilClickable(label: String): SemanticsNode {
        fun findNode(): SemanticsNode? = roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }
        repeat(20) {
            findNode()?.let { return it }
            val row = roots(this).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsProperties.HorizontalScrollAxisRange) &&
                    node.config.contains(SemanticsActions.ScrollBy)
            } ?: return@repeat
            val axis = row.config[SemanticsProperties.HorizontalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) return@repeat
            val ok = row.config[SemanticsActions.ScrollBy].action!!.invoke(minOf(400f, remaining), 0f)
            if (!ok) return@repeat
            repeat(3) { settle() }
        }
        return findNode() ?: error("nenhum nó clicável '$label' na faixa horizontal; tem: ${texts(this)}")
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
    fun `TrocarCliente hides decorative initials from TalkBack and keeps long client name intact at 320dp 2_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val currentName = "Ana Beatriz de Oliveira Lima"
            val otherName = "Carlos Eduardo da Silva"
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveClient(ClientEntity("c1", currentName, "34993330001"))
                db.dao().saveClient(ClientEntity("c2", otherName, "34993330002"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10), epoch(monday, 10, 30), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription(currentName)
            activity.clickByDescriptionContaining(currentName)
            activity.shows("Confirmado", "Trocar cliente")
            activity.click("Trocar cliente")
            activity.shows("ESCOLHA O CLIENTE")

            val currentTextNode = activity.scrollTopWindowUntilVisible(currentName)
            confereInteiro(currentTextNode, "TrocarCliente nome atual 320dp 2.0x")
            val currentRow = roots(activity).last().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == currentName }
            }
            assertNotNull("esperava linha clicável do cliente atual", currentRow)
            val currentRowTexts = currentRow!!.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            assertFalse("iniciais decorativas 'AB' não devem aparecer no TalkBack; textos=$currentRowTexts", "AB" in currentRowTexts)
            val currentRowDescs = currentRow.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            assertFalse("iniciais decorativas 'AB' não devem aparecer na descrição; descs=$currentRowDescs", "AB" in currentRowDescs)

            val otherTextNode = activity.scrollTopWindowUntilVisible(otherName)
            confereInteiro(otherTextNode, "TrocarCliente outro cliente 320dp 2.0x")
            val otherRow = roots(activity).last().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == otherName }
            }
            assertNotNull("esperava linha clicável do outro cliente", otherRow)
            val otherRowTexts = otherRow!!.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            assertFalse("iniciais decorativas 'CE' não devem aparecer no TalkBack; textos=$otherRowTexts", "CE" in otherRowTexts)
            val otherRowDescs = otherRow.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            assertFalse("iniciais decorativas 'CE' não devem aparecer na descrição; descs=$otherRowDescs", "CE" in otherRowDescs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `RemarcarSheet summary keeps long client name and date time intact at 320dp 2_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val clientName = "Ana Beatriz de Oliveira Lima"
            val expectedDateTime = "Amanhã, 25 de mar · 10:00 às 10:30"
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveClient(ClientEntity("c1", clientName, "34993330001"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(tuesday, 10), epoch(tuesday, 10, 30), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Seg, dia 24")
            val chip25 = activity.scrollDayStripToChip("Ter, dia 25")
            check(chip25.config[SemanticsActions.OnClick].action!!.invoke()) { "chip dia 25 recusou o toque" }
            settle()

            activity.showsInDescription(clientName)
            activity.clickByDescriptionContaining(clientName)
            activity.shows("Confirmado", "Remarcar horário")

            confereInteiro(activity.scrollTopWindowUntilVisible(clientName), "RemarcarSheet clientName 320dp 2.0x")
            confereInteiro(activity.scrollTopWindowUntilVisible(expectedDateTime), "RemarcarSheet data/hora 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `AgendaScreen and AppointmentCard Surface onClick expose Role Button`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveClient(ClientEntity("c1", "Maria", "34993330001"))
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10), epoch(monday, 10, 30), "CONFIRMED"),
                )
            }

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Maria")

            val otherDateButton = roots(activity).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                        .contains("Escolher outra data")
            }
            assertNotNull("esperava botão 'Escolher outra data' na Agenda", otherDateButton)
            assertEquals(Role.Button, otherDateButton!!.config.getOrNull(SemanticsProperties.Role))

            val appointmentCard = roots(activity).first().walk().firstOrNull { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { "Maria" in it }
            }
            assertNotNull("esperava AppointmentCard clicável de Maria", appointmentCard)
            assertEquals(Role.Button, appointmentCard!!.config.getOrNull(SemanticsProperties.Role))
            assertTrue(
                "AppointmentCard ativo não deve duplicar Text na árvore mesclada",
                appointmentCard.config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
            )
            val cardDesc = appointmentCard.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
            assertTrue("AppointmentCard precisa manter horário na descrição; veio: $cardDesc", "10:00" in cardDesc)
            assertTrue("AppointmentCard precisa manter nome na descrição; veio: $cardDesc", "Maria" in cardDesc)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    fun `NovoAgendamento Surface onClick controls expose Role Button for outra data time slot and encaixe`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            val activity = launch(
                AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString(), time = "14:45")),
            )
            activity.shows("09:00", "14:45 · encaixe")

            val outraDataButton = activity.scrollHorizontalRowUntilClickable("Outra data")
            assertEquals(Role.Button, outraDataButton.config.getOrNull(SemanticsProperties.Role))

            val timeSlotButton = activity.scrollMainUntilClickable("09:00")
            assertEquals(Role.Button, timeSlotButton.config.getOrNull(SemanticsProperties.Role))

            val encaixeChip = activity.scrollMainUntilClickable("14:45 · encaixe")
            assertEquals(Role.Button, encaixeChip.config.getOrNull(SemanticsProperties.Role))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
