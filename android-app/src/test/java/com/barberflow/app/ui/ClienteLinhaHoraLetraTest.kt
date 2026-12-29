package com.barberflow.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClienteLinha
import com.barberflow.app.clientesconversas.ClienteLinhaModelo
import com.barberflow.app.clientesconversas.ConversaEstado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Item 5: quando a hora desce para uma linha própria, abaixo de outra hora, ela diz o que é. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteLinhaHoraLetraTest : ClientesHarness() {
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

    private fun comVoce(data: String) = linha("Felipe Ramos", "Pediu atendimento", data, terceira = "Volta sozinho às 10:06")

    @Test
    fun `at 2x the lonely hour says it is the last message`() {
        mostrarLinha(comVoce("09:06"), 2f)
        confereInteiro(textoSolto("Última mensagem às 09:06"), "2x")
        naoMostraUnmerged("09:06")
        assertTrue(descriptions().toString(), "Felipe Ramos, Pediu atendimento, Volta sozinho às 10:06, Última mensagem às 09:06" in descriptions())
    }

    @Test
    fun `at 2x yesterday and older dates also say what they are`() {
        for ((data, esperado) in listOf("Ontem" to "Última mensagem ontem", "28 nov" to "Última mensagem em 28 nov")) {
            mostrarLinha(comVoce(data), 2f)
            mostraUnmerged(esperado)
            fechaHarness()
        }
    }

    @Test
    fun `beside the name the hour stays bare`() {
        for (escala in listOf(1f, 1.3f)) {
            mostrarLinha(comVoce("09:06"), escala)
            mostraUnmerged("09:06")
            fechaHarness()
        }
    }

    @Test
    fun `at 2x a row without a return line keeps its date as it is`() {
        mostrarLinha(linha("André Souza", "(34) 99811-2020", "Veio 28 nov"), 2f)
        assertEquals(1, textosUnmerged().count { it == "Veio 28 nov" })
    }
}
