package com.barberflow.app.ui

import com.barberflow.app.contatos.ContatosTextos
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regressões de busca Unicode e busca efetivamente vazia em `ContatosListaTela`:
 * - espaços Unicode (`\u2009`, `\u2003`, `\u3000`, `\u205F`) casam normalmente com nomes salvos;
 * - buscas contendo apenas `\u00A0`, `\u200B`, `\u200E` ou `\u2009` não ativam estado vazio de busca
 *   nem o cartão exclusivo de busca de nome repetido.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
internal class ContatosBuscaUnicode05105Test : ContatosListaHarness() {

    @Test(timeout = 30_000)
    fun `ContatosListaTela treats nbsp and invisible marks as inactive search on empty Todos tab`() {
        abrir(leitura = lidos(emptyList()), clientes = emptyList(), conversas = emptyList())
        mostra(ContatosTextos.VAZIO_TODOS_TITULO, ContatosTextos.VAZIO_TODOS_TEXTO)

        for (buscaVazia in listOf("\u00A0", "\u200B", "\u200E", "\u2009")) {
            escrever(buscaVazia)
            mostra(ContatosTextos.VAZIO_TODOS_TITULO, ContatosTextos.VAZIO_TODOS_TEXTO)
            naoMostra(ContatosTextos.CONFIRA_O_NOME)
            assertTrue(texts().none { it.startsWith("Nenhum contato com “") })
            assertTrue(texts().none { it == ContatosTextos.LIMPAR_BUSCA })
            assertNotNull(nodeWithDescriptionOrNull(ContatosTextos.LIMPAR_BUSCA))
        }

        escrever("Zzzzz")
        mostra(ContatosTextos.nenhumContatoCom("Zzzzz"), ContatosTextos.CONFIRA_O_NOME, ContatosTextos.LIMPAR_BUSCA)
        naoMostra(ContatosTextos.VAZIO_TODOS_TITULO)
    }

    @Test(timeout = 30_000)
    fun `ContatosListaTela treats nbsp and invisible marks as inactive search on empty JaConversaram and Escolhidos tabs`() {
        abrir(leitura = lidos(listOf(carlos)), clientes = emptyList(), conversas = emptyList())

        clicarFiltro(ContatosTextos.FILTRO_JA_CONVERSARAM)
        mostra(ContatosTextos.VAZIO_JA_CONVERSARAM_TITULO, ContatosTextos.VAZIO_JA_CONVERSARAM_TEXTO)
        for (buscaVazia in listOf("\u00A0", "\u200B", "\u200E", "\u2009")) {
            escrever(buscaVazia)
            mostra(ContatosTextos.VAZIO_JA_CONVERSARAM_TITULO, ContatosTextos.VAZIO_JA_CONVERSARAM_TEXTO)
            naoMostra(ContatosTextos.CONFIRA_O_NOME)
            assertTrue(texts().none { it.startsWith("Nenhum contato com “") })
            assertTrue(texts().none { it == ContatosTextos.LIMPAR_BUSCA })
            assertNotNull(nodeWithDescriptionOrNull(ContatosTextos.LIMPAR_BUSCA))
        }

        escrever("")
        clicarFiltro(ContatosTextos.FILTRO_ESCOLHIDOS)
        mostra(ContatosTextos.VAZIO_ESCOLHIDOS_TITULO, ContatosTextos.VAZIO_ESCOLHIDOS_TEXTO)
        for (buscaVazia in listOf("\u00A0", "\u200B", "\u200E", "\u2009")) {
            escrever(buscaVazia)
            mostra(ContatosTextos.VAZIO_ESCOLHIDOS_TITULO, ContatosTextos.VAZIO_ESCOLHIDOS_TEXTO)
            naoMostra(ContatosTextos.CONFIRA_O_NOME)
            assertTrue(texts().none { it.startsWith("Nenhum contato com “") })
            assertTrue(texts().none { it == ContatosTextos.LIMPAR_BUSCA })
            assertNotNull(nodeWithDescriptionOrNull(ContatosTextos.LIMPAR_BUSCA))
        }
    }

    @Test(timeout = 30_000)
    fun `ContatosListaTela hides repeated name search card for nbsp invisible marks and unicode spaces`() {
        abrir(leitura = lidos(listOf(rafael1, rafael2)), clientes = emptyList(), conversas = emptyList())
        mostra("Rafael")
        naoMostra("2 contatos com este nome")

        for (buscaVazia in listOf("\u00A0", "\u200B", "\u200E", "\u2009", "\u3000")) {
            escrever(buscaVazia)
            mostra("Rafael")
            naoMostra("2 contatos com este nome", "Cliente continua liberado: pelo telefone, o app sabe quem é.")
        }

        escrever("Rafael")
        mostra("2 contatos com este nome", "Cliente continua liberado: pelo telefone, o app sabe quem é.")
    }

    @Test(timeout = 30_000)
    fun `ContatosListaTela matches contacts when search contains thin em ideographic or math unicode spaces`() {
        abrir(leitura = lidos(listOf(andre, carlos)), clientes = emptyList(), conversas = emptyList())

        for (buscaUnicode in listOf("André\u2009Souza", "André\u2003Souza", "André\u3000Souza", "André\u205FSouza")) {
            escrever(buscaUnicode)
            mostra("André Souza")
            naoMostra("Carlos Mendes", ContatosTextos.CONFIRA_O_NOME)
        }
    }
}
