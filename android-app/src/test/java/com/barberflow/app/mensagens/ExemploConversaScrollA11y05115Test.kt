package com.barberflow.app.mensagens

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.conversation.ConversationStyles
import com.barberflow.app.ui.ClientesHarness
import com.barberflow.app.ui.FreshSandboxRunner
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Regressões do lote 0.5.115-exemplo-scroll-e-a11y:
 * - Scroll unificado com lastScrolledRevealedCount (rememberSaveable) + laidOutCount/laidOutPreset via onPlaced.
 * - Deduplicação TalkBack nos balões de ExemploConversaDialog (ContentDescription completa e Text vazio).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ExemploConversaScrollA11y05115Test : ClientesHarness() {

    private fun baloesNaTela(): List<SemanticsNode> =
        roots().last().walk().filter { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it.startsWith("Cliente: ") || it.startsWith("Robô: ") }
        }.toList()

    private fun rolavelVertical(): SemanticsNode =
        roots().last().walk().first { node ->
            node.config.contains(SemanticsActions.ScrollBy) &&
                node.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }

    private fun contemTexto(raiz: SemanticsNode, texto: String): Boolean =
        raiz.walk().any { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
        }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun findRootInView(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findRootInView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun flushDialogLayout() {
        shadowOf(Looper.getMainLooper()).idle()
        val views = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        views.filter { it.isAttachedToWindow }.mapNotNull { findRootInView(it) }.forEach {
            it.measureAndLayoutForTest()
        }
    }

    private fun avancarAteBaloes(minBaloes: Int) {
        var tentativas = 0
        while (baloesNaTela().size < minBaloes && tentativas++ < 40) {
            settle()
        }
        flushDialogLayout()
        assertTrue(
            "esperava ao menos $minBaloes balões; vieram ${baloesNaTela().size}",
            baloesNaTela().size >= minBaloes,
        )
    }

    private fun avancarAteFimDaAnimacao() {
        var tentativas = 0
        while ((baloesNaTela().size < 14 || texts().any { it == "Mostrar tudo" }) && tentativas++ < 60) {
            settle()
        }
        repeat(2) {
            settle()
            flushDialogLayout()
        }
        assertEquals("animação deveria revelar os 14 balões", 14, baloesNaTela().size)
        assertFalse("Mostrar tudo deve sumir ao fim dos 14 balões", texts().any { it == "Mostrar tudo" })
    }

    private fun rolarAteTopo() {
        repeat(20) {
            val lista = rolavelVertical()
            val eixo = lista.config[SemanticsProperties.VerticalScrollAxisRange]
            val atual = eixo.value()
            if (atual <= 1f) return
            lista.config[SemanticsActions.ScrollBy].action!!.invoke(0f, -(atual + 500f))
            settle()
            flushDialogLayout()
        }
        val final = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue("scroll deveria chegar ao topo; atual=$final", final <= 1f)
    }

    @Test
    fun `troca para estilo mais curto mid-animation mantem scroll coerente e revela ate o fim`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = ConversationStyles.PADRAO,
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        avancarAteBaloes(minBaloes = 7)
        val contagemAntes = baloesNaTela().size
        assertTrue("deveria seguir em animação antes da troca; contagem=$contagemAntes", contagemAntes < 14)
        assertTrue(texts().any { it == "Mostrar tudo" })

        val eixoAntes = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("com $contagemAntes balões a lista deve rolar; max=${eixoAntes.maxValue()}", eixoAntes.maxValue() > 0f)
        assertTrue(
            "scroll deveria acompanhar o balão revelado (val=${eixoAntes.value()}, max=${eixoAntes.maxValue()})",
            eixoAntes.value() >= eixoAntes.maxValue() - 1f,
        )

        clicar("Curto e direto")
        flushDialogLayout()

        val contagemDepois = baloesNaTela().size
        assertTrue("troca mid-animation não deve pular para o fim; contagem=$contagemDepois", contagemDepois < 14)
        assertTrue("Mostrar tudo deve seguir visível mid-animation", texts().any { it == "Mostrar tudo" })
        val descsAposTroca = descriptions()
        assertTrue(
            "conteúdo deveria trocar para o estilo Curto e direto; descrições=$descsAposTroca",
            descsAposTroca.any { it.startsWith("Robô: ") && (it.contains("Vamos agendar.") || it.contains("Prazer, Carla.")) },
        )
        val eixoDepois = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(
            "scroll após troca não pode ultrapassar maxValue (val=${eixoDepois.value()}, max=${eixoDepois.maxValue()})",
            eixoDepois.value() <= eixoDepois.maxValue() + 0.5f,
        )
        assertTrue(
            "scroll após troca deve seguir no fim dos balões revelados (val=${eixoDepois.value()}, max=${eixoDepois.maxValue()})",
            eixoDepois.value() >= eixoDepois.maxValue() - 1f,
        )

        avancarAteFimDaAnimacao()
        assertTrue(
            "último balão deve ser do estilo Curto e direto",
            descriptions().any { it.contains("confirmado! Até lá.") },
        )
        val eixoFinal = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("fim da conversa precisa rolar; max=${eixoFinal.maxValue()}", eixoFinal.maxValue() > 0f)
        assertTrue(
            "scroll deveria terminar no fim após os 14 balões (val=${eixoFinal.value()}, max=${eixoFinal.maxValue()})",
            eixoFinal.value() >= eixoFinal.maxValue() - 1f,
        )
    }

    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    @Test
    fun `rotacao paisagem para retrato mid-animation preserva progresso e continua rolando ate o fim`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = ConversationStyles.PADRAO,
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        avancarAteBaloes(minBaloes = 6)
        val contagemAntes = baloesNaTela().size
        assertTrue("paisagem deveria estar mid-animation; contagem=$contagemAntes", contagemAntes < 14)
        assertTrue(texts().any { it == "Mostrar tudo" })
        assertTrue(
            "em paisagem o painel inferior fica dentro do scroll",
            contemTexto(rolavelVertical(), "Usar este estilo"),
        )

        RuntimeEnvironment.setQualifiers("w360dp-h800dp-port-xhdpi")
        recriar()
        flushDialogLayout()

        val contagemAposRotacao = baloesNaTela().size
        assertTrue(
            "rotação deve preservar progresso (antes=$contagemAntes, depois=$contagemAposRotacao)",
            contagemAposRotacao >= contagemAntes && contagemAposRotacao < 14,
        )
        assertTrue("Mostrar tudo deve seguir visível após rotação mid-animation", texts().any { it == "Mostrar tudo" })
        assertFalse(
            "em retrato o painel inferior deve ficar fixo fora do scroll",
            contemTexto(rolavelVertical(), "Usar este estilo"),
        )

        avancarAteFimDaAnimacao()
        val eixoFinal = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("retrato com 14 balões deve rolar; max=${eixoFinal.maxValue()}", eixoFinal.maxValue() > 0f)
        assertTrue(
            "scroll em retrato deve chegar ao fim após rotação (val=${eixoFinal.value()}, max=${eixoFinal.maxValue()})",
            eixoFinal.value() >= eixoFinal.maxValue() - 1f,
        )
    }

    @Test
    fun `rolar ao topo apos os 14 baloes e trocar para Formal nao rola de volta para baixo`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = ConversationStyles.PADRAO,
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        avancarAteFimDaAnimacao()

        val eixoFimPadrao = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("conversa completa deve ter overflow vertical; max=${eixoFimPadrao.maxValue()}", eixoFimPadrao.maxValue() > 0f)
        assertTrue(
            "animação completa deve terminar no fim (val=${eixoFimPadrao.value()}, max=${eixoFimPadrao.maxValue()})",
            eixoFimPadrao.value() >= eixoFimPadrao.maxValue() - 1f,
        )

        rolarAteTopo()
        clicar("Formal")
        repeat(2) {
            settle()
            flushDialogLayout()
        }

        assertTrue(
            "deveria exibir textos do estilo Formal",
            descriptions().any { it.contains("Que bom ter você no nosso salão.") },
        )
        val eixoFormal = rolavelVertical().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(
            "trocar para Formal após rolar ao topo não pode puxar scroll de volta para baixo (val=${eixoFormal.value()}, max=${eixoFormal.maxValue()})",
            eixoFormal.value() <= 1f,
        )
    }

    @Test
    fun `WhatsAppConversationBubble dedup TalkBack expoe contentDescription completa e zera Text`() {
        mostrar {
            ExemploConversaDialog(
                initialStylePresetId = ConversationStyles.PADRAO,
                busy = false,
                onUseStyle = {},
                onDismiss = {},
                hoje = LocalDate.of(2026, 9, 16),
            )
        }
        if (texts().any { it == "Mostrar tudo" }) {
            clicar("Mostrar tudo")
        }

        val baloes = baloesNaTela()
        assertEquals(14, baloes.size)
        for (balao in baloes) {
            val desc = balao.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().single()
            val textos = balao.config.getOrNull(SemanticsProperties.Text).orEmpty()
            assertTrue("balão precisa de contentDescription preenchida", desc.isNotBlank())
            assertTrue(
                "balão não deve duplicar Text na árvore mesclada: desc='$desc' textos=$textos",
                textos.isEmpty(),
            )
        }

        val descricoes = descriptions()
        assertTrue(descricoes.any { it == "Cliente: Oi, 10:00" })
        assertTrue(
            "balão de escolha do dia deve verbalizar datas por extenso na contentDescription",
            descricoes.any {
                it.startsWith("Robô: ") &&
                    it.contains("Amanhã 17 de setembro") &&
                    it.contains("sexta-feira, 18 de setembro") &&
                    it.contains("sábado, 19 de setembro")
            },
        )

        val textosProibidos = setOf("Oi", "Carla", "10:00", "10:01", "10:02", "10:03", "✓✓")
        assertTrue(
            "árvore mesclada não pode expor texto, hora nem checkmark dos balões",
            texts().none { it in textosProibidos || it.contains("✓✓") },
        )
        assertTrue(
            "árvore sem mesclar não pode expor Text dos balões",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty()
                    .any { it.text in textosProibidos || it.text.contains("✓✓") }
            },
        )
    }
}
