package com.barberflow.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.barberflow.app.clientesconversas.ClientesErro
import com.barberflow.app.clientesconversas.ClientesVazioBloqueados
import com.barberflow.app.clientesconversas.ClientesVazioComVoce
import com.barberflow.app.clientesconversas.ClientesVazioTodos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * As quatro telas sem lista do Clientes: nenhum cliente ainda (01e), ninguém esperando você (02c), ninguém bloqueado (03b)
 * e "não deu para carregar" (02d). Cada uma diz o que aconteceu e qual é o próximo passo, sem culpar a pessoa.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesVazioTest : ClientesHarness() {
    private var trouxe = 0
    private var cadastrou = 0
    private var bloqueou = 0
    private var tentou = 0

    private fun todos(escala: Float? = null) = mostrar(fontScale = escala) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            ClientesVazioTodos(onTrazerDosContatos = { trouxe++ }, onCadastrarAMao = { cadastrou++ })
        }
    }

    private fun comVoce(escala: Float? = null) = mostrar(fontScale = escala) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) { ClientesVazioComVoce() }
    }

    private fun bloqueados(escala: Float? = null) = mostrar(fontScale = escala) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) { ClientesVazioBloqueados(onBloquearDosContatos = { bloqueou++ }) }
    }

    private fun erro(escala: Float? = null, tentando: Boolean = false) = mostrar(fontScale = escala) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            ClientesErro(onTentarDeNovo = { tentou++ }, tentando = tentando)
        }
    }

    @Test
    fun `no clients yet explains and offers the two ways out`() {
        todos()
        mostra(
            "Nenhum cliente ainda",
            "Traga os clientes dos contatos do celular. Quem escrever no WhatsApp, o robô cadastra sozinho.",
            "Trazer dos contatos",
            "Cadastrar à mão",
        )
        capturar("t5e-01e-vazio")
    }

    @Test
    fun `the main button is 56dp and the second is 48dp, both inside the screen`() {
        todos()
        val principal = clickableWithText("Trazer dos contatos")
        val segundo = clickableWithText("Cadastrar à mão")
        assertEquals(56f, principal.heightDp(), 0.6f)
        assertTrue("o segundo botão tem ${segundo.heightDp()} dp", segundo.heightDp() >= 48f)
        val tela = roots().first().boundsInRoot
        for (b in listOf(principal, segundo)) {
            assertTrue("botão fora da tela: ${b.boundsInRoot} em $tela", b.boundsInRoot.left >= tela.left && b.boundsInRoot.right <= tela.right)
            assertEquals("botão ocupa a largura toda", 312f, b.widthDp(), 1f)
        }
    }

    @Test
    fun `each button of the empty screens does its own thing once`() {
        todos()
        clicar("Trazer dos contatos")
        clicar("Cadastrar à mão")
        assertEquals(1, trouxe)
        assertEquals(1, cadastrou)
        fechaHarness()
        bloqueados()
        clicar("Bloquear dos contatos")
        assertEquals(1, bloqueou)
        fechaHarness()
        erro()
        clicar("Tentar de novo")
        assertEquals(1, tentou)
        assertEquals("cada botão chamou só o seu", listOf(1, 1, 1, 1), listOf(trouxe, cadastrou, bloqueou, tentou))
    }

    @Test
    fun `nobody waiting is good news and offers nothing to press`() {
        comVoce()
        mostra("Ninguém esperando você", "O robô está cuidando de todas as conversas.")
        assertTrue("sem botão: é notícia boa, não há o que fazer", tocaveis().isEmpty())
        capturar("t5e-02c-com-voce-vazio")
    }

    @Test
    fun `nobody blocked says who to block and offers the contacts`() {
        bloqueados()
        mostra(
            "Ninguém bloqueado",
            "Bloqueie quem não é cliente, como fornecedor ou família. O robô não responde essas pessoas.",
            "Bloquear dos contatos",
        )
        assertTrue(clickableWithText("Bloquear dos contatos").heightDp() >= 48f)
        capturar("t5e-03b-bloqueados-vazio")
    }

    @Test
    fun `load error says nothing was erased and offers to try again`() {
        erro()
        mostra("Não deu para carregar agora", "Nada foi apagado. Seus clientes continuam guardados.", "Tentar de novo")
        assertTrue(clickableWithText("Tentar de novo").heightDp() >= 48f)
        capturar("t5e-02d-erro")
    }

    @Test
    fun `titles are headings for the screen reader`() {
        for ((abrir, texto) in listOf<Pair<() -> Any, String>>(
            { todos() } to "Nenhum cliente ainda",
            { comVoce() } to "Ninguém esperando você",
            { bloqueados() } to "Ninguém bloqueado",
            { erro() } to "Não deu para carregar agora",
        )) {
            abrir()
            val titulo = nodeWithText(texto)
            assertTrue("'$texto' devia ser título", titulo.config.getOrNull(SemanticsProperties.Heading) != null)
            fechaHarness()
        }
    }

    @Test
    fun `decorative icons say nothing and no text leaks`() {
        todos()
        // Cada tela diz o que é pelo texto; ícone solto lido em voz alta seria ruído ("Contacts").
        assertFalse(descriptions().toString(), descriptions().any { it.contains("Contacts", ignoreCase = true) || it.contains("Add") })
    }

    @Test
    fun `with big letters nothing leaves the screen and buttons keep their touch size`() {
        for (escala in listOf(1.3f, 2f)) {
            val telas = listOf<() -> Any>({ todos(escala) }, { comVoce(escala) }, { bloqueados(escala) }, { erro(escala) })
            for (abrir in telas) {
                abrir()
                val tela = roots().first().boundsInRoot
                for (no in allUnmergedNodes()) {
                    val texto = no.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: continue
                    val b = no.boundsInRoot
                    assertTrue(
                        "em ${escala}x '$texto' vaza da tela: $b em $tela",
                        b.left >= tela.left - 0.5f && b.right <= tela.right + 0.5f,
                    )
                }
                for (botao in tocaveis()) {
                    assertTrue("em ${escala}x o botão tem ${botao.heightDp()} dp", botao.heightDp() >= 48f)
                }
                fechaHarness()
            }
        }
    }

    @Test
    fun `samples at 2x for the capture`() {
        todos(escala = 2f)
        capturar("t5e-01e-2x")
        fechaHarness()
        erro(escala = 2f)
        capturar("t5e-02d-2x")
        mostra("Tentar de novo")
    }

    @Test
    fun `retrying load error disables the button, shows Tentando with polite liveRegion and ignores clicks`() {
        erro(tentando = true)
        mostra("Não deu para carregar agora", "Nada foi apagado. Seus clientes continuam guardados.", "Tentando…")
        naoMostra("Tentar de novo")
        val botao = nodeWithText("Tentando…")
        assertFalse("o botão fica desligado enquanto tenta", botao.isEnabled())
        assertEquals(LiveRegionMode.Polite, botao.config.getOrNull(SemanticsProperties.LiveRegion))
        botao.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        assertEquals("toque no botão desligado não dispara nova leitura", 0, tentou)
    }

    @Test
    fun `the retry button stays a polite liveRegion so a second failure is announced`() {
        erro()
        assertEquals(LiveRegionMode.Polite, nodeWithText("Tentar de novo").config.getOrNull(SemanticsProperties.LiveRegion))
    }
}
