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
import kotlin.math.abs

/**
 * Item 8 na aba Agenda (AgendaScreen + AppointmentCard):
 * - Faixa de 7 dias com números de 2 dígitos ("24".."30") não corta em 320–360 dp com fontScale 1.3x e 2.0x.
 * - AppointmentCard ativo (120 min) e cancelado preserva o nome do cliente inteiro sem virar "J…".
 * - Em 360 dp e 1.0x, cada chip de dia preserva alvo >= 48 dp com rolagem horizontal na faixa e o selo/duração continua ao lado do nome.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
class AgendaTelaCortadaTest : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    // 2031-03-24 é segunda-feira: toda a semana tem 2 dígitos (24..30).
    private val monday = LocalDate.of(2031, 3, 24)
    private val friday = LocalDate.of(2031, 3, 28)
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

    private fun ShellTestActivity.findUnmergedTextNode(expected: String): SemanticsNode =
        unmergedRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("nenhum nó de texto exato '$expected'; textos: ${texts(this)}")

    private fun ShellTestActivity.findUnmergedTextInside(expected: String, chip: SemanticsNode): SemanticsNode {
        val box = chip.boundsInRoot
        return unmergedRoots(this).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected &&
                node.boundsInRoot.center.let { it.x in box.left..box.right && it.y in box.top..box.bottom }
        } ?: error("texto '$expected' não encontrado dentro do chip $box")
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
        for (i in 0 until 15) {
            val chip = findDayChip(prefix)
            val bounds = chip.boundsInRoot
            // boundsInRoot já vem recortado pela faixa: só está inteiro à vista quem não perdeu largura.
            if (bounds.width >= chip.size.width - 1f && bounds.left >= stripBounds.left - 1f && bounds.right <= stripBounds.right + 1f) {
                return chip
            }
            val currentStrip = dayStripHorizontalScrollables().last()
            val axis = currentStrip.config[SemanticsProperties.HorizontalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) break
            val ok = currentStrip.config[SemanticsActions.ScrollBy].action!!.invoke(minOf(140f, remaining), 0f)
            if (!ok) break
            repeat(3) { settle() }
        }
        return findDayChip(prefix)
    }

    private fun ShellTestActivity.findVerticalScrollable(): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.scrollToTop() {
        repeat(20) {
            val scrollable = findVerticalScrollable()
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            if (axis.value() <= 0.01f) return
            val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, -300f)
            if (!ok) return
            repeat(3) { settle() }
        }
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
            val scrollable = findVerticalScrollable()
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) break
            val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 180f)
            if (!ok) break
            repeat(3) { settle() }
        }
        return findUnmergedTextNode(label)
    }

    private fun ShellTestActivity.scrollTopWindowUntilVisible(label: String): SemanticsNode {
        val maxBottom = roots(this).last().boundsInRoot.bottom
        for (i in 0 until 25) {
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
            } ?: break
            val axis = scrollable.config[SemanticsProperties.VerticalScrollAxisRange]
            if (axis.maxValue() - axis.value() <= 0.01f) break
            val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 180f)
            if (!ok) break
            repeat(3) { settle() }
        }
        return findUnmergedTextNode(label)
    }

    private fun ShellTestActivity.findClickableInTopWindow(label: String): SemanticsNode =
        roots(this).last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na janela de cima; textos: ${texts(this)}")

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

    private fun seedWeek() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
            db.dao().saveService(ServiceEntity("s1", "Corte completo", 120, 9_500L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            db.dao().saveService(ServiceEntity("s2", "Barba", 60, 4_500L))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s2")) // Salão: profissional só atende o que está marcado.
            db.dao().saveClient(ClientEntity("c1", "João Marcelo", "34993330001"))
            db.dao().saveClient(ClientEntity("c2", "Mariana Alves", "34993330002"))
            db.dao().saveClient(ClientEntity("c3", "Daniela Pires", "34993330003"))
            db.dao().insertAppointment(
                AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10), epoch(monday, 12), "CONFIRMED"),
            )
            db.dao().insertAppointment(
                AppointmentEntity("a2", "c2", "p1", "s2", epoch(monday, 14), epoch(monday, 15), "CANCELLED"),
            )
            db.dao().insertAppointment(
                AppointmentEntity("a3", "c3", "p1", "s2", epoch(friday, 11), epoch(friday, 12), "CONFIRMED"),
            )
        }
    }

    @Test
    fun `item 8 at fontScale 2_0x on 320dp shows full two digit day chips and full client names and clicks work`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Seg, dia 24")

            val density = activity.resources.displayMetrics.density
            val chip24 = activity.findDayChip("Seg, dia 24")
            assertTrue("chip 24 precisa ter largura >= 48dp; veio ${chip24.size.width / density}dp", chip24.size.width / density >= 47.5f)
            confereInteiro(activity.findUnmergedTextInside("24", chip24), "chip dia 24 em 320dp 2.0x")

            val chip28 = activity.scrollDayStripToChip("Sex, dia 28")
            assertTrue("chip 28 precisa ter largura >= 48dp; veio ${chip28.size.width / density}dp", chip28.size.width / density >= 47.5f)
            confereInteiro(activity.findUnmergedTextInside("28", chip28), "chip dia 28 em 320dp 2.0x")

            confereInteiro(activity.scrollUntilVisible("10:00"), "hora 10:00 em 320dp 2.0x")
            confereInteiro(activity.scrollUntilVisible("João Marcelo"), "nome ativo 120 min em 320dp 2.0x")
            confereInteiro(activity.scrollUntilVisible("120 min"), "duração 120 min em 320dp 2.0x")

            confereInteiro(activity.scrollUntilVisible("14:00"), "hora 14:00 cancelado em 320dp 2.0x")
            confereInteiro(activity.scrollUntilVisible("Mariana Alves"), "nome cancelado em 320dp 2.0x")
            confereInteiro(activity.scrollUntilVisible("Cancelado"), "selo Cancelado em 320dp 2.0x")

            activity.scrollToTop()
            val chip28ParaClicar = activity.scrollDayStripToChip("Sex, dia 28")
            check(chip28ParaClicar.config[SemanticsActions.OnClick].action!!.invoke()) { "chip dia 28 recusou o toque" }
            settle()

            activity.showsInDescription("Daniela Pires")
            confereInteiro(activity.scrollUntilVisible("Daniela Pires"), "nome no dia 28 em 320dp 2.0x")
            activity.clickByDescriptionContaining("Daniela Pires")
            activity.shows("Remarcar horário", "Trocar cliente")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `opening the agenda on a friday shows the selected day chip without scrolling the strip`() {
        agendaNowEpochMs = { epoch(friday, 8) }
        try {
            seedWeek()
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Sex, dia 28")
            repeat(3) { settle() }

            val faixa = activity.dayStripHorizontalScrollables().last().boundsInRoot
            val chip = activity.findDayChip("Sex, dia 28")
            // boundsInRoot já vem recortado pela faixa: inteiro à vista = largura recortada igual à largura real.
            assertTrue(
                "sexta escolhida fora da vista: ${chip.boundsInRoot} em $faixa, largura ${chip.size.width}",
                chip.boundsInRoot.width >= chip.size.width - 1f,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `item 8 at fontScale 1_3x on 320dp shows full day chips and cancelled client name`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            ShellTestActivity.fontScale = 1.3f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Seg, dia 24")

            val chip28 = activity.scrollDayStripToChip("Sex, dia 28")
            confereInteiro(activity.findUnmergedTextInside("28", chip28), "chip dia 28 em 320dp 1.3x")
            confereInteiro(activity.scrollUntilVisible("João Marcelo"), "nome ativo em 320dp 1.3x")
            confereInteiro(activity.scrollUntilVisible("Mariana Alves"), "nome cancelado em 320dp 1.3x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `item 8 at fontScale 2_0x on 360dp keeps day 28 and cancelled client name whole`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda")
            activity.showsInDescription("Seg, dia 24")

            val chip28 = activity.scrollDayStripToChip("Sex, dia 28")
            confereInteiro(activity.findUnmergedTextInside("28", chip28), "chip dia 28 em 360dp 2.0x")
            confereInteiro(activity.scrollUntilVisible("Mariana Alves"), "nome cancelado em 360dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `item 8 at fontScale 1_0x on 360dp keeps 48dp touch target on day chips with strip scroll and trailing beside name`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda", "Mariana Alves", "Cancelado")
            activity.showsInDescription("João Marcelo")

            // HorizontalPager das semanas + rolagem interna da faixa de dias para manter >= 48dp por chip.
            assertEquals(2, activity.dayStripHorizontalScrollables().size)
            val chip28 = activity.scrollDayStripToChip("Sex, dia 28")
            val density = activity.resources.displayMetrics.density
            assertTrue(
                "chip de dia precisa manter >= 48dp em 360dp 1.0x (largura=${chip28.size.width / density}dp)",
                chip28.size.width / density >= 47.5f,
            )
            confereInteiro(activity.findUnmergedTextInside("28", chip28), "chip dia 28 em 360dp 1.0x")

            val nomeAtivo = activity.findUnmergedTextNode("João Marcelo").boundsInRoot
            val duracao = activity.findUnmergedTextNode("120 min").boundsInRoot
            assertTrue("em 360dp/1.0x duração segue ao lado do nome", duracao.left >= nomeAtivo.right - 1f && abs(duracao.center.y - nomeAtivo.center.y) < 32f)

            val nomeCancelado = activity.findUnmergedTextNode("Mariana Alves").boundsInRoot
            val cancelado = activity.findUnmergedTextNode("Cancelado").boundsInRoot
            assertTrue("em 360dp/1.0x selo Cancelado segue ao lado do nome", cancelado.left >= nomeCancelado.right - 1f)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `empty week message stays whole at fontScale 2_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Semana")
            activity.click("Semana")
            val aviso = "Nenhum agendamento nesta semana."
            confereInteiro(activity.scrollUntilVisible(aviso), "semana vazia 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `reschedule empty time slot box stays whole at fontScale 2_0x on 360dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Camila Duarte", "34991110001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().insertAppointment(
                    AppointmentEntity("a1", "c1", "p1", "s1", epoch(monday, 10), epoch(monday, 10, 30), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Camila Duarte")
            activity.scrollUntilVisible("Camila Duarte")
            activity.clickByDescriptionContaining("Camila Duarte")
            activity.shows("Remarcar horário")
            activity.click("Remarcar horário")
            val aviso = "Sem horários livres neste dia. Escolha outra data."
            activity.shows(aviso)
            confereInteiro(activity.findUnmergedTextNode(aviso), "remarcar sem horários em 360dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `remarcar sheet keeps Cancelar agendamento phone and reschedule subtitle whole at 2_0x on 320dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.scrollUntilVisible("João Marcelo")
            activity.clickByDescriptionContaining("João Marcelo")
            activity.shows("Confirmado", "(34) 99333-0001", "Cancelar agendamento")

            val density = activity.resources.displayMetrics.density
            confereInteiro(activity.scrollTopWindowUntilVisible("(34) 99333-0001"), "telefone na folha 320dp 2.0x")
            confereInteiro(activity.scrollTopWindowUntilVisible("Cancelar agendamento"), "botão Cancelar agendamento 320dp 2.0x")
            val cancelarBtn = activity.findClickableInTopWindow("Cancelar agendamento")
            assertTrue("Cancelar agendamento >= 48dp", cancelarBtn.size.height / density >= 47.5f)

            activity.click("Remarcar horário")
            val subtitulo = "João Marcelo · Corte completo · Lucas"
            val marcado = "Marcado para Hoje, 24 de mar às 10:00"
            activity.shows(subtitulo, marcado)
            confereInteiro(activity.findUnmergedTextNode(subtitulo), "subtítulo Remarcar 320dp 2.0x")
            confereInteiro(activity.findUnmergedTextNode(marcado), "horário original Remarcar 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `remarcar sheet keeps Cancelar agendamento and reschedule subtitle whole at 1_5x and 2_0x on 360dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            val subtitulo = "João Marcelo · Corte completo · Lucas"
            for (escala in listOf(1.5f, 2.0f)) {
                ShellTestActivity.fontScale = escala
                val activity = if (controller == null) {
                    launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
                } else {
                    relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
                }
                activity.scrollUntilVisible("João Marcelo")
                activity.clickByDescriptionContaining("João Marcelo")
                activity.shows("Confirmado", "(34) 99333-0001", "Cancelar agendamento")

                confereInteiro(activity.scrollTopWindowUntilVisible("(34) 99333-0001"), "telefone 360dp ${escala}x")
                confereInteiro(activity.scrollTopWindowUntilVisible("Cancelar agendamento"), "Cancelar agendamento 360dp ${escala}x")

                activity.click("Remarcar horário")
                activity.shows(subtitulo)
                confereInteiro(activity.findUnmergedTextNode(subtitulo), "subtítulo Remarcar 360dp ${escala}x")
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `back to today row and week range label stay whole at 2_0x on 320dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            ShellTestActivity.fontScale = 2.0f

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda", "Semana")
            activity.click("Semana")
            val faixaSemana = "Semana de 24 a 30 de mar"
            activity.shows(faixaSemana)
            confereInteiro(activity.scrollUntilVisible(faixaSemana), "faixa de semana em hoje 320dp 2.0x")

            activity.scrollToTop()
            val chip25 = activity.scrollDayStripToChip("Ter, dia 25")
            check(chip25.config[SemanticsActions.OnClick].action!!.invoke()) { "chip dia 25 recusou o toque" }
            settle()

            activity.shows(faixaSemana, "Ir para hoje")
            val density = activity.resources.displayMetrics.density
            val irParaHojeSemana = activity.scrollUntilVisible("Ir para hoje")
            val labelSemana = activity.findUnmergedTextNode(faixaSemana)
            confereInteiro(labelSemana, "faixa de semana com Ir para hoje 320dp 2.0x")
            confereInteiro(irParaHojeSemana, "botão Ir para hoje em Semana 320dp 2.0x")
            val btnSemana = activity.findClickableInTopWindow("Ir para hoje")
            assertTrue("Ir para hoje >= 48dp", btnSemana.size.height / density >= 47.5f)
            assertTrue(
                "em 320dp/2.0x Ir para hoje desce abaixo do rótulo de semana: label=${labelSemana.boundsInRoot}, btn=${btnSemana.boundsInRoot}",
                btnSemana.boundsInRoot.top >= labelSemana.boundsInRoot.bottom - 1f,
            )

            activity.scrollToTop()
            activity.click("Dia")
            val amanha = "Amanhã, 25 de mar"
            activity.shows(amanha, "Ir para hoje")
            val irParaHojeDia = activity.scrollUntilVisible("Ir para hoje")
            val labelDia = activity.findUnmergedTextNode(amanha)
            confereInteiro(labelDia, "Amanhã com Ir para hoje 320dp 2.0x")
            confereInteiro(irParaHojeDia, "botão Ir para hoje em Dia 320dp 2.0x")
            activity.click("Ir para hoje")
            activity.doesNotShow("Ir para hoje")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    @Test
    fun `back to today row stacks at 2_0x on 360dp and stays side by side at 1_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            seedWeek()
            val faixaSemana = "Semana de 24 a 30 de mar"

            ShellTestActivity.fontScale = 2.0f
            val large = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            large.shows("Agenda", "Semana")
            large.click("Semana")
            val chip25Large = large.scrollDayStripToChip("Ter, dia 25")
            check(chip25Large.config[SemanticsActions.OnClick].action!!.invoke()) { "chip dia 25 recusou o toque" }
            settle()
            large.shows(faixaSemana, "Ir para hoje")
            val irLarge = large.scrollUntilVisible("Ir para hoje")
            val labelLarge = large.findUnmergedTextNode(faixaSemana)
            confereInteiro(labelLarge, "faixa de semana 360dp 2.0x")
            confereInteiro(irLarge, "Ir para hoje 360dp 2.0x")
            val btnLarge = large.findClickableInTopWindow("Ir para hoje")
            assertTrue(
                "em 360dp/2.0x Ir para hoje desce abaixo da faixa: label=${labelLarge.boundsInRoot}, btn=${btnLarge.boundsInRoot}",
                btnLarge.boundsInRoot.top >= labelLarge.boundsInRoot.bottom - 1f,
            )

            ShellTestActivity.fontScale = 1.0f
            val normal = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            normal.shows("Agenda", "Semana")
            normal.click("Semana")
            val chip25Normal = normal.findDayChip("Ter, dia 25")
            check(chip25Normal.config[SemanticsActions.OnClick].action!!.invoke()) { "chip dia 25 recusou o toque" }
            settle()
            normal.shows(faixaSemana, "Ir para hoje")
            val labelNormal = normal.findUnmergedTextNode(faixaSemana)
            val btnNormal = normal.findClickableInTopWindow("Ir para hoje")
            confereInteiro(labelNormal, "faixa de semana 360dp 1.0x")
            confereInteiro(normal.findUnmergedTextNode("Ir para hoje"), "Ir para hoje 360dp 1.0x")
            assertTrue(
                "em 360dp/1.0x Ir para hoje continua ao lado da faixa: label=${labelNormal.boundsInRoot}, btn=${btnNormal.boundsInRoot}",
                btnNormal.boundsInRoot.left >= labelNormal.boundsInRoot.right - 1f &&
                    btnNormal.boundsInRoot.top < labelNormal.boundsInRoot.bottom,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `week day section header stays whole at 2_0x on 320dp`() {
        val tuesday = monday.plusDays(1)
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Lucas"))
                db.dao().saveService(ServiceEntity("s1", "Barba", 30, 3_500L))
                db.dao().saveClient(ClientEntity("c1", "Renato Silva", "34993330009"))
                db.dao().insertAppointment(
                    AppointmentEntity("a-tue", "c1", "p1", "s1", epoch(tuesday, 10), epoch(tuesday, 10, 30), "CONFIRMED"),
                )
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.shows("Agenda", "Semana")
            activity.click("Semana")
            val cabecalhoDia = "AMANHÃ, 25 DE MAR"
            activity.shows("Semana de 24 a 30 de mar")
            confereInteiro(activity.scrollUntilVisible(cabecalhoDia), "cabeçalho de dia na semana 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
