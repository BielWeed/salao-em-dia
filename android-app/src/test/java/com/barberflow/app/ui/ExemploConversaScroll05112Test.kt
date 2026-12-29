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
        val scrollRange = viewportConversa().config[SemanticsProperties.VerticalScrollAxisRange]
        val ultimoBalao = janela().walk().lastOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it.contains("Horário confirmado") }
        } ?: error(
            "último balão ('Horário confirmado') não encontrado; descrições=${descriptions()}",
        )
        val unclippedTop = ultimoBalao.positionInRoot.y
        val unclippedBottom = unclippedTop + ultimoBalao.size.height
        assertTrue(
            "último balão deve estar visível dentro do viewport e da janela " +
                "(top=$unclippedTop, bottom=$unclippedBottom, size=${ultimoBalao.size}, " +
                "viewport=$viewport, janela=$janelaBounds, scroll=${scrollRange.value()}/${scrollRange.maxValue()})",
            ultimoBalao.size.height > 0 &&
                unclippedTop >= viewport.top - 1f &&
                unclippedBottom <= viewport.bottom + 1f &&
                unclippedBottom <= janelaBounds.bottom + 1f &&
                scrollRange.maxValue() > 0f &&
                scrollRange.value() >= scrollRange.maxValue() - 1f,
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
            descriptions().any { it.contains("Que bom ter você no nosso salão.") },
        )
        val viewport = viewportBounds()
        val scrollDepois = viewportConversa().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue(
            "scroll deveria continuar no topo após trocar estilo (scroll=$scrollDepois)",
            scrollDepois <= 1f,
        )
        val primeiroBalao = nodeWithDescription("Cliente: Oi, 10:00")
        val unclippedTop = primeiroBalao.positionInRoot.y
        val unclippedBottom = unclippedTop + primeiroBalao.size.height
        assertTrue(
            "primeiro balão ('Oi') deve continuar visível no topo do viewport após trocar estilo " +
                "(top=$unclippedTop, bottom=$unclippedBottom, size=${primeiroBalao.size}, viewport=$viewport)",
            primeiroBalao.size.height > 0 &&
                unclippedTop >= viewport.top - 1f &&
                unclippedBottom <= viewport.bottom + 1f,
        )
    }
}
