package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tela Clientes inteira (T7): robô geral, busca, filtros, lista, folhas e a faixa Desfazer, com banco de verdade em memória.
 * Depois de cada gravação a tela recebe os dados relidos do banco, como o aplicativo faz. Elenco inventado do desenho; agora
 * são 09:10 de 20/12/2026 em São Paulo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesScreenTest : ClientesTelaHarness() {
    // ---- Tela 01 -----------------------------------------------------------------------------------------------------------

    @Test
    fun `elenco renders screen 01 rows in order`() {
        semearElenco()
        abrirTela()
        mostra(
            "4 CADASTRADOS", "Clientes", "Instalação", "Robô ligado · atendendo 2 agora", "Buscar por nome ou telefone",
            "Trazer dos contatos", "+55 34 99877-1203", "Escreveu há 5 min · não é cliente", "Ver todos que escreveram (3)",
            "André Souza", "(34) 99811-2020", "Veio 28 nov", "Bruno Lima", "Com você · volta 09:58", "Veio 3 dez",
            "Renato Dias", "Rodrigo Alves", "Bloqueado", "Novo cliente",
        )
        assertTrue("o filtro Todos começa escolhido", filtroSelecionado("Todos") == true)
        // Os números dos filtros são os totais: Com você = Bruno, Renato e Thiago; Bloqueados = Rodrigo e o número bloqueado.
        assertNotNull(nodeWithDescriptionOrNull("Com você, 3"))
        assertNotNull(nodeWithDescriptionOrNull("Bloqueados, 2"))
        // Quem escreveu e não é cliente: só o mais recente aparece; o resto fica atrás do "Ver todos".
        naoMostra("Thiago", "+55 34 99102-7744", "+55 34 98811-0022", "Mostrar menos")

        val ordem = listOf(
            topo("4 CADASTRADOS"), topo("Robô ligado · atendendo 2 agora"), topo("Buscar por nome ou telefone"),
            topoDaDescricao("Todos"), topo("Trazer dos contatos"), topo("+55 34 99877-1203"), topo("Ver todos que escreveram (3)"),
            topo("André Souza"), topo("Bruno Lima"), topo("Renato Dias"), topo("Rodrigo Alves"),
        )
        assertEquals("a tela devia seguir a ordem do desenho; tops: $ordem", ordem.sorted(), ordem)
        assertEquals("sem erro nem aviso no topo", emptyList<String>(), avisosDoTopo.toList())
    }

    @Test
    fun `ver todos que escreveram opens the strangers in the card and mostrar menos folds them`() {
        semearElenco()
        abrirTela()
        clicar("Ver todos que escreveram (3)")
        mostra("+55 34 99877-1203", "+55 34 99102-7744", "Thiago", "Mostrar menos")
        naoMostra("Ver todos que escreveram (3)")
        assertTrue("os clientes continuam abaixo", topo("Thiago") < topo("André Souza"))

        clicar("Mostrar menos")
        naoMostra("Thiago", "+55 34 99102-7744", "Mostrar menos")
        mostra("Ver todos que escreveram (3)")
    }

    // ---- Tela 02: Com você -------------------------------------------------------------------------------------------------

    @Test
    fun `com voce filter shows rows with own state lines`() {
        semearElenco()
        abrirTela()
        clicar("Com você")
        mostra(
            "Buscar em Com você", "Renato Dias", "Você corrigiu a conversa", "Só volta quando você devolver",
            "Thiago", "Você respondeu", "Volta sozinho às 09:40", "Bruno Lima", "Volta sozinho às 09:58",
        )
        naoMostra("André Souza", "Rodrigo Alves", "Trazer dos contatos", "Ver todos que escreveram (3)")
        assertTrue(filtroSelecionado("Com você, 3") == true)
        // A ordem do robô: quem não volta sozinho primeiro, depois por quem volta mais cedo.
        assertTrue(topo("Renato Dias") < topo("Thiago"))
        assertTrue(topo("Thiago") < topo("Bruno Lima"))
    }

    @Test
    fun `com voce with nobody waiting says ninguem esperando voce and keeps the new client button`() {
        semear(listOf(andre), listOf(conversaAndre))
        abrirTela()
        clicar("Com você")
        mostra("Ninguém esperando você", "O robô está cuidando de todas as conversas.", "Novo cliente")
    }

    @Test
    fun `blocked filter shows the legend the blocked people and a hook that does nothing yet`() {
        semearElenco()
        abrirTela()
        clicar("Bloqueados")
        mostra("Buscar em Bloqueados", "O robô não responde estas pessoas.", "Rodrigo Alves", "+55 34 98811-0022", "Bloquear dos contatos")
        naoMostra("Trazer dos contatos", "Bruno Lima")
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
        clicar("Bruno Lima")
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
        clicar("Bruno Lima")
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
        mostra("Novo cliente", "Com você · volta 09:58")
        assertTrue("o aviso final é o do desfazer", mensagens.contains("Bloqueio desfeito."))
    }

    @Test
    fun `undo that the conversation changed meanwhile is refused with a warning and changes nothing`() {
        semearElenco()
        abrirTela()
        clicar("Bruno Lima")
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
        mostra("1 resultado em Todos", "Bruno Lima")
        naoMostra("André Souza", "Renato Dias")

        clicar("Bloqueados")
        mostra("Nenhum cliente encontrado", "Limpar busca")
        naoMostra("Bruno Lima")
        clicar("Limpar busca")
        naoMostra("Nenhum cliente encontrado")
        mostra("Rodrigo Alves", "+55 34 98811-0022")
    }

    // ---- Vazios e carregamento -------------------------------------------------------------------------------------------

    @Test
    fun `empty catalog shows nenhum cliente ainda without the new client button and cadastrar a mao opens the form`() {
        abrirTela()
        mostra(
            "NENHUM CADASTRADO", "Robô ligado", "Nenhum cliente ainda", "Trazer dos contatos", "Cadastrar à mão",
        )
        // Sem cliente e sem bloqueado os filtros somem; sem lista não há o que buscar; o botão flutuante dá lugar ao do meio.
        naoMostra("Novo cliente", "Buscar por nome ou telefone")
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
            "Esperando atendimento (1)", "Pediram para falar com uma pessoa. O robô não responde eles até você devolver.",
            "Pediu atendimento",
        )
        assertTrue("nada de volta sozinha em 1 hora", texts().none { it.contains("1 hora") || it.contains("volta sozinho") })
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
        clicar("Diego Costa")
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
        clicar("Gustavo Reis")
        clicar("Editar")
        mostra(
            "Editar cliente",
            "No WhatsApp aparece como “Gustavo Reis”. Mudar o nome aqui não muda isso: o robô continua reconhecendo.",
        )
        digitar("Nome", "Gustavo dos Reis")
        clicar("Salvar cliente")
        esperar("o cliente foi salvo") { clienteNoBanco(gustavo.id)?.name == "Gustavo dos Reis" }
        assertEquals("o rótulo da conversa não muda", "Gustavo Reis", binding(conversaGustavo.conversationId)?.displayLabel)
        esperar("a folha fechou e a lista mostra o nome novo") { texts().contains("Gustavo dos Reis") && !texts().contains("Editar cliente") }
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
        esperar("a lista mostra o cliente novo") { texts().contains("Paulo Freitas") }
        assertTrue("cliente cadastrado à mão não cria conversa nem marcador", marcadoresNoBanco().isEmpty())
    }

    // ---- Girar a tela --------------------------------------------------------------------------------------------------------

    @Test
    fun `rotation keeps filter, query and open sheet`() {
        semearElenco()
        abrirTela()
        clicar("Bloqueados")
        buscar("Rod")
        mostra("Rodrigo Alves")
        clicar("Rodrigo Alves")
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
        clicar("Bruno Lima")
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
        clicar("Bloqueados")
        mostra("+55 34 98811-0022", "Bloquear dos contatos")
        clicar("+55 34 98811-0022")
        clicar("Desbloquear")
        esperar("desbloqueou") { binding(estranhoBloqueado.conversationId)?.blocked == false }
        // Sem cadastrado nem bloqueado os filtros somem: a tela tem de voltar para Todos, com a pessoa à vista.
        esperar("a tela voltou para Todos") { texts().contains("Buscar por nome ou telefone") }
        mostra("+55 34 98811-0022")
        naoMostra("Ninguém bloqueado", "Bloquear dos contatos")
        assertNull("os filtros sumiram porque não há o que filtrar", nodeWithDescriptionOrNull("Todos"))
    }

    @Test
    fun `rotation with the blocked filter chosen keeps it while the data is still loading`() {
        semear(listOf(andre, rodrigo), listOf(conversaAndre, conversaRodrigo))
        abrirTela()
        clicar("Bloqueados")
        mostra("Rodrigo Alves")
        // Depois de girar a tela os dados chegam vazios por um instante: o filtro escolhido não pode ser apagado por isso.
        dados = lerDados(carregado = false).copy(clients = emptyList(), messagingBindings = emptyList(), conversations = emptyList())
        recriar()
        dados = lerDados()
        settle()
        assertTrue("o filtro continua em Bloqueados", filtroSelecionado("Bloqueados, 1") == true)
    }

    private fun bloquearBruno() {
        clicar("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("o bloqueio foi gravado") { binding(conversaBruno.conversationId)?.blocked == true }
        esperar("a faixa apareceu") { texts().contains("Desfazer") }
    }

    private fun desfazerEstaDesligado(): Boolean =
        clickableWithText("Desfazer").config.contains(SemanticsProperties.Disabled)

    @Test
    fun `while another save is running the undo strip stays, is off, and works when the save ends`() {
        semearElenco()
        abrirTela()
        bloquearBruno()
        ocupado = true
        settle()
        assertTrue("desligado enquanto há outra gravação", desfazerEstaDesligado())
        clickableWithText("Desfazer").config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        mostra("Bruno Lima bloqueado.", "Desfazer")
        assertTrue("nada foi desfeito", binding(conversaBruno.conversationId)!!.blocked)
        ocupado = false
        settle()
        clicar("Desfazer")
        esperar("desfez") { binding(conversaBruno.conversationId)?.blocked == false }
        esperar("a faixa saiu") { !texts().contains("Desfazer") }
    }

    @Test
    fun `an undo tap the host drops keeps the strip so the person is never left blocked without a way back`() {
        semearElenco()
        abrirTela()
        bloquearBruno()
        descartaBlocos = true
        clicar("Desfazer")
        mostra("Bruno Lima bloqueado.", "Desfazer")
        assertTrue("o bloqueio continua", binding(conversaBruno.conversationId)!!.blocked)
        // A outra gravação termina: o Desfazer volta a valer e agora o host roda o bloco.
        descartaBlocos = false
        ocupado = true
        settle()
        ocupado = false
        settle()
        clicar("Desfazer")
        esperar("desfez") { binding(conversaBruno.conversationId)?.blocked == false }
        esperar("a faixa saiu depois de rodar") { !texts().contains("Desfazer") }
    }

    @Test
    fun `searching in todos shows every stranger that matches and the counter agrees with the list`() {
        val rafaelA = conversa("e1", "Rafael Dias", null, lastSeenAt = at("09:05"))
        val rafaelB = conversa("e2", "Rafael Souza", null, lastSeenAt = at("09:01"))
        val rafaelC = conversa("e3", "Rafael Lima", null, lastSeenAt = at("08:30"))
        semear(listOf(andre), listOf(conversaAndre, rafaelA, rafaelB, rafaelC))
        abrirTela()
        mostra("Ver todos que escreveram (3)")
        buscar("Rafael")
        mostra("3 resultados em Todos", "Rafael Dias", "Rafael Souza", "Rafael Lima")
        naoMostra("Ver todos que escreveram (3)", "André Souza")
        buscar("")
        mostra("Ver todos que escreveram (3)", "André Souza")
        naoMostra("Rafael Souza")
    }

    @Test
    fun `a draft typed in one edit sheet never leaks into the sheet for another client or a new one`() {
        semear(listOf(andre), listOf(conversaAndre))
        abrirTela()
        clicar("André Souza")
        clicar("Editar")
        mostra("Editar cliente")
        digitar("Nome", "Rascunho que não é do próximo")
        // O botão por baixo da folha, chamado direto (como um leitor de tela poderia): a folha de "novo" tem de nascer limpa.
        clicar("Novo cliente")
        mostra("Adicionar cliente")
        assertEquals("o rascunho do outro cliente não vaza", "", valorDoCampoNome())
    }

    @Test
    fun `a second block of the same person with the very same strip text restarts the ten seconds on the screen`() {
        // O relógio do teste: cada espera da faixa vira um portão que o teste abre quando quiser.
        val esperas = mutableListOf<Long>()
        val portoes = mutableListOf<kotlinx.coroutines.CompletableDeferred<Unit>>()
        var canceladas = 0
        relogioDaFaixa = { ms ->
            esperas += ms
            val portao = kotlinx.coroutines.CompletableDeferred<Unit>().also { portoes += it }
            try {
                portao.await()
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                canceladas++
                throw e
            }
        }
        semearElenco()
        abrirTela()
        bloquearBruno()
        assertEquals("a primeira faixa começou os seus 10 s", 1, esperas.size)
        assertTrue("a faixa fica pelo menos 10 s: ${esperas[0]}", esperas[0] >= 10_000L)
        // A tela já releu o banco com o Bruno bloqueado: sem isso a leitura atrasada do host sobrescreveria a minha mais abaixo.
        esperar("a tela já mostra o Bruno bloqueado") { dados?.messagingBindings?.any { it.conversationId == conversaBruno.conversationId && it.blocked } == true }
        // Desbloqueia por fora (como outro aparelho ou o botão Desbloquear faria) e bloqueia de novo pela tela: o texto da faixa é o MESMO.
        runBlocking { db.dao().saveMessagingBinding(binding(conversaBruno.conversationId)!!.copy(blocked = false)) }
        dados = lerDados()
        settle()
        clicar("Bruno Lima")
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("o segundo bloqueio foi gravado") { binding(conversaBruno.conversationId)?.blocked == true }
        esperar("a segunda faixa pediu o seu relógio") { esperas.size == 2 }
        assertEquals("o relógio da primeira faixa foi cancelado", 1, canceladas)
        // O tempo da PRIMEIRA faixa passa: não pode apagar a segunda.
        portoes[0].complete(Unit)
        settle()
        mostra("Bruno Lima bloqueado.", "Desfazer")
        // O tempo da segunda faixa passa: aí sim ela sai.
        portoes[1].complete(Unit)
        settle()
        naoMostra("Desfazer")
    }

    private fun valorDoCampoNome(): String = valorDoCampo("Nome")

    // ---- T15: a Hoje pede "abrir em Com você" -------------------------------------------------------------------------------

    @Test
    fun `the com voce request opens that filter and is reported as used exactly once`() {
        semearElenco()
        pedidoComVoce = true
        abrirTela()
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        assertEquals("o aplicativo é avisado uma vez, para apagar o pedido", 1, pedidosAtendidos.get())
        assertTrue("Todos deixou de estar escolhido", filtroSelecionado("Todos") == false)
        mostra("Bruno Lima", "Renato Dias")
        naoMostra("André Souza")
        // O dono troca de filtro por conta própria: nada o puxa de volta a Com você, e o pedido não é refeito.
        clicar("Todos")
        assertTrue(filtroSelecionado("Todos") == true)
        settle()
        assertTrue("o filtro escolhido depois continua", filtroSelecionado("Com você, 3") == false)
        assertEquals(1, pedidosAtendidos.get())
    }

    @Test
    fun `the com voce request beats the filter and the search the person had left behind`() {
        semearElenco()
        abrirTela()
        clicar("Bloqueados")
        buscar("Rod")
        mostra("Rodrigo Alves")
        pedidoComVoce = true
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        assertEquals("a busca antiga não esconde as pessoas de Com você", "", campoDeBusca().config.getOrNull(SemanticsProperties.EditableText)?.text)
        mostra("Bruno Lima")
        naoMostra("Rodrigo Alves")
        assertEquals(1, pedidosAtendidos.get())
    }

    @Test
    fun `without the request nothing is reported and Todos stays`() {
        semearElenco()
        abrirTela()
        settle()
        assertTrue(filtroSelecionado("Todos") == true)
        assertEquals(0, pedidosAtendidos.get())
    }

    @Test
    fun `the com voce request on a catalog with no clients and no blocked people falls back to todos instead of an empty filter without chips`() {
        // Sem cadastrado nem bloqueado os filtros somem: ficar em Com você deixaria uma lista vazia sem chip para sair dela.
        abrirTela()
        pedidoComVoce = true
        esperar("o pedido foi atendido") { pedidosAtendidos.get() == 1 }
        settle()
        mostra("Nenhum cliente ainda")
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TITULO)
    }

    @Test
    fun `the com voce request that arrives while the data is still loading keeps the filter for when the data comes`() {
        semearElenco()
        pedidoComVoce = true
        abrirTela(carregado = false)
        settle()
        assertEquals(1, pedidosAtendidos.get())
        dados = lerDados(carregado = true)
        settle()
        esperar("depois de carregar o filtro continua em Com você") { filtroSelecionado("Com você, 3") == true }
    }

    // ---- O que o painel Conversas apagado garantia e continua valendo na tela Clientes -------------------------------------

    @Test
    fun `no internal conversation code is ever shown in the list or in the sheet`() {
        // Era parte do teste "a tela Conversas é simples e não mostra texto técnico".
        semearElenco()
        abrirTela()
        val codigo = Regex("[0-9a-f]{8,}|wa:")
        assertTrue("a lista não mostra código de conversa; tem: ${texts()}", texts().none { codigo.containsMatchIn(it) })
        clicar("Bruno Lima")
        mostra("Devolver ao robô")
        assertTrue("a folha não mostra código de conversa; tem: ${texts()}", texts().none { codigo.containsMatchIn(it) })
    }

    @Test
    fun `an action from the sheet always lands on the person it was opened for even when another person reorders the list underneath`() {
        // Era o teste "reordenar conversas ativas e bloqueadas preserva a identidade do cartão e age na conversa certa".
        semearElenco()
        abrirTela()
        clicar("Com você")
        mostra("Bruno Lima", "Renato Dias")
        // Antes: Renato (não volta sozinho) vem antes de Bruno (volta 09:58).
        assertTrue("Renato primeiro", topo("Renato Dias") < topo("Bruno Lima"))
        clicar("Renato Dias")
        mostra("Devolver ao robô", "Bloquear")
        // Por fora, a pausa do Renato passa a ter hora (volta 09:59) e Bruno passa à frente dele na lista.
        runBlocking { db.dao().saveMessagingBinding(binding(conversaRenato.conversationId)!!.copy(pausedAt = at("08:59"))) }
        dados = lerDados()
        settle()
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("bloqueou o Renato") { binding(conversaRenato.conversationId)?.blocked == true }
        assertEquals("o Bruno não foi tocado", false, binding(conversaBruno.conversationId)?.blocked)
    }

    // ---- T15, revisão: o pedido "Com você" não ressuscita folha aberta, não esconde quem espera e não mente sobre o robô ------------

    @Test
    fun `the com voce request closes a detail sheet left open on the tab instead of reopening it on top of the list`() {
        semearElenco()
        abrirTela()
        clicar("André Souza")
        mostra("Editar")
        pedidoComVoce = true
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        naoMostra("Editar")
        mostra("Bruno Lima", "Renato Dias")
    }

    @Test
    fun `the com voce request closes the edit form left open on the tab`() {
        semearElenco()
        abrirTela()
        clicar("Novo cliente")
        mostra("Adicionar cliente")
        pedidoComVoce = true
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        naoMostra("Adicionar cliente", "Salvar cliente")
    }

    @Test
    fun `the request that falls to todos for lack of clients opens who wrote so the one waiting is not behind ver todos`() {
        // Sem cadastrados nem bloqueados os filtros somem e o pedido cai em Todos. Três pessoas escreveram e nenhuma é cliente:
        // a que espera (Thiago) é a segunda mais recente e ficaria atrás do "Ver todos que escreveram (3)".
        semear(emptyList(), listOf(estranho, estranhoDeOntem, thiago))
        abrirTela()
        // Controle: sem o pedido só a mais recente aparece e as outras ficam atrás do atalho.
        mostra("Ver todos que escreveram (3)")
        naoMostra("+55 34 99102-7744", "Mostrar menos")
        pedidoComVoce = true
        esperar("a lista de quem escreveu abriu sozinha") { texts().contains("Mostrar menos") }
        mostra("Thiago", "+55 34 99877-1203", "+55 34 99102-7744")
        naoMostra("Ver todos que escreveram (3)")
        assertEquals(1, pedidosAtendidos.get())
    }

    @Test
    fun `com voce empty does not say the robot is taking care when the robot is off`() {
        semear(listOf(andre), emptyList())
        robo = robotLigado().copy(paused = true)
        abrirTela()
        clicar("Com você")
        mostra("Ninguém esperando você", ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO)
        // Quando o robô volta a atender, a frase boa volta.
        robo = robotLigado()
        settle()
        mostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
    }

    @Test
    fun `com voce empty also stays honest while a step is missing, not only when the robot was paused`() {
        semear(listOf(andre), emptyList())
        robo = robotLigado().copy(licensed = false)
        abrirTela()
        clicar("Com você")
        mostra("Ninguém esperando você", ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO)
    }

    @Test
    fun `a failed read of the conversations shows the 02d error without numbers on the filters and Tentar de novo reads again`() {
        semearElenco()
        abrirTela()
        // Lida com sucesso: os números aparecem e não há erro.
        mostra("André Souza", "Bruno Lima")
        naoMostra(ClientesTextos.ERRO_TITULO, ClientesTextos.ERRO_TENTAR_DE_NOVO)
        assertTrue("com a leitura boa o filtro tem número", descriptions().any { it.startsWith("Com você, ") })
        val tentativas = AtomicInteger()
        aoTentarDeNovo = { tentativas.incrementAndGet(); dados = lerDados() }
        dados = lerDados().copy(conversationsFailed = true)
        // 1) a 02d aparece, e as linhas velhas saem de ao lado dela.
        esperar("a tela de erro apareceu") { texts().contains(ClientesTextos.ERRO_TITULO) }
        mostra(ClientesTextos.ERRO_TEXTO, ClientesTextos.ERRO_TENTAR_DE_NOVO)
        naoMostra("André Souza", "Bruno Lima", "Rodrigo Alves")
        // 2) os filtros continuam, sem número nenhum.
        assertTrue("o filtro Todos continua", filtroSelecionado("Todos") == true)
        assertTrue("Com você sem número", descriptions().contains("Com você"))
        assertTrue("Bloqueados sem número", descriptions().contains("Bloqueados"))
        assertTrue("nenhum filtro com número", descriptions().none { it.startsWith("Com você, ") || it.startsWith("Bloqueados, ") })
        // 3) Tentar de novo relê de verdade e a lista volta.
        clicar(ClientesTextos.ERRO_TENTAR_DE_NOVO)
        esperar("a lista voltou") { texts().contains("André Souza") }
        assertEquals(1, tentativas.get())
        naoMostra(ClientesTextos.ERRO_TITULO, ClientesTextos.ERRO_TENTAR_DE_NOVO)
        assertTrue("os números voltaram", descriptions().any { it.startsWith("Com você, ") })
    }

    // ---- T15, revisão: o ouvinte de notificações é religado ao abrir Clientes (o painel Conversas fazia) -------------------------

    private inner class EscutaReligada {
        val chamadas = AtomicInteger()
        val naThreadPrincipal = AtomicBoolean(false)
        private val contexto = ApplicationProvider.getApplicationContext<Context>()
        private val anterior = AppStartup.listenerRebinder

        init {
            // A permissão de acesso às notificações está dada e o ouvinte está caído: o caso que o religamento existe para consertar.
            Settings.Secure.putString(
                contexto.contentResolver, "enabled_notification_listeners",
                "${contexto.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            MessagingSettings(contexto).setListenerConnected(false)
            AppStartup.listenerRebinder = {
                if (Looper.getMainLooper().thread == Thread.currentThread()) naThreadPrincipal.set(true)
                chamadas.incrementAndGet()
            }
        }

        fun restaura() {
            AppStartup.listenerRebinder = anterior
            MessagingSettings(contexto).setListenerConnected(false)
        }
    }

    @Test
    fun `opening clientes with the permission given and the listener down rebinds it once and never on the main thread`() {
        val escuta = EscutaReligada()
        try {
            robo = robotLigado().copy(listenerConnected = false)
            abrirTela()
            esperar("religou o ouvinte") { escuta.chamadas.get() == 1 }
            assertFalse("o religamento nunca roda na thread principal", escuta.naThreadPrincipal.get())
            // O estado do robô muda por outro motivo e o ouvinte segue caído: na mesma entrada não religa de novo.
            robo = robo!!.copy(paused = true)
            settle()
            Thread.sleep(150)
            settle()
            assertEquals(1, escuta.chamadas.get())
        } finally {
            escuta.restaura()
        }
    }

    @Test
    fun `the rebind waits for the first read of the robot and does not happen when the listener is up`() {
        val escuta = EscutaReligada()
        try {
            robo = null
            abrirTela()
            settle()
            Thread.sleep(150)
            settle()
            assertEquals("sem a primeira leitura do robô não há o que conferir", 0, escuta.chamadas.get())
            // Ouvinte conectado: nada a religar.
            robo = robotLigado()
            settle()
            Thread.sleep(150)
            settle()
            assertEquals(0, escuta.chamadas.get())
        } finally {
            escuta.restaura()
        }
    }

    @Test
    fun `the rebind does not happen when the permission is missing even with the listener down`() {
        val escuta = EscutaReligada()
        try {
            // Sem a permissão o religamento não adianta (quem liga a permissão é o dono, no passo a passo). A conferência é feita na
            // PRIMEIRA leitura do robô de cada entrada, então esta leitura já chega sem a permissão e com o ouvinte caído.
            robo = robotLigado().copy(notificationPermission = false, listenerConnected = false)
            abrirTela()
            settle()
            Thread.sleep(150)
            settle()
            assertEquals(0, escuta.chamadas.get())
        } finally {
            escuta.restaura()
        }
    }
}
