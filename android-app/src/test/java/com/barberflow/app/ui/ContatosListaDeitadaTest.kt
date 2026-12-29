package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.ContatosListaDialogo
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.rememberContatosListaEstado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * Celular deitado (altura < 480 dp): a lista de contatos compacta o topo e o rodapé para deixar a lista aparecer,
 * e esconde filtros e rodapé com o teclado aberto sem recriar a busca nem perder o foco. Em pé nada muda.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [35], qualifiers = "w800dp-h360dp-land-xhdpi")
class ContatosListaDeitadaTest : ClientesHarness() {
    private class Fonte : ContatosFonte {
        override suspend fun ler(): LeituraContatos = LeituraContatos.Lidos(
            listOf(
                ContatoCelular(1L, "k-carlos", "Carlos Mendes", listOf(NumeroContato("(34) 99321-4455", null, 2, null))),
                ContatoCelular(2L, "k-gelo", "Distribuidora Gelo", listOf(NumeroContato("(34) 3232-1100", null, 3, null))),
            ),
            false,
        )
    }

    private fun abrirLista() {
        mostrar { ContatosListaDialogo(Fonte(), emptyList(), emptyList(), onSalvar = {}, onFechar = {}) }
        settle()
    }

    private fun campoDeBusca(): SemanticsNode = allNodes().first {
        it.config.contains(SemanticsActions.SetText) &&
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Buscar nos contatos")
    }

    private fun focarBusca() {
        val campo = campoDeBusca()
        val acao = campo.config.getOrNull(SemanticsActions.RequestFocus)?.action
            ?: campo.config.getOrNull(SemanticsActions.OnClick)?.action
            ?: error("campo de busca sem ação de foco")
        check(acao.invoke()) { "o campo de busca recusou o foco" }
        settle()
    }

