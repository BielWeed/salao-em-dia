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

/** Item 3: o telefone do contato aparece inteiro, mesmo quebrando entre os grupos. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosTelefoneLetraTest : ClientesHarness() {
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
    fun `phone numbers stay whole at 1_0x`() = confere(1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `phone numbers stay whole at 1_0x on a narrow screen`() = confere(1.0f)

    @Test
    fun `phone numbers stay whole at 1_3x`() = confere(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `phone numbers stay whole at 1_3x on a narrow screen`() = confere(1.3f)

    @Test
    fun `phone numbers stay whole at 2_0x`() = confere(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `phone numbers stay whole at 2_0x on a narrow screen`() = confere(2.0f)

    private fun confere(escala: Float) {
        abrirContatos(escala)
        for (texto in listOf("(34) 99811-2020", "André Souza", "Já é cliente")) confereInteiro(textoSolto(texto), "já é cliente ${escala}x")
        ateOCarlos()
        confereInteiro(textoSolto("(34) 99321-4455"), "com seletor ${escala}x")
    }
}
