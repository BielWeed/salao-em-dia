package com.barberflow.app.ui

import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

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
    fun `no Android 14 e antes a janela fica exatamente como o Compose a deixa`() {
        // As duas janelas lado a lado: a do Dialog como antes (controle) e a da tela cheia.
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
        val (controle, tela) = janelas
        assertEquals("o Android 14 já funcionava: nada muda", controle.attributes.fitInsetsTypes, tela.attributes.fitInsetsTypes)
        assertEquals(controle.attributes.flags, tela.attributes.flags)
        assertEquals(
            WindowCompat.getInsetsController(controle, controle.decorView).isAppearanceLightStatusBars,
            WindowCompat.getInsetsController(tela, tela.decorView).isAppearanceLightStatusBars,
        )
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
}
