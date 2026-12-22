package com.barberflow.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ConversaEstado
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Item 4: o telefone de quem não é cliente e um nome curto não são cortados pela data. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteLinhaNomeLetraTest : ClientesHarness() {
    private fun linha(nome: String, segunda: String, data: String, naoECliente: Boolean = false, terceira: String? = null) = ClienteLinhaModelo(
        chave = "c:$nome", clientId = null, conversationIds = emptyList(), nome = nome, naoECliente = naoECliente,
        bloqueado = false, marcador = false, estado = ConversaEstado.RoboResponde, iniciais = null,
        segundaLinha = segunda, icone = null, terceiraLinha = terceira, data = data, dataDeHoje = false,
    )

    private fun mostrarLinha(linha: ClienteLinhaModelo, escala: Float) {
        mostrar(fontScale = escala) {
            Column(Modifier.padding(horizontal = 24.dp).fillMaxWidth()) { ClienteLinha(linha, onClick = {}) }
        }
    }

    @Test
    fun `stranger phone is never cut at 1_0x`() = telefone(1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `stranger phone is never cut at 1_0x on a narrow screen`() = telefone(1.0f)

    @Test
    fun `stranger phone is never cut at 1_3x`() = telefone(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `stranger phone is never cut at 1_3x on a narrow screen`() = telefone(1.3f)

    @Test
    fun `stranger phone is never cut at 2_0x`() = telefone(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `stranger phone is never cut at 2_0x on a narrow screen`() = telefone(2.0f)

    @Test
    fun `short name is never cut at 1_3x`() = nome(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `short name is never cut at 1_3x on a narrow screen`() = nome(1.3f)

    @Test
    fun `short name is never cut at 2_0x`() = nome(2.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `short name is never cut at 2_0x on a narrow screen`() = nome(2.0f)

    private fun telefone(escala: Float) {
        mostrarLinha(linha("+55 34 99877-1203", "Escreveu há 5 min · não é cliente", "09:05", naoECliente = true), escala)
        confereInteiro(textoSolto("+55 34 99877-1203"), "telefone ${escala}x")
    }

    private fun nome(escala: Float) {
        mostrarLinha(linha("André Souza", "(34) 99811-2020", "Veio 28 nov"), escala)
        confereInteiro(textoSolto("André Souza"), "nome ${escala}x")
    }

    @Test
    fun `at normal size the date stays on the name line`() {
        mostrarLinha(linha("+55 34 99877-1203", "Escreveu há 5 min · não é cliente", "09:05", naoECliente = true), 1f)
        val nome = textoSolto("+55 34 99877-1203").boundsInRoot
        val data = textoSolto("09:05").boundsInRoot
        assertTrue("a data fica ao lado: $nome x $data", data.left >= nome.right && data.top < nome.bottom)
    }
}