    private fun aplicarTeclado(alturaDp: Int, barraStatusDp: Int = 0) {
        val janela = ShadowDialog.getShownDialogs().last { it.isShowing }.window!!.decorView
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, (barraStatusDp * density).toInt(), 0, 0))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (alturaDp * density).toInt()))
            .build()
        janela.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()
    }

    @Test
    fun `landscape without keyboard shows at least one full contact row and the whole save button`() {
        abrirLista()
        capturar("deitado-sem-teclado")
        val tela = roots().last().boundsInRoot

        naoMostra("Contatos do celular", "2 contatos. Escolha só quem importa.")
        assertTrue(
            "o título continua anunciado para leitor de tela via paneTitle",
            allNodes().any { it.config.getOrNull(SemanticsProperties.PaneTitle) == "Contatos do celular" },
        )

        val seta = nodeWithDescription("Voltar").boundsInRoot
        val busca = campoDeBusca().boundsInRoot
        assertTrue("seta e busca ficam na mesma linha: seta=$seta, busca=$busca", seta.right <= busca.left + 1f)
        assertEquals("seta e busca alinhadas na altura", seta.center.y, busca.center.y, 2f)

        val filtroTodos = nodeWithDescription("Todos, 2").boundsInRoot
        assertTrue("filtros ficam embaixo da busca: busca=$busca, filtro=$filtroTodos", filtroTodos.top >= busca.bottom - 1f)

        val salvar = clickableWithText("Salvar escolhas")
        val resumo = nodeWithText("Nada escolhido ainda").boundsInRoot
        assertEquals("botão principal no rodapé compacto tem 48 dp", 48f, salvar.heightDp(), 0.6f)
        assertTrue(
            "resumo fica à esquerda do botão na mesma linha: resumo=$resumo, salvar=${salvar.boundsInRoot}",
            resumo.right <= salvar.boundsInRoot.left + 1f,
        )
        assertTrue(
            "Salvar escolhas inteiro dentro da tela: ${salvar.boundsInRoot} em $tela",
            salvar.boundsInRoot.top >= tela.top - 0.5f &&
                salvar.boundsInRoot.bottom <= tela.bottom + 0.5f &&
                salvar.boundsInRoot.left >= tela.left - 0.5f &&
                salvar.boundsInRoot.right <= tela.right + 0.5f,
        )
        confereInteiro(textoSolto("Salvar escolhas"), "deitado sem teclado")

        val lista = allNodes().first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }.boundsInRoot
        assertTrue("a lista tem altura para pelo menos uma linha inteira (72 dp): ${lista.height / density} dp", lista.height / density >= 72f)
        val nome = textoSolto("Carlos Mendes")
        val telefone = textoSolto("(34) 99321-4455")
        val seletor = nodeWithDescription("Cliente, Carlos Mendes")
        assertTrue("nome inteiro visível: ${nome.boundsInRoot}", nome.boundsInRoot.height >= nome.size.height - 1f && nome.boundsInRoot.height > 0f)
        assertTrue("telefone inteiro visível: ${telefone.boundsInRoot}", telefone.boundsInRoot.height >= telefone.size.height - 1f && telefone.boundsInRoot.height > 0f)
        assertTrue("seletor inteiro visível: ${seletor.boundsInRoot}", seletor.boundsInRoot.height >= 48f * density - 1f)
        assertTrue("a linha inteira fica acima do rodapé", telefone.boundsInRoot.bottom <= salvar.boundsInRoot.top + 1f && seletor.boundsInRoot.bottom <= salvar.boundsInRoot.top + 1f)
    }

    @Test
    fun `landscape with 180dp keyboard keeps search focused above keyboard and shows a contact row`() {
        abrirLista()
        focarBusca()
        val buscaAntes = campoDeBusca()
        assertEquals("a busca ganhou foco antes do teclado abrir", true, buscaAntes.config.getOrNull(SemanticsProperties.Focused))
        val idAntes = buscaAntes.id

        aplicarTeclado(180)
        capturar("deitado-com-teclado")
        naoMostra("Salvar escolhas", "Nada escolhido ainda")
        assertTrue(
            "os filtros somem com teclado aberto: ${descriptions()}",
            listOf("Todos", "Já conversaram", "Escolhidos").none { nome ->
                descriptions().any { it == nome || it.startsWith("$nome, ") }
            },
        )

        val tela = roots().last().boundsInRoot
        val topoDoTeclado = tela.bottom - 180f * density
        val buscaComTeclado = campoDeBusca()
        assertEquals("a busca não perde o foco quando filtros e rodapé somem", true, buscaComTeclado.config.getOrNull(SemanticsProperties.Focused))
        assertEquals("a busca não é recriada quando filtros e rodapé somem", idAntes, buscaComTeclado.id)
        assertTrue(
            "a busca inteira fica visível acima do teclado: ${buscaComTeclado.boundsInRoot}, teclado em $topoDoTeclado",
            buscaComTeclado.boundsInRoot.top >= tela.top - 0.5f &&
                buscaComTeclado.boundsInRoot.bottom <= topoDoTeclado + 0.5f &&
                buscaComTeclado.boundsInRoot.height >= 48f * density - 1f,
        )

        val linha = nodeWithText("Carlos Mendes").boundsInRoot
        assertTrue(
            "pelo menos uma linha de contato tem altura visível acima do teclado: $linha (teclado em $topoDoTeclado)",
            linha.height > 0f && linha.bottom <= topoDoTeclado + 0.5f,
        )

        aplicarTeclado(0)
        mostra("Salvar escolhas", "Nada escolhido ainda")
        filtroTab("Todos")
        val buscaDepois = campoDeBusca()
        assertEquals("a busca mantém o foco quando filtros e rodapé voltam", true, buscaDepois.config.getOrNull(SemanticsProperties.Focused))
        assertEquals("a busca não é recriada quando filtros e rodapé voltam", idAntes, buscaDepois.id)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun `portrait with 300dp keyboard keeps title, filters and footer on screen`() {
        abrirLista()
        aplicarTeclado(300, barraStatusDp = 36)

        val tela = roots().last().boundsInRoot
        val topoDoTeclado = tela.bottom - 300f * density
        mostra(
            "Contatos do celular",
            "2 contatos. Escolha só quem importa.",
            "Nada escolhido ainda", "Salvar escolhas",
        )
        filtroTab("Todos")
        filtroTab("Já conversaram")
        filtroTab("Escolhidos")
        val titulo = nodeWithText("Contatos do celular").boundsInRoot
        val filtro = nodeWithDescription("Todos, 2").boundsInRoot
        val salvar = clickableWithText("Salvar escolhas")
        assertTrue("título continua na tela acima do teclado: $titulo", titulo.height > 0f && titulo.bottom <= topoDoTeclado + 0.5f)
        assertTrue("filtros continuam na tela acima do teclado: $filtro", filtro.height > 0f && filtro.bottom <= topoDoTeclado + 0.5f)
        assertTrue("rodapé continua na tela acima do teclado: ${salvar.boundsInRoot}", salvar.boundsInRoot.height > 0f && salvar.boundsInRoot.bottom <= topoDoTeclado + 0.5f)
        assertEquals("em pé o botão segue com 56 dp", 56f, salvar.heightDp(), 0.6f)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
    fun `compact portrait 360x640 with 300dp keyboard enters soBusca keeps search focused and leaves visible contact list`() {
        abrirLista()
        aplicarTeclado(0, barraStatusDp = 36)
        focarBusca()
        val buscaAntes = campoDeBusca()
        assertEquals("a busca ganhou foco antes do teclado abrir", true, buscaAntes.config.getOrNull(SemanticsProperties.Focused))
        val idAntes = buscaAntes.id

        aplicarTeclado(300, barraStatusDp = 36)
        capturar("em-pe-640-com-teclado")
        naoMostra("Contatos do celular", "Salvar escolhas", "Nada escolhido ainda")
        assertTrue(
            "os filtros somem ao entrar em compacto em 360x640: ${descriptions()}",
            listOf("Todos", "Já conversaram", "Escolhidos").none { nome ->
                descriptions().any { it == nome || it.startsWith("$nome, ") }
            },
        )

        val tela = roots().last().boundsInRoot
        val topoDoTeclado = tela.bottom - 300f * density
        val buscaComTeclado = campoDeBusca()
        assertEquals("a busca não perde o foco ao entrar em compacto em 360x640", true, buscaComTeclado.config.getOrNull(SemanticsProperties.Focused))
        assertEquals("a busca não é recriada ao entrar em compacto em 360x640", idAntes, buscaComTeclado.id)
        assertTrue(
            "a busca inteira fica visível acima do teclado: ${buscaComTeclado.boundsInRoot}, teclado em $topoDoTeclado",
            buscaComTeclado.boundsInRoot.top >= tela.top - 0.5f &&
                buscaComTeclado.boundsInRoot.bottom <= topoDoTeclado + 0.5f &&
                buscaComTeclado.boundsInRoot.height >= 48f * density - 1f,
        )

        val lista = allNodes().first { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }.boundsInRoot
        val alturaVisivelLista = minOf(lista.bottom, topoDoTeclado) - maxOf(lista.top, tela.top)
        assertTrue(
            "a lista em 360x640 com teclado aberto precisa de altura visível real (>= 72 dp): ${alturaVisivelLista / density} dp",
            alturaVisivelLista / density >= 72f,
        )

        val nome = textoSolto("Carlos Mendes")
        val telefone = textoSolto("(34) 99321-4455")
        val seletor = nodeWithDescription("Cliente, Carlos Mendes")
        assertTrue("nome inteiro visível acima do teclado: ${nome.boundsInRoot}", nome.boundsInRoot.height > 0f && nome.boundsInRoot.bottom <= topoDoTeclado + 0.5f)
        assertTrue("telefone inteiro visível acima do teclado: ${telefone.boundsInRoot}", telefone.boundsInRoot.height > 0f && telefone.boundsInRoot.bottom <= topoDoTeclado + 0.5f)
        assertTrue("seletor inteiro visível acima do teclado: ${seletor.boundsInRoot}", seletor.boundsInRoot.height >= 48f * density - 1f && seletor.boundsInRoot.bottom <= topoDoTeclado + 0.5f)

        aplicarTeclado(0, barraStatusDp = 36)
        mostra("Contatos do celular", "Salvar escolhas", "Nada escolhido ainda")
        filtroTab("Todos")
        val buscaDepois = campoDeBusca()
        assertEquals("a busca mantém o foco quando o teclado fecha em 360x640", true, buscaDepois.config.getOrNull(SemanticsProperties.Focused))
        assertEquals("a busca não é recriada quando o teclado fecha em 360x640", idAntes, buscaDepois.id)
    }

    @Test
    fun `landscape loading skeleton announces reading with polite liveRegion`() {
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = null,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
        naoMostra(ContatosTextos.LISTA_LENDO)
        val anuncios = allNodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(ContatosTextos.LISTA_LENDO)
        }
        assertEquals("o esqueleto anuncia a leitura exatamente uma vez", 1, anuncios.size)
        assertEquals(LiveRegionMode.Polite, anuncios.single().config.getOrNull(SemanticsProperties.LiveRegion))
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
    fun `portrait loading announces reading only once on the subtitle and not on the skeleton`() {
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = null,
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
        mostra(ContatosTextos.LISTA_LENDO)
        assertEquals(LiveRegionMode.Polite, nodeWithText(ContatosTextos.LISTA_LENDO).config.getOrNull(SemanticsProperties.LiveRegion))
        val anunciosNoEsqueleto = allNodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(ContatosTextos.LISTA_LENDO)
        }
        assertTrue("em pé o esqueleto não duplica o anúncio: $anunciosNoEsqueleto", anunciosNoEsqueleto.isEmpty())
    }
}
