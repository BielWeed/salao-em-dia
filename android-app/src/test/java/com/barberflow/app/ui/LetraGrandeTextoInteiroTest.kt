package com.barberflow.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.abs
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
            activity.shows("Ana Paula")
            activity.click("Ana Paula")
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
}
