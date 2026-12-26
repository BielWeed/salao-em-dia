package com.barberflow.app.ui

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.contatos.ContatosResultadoTela
import com.barberflow.app.contatos.ContatosTextos
import com.barberflow.app.contatos.ConversaDoNovo
import com.barberflow.app.contatos.EfeitoDesfazer
import com.barberflow.app.contatos.LinhaImportacao
import com.barberflow.app.contatos.MotivoPulo
import com.barberflow.app.contatos.ReciboImportacao
import com.barberflow.app.contatos.ResultadoDesfazer
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * A tela de resultado da importação (10) e o pedido de confirmação do desfazer (10b). Elenco inventado do desenho. A tela
 * não grava nada: recebe `previsao` e `desfazer` de fora, e aqui eles são de mentira (contam as chamadas).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h840dp-xhdpi")
class ContatosResultadoTelaTest : ClientesHarness() {
    private val elenco = ReciboImportacao(
        listOf(
            LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU),
            LinhaImportacao.ClienteNovo("Diego Costa", "c2", ConversaDoNovo.NAO_ESCREVEU),
            LinhaImportacao.TelefoneCompletado("Gustavo Reis", "c-gustavo", "(34) 99402-1177"),
            LinhaImportacao.Bloqueado("Distribuidora Gelo", jaEstava = false),
            LinhaImportacao.Bloqueado("Mãe", jaEstava = false),
        ),
    )

    private val previsaoDoDesenho = EfeitoDesfazer(
        saem = listOf("Carlos Mendes", "Diego Costa"),
        desbloqueados = listOf("Distribuidora Gelo", "Mãe"),
        continuamSemTelefone = listOf("Gustavo Reis"),
        ficamComoEstao = emptyList(),
        seguemBloqueados = emptyList(),
    )

    private var previsoes = 0
    private var desfeitos = 0
    private var verClientes = 0
    private var fechou = 0
    private var resposta: ResultadoDesfazer = ResultadoDesfazer.Desfeito(previsaoDoDesenho)
    private var portao: CompletableDeferred<Unit>? = null

    private fun abrir(recibo: ReciboImportacao = elenco, escala: Float? = null) {
        mostrar(fontScale = escala) {
            ContatosResultadoTela(
                recibo = recibo,
                previsao = { previsoes++; previsaoDoDesenho },
                desfazer = {
                    desfeitos++
                    portao?.await()
                    resposta
                },
                onVerClientes = { verClientes++ },
                onFechar = { fechou++ },
            )
        }
    }

    private fun voltarDaJanelaDeCima() {
        val janela = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as? androidx.activity.ComponentDialog
        if (janela != null) janela.onBackPressedDispatcher.onBackPressed() else activity.onBackPressedDispatcher.onBackPressed()
        settle()
    }

    private val textoDoDesfazer =
        "Saem 2 clientes e 2 contatos são desbloqueados. Carlos Mendes e Diego Costa saem de Clientes. " +
            "Distribuidora Gelo e Mãe voltam a receber resposta do robô. " +
            "Quem já tem horário ou conversa fica: Gustavo Reis continua cliente e só perde o telefone trazido."

    @Test
    fun `rotating keeps the undo question open and cancelling it stays cancelled`() {
        abrir()
        clicar("Desfazer esta importação")
        mostra(textoDoDesfazer)
        assertEquals(1, previsoes)

        girar()
        mostra(textoDoDesfazer)
        assertEquals("a previsão é lida de novo", 2, previsoes)
        assertEquals("girar não desfaz nada", 0, desfeitos)

        clicar("Cancelar")
        girar()
        naoMostra(textoDoDesfazer)
        assertEquals(2, previsoes)
        assertEquals(0, desfeitos)
    }

    @Test
    fun `an undo that was confirmed and failed does not ask again when the phone turns`() {
        resposta = ResultadoDesfazer.Falhou
        abrir()
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        assertEquals(1, desfeitos)

        girar()
        naoMostra(textoDoDesfazer)
        assertEquals("só a pergunta do toque foi feita", 1, previsoes)
        assertEquals(1, desfeitos)
    }

    @Test
    fun `an undo that fails after the phone turned says so on the new screen, and asking again clears it`() {
        abrir()
        naoMostra(ContatosTextos.DESFAZER_FALHOU)
        elenco.desfazerFalhou = true
        settle()
        mostra(ContatosTextos.DESFAZER_FALHOU, "Desfazer esta importação")
        clicar("Desfazer esta importação")
        assertFalse(elenco.desfazerFalhou)
    }

    @Test
    fun `an undo that ends after the phone turned reaches the new screen`() {
        abrir()
        mostra("Desfazer esta importação")
        elenco.desfeito = ResultadoDesfazer.Desfeito(previsaoDoDesenho)
        settle()
        naoMostra("Desfazer esta importação")
    }

    @Test
    fun `rotating while undoing keeps buttons locked, does not run undo twice and shows the result when finished`() {
        abrir()
        portao = CompletableDeferred()
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        assertEquals(1, desfeitos)
        naoMostra("Desfazer a importação?")

        girar()

        assertFalse("Ver clientes continua travado depois de girar", clickableWithText("Ver clientes").isEnabled())
        assertFalse("Desfazer esta importação continua travado depois de girar", clickableWithText("Desfazer esta importação").isEnabled())
        assertFalse("Fechar continua travado depois de girar", nodeWithDescription("Fechar").isEnabled())
        voltarDaJanelaDeCima()
        assertEquals("voltar não fecha depois de girar enquanto desfaz", 0, fechou)
        // Mesmo um toque direto pela árvore de acessibilidade não abre pergunta nem roda de novo.
        runCatching {
            clickableWithText("Desfazer esta importação").config
                .getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.action?.invoke()
        }
        runCatching {
            clickableWithText("Ver clientes").config
                .getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.action?.invoke()
        }
        settle()
        assertEquals("a pergunta não abriu de novo", 1, previsoes)
        assertEquals("o desfazer não rodou duas vezes", 1, desfeitos)
        assertEquals("Ver clientes não saiu enquanto desfaz", 0, verClientes)

        portao!!.complete(Unit)
        settle()

        mostra(
            "Desfeito",
            "Ver clientes",
            "Carlos Mendes e Diego Costa saíram de Clientes. Distribuidora Gelo e Mãe voltam a receber resposta do robô. " +
                "Gustavo Reis continua cliente e só perdeu o telefone trazido.",
        )
        naoMostra("Desfazer esta importação", ContatosTextos.DESFAZER_FALHOU)
        assertTrue("Ver clientes volta a funcionar no fim", clickableWithText("Ver clientes").isEnabled())
        assertTrue("Fechar volta a funcionar no fim", nodeWithDescription("Fechar").isEnabled())
        assertEquals(1, desfeitos)
    }

    @Test
    fun `rotating while undoing shows failure after it fails and unlocks retry`() {
        resposta = ResultadoDesfazer.Falhou
        abrir()
        portao = CompletableDeferred()
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        assertEquals(1, desfeitos)

        girar()
        assertFalse("enquanto ainda roda, os botões seguem travados", clickableWithText("Desfazer esta importação").isEnabled())

        portao!!.complete(Unit)
        settle()

        mostra(ContatosTextos.DESFAZER_FALHOU, "Desfazer esta importação", "Pronto")
        assertTrue(clickableWithText("Ver clientes").isEnabled())
        assertTrue(clickableWithText("Desfazer esta importação").isEnabled())
        assertTrue(nodeWithDescription("Fechar").isEnabled())

        portao = null
        resposta = ResultadoDesfazer.Desfeito(previsaoDoDesenho)
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        mostra("Desfeito")
        naoMostra(ContatosTextos.DESFAZER_FALHOU, "Desfazer esta importação")
        assertEquals(2, desfeitos)
    }

    @Test
    fun `a question left open in one import never opens by itself in the next one`() {
        val outra = ReciboImportacao(listOf(LinhaImportacao.Bloqueado("Mãe", jaEstava = false)))
        var atual: ReciboImportacao? = elenco
        val versao = mutableIntStateOf(0)
        mostrar {
            if (versao.intValue >= 0) {
                atual?.let {
                    ContatosResultadoTela(
                        recibo = it,
                        previsao = { previsoes++; previsaoDoDesenho },
                        desfazer = { desfeitos++; resposta },
                        onVerClientes = {},
                        onFechar = {},
                    )
                }
            }
        }
        clicar("Desfazer esta importação")
        mostra(textoDoDesfazer)

        // O processo morreu no WhatsApp com a pergunta aberta: o estado da Activity volta, o recibo não.
        atual = null
        girar()
        naoMostra(textoDoDesfazer)

        atual = outra
        versao.intValue++
        settle()
        mostra("Desfazer esta importação")
        naoMostra(textoDoDesfazer)
        assertEquals("ninguém perguntou nada na importação nova", 1, previsoes)
    }

    // ---- 10 ---------------------------------------------------------------------------------------------------------

    @Test
    fun `the result shows the receipt and the five rows of the design`() {
        abrir()
        mostra(
            "Pronto", "2 clientes novos, 1 telefone completado e 2 bloqueados.",
            "Carlos Mendes", "Diego Costa", "Gustavo Reis", "Distribuidora Gelo", "Mãe",
            "Telefone completado no cliente",
            "Mudou o nome de alguém nos contatos? Abra Clientes uma vez para o robô aprender o nome novo.",
            "Dá para desfazer só até você sair desta tela.",
            "Ver clientes", "Desfazer esta importação",
        )
        assertEquals("os dois clientes novos dizem que ainda não escreveram", 2, texts().count { it == "Ainda não escreveu" })
        assertEquals(2, texts().count { it == "Cliente novo" })
        assertEquals(2, texts().count { it == "Bloqueado" })
        assertEquals("nada foi escolhido que não entrou no resumo", 0, texts().count { it.startsWith("Ficou de fora") })
        capturar("t13-10-resultado")
    }

    @Test
    fun `the receipt is in the singular when there is one of each and says nothing was saved when there is nothing`() {
        abrir(
            ReciboImportacao(
                listOf(
                    LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU),
                    LinhaImportacao.TelefoneCompletado("Gustavo Reis", "c-gustavo", "(34) 99402-1177"),
                    LinhaImportacao.Bloqueado("Mãe", jaEstava = false),
                ),
            ),
        )
        mostra("1 cliente novo, 1 telefone completado e 1 bloqueado.")
        fechaHarness()

        abrir(ReciboImportacao(listOf(LinhaImportacao.Pulado("Paulo Freitas", MotivoPulo.CONVERSA_BLOQUEADA))))
        mostra("Nada foi guardado.", "1 contato ficou de fora.", "Paulo Freitas")
        naoMostra("Desfazer esta importação", "Dá para desfazer só até você sair desta tela.")
    }

    @Test
    fun `a contact left out is listed with the reason and counted`() {
        abrir(
            ReciboImportacao(
                listOf(
                    LinhaImportacao.ClienteNovo("Carlos Mendes", "c1", ConversaDoNovo.NAO_ESCREVEU),
                    LinhaImportacao.Pulado("Paulo Freitas", MotivoPulo.CONVERSA_BLOQUEADA),
                    LinhaImportacao.Pulado("Gustavo Reis", MotivoPulo.DOIS_NUMEROS),
                ),
            ),
        )
        mostra(
            "1 cliente novo.", "2 contatos ficaram de fora.",
            "Paulo Freitas", "Conversa bloqueada. Desbloqueie em Clientes antes de marcar como cliente.",
            "Gustavo Reis", "Tem dois números. Complete o telefone à mão.",
        )
    }

    @Test
    fun `a client whose conversation was linked or not says so`() {
        abrir(
            ReciboImportacao(
                listOf(
                    LinhaImportacao.ClienteNovo("Paulo Freitas", "c1", ConversaDoNovo.LIGADA),
                    LinhaImportacao.ClienteNovo("Rafael", "c2", ConversaDoNovo.NAO_LIGADA),
                ),
            ),
        )
        mostra("Conversa ligada", "Conversa não ligada. Abra a conversa em Clientes para ligar.")
        naoMostra("Ainda não escreveu")
    }

    @Test
    fun `a provisional client confirmed from another contact names who wrote on WhatsApp`() {
        val detalhe = "Conversa ligada. No WhatsApp aparece como João."
        abrir(
            ReciboImportacao(
                listOf(
                    LinhaImportacao.ClienteNovo("Amigo João", "c-prov", ConversaDoNovo.LIGADA, conversaNoWhatsApp = "João"),
                    LinhaImportacao.ClienteNovo("Paulo Freitas", "c1", ConversaDoNovo.LIGADA),
                ),
            ),
        )
        mostra("Amigo João", detalhe, "Paulo Freitas", "Conversa ligada")
        assertEquals("só a linha sem outro nome mostra o texto curto à direita", 1, texts().count { it == "Conversa ligada" })
        assertEquals(
            "o leitor de tela lê o nome, o rótulo e de quem era a conversa na mesma linha",
            listOf("Amigo João", "Cliente novo", detalhe),
            nodeWithText("Amigo João").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
    }

    @Test
    fun `the close button, ver clientes and back do what they say`() {
        abrir()
        tocar(nodeWithDescription("Fechar"), "Fechar")
        assertEquals(1, fechou)
        clicar("Ver clientes")
        assertEquals(1, verClientes)
        voltarDaJanelaDeCima()
        assertEquals("o voltar do celular sai da tela (e o desfazer acaba)", 2, fechou)
        assertEquals(0, desfeitos)
    }

    @Test
    fun `blocked row warns in the singular and plural when the number is on another contact who already wrote`() {
        val fraseSingular =
            "Bloqueado. O número também está em João, que já escreveu. Se for a mesma pessoa, bloqueie a conversa dela em Clientes."
        abrir(
            ReciboImportacao(
                listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João"))),
            ),
        )
        mostra("1 bloqueado.", "Amigo João", fraseSingular, "Desfazer esta importação")
        assertEquals(
            "o leitor de tela lê o nome e a frase inteira na mesma linha",
            listOf("Amigo João", fraseSingular),
            nodeWithText("Amigo João").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        confereInteiro(textoSolto(fraseSingular), "aviso de bloqueio no singular")
        fechaHarness()

        val frasePlural =
            "Bloqueado. O número também está em João e João Trabalho, que já escreveram. Se for a mesma pessoa, bloqueie as conversas dela em Clientes."
        abrir(
            ReciboImportacao(
                listOf(LinhaImportacao.Bloqueado("Amigo João", jaEstava = false, outrosQueEscreveram = listOf("João", "João Trabalho"))),
            ),
        )
        mostra("1 bloqueado.", "Amigo João", frasePlural, "Desfazer esta importação")
        assertEquals(
            "o leitor de tela lê o nome e a frase inteira no plural",
            listOf("Amigo João", frasePlural),
            nodeWithText("Amigo João").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        confereInteiro(textoSolto(frasePlural), "aviso de bloqueio no plural")
    }

    // ---- 10b --------------------------------------------------------------------------------------------------------

    @Test
    fun `undo asks first and says who leaves, who is unblocked and who stays`() {
        abrir()

        clicar("Desfazer esta importação")

        assertEquals(1, previsoes)
        mostra("Desfazer a importação?", textoDoDesfazer, "Cancelar", "Desfazer")
        assertEquals("só perguntou: nada foi desfeito", 0, desfeitos)
        capturar("t13-10b-desfazer")

        clicar("Cancelar")
        naoMostra("Desfazer a importação?")
        assertEquals(0, desfeitos)
        mostra("Pronto")
    }

    @Test
    fun `confirming runs the undo once, even with a double tap, and the screen says what was undone`() {
        abrir()
        portao = CompletableDeferred()
        clicar("Desfazer esta importação")
        val desfazer = clickableWithText("Desfazer")
        desfazer.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!.invoke()
        // Um segundo toque no mesmo botão antes de a caixa sumir.
        runCatching { desfazer.config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!.invoke() }
        settle()
        assertEquals("o desfazer rodou uma vez só", 1, desfeitos)
        naoMostra("Desfazer a importação?")
        assertFalse("enquanto desfaz não dá para sair nem tocar de novo", clickableWithText("Ver clientes").isEnabled())

        portao!!.complete(Unit)
        settle()

        mostra("Desfeito", "Ver clientes")
        naoMostra("Desfazer esta importação", "Dá para desfazer só até você sair desta tela.", "Carlos Mendes e Diego Costa saem de Clientes.")
        mostra(
            "Carlos Mendes e Diego Costa saíram de Clientes. Distribuidora Gelo e Mãe voltam a receber resposta do robô. " +
                "Gustavo Reis continua cliente e só perdeu o telefone trazido.",
        )
        assertEquals(1, desfeitos)
    }

    @Test
    fun `a recibo already undone opens showing the undone state`() {
        val recibo = ReciboImportacao(elenco.linhas)
        recibo.desfeito = ResultadoDesfazer.Desfeito(previsaoDoDesenho)
        abrir(recibo)
        mostra("Desfeito", "Ver clientes")
        naoMostra("Desfazer esta importação")
    }

    @Test
    fun `an undo that fails says so and can be tried again`() {
        abrir()
        resposta = ResultadoDesfazer.Falhou
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        mostra("Não deu para desfazer. Nada foi alterado. Tente de novo.", "Desfazer esta importação", "Pronto")
        assertEquals(1, desfeitos)

        resposta = ResultadoDesfazer.Desfeito(previsaoDoDesenho)
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        assertEquals(2, desfeitos)
        mostra("Desfeito")
        naoMostra("Não deu para desfazer. Nada foi alterado. Tente de novo.")
    }

    @Test
    fun `a second undo already running says nothing is wrong and keeps the screen`() {
        abrir()
        resposta = ResultadoDesfazer.EmAndamento
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        mostra("Pronto", "Desfazer esta importação")
        naoMostra("Não deu para desfazer. Nada foi alterado. Tente de novo.")
    }

    @Test
    fun `back with the question open closes only the question, and back while undoing does nothing`() {
        abrir()
        clicar("Desfazer esta importação")
        mostra("Desfazer a importação?")

        voltarDaJanelaDeCima()

        naoMostra("Desfazer a importação?")
        assertEquals("fechou só a pergunta", 0, fechou)
        mostra("Pronto")

        portao = CompletableDeferred()
        clicar("Desfazer esta importação")
        clicar("Desfazer")
        voltarDaJanelaDeCima()
        assertEquals("desfazendo: o voltar não sai da tela", 0, fechou)
        portao!!.complete(Unit)
        settle()
        mostra("Desfeito")
    }

    @Test
    fun `the cancelled question never starts an undo`() {
        abrir()
        clicar("Desfazer esta importação")
        voltarDaJanelaDeCima()
        assertEquals(0, desfeitos)
    }

    // ---- listas grandes e letra grande -----------------------------------------------------------------------------------

    @Test
    fun `a long list is drawn lazily and the buttons stay in reach`() {
        val muitos = (1..300).map { LinhaImportacao.ClienteNovo("Pessoa $it", "c$it", ConversaDoNovo.NAO_ESCREVEU) }
        abrir(ReciboImportacao(muitos))

        mostra("300 clientes novos.", "Pessoa 1", "Ver clientes", "Desfazer esta importação")
        assertTrue("só as linhas da tela são desenhadas", texts().count { it == "Cliente novo" } < 60)
    }

    @Test
    fun `with the biggest letters the buttons are still inside the screen and big enough to touch`() {
        abrir(escala = 2f)
        mostra("Pronto", "Ver clientes", "Desfazer esta importação")
        val tela = roots().first().boundsInRoot
        for (rotulo in listOf("Ver clientes", "Desfazer esta importação")) {
            val botao: SemanticsNode = clickableWithText(rotulo)
            assertTrue("'$rotulo' tem de ter 48 dp de altura: ${botao.heightDp()}", botao.heightDp() >= 47.5f)
            assertTrue("'$rotulo' cabe na largura", botao.boundsInRoot.right <= tela.right + 0.5f && botao.boundsInRoot.left >= -0.5f)
        }
    }

    @Test
    fun `completed phone and skip rows show the client name only when it differs and screen reader reads the same`() {
        val recibo = ReciboImportacao(
            listOf(
                LinhaImportacao.TelefoneCompletado("Bruno", "c-ana", "(34) 99610-3344", nomeCliente = "Ana Souza"),
                LinhaImportacao.TelefoneCompletado("Gustavo Reis", "c-gustavo", "(34) 99402-1177"),
                LinhaImportacao.Pulado("Oficina Sul", MotivoPulo.DOIS_NUMEROS, nomeCliente = "Carla Dias"),
                LinhaImportacao.Pulado("Duda Trabalho", MotivoPulo.MESMO_CLIENTE, nomeCliente = "Duda Rocha"),
                LinhaImportacao.Pulado("Salão Eva", MotivoPulo.TELEFONE_INVALIDO, nomeCliente = "Eva Melo"),
                LinhaImportacao.Pulado("Paulo Freitas", MotivoPulo.DOIS_NUMEROS),
            ),
        )
        abrir(recibo)

        mostra(
            "Bruno", "Telefone completado no cliente Ana Souza",
            "Gustavo Reis", "Telefone completado no cliente",
            "Oficina Sul", "Tem dois números. Complete o telefone do cliente Carla Dias à mão.",
        )
        assertEquals(
            listOf("Bruno", "Telefone completado no cliente Ana Souza"),
            nodeWithText("Telefone completado no cliente Ana Souza").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        assertEquals(
            listOf("Gustavo Reis", "Telefone completado no cliente"),
            nodeWithText("Telefone completado no cliente").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        assertEquals(
            listOf("Oficina Sul", "Tem dois números. Complete o telefone do cliente Carla Dias à mão."),
            nodeWithText("Tem dois números. Complete o telefone do cliente Carla Dias à mão.").config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )

        rolarLista(400f * density)
        mostra(
            "Duda Trabalho", "Outro contato já completou o telefone do cliente Duda Rocha.",
            "Salão Eva", "O telefone não é aceito no cadastro do cliente Eva Melo.",
            "Paulo Freitas", "Tem dois números. Complete o telefone à mão.",
        )
    }

    @Config(sdk = [34], qualifiers = "w320dp-h900dp-xhdpi")
    @Test
    fun `long client name in result rows wraps without cutting words at 2x on a narrow screen`() {
        val nomeComprido = "Ana Carolina Mendonça de Vasconcelos"
        val textoCompletado = "Telefone completado no cliente $nomeComprido"
        val textoPulo = "Tem dois números. Complete o telefone do cliente $nomeComprido à mão."
        val recibo = ReciboImportacao(
            listOf(
                LinhaImportacao.TelefoneCompletado("Bruno", "c-ana", "(34) 99610-3344", nomeCliente = nomeComprido),
                LinhaImportacao.Pulado("Oficina Sul", MotivoPulo.DOIS_NUMEROS, nomeCliente = nomeComprido),
            ),
        )
        abrir(recibo, escala = 2f)

        val tela = roots().first().boundsInRoot
        mostra("Bruno", textoCompletado)
        val noCompletado = textoSolto(textoCompletado)
        confereInteiro(noCompletado, "telefone completado nome comprido em 2x")
        assertTrue(
            "'$textoCompletado' dentro da tela: ${noCompletado.boundsInRoot} em $tela",
            noCompletado.boundsInRoot.left >= tela.left - 0.5f && noCompletado.boundsInRoot.right <= tela.right + 0.5f,
        )
        assertEquals(
            listOf("Bruno", textoCompletado),
            nodeWithText(textoCompletado).config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )

        rolarLista(400f * density)
        mostra("Oficina Sul", textoPulo)
        val noPulo = textoSolto(textoPulo)
        confereInteiro(noPulo, "pulo nome comprido em 2x")
        assertTrue(
            "'$textoPulo' dentro da tela: ${noPulo.boundsInRoot} em $tela",
            noPulo.boundsInRoot.left >= tela.left - 0.5f && noPulo.boundsInRoot.right <= tela.right + 0.5f,
        )
        assertEquals(
            listOf("Oficina Sul", textoPulo),
            nodeWithText(textoPulo).config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
    }

    @Test
    fun `duplicate contact rows render and survive rotation without duplicate LazyColumn keys`() {
        val repetido = ReciboImportacao(
            listOf(
                LinhaImportacao.Bloqueado("Mãe", jaEstava = false),
                LinhaImportacao.Bloqueado("Mãe", jaEstava = false),
                LinhaImportacao.Pulado("Loja X", MotivoPulo.DOIS_NUMEROS),
                LinhaImportacao.Pulado("Loja X", MotivoPulo.DOIS_NUMEROS),
                LinhaImportacao.ClienteNovo("Ana", "c1", ConversaDoNovo.NAO_ESCREVEU),
                LinhaImportacao.ClienteNovo("Ana", "c1", ConversaDoNovo.NAO_ESCREVEU),
            ),
        )
        abrir(repetido)

        mostra("Mãe", "Loja X", "Ana")
        assertEquals(2, texts().count { it == "Mãe" })
        assertEquals(2, texts().count { it == "Loja X" })
        assertEquals(2, texts().count { it == "Ana" })

        girar()
        mostra("Mãe", "Loja X", "Ana")
        assertEquals(2, texts().count { it == "Mãe" })
        assertEquals(2, texts().count { it == "Loja X" })
        assertEquals(2, texts().count { it == "Ana" })
    }
}
