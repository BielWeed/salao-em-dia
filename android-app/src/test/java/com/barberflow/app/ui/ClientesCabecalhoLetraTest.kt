package com.barberflow.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Item 1: o cabeçalho da tela Clientes com a letra grande; a pílula Instalação desce quando não cabe ao lado. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesCabecalhoLetraTest : ClientesTelaHarness() {
    @Test
    fun `header keeps every word whole at 1_0x`() = confere(1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `header keeps every word whole at 1_0x on a narrow screen`() = confere(1.0f)

    @Test
    fun `header keeps every word whole at 1_3x`() = confere(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `header keeps every word whole at 1_3x on a narrow screen`() = confere(1.3f)

    @Test
    fun `header keeps every word whole at 2_0x`() = confere(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `header keeps every word whole at 2_0x on a narrow screen`() = confere(2.0f)

    private fun confere(escala: Float) {
        semearElenco()
        abrirTela(escala = escala)
        for (texto in listOf("4 CADASTRADOS", "Clientes", "Instalação")) confereInteiro(textoSolto(texto), "cabeçalho ${escala}x")
        val pilula = clickableWithText("Instalação")
        val titulo = textoSolto("Clientes").boundsInRoot
        val caixa = pilula.boundsInRoot
        assertTrue("a pílula tem ${pilula.heightDp()}dp", pilula.heightDp() >= 47.5f)
        assertTrue("a pílula sai da tela: $caixa", caixa.right <= roots().first().boundsInRoot.right)
        assertTrue("a pílula cobre o título: $caixa x $titulo", !caixa.overlaps(titulo))
        if (escala == 1f) assertTrue("em letra normal a pílula fica ao lado: $caixa x $titulo", caixa.left > titulo.right && caixa.top < titulo.bottom)
    }
}
