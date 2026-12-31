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

    // ---- Pessoas sem cadastro: nada cortado, com qualquer letra, celular pequeno e deitado --------------------------------------

    private fun confereSemCadastro(escala: Float, onde: String) {
        semearSemCadastro()
        abrirTela(escala = escala)
        rolarAte(ClientesTextos.SEM_CADASTRO_TITULO)
        confereInteiro(textoSolto(ClientesTextos.SEM_CADASTRO_TITULO), "$onde cartão")
        confereInteiro(textoSolto("3 escreveram no WhatsApp"), "$onde cartão")
        abrirSemCadastro()
        confereInteiro(textoSolto(ClientesTextos.SEM_CADASTRO_TITULO), "$onde título")
        for (nome in listOf("Ana Paula", "Maximiliano Distribuidora", "+55 34 99102-7744")) {
            rolarAte(nome)
            confereInteiro(textoSolto(nome), onde)
            val botao = nodeWithDescription("Bloquear $nome")
            assertTrue("$onde: o botão de $nome tem ${botao.heightDp()}dp", botao.heightDp() >= 47.5f)
            confereInteiro(unmergedTextInside("Bloquear", botao.boundsInRoot), "$onde botão de $nome")
        }
    }

    /** A lista é preguiçosa: desce até o texto existir na árvore. */
    private fun rolarAte(texto: String) {
        var passos = 0
        while (allUnmergedNodes().none { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto } } && passos++ < 40) rolarLista(120f)
        rolarLista(120f)
        rolarLista(-20f)
    }

    private fun semearSemCadastro() = semear(
        listOf(andre, bruno),
        listOf(
            conversaAndre, conversaBruno, conversa("ana", "Ana Paula", null, lastSeenAt = at("09:05")),
            conversa("max", "Maximiliano Distribuidora", null, paused = true, pausedAt = at("08:40"), lastSeenAt = at("08:40")), estranhoDeOntem,
        ),
    )

    @Test
    fun `people without registration fit whole with normal and bigger letters`() = confereSemCadastro(1.15f, "360dp 1,15x")

    @Test
    fun `people without registration fit whole with 1_3x`() = confereSemCadastro(1.3f, "360dp 1,3x")

    @Test
    fun `people without registration fit whole with 2x`() = confereSemCadastro(2f, "360dp 2x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h533dp-xhdpi")
    fun `people without registration fit whole on a small phone`() = confereSemCadastro(1f, "320dp 1x")

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h533dp-xhdpi")
    fun `people without registration fit whole on a small phone with 2x`() = confereSemCadastro(2f, "320dp 2x")

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `people without registration fit whole lying down`() = confereSemCadastro(1f, "deitado 1x")

    private fun fotosSemCadastro(sufixo: String, escala: Float?) {
        comFoto()
        semearSemCadastro()
        abrirTela(escala = escala)
        capturar("sem-cadastro-1-lista-$sufixo")
        rolarAte(ClientesTextos.SEM_CADASTRO_TITULO)
        abrirSemCadastro()
        capturar("sem-cadastro-2-pagina-$sufixo")
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        capturar("sem-cadastro-3-pergunta-$sufixo")
    }

    @Test
    fun `foto sem cadastro letra normal`() = fotosSemCadastro("normal", null)

    @Test
    fun `foto sem cadastro letra 2x`() = fotosSemCadastro("letra-2x", 2f)

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h533dp-xhdpi")
    fun `foto sem cadastro celular pequeno`() = fotosSemCadastro("pequeno", null)

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-land-xhdpi")
    fun `foto sem cadastro deitado`() = fotosSemCadastro("deitado", null)

    @Test
    fun `foto sem cadastro sem nenhum cliente`() {
        comFoto()
        semear(emptyList(), listOf(estranho, thiago))
        abrirTela()
        capturar("sem-cadastro-4-sem-cliente")
    }

    @Test
    fun `foto sem cadastro busca`() {
        comFoto()
        semear(listOf(cliente("Ana Clara", "(34) 99811-2020")), listOf(conversa("ana", "Ana Paula", null, lastSeenAt = at("09:05"))))
        abrirTela()
        buscar("Ana")
        capturar("sem-cadastro-5-busca")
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
