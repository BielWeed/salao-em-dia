package com.barberflow.app.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosCaminho
import com.barberflow.app.contatos.ContatosExplicacaoTela
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.ContatosListaDialogo
import com.barberflow.app.contatos.ContatosNegouDeVezTela
import com.barberflow.app.contatos.ContatosResultadoDialogo
import com.barberflow.app.contatos.ConversaDoNovo
import com.barberflow.app.contatos.EfeitoDesfazer
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.LinhaImportacao
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.ReciboImportacao
import com.barberflow.app.contatos.ResultadoDesfazer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Regressões do Item 4 nas telas cheias de Contatos:
 * - `MoldeDaTela` em tela baixa (`< 480 dp`, paisagem/tela dividida) com letra 1,3x e 2,0x rola o rodapé junto do
 *   conteúdo para não esmagar o texto nem cortar "Continuar"/"Agora não".
 * - Rodapés de Lista e Resultado usam `safeBottomBarPadding()` sem dobrar o respiro acima do teclado.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
class ContatosPermissaoTelaBaixaTest : ClientesHarness() {
    private fun janelaDeCima(): SemanticsNode = roots().last()

    private fun aplicarInsetsNoDialogo(statusTopoDp: Int = 0, navBaseDp: Int = 0, imeBaseDp: Int = 0) {
        val decor = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, (statusTopoDp * density).toInt(), 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, (navBaseDp * density).toInt()))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (imeBaseDp * density).toInt()))
            .build()
        decor.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    private fun rolavelNaJanelaDeCima(): SemanticsNode =
        janelaDeCima().walk().first {
            it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }

    private fun rolarAteOFim() {
        repeat(6) {
            val rolavel = rolavelNaJanelaDeCima()
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, falta)
            settle()
        }
    }

    private fun confereBotaoInteiroAcimaDe(rotulo: String, limiteInferiorPx: Float, limiteSuperiorPx: Float): SemanticsNode {
        val janela = janelaDeCima().boundsInRoot
        val botao = clickableWithText(rotulo)
        val b = botao.boundsInRoot
        assertTrue(
            "'$rotulo' precisa ter ao menos 48 dp de altura visível (veio ${b.height / density} dp; bounds=$b)",
            b.height >= 47.5f * density && b.width > 0f,
        )
        assertTrue(
            "'$rotulo' precisa ficar inteiro entre $limiteSuperiorPx e $limiteInferiorPx; bounds=$b em $janela",
            b.top >= limiteSuperiorPx - 0.5f &&
                b.bottom <= limiteInferiorPx + 0.5f &&
                b.left >= janela.left - 0.5f &&
                b.right <= janela.right + 0.5f,
        )
        return botao
    }

    @Test
    fun `explicacao em paisagem a 2_0x com barras mantem titulo legivel e rola ate Continuar e Agora nao clicaveis`() {
        var continuou = 0
        var agoraNao = 0
        mostrar(fontScale = 2.0f) {
            TelaCheiaDialog(onDismissRequest = {}) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ContatosExplicacaoTela(
                        caminho = ContatosCaminho.TRAZER,
                        onContinuar = { continuou++ },
                        onAgoraNao = { agoraNao++ },
                        onVoltar = {},
                    )
                }
            }
        }
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48)

        val janela = janelaDeCima().boundsInRoot
        val topoUtil = 24f * density
        val baseUtil = janela.bottom - 48f * density

        val areaRolavel = rolavelNaJanelaDeCima().boundsInRoot
        assertTrue(
            "o corpo rolável não pode ser esmagado pelo rodapé em paisagem 2x (veio ${areaRolavel.height / density} dp)",
            areaRolavel.height / density >= 180f,
        )
        val titulo = textoSolto("Trazer clientes dos contatos").boundsInRoot
        assertTrue(
            "o título precisa caber visível no topo do corpo rolável: $titulo",
            titulo.height / density >= 40f && titulo.top >= topoUtil - 0.5f && titulo.bottom <= baseUtil + 0.5f,
        )

        rolarAteOFim()
        val continuar = confereBotaoInteiroAcimaDe("Continuar", baseUtil, topoUtil)
        val sair = confereBotaoInteiroAcimaDe("Agora não", baseUtil, topoUtil)
        tocar(continuar, "Continuar")
        tocar(sair, "Agora não")
        assertEquals(1, continuou)
        assertEquals(1, agoraNao)
    }

    @Test
    fun `explicacao em paisagem a 1_3x com barras mantem corpo legivel e rola ate botoes clicaveis`() {
        var continuou = 0
        var agoraNao = 0
        mostrar(fontScale = 1.3f) {
            TelaCheiaDialog(onDismissRequest = {}) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ContatosExplicacaoTela(
                        caminho = ContatosCaminho.BLOQUEAR,
                        onContinuar = { continuou++ },
                        onAgoraNao = { agoraNao++ },
                        onVoltar = {},
                    )
                }
            }
        }
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48)

        val janela = janelaDeCima().boundsInRoot
        val topoUtil = 24f * density
        val baseUtil = janela.bottom - 48f * density

        val areaRolavel = rolavelNaJanelaDeCima().boundsInRoot
        assertTrue(
            "o corpo rolável precisa de espaço legível em paisagem 1,3x (veio ${areaRolavel.height / density} dp)",
            areaRolavel.height / density >= 180f,
        )
        rolarAteOFim()
        val continuar = confereBotaoInteiroAcimaDe("Continuar", baseUtil, topoUtil)
        val sair = confereBotaoInteiroAcimaDe("Agora não", baseUtil, topoUtil)
        tocar(continuar, "Continuar")
        tocar(sair, "Agora não")
        assertEquals(1, continuou)
        assertEquals(1, agoraNao)
    }

    @Test
    fun `tela de negou de vez em paisagem a 2_0x mantem passos legiveis e rola ate Abrir configuracoes clicavel`() {
        var abriuConfig = 0
        var agoraNao = 0
        mostrar(fontScale = 2.0f) {
            TelaCheiaDialog(onDismissRequest = {}) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ContatosNegouDeVezTela(
                        onAbrirConfiguracoes = { abriuConfig++ },
                        onAgoraNao = { agoraNao++ },
                        onVoltar = {},
                    )
                }
            }
        }
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48)

        val janela = janelaDeCima().boundsInRoot
        val topoUtil = 24f * density
        val baseUtil = janela.bottom - 48f * density
        assertTrue(
            "área rolável de 08b precisa ter espaço legível em paisagem 2x",
            rolavelNaJanelaDeCima().boundsInRoot.height / density >= 180f,
        )
        rolarAteOFim()
        tocar(confereBotaoInteiroAcimaDe("Abrir configurações", baseUtil, topoUtil), "Abrir configurações")
        tocar(confereBotaoInteiroAcimaDe("Agora não", baseUtil, topoUtil), "Agora não")
        assertEquals(1, abriuConfig)
        assertEquals(1, agoraNao)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
    fun `lista de contatos em pe com teclado e barra de navegacao nao dobra respiro acima do teclado`() {
        val fonte = object : ContatosFonte {
            override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
                listOf(ContatoCelular(1L, "k-pedro", "Pedro Nunes", listOf(NumeroContato("(34) 99210-3344", null, 2, null)))),
                false,
            )
        }
        mostrar { ContatosListaDialogo(fonte, emptyList(), emptyList(), onSalvar = {}, onFechar = {}) }
        settle()

        // Com barra de 3 botões (48 dp) e teclado fechado, "Salvar escolhas" fica acima dos 48 dp.
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48, imeBaseDp = 0)
        val janela = janelaDeCima().boundsInRoot
        val botaoSemTeclado = clickableWithText("Salvar escolhas").boundsInRoot
        assertTrue(
            "sem teclado, o botão respeita a barra de navegação: $botaoSemTeclado em $janela",
            botaoSemTeclado.bottom <= janela.bottom - 48f * density + 0.5f,
        )

        // Com o teclado (300 dp) aberto junto da barra (48 dp), o rodapé cola acima do teclado (16 dp de margem) sem somar 48 dp extras.
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48, imeBaseDp = 300)
        val topoDoTeclado = janela.bottom - 300f * density
        val botaoComTeclado = clickableWithText("Salvar escolhas").boundsInRoot
        assertTrue("o botão continua acima do teclado: $botaoComTeclado (teclado em $topoDoTeclado)", botaoComTeclado.bottom <= topoDoTeclado + 0.5f)
        val folgaAbaixoDp = (topoDoTeclado - botaoComTeclado.bottom) / density
        assertTrue(
            "safeBottomBarPadding não pode somar 48 dp extras em cima do imePadding (folga abaixo veio $folgaAbaixoDp dp)",
            folgaAbaixoDp <= 24f,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    fun `resultado da importacao em tela estreita a 1_3x mantem botoes acima da barra de navegacao e clicaveis`() {
        var viuClientes = 0
        val recibo = ReciboImportacao(listOf(LinhaImportacao.ClienteNovo("Lucas Prado", "c1", ConversaDoNovo.NAO_ESCREVEU)))
        mostrar(fontScale = 1.3f) {
            ContatosResultadoDialogo(
                recibo = recibo,
                previsao = { EfeitoDesfazer(listOf("Lucas Prado"), emptyList(), emptyList(), emptyList(), emptyList()) },
                desfazer = { ResultadoDesfazer.Falhou },
                onVerClientes = { viuClientes++ },
                onFechar = {},
            )
        }
        aplicarInsetsNoDialogo(statusTopoDp = 24, navBaseDp = 48)

        val janela = janelaDeCima().boundsInRoot
        val topoUtil = 24f * density
        val baseUtil = janela.bottom - 48f * density
        val verClientes = confereBotaoInteiroAcimaDe("Ver clientes", baseUtil, topoUtil)
        confereBotaoInteiroAcimaDe("Desfazer esta importação", baseUtil, topoUtil)
        tocar(verClientes, "Ver clientes")
        assertEquals(1, viuClientes)
    }
}
