package com.barberflow.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import com.barberflow.app.clientesconversas.ClienteDetalheSheet
import com.barberflow.app.clientesconversas.ClienteEditarSheet
import com.barberflow.app.clientesconversas.PodeRemover
import com.barberflow.app.clientesconversas.candidatosDeCliente
import com.barberflow.app.clientesconversas.podeRemoverDe
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * As folhas da tela Clientes com a letra grande (telas 12 e 12b do desenho: 1,3x e 2x) e as fotos para comparar com os PNGs.
 * Gráficos NATIVOS porque o que se mede aqui é o texto de verdade: o modo antigo mede ~1 px por letra e nunca quebraria.
 * As fotos só saem com `BF_CAPTURAS` apontando uma pasta; sem ela esses testes de foto pulam (não pesam no CI).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClienteSheetsLetraGrandeTest : ClientesSheetHarness() {
    private var aberta by mutableStateOf(true)

    private val bruno = cliente("Bruno Lima", "(34) 99702-3344")
    private val andre = cliente("André Souza", "(34) 99811-2020")
    private val felipe = cliente("Felipe Ramos", "(34) 99540-1188")
    private val rodrigo = cliente("Rodrigo Alves", "(34) 99258-6610")
    private val marcos = cliente("Marcos Silva", "(34) 99633-1290")
    private val gustavo = cliente("Gustavo Reis", source = "whatsapp")
    private val diego = cliente("Diego Costa", "(34) 99654-7788", source = encodeOrigem(OrigemCliente.Contatos("Diego Costa")))

    private fun abrirDetalhe(nome: String, escala: Float? = null, roboLigado: Boolean = true, gancho: Boolean = false) {
        aberta = true
        val detalhe = detalheDe(nome, roboLigado)
        val candidatos = candidatosDeCliente(clientesNoBanco, conversasNoBanco)
        mostrar(fontScale = escala) {
            if (aberta) {
                ClienteDetalheSheet(
                    detalhe = detalhe, candidatos = candidatos, acoes = acoes, bindings = bindings, host = hostAgora(),
                    onFechar = { aberta = false }, onEditar = {}, onBloqueou = { _, _ -> },
                    onBloquearAntes = if (gancho) { _, _ -> } else null,
                )
            }
        }
    }

    private fun abrirEditar(cliente: ClientEntity?, escala: Float? = null, nomeNoWhatsApp: String? = null) {
        aberta = true
        val regra = cliente?.let { podeRemoverDe(it.id, horariosNoBanco, agora) } ?: PodeRemover.Pode
        val todos = clientesNoBanco.toList()
        mostrar(fontScale = escala) {
            if (aberta) {
                ClienteEditarSheet(
                    cliente = cliente, clientes = todos, nomeNoWhatsApp = nomeNoWhatsApp, conversasDoCliente = emptyList(), remocao = regra, zone = zone, db = db,
                    acoes = acoes, host = hostAgora(), onFechar = { aberta = false }, onUsarCliente = {},
                )
            }
        }
    }

    private fun comFoto() = assumeTrue("sem BF_CAPTURAS não há foto", !System.getenv("BF_CAPTURAS").isNullOrBlank())

    // ---- Medidas ------------------------------------------------------------------------------------------------------------

    private fun layoutDe(no: SemanticsNode): TextLayoutResult? {
        val resultados = mutableListOf<TextLayoutResult>()
        val acao = no.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return null
        acao.invoke(resultados)
        return resultados.firstOrNull()
    }

    /** As palavras que uma quebra de linha partiu no meio: o fim de uma linha cai entre duas letras, sem espaço nem hífen. */
    private fun palavrasCortadas(layout: TextLayoutResult, texto: String): List<String> {
        val cortadas = mutableListOf<String>()
        for (linha in 0 until layout.lineCount - 1) {
            val fim = layout.getLineEnd(linha)
            if (fim in 1 until texto.length && texto[fim - 1].isLetterOrDigit() && texto[fim].isLetterOrDigit()) {
                val comeco = texto.lastIndexOf(' ', fim - 1) + 1
                val termino = texto.indexOf(' ', fim).let { if (it < 0) texto.length else it }
                cortadas += texto.substring(comeco, termino)
            }
        }
        return cortadas
    }

    /** Todo texto da tela: nenhuma linha cortada nem palavra partida no meio. */
    private fun confereTextos(onde: String) {
        var conferidos = 0
        for (no in allNodes()) {
            val texto = no.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: continue
            val layout = layoutDe(no) ?: continue
            conferidos++
            val larguraDaMaiorLinha = (0 until layout.lineCount).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
            val reticencias = (0 until layout.lineCount).any { layout.isLineEllipsized(it) }
            assertTrue(
                "$onde: '$texto' foi cortado (altura=${layout.didOverflowHeight} reticencias=$reticencias " +
                    "caixa=${layout.size} maiorLinha=$larguraDaMaiorLinha linhas=${layout.lineCount})",
                !layout.didOverflowHeight && !reticencias && larguraDaMaiorLinha <= layout.size.width + 1f,
            )
            assertEquals("$onde: palavra partida em '$texto'", emptyList<String>(), palavrasCortadas(layout, texto))
        }
        assertTrue("$onde: poucos textos medidos ($conferidos)", conferidos >= 3)
    }

    /** Todo botão da tela alcança 48dp com o dedo. */
    private fun confereToque(onde: String) {
        for (no in allNodes()) {
            if (!no.config.contains(SemanticsActions.OnClick)) continue
            val nome = no.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: continue
            assertTrue("$onde: '$nome' tem ${no.heightDp()}dp de altura", no.heightDp() >= 47.5f)
        }
    }

    private fun brunoComVoce() {
        semear(
            listOf(bruno),
            listOf(conversa("b1", "Bruno Lima", bruno, paused = true, pausedAt = at("08:58"))),
            horarios = listOf(horaDe(bruno.id, "10:00", "2026-12-03")),
        )
    }

    @Test
    fun `detail at 2x cuts no word and keeps every button at 48dp`() {
        brunoComVoce()
        abrirDetalhe("Bruno Lima", escala = 2f)
        mostra("Devolver ao robô", "Bloquear", "Editar")
        confereTextos("detalhe 2x")
        confereToque("detalhe 2x")
        capturar("t6-04-detalhe-com-voce-2x")
    }

    @Test
    fun `detail at 1_3x cuts no word and keeps every button at 48dp`() {
        brunoComVoce()
        abrirDetalhe("Bruno Lima", escala = 1.3f)
        confereTextos("detalhe 1,3x")
        confereToque("detalhe 1,3x")
        capturar("t6-04-detalhe-com-voce-1-3x")
    }

    @Test
    fun `two conversations and corrigir at 2x cut no word`() {
        semear(listOf(marcos), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrirDetalhe("Marcos Silva", escala = 2f)
        confereTextos("duas conversas 2x")
        confereToque("duas conversas 2x")
        tocar(nodeWithDescription("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        mostra("Corrigir conversa")
        confereTextos("corrigir 2x")
        confereToque("corrigir 2x")
        capturar("t6-06b-corrigir-2x")
    }

    @Test
    fun `edit sheet at 2x cuts no word and keeps every button at 48dp`() {
        semear(listOf(gustavo))
        abrirEditar(gustavo, escala = 2f, nomeNoWhatsApp = "Gustavo Reis")
        confereTextos("editar 2x")
        confereToque("editar 2x")
        capturar("t6-04g-editar-2x")
    }

    @Test
    fun `picker of clients at 2x keeps confirmar reachable`() {
        semear(listOf(marcos, andre, bruno), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrirDetalhe("Marcos Silva", escala = 2f)
        tocar(nodeWithDescription("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        clicar("É outro cliente")
        mostra("Confirmar", "André Souza")
        confereToque("lista 2x")
        capturar("t6-06b-escolher-2x")
    }

    @Test
    fun `confirmation pills at 2x stack under each other cut no word and keep 48dp`() {
        brunoComVoce()
        abrirDetalhe("Bruno Lima", escala = 2f)
        clicar("Bloquear")
        mostra("Bloquear Bruno Lima?", "Cancelar")
        confereTextos("confirmação 2x")
        confereToque("confirmação 2x")
        val cancelar = clickableWithText("Cancelar")
        val bloquear = clickableWithText("Bloquear")
        assertTrue(
            "em 2x os botões ficam um embaixo do outro: cancelar termina em ${cancelar.boundsInRoot.bottom}, bloquear começa em ${bloquear.boundsInRoot.top}",
            bloquear.boundsInRoot.top >= cancelar.boundsInRoot.bottom - 1f,
        )
        capturar("t6p-05-confirmar-bloquear-2x")
    }

    // ---- As fotos do desenho (só com BF_CAPTURAS) ------------------------------------------------------------------------------

    @Test
    fun `foto 04 com voce`() {
        comFoto()
        brunoComVoce()
        abrirDetalhe("Bruno Lima")
        capturar("t6-04-detalhe-com-voce")
    }

    @Test
    fun `foto 04b robo responde`() {
        comFoto()
        semear(listOf(andre), listOf(conversa("a1", "André Souza", andre)), horarios = listOf(horaDe(andre.id, "10:00", "2026-11-28")))
        abrirDetalhe("André Souza")
        capturar("t6-04b-detalhe-robo-responde")
    }

    @Test
    fun `foto 04c ainda nao escreveu`() {
        comFoto()
        semear(listOf(diego))
        abrirDetalhe("Diego Costa", gancho = true)
        capturar("t6-04c-detalhe-ainda-nao-escreveu")
    }

    @Test
    fun `foto 04d bloqueado`() {
        comFoto()
        semear(listOf(rodrigo), listOf(conversa("d1", "Rodrigo Alves", rodrigo, paused = true, blocked = true)), horarios = listOf(horaDe(rodrigo.id, "10:00", "2026-10-14")))
        abrirDetalhe("Rodrigo Alves")
        capturar("t6-04d-detalhe-bloqueado")
    }

    @Test
    fun `foto 04e robo desligado`() {
        comFoto()
        semear(listOf(andre), listOf(conversa("a1", "André Souza", andre)), horarios = listOf(horaDe(andre.id, "10:00", "2026-11-28")))
        abrirDetalhe("André Souza", roboLigado = false)
        capturar("t6-04e-detalhe-robo-desligado")
    }

    @Test
    fun `foto 04f pediu o barbeiro`() {
        comFoto()
        val c = conversa("f1", "Felipe Ramos", felipe, lastSeenAt = at("09:06"))
        semear(
            listOf(felipe), listOf(c),
            sessoes = listOf(ConversationSessionEntity(c.conversationId, felipe.id, "HUMAN", null, null, null, null, false, at("09:06"), "k")),
            horarios = listOf(horaDe(felipe.id, "10:00", "2026-11-21")),
        )
        abrirDetalhe("Felipe Ramos")
        capturar("t6-04f-detalhe-pediu-barbeiro")
    }

    @Test
    fun `foto 05 confirmar bloquear`() {
        comFoto()
        brunoComVoce()
        abrirDetalhe("Bruno Lima")
        clicar("Bloquear")
        capturar("t6-05-confirmar-bloquear")
    }

    @Test
    fun `foto 06 nao cadastrado e 06c com voce`() {
        comFoto()
        semear(emptyList(), listOf(conversa("e1", "+55 34 99877-1203", null, lastSeenAt = at("09:05"))))
        abrirDetalhe("+55 34 99877-1203")
        capturar("t6-06-detalhe-nao-cadastrado")
    }

    @Test
    fun `foto 06c nao cliente com voce`() {
        comFoto()
        semear(emptyList(), listOf(conversa("t1", "Thiago", null, paused = true, pausedAt = at("08:40"), lastSeenAt = at("08:40"))))
        abrirDetalhe("Thiago")
        capturar("t6-06c-detalhe-com-voce-nao-cliente")
    }

    @Test
    fun `foto 06a duas conversas`() {
        comFoto()
        semear(
            listOf(marcos),
            listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)),
            horarios = listOf(horaDe(marcos.id, "10:00", "2026-11-30")),
        )
        abrirDetalhe("Marcos Silva")
        capturar("t6-06a-detalhe-duas-conversas")
    }

    @Test
    fun `foto 06b corrigir`() {
        comFoto()
        semear(listOf(marcos), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrirDetalhe("Marcos Silva")
        tocar(nodeWithDescription("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        capturar("t6-06b-corrigir-conversa")
    }

    @Test
    fun `foto 04g editar e remover`() {
        comFoto()
        semear(listOf(gustavo))
        abrirEditar(gustavo, nomeNoWhatsApp = "Gustavo Reis")
        capturar("t6-04g-editar-remover-cliente")
    }

    @Test
    fun `foto 04h confirmar remover`() {
        comFoto()
        semear(listOf(gustavo))
        abrirEditar(gustavo)
        clicar("Remover cliente")
        capturar("t6-04h-confirmar-remover")
    }

    @Test
    fun `foto 04i remover recusado`() {
        comFoto()
        semear(listOf(bruno), horarios = listOf(horaDe(bruno.id, "10:00", "2026-12-03")))
        abrirEditar(bruno, nomeNoWhatsApp = "Bruno Lima")
        capturar("t6-04i-remover-recusado")
    }

    @Test
    fun `foto bloqueado com duas conversas`() {
        comFoto()
        val b1 = conversa("d1", "Rodrigo Alves", rodrigo, paused = true, blocked = true)
        val b2 = conversa("d2", "Rodrigo", rodrigo, paused = true, blocked = true)
        semear(listOf(rodrigo), listOf(b1, b2), horarios = listOf(horaDe(rodrigo.id, "10:00", "2026-10-14")))
        abrirDetalhe("Rodrigo Alves")
        capturar("t6p-04d-bloqueado-duas-conversas")
    }

    @Test
    fun `foto desbloquear de quem tem conversa ativa pede confirmacao`() {
        comFoto()
        semear(
            listOf(marcos),
            listOf(conversa("m1", "Marcos Silva", marcos), conversa("m2", "Marcos", marcos, paused = true, blocked = true)),
            horarios = listOf(horaDe(marcos.id, "10:00", "2026-11-30")),
        )
        abrirDetalhe("Marcos Silva")
        capturar("t6p-desbloquear-mista-detalhe")
        clicar("Desbloquear")
        capturar("t6p-desbloquear-mista-confirmacao")
    }

    @Test
    fun `foto confirmar separar`() {
        comFoto()
        semear(listOf(marcos), listOf(conversa("m1", "Marcos", marcos, paused = true), conversa("m2", "Marcos Silva", marcos, paused = true)))
        abrirDetalhe("Marcos Silva")
        tocar(nodeWithDescription("Corrigir conversa Marcos"), "Corrigir conversa Marcos")
        clicar("Separar de Marcos Silva")
        capturar("t6p-06b-confirmar-separar")
    }
}
