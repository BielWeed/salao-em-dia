package com.barberflow.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Item 7: rolando até o fim, a última linha fica acima do botão "Novo cliente". */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesFimDaListaTest : ClientesTelaHarness() {
    @Test
    fun `last row clears the floating button at 1_0x`() = confere(1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `last row clears the floating button at 1_0x on a narrow screen`() = confere(1.0f)

    @Test
    fun `last row clears the floating button at 1_3x`() = confere(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `last row clears the floating button at 1_3x on a narrow screen`() = confere(1.3f)

    @Test
    fun `last row clears the floating button at 2_0x`() = confere(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `last row clears the floating button at 2_0x on a narrow screen`() = confere(2.0f)

    private fun confere(escala: Float) {
        semearElenco()
        abrirTela(escala = escala)
        repeat(30) { rolarLista(200f * density) }
        val ultima = clickableWithText("Rodrigo Alves").boundsInRoot
        val botao = clickableWithText("Novo cliente").boundsInRoot
        assertTrue("a última linha ($ultima) fica sob o botão ($botao)", ultima.bottom <= botao.top + 0.5f && ultima.height > 0f)
    }
}
