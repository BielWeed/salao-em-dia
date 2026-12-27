package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.contatos.ConfirmacaoDialogo
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosNegouDeVezTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.ui.shell.InstalacaoPill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class UiA11yContatosShell0593Test : ClientesHarness() {
    @Test
    fun `LinhaDePasso keeps step numbers 1 to 4 whole inside 32dp circles at 2_0x`() {
        mostrar(fontScale = 2.0f) {
            ContatosNegouDeVezTela(
                onAbrirConfiguracoes = {},
                onAgoraNao = {},
                onVoltar = {},
            )
        }
        for (numero in listOf("1", "2", "3", "4")) {
            val selo = textoSolto(numero)
            confereInteiro(selo, "LinhaDePasso $numero em 2.0x")
            val layout = layoutMedido(selo)
            val maiorLinha = layout.getLineRight(0) - layout.getLineLeft(0)
            assertEquals("LinhaDePasso $numero deve ficar em 1 linha", 1, layout.lineCount)
            // didOverflowWidth é falso positivo em Text(String) no Compose 1.7.6 (vide BotoesInteirosTest:336).
            assertFalse("LinhaDePasso $numero não pode ter reticências", layout.isLineEllipsized(0))
            assertEquals("LinhaDePasso $numero inteiro na linha 0", numero.length, layout.getLineEnd(0))
            assertTrue(
                "LinhaDePasso $numero não pode transbordar na largura desenhada: $maiorLinha",
                maiorLinha <= minOf(layout.size.width, selo.size.width) + 1f && maiorLinha <= 24f * density + 1f,
            )
            assertFalse("LinhaDePasso $numero não pode transbordar altura", layout.didOverflowHeight)
            assertTrue(
                "LinhaDePasso $numero deve caber na largura útil do círculo de 32dp: ${layout.size.width}px",
                layout.size.width <= 24f * density + 1f,
            )
            assertTrue(
                "LinhaDePasso $numero deve caber na altura útil do círculo de 32dp: ${layout.size.height}px",
                layout.size.height <= 28f * density + 1f,
            )
            assertTrue(
                "LinhaDePasso $numero não pode cortar verticalmente: lineBottom=${layout.getLineBottom(0)} no=${selo.size}",
                layout.getLineBottom(0) <= selo.size.height + 1f && selo.boundsInRoot.height > 0f,
            )
        }
    }

    @Test
    fun `FeedbackBanner enforces at least 48dp height, Button role and keeps liveRegion`() {
        for (kind in FeedbackKind.entries) {
            var dismissals = 0
            mostrar {
                FeedbackBanner(
                    message = "OK",
                    kind = kind,
                    onDismiss = { dismissals++ },
                )
            }
            val banner = clickableWithText("OK")
            val expectedRegion = if (kind == FeedbackKind.ERROR) LiveRegionMode.Assertive else LiveRegionMode.Polite
            assertTrue("FeedbackBanner $kind precisa de altura >= 48dp; veio ${banner.heightDp()}dp", banner.heightDp() >= 47.5f)
            assertEquals("FeedbackBanner $kind deve expor Role.Button", Role.Button, banner.role())
            assertEquals(
                "FeedbackBanner $kind deve preservar liveRegion=$expectedRegion",
                expectedRegion,
                banner.config.getOrNull(SemanticsProperties.LiveRegion),
            )
            tocar(banner, "FeedbackBanner $kind")
            assertEquals(1, dismissals)
            fechaHarness()
        }
    }

    @Test
    fun `InstalacaoPill exposes Button role and keeps 48dp touch height`() {
        var clicks = 0
        mostrar {
            InstalacaoPill(onClick = { clicks++ })
        }
        val pilula = clickableWithText("Instalação")
        assertEquals("InstalacaoPill deve expor Role.Button", Role.Button, pilula.role())
        assertTrue("InstalacaoPill precisa de altura >= 48dp; veio ${pilula.heightDp()}dp", pilula.heightDp() >= 47.5f)
        tocar(pilula, "InstalacaoPill")
        assertEquals(1, clicks)
    }

    @Test
    fun `ListaBotaoContorno exposes Button role and keeps 48dp touch height`() {
        var retried = 0
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Falhou,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
                onTentarDeNovo = { retried++ },
            )
        }
        val botao = clickableWithText(ContatosTextos.ERRO_LEITURA_TENTAR)
        assertEquals("ListaBotaoContorno deve expor Role.Button", Role.Button, botao.role())
        assertTrue("ListaBotaoContorno precisa de altura >= 48dp; veio ${botao.heightDp()}dp", botao.heightDp() >= 47.5f)
        tocar(botao, ContatosTextos.ERRO_LEITURA_TENTAR)
        assertEquals(1, retried)
    }

    @Test
    fun `BotaoDaCaixa inside ConfirmacaoDialogo exposes Button role for both actions`() {
        var cancelled = 0
        var confirmed = 0
        mostrar {
            ConfirmacaoDialogo(
                titulo = "Confirmar ação?",
                texto = "Deseja continuar?",
                textoExtra = null,
                cancelar = "Cancelar",
                confirmar = "Confirmar",
                perigoso = false,
                sempreEmpilhado = false,
                onCancelar = { cancelled++ },
                onConfirmar = { confirmed++ },
            )
        }
        val cancelar = clickableWithText("Cancelar")
        val confirmar = clickableWithText("Confirmar")
        assertEquals("BotaoDaCaixa Cancelar deve expor Role.Button", Role.Button, cancelar.role())
        assertEquals("BotaoDaCaixa Confirmar deve expor Role.Button", Role.Button, confirmar.role())
        assertTrue("BotaoDaCaixa Cancelar precisa de altura >= 48dp; veio ${cancelar.heightDp()}dp", cancelar.heightDp() >= 47.5f)
        assertTrue("BotaoDaCaixa Confirmar precisa de altura >= 48dp; veio ${confirmar.heightDp()}dp", confirmar.heightDp() >= 47.5f)
        tocar(cancelar, "Cancelar")
        tocar(confirmar, "Confirmar")
        assertEquals(1, cancelled)
        assertEquals(1, confirmed)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h900dp-xhdpi")
    fun `ContatoLinha does not truncate long agenda name at 2_0x font scale`() {
        val nomeComprido = "Ana Carolina Mendonça de Vasconcelos Oliveira da Silva Pereira"
        val contato = ContatoCelular(
            1L,
            "k-ana",
            nomeComprido,
            listOf(NumeroContato("(34) 99610-3344", null, 2, null)),
        )
        mostrar(fontScale = 2.0f) {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(contato), false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
        val noNome = textoSolto(nomeComprido)
        confereInteiro(noNome, "ContatoLinha nome comprido em 2.0x")
        val layout = layoutMedido(noNome)
        assertTrue("nome comprido em 320dp 2.0x deveria passar de 2 linhas; veio ${layout.lineCount}", layout.lineCount > 2)
        assertFalse("nome comprido não pode transbordar altura", layout.didOverflowHeight)
        assertTrue(
            "nenhuma linha do nome comprido pode ter reticências",
            (0 until layout.lineCount).none { layout.isLineEllipsized(it) },
        )
    }
}
