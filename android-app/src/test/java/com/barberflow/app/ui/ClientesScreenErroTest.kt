package com.barberflow.app.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tela Clientes quando só a leitura das conversas falha (02d): o cartão no alto e a lista continua, sem afirmar nada que
 * venha das conversas. Fica fora de [ClientesScreenListaEFiltrosTest] e [ClientesScreenComVoceERebindTest] porque o
 * [FreshSandboxRunner] não aguenta classe grande: passando do cache de sandboxes do Robolectric (3 por SDK), o encerramento
 * da classe falha.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesScreenErroTest : ClientesTelaHarness() {
    private fun clicarFiltro(nome: String) {
        val no = tocaveis().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; descrições: ${descriptions()}")
        tocar(no, nome)
    }

    /** A leitura das conversas falha com o que já tinha sido lido ainda em mãos (é o pior caso: estado velho não pode valer). */
    private fun falharConversas() {
        dados = lerDados().copy(conversationsFailed = true)
        esperar("a tela de erro apareceu") { texts().contains(ClientesTextos.ERRO_TITULO) }
    }

    /** André pediu o barbeiro: sem a leitura das conversas a tela não pode saber disso. */
    private fun semearElencoComPedido() {
        semearElenco()
        runBlocking {
            db.dao().saveConversation(
                ConversationSessionEntity(conversaAndre.conversationId, andre.id, "HUMAN", null, null, null, null, false, at("09:06"), "k"),
            )
        }
    }

    private fun linhaNaTela(nome: String) = descriptions().single { it.startsWith("$nome, ") }

    @Test
    fun `a failed read of the conversations shows the 02d card above the clients and the rows claim nothing from conversations`() {
        semearElencoComPedido()
        abrirTela()
        // Lida com sucesso: os números e os estados aparecem e não há erro.
        mostraUnmerged("André Souza", "Bruno Lima")
        assertNotNull(nodeWithDescriptionOrNull("${ClientesTextos.BOTAO_DEVOLVER}: André Souza"))
        naoMostra(ClientesTextos.ERRO_TITULO, ClientesTextos.ERRO_TENTAR_DE_NOVO)
        assertTrue("com a leitura boa o filtro tem número", descriptions().any { it.startsWith("Com você, ") })
        assertTrue(linhaNaTela("André Souza"), ClientesTextos.PEDIU_BARBEIRO in linhaNaTela("André Souza"))
        val tentativas = AtomicInteger()
        aoTentarDeNovo = { tentativas.incrementAndGet(); dados = lerDados() }
        falharConversas()
        // 1) o cartão fica no alto e os clientes continuam embaixo dele.
        mostra(ClientesTextos.ERRO_TEXTO, ClientesTextos.ERRO_TENTAR_DE_NOVO)
        mostraUnmerged("André Souza", "Bruno Lima")
        assertTrue("o cartão vem antes da lista", topo(ClientesTextos.ERRO_TITULO) < topoDaLinha("André Souza"))
        // As linhas dizem só o que foi lido: nome, telefone e visita. O bloqueio vem dos vínculos.
        assertEquals("André Souza, (34) 99811-2020, Veio 28 nov", linhaNaTela("André Souza"))
        assertEquals("Bruno Lima, (34) 99702-3344, Veio 3 dez", linhaNaTela("Bruno Lima"))
        assertEquals("Renato Dias, (34) 99671-4402", linhaNaTela("Renato Dias"))
        // A lista é preguiçosa e o cartão é alto: o quarto cliente se acha pela busca.
        buscar("Rodrigo")
        assertTrue(linhaNaTela("Rodrigo Alves"), ClientesTextos.BLOQUEADO in linhaNaTela("Rodrigo Alves"))
        buscar("")
        naoMostra(ClientesTextos.BOTAO_DEVOLVER)
        naoMostraUnmerged(ClientesTextos.PEDIU_BARBEIRO)
        assertNull(nodeWithDescriptionOrNull("${ClientesTextos.BOTAO_DEVOLVER}: André Souza"))
        mostra(ClientesTextos.ROBO_LIGADO)
        // Anúncio calmo pelo leitor de tela.
        assertEquals(LiveRegionMode.Polite, nodeWithText(ClientesTextos.ERRO_TITULO).config.getOrNull(SemanticsProperties.LiveRegion))
        // 2) os filtros continuam, sem número nenhum.
        assertTrue("o filtro Todos continua", filtroSelecionado("Todos") == true)
        assertTrue("Com você sem número", descriptions().contains("Com você"))
        assertTrue("Bloqueados sem número", descriptions().contains("Bloqueados"))
        assertTrue("nenhum filtro com número", descriptions().none { it.startsWith("Com você, ") || it.startsWith("Bloqueados, ") })
        // 7) Tentar de novo relê de verdade e tudo volta.
        clicar(ClientesTextos.ERRO_TENTAR_DE_NOVO)
        esperar("a lista voltou ao normal") { !texts().contains(ClientesTextos.ERRO_TITULO) }
        assertEquals(1, tentativas.get())
        naoMostra(ClientesTextos.ERRO_TENTAR_DE_NOVO)
        assertNotNull(nodeWithDescriptionOrNull("${ClientesTextos.BOTAO_DEVOLVER}: André Souza"))
        assertTrue(linhaNaTela("André Souza"), ClientesTextos.PEDIU_BARBEIRO in linhaNaTela("André Souza"))
        assertTrue("os números voltaram", descriptions().any { it.startsWith("Com você, ") })
    }

    @Test
    fun `search still finds clients while the conversations cannot be read`() {
        semearElenco()
        abrirTela()
        falharConversas()
        buscar("Bruno")
        mostra(ClientesTextos.ERRO_TITULO, ClientesTextos.resultadosEm(1, ClientesTextos.FILTRO_TODOS))
        mostraUnmerged("Bruno Lima")
        naoMostraUnmerged("André Souza")
    }

    @Test
    fun `with the read failed Com voce shows only the card and Bloqueados keeps the blocked ones`() {
        semearElenco()
        abrirTela()
        falharConversas()
        clicarFiltro("Com você")
        mostra(ClientesTextos.ERRO_TITULO)
        naoMostra("Ninguém esperando você", ClientesTextos.VAZIO_COM_VOCE_TEXTO)
        naoMostraUnmerged("Bruno Lima", "Renato Dias", "Thiago")
        assertTrue("nenhuma linha", descriptions().none { it.startsWith("Bruno Lima, ") || it.startsWith("Renato Dias, ") })
        buscar("Bruno")
        mostra(ClientesTextos.ERRO_TITULO)
        naoMostra(ClientesTextos.SEM_RESULTADO_TITULO, ClientesTextos.resultadosEm(0, ClientesTextos.FILTRO_COM_VOCE))
        buscar("")
        clicarFiltro("Bloqueados")
        mostra(ClientesTextos.ERRO_TITULO)
        mostraUnmerged("Rodrigo Alves", "+55 34 98811-0022")
        naoMostra("Ninguém bloqueado")
        naoMostraUnmerged("André Souza")
    }

    @Test
    fun `with the read failed and nobody blocked Bloqueados shows only the card`() {
        semear(listOf(andre), listOf(conversaAndre))
        abrirTela()
        falharConversas()
        clicarFiltro("Bloqueados")
        mostra(ClientesTextos.ERRO_TITULO)
        naoMostra("Ninguém bloqueado", ClientesTextos.LINK_BLOQUEAR_DOS_CONTATOS)
        naoMostraUnmerged("André Souza")
    }

    @Test
    fun `with the read failed and no registered client only the card shows`() {
        semear(emptyList(), emptyList())
        abrirTela()
        falharConversas()
        naoMostra("Nenhum cliente ainda", "Cadastrar à mão", ClientesTextos.LINK_TRAZER_DOS_CONTATOS)
    }

    @Test
    fun `with no registered clients strangers stay visible with NaoConferido and an open sheet does not close on failure`() {
        semear(emptyList(), listOf(estranho, thiago))
        abrirTela()
        clicar(ClientesTextos.verTodosQueEscreveram(2))
        mostraUnmerged("Thiago", "Com você · volta 09:40")
        tocar(nodeWithDescription(linhaNaTela("Thiago")), "Thiago")
        mostra(ClientesTextos.STATUS_COM_VOCE_TITULO, ClientesTextos.BOTAO_DEVOLVER)

        falharConversas()
        esperar("a folha continua aberta com estado não conferido") {
            texts().contains(ClientesTextos.STATUS_NAO_CONFERIDO_TITULO)
        }
        mostra("Thiago", ClientesTextos.STATUS_NAO_CONFERIDO_TITULO, ClientesTextos.STATUS_NAO_CONFERIDO_TEXTO)
        naoMostra(ClientesTextos.BOTAO_DEVOLVER, ClientesTextos.STATUS_COM_VOCE_TITULO)

        // Fecha a folha para conferir a lista embaixo do cartão 02d.
        telaVisivel = false
        settle()
        telaVisivel = true
        settle()
        mostra(ClientesTextos.ERRO_TITULO, ClientesTextos.verTodosQueEscreveram(2))
        mostraUnmerged("+55 34 99877-1203")
        assertTrue("o cartão vem antes de quem escreveu", topo(ClientesTextos.ERRO_TITULO) < topoDaLinha("+55 34 99877-1203"))
        clicar(ClientesTextos.verTodosQueEscreveram(2))
        assertEquals("+55 34 99877-1203, Escreveu há 5 min · não é cliente, 09:05", linhaNaTela("+55 34 99877-1203"))
        assertEquals("Thiago, Escreveu há 30 min · não é cliente, 08:40", linhaNaTela("Thiago"))
        naoMostra(ClientesTextos.VAZIO_TODOS_TITULO)
        naoMostraUnmerged("Com você · volta 09:40")
    }

    @Test
    fun `the detail opened during the failure does not claim a conversation state and does not offer Devolver`() {
        semearElencoComPedido()
        abrirTela()
        falharConversas()
        for (nome in listOf("André Souza", "Bruno Lima")) {
            tocar(nodeWithDescription(linhaNaTela(nome)), nome)
            mostra(ClientesTextos.STATUS_NAO_CONFERIDO_TITULO, ClientesTextos.STATUS_NAO_CONFERIDO_TEXTO)
            naoMostra(
                ClientesTextos.BOTAO_DEVOLVER, ClientesTextos.STATUS_RESPONDE_TITULO, ClientesTextos.STATUS_PEDIU_TITULO,
                ClientesTextos.STATUS_COM_VOCE_TITULO,
            )
            // A folha fecha como na troca de aba: a tela sai da composição e volta.
            telaVisivel = false
            settle()
            telaVisivel = true
            settle()
        }
        buscar("Rodrigo")
        tocar(nodeWithDescription(linhaNaTela("Rodrigo Alves")), "Rodrigo Alves")
        mostra(ClientesTextos.STATUS_BLOQUEADO_TITULO, ClientesTextos.BOTAO_DESBLOQUEAR)
    }

    @Test
    fun `with the robot off for everyone the detail still says the conversation was not checked`() {
        semearElencoComPedido()
        robo = robotLigado().copy(paused = true)
        abrirTela()
        falharConversas()
        tocar(nodeWithDescription(linhaNaTela("Bruno Lima")), "Bruno Lima")
        mostra(ClientesTextos.STATUS_DESLIGADO_TEXTO, "Não deu para conferir a conversa de Bruno agora")
        naoMostra(ClientesTextos.BOTAO_DEVOLVER, "Quando ligar, Bruno continua com você até 09:58")
    }

    @Test(timeout = 30_000)
    fun `undo keeps the strip visible when writing to the database fails and works once writes recover`() {
        val segurarFaixa = CompletableDeferred<Unit>()
        relogioDaFaixa = { segurarFaixa.await() }
        try {
            semearElenco()
            abrirTela()
            clicarLinha("Bruno Lima")
            clicar("Bloquear")
            clicar("Bloquear")
            esperar("o bloqueio foi gravado") { binding(conversaBruno.conversationId)?.blocked == true }
            esperar("a faixa apareceu") { texts().contains("Desfazer") }

            val sqlDb = db.openHelper.writableDatabase
            try {
                sqlDb.execSQL("CREATE TRIGGER fail_mb_insert BEFORE INSERT ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
                sqlDb.execSQL("CREATE TRIGGER fail_mb_update BEFORE UPDATE ON messaging_bindings BEGIN SELECT RAISE(ABORT, 'falha simulada'); END")
                clicar("Desfazer")
                esperar("o erro da gravação chegou ao topo") { avisosDoTopo.isNotEmpty() }
                esperar("o botão Desfazer voltou a ficar habilitado sem alternar ocupado") { clickableWithText("Desfazer").isEnabled() }
                assertEquals("com falha na escrita o bloqueio continua", true, binding(conversaBruno.conversationId)?.blocked)
                mostra("Bruno Lima bloqueado.", "Desfazer")
            } finally {
                sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_mb_insert")
                sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_mb_update")
            }

            clicar("Desfazer")
            esperar("o Bruno voltou depois que a escrita voltou a funcionar") { binding(conversaBruno.conversationId)?.blocked == false }
            esperar("a faixa saiu após desfazer com sucesso") { !texts().contains("Desfazer") }
            naoMostra("Bruno Lima bloqueado.")
            assertTrue("aviso de bloqueio desfeito", mensagens.contains(ClientesTextos.BLOQUEIO_DESFEITO))
        } finally {
            segurarFaixa.complete(Unit)
        }
    }

    @Test
    fun `using a duplicate provisional whatsapp client finds it by client name even when display label differs`() {
        val provisorio = ClientEntity(
            id = "c-prov",
            name = "Contato 1",
            phone = "(34) 99877-1203",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val conversaProvisoria = conversa("p1", "Amanda", provisorio, lastSeenAt = at("09:07"))
        semear(listOf(andre, provisorio), listOf(conversaAndre, conversaProvisoria))
        abrirTela()

        clicar(ClientesTextos.BOTAO_NOVO_CLIENTE)
        digitar(ClientesTextos.CAMPO_NOME, "Outro Nome")
        digitar(ClientesTextos.CAMPO_TELEFONE, "+55 34 99877-1203")
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        mostra("Já existe um cliente com esse telefone: Contato 1.", ClientesTextos.USAR_ESSE_CLIENTE)

        clicar(ClientesTextos.USAR_ESSE_CLIENTE)
        esperar("voltou para a lista filtrada") { texts().contains(ClientesTextos.resultadosEm(1, ClientesTextos.FILTRO_TODOS)) }
        assertEquals(true, filtroSelecionado("Todos"))
        mostraUnmerged("Amanda")
        naoMostra(ClientesTextos.SEM_RESULTADO_TITULO)
        naoMostraUnmerged("André Souza")
    }

    @Test
    fun `using a duplicate blocked provisional whatsapp client switches to Bloqueados and finds it`() {
        val provisorio = ClientEntity(
            id = "c-prov-bloq",
            name = "Contato Bloqueado",
            phone = "(34) 99877-1203",
            source = "whatsapp",
            nameConfirmed = false,
        )
        val conversaProvisoria = conversa("p2", "Amanda", provisorio, paused = true, blocked = true, lastSeenAt = at("09:07"))
        semear(listOf(andre, provisorio), listOf(conversaAndre, conversaProvisoria))
        abrirTela()

        clicar(ClientesTextos.BOTAO_NOVO_CLIENTE)
        digitar(ClientesTextos.CAMPO_NOME, "Outro Nome")
        digitar(ClientesTextos.CAMPO_TELEFONE, "34998771203")
        clicar(ClientesTextos.ADICIONAR_CLIENTE)
        mostra("Já existe um cliente com esse telefone: Contato Bloqueado.", ClientesTextos.USAR_ESSE_CLIENTE)

        clicar(ClientesTextos.USAR_ESSE_CLIENTE)
        esperar("filtrou em Bloqueados") { texts().contains(ClientesTextos.resultadosEm(1, ClientesTextos.FILTRO_BLOQUEADOS)) }
        assertEquals(true, filtroSelecionado("Bloqueados, 1"))
        mostraUnmerged("Amanda")
        naoMostra(ClientesTextos.SEM_RESULTADO_TITULO)
        naoMostraUnmerged("André Souza")
    }
}
