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
