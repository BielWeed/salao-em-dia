package com.barberflow.app.ui

import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.ClientEntity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Item 2: o par Cliente|Bloquear inteiro em qualquer letra; quando não cabe ao lado do nome, desce. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosSeletorLetraTest : ClientesHarness() {
    private val elenco = listOf(
        ContatoCelular(1L, "k-andre", "André Souza", listOf(NumeroContato("(34) 99811-2020", null, 2, null))),
        ContatoCelular(2L, "k-carlos", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null))),
    )

    private fun abrirContatos(escala: Float) {
        mostrar(fontScale = escala) {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(elenco, false),
                clientes = listOf(ClientEntity("c-andre", "André Souza", "(34) 99811-2020", null, true)),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
    }

    /** A lista é preguiçosa e em letra grande a primeira linha a enche: rola até a linha do Carlos existir. */
    private fun ateOCarlos() {
        repeat(20) { if (nodeWithDescriptionOrNull("Cliente, Carlos Mendes") == null) rolarLista(40f * density) }
    }

    @Test
    fun `selector labels stay whole at 1_0x`() = confere(1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `selector labels stay whole at 1_0x on a narrow screen`() = confere(1.0f)

    @Test
    fun `selector labels stay whole at 1_3x`() = confere(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `selector labels stay whole at 1_3x on a narrow screen`() = confere(1.3f)

    @Test
    fun `selector labels stay whole at 2_0x`() = confere(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `selector labels stay whole at 2_0x on a narrow screen`() = confere(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h800dp-xhdpi")
    fun `livre contact selector fits whole inside row bounds at 2_0x on w320dp`() {
        val livre = ContatoCelular(2L, "k-carlos", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null)))
        mostrar(fontScale = 2.0f) {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(livre), false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
        repeat(20) {
            if (nodeWithDescriptionOrNull("Cliente, Carlos Mendes") == null || nodeWithDescriptionOrNull("Bloquear, Carlos Mendes") == null) {
                rolarLista(40f * density)
            }
        }
        val nome = textoSolto("Carlos Mendes").boundsInRoot
        val direitaDaLinha = (320f - 40f) * density + 1f
        val onde = "seletor Livre w320dp 2.0x"
        for (rotulo in listOf("Cliente", "Bloquear")) {
            val segmento = nodeWithDescription("$rotulo, Carlos Mendes")
            val segBounds = segmento.boundsInRoot
            val texto = textoSolto(rotulo)
            val txtBounds = texto.boundsInRoot
            assertTrue("$onde: $rotulo altura ${segmento.heightDp()}dp < 48dp", segmento.size.height / density >= 48f)
            assertTrue(
                "$onde: $rotulo fora da largura da linha (seg=$segBounds nomeLeft=${nome.left} maxRight=$direitaDaLinha)",
                segBounds.left >= nome.left - 1f && segBounds.right <= direitaDaLinha,
            )
            assertTrue(
                "$onde: texto '$rotulo' fora do segmento (texto=$txtBounds seg=$segBounds)",
                txtBounds.left >= segBounds.left - 1f && txtBounds.right <= segBounds.right + 1f,
            )
            confereInteiro(texto, onde)
        }
        confereInteiro(textoSolto("Carlos Mendes"), onde)
    }

    private fun confere(escala: Float) {
        abrirContatos(escala)
        ateOCarlos()
        val onde = "seletor ${escala}x"
        for (rotulo in listOf("Cliente", "Bloquear")) {
            val no = nodeWithDescription("$rotulo, Carlos Mendes")
            assertTrue("$onde: $rotulo tem ${no.heightDp()}dp", no.size.height / density >= 47.5f && no.size.width / density >= 47.5f)
            confereInteiro(textoSolto(rotulo), onde)
        }
        confereInteiro(textoSolto("Carlos Mendes"), onde)
        if (escala == 1f) {
            val nome = textoSolto("Carlos Mendes").boundsInRoot
            val cliente = nodeWithDescription("Cliente, Carlos Mendes").boundsInRoot
            assertTrue("em letra normal o seletor fica ao lado do nome", cliente.left >= nome.right && cliente.top < nome.bottom)
            val largura = nodeWithDescription("Bloquear, Carlos Mendes").widthDp()
            assertTrue("em letra normal cada metade segue com 68dp: $largura", kotlin.math.abs(largura - 68f) < 1f)
        }
    }
}
