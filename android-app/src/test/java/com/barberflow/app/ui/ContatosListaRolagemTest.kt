package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Item 6: trocar de aba ou buscar volta a lista ao topo; girar o aparelho não. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosListaRolagemTest : ClientesHarness() {
    override val desabilitarAnimacoes: Boolean = false
    private val nomes = (1..14).map { "Zap Teste ${it.toString().padStart(2, '0')}" }

    private fun abrirContatos() {
        val contatos = nomes.mapIndexed { i, nome -> ContatoCelular(i.toLong(), "k$i", nome, listOf(NumeroContato("(34) 98800-10${i + 10}", null, 2, null))) }
        val conversas = nomes.mapIndexed { i, nome ->
            MessagingBindingEntity(conversationId = "wa:$i", displayLabel = nome, clientId = null, paused = false, lastSeenAt = 1_000, blocked = false)
        }
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(), leitura = LeituraContatos.Lidos(contatos, false),
                clientes = emptyList(), conversas = conversas, onSalvar = {}, onFechar = {},
            )
        }
    }

    private fun alturaVisivel(texto: String): Float = (nodeWithTextOrNull(texto)?.boundsInRoot?.height ?: 0f) / density

    private fun buscarContato(valor: String) {
        val campo = allNodes().first {
            it.config.contains(SemanticsActions.SetText) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Buscar nos contatos")
        }
        check(campo.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(valor)))
        settle()
    }

    @Test
    fun `changing the tab after scrolling shows the mark all button`() {
        abrirContatos()
        rolarLista(150f * density)
        clicarFiltro("Já conversaram")
        assertTrue("o botão está à vista: ${alturaVisivel("Marcar os 14 como cliente")}dp", alturaVisivel("Marcar os 14 como cliente") >= 40f)
    }

    @Test
    fun `searching after scrolling goes back to the top`() {
        abrirContatos()
        rolarLista(400f * density)
        buscarContato("zap")
        assertTrue("o primeiro resultado está à vista", alturaVisivel("Zap Teste 01") > 0f)
    }

    @Test
    fun `rotation keeps the scroll position`() {
        abrirContatos()
        rolarLista(400f * density)
        val antes = texts().filter { it.startsWith("Zap Teste") }
        assertTrue("a lista rolou: $antes", "Zap Teste 01" !in antes)
        recriar()
        assertEquals(antes, texts().filter { it.startsWith("Zap Teste") })
    }
}
