package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Letra grande do celular (1.5x e 2.0x) em 360 dp: avisos, etiqueta "Pausado" e botões do exemplo de conversa inteiros.
 * Classe só de desenho nativo: marcar um teste assim numa classe comum levaria a classe inteira para o grupo pesado da CI.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LetraGrandeTextoInteiroTest : ShellHarness() {
    private val zone = ZoneId.of("America/Sao_Paulo")

    @OptIn(InternalComposeUiApi::class)
    private fun unmergedRoots(activity: ShellTestActivity): List<SemanticsNode> {
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        return windows.mapNotNull { findRoot(it)?.semanticsOwner?.unmergedRootSemanticsNode }
            .also { check(it.isNotEmpty()) { "Compose não montou" } }
    }

    private fun ShellTestActivity.findUnmergedText(expected: String): SemanticsNode =
        unmergedRoots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("nenhum nó de texto exato '$expected'; textos: ${texts(this)}")

    private fun ShellTestActivity.findUnmergedTextInside(expected: String, container: SemanticsNode): SemanticsNode {
        val box = container.boundsInRoot
        return unmergedRoots(this).last().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected &&
                node.boundsInRoot.center.let { it.x in box.left..box.right && it.y in box.top..box.bottom }
        } ?: error("texto '$expected' não encontrado dentro de $box; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.scrollUntilVisible(label: String): SemanticsNode {
        val maxBottom = roots(this).last().boundsInRoot.bottom
        for (i in 0 until 40) {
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
            val ok = scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 220f)
            if (!ok) break
            repeat(3) { settle() }
        }
        return findUnmergedText(label)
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

    private fun findClickableInTopWindow(activity: ShellTestActivity, label: String): SemanticsNode =
        roots(activity).last().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na janela de cima; textos: ${texts(activity)}")

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == description }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$description' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.clickLast(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.lastOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        check(node.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$label' recusou o toque" }
        settle()
    }

    private fun ShellTestActivity.findTextField(label: String, onlyTopWindow: Boolean = true): SemanticsNode {
        val searchRoots = if (onlyTopWindow) listOf(roots(this).last()) else roots(this).asReversed()
        return searchRoots.flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum campo '$label' na tela; textos: ${texts(this)}")
    }

    private fun ShellTestActivity.setFieldText(label: String, value: String, onlyTopWindow: Boolean = true) {
        val field = findTextField(label, onlyTopWindow = onlyTopWindow)
        check(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))) {
            "o campo '$label' recusou '$value'"
        }
        settle()
    }

    private fun ShellTestActivity.findUnmergedTextInWindow(expected: String, onlyTopWindow: Boolean = true): SemanticsNode {
        val searchRoots = if (onlyTopWindow) listOf(unmergedRoots(this).last()) else unmergedRoots(this).asReversed()
        return searchRoots.flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == expected
        } ?: error("nenhum nó de texto exato '$expected'; textos: ${texts(this)}")
    }

    private fun findVerticalScrollable(root: SemanticsNode): SemanticsNode =
        root.walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na janela")

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float, useTopWindow: Boolean) {
        val root = if (useTopWindow) roots(this).last() else roots(this).first()
        val scrollable = findVerticalScrollable(root)
        check(scrollable.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)) {
            "rolagem vertical recusada ($deltaY)"
        }
        repeat(3) { settle() }
    }

    private fun ShellTestActivity.scrollToBottom(useTopWindow: Boolean) {
        repeat(20) {
            val root = if (useTopWindow) roots(this).last() else roots(this).first()
            val axis = findVerticalScrollable(root).config[SemanticsProperties.VerticalScrollAxisRange]
            val remaining = axis.maxValue() - axis.value()
            if (remaining <= 1f) return
            scrollVerticallyBy(minOf(240f, remaining), useTopWindow = useTopWindow)
        }
    }

    private fun ShellTestActivity.assertFolhaAbertaEDentroDaTela(onde: String): Rect {
        val dialog = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing }
        assertNotNull("$onde: a folha fechou inesperadamente", dialog)
        val allRoots = roots(this)
        assertTrue("$onde: esperava janela da folha aberta (janelas=${allRoots.size})", allRoots.size >= 2)
        val janela = allRoots.last().boundsInRoot
        val area = findVerticalScrollable(allRoots.last()).boundsInRoot
        assertTrue(
            "$onde: folha deslizou para fora da tela (area=$area, janela=$janela)",
            area.height > 0f && area.top >= janela.top - 1f && area.bottom <= janela.bottom + 1f,
        )
        return area
    }

    private fun assertInteiroNaArea(node: SemanticsNode, area: Rect, onde: String) {
        val b = node.boundsInRoot
        assertTrue(
            "$onde: fora ou cortado na área visível (bounds=$b, size=${node.size}, area=$area)",
            b.width > 0f &&
                b.height >= node.size.height - 1f &&
                b.top >= area.top - 1f &&
                b.bottom <= area.bottom + 1f,
        )
    }

    private fun assertForaPeloTopo(node: SemanticsNode, area: Rect, onde: String) {
        val b = node.boundsInRoot
        assertTrue(
            "$onde: o campo deveria estar fora ou cortado pelo topo antes do toque (bounds=$b, size=${node.size}, area=$area)",
            b.top < area.top - 1f || b.height < node.size.height - 1f,
        )
    }

    private fun ShellTestActivity.assertErroInteiroNaArea(
        mensagem: String,
        area: Rect,
        onlyTopWindow: Boolean,
        onde: String,
    ) {
        val node = findUnmergedTextInWindow(mensagem, onlyTopWindow = onlyTopWindow)
        confereInteiro(node, onde)
        val layout = layoutMedido(node)
        assertInteiroNaArea(node, area, onde)
        assertTrue(
            "$onde: altura visível da mensagem menor que o texto medido (visivel=${node.boundsInRoot.height}, layout=${layout.size.height})",
            node.boundsInRoot.height >= layout.size.height - 1f,
        )
    }

    private fun ShellTestActivity.setSearchQuery(value: String) {
        val field = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.SetText) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Buscar cliente por nome ou telefone")
        } ?: error("nenhum campo de busca na tela; tem: ${texts(this)}")
        val ok = field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
        check(ok) { "o campo de busca recusou '$value'" }
        settle()
    }

    @Test
    fun `paused badge stacks under professional name at fontScale 2_0x without cutting and stays beside it at 1_0x`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p-pausado", "Bruno Castro", active = false))
        }

        ShellTestActivity.fontScale = 2.0f
        val large = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        large.shows("Bruno Castro", "Pausado")

        val nomeGrande = large.findUnmergedText("Bruno Castro")
        val pausadoGrande = large.findUnmergedText("Pausado")
        confereInteiro(nomeGrande, "nome do profissional pausado em 2.0x")
        confereInteiro(pausadoGrande, "etiqueta Pausado em 2.0x")
        val layoutPausado = layoutMedido(pausadoGrande)
        assertEquals("Pausado deve ficar em 1 linha em 2.0x", 1, layoutPausado.lineCount)
        assertTrue(
            "Pausado não pode transbordar a largura em 2.0x",
            layoutPausado.multiParagraph.maxIntrinsicWidth <= layoutPausado.size.width + 1f,
        )
        assertTrue(
            "em 2.0x Pausado desce abaixo do nome: nome=${nomeGrande.boundsInRoot}, pausado=${pausadoGrande.boundsInRoot}",
            pausadoGrande.boundsInRoot.top >= nomeGrande.boundsInRoot.bottom - 1f,
        )

        ShellTestActivity.fontScale = 1.0f
        val normal = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        normal.shows("Bruno Castro", "Pausado")
        val nomeNormal = normal.findUnmergedText("Bruno Castro")
        val pausadoNormal = normal.findUnmergedText("Pausado")
        confereInteiro(nomeNormal, "nome do profissional pausado em 1.0x")
        confereInteiro(pausadoNormal, "etiqueta Pausado em 1.0x")
        assertTrue(
            "em 1.0x Pausado continua ao lado do nome: nome=${nomeNormal.boundsInRoot}, pausado=${pausadoNormal.boundsInRoot}",
            pausadoNormal.boundsInRoot.left >= nomeNormal.boundsInRoot.right - 1f &&
                abs(pausadoNormal.boundsInRoot.center.y - nomeNormal.boundsInRoot.center.y) < 16f,
        )
    }

    private fun ShellTestActivity.etiquetasInativo(): List<Rect> = unmergedRoots(this).last().walk().filter { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Inativo" }
    }.map { it.boundsInRoot }.toList()

    /** Só do Salão: a marcação de quem faz cada serviço. */
    @Test
    fun `service names that start alike stay whole when choosing what a professional does at fontScale 2_0x`() {
        val curto = "Progressiva sem formol cabelo curto"
        val longo = "Progressiva sem formol cabelo longo"
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Bia"))
            db.dao().saveService(ServiceEntity("s1", curto, 60, 15_000L))
            db.dao().saveService(ServiceEntity("s2", longo, 90, 20_000L, active = false))
            db.dao().saveService(ServiceEntity("s3", "Escova", 30, 5_000L, active = false))
        }

        ShellTestActivity.fontScale = 2.0f
        val large = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        large.shows("Bia", "Não faz nenhum serviço ainda")
        confereInteiro(large.findUnmergedText("Não faz nenhum serviço ainda"), "aviso na lista em 2.0x")
        large.click("Bia")
        large.shows("Serviços que faz", curto, longo)
        confereInteiro(large.findUnmergedText(curto), "serviço ativo em 2.0x")
        val nome = large.findUnmergedText(longo)
        confereInteiro(nome, "serviço inativo em 2.0x")
        assertTrue(
            "em 2.0x Inativo desce abaixo do nome comprido: nome=${nome.boundsInRoot}, etiquetas=${large.etiquetasInativo()}",
            large.etiquetasInativo().any { it.top >= nome.boundsInRoot.bottom - 1f },
        )

        ShellTestActivity.fontScale = 1.0f
        val normal = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        normal.click("Bia")
        normal.shows("Serviços que faz", "Escova")
        val escova = normal.findUnmergedText("Escova")
        assertTrue(
            "em 1.0x Inativo continua ao lado do nome curto: nome=${escova.boundsInRoot}, etiquetas=${normal.etiquetasInativo()}",
            normal.etiquetasInativo().any {
                it.left >= escova.boundsInRoot.right - 1f && abs(it.center.y - escova.boundsInRoot.center.y) < 16f
            },
        )
    }

    @Test
    fun `instalacao checklist instructions stay whole at fontScale 1_5x and 2_0x on 360dp`() {
        val instrucaoRobo = "Falta: aceitar o termo, liberar as notificações e conectar o serviço"
        for (escala in listOf(1.5f, 2.0f)) {
            ShellTestActivity.fontScale = escala
            val activity = if (controller == null) {
                launch(AppNavigationState().navigate(Destination.Instalacao))
            } else {
                relaunch(AppNavigationState().navigate(Destination.Instalacao))
            }
            activity.shows("Instalação", "Ajuda", "Ligar o robô", instrucaoRobo, "Liberar a bateria")
            confereInteiro(activity.findUnmergedText("Ligar o robô"), "título checklist ${escala}x")
            confereInteiro(activity.findUnmergedText(instrucaoRobo), "instrução checklist ${escala}x")
            confereInteiro(activity.findUnmergedText("Liberar a bateria"), "título bateria ${escala}x")
        }
    }

    @Test
    fun `empty search hint in Trocar cliente stays whole at fontScale 2_0x on 360dp`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Ana Paula", "34991110001"))
                for (index in 2..9) {
                    db.dao().saveClient(ClientEntity("c$index", "Cliente $index", ""))
                }
                db.dao().saveProfessional(ProfessionalEntity("p1", "Diego"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Ana Paula")
            activity.clickByDescriptionContaining("Ana Paula")
            activity.click("Trocar cliente")
            val busca = "Bartolomeu Cavalcante"
            activity.setSearchQuery(busca)
            val aviso = "Nenhum cliente encontrado para \"$busca\"."
            activity.shows(aviso)
            confereInteiro(activity.findUnmergedText(aviso), "aviso de busca vazia 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `ver exemplo dialog stacks Fechar and Usar este estilo without clipping at fontScale 2_0x and keeps them side by side at 1_0x`() {
        ShellTestActivity.fontScale = 2.0f
        val large = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        large.shows("Ver exemplo")
        large.click("Ver exemplo")
        large.shows("Exemplo de conversa", "Fechar", "Usar este estilo")

        val density = large.resources.displayMetrics.density
        val dialogBounds = roots(large).last().boundsInRoot
        val fecharText = large.findUnmergedText("Fechar")
        val usarText = large.findUnmergedText("Usar este estilo")
        confereInteiro(fecharText, "Fechar 2.0x")
        confereInteiro(usarText, "Usar este estilo 2.0x")
        val fecharLayout = layoutMedido(fecharText)
        assertEquals("Fechar deve caber em 1 linha em 2.0x", 1, fecharLayout.lineCount)
        assertTrue(
            "Fechar não pode transbordar a largura em 2.0x",
            fecharLayout.multiParagraph.maxIntrinsicWidth <= fecharLayout.size.width + 1f,
        )

        val fecharBtn = findClickableInTopWindow(large, "Fechar")
        val usarBtn = findClickableInTopWindow(large, "Usar este estilo")
        assertTrue("Fechar >= 48dp", fecharBtn.size.height / density >= 47.5f)
        assertTrue("Usar este estilo >= 48dp", usarBtn.size.height / density >= 47.5f)
        assertTrue(
            "Fechar precisa estar dentro do diálogo: ${fecharBtn.boundsInRoot} em $dialogBounds",
            fecharBtn.boundsInRoot.left >= dialogBounds.left - 1f &&
                fecharBtn.boundsInRoot.right <= dialogBounds.right + 1f &&
                fecharBtn.boundsInRoot.bottom <= dialogBounds.bottom + 1f,
        )
        assertTrue(
            "em 2.0x os botões ficam empilhados sem sobreposição: usar=${usarBtn.boundsInRoot}, fechar=${fecharBtn.boundsInRoot}",
            fecharBtn.boundsInRoot.top >= usarBtn.boundsInRoot.bottom - 1f,
        )
        large.click("Fechar")
        large.doesNotShow("Exemplo de conversa")

        // Controle em letra normal (1.0x): Fechar e Usar este estilo continuam lado a lado.
        ShellTestActivity.fontScale = 1.0f
        val normal = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        normal.shows("Ver exemplo")
        normal.click("Ver exemplo")
        normal.shows("Exemplo de conversa", "Fechar", "Usar este estilo")
        confereInteiro(normal.findUnmergedText("Fechar"), "Fechar 1.0x")
        confereInteiro(normal.findUnmergedText("Usar este estilo"), "Usar este estilo 1.0x")
        val fecharNormal = findClickableInTopWindow(normal, "Fechar").boundsInRoot
        val usarNormal = findClickableInTopWindow(normal, "Usar este estilo").boundsInRoot
        assertTrue(
            "em 1.0x Fechar e Usar este estilo continuam lado a lado: fechar=$fecharNormal, usar=$usarNormal",
            abs(fecharNormal.top - usarNormal.top) < 4f && usarNormal.left >= fecharNormal.right - 1f,
        )
    }

    @Test
    fun `hoje summary dark card stacks ATENDIMENTOS and PREVISTO NO DIA without breaking words at 1_5x and 2_0x and keeps them side by side at 1_0x`() {
        for (escala in listOf(1.5f, 2.0f)) {
            ShellTestActivity.fontScale = escala
            val activity = if (controller == null) {
                launch(AppNavigationState())
            } else {
                relaunch(AppNavigationState())
            }
            activity.shows("ATENDIMENTOS", "PREVISTO NO DIA")
            val atendimentos = activity.findUnmergedText("ATENDIMENTOS")
            val previsto = activity.findUnmergedText("PREVISTO NO DIA")
            confereInteiro(atendimentos, "ATENDIMENTOS ${escala}x")
            confereInteiro(previsto, "PREVISTO NO DIA ${escala}x")
            val layoutAtendimentos = layoutMedido(atendimentos)
            assertEquals("ATENDIMENTOS deve ficar em 1 linha em ${escala}x", 1, layoutAtendimentos.lineCount)
            assertEquals(
                "letra de ATENDIMENTOS não pode diminuir em ${escala}x",
                11f,
                layoutAtendimentos.layoutInput.style.fontSize.value,
                0.01f,
            )
            assertTrue(
                "em ${escala}x PREVISTO NO DIA fica abaixo de ATENDIMENTOS: atendimentos=${atendimentos.boundsInRoot}, previsto=${previsto.boundsInRoot}",
                previsto.boundsInRoot.top >= atendimentos.boundsInRoot.bottom - 1f,
            )
        }

        ShellTestActivity.fontScale = 1.0f
        val normal = relaunch(AppNavigationState())
        normal.shows("ATENDIMENTOS", "PREVISTO NO DIA")
        val atendimentosNormal = normal.findUnmergedText("ATENDIMENTOS")
        val previstoNormal = normal.findUnmergedText("PREVISTO NO DIA")
        confereInteiro(atendimentosNormal, "ATENDIMENTOS 1.0x")
        confereInteiro(previstoNormal, "PREVISTO NO DIA 1.0x")
        assertEquals("ATENDIMENTOS deve ficar em 1 linha em 1.0x", 1, layoutMedido(atendimentosNormal).lineCount)
        assertTrue(
            "em 1.0x ATENDIMENTOS e PREVISTO NO DIA continuam lado a lado: atendimentos=${atendimentosNormal.boundsInRoot}, previsto=${previstoNormal.boundsInRoot}",
            previstoNormal.boundsInRoot.left >= atendimentosNormal.boundsInRoot.right - 1f &&
                abs(previstoNormal.boundsInRoot.top - atendimentosNormal.boundsInRoot.top) < 4f,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h360dp-xhdpi")
    @Test
    fun `service sheet at fontScale 1_5x on small screen scrolls to first error on first and second tap keeping sheet on screen`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte tesoura", 30, 4_000L))
        }
        ShellTestActivity.fontScale = 1.5f
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços")
        activity.clickByContentDescription("Adicionar serviço")
        activity.shows("Novo serviço", "Nome do serviço", "Adicionar serviço")
        repeat(4) { settle() }

        // 1º toque sem nome após rolar até o fim: leva até o campo e a mensagem, mantendo a folha aberta dentro da tela.
        activity.scrollToBottom(useTopWindow = true)
        val areaAntes1 = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x antes do 1º toque")
        assertForaPeloTopo(activity.findTextField("Nome do serviço"), areaAntes1, "nome 1.5x antes do 1º toque")

        activity.click("Adicionar serviço")
        repeat(4) { settle() }
        val areaApos1 = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x após 1º toque")
        activity.shows("Novo serviço", "Informe o nome do serviço.")
        assertInteiroNaArea(activity.findTextField("Nome do serviço"), areaApos1, "campo nome 1.5x 1º toque")
        activity.assertErroInteiroNaArea("Informe o nome do serviço.", areaApos1, onlyTopWindow = true, onde = "erro nome 1.5x 1º toque")

        // 2º toque com o erro já aceso, depois de rolar de volta para o fim.
        activity.scrollToBottom(useTopWindow = true)
        val areaAntes2 = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x antes do 2º toque")
        assertForaPeloTopo(activity.findTextField("Nome do serviço"), areaAntes2, "nome 1.5x antes do 2º toque")

        activity.click("Adicionar serviço")
        repeat(4) { settle() }
        val areaApos2 = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x após 2º toque")
        assertInteiroNaArea(activity.findTextField("Nome do serviço"), areaApos2, "campo nome 1.5x 2º toque")
        activity.assertErroInteiroNaArea("Informe o nome do serviço.", areaApos2, onlyTopWindow = true, onde = "erro nome 1.5x 2º toque")

        // Prioridade: nome repetido + duração inválida + preço inválido -> leva primeiro para o nome.
        activity.setFieldText("Nome do serviço", "Corte tesoura")
        activity.setFieldText("Duração em minutos", "0")
        activity.setFieldText("Preço em reais", "abc")
        activity.scrollToBottom(useTopWindow = true)
        val areaAntesDup = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x antes do nome repetido")
        assertForaPeloTopo(activity.findTextField("Nome do serviço"), areaAntesDup, "nome repetido antes do toque")

        activity.click("Adicionar serviço")
        repeat(4) { settle() }
        val areaAposDup = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x após nome repetido")
        assertInteiroNaArea(activity.findTextField("Nome do serviço"), areaAposDup, "campo nome repetido 1.5x")
        activity.assertErroInteiroNaArea("Já existe um serviço com esse nome.", areaAposDup, onlyTopWindow = true, onde = "erro nome repetido 1.5x")

        // Nome válido, duração e preço inválidos -> leva para a duração.
        activity.setFieldText("Nome do serviço", "Hidratação capilar")
        activity.scrollToBottom(useTopWindow = true)
        activity.click("Adicionar serviço")
        repeat(4) { settle() }
        val areaAposDur = activity.assertFolhaAbertaEDentroDaTela("serviço 1.5x após erro de duração")
        assertInteiroNaArea(activity.findTextField("Duração em minutos"), areaAposDur, "campo duração 1.5x")
        activity.assertErroInteiroNaArea(
            "Informe um valor entre 1 e 1440 minutos.",
            areaAposDur,
            onlyTopWindow = true,
            onde = "erro duração 1.5x",
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h380dp-xhdpi")
    @Test
    fun `service sheet at fontScale 2_0x shows full error message height for name and price keeping sheet on screen`() {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Barba tradicional", 30, 3_500L))
        }
        ShellTestActivity.fontScale = 2.0f
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Barba tradicional")

        // 1) Novo serviço sem nome em 2.0x: 1º e 2º toque com altura inteira da mensagem visível.
        activity.clickByContentDescription("Adicionar serviço")
        activity.shows("Novo serviço", "Adicionar serviço")
        repeat(4) { settle() }

        for (vez in listOf("1º toque", "2º toque")) {
            activity.scrollToBottom(useTopWindow = true)
            val areaAntes = activity.assertFolhaAbertaEDentroDaTela("serviço 2.0x $vez antes")
            assertForaPeloTopo(activity.findTextField("Nome do serviço"), areaAntes, "nome 2.0x $vez antes")

            activity.click("Adicionar serviço")
            repeat(4) { settle() }
            val areaApos = activity.assertFolhaAbertaEDentroDaTela("serviço 2.0x $vez após")
            assertInteiroNaArea(activity.findTextField("Nome do serviço"), areaApos, "campo nome 2.0x $vez")
            activity.assertErroInteiroNaArea(
                "Informe o nome do serviço.",
                areaApos,
                onlyTopWindow = true,
                onde = "erro nome 2.0x $vez",
            )
        }

        activity.click("Cancelar")
        activity.doesNotShow("Novo serviço")

        // 2) Editar serviço com duração inválida e depois preço acima do teto em 2.0x: saem pelo topo e voltam com erro inteiro.
        activity.click("Barba tradicional")
        activity.shows("Editar serviço", "Salvar serviço")
        repeat(4) { settle() }
        activity.setFieldText("Duração em minutos", "0")
        activity.setFieldText("Preço em reais", "100000,00")

        activity.scrollToBottom(useTopWindow = true)
        val areaAntesDur = activity.assertFolhaAbertaEDentroDaTela("duração 2.0x antes")
        assertForaPeloTopo(activity.findTextField("Duração em minutos"), areaAntesDur, "duração 2.0x antes")

        activity.click("Salvar serviço")
        repeat(4) { settle() }
        val areaAposDur = activity.assertFolhaAbertaEDentroDaTela("duração 2.0x após")
        assertInteiroNaArea(activity.findTextField("Duração em minutos"), areaAposDur, "campo duração 2.0x")
        activity.assertErroInteiroNaArea(
            "Informe um valor entre 1 e 1440 minutos.",
            areaAposDur,
            onlyTopWindow = true,
            onde = "erro duração 2.0x",
        )

        // Corrige duração: agora o primeiro erro é o preço.
        activity.setFieldText("Duração em minutos", "30")

        for (vez in listOf("1º toque", "2º toque")) {
            activity.scrollToBottom(useTopWindow = true)
            val areaAntes = activity.assertFolhaAbertaEDentroDaTela("preço 2.0x $vez antes")
            assertForaPeloTopo(activity.findTextField("Preço em reais"), areaAntes, "preço 2.0x $vez antes")

            activity.click("Salvar serviço")
            repeat(4) { settle() }
            val areaApos = activity.assertFolhaAbertaEDentroDaTela("preço 2.0x $vez após")
            assertInteiroNaArea(activity.findTextField("Preço em reais"), areaApos, "campo preço 2.0x $vez")
            activity.assertErroInteiroNaArea(
                "O preço máximo é R$ 99.999,99.",
                areaApos,
                onlyTopWindow = true,
                onde = "erro preço 2.0x $vez",
            )
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h320dp-xhdpi")
    @Test
    fun `new professional sheet at fontScale 2_0x on small screen scrolls to name error on first and second tap keeping sheet on screen`() {
        ShellTestActivity.fontScale = 2.0f
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Serviços", "Equipe")
        activity.clickByContentDescription("Adicionar profissional")
        activity.shows("Novo profissional", "Adicionar profissional")
        repeat(4) { settle() }

        for (vez in listOf("1º toque", "2º toque")) {
            activity.scrollToBottom(useTopWindow = true)
            val areaAntes = activity.assertFolhaAbertaEDentroDaTela("novo profissional 2.0x $vez antes")
            assertForaPeloTopo(activity.findTextField("Nome do profissional"), areaAntes, "nome pro 2.0x $vez antes")

            activity.click("Adicionar profissional")
            repeat(4) { settle() }
            val areaApos = activity.assertFolhaAbertaEDentroDaTela("novo profissional 2.0x $vez após")
            activity.shows("Novo profissional")
            assertInteiroNaArea(activity.findTextField("Nome do profissional"), areaApos, "campo nome pro 2.0x $vez")
            activity.assertErroInteiroNaArea(
                "Informe o nome do profissional.",
                areaApos,
                onlyTopWindow = true,
                onde = "erro nome pro 2.0x $vez",
            )
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h420dp-xhdpi")
    @Test
    fun `professional detail at fontScale 2_0x scrolls back to name field and full error message on first and second tap`() {
        runBlocking {
            db.dao().saveProfessional(ProfessionalEntity("p1", "Fábio Monteiro"))
        }
        ShellTestActivity.fontScale = 2.0f
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)))
        activity.shows("Fábio Monteiro")
        activity.click("Fábio Monteiro")
        activity.shows("Nome do profissional", "Salvar nome", "Jornada semanal")
        activity.setFieldText("Nome do profissional", "", onlyTopWindow = false)

        for (vez in listOf("1º toque", "2º toque")) {
            val areaAntes = findVerticalScrollable(roots(activity).first()).boundsInRoot
            val campoAntes = activity.findTextField("Nome do profissional", onlyTopWindow = false)
            val distancia = (campoAntes.boundsInRoot.bottom - areaAntes.top + 16f).coerceAtLeast(160f)
            activity.scrollVerticallyBy(distancia, useTopWindow = false)
            val areaRolada = findVerticalScrollable(roots(activity).first()).boundsInRoot
            assertForaPeloTopo(
                activity.findTextField("Nome do profissional", onlyTopWindow = false),
                areaRolada,
                "detalhe pro 2.0x $vez antes",
            )

            activity.click("Salvar nome")
            repeat(4) { settle() }
            val areaApos = findVerticalScrollable(roots(activity).first()).boundsInRoot
            assertInteiroNaArea(
                activity.findTextField("Nome do profissional", onlyTopWindow = false),
                areaApos,
                "campo detalhe pro 2.0x $vez",
            )
            activity.assertErroInteiroNaArea(
                "Informe o nome do profissional.",
                areaApos,
                onlyTopWindow = false,
                onde = "erro detalhe pro 2.0x $vez",
            )
        }
    }

    @Test
    fun `instalacao funcionamento row stacks trailing label at 1_5x and 2_0x without breaking words and keeps it beside at 1_0x`() {
        for (escala in listOf(1.5f, 2.0f)) {
            ShellTestActivity.fontScale = escala
            val activity = if (controller == null) {
                launch(AppNavigationState().navigate(Destination.Instalacao))
            } else {
                relaunch(AppNavigationState().navigate(Destination.Instalacao))
            }
            activity.shows("Instalação", "Funcionamento", "Diagnóstico e fuso horário", "Atenção")
            activity.scrollUntilVisible("Cópia de segurança")
            val linha = findClickableInTopWindow(activity, "Funcionamento")
            val titulo = activity.findUnmergedTextInside("Funcionamento", linha)
            val subtitulo = activity.findUnmergedTextInside("Diagnóstico e fuso horário", linha)
            val status = activity.findUnmergedTextInside("Atenção", linha)
            confereInteiro(titulo, "Funcionamento ${escala}x")
            confereInteiro(subtitulo, "subtítulo Funcionamento ${escala}x")
            confereInteiro(status, "rótulo Atenção ${escala}x")
            assertTrue(
                "em ${escala}x o rótulo desce abaixo do subtítulo: subtitulo=${subtitulo.boundsInRoot}, status=${status.boundsInRoot}",
                status.boundsInRoot.top >= subtitulo.boundsInRoot.bottom - 1f,
            )
        }

        ShellTestActivity.fontScale = 1.0f
        val normal = relaunch(AppNavigationState().navigate(Destination.Instalacao))
        normal.shows("Funcionamento", "Diagnóstico e fuso horário", "Atenção")
        normal.scrollUntilVisible("Cópia de segurança")
        val linhaNormal = findClickableInTopWindow(normal, "Funcionamento")
        val tituloNormal = normal.findUnmergedTextInside("Funcionamento", linhaNormal)
        val subtituloNormal = normal.findUnmergedTextInside("Diagnóstico e fuso horário", linhaNormal)
        val statusNormal = normal.findUnmergedTextInside("Atenção", linhaNormal)
        confereInteiro(tituloNormal, "Funcionamento 1.0x")
        confereInteiro(subtituloNormal, "subtítulo Funcionamento 1.0x")
        confereInteiro(statusNormal, "rótulo Atenção 1.0x")
        assertTrue(
            "em 1.0x Atenção continua ao lado de Funcionamento: titulo=${tituloNormal.boundsInRoot}, status=${statusNormal.boundsInRoot}",
            statusNormal.boundsInRoot.left >= tituloNormal.boundsInRoot.right - 1f &&
                statusNormal.boundsInRoot.top < subtituloNormal.boundsInRoot.bottom,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `instalacao funcionamento row keeps title subtitle and trailing label whole at 1_5x on 320dp`() {
        ShellTestActivity.fontScale = 1.5f
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows("Instalação", "Funcionamento", "Diagnóstico e fuso horário", "Atenção")
        activity.scrollUntilVisible("Cópia de segurança")
        val linha = findClickableInTopWindow(activity, "Funcionamento")
        val titulo = activity.findUnmergedTextInside("Funcionamento", linha)
        val subtitulo = activity.findUnmergedTextInside("Diagnóstico e fuso horário", linha)
        val status = activity.findUnmergedTextInside("Atenção", linha)
        confereInteiro(titulo, "Funcionamento 320dp 1.5x")
        confereInteiro(subtitulo, "subtítulo Funcionamento 320dp 1.5x")
        confereInteiro(status, "rótulo Atenção 320dp 1.5x")
        assertTrue(
            "em 320dp/1.5x o rótulo desce abaixo do subtítulo: subtitulo=${subtitulo.boundsInRoot}, status=${status.boundsInRoot}",
            status.boundsInRoot.top >= subtitulo.boundsInRoot.bottom - 1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `trocar cliente keeps title subtitle and search hint whole at 2_0x on 320dp`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                for (index in 2..9) {
                    db.dao().saveClient(ClientEntity("c$index", "Helena $index", ""))
                }
                db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique"))
                db.dao().saveService(ServiceEntity("s1", "Corte completo", 30, 5_000L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.scrollUntilVisible("Gerson Almeida")
            activity.clickByDescriptionContaining("Gerson Almeida")
            activity.click("Trocar cliente")

            val subtitulo = "Gerson Almeida · Corte completo · Henrique"
            activity.shows("Trocar cliente", subtitulo)
            assertTrue(
                "dica comprida não deve aparecer em 320dp 2.0x",
                unmergedRoots(activity).asReversed().flatMap { it.walk().toList() }.none { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome" }
                },
            )
            confereInteiro(activity.findUnmergedText("Trocar cliente"), "título Trocar cliente 320dp 2.0x")
            confereInteiro(activity.findUnmergedText(subtitulo), "subtítulo Trocar cliente 320dp 2.0x")
            confereInteiro(activity.findUnmergedText("Buscar"), "dica busca Trocar cliente 320dp 2.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `trocar cliente keeps single line title and full search hint at 1_0x on 360dp`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                for (index in 2..9) {
                    db.dao().saveClient(ClientEntity("c$index", "Helena $index", ""))
                }
                db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique"))
                db.dao().saveService(ServiceEntity("s1", "Corte completo", 30, 5_000L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
            }
            ShellTestActivity.fontScale = 1.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Gerson Almeida")
            activity.clickByDescriptionContaining("Gerson Almeida")
            activity.click("Trocar cliente")

            activity.shows("Trocar cliente")
            val titulo = activity.findUnmergedText("Trocar cliente")
            confereInteiro(titulo, "título Trocar cliente 360dp 1.0x")
            assertEquals("título Trocar cliente em 1 linha em 1.0x", 1, layoutMedido(titulo).lineCount)
            confereInteiro(activity.findUnmergedText("Buscar por nome"), "dica busca Trocar cliente 360dp 1.0x")
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `ver exemplo header stacks Mostrar tudo at 1_5x and 2_0x without cutting Seu cliente or online and keeps it beside at 1_0x`() {
        for (escala in listOf(1.5f, 2.0f)) {
            ShellTestActivity.fontScale = escala
            val activity = if (controller == null) {
                launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
            } else {
                relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
            }
            activity.shows("Ver exemplo")
            activity.click("Ver exemplo")
            activity.shows("Seu cliente", "online", "Mostrar tudo")

            val density = activity.resources.displayMetrics.density
            val seuCliente = activity.findUnmergedText("Seu cliente")
            val online = activity.findUnmergedText("online")
            val mostrarText = activity.findUnmergedText("Mostrar tudo")
            confereInteiro(seuCliente, "Seu cliente ${escala}x")
            confereInteiro(online, "online ${escala}x")
            confereInteiro(mostrarText, "Mostrar tudo ${escala}x")

            val mostrarBtn = findClickableInTopWindow(activity, "Mostrar tudo")
            assertTrue("Mostrar tudo >= 48dp", mostrarBtn.size.height / density >= 47.5f)
            assertTrue(
                "em ${escala}x Mostrar tudo desce abaixo do cabeçalho: online=${online.boundsInRoot}, mostrar=${mostrarBtn.boundsInRoot}",
                mostrarBtn.boundsInRoot.top >= online.boundsInRoot.bottom - 1f,
            )
            activity.click("Mostrar tudo")
            activity.doesNotShow("Mostrar tudo")
        }

        ShellTestActivity.fontScale = 1.0f
        val normal = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        normal.shows("Ver exemplo")
        normal.click("Ver exemplo")
        normal.shows("Seu cliente", "online", "Mostrar tudo")
        val seuClienteNormal = normal.findUnmergedText("Seu cliente")
        val onlineNormal = normal.findUnmergedText("online")
        val mostrarNormal = normal.findUnmergedText("Mostrar tudo")
        confereInteiro(seuClienteNormal, "Seu cliente 1.0x")
        confereInteiro(onlineNormal, "online 1.0x")
        confereInteiro(mostrarNormal, "Mostrar tudo 1.0x")
        val mostrarBtnNormal = findClickableInTopWindow(normal, "Mostrar tudo")
        assertTrue(
            "em 1.0x Mostrar tudo continua ao lado de Seu cliente: cliente=${seuClienteNormal.boundsInRoot}, mostrar=${mostrarBtnNormal.boundsInRoot}",
            mostrarBtnNormal.boundsInRoot.left >= seuClienteNormal.boundsInRoot.right - 1f &&
                mostrarBtnNormal.boundsInRoot.top < onlineNormal.boundsInRoot.bottom,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `ver exemplo header keeps Seu cliente online and Mostrar tudo whole at 2_0x on 320dp`() {
        ShellTestActivity.fontScale = 2.0f
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.MENSAGENS)))
        activity.shows("Ver exemplo")
        activity.click("Ver exemplo")
        activity.shows("Seu cliente", "online", "Mostrar tudo")

        val seuCliente = activity.findUnmergedText("Seu cliente")
        val online = activity.findUnmergedText("online")
        val mostrarText = activity.findUnmergedText("Mostrar tudo")
        confereInteiro(seuCliente, "Seu cliente 320dp 2.0x")
        confereInteiro(online, "online 320dp 2.0x")
        confereInteiro(mostrarText, "Mostrar tudo 320dp 2.0x")
        val mostrarBtn = findClickableInTopWindow(activity, "Mostrar tudo")
        assertTrue(
            "em 320dp/2.0x Mostrar tudo desce abaixo do cabeçalho: online=${online.boundsInRoot}, mostrar=${mostrarBtn.boundsInRoot}",
            mostrarBtn.boundsInRoot.top >= online.boundsInRoot.bottom - 1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `trocar cliente keeps section label and current client row with atual badge whole at 2_0x on 320dp`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveClient(ClientEntity("c2", "Helena Dias", "34993330002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
            }
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.scrollUntilVisible("Gerson Almeida")
            activity.clickByDescriptionContaining("Gerson Almeida")
            activity.click("Trocar cliente")

            activity.shows("ESCOLHA O CLIENTE")
            confereInteiro(activity.scrollUntilVisible("ESCOLHA O CLIENTE"), "rótulo ESCOLHA O CLIENTE 320dp 2.0x")

            val atual = activity.scrollUntilVisible("atual")
            val nome = activity.findUnmergedText("Gerson Almeida")
            val phone = activity.findUnmergedText("(34) 99333-0001")
            confereInteiro(nome, "nome cliente atual 320dp 2.0x")
            confereInteiro(phone, "telefone cliente atual 320dp 2.0x")
            confereInteiro(atual, "selo atual 320dp 2.0x")
            assertTrue(
                "em 320dp/2.0x o selo atual desce abaixo do telefone: phone=${phone.boundsInRoot}, atual=${atual.boundsInRoot}",
                atual.boundsInRoot.top >= phone.boundsInRoot.bottom - 1f,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `trocar cliente keeps atual badge beside current client at 1_0x on 360dp`() {
        val day = LocalDate.of(2031, 2, 12)
        val fakeNow = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
        val start12 = LocalDateTime.of(day, LocalTime.of(12, 0)).atZone(zone).toInstant().toEpochMilli()
        agendaNowEpochMs = { fakeNow }
        try {
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Gerson Almeida", "34993330001"))
                db.dao().saveClient(ClientEntity("c2", "Helena Dias", "34993330002"))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Henrique"))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 5_000L))
                db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start12, start12 + 1_800_000L, "CONFIRMED"))
            }
            ShellTestActivity.fontScale = 1.0f
            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.AGENDA)))
            activity.showsInDescription("Gerson Almeida")
            activity.clickByDescriptionContaining("Gerson Almeida")
            activity.click("Trocar cliente")

            activity.shows("ESCOLHA O CLIENTE", "Gerson Almeida", "(34) 99333-0001", "atual")
            val nome = activity.findUnmergedText("Gerson Almeida")
            val phone = activity.findUnmergedText("(34) 99333-0001")
            val atual = activity.findUnmergedText("atual")
            confereInteiro(nome, "nome cliente atual 360dp 1.0x")
            confereInteiro(phone, "telefone cliente atual 360dp 1.0x")
            confereInteiro(atual, "selo atual 360dp 1.0x")
            assertTrue(
                "em 1.0x o selo atual continua ao lado do cliente: nome=${nome.boundsInRoot}, atual=${atual.boundsInRoot}",
                atual.boundsInRoot.left >= nome.boundsInRoot.right - 1f &&
                    atual.boundsInRoot.top < phone.boundsInRoot.bottom,
            )
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `robot toggle row subtitle with desconectado does not split words at 2_0x on 320dp`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        var pastaDeChaves: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            pastaDeChaves = File(context.cacheDir, "test-keys-letra-${System.nanoTime()}").apply { mkdirs() }
            val chaves = TestKeys(pastaDeChaves)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val token = chaves.issuer().issue(deviceId)
            ActivationRuntime.setForTest(
                ActivationController(
                    store = MemoryActivationStore(token),
                    verifier = chaves.verifier,
                    deviceId = { deviceId },
                ),
            )
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            val info = PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
            }
            shadowOf(context.packageManager).installPackage(info)
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(false)

            val subtitulo = "Serviço desconectado · toque para ver o passo a passo"
            ShellTestActivity.fontScale = 2.0f
            val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
            activity.shows("Instalação", "Robô ligado", subtitulo, "Pausar robô agora")
            activity.scrollUntilVisible("Pausar robô agora")

            val titulo = activity.findUnmergedText("Robô ligado")
            // A frase também aparece no checklist acima: pega especificamente a que está abaixo do título "Robô ligado".
            val subtituloToggle = unmergedRoots(activity).last().walk().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == subtitulo &&
                    node.boundsInRoot.top >= titulo.boundsInRoot.bottom - 1f
            } ?: error("subtítulo '$subtitulo' de RobotToggleRow não encontrado abaixo de 'Robô ligado'")
            confereInteiro(titulo, "Robô ligado 320dp 2.0x")
            confereInteiro(subtituloToggle, "subtítulo RobotToggleRow 320dp 2.0x")
        } finally {
            ActivationRuntime.resetForTest()
            settings.clearLocalData()
            settings.setListenerConnected(false)
            pastaDeChaves?.deleteRecursively()
        }
    }
}
