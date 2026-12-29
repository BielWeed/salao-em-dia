package com.barberflow.app.ui

import androidx.compose.runtime.mutableStateOf
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.ContatosListaDialogo
import com.barberflow.app.contatos.ContatosListaTela
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.rememberContatosListaEstado
import com.barberflow.app.data.ClientEntity
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** A mesma lista no diálogo de tela cheia: leitura de verdade, giro com a releitura em curso, perguntas abertas e o voltar. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
internal class ContatosListaDialogoTest : ContatosListaHarness() {
    // ---- o diálogo de tela cheia ---------------------------------------------------------------------------------------

    private class FonteFalsa(private val leitura: LeituraContatos) : ContatosFonte {
        var leituras = 0
        override suspend fun ler(): LeituraContatos {
            leituras++
            return leitura
        }
    }

    private class FonteLenta : ContatosFonte {
        var proxima: CompletableDeferred<LeituraContatos> = CompletableDeferred()
        override suspend fun ler(): LeituraContatos = proxima.await()
    }

    @Test
    fun `rotation with a slow source keeps the qual numero question open after reading finishes`() {
        val fonte = FonteLenta().apply { proxima.complete(lidos(elenco)) }
        mostrar { ContatosListaDialogo(fonte, clientes, conversas, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        marcar("Cliente", "Paulo Freitas")
        mostra("Qual número é o do WhatsApp?")

        val releitura = CompletableDeferred<LeituraContatos>()
        fonte.proxima = releitura
        girar()
        mostra("Lendo os contatos do celular…")
        naoMostra("Qual número é o do WhatsApp?")

        releitura.complete(lidos(elenco))
        settle()
        mostra("Qual número é o do WhatsApp?", "Paulo Freitas tem 2 números nos contatos. O robô precisa saber qual é o do WhatsApp.")
        clicar("Usar este número")
        salvar()
        assertEquals("Paulo Freitas", salvos.single().escolhas.single().contato.contato.nome)
    }

    /** "Qual número" do Paulo aberta, giro, [noMeio] com a leitura ainda rodando, e a leitura chega com [contatos] e [donos]. */
    private fun qualNumeroNaReleitura(
        contatos: List<ContatoCelular> = elenco,
        donos: List<ClientEntity> = clientes,
        marcados: List<String> = emptyList(),
        noMeio: () -> Unit = {},
    ) {
        val fonte = FonteLenta().apply { proxima.complete(lidos(elenco)) }
        val donosAtuais = mutableStateOf(clientes)
        mostrar { ContatosListaDialogo(fonte, donosAtuais.value, conversas, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        marcados.forEach { marcar("Cliente", it) }
        marcar("Cliente", "Paulo Freitas")
        mostra("Qual número é o do WhatsApp?")
        val releitura = CompletableDeferred<LeituraContatos>()
        fonte.proxima = releitura
        donosAtuais.value = donos
        girar()
        noMeio()
        releitura.complete(lidos(contatos))
        settle()
    }

    @Test
    fun `changing the tab while the list is read again gives up on qual numero`() {
        qualNumeroNaReleitura { clicarFiltro("Já conversaram") }
        mostra("Rafael")
        naoMostra("Qual número é o do WhatsApp?")
    }

    @Test
    fun `changing the search while the list is read again gives up on qual numero`() {
        qualNumeroNaReleitura { escrever("Paulo") }
        mostra("Paulo Freitas")
        naoMostra("Qual número é o do WhatsApp?")
    }

    @Test
    fun `back while the list is read again asks only sair sem salvar`() {
        qualNumeroNaReleitura(marcados = listOf("Carlos Mendes")) { tocar(nodeWithDescription("Voltar"), "Voltar") }
        mostra("Sair sem salvar?")
        naoMostra("Qual número é o do WhatsApp?")
    }

    @Test
    fun `qual numero closes when the person became a client while turning`() {
        qualNumeroNaReleitura(donos = clientes + cliente("c-paulo", "Paulo Freitas", "(34) 99876-1122"))
        mostra("Paulo Freitas")
        naoMostra("Qual número é o do WhatsApp?")
    }

    @Test
    fun `qual numero closes when the person has a single number left`() {
        qualNumeroNaReleitura(contatos = elenco.map { if (it === paulo) contato("k-paulo", "Paulo Freitas", num("(34) 99876-1122")) else it })
        mostra("Paulo Freitas")
        naoMostra("Qual número é o do WhatsApp?")
        assertTrue("nada de 'tem 1 números': ${texts()}", texts().none { "tem 1 número" in it })
    }

    @Test
    fun `sair sem salvar closes when the only choice stopped being valid`() {
        val donos = mutableStateOf(clientes)
        mostrar { ContatosListaDialogo(FonteFalsa(lidos(elenco)), donos.value, conversas, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        marcar("Cliente", "Carlos Mendes")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        mostra("Sair sem salvar?")
        donos.value = clientes + cliente("c-carlos", "Carlos Mendes", "(34) 99321-4455")
        settle()
        naoMostra("Sair sem salvar?")
        assertEquals("fechar a pergunta não fecha a lista", 0, fechou)
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals(1, fechou)
    }

    @Test
    fun `rotation with a slow source hides marcar os N while reading and restores the right count`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val fonte = FonteLenta().apply { proxima.complete(lidos(contatos)) }
        mostrar { ContatosListaDialogo(fonte, donos, bindings, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        clicarFiltro("Já conversaram")
        clicar("Marcar os 14 como cliente")
        mostra("Marcar os 14 como cliente?")

        val releitura = CompletableDeferred<LeituraContatos>()
        fonte.proxima = releitura
        girar()
        mostra("Lendo os contatos do celular…")
        naoMostra("Marcar os 0 como cliente?", "Marcar os 14 como cliente?")

        releitura.complete(lidos(contatos))
        settle()
        mostra("Marcar os 14 como cliente?")
        naoMostra("Marcar os 0 como cliente?")
        clicar("Marcar")
        mostra("13 clientes")
    }

    @Test
    fun `changing the tab while the list is read again after rotating gives up on marcar os N`() = trocarDeAbaNaReleitura(falhaAntes = false)

    @Test
    fun `changing the tab on a failed reading after rotating gives up on marcar os N`() = trocarDeAbaNaReleitura(falhaAntes = true)

    /** Pergunta aberta em "Já conversaram", giro, e a dona toca em "Todos" antes de a releitura responder (ou depois de ela falhar). */
    private fun trocarDeAbaNaReleitura(falhaAntes: Boolean) {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val fonte = FonteLenta().apply { proxima.complete(lidos(contatos)) }
        mostrar { ContatosListaDialogo(fonte, donos, bindings, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        clicarFiltro("Já conversaram")
        clicar("Marcar os 14 como cliente")
        mostra("Marcar os 14 como cliente?")

        var releitura = CompletableDeferred<LeituraContatos>()
        fonte.proxima = releitura
        girar()
        naoMostra("Marcar os 14 como cliente?")
        if (falhaAntes) {
            releitura.complete(LeituraContatos.Falhou)
            settle()
        }
        clicarFiltro("Todos")
        if (falhaAntes) {
            releitura = CompletableDeferred()
            fonte.proxima = releitura
            clicar("Tentar de novo")
        }
        releitura.complete(lidos(contatos))
        settle()

        mostra("André Souza")
        assertTrue("nenhuma pergunta de marcar todos em 'Todos': ${texts()}", texts().none { it.startsWith("Marcar os ") })
        mostra("Nada escolhido ainda")

        clicarFiltro("Já conversaram")
        mostra("Marcar os 14 como cliente")
        naoMostra("Marcar os 14 como cliente?")
    }

    @Test
    fun `changing the search while the list is read again after rotating gives up on marcar os N`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val fonte = FonteLenta().apply { proxima.complete(lidos(contatos)) }
        mostrar { ContatosListaDialogo(fonte, donos, bindings, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        clicarFiltro("Já conversaram")
        escrever("Zap")
        clicar("Marcar os 13 como cliente")
        mostra("Marcar os 13 como cliente?")

        val releitura = CompletableDeferred<LeituraContatos>()
        fonte.proxima = releitura
        girar()
        escrever("")
        releitura.complete(lidos(contatos))
        settle()

        mostra("Marcar os 14 como cliente")
        naoMostra("Marcar os 14 como cliente?", "Marcar os 13 como cliente?")
    }

    @Test
    fun `marcar os N closes when after rotating the only one left to mark is gone`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val donosAtuais = mutableStateOf(donos)
        mostrar { ContatosListaDialogo(FonteFalsa(lidos(contatos)), donosAtuais.value, bindings, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        clicarFiltro("Já conversaram")
        clicar("Marcar os 14 como cliente")
        mostra("Marcar os 14 como cliente?")

        // Enquanto girava, todos viraram clientes: há 14 na aba e nenhum para marcar.
        donosAtuais.value = contatos.mapIndexed { i, c -> cliente("c-$i", c.nome, c.numeros.first().numero) }
        girar()
        assertTrue("sem ninguém para marcar não há pergunta: ${texts()}", texts().none { it.startsWith("Marcar os ") })
    }

    @Test
    fun `a search with no result never says that nobody talked to you`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        mostrar {
            ContatosListaTela(
                estado = rememberContatosListaEstado().also { it.busca = "zzz" },
                leitura = lidos(contatos),
                clientes = donos,
                conversas = bindings,
                onSalvar = {},
                onFechar = {},
            )
        }
        clicarFiltro("Já conversaram")
        naoMostra("Nenhum contato conversou com você no WhatsApp.")
        assertTrue("o subtítulo fala da agenda inteira: ${texts()}", texts().any { it.endsWith("já conversaram com você no WhatsApp.") })
    }

    @Test
    fun `rotation with bindings arriving after contacts never flashes marcar os 0 and restores the right count`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val fonte = FonteFalsa(lidos(contatos))
        val bindingsAtuais = mutableStateOf(bindings)
        val carregadas = mutableStateOf(true)
        mostrar {
            ContatosListaDialogo(
                fonte = fonte,
                clientes = donos,
                conversas = bindingsAtuais.value,
                onSalvar = { salvos += it },
                onFechar = { fechou++ },
                bancoCarregado = carregadas.value,
            )
        }
        settle()
        clicarFiltro("Já conversaram")
        clicar("Marcar os 14 como cliente")
        mostra("Marcar os 14 como cliente?")

        // Ao girar, os contatos chegam primeiro enquanto os vínculos recomeçam vazios.
        bindingsAtuais.value = emptyList()
        carregadas.value = false
        girar()
        naoMostra("Lendo os contatos do celular…", "Marcar os 0 como cliente?", "Marcar os 14 como cliente?")

        bindingsAtuais.value = bindings
        carregadas.value = true
        settle()
        mostra("Marcar os 14 como cliente?")
        naoMostra("Marcar os 0 como cliente?")
        clicar("Marcar")
        mostra("13 clientes")
    }

    @Test
    fun `rotation closes marcar os N when both contacts and bindings are loaded and count stays zero`() {
        val (contatos, bindings, donos) = quatorzeQueConversaram()
        val fonte = FonteFalsa(lidos(contatos))
        val bindingsAtuais = mutableStateOf(bindings)
        mostrar {
            ContatosListaDialogo(
                fonte = fonte,
                clientes = donos,
                conversas = bindingsAtuais.value,
                onSalvar = { salvos += it },
                onFechar = { fechou++ },
                bancoCarregado = true,
            )
        }
        settle()
        clicarFiltro("Já conversaram")
        clicar("Marcar os 14 como cliente")
        mostra("Marcar os 14 como cliente?")

        // Os dois já carregaram e ninguém sobrou para marcar: a confirmação fecha em vez de mostrar 0.
        bindingsAtuais.value = emptyList()
        girar()
        naoMostra("Marcar os 0 como cliente?", "Marcar os 14 como cliente?")

        // Se vínculos aparecerem depois, a confirmação já foi fechada e não reabre sozinha.
        bindingsAtuais.value = bindings
        settle()
        naoMostra("Marcar os 14 como cliente?")
    }

    @Test
    fun `the full screen dialog reads the contacts and shows the list`() {
        val fonte = FonteFalsa(lidos(elenco))
        mostrar { ContatosListaDialogo(fonte, clientes, conversas, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        mostra("Contatos do celular", "Carlos Mendes", "Salvar escolhas")
        assertEquals(1, fonte.leituras)
        assertTrue("a lista abriu numa janela própria (Dialog)", ShadowDialog.getShownDialogs().any { it.isShowing })
        marcar("Cliente", "Carlos Mendes")
        salvar()
        assertEquals(1, salvos.single().escolhas.size)
    }

    @Test
    fun `the full screen dialog keeps its content out from under the status and navigation bars`() {
        val fonte = FonteFalsa(lidos(elenco))
        mostrar { ContatosListaDialogo(fonte, clientes, conversas, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()
        val janela = ShadowDialog.getShownDialogs().first { it.isShowing }.window!!.decorView
        val topo = (40 * density).toInt()
        val base = (48 * density).toInt()
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, topo, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, base))
            .build()
        janela.dispatchApplyWindowInsets(insets.toWindowInsets()!!)
        settle()

        val tela = roots().last().boundsInRoot
        val seta = nodeWithDescription("Voltar").boundsInRoot
        val botao = clickableWithText("Salvar escolhas").boundsInRoot
        assertTrue("a seta fica abaixo da barra de status: topo da seta ${seta.top}, barra $topo", seta.top >= topo - 0.5f)
        assertTrue("o botão fica acima da barra de navegação: base do botão ${botao.bottom}, tela ${tela.bottom}, barra $base", botao.bottom <= tela.bottom - base + 0.5f)
    }


    // ---- o voltar do diálogo de verdade (a lacuna que o revisor da T12 deixou) ------------------------------------------

    @Test
    fun `back in the real dialog closes with no choice, asks with a choice and closes only the question when it is open`() {
        val fonte = FonteFalsa(lidos(elenco))
        mostrar { ContatosListaDialogo(fonte, clientes, conversas, onSalvar = { salvos += it }, onFechar = { fechou++ }) }
        settle()

        fun voltarDoDialogo() {
            val janela = ShadowDialog.getShownDialogs().last { it.isShowing } as androidx.activity.ComponentDialog
            janela.onBackPressedDispatcher.onBackPressed()
            settle()
        }

        voltarDoDialogo()
        assertEquals("sem escolha não há o que perder: o voltar fecha", 1, fechou)
        naoMostra("Sair sem salvar?")

        marcar("Cliente", "Carlos Mendes")
        voltarDoDialogo()
        assertEquals("com escolha o voltar pergunta e não fecha", 1, fechou)
        mostra("Sair sem salvar?")

        voltarDoDialogo()
        assertEquals("voltar com a pergunta aberta fecha só a pergunta", 1, fechou)
        naoMostra("Sair sem salvar?")
        mostra("Contatos do celular", "1 cliente")
        assertTrue("a escolha continua marcada", seletor("Cliente", "Carlos Mendes").marcado())
        assertTrue("nada foi salvo", salvos.isEmpty())
    }
}
