package com.barberflow.app.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.RoboGeralCard
import com.barberflow.app.clientesconversas.RoboGeralEstado
import com.barberflow.app.clientesconversas.roboGeralEstado
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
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
 * O robô geral no topo de Clientes (telas 01, 01b, 01c, 01d e a confirmação 05b): a mesma chave da Instalação, agora com
 * confirmação para desligar. A peça é "burra": recebe o estado pronto e devolve o toque; quem escreve é o T4 (RobotToggle).
 */
// Gráficos NATIVOS: no modo antigo o Robolectric mede o texto com ~1 px por letra e a frase nunca quebraria.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class RoboGeralCardTest : ClientesHarness() {
    private var ligou = 0
    private var desligou = 0
    private val resolveu = mutableListOf<Destination>()

    private fun carta(estado: RoboGeralEstado, busy: Boolean = false) = mostrar {
        RoboGeralCard(
            estado = estado,
            busy = busy,
            onLigar = { ligou++ },
            onDesligar = { desligou++ },
            onResolver = { resolveu += it },
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }

    private fun cartaEm(escala: Float, estado: RoboGeralEstado) = mostrar(fontScale = escala) {
        RoboGeralCard(
            estado = estado,
            busy = false,
            onLigar = { ligou++ },
            onDesligar = { desligou++ },
            onResolver = { resolveu += it },
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }

    private fun chave() = allNodes().firstOrNull { it.config.contains(SemanticsProperties.ToggleableState) }
        ?: error("a chave não está na tela; tem: ${texts()}")

    private fun layoutDo(texto: String): TextLayoutResult {
        val resultados = mutableListOf<TextLayoutResult>()
        val acao = nodeWithText(texto).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: error("sem layout de '$texto'")
        acao.invoke(resultados)
        return resultados.first()
    }

    @Test
    fun `on shows robo ligado atendendo 5 agora with switch on`() {
        carta(RoboGeralEstado.Ligado(atendendoAgora = 5))
        mostra("Robô ligado · atendendo 5 agora")
        naoMostra("Resolver", "Desligar o robô")
        val chave = chave()
        assertEquals(ToggleableState.On, chave.config[SemanticsProperties.ToggleableState])
        assertEquals(Role.Switch, chave.role())
        assertTrue(chave.isEnabled())
        capturar("t5a-01-ligado")
    }

    @Test
    fun `on with nobody being attended says only robo ligado`() {
        carta(RoboGeralEstado.Ligado(atendendoAgora = 0))
        mostra("Robô ligado")
        naoMostra("Robô ligado · atendendo 0 agora")
    }

    @Test
    fun `off shows robo desligado para todos and turning on needs no confirmation`() {
        carta(RoboGeralEstado.Desligado)
        mostra("Robô desligado para todos")
        capturar("t5a-01b-desligado")
        assertEquals(ToggleableState.Off, chave().config[SemanticsProperties.ToggleableState])
        tocar(chave(), "chave")
        assertEquals(1, ligou)
        assertEquals(0, desligou)
        naoMostra("Desligar o robô para todos?")
    }

    @Test
    fun `missing step shows reason resolver and desligar link`() {
        val motivo = "Falta liberar as notificações no passo a passo."
        carta(RoboGeralEstado.FaltaPasso(motivo, Destination.RoboGuia, podeDesligar = true))
        mostra(motivo, "Resolver", "Desligar o robô")
        capturar("t5a-01c-falta-passo")
        clicar("Resolver")
        assertEquals(listOf<Destination>(Destination.RoboGuia), resolveu)
        assertEquals(0, desligou)
    }

    @Test
    fun `missing step without a place to fix shows no resolver and without force pause shows no link`() {
        carta(RoboGeralEstado.FaltaPasso(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, resolver = null, podeDesligar = false))
        mostra(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
        naoMostra("Resolver", "Desligar o robô")
    }

    @Test
    fun `checking shows conferindo with switch disabled`() {
        carta(RoboGeralEstado.Conferindo)
        mostra("Conferindo…")
        capturar("t5a-01d-conferindo")
        assertEquals(false, chave().isEnabled())
        assertEquals(ToggleableState.Off, chave().config[SemanticsProperties.ToggleableState])
        assertEquals(0, ligou)
    }

    @Test
    fun `busy keeps the switch from being touched`() {
        carta(RoboGeralEstado.Ligado(2), busy = true)
        assertEquals(false, chave().isEnabled())
    }

    @Test
    fun `turning off asks desligar o robo para todos first`() {
        carta(RoboGeralEstado.Ligado(atendendoAgora = 5))
        tocar(chave(), "chave")
        mostra(
            "Desligar o robô para todos?",
            "Ninguém recebe resposta do robô até você ligar de novo. Para parar só uma pessoa, toque nela na lista.",
            "Cancelar",
            "Desligar",
        )
        assertEquals("só pergunta, ainda não desligou", 0, desligou)
        capturar("t5a-05b-confirmar")
        clicar("Desligar")
        assertEquals(1, desligou)
        naoMostra("Desligar o robô para todos?")
    }

    @Test
    fun `cancel in the confirmation keeps the robot on`() {
        carta(RoboGeralEstado.Ligado(atendendoAgora = 5))
        tocar(chave(), "chave")
        clicar("Cancelar")
        assertEquals(0, desligou)
        naoMostra("Desligar o robô para todos?")
        assertEquals(ToggleableState.On, chave().config[SemanticsProperties.ToggleableState])
    }

    @Test
    fun `the desligar link asks the same question and only then turns off`() {
        carta(RoboGeralEstado.FaltaPasso("Falta ativar este aparelho na Instalação.", null, podeDesligar = true))
        clicar("Desligar o robô")
        mostra("Desligar o robô para todos?")
        assertEquals(0, desligou)
        clicar("Desligar")
        assertEquals(1, desligou)
    }

    @Test
    fun `switch and resolver and link keep 48dp touch`() {
        carta(RoboGeralEstado.FaltaPasso("Falta ativar este aparelho na Instalação.", Destination.InstalacaoItem(InstallItem.ATIVACAO), podeDesligar = true))
        val resolver = clickableWithText("Resolver")
        val link = clickableWithText("Desligar o robô")
        for ((nome, no) in listOf("Resolver" to resolver, "Desligar o robô" to link)) {
            assertTrue("$nome precisa de 48dp de altura; veio ${no.heightDp()}", no.heightDp() >= 48f)
            assertTrue("$nome precisa de 48dp de largura; veio ${no.widthDp()}", no.widthDp() >= 48f)
        }
    }

    @Test
    fun `switch exposes a useful description`() {
        carta(RoboGeralEstado.Ligado(atendendoAgora = 5))
        assertNotNull(nodeWithDescriptionOrNull("Robô para todos"))
    }

    private fun assertTextoSemCorte(no: SemanticsNode, layout: TextLayoutResult, texto: String) {
        assertTrue("'$texto' sem linhas medidas", layout.lineCount > 0)
        val lastLine = layout.lineCount - 1
        val maiorLinha = (0..lastLine).maxOf { layout.getLineRight(it) - layout.getLineLeft(it) }
        // didOverflowWidth é falso positivo em Text(String) no Compose 1.7.6 (vide BotoesInteirosTest:336).
        assertFalse("nenhuma linha é cortada na altura", layout.didOverflowHeight)
        assertFalse("nenhuma linha tem reticências", (0..lastLine).any { layout.isLineEllipsized(it) })
        assertEquals("todo o texto cabe até a última linha", texto.length, layout.getLineEnd(lastLine))
        assertTrue(
            "nenhuma linha ultrapassa a largura desenhada ($maiorLinha > ${minOf(layout.size.width, no.size.width) + 1f})",
            maiorLinha <= minOf(layout.size.width, no.size.width) + 1f,
        )
    }

    @Test
    fun `font 2x wraps to three lines and keeps 48dp touch`() {
        cartaEm(2f, RoboGeralEstado.Ligado(atendendoAgora = 5))
        val frase = "Robô ligado · atendendo 5 agora"
        val no = nodeWithText(frase)
        val layout = layoutDo(frase)
        assertEquals("a frase quebra em 3 linhas com a letra em 2x", 3, layout.lineCount)
        assertTextoSemCorte(no, layout, frase)
        capturar("t5a-12b-fonte-2x")
        val chave = chave()
        assertTrue("a chave precisa de 48dp; veio ${chave.heightDp()} x ${chave.widthDp()}", chave.heightDp() >= 48f && chave.widthDp() >= 48f)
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

    private val motivoReal = "Falta liberar as notificações no passo a passo."

    @Test
    fun `missing step at 2x stacks resolver under the reason and cuts no word`() {
        cartaEm(2f, RoboGeralEstado.FaltaPasso(motivoReal, Destination.RoboGuia, podeDesligar = true))
        val motivo = nodeWithText(motivoReal)
        val layout = layoutDo(motivoReal)
        assertEquals("nenhuma palavra do motivo é partida no meio", emptyList<String>(), palavrasCortadas(layout, motivoReal))
        assertTextoSemCorte(motivo, layout, motivoReal)
        val resolver = clickableWithText("Resolver")
        assertTrue(
            "em 2x o Resolver fica embaixo do motivo: motivo termina em ${motivo.boundsInRoot.bottom}, botão começa em ${resolver.boundsInRoot.top}",
            resolver.boundsInRoot.top >= motivo.boundsInRoot.bottom - 1f,
        )
        assertTrue("o Resolver tem 48dp; veio ${resolver.heightDp()} x ${resolver.widthDp()}", resolver.heightDp() >= 48f && resolver.widthDp() >= 48f)
        val link = clickableWithText("Desligar o robô")
        assertTrue("o link tem 48dp; veio ${link.heightDp()}", link.heightDp() >= 48f)
        capturar("t5a-01c-fonte-2x")
        clicar("Resolver")
        assertEquals(listOf<Destination>(Destination.RoboGuia), resolveu)
    }

    @Test
    fun `missing step at 1_3x keeps resolver beside the reason and cuts no word`() {
        cartaEm(1.3f, RoboGeralEstado.FaltaPasso(motivoReal, Destination.RoboGuia, podeDesligar = true))
        val layout = layoutDo(motivoReal)
        assertEquals(emptyList<String>(), palavrasCortadas(layout, motivoReal))
        val motivo = nodeWithText(motivoReal)
        val resolver = clickableWithText("Resolver")
        assertTrue(
            "em 1,3x o Resolver continua ao lado do motivo: botão começa em ${resolver.boundsInRoot.top}, motivo termina em ${motivo.boundsInRoot.bottom}",
            resolver.boundsInRoot.top < motivo.boundsInRoot.bottom,
        )
        assertTrue("o Resolver tem 48dp; veio ${resolver.heightDp()} x ${resolver.widthDp()}", resolver.heightDp() >= 48f && resolver.widthDp() >= 48f)
        capturar("t5a-01c-fonte-1-3x")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    fun `missing step at 320dp 2x stacks resolver under the reason and cuts no word`() {
        cartaEm(2f, RoboGeralEstado.FaltaPasso(motivoReal, Destination.RoboGuia, podeDesligar = true))
        val motivo = nodeWithText(motivoReal)
        val layout = layoutDo(motivoReal)
        assertEquals("nenhuma palavra do motivo é partida no meio", emptyList<String>(), palavrasCortadas(layout, motivoReal))
        assertTextoSemCorte(motivo, layout, motivoReal)
        val resolver = clickableWithText("Resolver")
        assertTrue(
            "em 320dp 2x o Resolver fica embaixo do motivo: motivo termina em ${motivo.boundsInRoot.bottom}, botão começa em ${resolver.boundsInRoot.top}",
            resolver.boundsInRoot.top >= motivo.boundsInRoot.bottom - 1f,
        )
        assertTrue(
            "o Resolver recuado embaixo respeita a largura do cartão: right=${resolver.boundsInRoot.right}, limite=${(320f - 24f) * density}",
            resolver.boundsInRoot.right <= (320f - 24f) * density + 1f,
        )
        assertTrue("o Resolver tem 48dp; veio ${resolver.heightDp()} x ${resolver.widthDp()}", resolver.heightDp() >= 48f && resolver.widthDp() >= 48f)
    }

    // ---- O estado sai da MESMA regra da Instalação (RobotStatus), sem inventar motivo.
    private fun robo(
        licensed: Boolean = true,
        permission: Boolean = true,
        listener: Boolean = true,
        consent: Boolean = true,
        paused: Boolean = false,
        whatsapp: Boolean = true,
        android: Boolean = true,
    ) = RobotStatus(
        licensed = licensed,
        notificationPermission = permission,
        listenerConnected = listener,
        operationalConsent = consent,
        paused = paused,
        whatsappBusinessInstalled = whatsapp,
        androidSupported = android,
    )

    @Test
    fun `state maps unread status to conferindo and active to ligado with the count`() {
        assertEquals(RoboGeralEstado.Conferindo, roboGeralEstado(null, 5))
        assertEquals(RoboGeralEstado.Ligado(5), roboGeralEstado(robo(), 5))
    }

    @Test
    fun `state maps paused with everything ready to desligado`() {
        assertEquals(RoboGeralEstado.Desligado, roboGeralEstado(robo(paused = true), 5))
    }

    @Test
    fun `state for a dropped signal while not paused offers resolver and desligar`() {
        val estado = roboGeralEstado(robo(permission = false), 0)
        assertEquals(
            RoboGeralEstado.FaltaPasso("Falta liberar as notificações no passo a passo.", Destination.RoboGuia, podeDesligar = true),
            estado,
        )
        val desconectado = roboGeralEstado(robo(listener = false), 0)
        assertEquals(
            RoboGeralEstado.FaltaPasso("Serviço de notificações desconectado.", Destination.RoboGuia, podeDesligar = true),
            desconectado,
        )
    }

    @Test
    fun `state for paused without activation leads to the activation item and has no desligar`() {
        val estado = roboGeralEstado(robo(licensed = false, paused = true), 0)
        assertEquals(
            RoboGeralEstado.FaltaPasso("Falta ativar este aparelho na Instalação.", Destination.InstalacaoItem(InstallItem.ATIVACAO), podeDesligar = false),
            estado,
        )
    }

    @Test
    fun `reason and destination agree when activation and notifications are both missing`() {
        // A frase põe as notificações antes da ativação; o destino tem de seguir a MESMA frase.
        val estado = roboGeralEstado(robo(licensed = false, permission = false, paused = true), 0) as RoboGeralEstado.FaltaPasso
        assertEquals("Falta liberar as notificações no passo a passo.", estado.motivo)
        assertEquals(Destination.RoboGuia, estado.resolver)
    }

    @Test
    fun `unsupported android shows the message with no resolver and can still turn off`() {
        val estado = roboGeralEstado(robo(android = false), 0) as RoboGeralEstado.FaltaPasso
        assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, estado.motivo)
        assertNull(estado.resolver)
        assertTrue(estado.podeDesligar)
    }
}
