package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.ClientesTextos
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A tela Clientes inteira com a letra grande (telas 12 e 12b do desenho: 1,3x e 2x) e as fotos para comparar com os PNGs.
 * Gráficos NATIVOS porque o que se mede aqui é o texto de verdade: o modo antigo mede ~1 px por letra e nunca quebraria.
 * As fotos só saem com `BF_CAPTURAS` apontando uma pasta; sem ela esses testes de foto pulam (não pesam no CI).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesScreenLetraGrandeTest : ClientesTelaHarness() {
    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    private fun comFoto() = assumeTrue("sem BF_CAPTURAS não há foto", !System.getenv("BF_CAPTURAS").isNullOrBlank())

    /** Tudo que se toca na tela alcança 48dp de altura, com o dedo, e nenhum nome fica sem largura. */
    private fun confereToque(onde: String) {
        var conferidos = 0
        for (no in allNodes()) {
            if (!no.config.contains(SemanticsActions.OnClick)) continue
            val nome = no.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                ?: no.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
                ?: continue
            conferidos++
            assertTrue("$onde: '$nome' tem ${no.heightDp()}dp de altura", no.heightDp() >= 47.5f)
            assertTrue("$onde: '$nome' ficou sem largura", no.size.width > 0)
        }
        assertTrue("$onde: poucos botões medidos ($conferidos)", conferidos >= 6)
    }

    @Test
    fun `large font 1_3x keeps 48dp touch targets`() {
        semearElenco()
        abrirTela(escala = 1.3f)
        mostraUnmerged("André Souza", "Bruno Lima")
        confereToque("tela 1,3x")
        clicarFiltro("Com você")
        mostraUnmerged("Bruno Lima")
        confereToque("com você 1,3x")
    }

    @Test
    fun `large font 2x keeps 48dp touch targets`() {
        semearElenco()
        abrirTela(escala = 2f)
        // A 2x o cabeçalho, o cartão do robô e a busca ocupam quase a tela: só o começo da lista existe (a lista é preguiçosa).
        mostra("Trazer dos contatos", "Novo cliente")
        textoSolto("Buscar")
        assertTrue(
            "dica comprida não deve aparecer em 2x",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Buscar por nome ou telefone" }
            },
        )
        naoMostra("Buscar", "Buscar por nome ou telefone")
        confereToque("tela 2x")
        clicarFiltro("Com você")
        mostra("Instalação")
        confereToque("com você 2x")
    }

    // ---- As fotos do desenho (só com BF_CAPTURAS) ------------------------------------------------------------------------------

    @Test
    fun `foto 01 lista`() {
        comFoto()
        semearElenco()
        abrirTela()
        capturar("t7-01-clientes")
    }

    @Test
    fun `foto 02 com voce`() {
        comFoto()
        semearElenco()
        abrirTela()
        clicarFiltro("Com você")
        mostraUnmerged("Bruno Lima")
        capturar("t7-02-com-voce")
    }

    @Test
    fun `foto 03d aviso depois de bloquear`() {
        comFoto()
        semearElenco()
        abrirTela()
        clicarLinha("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("a faixa apareceu") { texts().contains("Desfazer") }
        esperar("os números já mudaram") { nodeWithDescriptionOrNull("Com você, 2") != null }
        capturar("t7-03d-desfazer")
    }

    @Test
    fun `foto 12 letra 1_3x`() {
        comFoto()
        semearElenco()
        abrirTela(escala = 1.3f)
        capturar("t7-12-letra-1-3x")
    }

    @Test
    fun `foto 12b letra 2x`() {
        comFoto()
        semearElenco()
        abrirTela(escala = 2f)
        capturar("t7-12b-letra-2x")
    }

    @Test
    fun `foto 02d erro ao carregar na tela`() {
        comFoto()
        semearElenco()
        abrirTela()
        dados = lerDados().copy(conversationsFailed = true)
        esperar("a tela de erro apareceu") { texts().contains(ClientesTextos.ERRO_TITULO) }
        capturar("t18-02d-erro-na-tela")
    }
}
