package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
 * Itens 2 e 10 em NovoAgendamentoScreen:
 * - Teclado aberto ou altura < 480 dp move o rodapé para dentro do scroll, mantendo busca e confirmação alcançáveis.
 * - Em pé (altura >= 480 dp, 360 dp, 1.0x) sem teclado, o rodapé continua fixo fora do scroll.
 * - Resumo do rodapé não trunca o preço em tela estreita/letra grande; chip de serviço mostra duração e preço inteiros.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class NovoAgendamentoTelaCortadaTest : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val monday = LocalDate.of(2031, 2, 3)
    private val fakeNow = LocalDateTime.of(monday, LocalTime.of(8, 0)).atZone(zone).toInstant().toEpochMilli()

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

    private fun ShellTestActivity.findSearchField(): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; textos: ${texts(this)}")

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

    private fun ShellTestActivity.scrollToBottom() {
        repeat(25) {
            val axis = findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) return
            scrollVerticallyBy(minOf(240f, remaining))
        }
    }

    private fun ShellTestActivity.scrollUntilVisible(label: String, maxBottom: Float = roots(this).first().boundsInRoot.bottom): SemanticsNode {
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
            scrollVerticallyBy(minOf(160f, remaining))
        }
        return findUnmergedTextNode(label)
    }

    private fun ShellTestActivity.aplicarTeclado(alturaDp: Int) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // A linha acima pede os insets de verdade (sem teclado); deixa chegarem antes, senão eles apagam os daqui.
        settle()
        val density = resources.displayMetrics.density
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (alturaDp * density).toInt()))
            .build()
        window.decorView.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
        val formulario = findVerticalScrollable().boundsInRoot
        val topoDoTeclado = roots(this).first().boundsInRoot.bottom - alturaDp * density
        assertTrue("o teclado simulado não chegou à tela: formulário=$formulario, teclado=$topoDoTeclado", formulario.bottom <= topoDoTeclado + 1f)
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

    private fun assertDentroDaArea(bounds: Rect, janela: Rect, limiteInferior: Float, onde: String) {
        assertTrue(
            "$onde: fora da área visível (bounds=$bounds, janela=$janela, limiteInferior=$limiteInferior)",
            bounds.width > 0f &&
                bounds.height > 0f &&
                bounds.left >= janela.left - 1f &&
                bounds.right <= janela.right + 1f &&
                bounds.top >= janela.top - 1f &&
                bounds.bottom <= limiteInferior + 1f,
        )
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

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `item 2 landscape with 180dp keyboard keeps search visible and scrolls to Confirmar agendamento`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Renato Duarte", "34991110001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Novo agendamento", "Renato Duarte")
            activity.aplicarTeclado(180)

            val density = activity.resources.displayMetrics.density
            val janela = roots(activity).first().boundsInRoot
            val topoDoTeclado = janela.bottom - 180f * density

            val busca = activity.findSearchField().boundsInRoot
            assertTrue(
                "campo de busca precisa ficar inteiro acima do teclado em paisagem: busca=$busca, teclado=$topoDoTeclado",
                busca.height >= 48f * density - 1f && busca.bottom <= topoDoTeclado + 1f,
            )

            activity.scrollUntilVisible("Renato Duarte", maxBottom = topoDoTeclado)
            activity.click("Renato Duarte")
            activity.scrollUntilVisible("10:00", maxBottom = topoDoTeclado)
            activity.click("10:00")

            activity.scrollToBottom()
            val confirmar = activity.findClickable("Confirmar agendamento")
            assertDentroDaArea(confirmar.boundsInRoot, janela, topoDoTeclado, "Confirmar agendamento paisagem com teclado")
            assertTrue("botão precisa manter altura >= 56dp", confirmar.boundsInRoot.height >= 55f * density)

            activity.click("Confirmar agendamento")
            val saved = awaitDb({ db.dao().appointments().first() }, { it.size == 1 })
            assertEquals("c1", saved.single().clientId)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
    @Test
    fun `item 2 portrait with keyboard at fontScale 2_0x keeps search focused and scrolls to Confirmar agendamento`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Helena Vasconcelos", "34991110002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Novo agendamento", "Helena Vasconcelos")

            val buscaAntes = activity.findSearchField()
            val focoAcao = buscaAntes.config.getOrNull(SemanticsActions.RequestFocus)?.action
                ?: buscaAntes.config.getOrNull(SemanticsActions.OnClick)?.action
            check(focoAcao != null && focoAcao.invoke()) { "campo de busca recusou foco" }
            settle()
            val idAntes = buscaAntes.id

            activity.aplicarTeclado(300)

            val density = activity.resources.displayMetrics.density
            val janela = roots(activity).first().boundsInRoot
            val topoDoTeclado = janela.bottom - 300f * density

            val buscaDepois = activity.findSearchField()
            assertEquals("campo de busca não pode ser recriado ao mover o rodapé para o scroll", idAntes, buscaDepois.id)
            assertEquals("campo de busca precisa manter o foco com teclado aberto", true, buscaDepois.config.getOrNull(SemanticsProperties.Focused))
            assertTrue(
                "campo de busca precisa ficar inteiro acima do teclado em 2.0x: ${buscaDepois.boundsInRoot}, teclado=$topoDoTeclado",
                buscaDepois.boundsInRoot.height >= 48f * density - 1f && buscaDepois.boundsInRoot.bottom <= topoDoTeclado + 1f,
            )

            activity.scrollUntilVisible("Helena Vasconcelos", maxBottom = topoDoTeclado)
            activity.click("Helena Vasconcelos")
            activity.scrollUntilVisible("10:00", maxBottom = topoDoTeclado)
            activity.click("10:00")

            activity.scrollToBottom()
            val confirmar = activity.findClickable("Confirmar agendamento")
            assertDentroDaArea(confirmar.boundsInRoot, janela, topoDoTeclado, "Confirmar agendamento em pé 2.0x com teclado")

            activity.click("Confirmar agendamento")
            val saved = awaitDb({ db.dao().appointments().first() }, { it.size == 1 })
            assertEquals("c1", saved.single().clientId)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `item 10 narrow 320dp at 1_0x shows full long service name duration and price before and after selection`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val longLabel = "Corte degradê navalhado + barba completa · 45 min · R$ 75"
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "César Nogueira", "34991110003"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Barba", 20, 3_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveService(ServiceEntity("s2", "Corte degradê navalhado + barba completa", 45, 7_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s2")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Novo agendamento", longLabel)

            val chipAntes = activity.scrollUntilVisible(longLabel)
            confereInteiro(chipAntes, "chip serviço longo 320dp 1.0x (não selecionado)")

            activity.click(longLabel)
            val chipDepois = activity.findUnmergedTextNode(longLabel)
            confereInteiro(chipDepois, "chip serviço longo 320dp 1.0x (selecionado)")
            assertEquals(true, activity.findClickable(longLabel).config.getOrNull(SemanticsProperties.Selected))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `item 10 narrow 320dp at fontScale 1_3x shows full service chip duration and price`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val serviceLabel = "Corte + barba + sobrancelha · 45 min · R$ 75"
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "César Nogueira", "34991110003"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte + barba + sobrancelha", 45, 7_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            ShellTestActivity.fontScale = 1.3f
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Novo agendamento", serviceLabel)

            val chipNode = activity.scrollUntilVisible(serviceLabel)
            confereInteiro(chipNode, "chip serviço 320dp 1.3x")
            assertEquals(true, activity.findClickable(serviceLabel).config.getOrNull(SemanticsProperties.Selected))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `item 2 and 10 narrow 320dp at fontScale 2_0x show full service chip, summary price and Confirmar agendamento`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val serviceLabel = "Corte + barba + sobrancelha · 45 min · R$ 99.999,99"
            val expectedSummary = "Hoje, 3 de fev · 14:15 às 15:00 · R$ 99.999,99"
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "César Nogueira", "34991110003"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte + barba + sobrancelha", 45, 9_999_999L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            ShellTestActivity.fontScale = 2.0f
            val activity = launch(
                AppNavigationState().navigate(
                    Destination.NovoAgendamento(date = monday.toString(), time = "14:15"),
                ),
            )
            activity.shows("Novo agendamento", serviceLabel, expectedSummary)

            val chipNode = activity.scrollUntilVisible(serviceLabel)
            confereInteiro(chipNode, "chip serviço 320dp 2.0x")

            val summaryNode = activity.scrollUntilVisible(expectedSummary)
            confereInteiro(summaryNode, "resumo com preço no rodapé 320dp 2.0x")

            activity.scrollToTop()
            activity.scrollUntilVisible("César Nogueira")
            activity.click("César Nogueira")

            activity.scrollToBottom()
            val janela = roots(activity).first().boundsInRoot
            val confirmar = activity.findClickable("Confirmar agendamento")
            assertDentroDaArea(confirmar.boundsInRoot, janela, janela.bottom, "Confirmar agendamento 320dp 2.0x")

            activity.click("Confirmar agendamento")
            val saved = awaitDb({ db.dao().appointments().first() }, { it.size == 1 })
            assertEquals("c1", saved.single().clientId)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `item 2 and 10 portrait 360dp at 1_0x keeps footer fixed outside scroll and shows full long service chip`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val longLabel = "Corte degradê navalhado + barba completa · 45 min · R$ 75"
            runBlocking {
                for (i in 1..8) {
                    db.dao().saveClient(ClientEntity("c$i", "Cliente Teste $i", "3499000000$i"))
                }
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte degradê navalhado + barba completa", 45, 7_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }

            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Novo agendamento", "Confirmar agendamento", longLabel)

            val janela = roots(activity).first().boundsInRoot
            val antes = activity.findClickable("Confirmar agendamento").boundsInRoot
            assertDentroDaArea(antes, janela, janela.bottom, "rodapé fixo antes de rolar")

            activity.scrollVerticallyBy(300f * activity.resources.displayMetrics.density)
            val scrollAtual = activity.findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue("formulário precisa ter rolado; scroll=$scrollAtual", scrollAtual > 0f)

            val depois = activity.findClickable("Confirmar agendamento").boundsInRoot
            assertEquals("em pé sem teclado o rodapé continua fixo no mesmo lugar", antes, depois)

            activity.scrollToTop()
            val chipNode = activity.scrollUntilVisible(longLabel, maxBottom = depois.top)
            confereInteiro(chipNode, "chip serviço longo 360dp 1.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `footer says exactly which choice is missing and keeps the time summary`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Otávio Ramos", "34992220001"))
                db.dao().saveClient(ClientEntity("c2", "Bia Cordeiro", "34992220002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                db.dao().saveProfessional(ProfessionalEntity("p2", "Caio"))
                db.dao().saveService(ServiceEntity("s1", "Corte clássico", 30, 4_000L))
                db.dao().saveService(ServiceEntity("s2", "Barba", 20, 2_500L))
                // Salão: profissional só atende o que está marcado; os dois fazem tudo, para nenhuma escolha ser automática.
                for (quem in listOf("p1", "p2")) for (oQue in listOf("s1", "s2")) {
                    db.dao().saveProfessionalService(ProfessionalServiceEntity(quem, oQue))
                }
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            fun confereFalta(motivo: String) {
                activity.shows(motivo)
                confereInteiro(activity.findUnmergedTextNode(motivo), motivo)
                val botao = activity.findClickable("Confirmar agendamento")
                assertTrue("com algo faltando o botão fica desligado", botao.config.contains(SemanticsProperties.Disabled))
                assertEquals("o leitor de tela lê o motivo no botão", motivo, botao.config.getOrNull(SemanticsProperties.StateDescription))
            }
            confereFalta("Escolha cliente, serviço, profissional e horário")

            activity.click("Corte clássico · 30 min · R$ 40")
            confereFalta("Falta escolher o cliente, o profissional e o horário")
            activity.click("Diego")
            confereFalta("Falta escolher o cliente e o horário")

            activity.click("13:00")
            val resumo = "Hoje, 3 de fev · 13:00 às 13:30 · R$ 40"
            activity.shows(resumo)
            confereFalta("Falta escolher o cliente")

            activity.click("Otávio Ramos")
            activity.shows(resumo)
            activity.doesNotShow("Falta escolher o cliente")
            val pronto = activity.findClickable("Confirmar agendamento")
            assertFalse(pronto.config.contains(SemanticsProperties.Disabled))
            assertEquals(null, pronto.config.getOrNull(SemanticsProperties.StateDescription))
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `missing client line at 320dp and fontScale 2_0x does not squeeze the form`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Sérgio Pinto", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Vítor"))
                db.dao().saveService(ServiceEntity("s1", "Corte social", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(
                AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString(), time = "13:00")),
            )
            activity.shows("Hoje, 3 de fev · 13:00 às 13:30 · R$ 35", "Falta escolher o cliente")
            confereInteiro(activity.scrollUntilVisible("Falta escolher o cliente"), "motivo em 320dp 2.0x")
            val density = activity.resources.displayMetrics.density
            val janela = roots(activity).first().boundsInRoot
            val formulario = activity.findVerticalScrollable().boundsInRoot
            assertTrue("sobraram ${formulario.height / density} dp para o formulário", formulario.height / density >= 160f)
            activity.scrollToBottom()
            assertDentroDaArea(
                activity.findClickable("Confirmar agendamento").boundsInRoot,
                janela,
                janela.bottom,
                "Confirmar agendamento 320dp 2.0x com o motivo",
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `refused manual time scrolls to the reason above the fixed footer, again on a second refusal, and not on rotation`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Renata Lopes", "34994440001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Mateus"))
                db.dao().saveService(ServiceEntity("s1", "Corte simples", 30, 3_000L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            }
            val motivo = "Horário fora do expediente deste profissional."
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Outro horário", "Confirmar agendamento")
            fun recusaMostrandoOMotivo(vez: String) {
                activity.click("Outro horário")
                activity.shows("Selecionar")
                activity.click("Selecionar")
                activity.shows(motivo)
                repeat(4) { settle() }
                val texto = activity.findUnmergedTextNode(motivo)
                val formulario = activity.findVerticalScrollable().boundsInRoot
                assertTrue(
                    "$vez: motivo escondido (visível=${texto.boundsInRoot}, altura=${texto.size.height}, formulário=$formulario)",
                    texto.boundsInRoot.height >= texto.size.height - 1f && texto.boundsInRoot.bottom <= formulario.bottom + 1f,
                )
            }
            recusaMostrandoOMotivo("primeira recusa")
            activity.scrollToTop()
            recusaMostrandoOMotivo("mesma recusa de novo")

            // Girar com o motivo guardado não puxa de volta quem já rolou para outra parte da tela.
            activity.scrollToTop()
            ShellTestActivity.initial = null
            val girando = requireNotNull(controller)
            girando.recreate()
            settle()
            val girada = girando.get()
            girada.shows(motivo)
            repeat(4) { settle() }
            val rolagem = girada.findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange].value()
            assertTrue("girar puxou a tela até o motivo antigo: rolagem=$rolagem", rolagem <= 1f)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `empty time slot box shows the whole message at fontScale 1_5x and 2_0x on 360dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique"))
                db.dao().saveService(ServiceEntity("s1", "Corte máquina", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            }
            val aviso = "Sem horários livres neste dia. Escolha outra data ou outro profissional."

            for (escala in listOf(1.5f, 2.0f)) {
                ShellTestActivity.fontScale = escala
                val activity = if (controller == null) {
                    launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                } else {
                    relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                }
                activity.shows(aviso)
                confereInteiro(activity.scrollUntilVisible(aviso), "caixa sem horários em 360dp ${escala}x")
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `empty selection hints stay whole at fontScale 2_0x on 360dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            for (dica in listOf(
                "Nenhum serviço ativo cadastrado. Cadastre em Salão.",
                "Nenhum profissional ativo cadastrado. Cadastre em Salão.",
                "Escolha o serviço e o profissional para ver os horários livres.",
            )) {
                activity.shows(dica)
                confereInteiro(activity.scrollUntilVisible(dica), "dica em 360dp 2.0x")
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `manual time error stays whole at fontScale 2_0x on 320dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Otávio Nunes", "34995550001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Mateus"))
                db.dao().saveService(ServiceEntity("s1", "Corte social", 30, 3_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            }
            val erro = "Horário fora do expediente deste profissional."
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.shows("Outro horário")
            activity.click("Outro horário")
            activity.shows("Selecionar")
            activity.click("Selecionar")
            activity.shows(erro)
            confereInteiro(activity.scrollUntilVisible(erro), "erro do horário manual em 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `header title Novo agendamento and search hint stay whole at 1_5x and 2_0x on 320dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            }
            for (escala in listOf(1.5f, 2.0f)) {
                ShellTestActivity.fontScale = escala
                val activity = if (controller == null) {
                    launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                } else {
                    relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                }
                activity.shows("Novo agendamento")
                assertTrue(
                    "dica comprida não deve aparecer em 320dp ${escala}x",
                    unmergedRoots(activity).asReversed().flatMap { it.walk().toList() }.none { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome ou telefone" }
                    },
                )
                confereInteiro(activity.findUnmergedTextNode("Novo agendamento"), "título Novo agendamento 320dp ${escala}x")
                confereInteiro(activity.findUnmergedTextNode("Buscar"), "dica busca 320dp ${escala}x")
                activity.findSearchField()
            }
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `header title Novo agendamento and search hint stay whole at 1_5x and 2_0x on 360dp and unchanged at 1_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            }
            for (escala in listOf(1.5f, 2.0f)) {
                ShellTestActivity.fontScale = escala
                val activity = if (controller == null) {
                    launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                } else {
                    relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                }
                activity.shows("Novo agendamento")
                assertTrue(
                    "dica comprida não deve aparecer em 360dp ${escala}x",
                    unmergedRoots(activity).asReversed().flatMap { it.walk().toList() }.none { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome ou telefone" }
                    },
                )
                confereInteiro(activity.findUnmergedTextNode("Novo agendamento"), "título Novo agendamento 360dp ${escala}x")
                confereInteiro(activity.findUnmergedTextNode("Buscar"), "dica busca 360dp ${escala}x")
            }

            ShellTestActivity.fontScale = 1.0f
            val normal = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            normal.shows("Novo agendamento")
            val tituloNormal = normal.findUnmergedTextNode("Novo agendamento")
            confereInteiro(tituloNormal, "título Novo agendamento 360dp 1.0x")
            val layoutTitulo = layoutMedido(tituloNormal)
            assertEquals("em 1.0x o título continua em 1 linha", 1, layoutTitulo.lineCount)
            assertEquals("em 1.0x o título continua com 20sp", 20f, layoutTitulo.layoutInput.style.fontSize.value, 0.01f)
            confereInteiro(normal.findUnmergedTextNode("Buscar por nome ou telefone"), "dica busca 360dp 1.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `selected client card stacks Trocar at 2_0x on 320dp so name and phone stay whole`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.scrollUntilVisible("Gerson Almeida")
            activity.click("Gerson Almeida")
            activity.scrollToTop()
            activity.shows("Gerson Almeida", "(34) 99333-0001", "Trocar")

            val density = activity.resources.displayMetrics.density
            val trocarText = activity.scrollUntilVisible("Trocar")
            val nome = activity.findUnmergedTextNode("Gerson Almeida")
            val phone = activity.findUnmergedTextNode("(34) 99333-0001")
            confereInteiro(nome, "nome cliente selecionado 320dp 2.0x")
            confereInteiro(phone, "telefone cliente selecionado 320dp 2.0x")
            confereInteiro(trocarText, "botão Trocar 320dp 2.0x")
            val trocarBtn = activity.findClickable("Trocar")
            assertTrue("Trocar >= 48dp", trocarBtn.size.height / density >= 47.5f)
            assertTrue(
                "em 320dp/2.0x Trocar desce abaixo do telefone: phone=${phone.boundsInRoot}, trocar=${trocarBtn.boundsInRoot}",
                trocarBtn.boundsInRoot.top >= phone.boundsInRoot.bottom - 1f,
            )

            activity.click("Trocar")
            activity.shows("Cadastrar novo cliente")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `selected client card stacks Trocar at 1_5x and 2_0x on 360dp and keeps it beside at 1_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
            }
            for (escala in listOf(1.5f, 2.0f)) {
                ShellTestActivity.fontScale = escala
                val activity = if (controller == null) {
                    launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                } else {
                    relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
                }
                activity.scrollUntilVisible("Gerson Almeida")
                activity.click("Gerson Almeida")
                activity.scrollToTop()
                activity.shows("Gerson Almeida", "(34) 99333-0001", "Trocar")

                val trocarText = activity.scrollUntilVisible("Trocar")
                val nome = activity.findUnmergedTextNode("Gerson Almeida")
                val phone = activity.findUnmergedTextNode("(34) 99333-0001")
                confereInteiro(nome, "nome selecionado 360dp ${escala}x")
                confereInteiro(phone, "telefone selecionado 360dp ${escala}x")
                confereInteiro(trocarText, "Trocar 360dp ${escala}x")
                val trocarBtn = activity.findClickable("Trocar")
                assertTrue(
                    "em 360dp/${escala}x Trocar desce abaixo do telefone: phone=${phone.boundsInRoot}, trocar=${trocarBtn.boundsInRoot}",
                    trocarBtn.boundsInRoot.top >= phone.boundsInRoot.bottom - 1f,
                )
            }

            ShellTestActivity.fontScale = 1.0f
            val normal = relaunch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            normal.shows("Gerson Almeida")
            normal.click("Gerson Almeida")
            normal.shows("Gerson Almeida", "(34) 99333-0001", "Trocar")
            val nomeNormal = normal.findUnmergedTextNode("Gerson Almeida")
            val phoneNormal = normal.findUnmergedTextNode("(34) 99333-0001")
            val trocarNormal = normal.findClickable("Trocar")
            confereInteiro(nomeNormal, "nome selecionado 360dp 1.0x")
            confereInteiro(phoneNormal, "telefone selecionado 360dp 1.0x")
            confereInteiro(normal.findUnmergedTextNode("Trocar"), "Trocar 360dp 1.0x")
            assertTrue(
                "em 360dp/1.0x Trocar continua ao lado: nome=${nomeNormal.boundsInRoot}, trocar=${trocarNormal.boundsInRoot}",
                trocarNormal.boundsInRoot.left >= nomeNormal.boundsInRoot.right - 1f &&
                    trocarNormal.boundsInRoot.top < phoneNormal.boundsInRoot.bottom,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `selected encaixe chip stays whole at 2_0x on 320dp`() {
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1")) // Salão: profissional só atende o que está marcado.
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", monday.dayOfWeek.value, 9 * 60, 18 * 60))
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(
                AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString(), time = "14:45")),
            )
            activity.shows("14:45 · encaixe")
            confereInteiro(activity.scrollUntilVisible("14:45 · encaixe"), "chip encaixe 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    @Test
    fun `novo cliente dialog uses single vertical scroll for title, fields, error and buttons at 320dp 2_0x`() {
        agendaNowEpochMs = { fakeNow }
        try {
            val phoneError = "Informe de 8 a 15 dígitos, sem letras, ou deixe em branco."
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.NovoAgendamento(date = monday.toString())))
            activity.scrollUntilVisible("Cadastrar novo cliente")
            activity.click("Cadastrar novo cliente")
            activity.shows("Novo cliente", "Nome do cliente", "Telefone", "Cancelar", "Salvar cliente")

            fun dialogRoot() = roots(activity).last()
            fun dialogUnmergedRoot() = unmergedRoots(activity).last()
            fun dialogScrollNodes(): List<SemanticsNode> =
                dialogUnmergedRoot().walk().filter { node ->
                    node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                        node.config.contains(SemanticsActions.ScrollBy)
                }.toList()

            fun setDialogField(label: String, value: String) {
                val field = dialogRoot().walk().firstOrNull { node ->
                    node.config.contains(SemanticsActions.SetText) &&
                        node.walk().any { child ->
                            child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                        }
                } ?: error("campo '$label' não encontrado no diálogo; textos: ${texts(activity)}")
                check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
                    "o campo '$label' recusou '$value'"
                }
                settle()
            }

            fun scrollDialogUntilVisible(expected: String): SemanticsNode {
                for (i in 0 until 25) {
                    val found = dialogUnmergedRoot().walk().firstOrNull { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
                    }
                    val scroll = dialogScrollNodes().single()
                    val viewport = scroll.boundsInRoot
                    val axis = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
                    if (found != null) {
                        val b = found.boundsInRoot
                        val alturaInteira = found.size.height > 0 && b.height >= found.size.height - 1f
                        if (alturaInteira && b.top >= viewport.top - 1f && b.bottom <= viewport.bottom + 1f) {
                            return found
                        }
                        val cortadoNoTopo = b.height > 0f && (
                            b.top < viewport.top - 1f ||
                                (!alturaInteira && b.top <= viewport.top + 1f && b.bottom < viewport.bottom - 1f)
                            )
                        if (cortadoNoTopo && axis.value() > 1f) {
                            check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, -minOf(160f, axis.value())))
                            repeat(3) { settle() }
                            continue
                        }
                    }
                    val remaining = axis.maxValue() - axis.value()
                    if (remaining <= 1f) break
                    check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, minOf(160f, remaining)))
                    repeat(3) { settle() }
                }
                return dialogUnmergedRoot().walk().firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
                } ?: error("texto '$expected' não encontrado no diálogo; textos: ${texts(activity)}")
            }

            val initialScrolls = dialogScrollNodes()
            assertEquals("diálogo Novo cliente deve ter exatamente 1 verticalScroll", 1, initialScrolls.size)
            val initialTexts = initialScrolls.single().walk()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                .toList()
            for (expected in listOf("Novo cliente", "Nome do cliente", "Telefone", "Cancelar", "Salvar cliente")) {
                assertTrue(
                    "'$expected' deve estar dentro do verticalScroll único; tinha: $initialTexts",
                    initialTexts.contains(expected),
                )
            }

            setDialogField("Nome do cliente", "Pedro")
            setDialogField("Telefone", "123a")
            scrollDialogUntilVisible("Salvar cliente")
            activity.click("Salvar cliente")
            activity.shows(phoneError)

            val afterErrorScroll = dialogScrollNodes().single()
            val afterErrorTexts = afterErrorScroll.walk()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
                .toList()
            assertTrue("erro de telefone deve estar dentro do verticalScroll único", afterErrorTexts.contains(phoneError))

            val cancelar = scrollDialogUntilVisible("Cancelar")
            val viewportCancelar = dialogScrollNodes().single().boundsInRoot
            confereInteiro(cancelar, "botão Cancelar em 320dp 2.0x")
            assertDentroDaArea(cancelar.boundsInRoot, viewportCancelar, viewportCancelar.bottom, "Cancelar no diálogo Novo cliente 320dp 2.0x")
            assertTrue(
                "Cancelar cortado verticalmente no viewport (bounds=${cancelar.boundsInRoot}, size=${cancelar.size}, viewport=$viewportCancelar)",
                cancelar.size.height > 0 && cancelar.boundsInRoot.height >= cancelar.size.height - 1f,
            )

            val salvar = scrollDialogUntilVisible("Salvar cliente")
            val viewportSalvar = dialogScrollNodes().single().boundsInRoot
            confereInteiro(salvar, "botão Salvar cliente em 320dp 2.0x")
            assertDentroDaArea(salvar.boundsInRoot, viewportSalvar, viewportSalvar.bottom, "Salvar cliente no diálogo Novo cliente 320dp 2.0x")
            assertTrue(
                "Salvar cliente cortado verticalmente no viewport (bounds=${salvar.boundsInRoot}, size=${salvar.size}, viewport=$viewportSalvar)",
                salvar.size.height > 0 && salvar.boundsInRoot.height >= salvar.size.height - 1f,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }
}
