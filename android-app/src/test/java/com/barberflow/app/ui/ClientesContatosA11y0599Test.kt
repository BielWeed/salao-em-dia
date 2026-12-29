package com.barberflow.app.ui

import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosListaEstado
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.MarcaContato
import com.barberflow.app.contatos.MotivoPulo
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.TipoEscolha
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.contatos.rememberContatosListaEstado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Acessibilidade e responsividade de Clientes, Contatos e ClienteDetalheSheet (lote 0.5.99-clientes-contatos-a11y):
 * - ContatosListaTela: resumo do rodapé (normal e compacto) com LiveRegionMode.Polite; rodapé compacto empilha em
 *   w320dp @ 2.0x mantendo layout lado a lado em paisagem 640x360 @ 1.0x.
 * - ClientesScreen: legenda (busca / bloqueados) com LiveRegionMode.Polite e EmptyClientsCard com heading + Polite.
 * - ClienteDetalheSheet: LinhaNome e BlocoWhatsApp.Conversas com AoLadoOuEmbaixo + estiloSemPartirPalavra.
 * - ContatosTextos: MotivoPulo.NOME_REPETIDO atualizado para "mais de uma pessoa".
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesContatosA11y0599Test : ClientesScreenTestBase() {
    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    private val carlos = ContatoCelular(
        1L,
        "k-carlos",
        "Carlos Mendes",
        listOf(NumeroContato("(34) 99321-4455", null, 2, null)),
    )
    private val gelo = ContatoCelular(
        2L,
        "k-gelo",
        "Distribuidora Gelo",
        listOf(NumeroContato("(34) 3232-1100", null, 3, null)),
    )

    private fun rolarAteOFimNaJanelaDeCima() {
        repeat(8) {
            val rolavel = roots().last().walk().firstOrNull {
                it.config.contains(SemanticsActions.ScrollBy) &&
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
            } ?: return
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, falta)
            settle()
        }
    }

    @Test
    fun `contatos footer resumo exposes polite liveRegion in normal and compact modes`() {
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(carlos), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("Nada escolhido ainda").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        tocar(nodeWithDescription("Cliente, Carlos Mendes"), "Cliente Carlos Mendes")
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("1 cliente").config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h400dp-xhdpi")
    fun `contatos compact footer in w320dp at 2_0x stacks resumo above save button without clipping`() {
        mostrar(fontScale = 2.0f) {
            val estado = remember {
                ContatosListaEstado(
                    marcas = mapOf(
                        "k-carlos" to MarcaContato(TipoEscolha.CLIENTE),
                        "k-gelo" to MarcaContato(TipoEscolha.BLOQUEAR),
                    ),
                )
            }
            ContatosListaTela(
                estado = estado,
                leitura = LeituraContatos.Lidos(listOf(carlos, gelo), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }

        val tela = roots().first().boundsInRoot
        val resumoTexto = textoSolto("1 cliente · 1 bloqueado")
        val salvarBotao = clickableWithText(ContatosTextos.SALVAR_ESCOLHAS)
        val salvarTexto = textoSolto(ContatosTextos.SALVAR_ESCOLHAS)

        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("1 cliente · 1 bloqueado").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        confereInteiro(resumoTexto, "resumo rodape compacto 320dp 2_0x")
        confereInteiro(salvarTexto, "salvar rodape compacto 320dp 2_0x")
        assertTrue("botao salvar precisa ter >= 48dp (${salvarBotao.heightDp()})", salvarBotao.heightDp() >= 47.5f)
        assertTrue(
            "resumo precisa ficar dentro da largura da tela: ${resumoTexto.boundsInRoot} em $tela",
            resumoTexto.boundsInRoot.left >= tela.left - 0.5f && resumoTexto.boundsInRoot.right <= tela.right + 0.5f,
        )
        assertTrue(
            "Salvar escolhas precisa ficar dentro da tela: ${salvarBotao.boundsInRoot} em $tela",
            salvarBotao.boundsInRoot.left >= tela.left - 0.5f &&
                salvarBotao.boundsInRoot.right <= tela.right + 0.5f &&
                salvarBotao.boundsInRoot.bottom <= tela.bottom + 0.5f,
        )
        assertTrue(
            "em w320dp 2_0x o botao Salvar escolhas deve empilhar abaixo do resumo: salvar=${salvarBotao.boundsInRoot.top}, resumo=${resumoTexto.boundsInRoot.bottom}",
            salvarBotao.boundsInRoot.top >= resumoTexto.boundsInRoot.bottom - 1f,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `contatos compact footer in landscape 640x360 at 1_0x keeps resumo beside save button`() {
        mostrar(fontScale = 1.0f) {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = LeituraContatos.Lidos(listOf(carlos), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }

        val resumoNode = nodeWithText("Nada escolhido ainda")
        val salvarBotao = clickableWithText(ContatosTextos.SALVAR_ESCOLHAS)
        assertEquals(LiveRegionMode.Polite, resumoNode.config.getOrNull(SemanticsProperties.LiveRegion))
        assertEquals("botao compacto em paisagem deve manter 48dp", 48f, salvarBotao.heightDp(), 0.6f)
        assertTrue(
            "em 640x360 1_0x resumo fica a esquerda do botao na mesma linha: resumo=${resumoNode.boundsInRoot}, salvar=${salvarBotao.boundsInRoot}",
            resumoNode.boundsInRoot.right <= salvarBotao.boundsInRoot.left + 1f &&
                resumoNode.boundsInRoot.top < salvarBotao.boundsInRoot.bottom &&
                salvarBotao.boundsInRoot.top < resumoNode.boundsInRoot.bottom,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
    fun `contatos compact footer in landscape 640x360 at 2_0x keeps resumo beside save button`() {
        mostrar(fontScale = 2.0f) {
            val estado = remember {
                ContatosListaEstado(
                    marcas = mapOf(
                        "k-carlos" to MarcaContato(TipoEscolha.CLIENTE),
                        "k-gelo" to MarcaContato(TipoEscolha.BLOQUEAR),
                    ),
                )
            }
            ContatosListaTela(
                estado = estado,
                leitura = LeituraContatos.Lidos(listOf(carlos, gelo), truncado = false),
                clientes = emptyList(),
                conversas = emptyList(),
                onSalvar = {},
                onFechar = {},
            )
        }

        val tela = roots().first().boundsInRoot
        val resumoTexto = textoSolto("1 cliente · 1 bloqueado")
        val salvarBotao = clickableWithText(ContatosTextos.SALVAR_ESCOLHAS)
        val salvarTexto = textoSolto(ContatosTextos.SALVAR_ESCOLHAS)

        confereInteiro(resumoTexto, "resumo rodape compacto 640x360 2_0x")
        confereInteiro(salvarTexto, "salvar rodape compacto 640x360 2_0x")
        assertTrue("botao salvar precisa ter >= 48dp (${salvarBotao.heightDp()})", salvarBotao.heightDp() >= 47.5f)
        assertTrue(
            "em 640x360 2_0x resumo fica a esquerda do botao na mesma linha: resumo=${resumoTexto.boundsInRoot}, salvar=${salvarBotao.boundsInRoot}",
            resumoTexto.boundsInRoot.right <= salvarBotao.boundsInRoot.left + 1f &&
                resumoTexto.boundsInRoot.top < salvarBotao.boundsInRoot.bottom &&
                salvarBotao.boundsInRoot.top < resumoTexto.boundsInRoot.bottom,
        )
        assertTrue(
            "Salvar escolhas precisa ficar dentro da tela: ${salvarBotao.boundsInRoot} em $tela",
            salvarBotao.boundsInRoot.right <= tela.right + 0.5f &&
                salvarBotao.boundsInRoot.bottom <= tela.bottom + 0.5f,
        )
    }

    @Test
    fun `clientes screen search legend and blocked legend expose polite liveRegion`() {
        semearElenco()
        abrirTela()

        buscar("Bru")
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText("1 resultado em Todos").config.getOrNull(SemanticsProperties.LiveRegion),
        )

        buscar("")
        clicarFiltro("Bloqueados")
        assertEquals(
            LiveRegionMode.Polite,
            nodeWithText(ClientesTextos.BLOQUEADOS_LEGENDA).config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    @Test
    fun `clientes screen EmptyClientsCard exposes heading and polite liveRegion on title`() {
        semearElenco()
        abrirTela()

        buscar("ZezinhoInexistente")
        val titulo = nodeWithText(ClientesTextos.SEM_RESULTADO_TITULO)
        assertTrue(
            "EmptyClientsCard titulo precisa ter heading()",
            titulo.config.contains(SemanticsProperties.Heading),
        )
        assertEquals(
            LiveRegionMode.Polite,
            titulo.config.getOrNull(SemanticsProperties.LiveRegion),
        )

        clicar(ClientesTextos.LIMPAR_BUSCA)
        naoMostra(ClientesTextos.SEM_RESULTADO_TITULO)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `cliente detalhe LinhaNome in w320dp at 2_0x stacks and keeps WhatsApp and long names whole`() {
        val alexsandro = cliente(
            "Alexsandro",
            "(34) 99654-7788",
            source = encodeOrigem(OrigemCliente.Contatos("Constantino")),
        )
        semear(listOf(alexsandro))
        val detalhe = detalheDe("Alexsandro")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar(fontScale = 2.0f) {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = candidatos,
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        rolarAteOFimNaJanelaDeCima()
        val sheet = roots().last().boundsInRoot
        val rotuloApp = unmergedTextInside(ClientesTextos.NOME_NO_APP, sheet)
        val rotuloWhatsApp = unmergedTextInside(ClientesTextos.NOME_NO_WHATSAPP, sheet)
        val valorConstantino = unmergedTextInside("Constantino", sheet)
        val valoresAlexsandro = allUnmergedNodes().filter { no ->
            no.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "Alexsandro"
        }
        assertTrue("esperava Alexsandro na folha", valoresAlexsandro.isNotEmpty())

        confereInteiro(rotuloApp, "LinhaNome Nome no app 320dp 2_0x")
        confereInteiro(rotuloWhatsApp, "LinhaNome Nome no WhatsApp 320dp 2_0x")
        confereInteiro(valorConstantino, "LinhaNome Constantino 320dp 2_0x")
        valoresAlexsandro.forEach { confereInteiro(it, "LinhaNome Alexsandro 320dp 2_0x") }

        for (no in listOf(rotuloApp, rotuloWhatsApp, valorConstantino, valoresAlexsandro.last())) {
            assertTrue(
                "texto nao pode vazar lateralmente: ${no.boundsInRoot} em $sheet",
                no.boundsInRoot.left >= sheet.left - 0.5f && no.boundsInRoot.right <= sheet.right + 0.5f,
            )
        }
        assertTrue(
            "Constantino deve empilhar abaixo de Nome no WhatsApp em 320dp 2_0x",
            valorConstantino.boundsInRoot.top >= rotuloWhatsApp.boundsInRoot.bottom - 1f,
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `cliente detalhe BlocoWhatsApp Conversas in w320dp at 2_0x stacks and keeps Corrigir 48dp button`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        semear(listOf(marcos), listOf(conversa("m1", "Constantino", marcos, paused = true)))
        val detalhe = detalheDe("Marcos Silva")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar(fontScale = 2.0f) {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = candidatos,
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        rolarAteOFimNaJanelaDeCima()
        val sheet = roots().last().boundsInRoot
        val apareceTexto = unmergedTextInside(ClientesTextos.apareceComo("Constantino"), sheet)
        val corrigirBotao = nodeWithDescription("Corrigir conversa Constantino")

        confereInteiro(apareceTexto, "BlocoWhatsApp Conversas 320dp 2_0x")
        assertEquals(Role.Button, corrigirBotao.role())
        assertTrue("Corrigir precisa ter >= 48dp de largura (${corrigirBotao.widthDp()})", corrigirBotao.widthDp() >= 47.5f)
        assertTrue("Corrigir precisa ter >= 48dp de altura (${corrigirBotao.heightDp()})", corrigirBotao.heightDp() >= 47.5f)
        assertTrue(
            "Corrigir deve empilhar abaixo do texto em 320dp 2_0x: botao=${corrigirBotao.boundsInRoot.top}, texto=${apareceTexto.boundsInRoot.bottom}",
            corrigirBotao.boundsInRoot.top >= apareceTexto.boundsInRoot.bottom - 1f,
        )
    }

    @Test
    fun `cliente detalhe BlocoWhatsApp Conversas at 1_0x keeps spacing between label and Corrigir button`() {
        val bruno = cliente("Bruno Lima", "(34) 99702-3344")
        semear(listOf(bruno), listOf(conversa("b1", "Bruno Lima", bruno, paused = true)))
        val detalhe = detalheDe("Bruno Lima")
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar(fontScale = 1.0f) {
            ClienteDetalheSheet(
                detalhe = detalhe,
                candidatos = candidatos,
                acoes = acoes,
                bindings = bindings,
                host = hostAgora(),
                onFechar = {},
                onEditar = {},
                onBloqueou = { _, _ -> },
            )
        }

        rolarAteOFimNaJanelaDeCima()
        val sheet = roots().last().boundsInRoot
        val apareceTexto = unmergedTextInside(ClientesTextos.apareceComo("Bruno Lima"), sheet)
        val corrigirBotao = nodeWithDescription("Corrigir conversa Bruno Lima")

        assertEquals(Role.Button, corrigirBotao.role())
        assertTrue("Corrigir precisa ter >= 48dp de altura (${corrigirBotao.heightDp()})", corrigirBotao.heightDp() >= 47.5f)
        assertTrue(
            "em 1_0x Corrigir fica ao lado com folga >= 12dp: espaco=${(corrigirBotao.boundsInRoot.left - apareceTexto.boundsInRoot.right) / density}dp",
            corrigirBotao.boundsInRoot.left - apareceTexto.boundsInRoot.right >= 11.5f * density,
        )
    }

    @Test
    fun `motivoDoPulo NOME_REPETIDO says mais de uma pessoa`() {
        assertEquals(
            "Nome repetido: bloquear pegaria mais de uma pessoa.",
            ContatosTextos.motivoDoPulo(MotivoPulo.NOME_REPETIDO),
        )
    }
}
