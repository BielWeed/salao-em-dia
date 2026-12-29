package com.barberflow.app.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.mensagens.ExemploConversaDialog
import java.time.LocalDate
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de rolagem automática de [ExemploConversaDialog] (lote 0.5.112):
 * - Aguarda o próximo frame (`withFrameNanos`) após cada novo balão antes de chamar `animateScrollTo(maxValue)`,
 *   garantindo que o 14º balão ("Horário confirmado") fique visível no viewport ao fim da animação.
 * - Mantém o `LaunchedEffect` chaveado apenas em `revealedCount`, evitando sequestrar o scroll ao trocar de estilo.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class ExemploConversaScroll05112Test : ClientesHarness() {
    override val desabilitarAnimacoes: Boolean = false

    private fun janela(): SemanticsNode = roots().last()

    private fun viewportConversa(): SemanticsNode =
        janela().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.ScrollBy) &&
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        } ?: error("container verticalmente rolável da conversa não encontrado")

    private fun viewportBounds(): Rect = viewportConversa().boundsInRoot

    private fun revelarTodosOsBaloesPeloRelogio() {
        var passos = 0
        while (texts().any { it == "Mostrar tudo" } && passos < 40) {
            settle()
            passos++
        }
        naoMostra("Mostrar tudo")
        // Aguarda withFrameNanos + animateScrollTo após o último balão ser revelado.
        repeat(6) { settle() }
    }

    private fun rolarParaOTopo() {
        repeat(6) {
            val rolavel = viewportConversa()
            val atual = rolavel.config[SemanticsProperties.VerticalScrollAxisRange].value()
            if (atual <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, -atual)
            settle()
        }
    }

    @Test(timeout = 30_000)
    fun `animacao revela os 14 baloes e rola ate o ultimo balao ficar visivel no viewport`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        mostra("Exemplo de conversa", "Mostrar tudo")
        revelarTodosOsBaloesPeloRelogio()

        val janelaBounds = janela().boundsInRoot
        val viewport = viewportBounds()
        val ultimoBalao = allNodes().lastOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains("Horário confirmado") }
        } ?: error("último balão ('Horário confirmado') não encontrado; textos=${texts()}")
        val balaoBounds = ultimoBalao.boundsInRoot
        assertTrue(
            "último balão deve estar visível dentro do viewport e da janela " +
                "(balao=$balaoBounds, viewport=$viewport, janela=$janelaBounds)",
            balaoBounds.height > 0f &&
                balaoBounds.bottom <= viewport.bottom + 1f &&
                balaoBounds.bottom <= janelaBounds.bottom + 1f,
        )
    }

    @Test(timeout = 30_000)
    fun `apos revelar todos os baloes e rolar para o topo clicar em Formal nao sequestra scroll`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = "",
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        revelarTodosOsBaloesPeloRelogio()
        rolarParaOTopo()
        val scrollNoTopo = viewportConversa().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue("scroll deveria estar no topo antes de trocar estilo (scroll=$scrollNoTopo)", scrollNoTopo <= 1f)

        clicar("Formal")
        repeat(6) { settle() }

        assertTrue(
            "estilo Formal deveria estar aplicado após clique no chip",
            texts().any { it.contains("Que bom ter você no nosso salão.") },
        )
        val viewport = viewportBounds()
        val primeiroBalao = nodeWithText("Oi")
        val balaoBounds = primeiroBalao.boundsInRoot
        assertTrue(
            "primeiro balão ('Oi') deve continuar visível no topo do viewport após trocar estilo " +
                "(balao=$balaoBounds, viewport=$viewport)",
            balaoBounds.height > 0f &&
                balaoBounds.top >= viewport.top - 1f &&
                balaoBounds.bottom <= viewport.bottom + 1f,
        )
    }
}
