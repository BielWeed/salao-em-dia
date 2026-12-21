package com.barberflow.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.AVISO_DESFAZER_MS
import com.barberflow.app.clientesconversas.FabOuAvisoDesfazer
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.coroutines.cancellation.CancellationException

/**
 * A faixa "Bruno Lima bloqueado.  Desfazer" (tela 03d): ocupa o lugar do botão flutuante enquanto aparece, é anunciada pelo
 * leitor de tela, fica pelo menos 10 s no ar e tem o Desfazer com 48 dp de toque.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AvisoDesfazerTest : ClientesHarness() {
    private var aviso by mutableStateOf<String?>(null)
    private var avisoId by mutableStateOf(0)
    private var ocupado by mutableStateOf(false)
    private var desfez = 0
    private var sumiu = 0

    // O relógio do teste: cada espera vira um portão que o teste abre quando quiser (delay de verdade não anda com o Looper).
    private val esperas = mutableListOf<Long>()
    private val portoes = mutableListOf<CompletableDeferred<Unit>>()
    private var canceladas = 0

    private suspend fun relogioDoTeste(ms: Long) {
        esperas += ms
        val portao = CompletableDeferred<Unit>().also { portoes += it }
        try {
            portao.await()
        } catch (e: CancellationException) {
            canceladas++
            throw e
        }
    }

    private fun passaOTempo(quemEsperava: Int) {
        portoes[quemEsperava].complete(Unit)
        settle()
    }

    private fun espaco(escala: Float? = null) = mostrar(fontScale = escala) {
        FabOuAvisoDesfazer(
            aviso = aviso,
            avisoId = avisoId,
            ocupado = ocupado,
            onDesfazer = { desfez++ },
            onSumir = { sumiu++ },
            fab = { Text("Novo cliente") },
            modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
            esperar = ::relogioDoTeste,
        )
    }

    @Test
    fun `banner replaces the fab and undo is announced`() {
        aviso = null
        espaco()
        mostra("Novo cliente")
        naoMostra("Desfazer")
        aviso = "Bruno Lima bloqueado."
        settle()
        mostra("Bruno Lima bloqueado.", "Desfazer")
        naoMostra("Novo cliente")
        assertEquals(
            "o leitor de tela anuncia a faixa quando ela aparece",
            LiveRegionMode.Polite,
            nodeWithText("Bruno Lima bloqueado.").config.getOrNull(SemanticsProperties.LiveRegion),
        )
        capturar("t5d-03d-aviso")
        aviso = null
        settle()
        mostra("Novo cliente")
        naoMostra("Desfazer", "Bruno Lima bloqueado.")
    }

    @Test
    fun `undo keeps 48dp touch and a double tap undoes once`() {
        aviso = "Bruno Lima bloqueado."
        espaco()
        val botao = clickableWithText("Desfazer")
        assertTrue("o Desfazer precisa de 48dp; veio ${botao.heightDp()} x ${botao.widthDp()}", botao.heightDp() >= 48f && botao.widthDp() >= 48f)
        tocar(botao, "Desfazer")
        tocar(clickableWithText("Desfazer"), "Desfazer")
        assertEquals("duas batidas seguidas desfazem uma vez só", 1, desfez)
    }

    @Test
    fun `the banner stays at least ten seconds and then asks to disappear once`() {
        assertTrue("a faixa fica no ar por no mínimo 10 s", AVISO_DESFAZER_MS >= 10_000L)
        aviso = "Bruno Lima bloqueado."
        espaco()
        assertEquals("uma espera só, e de pelo menos 10 s", 1, esperas.size)
        assertTrue("esperou ${esperas[0]} ms", esperas[0] >= 10_000L)
        assertEquals("enquanto o tempo não passa a faixa fica", 0, sumiu)
        mostra("Desfazer")
        passaOTempo(0)
        assertEquals(1, sumiu)
    }

    @Test
    fun `a new notice gives the new person a whole new ten seconds`() {
        aviso = "Bruno Lima bloqueado."
        espaco()
        aviso = "Felipe Ramos bloqueado."
        settle()
        assertEquals("a espera do Bruno foi cancelada e a do Felipe começou", 1, canceladas)
        assertEquals(2, esperas.size)
        assertTrue("o Felipe ganha os 10 s inteiros: ${esperas[1]}", esperas[1] >= 10_000L)
        passaOTempo(0) // o portão do Bruno já foi cancelado: abrir não faz nada
        assertEquals("o tempo do Bruno não apaga o aviso do Felipe", 0, sumiu)
        mostra("Felipe Ramos bloqueado.")
        passaOTempo(1)
        assertEquals(1, sumiu)
    }

    @Test
    fun `a second block with the very same text restarts the ten seconds`() {
        aviso = "Bruno Lima bloqueado."
        espaco()
        assertEquals(1, esperas.size)
        // O mesmo texto (o dono bloqueou, desfez por fora e bloqueou de novo): só o contador do aviso muda.
        avisoId += 1
        settle()
        assertEquals("a espera do primeiro foi cancelada e a do segundo começou", 1, canceladas)
        assertEquals(2, esperas.size)
        passaOTempo(0) // o portão do primeiro já foi cancelado: abrir não faz nada
        assertEquals("o tempo do primeiro não apaga o aviso do segundo", 0, sumiu)
        passaOTempo(1)
        assertEquals(1, sumiu)
    }

    @Test
    fun `while another save is running undo is off and does nothing, and it comes back afterwards`() {
        aviso = "Bruno Lima bloqueado."
        ocupado = true
        espaco()
        assertTrue("o Desfazer fica desligado enquanto há outra gravação", clickableWithText("Desfazer").config.contains(SemanticsProperties.Disabled))
        // Desligado pode nem expor a ação de toque; se expuser (o leitor de tela chama), o código também recusa.
        clickableWithText("Desfazer").config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        assertEquals("o toque durante outra gravação não chega ao dono do aviso", 0, desfez)
        mostra("Bruno Lima bloqueado.", "Desfazer")
        ocupado = false
        settle()
        assertTrue("terminou a outra gravação: volta a valer", !clickableWithText("Desfazer").config.contains(SemanticsProperties.Disabled))
        tocar(clickableWithText("Desfazer"), "Desfazer")
        assertEquals(1, desfez)
    }

    @Test
    fun `tapping undo does not hide the banner by itself, the owner decides`() {
        aviso = "Bruno Lima bloqueado."
        espaco()
        clicar("Desfazer")
        assertEquals(1, desfez)
        assertEquals(0, sumiu)
    }

    @Test
    fun `a long message wraps at 2x font and the undo stays inside the banner`() {
        aviso = "Distribuidora de Gelo e Bebidas do Triângulo bloqueado."
        espaco(escala = 2f)
        val botao = clickableWithText("Desfazer")
        val tela = roots().first().boundsInRoot
        assertTrue("o Desfazer cabe na tela: ${botao.boundsInRoot} em $tela", botao.boundsInRoot.right <= tela.right && botao.boundsInRoot.left >= tela.left)
        assertTrue(botao.heightDp() >= 48f && botao.widthDp() >= 48f)
        val msg = nodeWithText("Distribuidora de Gelo e Bebidas do Triângulo bloqueado.").boundsInRoot
        assertTrue("a mensagem não invade o botão: $msg x ${botao.boundsInRoot}", msg.right <= botao.boundsInRoot.left + 1f)
        capturar("t5d-03d-aviso-2x")
    }
}
