package com.barberflow.app.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.data.ConversationSessionEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * O cartão e a página "Pessoas sem cadastro" (30/12/2026): a lista de Clientes é só de clientes, ninguém some e bloquear usa o mesmo
 * caminho da ficha. Elenco inventado; agora são 09:10 de 20/12/2026 em São Paulo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PessoasSemCadastroTest : ClientesTelaHarness() {
    private val ana = conversa("ana", "Ana Paula", null, lastSeenAt = at("09:05"))
    private val joao = conversa("joao", "João Entregas", null, lastSeenAt = at("08:00", "2026-12-15"))

    private fun voltarDoAndroid() {
        activity.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    private fun bloquearNaPagina(nome: String) {
        tocar(nodeWithDescription("Bloquear $nome"), "Bloquear $nome")
        mostraUnmerged("Bloquear $nome?")
        clicar("Bloquear")
    }

    @Test
    fun `the card shows even for one person and the page lists most recent first`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        mostraUnmerged("Pessoas sem cadastro", "1 escreveu no WhatsApp", "André Souza")
        assertEquals(Role.Button, clickableWithText("Pessoas sem cadastro").role())
        runBlocking { db.dao().saveMessagingBinding(joao) }
        dados = lerDados()
        settle()
        mostraUnmerged("2 escreveram no WhatsApp")

        abrirSemCadastro()
        mostraUnmerged("Ana Paula", "Escreveu há 5 min", "João Entregas", "Escreveu 15 dez", ClientesTextos.SEM_CADASTRO_RESPONDE)
        naoMostraUnmerged("André Souza", "Novo cliente", "Trazer dos contatos", "Todos")
        assertTrue(topoDaLinha("Ana Paula") < topoDaLinha("João Entregas"))
    }

    @Test
    fun `without anybody there is no card`() {
        semear(listOf(andre), listOf(conversaAndre, estranhoBloqueado))
        abrirTela()
        naoMostraUnmerged("Pessoas sem cadastro")
    }

    @Test
    fun `the screen reader hears who each block button is for and the row says the whole thing`() {
        semear(listOf(andre), listOf(conversaAndre, ana, joao))
        abrirTela()
        abrirSemCadastro()
        assertEquals(Role.Button, nodeWithDescription("Bloquear Ana Paula").role())
        assertEquals(Role.Button, nodeWithDescription("Bloquear João Entregas").role())
        assertEquals(Role.Button, nodeWithDescription("Ana Paula, Escreveu há 5 min").role())
        assertTrue(nodeWithText("Pessoas sem cadastro").config.contains(SemanticsProperties.Heading))
        assertTrue(nodeWithDescription("Bloquear Ana Paula").heightDp() >= 47.5f)
        for (descricao in listOf("Bloquear Ana Paula", "Ana Paula, Escreveu há 5 min")) {
            assertTrue("$descricao não pode ser lido duas vezes", nodeWithDescription(descricao).config.getOrNull(SemanticsProperties.Text).orEmpty().isEmpty())
        }
    }

    @Test
    fun `both ways back lead to the clients list`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostraUnmerged("André Souza", "1 escreveu no WhatsApp")
        abrirSemCadastro()
        voltarDoAndroid()
        mostraUnmerged("André Souza", "1 escreveu no WhatsApp")
        assertFalse("o voltar não fechou o aplicativo", activity.isFinishing)
    }

    @Test
    fun `blocking from the page asks first, removes the line, offers undo and undo brings the person back`() {
        semear(listOf(andre), listOf(conversaAndre, ana, joao))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        mostraUnmerged("Bloquear Ana Paula?")
        clicar("Cancelar")
        assertFalse("cancelar não bloqueia", binding(ana.conversationId)!!.blocked)
        repeat(2) { settle() }

        bloquearNaPagina("Ana Paula")
        esperar("bloqueou") { binding(ana.conversationId)?.blocked == true }
        esperar("a faixa apareceu") { textosUnmerged().contains("Ana Paula bloqueado.") }
        assertNull("a linha saiu", nodeWithDescriptionOrNull("Bloquear Ana Paula"))
        mostraUnmerged("João Entregas", "Desfazer")
        assertFalse("só ela foi bloqueada", binding(joao.conversationId)!!.blocked)

        clicar("Desfazer")
        esperar("desfez") { binding(ana.conversationId)?.blocked == false }
        esperar("a linha voltou") { nodeWithDescriptionOrNull("Bloquear Ana Paula") != null }
    }

    @Test
    fun `leaving the tab while the block is being saved still tells how to unblock`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        val entrou = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        // Segura o banco: a gravação do bloqueio só termina depois de a tela sair.
        val segura = thread { db.runInTransaction { entrou.countDown(); soltar.await(20, TimeUnit.SECONDS) } }
        try {
            assertTrue(entrou.await(10, TimeUnit.SECONDS))
            bloquearNaPagina("Ana Paula")
            assertTrue("ainda gravando", mensagens.isEmpty())
            telaVisivel = false
            settle()
        } finally {
            soltar.countDown()
            segura.join(10_000)
        }
        esperar("bloqueou e avisou") { binding(ana.conversationId)?.blocked == true && mensagens.isNotEmpty() }
        assertEquals(listOf(ClientesTextos.bloqueadoSemDesfazerAviso("Ana Paula")), mensagens.toList())
    }

    @Test
    fun `a tap in the instant the lines move opens nothing, not even on the line that just came in`() {
        semear(listOf(andre), listOf(conversaAndre, joao))
        abrirTela()
        abrirSemCadastro()
        // A Ana escreve agora e entra no lugar do João, que desce.
        runBlocking { db.dao().saveMessagingBinding(ana) }
        dados = lerDados()
        settle()
        for (nome in listOf("Ana Paula", "João Entregas")) nodeWithDescription("Bloquear $nome").config[SemanticsActions.OnClick].action!!.invoke()
        nodeWithDescription("Ana Paula, Escreveu há 5 min").config[SemanticsActions.OnClick].action!!.invoke()
        settle()
        naoMostraUnmerged("Bloquear Ana Paula?", "Bloquear João Entregas?", "É um cliente que já tenho")
        repeat(2) { settle() }
        tocar(nodeWithDescription("Bloquear João Entregas"), "Bloquear João Entregas")
        mostraUnmerged("Bloquear João Entregas?")
    }

    @Test
    fun `before the conversations are read the page does not say the robot answers everybody`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        dados = lerDados().copy(conversationsLoaded = false, conversations = emptyList())
        settle()
        mostraUnmerged(ClientesTextos.SEM_CADASTRO_CONFERINDO)
        // A primeira leitura falhou: não há o que esperar, vale a frase neutra.
        dados = lerDados().copy(conversationsLoaded = false, conversationsFailed = true, conversations = emptyList())
        settle()
        mostraUnmerged(ClientesTextos.ERRO_TITULO, ClientesTextos.SEM_CADASTRO_NAO_CONFERIDO)
        naoMostraUnmerged(ClientesTextos.SEM_CADASTRO_CONFERINDO)
        dados = lerDados()
        settle()
        mostraUnmerged(ClientesTextos.SEM_CADASTRO_RESPONDE)
    }

    @Test
    fun `blocking the last person says so and keeps the undo`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        bloquearNaPagina("Ana Paula")
        esperar("a página diz que não há ninguém") { textosUnmerged().contains("Ninguém sem cadastro") }
        mostraUnmerged("Desfazer")
        naoMostraUnmerged(ClientesTextos.SEM_CADASTRO_RESPONDE)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        naoMostraUnmerged("Pessoas sem cadastro")
        assertNotNull(nodeWithDescriptionOrNull("Bloqueados, 1"))
        mostraUnmerged("Desfazer")
    }

    @Test
    fun `the name opens the same sheet with ja tenho and linking removes the line`() {
        semear(listOf(andre), listOf(ana))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Ana Paula, Escreveu há 5 min"), "Ana Paula")
        mostraUnmerged("Respondendo", "É um cliente que já tenho")
        clicar("É um cliente que já tenho")
        clicar("André Souza")
        clicar("Confirmar")
        esperar("ligou ao André") { binding(ana.conversationId)?.clientId == andre.id }
        esperar("a página ficou vazia e a ficha fechou") { textosUnmerged().contains("Ninguém sem cadastro") && !textosUnmerged().contains("Confirmar") }
    }

    @Test
    fun `whoever waits for the owner shows the special state on the page and stays in com voce`() {
        val sessao = ConversationSessionEntity(ana.conversationId, "", "HUMAN", null, null, null, null, false, at("09:05"), "k")
        semear(listOf(andre), listOf(conversaAndre, ana, thiago, joao), sessoes = listOf(sessao))
        abrirTela()
        assertNotNull("os dois contam em Com você", nodeWithDescriptionOrNull("Com você, 2"))
        abrirSemCadastro()
        assertNotNull(nodeWithDescriptionOrNull("Ana Paula, Pediu atendimento, Escreveu há 5 min"))
        assertNotNull(nodeWithDescriptionOrNull("Thiago, Com você · volta 09:40, Escreveu há 30 min"))
        mostraUnmerged(ClientesTextos.SEM_CADASTRO_RESPONDE_MENOS_COM_VOCE)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        clicarFiltro("Com você")
        mostraUnmerged("Ana Paula", "Thiago")
        naoMostraUnmerged("João Entregas", "Pessoas sem cadastro")
    }

    @Test
    fun `the page text follows the robot`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        robo = robotLigado().copy(paused = true)
        settle()
        mostraUnmerged(ClientesTextos.SEM_CADASTRO_DESLIGADO)
        robo = robotLigado().copy(licensed = false)
        settle()
        mostraUnmerged(ClientesTextos.SEM_CADASTRO_PARADO)
        robo = null
        settle()
        mostraUnmerged(ClientesTextos.SEM_CADASTRO_CONFERINDO)
        naoMostraUnmerged(ClientesTextos.SEM_CADASTRO_RESPONDE)
    }

    @Test
    fun `rotating keeps the page and the open question, and never says there is nobody while loading`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        dados = lerDados(carregado = false).copy(clients = emptyList(), messagingBindings = emptyList())
        girar()
        naoMostraUnmerged("Ninguém sem cadastro", "Clientes")
        dados = lerDados()
        settle()
        mostraUnmerged("Bloquear Ana Paula?")
        clicar("Bloquear")
        esperar("bloqueou depois do giro") { binding(ana.conversationId)?.blocked == true }
    }

    @Test
    fun `a real client never shows on the page while the clients are still being read`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        // Ao girar, as conversas podem chegar antes dos clientes: a do André fica sem dono por um instante.
        dados = lerDados().copy(clients = emptyList(), clientsLoaded = false)
        girar()
        assertNull(nodeWithDescriptionOrNull("Bloquear André Souza"))
        naoMostraUnmerged("André Souza", "Ninguém sem cadastro")
        mostraUnmerged("Carregando…")
        dados = lerDados()
        repeat(2) { settle() }
        assertNull(nodeWithDescriptionOrNull("Bloquear André Souza"))
        assertNotNull(nodeWithDescriptionOrNull("Bloquear Ana Paula"))
        naoMostraUnmerged("Carregando…")
    }

    @Test
    fun `the open question coming back from a rotation blocks nobody until the clients are read`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        // Enquanto a pergunta estava aberta a Ana virou cliente; ao girar, as conversas chegam antes dos clientes.
        runBlocking { db.dao().saveMessagingBinding(ana.copy(clientId = andre.id)) }
        dados = lerDados().copy(clients = emptyList(), clientsLoaded = false)
        girar()
        mostraUnmerged("Bloquear Ana Paula?")
        assertTrue(clickableWithText("Bloquear").config.contains(SemanticsProperties.Disabled))
        // O toque direto na ação passa por cima do botão apagado: nem assim pode gravar.
        clicar("Bloquear")
        repeat(3) { settle() }
        assertFalse(binding(ana.conversationId)!!.blocked)
        mostraUnmerged("Bloquear Ana Paula?")
        dados = lerDados()
        repeat(2) { settle() }
        naoMostraUnmerged("Bloquear Ana Paula?")
        assertFalse(binding(ana.conversationId)!!.blocked)
    }

    @Test
    fun `the person who becomes a client with the question open takes the question away`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        mostraUnmerged("Bloquear Ana Paula?")
        runBlocking { db.dao().saveMessagingBinding(ana.copy(clientId = andre.id)) }
        dados = lerDados()
        repeat(2) { settle() }
        naoMostraUnmerged("Bloquear Ana Paula?")
        mostraUnmerged("Ninguém sem cadastro")
        assertFalse(binding(ana.conversationId)!!.blocked)
    }

    @Test
    fun `the request for com voce leaves the page`() {
        semearElenco()
        abrirTela()
        abrirSemCadastro()
        pedidoComVoce = true
        esperar("chegou em Com você") { nodeWithDescriptionOrNull("Com você, 3") != null }
        assertTrue(filtroSelecionado("Com você, 3") == true)
        clicarFiltro("Todos")
        mostraUnmerged("André Souza")
    }

    @Test
    fun `with no clients at all the card, the search and the empty screen live together`() {
        semear(emptyList(), listOf(ana, joao))
        abrirTela()
        mostraUnmerged("Pessoas sem cadastro", "2 escreveram no WhatsApp", "Nenhum cliente ainda", "Cadastrar à mão", "Buscar por nome ou telefone")
        mostraUnmerged(ClientesTextos.VAZIO_TODOS_TEXTO_COM_SEM_CADASTRO)
        naoMostraUnmerged(ClientesTextos.VAZIO_TODOS_TEXTO)
        assertTrue(topo("Pessoas sem cadastro") < topo("Nenhum cliente ainda"))
        buscar("Ana")
        mostraUnmerged("1 resultado em Todos", "Pessoas sem cadastro", "Ana Paula")
        naoMostraUnmerged("Nenhum cliente ainda", "João Entregas")
    }

    @Test
    fun `touching a phone notice closes the question and the page`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        mostraUnmerged("Bloquear Ana Paula?")
        avisosTocados++
        esperar("a pergunta e a página fecharam") { !textosUnmerged().contains("Bloquear Ana Paula?") && textosUnmerged().contains("André Souza") }
        assertFalse(binding(ana.conversationId)!!.blocked)
    }

    @Test
    fun `when the save fails nobody is blocked, the line stays and there is no undo`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        abrirSemCadastro()
        val sql = db.openHelper.writableDatabase
        for (quando in listOf("INSERT", "UPDATE")) {
            sql.execSQL("CREATE TRIGGER falha_$quando BEFORE $quando ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
        }
        bloquearNaPagina("Ana Paula")
        esperar("a falha foi contada a quem usa") { avisosDoTopo.isNotEmpty() }
        assertFalse(binding(ana.conversationId)!!.blocked)
        assertNotNull("a linha ficou", nodeWithDescriptionOrNull("Bloquear Ana Paula"))
        naoMostraUnmerged("Desfazer")
    }

    @Test
    fun `rotating in com voce keeps the filter while the conversations are still being read`() {
        val sessao = ConversationSessionEntity(ana.conversationId, "", "HUMAN", null, null, null, null, false, at("09:05"), "k")
        semear(emptyList(), listOf(ana), sessoes = listOf(sessao))
        abrirTela()
        clicarFiltro("Com você")
        mostraUnmerged("Ana Paula")
        dados = lerDados().copy(conversations = emptyList(), conversationsLoaded = false)
        girar()
        repeat(2) { settle() }
        dados = lerDados()
        settle()
        assertTrue("continua em Com você", filtroSelecionado("Com você, 1") == true)
    }

    @Test
    fun `while something is being saved the card, the lines and the way back do not answer`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        ocupado = true
        settle()
        assertFalse(clickableWithText("Pessoas sem cadastro").isEnabled())
        nodeWithDescriptionOrNull("Voltar")?.let { error("a página não podia abrir") }
        ocupado = false
        settle()
        abrirSemCadastro()
        ocupado = true
        settle()
        for (descricao in listOf("Bloquear Ana Paula", "Ana Paula, Escreveu há 5 min", "Voltar")) {
            assertFalse("$descricao devia estar desligado", nodeWithDescription(descricao).isEnabled())
        }
        voltarDoAndroid()
        assertNotNull("o voltar do Android também espera", nodeWithDescriptionOrNull("Bloquear Ana Paula"))
        ocupado = false
        settle()
        tocar(nodeWithDescription("Bloquear Ana Paula"), "Bloquear Ana Paula")
        mostraUnmerged("Bloquear Ana Paula?")
    }

    @Test
    fun `the card and the search do not count a real client while the clients are still being read`() {
        semear(listOf(andre), listOf(conversaAndre, ana))
        abrirTela()
        mostraUnmerged("1 escreveu no WhatsApp")
        dados = lerDados().copy(clients = emptyList(), clientsLoaded = false)
        girar()
        naoMostraUnmerged("2 escreveram no WhatsApp", "André Souza")
        dados = lerDados()
        repeat(2) { settle() }
        mostraUnmerged("1 escreveu no WhatsApp", "André Souza")
        buscar("André")
        dados = lerDados().copy(clients = emptyList(), clientsLoaded = false)
        girar()
        naoMostraUnmerged("Pessoas sem cadastro", "André Souza")
    }

    @Test
    fun `search finds both kinds and puts who has no registration under the title`() {
        val anaCliente = cliente("Ana Clara")
        semear(listOf(anaCliente, andre), listOf(ana))
        abrirTela()
        buscar("Ana")
        mostraUnmerged("2 resultados em Todos", "Ana Clara", "Pessoas sem cadastro", "Ana Paula")
        assertTrue(topoDaLinha("Ana Clara") < topo("Pessoas sem cadastro"))
        assertTrue(topo("Pessoas sem cadastro") < topoDaLinha("Ana Paula"))
    }
}
