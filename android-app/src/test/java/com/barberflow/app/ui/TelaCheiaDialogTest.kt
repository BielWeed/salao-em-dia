package com.barberflow.app.ui

import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/**
 * A tela cheia feita com Dialog no Android 15 em diante (relato do dono, Xiaomi, 21/12/2026): com o Compose 1.7.6 a janela do
 * Dialog ficava ENTRE a barra de status e a de navegação, mas o conteúdo era medido com a tela toda; o botão de baixo saía
 * pela borda de baixo, cortado, sob a barrinha de gestos. O conserto é pedir à janela a tela inteira (o que o Compose 1.8
 * passou a fazer sozinho). O Robolectric NÃO tem o gerenciador de janelas de verdade: aqui só se prova O QUE se pede à
 * janela, nunca onde o aparelho a coloca. Isso só se vê no celular.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class TelaCheiaDialogTest : ClientesHarness() {
    private fun janelaAberta(): Window = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!

    private fun mostrarTelaCheia(iconesEscuros: Boolean = true): Window {
        mostrar { TelaCheiaDialog(onDismissRequest = {}, iconesEscurosNaBarraDeStatus = iconesEscuros) { Box(Modifier.fillMaxSize()) { Text("tela") } } }
        settle()
        return janelaAberta()
    }

    /** O mesmo Dialog que as telas usavam antes: serve de CONTROLE do que o Compose 1.7.6 deixa na janela. */
    private fun mostrarDialogoComoAntes(): Window {
        mostrar {
            androidx.compose.ui.window.Dialog(
                onDismissRequest = {},
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            ) { Box(Modifier.fillMaxSize()) { Text("tela") } }
        }
        settle()
        return janelaAberta()
    }

    @Suppress("DEPRECATION")
    private val pedidoDaTelaInteira = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR

    @Test
    fun `controle - o Dialog como antes deixa a janela ajustada as barras do sistema no Android 15`() {
        val janela = mostrarDialogoComoAntes()
        assertNotEquals(
            "sem o conserto, a janela segue encaixada entre as barras (é o que empurra o botão de baixo para fora)",
            0, janela.attributes.fitInsetsTypes,
        )
    }

    @Test
    fun `no Android 15 a tela cheia pede a tela inteira e nao se encaixa entre as barras`() {
        val janela = mostrarTelaCheia()
        val atributos = janela.attributes
        assertEquals("nenhuma barra do sistema empurra a janela", 0, atributos.fitInsetsTypes)
        assertEquals("nenhum lado é empurrado", 0, atributos.fitInsetsSides)
        assertEquals("a janela pede a tela inteira", pedidoDaTelaInteira, atributos.flags and pedidoDaTelaInteira)
    }

    @Test
    fun `os icones da barra de status ficam escuros sobre o fundo claro, que agora chega ate o alto da tela`() {
        val janela = mostrarTelaCheia(iconesEscuros = true)
        val controle = WindowCompat.getInsetsController(janela, janela.decorView)
        assertTrue("fundo claro: ícones escuros na barra de status", controle.isAppearanceLightStatusBars)
        assertTrue("fundo claro: ícones escuros na barra de navegação", controle.isAppearanceLightNavigationBars)
    }

    @Test
    fun `quem tem cabecalho escuro por tras da barra de status mantem os icones claros`() {
        val janela = mostrarTelaCheia(iconesEscuros = false)
        val controle = WindowCompat.getInsetsController(janela, janela.decorView)
        assertEquals("cabeçalho escuro: ícones claros", false, controle.isAppearanceLightStatusBars)
    }

    @Test
    fun `pedir duas vezes a tela inteira nao muda nada na janela`() {
        val janela = mostrarTelaCheia()
        val antes = janela.attributes.flags to janela.attributes.fitInsetsTypes
        janela.prepararTelaCheia(iconesEscurosNaBarraDeStatus = true)
        janela.prepararTelaCheia(iconesEscurosNaBarraDeStatus = true)
        assertEquals(antes, janela.attributes.flags to janela.attributes.fitInsetsTypes)
    }

    @Test
    fun `ao girar o aparelho a janela nova tambem pede a tela inteira`() {
        mostrarTelaCheia()
        recriar()
        settle()
        val atributos = janelaAberta().attributes
        assertEquals(0, atributos.fitInsetsTypes)
        assertEquals(pedidoDaTelaInteira, atributos.flags and pedidoDaTelaInteira)
    }

    @Test
    @Config(sdk = [34])
    fun `no Android 14 a janela continua entre as barras e so o teclado muda`() {
        val (controle, tela) = mostrarControleETelaCheia()
        assertEquals("o Android 14 já funcionava: nada muda", controle.attributes.fitInsetsTypes, tela.attributes.fitInsetsTypes)
        assertEquals(controle.attributes.flags, tela.attributes.flags)
        assertEquals(
            WindowCompat.getInsetsController(controle, controle.decorView).isAppearanceLightStatusBars,
            WindowCompat.getInsetsController(tela, tela.decorView).isAppearanceLightStatusBars,
        )
        @Suppress("DEPRECATION")
        val ajuste = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        assertNotEquals("controle: como antes", ajuste, controle.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        assertEquals("o teclado chega como inset", ajuste, tela.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        assertEquals(
            "o teclado nao pode entrar aqui: a janela encolheria e ele cobriria o campo",
            android.view.WindowInsets.Type.systemBars(), tela.attributes.fitInsetsTypes,
        )
        // O valor acima já é o padrão. O que impede o sistema de juntar o teclado é a marca de "foi definido de propósito".
        assertEquals("controle: ninguém definiu", 0, tipoDefinidoDeProposito(controle))
        assertNotEquals("definido de propósito", 0, tipoDefinidoDeProposito(tela))
    }

    private fun tipoDefinidoDeProposito(janela: Window): Int =
        ReflectionHelpers.getField<Int>(janela.attributes, "privateFlags") and
            ReflectionHelpers.getStaticField<Int>(WindowManager.LayoutParams::class.java, "PRIVATE_FLAG_FIT_INSETS_CONTROLLED")

    /** As duas janelas lado a lado: a do Dialog como antes (controle) e a da tela cheia. */
    private fun mostrarControleETelaCheia(): List<Window> {
        mostrar {
            androidx.compose.ui.window.Dialog(
                onDismissRequest = {},
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            ) { Box(Modifier.fillMaxSize()) { Text("controle") } }
            TelaCheiaDialog(onDismissRequest = {}) { Box(Modifier.fillMaxSize()) { Text("tela") } }
        }
        settle()
        val janelas = ShadowDialog.getShownDialogs().filter { it.isShowing }.map { it.window!! }
        assertEquals("duas janelas abertas", 2, janelas.size)
        return janelas
    }

    @Test
    @Config(sdk = [28])
    fun `no Android 9 a janela fica como o Compose a deixa`() {
        val (controle, tela) = mostrarControleETelaCheia()
        assertEquals(controle.attributes.softInputMode, tela.attributes.softInputMode)
        assertEquals(controle.attributes.flags, tela.attributes.flags)
    }

    // ---- recorte da câmera e teclado -------------------------------------------------------------------------------------

    @Test
    fun `controle - a janela como antes e flutuante e nao pede o recorte nem o ajuste do teclado`() {
        val janela = mostrarDialogoComoAntes()
        assertTrue("janela flutuante: o Android 15 nao forca o recorte ALWAYS nela", janela.isFloating)
        assertNotEquals(WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, janela.attributes.layoutInDisplayCutoutMode)
        assertNotEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE, janela.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
    }

    @Test
    fun `a tela cheia usa a area do recorte e recebe o teclado como inset`() {
        val janela = mostrarTelaCheia()
        assertEquals(WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, janela.attributes.layoutInDisplayCutoutMode)
        @Suppress("DEPRECATION")
        val ajuste = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        assertEquals(ajuste, janela.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
    }

    private fun criarModificadorLadosLivres(): Modifier = Modifier.ladosLivres()

    @Test
    fun `ladosLivres pode ser construido fora de Composable e respeita insets horizontais do filho`() {
        val modificadorSemComposicao = criarModificadorLadosLivres()
        mostrar {
            Box(Modifier.fillMaxSize().then(modificadorSemComposicao)) {
                Text("pai", Modifier.fillMaxWidth())
                TelaCheiaDialog(onDismissRequest = {}) {
                    Box(Modifier.fillMaxSize().then(modificadorSemComposicao)) {
                        Text("filho", Modifier.fillMaxWidth())
                    }
                }
            }
        }
        settle()

        val esquerdaPx = (40 * density).toInt()
        val direitaPx = (48 * density).toInt()
        activity.window.decorView.dispatchApplyWindowInsets(WindowInsetsCompat.Builder().build().toWindowInsets()!!)
        val insetsFilho = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(esquerdaPx, 0, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, direitaPx, 0))
            .build()
        janelaAberta().decorView.dispatchApplyWindowInsets(insetsFilho.toWindowInsets()!!)
        settle()

        val telaPai = roots().first().boundsInRoot
        val pai = nodeWithText("pai").boundsInRoot
        assertEquals("pai com insets zero fica na borda esquerda", 0f, pai.left, 1f)
        assertEquals("pai com insets zero fica na borda direita", telaPai.right, pai.right, 1f)

        val telaFilho = roots().last().boundsInRoot
        val filho = nodeWithText("filho").boundsInRoot
        assertEquals("filho respeita recorte esquerdo de 40dp", esquerdaPx.toFloat(), filho.left, 1f)
        assertEquals("filho respeita barra direita de 48dp", telaFilho.right - direitaPx.toFloat(), filho.right, 1f)
    }
}
