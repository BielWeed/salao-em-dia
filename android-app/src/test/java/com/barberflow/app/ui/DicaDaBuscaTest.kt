package com.barberflow.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.rememberContatosListaEstado
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A dica do campo de busca nunca aparece cortada: inteira quando cabe, "Buscar" quando a letra grande não deixa. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class DicaDaBuscaTest : ClientesHarness() {
    // 360 dp menos as margens da tela (48), o respiro do campo (32) e o ícone com o vão (32).
    private fun dica(escala: Float) = mostrar(fontScale = escala) {
        Box(Modifier.width(248.dp)) { DicaDaBusca("Buscar por nome ou telefone", curta = "Buscar") }
    }

    private fun contatos(escala: Float) = mostrar(fontScale = escala) {
        ContatosListaTela(
            estado = rememberContatosListaEstado(),
            leitura = LeituraContatos.Lidos(emptyList(), false),
            clientes = emptyList(),
            conversas = emptyList(),
            onSalvar = {},
            onFechar = {},
        )
    }

    private fun mostraDica(texto: String) {
        textoSolto(texto)
        naoMostra(texto)
    }

    private fun naoMostraDica(texto: String) {
        assertTrue(
            "não esperava '$texto' na árvore sem mesclar",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto }
            },
        )
        naoMostra(texto)
    }

    @Test
    fun `the whole hint shows at normal size`() {
        dica(1.0f)
        mostraDica("Buscar por nome ou telefone")
    }

    @Test
    fun `the hint becomes one whole word when large letters do not fit`() {
        dica(2.0f)
        mostraDica("Buscar")
        naoMostraDica("Buscar por nome ou telefone")
    }

    @Test
    fun `the contacts search keeps its hint at normal size`() {
        contatos(1.0f)
        mostraDica("Buscar nos contatos")
        nodeWithDescription("Buscar nos contatos")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `the contacts search shortens its hint at 2_0x on a narrow screen`() {
        contatos(2.0f)
        mostraDica("Buscar")
        naoMostraDica("Buscar nos contatos")
        nodeWithDescription("Buscar nos contatos")
    }

    @Test(timeout = 30_000)
    fun `the hint recomputes without staleness when text changes dynamically`() {
        var dicaTexto by mutableStateOf("Ok")
        mostrar(fontScale = 2.0f) {
            Box(Modifier.width(248.dp)) {
                DicaDaBusca(texto = dicaTexto, curta = "Buscar")
            }
        }

        mostraDica("Ok")
        dicaTexto = "Buscar por nome ou telefone"
        settle()
        mostraDica("Buscar")
        naoMostraDica("Buscar por nome ou telefone")

        dicaTexto = "Filtro"
        settle()
        mostraDica("Filtro")
        naoMostraDica("Buscar")
    }
}
