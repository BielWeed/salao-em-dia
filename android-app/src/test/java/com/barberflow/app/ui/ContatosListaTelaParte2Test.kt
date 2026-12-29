package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.contatos.MarcaContato
import com.barberflow.app.contatos.TipoEscolha
import com.barberflow.app.contatos.escolhasValidas
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.reconhecerContatos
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
 * A lista "Contatos do celular" — parte 2 (telas 09e, 09g, rotação, travas de escolha, aparência e letra grande).
 * Mesmo elenco e garantias de [ContatosListaTelaTest].
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
internal class ContatosListaTelaParte2Test : ContatosListaHarness() {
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
        clicarFiltro("Escolhidos")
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
        clicarFiltro("Escolhidos")
        mostra("Nada escolhido ainda", "Toque em Cliente ou Bloquear na linha de cada pessoa.")
        clicarFiltro("Já conversaram")
        mostra("Gustavo Reis", "Rafael")
        fechaHarness()

        abrir(conversas = emptyList())
        clicarFiltro("Já conversaram")
        mostra("Ninguém dos seus contatos conversou ainda")
        clicarFiltro("Todos")
        marcar("Cliente", "Carlos Mendes")
        clicarFiltro("Escolhidos")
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

        clicarFiltro("Já conversaram")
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

        clicarFiltro("Já conversaram")
        mostra("Gustavo Reis", "1 já conversou com você no WhatsApp.")
        naoMostra("Heitor Vizinho", "Otávio Lima")
    }
}
