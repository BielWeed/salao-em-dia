package com.barberflow.app.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.MarcaContato
import com.barberflow.app.contatos.TETO_CONTATOS
import com.barberflow.app.contatos.TipoEscolha
import com.barberflow.app.contatos.escolhasValidas
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.reconhecerContatos
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.MessagingBindingEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A lista "Contatos do celular" (telas 09, 09b, 09c, 09d, 09e, 09f e 09g). Só o elenco inventado do desenho: nenhum contato
 * é de gente de verdade. A tela só monta e guarda as ESCOLHAS; gravar é da T13, então aqui o que se confere é o que sai por
 * `onSalvar`.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
internal class ContatosListaTelaTest : ContatosListaHarness() {
    // ---- 09: a lista ----------------------------------------------------------------------------------------------------

    @Test
    fun `the list shows each kind of row from the design`() {
        abrir()
        mostra(
            "Contatos do celular", "7 contatos. Escolha só quem importa.", "Buscar nos contatos",
            "Todos", "Já conversaram", "Escolhidos",
            "André Souza", "(34) 99811-2020", "Já é cliente",
            "Carlos Mendes", "(34) 99321-4455", "Distribuidora Gelo", "(34) 3232-1100",
            "Gustavo Reis", "Já é cliente (pelo WhatsApp)",
            "Paulo Freitas", "2 números",
            "Rafael", "2 com este nome",
            "Nada escolhido ainda", "Salvar escolhas",
        )
        // Quem já é cliente (de qualquer jeito) não tem seletor: só se escolhe quem ainda não é.
        assertNull(allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Cliente, André Souza") })
        assertNull(allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Cliente, Gustavo Reis") })
        capturar("t12-09-importar-lista")
    }

    @Test
    fun `rafael row has bloquear disabled with the hint`() {
        abrir()
        assertEquals("a dica '2 com este nome' aparece nas duas linhas", 2, texts().count { it == "2 com este nome" })
        for (numero in listOf("(34) 99771-0045", "(34) 99602-3318")) {
            assertFalse("Bloquear do Rafael ($numero) tem de estar desligado", seletor("Bloquear", "Rafael", numero).isEnabled())
            assertTrue("Cliente continua liberado ($numero)", seletor("Cliente", "Rafael", numero).isEnabled())
        }
        assertTrue("o outro contato continua podendo ser bloqueado", seletor("Bloquear", "Carlos Mendes").isEnabled())

        // O toque no botão desligado nunca vira escolha (nem se a ação for acionada por um leitor de tela).
        seletor("Bloquear", "Rafael", "(34) 99771-0045").toqueNativo()
        settle()
        mostra("Nada escolhido ainda")
        assertFalse("sem escolha não se salva", salvarLigado())

        // Cliente do Rafael vale (pelo telefone o app sabe quem é).
        marcar("Cliente", "Rafael", "(34) 99771-0045")
        assertTrue(seletor("Cliente", "Rafael", "(34) 99771-0045").marcado())
        mostra("1 cliente")
    }

    @Test
    fun `searching the repeated name explains why bloquear is off and keeps cliente open`() {
        abrir()
        escrever("Rafael")
        mostra(
            "2 contatos com este nome",
            "No WhatsApp os dois aparecem como “Rafael”, e o robô não sabe qual escreveu. Mude um dos nomes nos contatos para escolher Bloquear.",
            "Cliente continua liberado: pelo telefone, o app sabe quem é.",
        )
        naoMostra("Carlos Mendes")
        capturar("t12-09f-nome-repetido")
    }

    @Test
    fun `the explanation card of a repeated name does not show without a search`() {
        abrir()
        naoMostra("2 contatos com este nome", "Cliente continua liberado: pelo telefone, o app sabe quem é.")
    }

    @Test
    fun `same person twice with same name and same phone does not show homonym hints and enables bloquear`() {
        val joao1 = contato("k-joao1", "João", num("(34) 99000-1111"))
        val joao2 = contato("k-joao2", "João", num("+55 34 99000-1111"))
        abrir(leitura = lidos(listOf(joao1, joao2)), clientes = emptyList(), conversas = emptyList())

        naoMostra("2 com este nome")
        val bloqueios = allNodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Bloquear, João")
        }
        assertEquals(2, bloqueios.size)
        assertTrue("Bloquear fica liberado nos dois contatos da mesma pessoa", bloqueios.all { it.isEnabled() })

        escrever("João")
        naoMostra("2 contatos com este nome", "Cliente continua liberado: pelo telefone, o app sabe quem é.")
        assertTrue(texts().none { it.startsWith("No WhatsApp os dois aparecem") })
    }

    @Test
    fun `cliente and bloquear are exclusive and a second touch takes the choice back`() {
        abrir()
        marcar("Cliente", "Carlos Mendes")
        assertTrue(seletor("Cliente", "Carlos Mendes").marcado())
        assertFalse(seletor("Bloquear", "Carlos Mendes").marcado())
        mostra("1 cliente")

        marcar("Bloquear", "Carlos Mendes")
        assertFalse("trocar para Bloquear desmarca Cliente", seletor("Cliente", "Carlos Mendes").marcado())
        assertTrue(seletor("Bloquear", "Carlos Mendes").marcado())
        mostra("1 bloqueado")

        marcar("Bloquear", "Carlos Mendes")
        assertFalse(seletor("Bloquear", "Carlos Mendes").marcado())
        mostra("Nada escolhido ainda")
        assertFalse(salvarLigado())
    }

    @Test
    fun `the footer counts clientes and bloqueados and save hands over exactly the choices`() {
        abrir()
        marcar("Cliente", "Carlos Mendes")
        marcar("Bloquear", "Distribuidora Gelo")
        mostra("1 cliente · 1 bloqueado")
        salvar()

        val enviado = salvos.single()
        assertEquals(listOf("Carlos Mendes", "Distribuidora Gelo"), enviado.escolhas.map { it.contato.contato.nome })
        assertEquals(listOf(TipoEscolha.CLIENTE, TipoEscolha.BLOQUEAR), enviado.escolhas.map { it.tipo })
        assertEquals("Cliente leva o telefone", "(34) 99321-4455", enviado.escolhas[0].numero?.numero)
        assertNull("Bloquear é pelo nome: sem telefone", enviado.escolhas[1].numero)
        assertEquals("Gustavo é 'pelo WhatsApp': a T13 completa o telefone dele (D7)", listOf("Gustavo Reis"), enviado.completarTelefone.map { it.contato.nome })
        assertEquals("sair depois de salvar é com o dono da tela", 0, fechou)
    }

    @Test
    fun `save needs a choice and is blocked while saving`() {
        abrir()
        assertFalse("sem escolha o botão fica desligado", salvarLigado())
        clickableWithText("Salvar escolhas").toqueNativo()
        assertTrue("o toque no botão desligado não envia nada", salvos.isEmpty())
        fechaHarness()

        abrir(salvando = true)
        marcar("Cliente", "Carlos Mendes")
        assertFalse("enquanto grava, o botão não deixa mandar de novo", salvarLigado())
        clickableWithText("Salvar escolhas").toqueNativo()
        assertTrue(salvos.isEmpty())
    }

    @Test
    fun `while saving search, filters, mark all card, confirm mark dialog and back are blocked and progress shows`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val salvando = mutableStateOf(false)
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = lidos(contatos),
                clientes = donos,
                conversas = bindings,
                onSalvar = { salvos += it },
                onFechar = { fechou++ },
                salvando = salvando.value,
            )
        }
        marcar("Cliente", "Carlos Mendes")
        clicar("Já conversaram")
        clicar("Marcar os 14 como cliente")
        mostra("Marcar os 14 como cliente?")

        salvando.value = true
        settle()

        naoMostra("Marcar os 14 como cliente?")
        mostra("1 cliente")
        assertFalse("Salvar escolhas fica desligado durante a gravação", salvarLigado())
        assertTrue(
            "o botão principal exibe progresso enquanto salva",
            allNodes().any { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate },
        )

        val campoBusca = allNodes().first {
            it.config.contains(SemanticsActions.SetText) &&
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(ContatosTextos.BUSCA_CONTATOS)
        }
        assertFalse("busca fica desligada enquanto salva", campoBusca.isEnabled())
        campoBusca.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("zzz"))
        settle()
        mostra("Zap Teste 01")

        val filtroTodos = nodeWithDescription("Todos, 16")
        assertFalse("filtros ficam desligados enquanto salva", filtroTodos.isEnabled())
        filtroTodos.toqueNativo()
        settle()
        assertTrue("filtro atual não muda enquanto salva", nodeWithDescription("Já conversaram, 14").marcado())

        val marcarTodos = clickableWithText("Marcar os 14 como cliente")
        assertFalse("cartão Marcar os N fica desligado enquanto salva", marcarTodos.isEnabled())
        marcarTodos.toqueNativo()
        settle()
        naoMostra("Marcar os 14 como cliente?")

        val voltar = nodeWithDescription("Voltar")
        assertFalse("voltar fica desligado enquanto salva", voltar.isEnabled())
        voltar.toqueNativo()
        settle()
        assertEquals(0, fechou)

        seletor("Cliente", "Zap Teste 01").toqueNativo()
        settle()
        mostra("1 cliente")
    }

    @Test
    fun `list waits for bancoCarregado keeping skeleton, no counts and disabled save`() {
        val carregado = mutableStateOf(false)
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado(),
                leitura = lidos(elenco),
                clientes = clientes,
                conversas = conversas,
                onSalvar = { salvos += it },
                onFechar = { fechou++ },
                bancoCarregado = carregado.value,
            )
        }
        naoMostra("Carlos Mendes", "André Souza", ContatosTextos.LISTA_LENDO)
        assertFalse(salvarLigado())
        assertTrue("sem contagem enquanto o banco carrega", "Todos" in descriptions() && descriptions().none { it.startsWith("Todos, ") })

        carregado.value = true
        settle()
        mostra("Carlos Mendes", "André Souza", "Já é cliente", "7 contatos. Escolha só quem importa.")
        assertTrue("Todos, 7" in descriptions())
        marcar("Cliente", "Carlos Mendes")
        assertTrue(salvarLigado())
    }

    // ---- 09b: busca sem resultado ----------------------------------------------------------------------------------------

    @Test
    fun `empty search keeps save enabled`() {
        abrir()
        marcar("Cliente", "Carlos Mendes")
        marcar("Bloquear", "Distribuidora Gelo")
        escrever("Zezinho")

        mostra("Nenhum contato com “Zezinho”", "Confira o nome ou busque pelo número.", "Limpar busca", "1 cliente · 1 bloqueado")
        naoMostra("Carlos Mendes", "Nenhum contato conversou com você")
        assertTrue("os escolhidos continuam valendo: Salvar fica ligado", salvarLigado())
        // Todos e Já conversaram seguem a busca (0); Escolhidos não (2).
        assertTrue("Todos, 0" in descriptions())
        assertTrue("Já conversaram, 0" in descriptions())
        assertTrue("Escolhidos, 2" in descriptions())
        capturar("t12-09b-busca-vazia")

        salvar()
        assertEquals(2, salvos.single().escolhas.size)

        clicar("Limpar busca")
        mostra("Carlos Mendes", "Distribuidora Gelo")
        naoMostra("Nenhum contato com “Zezinho”")
    }

    @Test
    fun `search finds by name without accent and by number inside the chosen filter`() {
        abrir()
        escrever("andre")
        mostra("André Souza")
        naoMostra("Carlos Mendes")
        escrever("3232")
        mostra("Distribuidora Gelo")
        naoMostra("André Souza")

        marcar("Bloquear", "Distribuidora Gelo")
        clicar("Escolhidos")
        escrever("carlos")
        mostra("Nenhum contato com “carlos”")
        naoMostra("Distribuidora Gelo")
        assertTrue("Escolhidos não segue a busca: continua 1", "Escolhidos, 1" in descriptions())
    }

    // ---- 09c: marcar os que já conversaram ----------------------------------------------------------------------------

    @Test
    fun `marking 14 asks first`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        abrir(leitura = lidos(contatos), clientes = donos, conversas = bindings)

        clicar("Já conversaram")
        mostra("14 já conversaram com você no WhatsApp.", "Marcar os 14 como cliente")
        assertEquals("só tocar na aba não marca ninguém", 0, salvos.size)
        mostra("Nada escolhido ainda")

        clicar("Marcar os 14 como cliente")
        mostra(
            "Marcar os 14 como cliente?",
            "Todos já conversaram com você no WhatsApp. Quem já é cliente fica como está. Dá para desmarcar um por um antes de salvar.",
            "Cancelar", "Marcar",
        )
        mostra("Nada escolhido ainda")
        capturar("t12-09c-marcar-os-da-busca")

        clicar("Cancelar")
        naoMostra("Marcar os 14 como cliente?")
        mostra("Nada escolhido ainda")

        clicar("Marcar os 14 como cliente")
        clicar("Marcar")
        naoMostra("Marcar os 14 como cliente?")
        mostra("13 clientes")
        salvar()
        val escolhas = salvos.single().escolhas
        assertEquals("o André já é cliente: fica como está, fora das escolhas", 13, escolhas.size)
        assertTrue(escolhas.all { it.tipo == TipoEscolha.CLIENTE })
        assertTrue(escolhas.all { it.contato.contato.nome.startsWith("Zap Teste") })
    }

    @Test
    fun `marking all never overwrites a bloquear and skips a contact with two numbers`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val doisNumeros = contato("k-dois", "Zap Teste Dois", num("(34) 98800-2001"), num("(34) 3200-2002", tipo = 3))
        abrir(
            leitura = lidos(contatos + doisNumeros),
            clientes = donos,
            conversas = bindings + conversa("wa:dois", "Zap Teste Dois"),
        )
        clicar("Já conversaram")
        marcar("Bloquear", "Zap Teste 01")

        clicar("Marcar os 15 como cliente")
        mostra("1 contato com dois números fica de fora: marque esse na linha dele.")
        clicar("Marcar")

        mostra("12 clientes · 1 bloqueado")
        assertTrue("a escolha de Bloquear do dono não foi trocada", seletor("Bloquear", "Zap Teste 01").marcado())
        escrever("Dois")
        assertFalse("quem tem dois números não é marcado em lote: a pergunta 09g é uma por pessoa", seletor("Cliente", "Zap Teste Dois").marcado())
        assertTrue("Escolhidos, 13" in descriptions())
    }

    @Test
    fun `when only someone with two numbers is left the card that would mark nobody goes away`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val doisNumeros = contato("k-dois", "Zap Teste Dois", num("(34) 98800-2001"), num("(34) 3200-2002", tipo = 3))
        abrir(leitura = lidos(contatos + doisNumeros), clientes = donos, conversas = bindings + conversa("wa:dois", "Zap Teste Dois"))
        clicar("Já conversaram")
        clicar("Marcar os 15 como cliente")
        clicar("Marcar")
        mostra("13 clientes")
        assertTrue("nenhum cartão que não marca ninguém: ${texts()}", texts().none { it.startsWith("Marcar os ") })
    }

    // ---- 09d: lendo --------------------------------------------------------------------------------------------------

    @Test
    fun `reading shows the skeleton, no counts and a disabled save`() {
        abrir(leitura = null)
        mostra("Lendo os contatos do celular…", "Todos", "Já conversaram", "Escolhidos", "Nada escolhido ainda", "Salvar escolhas")
        naoMostra("Carlos Mendes")
        assertFalse(salvarLigado())
        assertTrue("sem contagem enquanto lê", "Todos" in descriptions() && descriptions().none { it.startsWith("Todos, ") })
        capturar("t12-09d-carregando")
    }

    @Test
    fun `a failed reading says nothing was changed and offers to try again`() {
        abrir(leitura = LeituraContatos.Falhou)
        mostra("Não deu para ler os contatos", "Nada foi guardado nem alterado. Tente de novo.")
        assertFalse(salvarLigado())
        clicar("Tentar de novo")
        assertEquals(1, tentouDeNovo)
    }

    @Test
    fun `without permission the list says so and offers only to close`() {
        abrir(leitura = LeituraContatos.SemPermissao)
        mostra("Sem acesso aos contatos")
        naoMostra("Tentar de novo")
        clicar("Fechar")
        assertEquals(1, fechou)
    }

    @Test
    fun `more than the cap tells the owner that the end of the alphabet is missing`() {
        abrir(leitura = lidos(elenco, truncado = true))
        mostra("Só os primeiros $TETO_CONTATOS contatos", "Quem vem depois, na ordem do alfabeto, não aparece nesta lista. Dá para cadastrar à mão em Novo cliente.")
        fechaHarness()
        abrir()
        naoMostra("Só os primeiros $TETO_CONTATOS contatos")
    }

    @Test
    fun `no contact with a phone says so instead of an empty card`() {
        abrir(leitura = lidos(emptyList()))
        mostra("Nenhum contato com telefone")
    }

    // ---- 09e: sair ----------------------------------------------------------------------------------------------------

    @Test
    fun `back with choices asks sair sem salvar`() {
        abrir()
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals("sem escolha não há o que perder: fecha direto", 1, fechou)
        naoMostra("Sair sem salvar?")
        fechaHarness()

        abrir()
        marcar("Cliente", "Carlos Mendes")
        marcar("Bloquear", "Distribuidora Gelo")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("Sair sem salvar?", "Você escolheu 2 contatos. Se sair agora, nenhum é guardado.", "Continuar escolhendo", "Sair sem salvar")
        assertEquals("perguntar não fecha", 1, fechou)
        // Os dois botões ficam um sobre o outro, com a largura toda (09e).
        val continuar = clickableWithText("Continuar escolhendo")
        val sair = clickableWithText("Sair sem salvar")
        assertTrue("empilhados: Continuar escolhendo em cima", continuar.boundsInRoot.bottom <= sair.boundsInRoot.top + 1f)
        assertEquals("mesma largura", continuar.widthDp(), sair.widthDp(), 1f)
        capturar("t12-09e-sair-sem-salvar")

        clicar("Continuar escolhendo")
        naoMostra("Sair sem salvar?")
        mostra("1 cliente · 1 bloqueado")
        assertTrue(seletor("Cliente", "Carlos Mendes").marcado())
        assertEquals(1, fechou)

        activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals("o voltar do celular pergunta antes de fechar (nunca fecha direto com escolhas)", 1, fechou)
        mostra("Sair sem salvar?")
        clicar("Sair sem salvar")
        assertEquals("agora sim fechou", 2, fechou)
        assertTrue("sair sem salvar nunca grava", salvos.isEmpty())
    }

    @Test
    fun `back with a single choice says contato in the singular`() {
        abrir()
        marcar("Cliente", "Carlos Mendes")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("Você escolheu 1 contato. Se sair agora, ele não é guardado.")
    }

    // ---- 09g: qual número ----------------------------------------------------------------------------------------------

    @Test
    fun `paulo cliente asks qual numero and keeps only that one`() {
        abrir()
        marcar("Cliente", "Paulo Freitas")
        mostra(
            "Qual número é o do WhatsApp?",
            "Paulo Freitas tem 2 números nos contatos. O robô precisa saber qual é o do WhatsApp.",
            "(34) 99876-1122", "Celular", "(34) 3214-5566", "Trabalho",
            "Usar este número", "Cancelar",
        )
        mostra("Nada escolhido ainda")
        capturar("t12-09g-qual-numero")

        clicar("(34) 3214-5566")
        clicar("Usar este número")
        naoMostra("Qual número é o do WhatsApp?")
        mostra("1 cliente")
        assertTrue(seletor("Cliente", "Paulo Freitas").marcado())

        salvar()
        val escolha = salvos.single().escolhas.single()
        assertEquals("Paulo Freitas", escolha.contato.contato.nome)
        assertEquals("só o número escolhido segue", "(34) 3214-5566", escolha.numero?.numero)
    }

    @Test
    fun `paulo asking is cancelled without choosing, and bloquear never asks`() {
        abrir()
        marcar("Cliente", "Paulo Freitas")
        clicar("Cancelar")
        naoMostra("Qual número é o do WhatsApp?")
        assertFalse(seletor("Cliente", "Paulo Freitas").marcado())
        mostra("Nada escolhido ainda")

        marcar("Bloquear", "Paulo Freitas")
        naoMostra("Qual número é o do WhatsApp?")
        assertTrue(seletor("Bloquear", "Paulo Freitas").marcado())
        salvar()
        assertNull("o bloqueio é pelo nome: não leva número", salvos.single().escolhas.single().numero)
    }

    @Test
    fun `the first number is chosen by default and the sheet gives a way out with the first as mobile`() {
        abrir()
        marcar("Cliente", "Paulo Freitas")
        clicar("Usar este número")
        salvar()
        assertEquals("o celular vem marcado de início (o WhatsApp é de celular)", "(34) 99876-1122", salvos.single().escolhas.single().numero?.numero)
    }

    // ---- rotação ----------------------------------------------------------------------------------------------------

    @Test
    fun `rotation keeps choices`() {
        abrir()
        marcar("Cliente", "Carlos Mendes")
        marcar("Bloquear", "Distribuidora Gelo")
        clicar("Escolhidos")
        escrever("carlos")

        girar()
        mostra("Carlos Mendes", "1 cliente · 1 bloqueado")
        naoMostra("Distribuidora Gelo")
        assertTrue("o filtro e a busca também ficam", "Escolhidos, 2" in descriptions())
        assertTrue(seletor("Cliente", "Carlos Mendes").marcado())

        escrever("")
        assertTrue(seletor("Bloquear", "Distribuidora Gelo").marcado())
        salvar()
        assertEquals(listOf("Carlos Mendes", "Distribuidora Gelo"), salvos.single().escolhas.map { it.contato.contato.nome })
    }

    @Test
    fun `rotation keeps an open question and the number picked in it`() {
        abrir()
        marcar("Cliente", "Paulo Freitas")
        clicar("(34) 3214-5566")
        girar()
        mostra("Qual número é o do WhatsApp?")
        clicar("Usar este número")
        salvar()
        assertEquals("(34) 3214-5566", salvos.single().escolhas.single().numero?.numero)
    }

    @Test
    fun `rotation keeps the sair sem salvar question open`() {
        abrir()
        marcar("Cliente", "Carlos Mendes")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        girar()
        mostra("Sair sem salvar?")
        assertEquals(0, fechou)
    }

    // ---- quem não pode virar o quê -----------------------------------------------------------------------------------

    @Test
    fun `a contact already blocked before writing cannot become cliente`() {
        val marcador = MessagingBindingEntity(
            conversationId = preBlockId(carlos.chave),
            displayLabel = "Carlos Mendes",
            clientId = null,
            paused = true,
            lastSeenAt = 0L,
            blocked = true,
        )
        abrir(conversas = conversas + marcador)
        mostra("Carlos Mendes", "Já está bloqueado")
        assertNull(
            "sem seletor: virar Cliente deixaria o robô calado com um cliente",
            allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d.endsWith("Carlos Mendes") } },
        )
        marcar("Cliente", "Distribuidora Gelo")
        salvar()
        assertTrue(salvos.single().escolhas.none { it.contato.contato.nome == "Carlos Mendes" })
    }

    @Test
    fun `marks that stopped being valid are dropped before saving`() {
        val lista = reconhecerContatos(listOf(carlos, rafael1, rafael2), clientes, conversas, truncado = false)
        val marcas = mapOf(
            carlos.chave to MarcaContato(TipoEscolha.CLIENTE),
            rafael1.chave to MarcaContato(TipoEscolha.BLOQUEAR), // o nome está repetido: Bloquear não vale
            rafael2.chave to MarcaContato(TipoEscolha.CLIENTE, indiceNumero = 3), // o número escolhido não existe mais
            "k-sumiu" to MarcaContato(TipoEscolha.CLIENTE), // o contato saiu dos contatos
        )
        val validas = escolhasValidas(lista, marcas)
        assertEquals(listOf("Carlos Mendes"), validas.map { it.contato.contato.nome })

        val gustavoLista = reconhecerContatos(listOf(gustavo, andre), clientes, conversas, truncado = false)
        assertTrue("quem já é cliente nunca entra, mesmo com marca antiga", escolhasValidas(gustavoLista, mapOf(gustavo.chave to MarcaContato(TipoEscolha.CLIENTE), andre.chave to MarcaContato(TipoEscolha.BLOQUEAR))).isEmpty())
    }

    @Test
    fun `escolhidos lists what was chosen and the empty filters say what to do`() {
        abrir()
        clicar("Escolhidos")
        mostra("Nada escolhido ainda", "Toque em Cliente ou Bloquear na linha de cada pessoa.")
        clicar("Já conversaram")
        mostra("Gustavo Reis", "Rafael")
        fechaHarness()

        abrir(conversas = emptyList())
        clicar("Já conversaram")
        mostra("Ninguém dos seus contatos conversou ainda")
        clicar("Todos")
        marcar("Cliente", "Carlos Mendes")
        clicar("Escolhidos")
        mostra("Carlos Mendes", "1 contato escolhido.")
        naoMostra("Distribuidora Gelo")
    }

    // ---- aparência e letra grande ----------------------------------------------------------------------------------------

    @Test
    fun `touch targets keep 48dp and the buttons the approved size`() {
        abrir()
        for (rotulo in listOf("Cliente", "Bloquear")) {
            val no = seletor(rotulo, "Carlos Mendes")
            assertTrue("$rotulo tem ${no.heightDp()} dp de altura", no.heightDp() >= 48f)
            assertTrue("$rotulo tem ${no.widthDp()} dp de largura", no.widthDp() >= 48f)
        }
        assertEquals(56f, clickableWithText("Salvar escolhas").heightDp(), 0.6f)
        assertEquals(312f, clickableWithText("Salvar escolhas").widthDp(), 1f)
        for (no in tocaveis().filter { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d == "Voltar" } }) {
            assertTrue("a seta tem ${no.heightDp()} dp", no.heightDp() >= 48f)
        }
        assertTrue("o título é título para o leitor de tela", nodeWithText("Contatos do celular").config.getOrNull(SemanticsProperties.Heading) != null)
    }

    @Test
    fun `rows stay at 72dp and the selector sits at the right edge at normal letter size`() {
        abrir()
        val carlosTela = seletor("Bloquear", "Carlos Mendes").boundsInRoot
        val gelo = seletor("Bloquear", "Distribuidora Gelo").boundsInRoot
        assertEquals("linhas de 72 dp", 72f * density, gelo.center.y - carlosTela.center.y, 1.5f)
        assertEquals("o seletor termina a 24 dp + 16 dp da borda", (360f - 40f) * density, carlosTela.right, 1.5f)
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test
    fun `font 2x on a narrow screen keeps the main button in view and nothing cut off`() {
        abrir(escala = 2f)
        marcar("Cliente", "Carlos Mendes")
        val tela = roots().first().boundsInRoot
        assertTrue("a tela tem 320 dp de largura", tela.width / density in 319f..321f)

        val botao = clickableWithText("Salvar escolhas")
        assertTrue("o botão principal tem ${botao.heightDp()} dp", botao.heightDp() >= 48f)
        assertTrue(
            "o botão principal fica à vista: ${botao.boundsInRoot} em $tela",
            botao.boundsInRoot.top >= tela.top && botao.boundsInRoot.bottom <= tela.bottom + 0.5f &&
                botao.boundsInRoot.left >= tela.left - 0.5f && botao.boundsInRoot.right <= tela.right + 0.5f,
        )
        val filtros = tocaveis().filter { it.config.getOrNull(SemanticsProperties.Role)?.toString() == "Tab" }.map { it.boundsInRoot }
        for (no in allUnmergedNodes()) {
            val texto = no.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: continue
            val b = no.boundsInRoot
            if (b.width <= 0f) continue
            if (filtros.any { f -> b.center.x in f.left..f.right && b.center.y in f.top..f.bottom }) continue // a fileira de filtros rola de lado
            assertTrue("em 2x '$texto' vaza dos lados: $b em $tela", b.left >= tela.left - 0.5f && b.right <= tela.right + 0.5f)
        }
        for (no in tocaveis().filterNot { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar") }) {
            assertTrue("em 2x um toque tem ${no.heightDp()} dp de altura", no.heightDp() >= 48f)
        }
        // Os dois botões do seletor continuam ao alcance, ainda que a linha tenha crescido.
        for (rotulo in listOf("Cliente", "Bloquear")) {
            val b = seletor(rotulo, "Carlos Mendes").boundsInRoot
            assertTrue("$rotulo fica na tela em 2x: $b", b.left >= tela.left - 0.5f && b.right <= tela.right + 0.5f)
        }
        capturar("t12-09-2x-estreita")
    }

    @Test
    fun `font 1_3x keeps every text inside the screen`() {
        abrir(escala = 1.3f)
        val tela = roots().first().boundsInRoot
        val bloquear = seletor("Bloquear", "Carlos Mendes").boundsInRoot
        assertTrue(bloquear.right <= tela.right && bloquear.left >= tela.left)
        for (no in allUnmergedNodes()) {
            val texto = no.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: continue
            if (texto in setOf("Todos", "Já conversaram", "Escolhidos") || texto.all { it.isDigit() }) continue
            val b = no.boundsInRoot
            if (b.width > 0f) assertTrue("em 1,3x '$texto' vaza: $b", b.left >= tela.left - 0.5f && b.right <= tela.right + 0.5f)
        }
        capturar("t12-09-1_3x")
    }

    @Test
    fun `whatsapp client with different name shows the client name and screen reader reads it`() {
        val bruno = contato("k-bruno", "Bruno", num("(34) 99610-3344"))
        val biaIgual = contato("k-bia", "bia  lima", num("(34) 99610-4455"))
        abrir(
            leitura = lidos(listOf(bruno, biaIgual)),
            clientes = listOf(
                cliente("c-ana", "Ana Souza", "", source = "whatsapp"),
                cliente("c-bia", "Bia Lima", "", source = "whatsapp"),
            ),
            conversas = listOf(
                conversa("wa:ana", "+55 34 99610-3344", "c-ana"),
                conversa("wa:bia", "+55 34 99610-4455", "c-bia"),
            ),
        )

        mostra("Bruno", "Já é cliente: Ana Souza", "bia  lima", "Já é cliente (pelo WhatsApp)")
        naoMostra("Já é cliente: Bia Lima")
        assertNull(
            "quem já é cliente pelo WhatsApp não tem seletor",
            allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d.contains("Bruno") } },
        )
        assertEquals(
            listOf("Bruno", "Já é cliente: Ana Souza"),
            nodeWithText("Já é cliente: Ana Souza").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        assertEquals(
            listOf("bia  lima", "Já é cliente (pelo WhatsApp)"),
            nodeWithText("Já é cliente (pelo WhatsApp)").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h900dp-xhdpi")
    @Test
    fun `long whatsapp client name wraps without cutting words or pushing controls at 2x on a narrow screen`() {
        val nomeComprido = "Ana Carolina Mendonça de Vasconcelos"
        val selo = "Já é cliente: $nomeComprido"
        val bruno = contato("k-bruno", "Bruno", num("(34) 99610-3344"))
        abrir(
            leitura = lidos(listOf(bruno, carlos)),
            clientes = listOf(cliente("c-ana", nomeComprido, "", source = "whatsapp")),
            conversas = listOf(conversa("wa:ana", "+55 34 99610-3344", "c-ana")),
            escala = 2f,
        )

        mostra("Bruno", selo, "Carlos Mendes")
        val tela = roots().first().boundsInRoot
        val noSelo = textoSolto(selo)
        confereInteiro(noSelo, "selo nome comprido em 2x")
        assertTrue(
            "selo dentro da largura da tela: ${noSelo.boundsInRoot} em $tela",
            noSelo.boundsInRoot.left >= tela.left - 0.5f && noSelo.boundsInRoot.right <= tela.right + 0.5f,
        )
        assertEquals(
            listOf("Bruno", selo),
            nodeWithText(selo).config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        for (rotulo in listOf("Cliente", "Bloquear")) {
            val controle = seletor(rotulo, "Carlos Mendes")
            assertTrue("$rotulo tem ${controle.heightDp()} dp", controle.heightDp() >= 48f)
            assertTrue(
                "$rotulo continua dentro da tela: ${controle.boundsInRoot} em $tela",
                controle.boundsInRoot.left >= tela.left - 0.5f && controle.boundsInRoot.right <= tela.right + 0.5f,
            )
        }
    }

    @Test
    fun `provisional client by phone-label chat appears in ja conversaram with selector and hides selector when marked`() {
        val heitor = contato("k-heitor", "Heitor Vizinho", num("(34) 99610-3344"))
        val prov = cliente("c-heitor", "Cliente WhatsApp", "", source = "whatsapp").copy(nameConfirmed = false)
        val chatHeitor = conversa("wa:heitor", "+55 34 99610-3344", "c-heitor")
        abrir(
            leitura = lidos(listOf(carlos, heitor)),
            clientes = listOf(prov),
            conversas = listOf(chatHeitor),
        )

        assertTrue("Já conversaram, 1" in descriptions())
        naoMostra("Já é cliente (pelo WhatsApp)")
        assertTrue(seletor("Cliente", "Heitor Vizinho").isEnabled())
        assertTrue(seletor("Bloquear", "Heitor Vizinho").isEnabled())

        clicar("Já conversaram")
        mostra("Heitor Vizinho", "1 já conversou com você no WhatsApp.")
        naoMostra("Carlos Mendes")

        marcar("Cliente", "Heitor Vizinho")
        salvar()
        assertEquals(listOf("Heitor Vizinho"), salvos.single().escolhas.map { it.contato.contato.nome })
        assertTrue(salvos.single().completarTelefone.isEmpty())
        fechaHarness()

        // Quando a conversa do provisório também tem marcador no cliente, fica sem seletor e mostra "Já está bloqueado".
        val marcadorCliente = MessagingBindingEntity(
            conversationId = preBlockId("cliente:c-heitor"),
            displayLabel = "Cliente WhatsApp",
            clientId = "c-heitor",
            paused = true,
            lastSeenAt = 0L,
            blocked = true,
        )
        abrir(
            leitura = lidos(listOf(carlos, heitor)),
            clientes = listOf(prov),
            conversas = listOf(chatHeitor, marcadorCliente),
        )
        mostra("Heitor Vizinho", "Já está bloqueado")
        assertTrue("Já conversaram, 1" in descriptions())
        assertNull(
            allNodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { d -> d.endsWith("Heitor Vizinho") } },
        )
    }

    @Test
    fun `truncated agenda ignores phone-label recognition on screen while keeping name recognition`() {
        val heitor = contato("k-heitor", "Heitor Vizinho", num("(34) 99610-3344"))
        val otavio = contato("k-otavio", "Otávio Lima", num("(34) 99710-4455"))
        val provHeitor = cliente("c-heitor", "Cliente WhatsApp", "", source = "whatsapp").copy(nameConfirmed = false)
        val cliOtavio = cliente("c-otavio", "Otávio", "", source = "whatsapp")
        val cliGustavo = cliente("c-gustavo", "Gustavo Reis", "", source = "whatsapp")
        abrir(
            leitura = lidos(listOf(gustavo, heitor, otavio), truncado = true),
            clientes = listOf(cliGustavo, provHeitor, cliOtavio),
            conversas = listOf(
                conversa("wa:gustavo", "Gustavo Reis", "c-gustavo"),
                conversa("wa:heitor", "+55 34 99610-3344", "c-heitor"),
                conversa("wa:otavio", "+55 34 99710-4455", "c-otavio"),
            ),
        )

        // Só o reconhecimento pelo NOME (Gustavo) vale; os de rótulo de telefone (Heitor e Otávio) ficam livres.
        assertTrue("Já conversaram, 1" in descriptions())
        mostra("Gustavo Reis", "Já é cliente (pelo WhatsApp)")
        assertTrue(seletor("Cliente", "Heitor Vizinho").isEnabled())
        assertTrue(seletor("Cliente", "Otávio Lima").isEnabled())

        clicar("Já conversaram")
        mostra("Gustavo Reis", "1 já conversou com você no WhatsApp.")
        naoMostra("Heitor Vizinho", "Otávio Lima")
    }
}
