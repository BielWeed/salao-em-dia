package com.barberflow.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.clientesconversas.candidatosDeCliente
import kotlinx.coroutines.runBlocking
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
 * Regressões de tela pequena/paisagem e letra grande (1,3x e 2,0x) nas folhas e diálogos de Clientes:
 * - Item 1: `EscolherClienteConteudo` ("É um cliente que já tenho" / "É outro cliente") não esmaga "Confirmar",
 *   "Voltar" nem a mensagem de erro quando há vários clientes.
 * - Item 3: `ConfirmacaoPilula` e `ConfirmarDesligarDialogo` rolam quando não cabem na janela, mantendo os botões
 *   alcançáveis e clicáveis.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
class ClientesFolhasTelaPequenaTest : ClientesSheetHarness() {
    private var aberta by mutableStateOf(true)

    private val elencoOito = listOf(
        cliente("Adriano Costa", "(34) 99101-1101"),
        cliente("Bruno Lima", "(34) 99102-1102"),
        cliente("Carlos Mendes", "(34) 99103-1103"),
        cliente("Diego Rocha", "(34) 99104-1104"),
        cliente("Eduardo Alves", "(34) 99105-1105"),
        cliente("Fábio Neves", "(34) 99106-1106"),
        cliente("Gustavo Reis", "(34) 99107-1107"),
        cliente("Henrique Dias", "(34) 99108-1108"),
    )

    private fun abrirDetalhe(nome: String, escala: Float? = null) {
        aberta = true
        val detalhe = detalheDe(nome, roboLigado = true)
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar(fontScale = escala) {
            if (aberta) {
                ClienteDetalheSheet(
                    detalhe = detalhe,
                    candidatos = candidatos,
                    acoes = acoes,
                    bindings = bindings,
                    host = hostAgora(),
                    onFechar = { aberta = false },
                    onEditar = {},
                    onBloqueou = { _, _ -> },
                )
            }
        }
    }

    private fun janelaDeCima(): SemanticsNode = roots().last()

    private fun rolavelNaJanelaDeCima(): SemanticsNode? =
        janelaDeCima().walk().firstOrNull {
            it.config.contains(SemanticsActions.ScrollBy) && it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
        }

    private fun rolarJanelaDeCimaAteOFim() {
        repeat(6) {
            val rolavel = rolavelNaJanelaDeCima() ?: return
            val eixo = rolavel.config[SemanticsProperties.VerticalScrollAxisRange]
            val falta = eixo.maxValue() - eixo.value()
            if (falta <= 1f) return
            rolavel.config[SemanticsActions.ScrollBy].action!!.invoke(0f, falta)
            settle()
        }
    }

