package com.barberflow.app.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.TETO_CONTATOS
import com.barberflow.app.contatos.TipoEscolha
import com.barberflow.app.contatos.rememberContatosListaEstado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A lista "Contatos do celular" — parte 1 (telas 09, 09b, 09c e 09d; continua em [ContatosListaTelaParte2Test]). Só o
 * elenco inventado do desenho: nenhum contato é de gente de verdade. A tela só monta e guarda as ESCOLHAS; gravar é da
 * T13, então aqui o que se confere é o que sai por `onSalvar`.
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
            "Contatos do celular", "7 contatos. Escolha só quem importa.",
            "André Souza", "(34) 99811-2020", "Já é cliente",
            "Carlos Mendes", "(34) 99321-4455", "Distribuidora Gelo", "(34) 3232-1100",
            "Gustavo Reis", "Já é cliente (pelo WhatsApp)",
            "Paulo Freitas", "2 números",
            "Rafael", "2 com este nome",
            "Nada escolhido ainda", "Salvar escolhas",
        )
        filtroTab("Todos")
        filtroTab("Já conversaram")
        filtroTab("Escolhidos")
        textoSolto("Buscar nos contatos")
        assertNotNull(nodeWithDescriptionOrNull(ContatosTextos.BUSCA_CONTATOS))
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
        clicarFiltro("Já conversaram")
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

        val campoBusca = nodeWithDescription(ContatosTextos.BUSCA_CONTATOS)
        assertFalse("busca fica desligada enquanto salva", campoBusca.isEnabled())
        assertFalse("busca não expõe SetText enquanto salva", campoBusca.config.contains(SemanticsActions.SetText))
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
        clicarFiltro("Escolhidos")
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

        clicarFiltro("Já conversaram")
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
        clicarFiltro("Já conversaram")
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
        clicarFiltro("Já conversaram")
        clicar("Marcar os 15 como cliente")
        clicar("Marcar")
        mostra("13 clientes")
        assertTrue("nenhum cartão que não marca ninguém: ${texts()}", texts().none { it.startsWith("Marcar os ") })
    }

    // ---- 09d: lendo --------------------------------------------------------------------------------------------------

    @Test
    fun `reading shows the skeleton, no counts and a disabled save`() {
        abrir(leitura = null)
        mostra("Lendo os contatos do celular…", "Nada escolhido ainda", "Salvar escolhas")
        naoMostra("Carlos Mendes")
        assertFalse(salvarLigado())
        assertTrue(
            "sem contagem enquanto lê",
            listOf("Todos", "Já conversaram", "Escolhidos").all { it in descriptions() } &&
                descriptions().none { it.startsWith("Todos, ") || it.startsWith("Já conversaram, ") || it.startsWith("Escolhidos, ") },
        )
        capturar("t12-09d-carregando")
    }

    @Test
    fun `filter tabs expose only contentDescription without duplicate text for TalkBack`() {
        abrir(
            leitura = lidos(elenco),
            clientes = emptyList(),
            conversas = listOf(conversa("wa:carlos", "Carlos Mendes")),
        )
        marcar("Cliente", "Carlos Mendes")

        val comContagem = mapOf(
            "Todos" to "Todos, 7",
            "Já conversaram" to "Já conversaram, 1",
            "Escolhidos" to "Escolhidos, 1",
        )
        val abasMescladas = allNodes().filter { it.role() == Role.Tab }
        assertEquals(3, abasMescladas.size)
        for ((nome, esperada) in comContagem) {
            val aba = filtroTab(nome)
            assertEquals(listOf(esperada), aba.config.getOrNull(SemanticsProperties.ContentDescription))
            assertTrue(
                "aba '$nome' não deve duplicar Text na árvore mesclada",
                aba.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty(),
            )
        }
        assertTrue(
            "textos visuais dos filtros não devem vazar na árvore sem mesclar",
            allUnmergedNodes().none { no ->
                no.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                    it.text in setOf("Todos", "Já conversaram", "Escolhidos", "7", "1")
                }
            },
        )
        fechaHarness()

        abrir(leitura = null)
        for (nome in listOf("Todos", "Já conversaram", "Escolhidos")) {
            val aba = filtroTab(nome)
            assertEquals(listOf(nome), aba.config.getOrNull(SemanticsProperties.ContentDescription))
            assertTrue(
                "aba '$nome' sem contagem não deve duplicar Text na árvore mesclada",
                aba.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty(),
            )
        }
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
}
