package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A tela Clientes inteira — parte 1 (lista, filtros, bloqueio/Desfazer, busca, vazios, folhas e rotação). Elenco
 * inventado do desenho; agora são 09:10 de 20/12/2026 em São Paulo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesScreenListaEFiltrosTest : ClientesScreenTestBase() {
    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    // ---- Tela 01 -----------------------------------------------------------------------------------------------------------

    @Test
    fun `elenco renders screen 01 rows in order`() {
        semearElenco()
        abrirTela()
        mostra(
            "4 CADASTRADOS", "Clientes", "Instalação", "Robô ligado · atendendo 2 agora",
            "Trazer dos contatos", "Ver todos que escreveram (3)", "Novo cliente",
        )
        mostraUnmerged(
            "+55 34 99877-1203", "Escreveu há 5 min · não é cliente",
            "André Souza", "(34) 99811-2020", "Veio 28 nov", "Bruno Lima", "Com você · volta 09:58", "Veio 3 dez",
            "Renato Dias", "Rodrigo Alves", "Bloqueado",
        )
        val dicaBusca = textoSolto("Buscar por nome ou telefone")
        assertTrue(
            "campo de busca não deve duplicar a dica no nó mesclado",
            nodeWithDescription(ClientesTextos.DESCRICAO_BUSCA).config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty(),
        )
        assertTrue("o filtro Todos começa escolhido", filtroSelecionado("Todos") == true)
        // Os números dos filtros são os totais: Com você = Bruno, Renato e Thiago; Bloqueados = Rodrigo e o número bloqueado.
        assertNotNull(nodeWithDescriptionOrNull("Com você, 3"))
        assertNotNull(nodeWithDescriptionOrNull("Bloqueados, 2"))
        // Quem escreveu e não é cliente: só o mais recente aparece; o resto fica atrás do "Ver todos".
        naoMostraUnmerged("Thiago", "+55 34 99102-7744", "+55 34 98811-0022")
        naoMostra("Mostrar menos")

        val ordem = listOf(
            topo("4 CADASTRADOS"), topo("Robô ligado · atendendo 2 agora"), dicaBusca.boundsInRoot.top,
            topoDaDescricao("Todos"), topo("Trazer dos contatos"), topoDaLinha("+55 34 99877-1203"), topo("Ver todos que escreveram (3)"),
            topoDaLinha("André Souza"), topoDaLinha("Bruno Lima"), topoDaLinha("Renato Dias"), topoDaLinha("Rodrigo Alves"),
        )
        assertEquals("a tela devia seguir a ordem do desenho; tops: $ordem", ordem.sorted(), ordem)
        assertEquals("sem erro nem aviso no topo", emptyList<String>(), avisosDoTopo.toList())
    }

    @Test
    fun `ver todos que escreveram opens the strangers in the card and mostrar menos folds them`() {
        semearElenco()
        abrirTela()
        clicar("Ver todos que escreveram (3)")
        mostraUnmerged("+55 34 99877-1203", "+55 34 99102-7744", "Thiago")
        mostra("Mostrar menos")
        naoMostra("Ver todos que escreveram (3)")
        assertTrue("os clientes continuam abaixo", topoDaLinha("Thiago") < topoDaLinha("André Souza"))

        clicar("Mostrar menos")
        naoMostraUnmerged("Thiago", "+55 34 99102-7744")
        naoMostra("Mostrar menos")
        mostra("Ver todos que escreveram (3)")
    }

    // ---- Tela 02: Com você -------------------------------------------------------------------------------------------------

    @Test
    fun `com voce filter shows rows with own state lines`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Com você")
        mostraUnmerged(
            "Renato Dias", "Você corrigiu a conversa", "Só volta quando você devolver",
            "Thiago", "Você respondeu", "Volta sozinho às 09:40", "Bruno Lima", "Volta sozinho às 09:58",
        )
        textoSolto("Buscar em Com você")
        naoMostraUnmerged("André Souza", "Rodrigo Alves")
        naoMostra("Trazer dos contatos", "Ver todos que escreveram (3)")
        assertTrue(filtroSelecionado("Com você, 3") == true)
        // A ordem do robô: quem não volta sozinho primeiro, depois por quem volta mais cedo.
        assertTrue(topoDaLinha("Renato Dias") < topoDaLinha("Thiago"))
        assertTrue(topoDaLinha("Thiago") < topoDaLinha("Bruno Lima"))
    }

    @Test
    fun `com voce with nobody waiting says ninguem esperando voce and keeps the new client button`() {
        semear(listOf(andre), listOf(conversaAndre))
        abrirTela()
        clicarFiltro("Com você")
        mostra("Ninguém esperando você", "O robô está cuidando de todas as conversas.", "Novo cliente")
    }

    @Test
    fun `blocked filter shows the legend the blocked people and a hook that does nothing yet`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Bloqueados")
        mostra("O robô não responde estas pessoas.", "Bloquear dos contatos")
        mostraUnmerged("Rodrigo Alves", "+55 34 98811-0022")
        textoSolto("Buscar em Bloqueados")
        naoMostra("Trazer dos contatos")
        naoMostraUnmerged("Bruno Lima")
        val antes = conversasDoBanco().size
        clicar("Bloquear dos contatos")
        assertEquals("o atalho ainda não faz nada: nenhuma sheet, nenhuma linha nova", antes, conversasDoBanco().size)
        naoMostra("Editar cliente", "Bloquear")
        assertTrue("e nunca cria marcador antes do T15", marcadoresNoBanco().isEmpty())
    }

    // ---- Tela 03d: bloquear, a faixa e o Desfazer ------------------------------------------------------------------------

    @Test
    fun `blocking bruno shows the undo banner with counts already updated`() {
        semearElenco()
        abrirTela()
        clicarLinha("Bruno Lima")
        mostra("Devolver ao robô", "Bloquear")
        clicar("Bloquear")
        mostra("Bloquear Bruno Lima?")
        clicar("Bloquear")
        esperar("o bloqueio foi gravado") { binding(conversaBruno.conversationId)?.blocked == true }
        esperar("a faixa apareceu") { texts().contains("Bruno Lima bloqueado.") }

        mostra("Bruno Lima bloqueado.", "Desfazer")
        naoMostra("Novo cliente", "Bloquear Bruno Lima?")
        // Contagens já atualizadas (03d): Com você 3 -> 2, Bloqueados 2 -> 3, e o Bruno ganha o selo Bloqueado em Todos.
        esperar("os números mudaram") { nodeWithDescriptionOrNull("Com você, 2") != null && nodeWithDescriptionOrNull("Bloqueados, 3") != null }
        assertEquals("a faixa é a mensagem: o topo não repete", listOf(""), mensagens.toList())
    }

    @Test
    fun `undo restores bruno com voce and the strip goes away`() {
        semearElenco()
        abrirTela()
        clicarLinha("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("a faixa apareceu") { texts().contains("Desfazer") }

        clicar("Desfazer")
        esperar("o Bruno voltou") { binding(conversaBruno.conversationId)?.blocked == false }
        val volta = binding(conversaBruno.conversationId)!!
        assertTrue("a pausa de 1 hora volta como estava", volta.paused)
        assertEquals(at("08:58"), volta.pausedAt)
        esperar("os números voltaram") { nodeWithDescriptionOrNull("Com você, 3") != null && nodeWithDescriptionOrNull("Bloqueados, 2") != null }
        naoMostra("Desfazer", "Bruno Lima bloqueado.")
        mostra("Novo cliente")
        mostraUnmerged("Com você · volta 09:58")
        assertTrue("o aviso final é o do desfazer", mensagens.contains("Bloqueio desfeito."))
    }

    @Test
    fun `undo that the conversation changed meanwhile is refused with a warning and changes nothing`() {
        semearElenco()
        abrirTela()
        clicarLinha("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("a faixa apareceu") { texts().contains("Desfazer") }
        // Antes do toque, o dono desbloqueia por outro caminho: a geração da conversa mudou e o desfazer não vale mais.
        runBlocking { check(bindings.unblock(conversaBruno.conversationId, agora)) }
        val depois = binding(conversaBruno.conversationId)!!

        clicar("Desfazer")
        esperar("o aviso de recusa") { avisosDoTopo.contains(ClientesTextos.DESFAZER_RECUSADO) }
        assertEquals("nada foi regravado", depois, binding(conversaBruno.conversationId))
        naoMostra("Desfazer")
    }

    // ---- Busca ----------------------------------------------------------------------------------------------------------------

    @Test
    fun `search runs inside the chosen filter and says how many results`() {
        semearElenco()
        abrirTela()
        buscar("Bru")
        mostra("1 resultado em Todos")
        mostraUnmerged("Bruno Lima")
        naoMostraUnmerged("André Souza", "Renato Dias")

        clicarFiltro("Bloqueados")
        mostra("Nenhum cliente encontrado", "Limpar busca")
        naoMostraUnmerged("Bruno Lima")
        clicar("Limpar busca")
        naoMostra("Nenhum cliente encontrado")
        mostraUnmerged("Rodrigo Alves", "+55 34 98811-0022")
    }

    // ---- Vazios e carregamento -------------------------------------------------------------------------------------------

    @Test
    fun `empty catalog shows nenhum cliente ainda without the new client button and cadastrar a mao opens the form`() {
        abrirTela()
        mostra(
            "NENHUM CADASTRADO", "Robô ligado", "Nenhum cliente ainda", "Trazer dos contatos", "Cadastrar à mão",
        )
        // Sem cliente e sem bloqueado os filtros somem; sem lista não há o que buscar; o botão flutuante dá lugar ao do meio.
        naoMostra("Novo cliente")
        assertTrue(
            "sem lista a dica da busca não aparece nem sem mesclar",
            allUnmergedNodes().none { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Buscar por nome ou telefone" } },
        )
        assertNull(nodeWithDescriptionOrNull("Todos"))

        clicar("Cadastrar à mão")
        mostra("Adicionar cliente")
        assertEquals("abrir o formulário não grava nada", emptyList<Any>(), clientesDoBanco())
    }

    @Test
    fun `empty catalog with blocked people keeps the filters`() {
        semear(conversas = listOf(estranhoBloqueado))
        abrirTela()
        mostra("Nenhum cliente ainda")
        assertNotNull(nodeWithDescriptionOrNull("Bloqueados, 1"))
    }

    @Test
    fun `while the data is still loading the empty screen never flashes`() {
        abrirTela(carregado = false)
        naoMostra("Nenhum cliente ainda", "Trazer dos contatos", "Cadastrar à mão")
    }

    // ---- O cartão Esperando atendimento (D1) ----------------------------------------------------------------------------

    @Test
    fun `the waiting card never promises a return by itself and the button hands it back`() {
        val felipe = cliente("Felipe Ramos", "(34) 99540-1188")
        val conversaFelipe = conversa("f1", "Felipe Ramos", felipe, lastSeenAt = at("09:06"))
        val sessao = ConversationSessionEntity(conversaFelipe.conversationId, felipe.id, "HUMAN", null, null, null, null, false, at("09:06"), "k")
        semear(listOf(felipe), listOf(conversaFelipe), sessoes = listOf(sessao))
        abrirTela()
        mostra(
            "Esperando atendimento (1)", "Pediram para falar com uma pessoa. O robô não responde a essas pessoas até você devolver.",
        )
        mostraUnmerged("Pediu atendimento")
        assertTrue("nada de volta sozinha em 1 hora", textosUnmerged().none { it.contains("1 hora") || it.contains("volta sozinho") })
        assertTrue("descrição sem volta sozinha em 1 hora", descriptions().none { it.contains("1 hora") || it.contains("volta sozinho") })
        tocar(nodeWithDescription("Devolver ao robô: Felipe Ramos"), "Devolver ao robô")
        esperar("o pedido foi devolvido") { mensagens.contains("Conversa devolvida ao robô.") }
        runBlocking { assertNull("a sessão de espera foi apagada", db.dao().conversation(conversaFelipe.conversationId)) }
    }

    // ---- Robô geral e Instalação -------------------------------------------------------------------------------------------

    @Test
    fun `resolver and the installation pill go where the card and the header say`() {
        semearElenco()
        robo = robotLigado().copy(licensed = false)
        abrirTela()
        mostra("Falta ativar este aparelho na Instalação.", "Resolver")
        clicar("Resolver")
        assertEquals(listOf<Destination>(Destination.InstalacaoItem(InstallItem.ATIVACAO)), destinos.toList())
        clicar("Instalação")
        assertEquals(Destination.Instalacao, destinos.last())
    }

    @Test
    fun `reading the robot still shows conferindo and never robo ligado`() {
        semearElenco()
        robo = null
        abrirTela()
        mostra("Conferindo…")
        naoMostra("Robô ligado", "Robô ligado · atendendo 2 agora")
    }

    // ---- Folhas -----------------------------------------------------------------------------------------------------------

    @Test
    fun `a client who has not written offers no bloquear and the screen never creates a marker`() {
        val diego = cliente("Diego Costa", "(34) 99654-7788", source = encodeOrigem(OrigemCliente.Contatos("Diego Costa")))
        semear(listOf(diego))
        abrirTela()
        clicarLinha("Diego Costa")
        mostra("Ainda não escreveu", "Editar", "Nome no app", "Nome no WhatsApp")
        // O Bloquear de quem nunca escreveu cria o marcador, e quem cria é o T12/T13 (e só depois do T15 apagar o painel antigo).
        naoMostra("Bloquear")
        assertTrue(marcadoresNoBanco().isEmpty())
        assertTrue(conversasDoBanco().isEmpty())
    }

    @Test
    fun `editing a client who wrote tells how the name shows on whatsapp and saving changes only the app`() {
        val gustavo = cliente("Gustavo Reis", source = "whatsapp")
        val conversaGustavo = conversa("u1", "Gustavo Reis", gustavo)
        semear(listOf(gustavo), listOf(conversaGustavo))
        abrirTela()
        clicarLinha("Gustavo Reis")
        clicar("Editar")
        mostra(
            "Editar cliente",
            "No WhatsApp aparece como “Gustavo Reis”. Mudar o nome aqui não muda isso: o robô continua reconhecendo.",
        )
        digitar("Nome", "Gustavo dos Reis")
        clicar("Salvar cliente")
        esperar("o cliente foi salvo") { clienteNoBanco(gustavo.id)?.name == "Gustavo dos Reis" }
        assertEquals("o rótulo da conversa não muda", "Gustavo Reis", binding(conversaGustavo.conversationId)?.displayLabel)
        esperar("a folha fechou e a lista mostra o nome novo") { textosUnmerged().contains("Gustavo dos Reis") && !texts().contains("Editar cliente") }
    }

    @Test
    fun `novo cliente button opens the form and the client appears in the list after saving`() {
        semear(listOf(andre), listOf(conversaAndre))
        abrirTela()
        clicar("Novo cliente")
        mostra("Adicionar cliente")
        digitar("Nome", "Paulo Freitas")
        digitar("Telefone", "34991112233")
        clicar("Adicionar cliente")
        esperar("o cliente foi gravado") { clientesDoBanco().any { it.name == "Paulo Freitas" } }
        esperar("a lista mostra o cliente novo") { textosUnmerged().contains("Paulo Freitas") }
        assertTrue("cliente cadastrado à mão não cria conversa nem marcador", marcadoresNoBanco().isEmpty())
    }

    // ---- Girar a tela --------------------------------------------------------------------------------------------------------

    @Test
    fun `rotation keeps filter, query and open sheet`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Bloqueados")
        buscar("Rod")
        mostraUnmerged("Rodrigo Alves")
        clicarLinha("Rodrigo Alves")
        mostra("Desbloquear")

        recriar()

        assertTrue("o filtro continua em Bloqueados", filtroSelecionado("Bloqueados, 2") == true)
        assertEquals("Rod", campoDeBusca().config.getOrNull(SemanticsProperties.EditableText)?.text)
        mostra("Desbloquear", "Bloqueado")
        // A folha aberta ainda age: desbloquear grava e fecha.
        clicar("Desbloquear")
        esperar("desbloqueou") { binding(conversaRodrigo.conversationId)?.blocked == false }
    }

    @Test
    fun `rotation drops the undo strip since the photo lives only in memory and nothing is changed`() {
        semearElenco()
        abrirTela()
        clicarLinha("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("a faixa apareceu") { texts().contains("Desfazer") }

        recriar()

        naoMostra("Desfazer")
        assertTrue("o bloqueio continua valendo", binding(conversaBruno.conversationId)!!.blocked)
        mostra("Novo cliente")
    }

    // ---- Correções da revisão do T7 ------------------------------------------------------------------------------------------

    @Test
    fun `unblocking the last blocked stranger with nobody registered brings todos back instead of an empty blocked filter`() {
        semear(conversas = listOf(estranhoBloqueado))
        abrirTela()
        clicarFiltro("Bloqueados")
        mostra("Bloquear dos contatos")
        mostraUnmerged("+55 34 98811-0022")
        clicarLinha("+55 34 98811-0022")
        clicar("Desbloquear")
        esperar("desbloqueou") { binding(estranhoBloqueado.conversationId)?.blocked == false }
        // Sem cadastrado nem bloqueado os filtros somem: a tela tem de voltar para Todos, com a pessoa à vista.
        esperar("a tela voltou para Todos") {
            allUnmergedNodes().any { it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == "Buscar por nome ou telefone" }
        }
        mostraUnmerged("+55 34 98811-0022")
        naoMostra("Ninguém bloqueado", "Bloquear dos contatos")
        assertNull("os filtros sumiram porque não há o que filtrar", nodeWithDescriptionOrNull("Todos"))
    }

    @Test
    fun `rotation with the blocked filter chosen keeps it while the data is still loading`() {
        semear(listOf(andre, rodrigo), listOf(conversaAndre, conversaRodrigo))
        abrirTela()
        clicarFiltro("Bloqueados")
        mostraUnmerged("Rodrigo Alves")
        // Depois de girar a tela os dados chegam vazios por um instante: o filtro escolhido não pode ser apagado por isso.
        dados = lerDados(carregado = false).copy(clients = emptyList(), messagingBindings = emptyList(), conversations = emptyList())
        recriar()
        dados = lerDados()
        settle()
        assertTrue("o filtro continua em Bloqueados", filtroSelecionado("Bloqueados, 1") == true)
    }
}