    private fun botaoNaJanelaDeCima(texto: String): SemanticsNode =
        janelaDeCima().walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.walk().any { f -> f.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == texto } }
        } ?: error("nenhum botão '$texto' na janela de cima; textos: ${texts()}")

    private fun botaoDescricaoNaJanelaDeCima(descricao: String): SemanticsNode =
        janelaDeCima().walk().firstOrNull { no ->
            no.config.contains(SemanticsActions.OnClick) &&
                no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(descricao)
        } ?: error("nenhum botão '$descricao' na janela de cima; descrições: ${descriptions()}")

    private fun confereBotaoInteiroNaJanelaDeCima(rotulo: String): SemanticsNode {
        val janela = janelaDeCima().boundsInRoot
        val botao = botaoNaJanelaDeCima(rotulo)
        val b = botao.boundsInRoot
        assertTrue(
            "'$rotulo' precisa ter ao menos 48 dp de altura visível (veio ${b.height / density} dp; bounds=$b em $janela)",
            b.height >= 47.5f * density && b.width > 0f,
        )
        assertTrue(
            "'$rotulo' precisa ficar inteiro dentro da janela ($janela); bounds=$b",
            b.top >= janela.top - 0.5f &&
                b.bottom <= janela.bottom + 0.5f &&
                b.left >= janela.left - 0.5f &&
                b.right <= janela.right + 0.5f,
        )
        return botao
    }

    // ---- Item 1: EscolherClienteConteudo ----------------------------------------------------------------------------

    @Test
    fun `escolher cliente em paisagem com oito clientes mantem Confirmar e Voltar inteiros e grava escolha`() {
        val estranho = conversa("e1", "+55 34 99877-1203", null, lastSeenAt = at("09:05"))
        semear(elencoOito, listOf(estranho))
        abrirDetalhe("+55 34 99877-1203")

        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("É um cliente que já tenho"), "É um cliente que já tenho")

        val confirmar = confereBotaoInteiroNaJanelaDeCima("Confirmar")
        confereBotaoInteiroNaJanelaDeCima("Voltar")
        assertFalse("Confirmar começa desligado antes de escolher um cliente", confirmar.isEnabled())

        tocar(botaoNaJanelaDeCima("Adriano Costa"), "Adriano Costa")
        val confirmarLigado = confereBotaoInteiroNaJanelaDeCima("Confirmar")
        assertTrue("Confirmar liga depois de escolher um cliente", confirmarLigado.isEnabled())
        tocar(confirmarLigado, "Confirmar")

        esperar("a conversa foi ligada ao Adriano") { binding(estranho.conversationId)?.clientId == elencoOito.first().id }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `escolher cliente em paisagem mantem mensagem de erro e botoes inteiros quando a troca falha`() {
        val estranho = conversa("e2", "+55 34 99877-4404", null, lastSeenAt = at("09:05"))
        semear(elencoOito, listOf(estranho))
        abrirDetalhe("+55 34 99877-4404")

        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("É um cliente que já tenho"), "É um cliente que já tenho")
        tocar(botaoNaJanelaDeCima("Adriano Costa"), "Adriano Costa")

        // A conversa some antes do toque em Confirmar: o erro precisa aparecer junto dos botões na folha.
        runBlocking { db.clientesDao().deleteMessagingBinding(estranho.conversationId) }
        tocar(confereBotaoInteiroNaJanelaDeCima("Confirmar"), "Confirmar")

        esperar("o motivo da falha aparece na folha") { texts().contains("Não foi possível trocar o cliente. Tente de novo.") }
        val janela = janelaDeCima().boundsInRoot
        val erroNode = janelaDeCima().walk().first {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Não foi possível trocar o cliente. Tente de novo." }
        }
        assertTrue(
            "mensagem de erro visível dentro da janela ($janela); bounds=${erroNode.boundsInRoot}",
            erroNode.boundsInRoot.height > 0f && erroNode.boundsInRoot.bottom <= janela.bottom + 0.5f,
        )
        confereBotaoInteiroNaJanelaDeCima("Confirmar")
        val voltar = confereBotaoInteiroNaJanelaDeCima("Voltar")
        tocar(voltar, "Voltar")
        mostra("É um cliente que já tenho")
    }

    @Test
    fun `escolher outro cliente em paisagem a 1_3x mantem Confirmar e Voltar inteiros e troca cliente`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val convA = conversa("m1", "Marcos", marcos, paused = true)
        val convB = conversa("m2", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos) + elencoOito, listOf(convA, convB))
        abrirDetalhe("Marcos Silva", escala = 1.3f)

        rolarJanelaDeCimaAteOFim()
        tocar(botaoDescricaoNaJanelaDeCima("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        tocar(botaoNaJanelaDeCima("É outro cliente"), "É outro cliente")

        confereBotaoInteiroNaJanelaDeCima("Confirmar")
        confereBotaoInteiroNaJanelaDeCima("Voltar")

        tocar(botaoNaJanelaDeCima("Adriano Costa"), "Adriano Costa")
        tocar(confereBotaoInteiroNaJanelaDeCima("Confirmar"), "Confirmar")

        esperar("a conversa foi para o Adriano") { binding(convA.conversationId)?.clientId == elencoOito.first().id }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    fun `escolher outro cliente em tela estreita a 2_0x mantem Confirmar e Voltar inteiros e troca cliente`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val convA = conversa("m3", "Marcos", marcos, paused = true)
        val convB = conversa("m4", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos) + elencoOito, listOf(convA, convB))
        abrirDetalhe("Marcos Silva", escala = 2.0f)

        rolarJanelaDeCimaAteOFim()
        tocar(botaoDescricaoNaJanelaDeCima("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("É outro cliente"), "É outro cliente")

        confereBotaoInteiroNaJanelaDeCima("Confirmar")
        confereBotaoInteiroNaJanelaDeCima("Voltar")

        tocar(botaoNaJanelaDeCima("Adriano Costa"), "Adriano Costa")
        tocar(confereBotaoInteiroNaJanelaDeCima("Confirmar"), "Confirmar")

        esperar("a conversa foi para o Adriano") { binding(convA.conversationId)?.clientId == elencoOito.first().id }
        esperar("a folha fechou") { !aberta }
    }

    @Test
    fun `escolher cliente em paisagem a 2_0x com erro rola ate erro, Confirmar e Voltar`() {
        val estranho = conversa("e3", "+55 34 99877-5505", null, lastSeenAt = at("09:05"))
        semear(elencoOito, listOf(estranho))
        abrirDetalhe("+55 34 99877-5505", escala = 2.0f)

        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("É um cliente que já tenho"), "É um cliente que já tenho")

        assertNotNull("em paisagem 2x a folha de escolha precisa ter rolagem vertical", rolavelNaJanelaDeCima())
        tocar(botaoNaJanelaDeCima("Adriano Costa"), "Adriano Costa")

        runBlocking { db.clientesDao().deleteMessagingBinding(estranho.conversationId) }
        rolarJanelaDeCimaAteOFim()
        tocar(confereBotaoInteiroNaJanelaDeCima("Confirmar"), "Confirmar")

        esperar("o motivo da falha aparece na folha") { texts().contains("Não foi possível trocar o cliente. Tente de novo.") }
        rolarJanelaDeCimaAteOFim()
        val janela = janelaDeCima().boundsInRoot
        val erroNode = janelaDeCima().walk().first {
            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == "Não foi possível trocar o cliente. Tente de novo." }
        }
        assertTrue(
            "mensagem de erro visível dentro da janela ($janela); bounds=${erroNode.boundsInRoot}",
            erroNode.boundsInRoot.height > 0f &&
                erroNode.boundsInRoot.top >= janela.top - 0.5f &&
                erroNode.boundsInRoot.bottom <= janela.bottom + 0.5f,
        )
        confereBotaoInteiroNaJanelaDeCima("Confirmar")
        val voltar = confereBotaoInteiroNaJanelaDeCima("Voltar")
        tocar(voltar, "Voltar")
        mostra("É um cliente que já tenho")
    }

    // ---- Item 3: ConfirmacaoPilula e ConfirmarDesligarDialogo -------------------------------------------------------

    @Test
    fun `confirmacao de separar em paisagem a 1_3x com nome longo rola ate os botoes e clique separa`() {
        val nomeLongo = "Guilherme Augusto Ferreira de Vasconcelos"
        val clienteLongo = cliente(nomeLongo, "(34) 99633-2200")
        val convA = conversa("s1", "Guilherme Trabalho", clienteLongo, paused = true)
        val convB = conversa("s2", nomeLongo, clienteLongo, paused = true)
        semear(listOf(clienteLongo), listOf(convA, convB))
        abrirDetalhe(nomeLongo, escala = 1.3f)

        rolarJanelaDeCimaAteOFim()
        tocar(botaoDescricaoNaJanelaDeCima("Corrigir conversa Guilherme Trabalho"), "Corrigir conversa Guilherme Trabalho")
        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("Separar de $nomeLongo"), "Separar de $nomeLongo")

        assertNotNull("o diálogo de confirmação precisa ter rolagem vertical", rolavelNaJanelaDeCima())
        rolarJanelaDeCimaAteOFim()
        confereBotaoInteiroNaJanelaDeCima("Cancelar")
        val separar = confereBotaoInteiroNaJanelaDeCima("Separar")
        tocar(separar, "Separar")

        esperar("a conversa foi separada") { binding(convA.conversationId)?.clientId == null }
        assertNull(binding(convA.conversationId)?.clientId)
    }

    @Test
    fun `confirmacao de separar em paisagem a 2_0x rola ate os botoes e clique separa`() {
        val marcos = cliente("Marcos Silva", "(34) 99633-1290")
        val convA = conversa("s3", "Marcos", marcos, paused = true)
        val convB = conversa("s4", "Marcos Silva", marcos, paused = true)
        semear(listOf(marcos), listOf(convA, convB))
        abrirDetalhe("Marcos Silva", escala = 2.0f)

        rolarJanelaDeCimaAteOFim()
        tocar(botaoDescricaoNaJanelaDeCima("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("Separar de Marcos Silva"), "Separar de Marcos Silva")

        assertNotNull("ConfirmacaoPilula precisa rolar em paisagem com letra 2x", rolavelNaJanelaDeCima())
        rolarJanelaDeCimaAteOFim()
        confereBotaoInteiroNaJanelaDeCima("Cancelar")
        val separar = confereBotaoInteiroNaJanelaDeCima("Separar")
        tocar(separar, "Separar")

        esperar("a conversa foi separada") { binding(convA.conversationId)?.clientId == null }
        assertEquals(marcos.id, binding(convB.conversationId)?.clientId)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h568dp-xhdpi")
    fun `confirmacao de bloquear com nome comprido em tela estreita a 2_0x rola ate os botoes e clique bloqueia`() {
        val nomeComprido = "Henrique Augusto Ferreira de Vasconcelos Oliveira Nascimento da Conceição e Albuquerque Júnior"
        val clienteComprido = cliente(nomeComprido, "(34) 99555-8800")
        val conv = conversa("b1", nomeComprido, clienteComprido, paused = true, pausedAt = at("08:58"))
        semear(listOf(clienteComprido), listOf(conv))
        abrirDetalhe(nomeComprido, escala = 2.0f)

        rolarJanelaDeCimaAteOFim()
        tocar(botaoNaJanelaDeCima("Bloquear"), "Bloquear")

        assertNotNull("ConfirmacaoPilula precisa rolar quando o nome é comprido em 2x", rolavelNaJanelaDeCima())
        rolarJanelaDeCimaAteOFim()
        confereBotaoInteiroNaJanelaDeCima("Cancelar")
        val bloquear = confereBotaoInteiroNaJanelaDeCima("Bloquear")
        tocar(bloquear, "Bloquear")

        esperar("a conversa foi bloqueada") { binding(conv.conversationId)?.blocked == true }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w568dp-h320dp-land-xhdpi")
    fun `confirmacao de desligar robo para todos em paisagem a 2_0x rola ate os botoes e clique desliga`() {
        var desligou = 0
        mostrar(fontScale = 2.0f) {
            RoboGeralCard(
                estado = RoboGeralEstado.Ligado(atendendoAgora = 3),
                onLigar = {},
                onDesligar = { desligou++ },
                onResolver = {},
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
        val chave = allNodes().first { it.config.contains(SemanticsProperties.ToggleableState) }
        tocar(chave, "chave")
        mostra("Desligar o robô para todos?")

        assertNotNull("ConfirmarDesligarDialogo precisa ter rolagem vertical em paisagem 2x", rolavelNaJanelaDeCima())
        rolarJanelaDeCimaAteOFim()
        confereBotaoInteiroNaJanelaDeCima("Cancelar")
        val desligar = confereBotaoInteiroNaJanelaDeCima("Desligar")
        tocar(desligar, "Desligar")

        assertEquals(1, desligou)
        naoMostra("Desligar o robô para todos?")
    }
}
