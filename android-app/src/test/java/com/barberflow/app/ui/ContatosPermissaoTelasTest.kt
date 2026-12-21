package com.barberflow.app.ui

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import com.barberflow.app.contatos.ContatosCaminho
import com.barberflow.app.contatos.ContatosPermissaoControle
import com.barberflow.app.contatos.ContatosPermissaoConteudo
import com.barberflow.app.contatos.PediuAntes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * As telas da permissão dos contatos (07, 07b, 08 e 08b do desenho): o que dizem, o que cada botão faz e, principalmente,
 * que o app SÓ pergunta ao Android quando a dona toca em "Continuar" ou "Tentar de novo". O celular é de mentira: o teste
 * conta quantas vezes o app pediu a permissão e quantas vezes abriu a configuração.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ContatosPermissaoTelasTest : ClientesHarness() {
    private class Celular(
        var concedida: Boolean = false,
        var androidAindaPergunta: Boolean = false,
        pediuAntes: Boolean = false,
        configuracaoAbre: Boolean = true,
    ) : PediuAntes {
        override var pediuAntes: Boolean = pediuAntes
        var pedidos = 0
        var configuracoes = 0
        var configuracaoAbre = configuracaoAbre
        var liberada = 0
        var fechou = 0

        fun controle() = ContatosPermissaoControle(
            concedida = { concedida },
            podePerguntarDeNovo = { androidAindaPergunta },
            memoria = this,
            pedir = { pedidos++ },
            abrirConfiguracoes = { configuracoes++; configuracaoAbre },
        )
    }

    private lateinit var celular: Celular
    private lateinit var controle: ContatosPermissaoControle

    private fun abrir(caminho: ContatosCaminho = ContatosCaminho.TRAZER, escala: Float? = null, celularPronto: Celular = Celular()) {
        celular = celularPronto
        controle = celular.controle()
        mostrar(fontScale = escala) {
            ContatosPermissaoConteudo(
                controle = controle,
                caminho = caminho,
                onLiberada = { celular.liberada++ },
                onFechar = { celular.fechou++ },
            )
        }
    }

    private fun naTelaDe08() {
        abrir()
        clicar("Continuar")
        celular.androidAindaPergunta = true
        controle.aoResponder(concedida = false)
        settle()
    }

    private fun naTelaDe08b() {
        abrir(celularPronto = Celular(pediuAntes = true))
    }

    private fun yDe(texto: String): Float =
        allUnmergedNodes().first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto }.boundsInRoot.center.y

    private fun xDe(texto: String): Float =
        allUnmergedNodes().first { it.config.getOrNull(SemanticsProperties.Text).orEmpty().singleOrNull()?.text == texto }.boundsInRoot.center.x

    // ---- 07 e 07b

    @Test
    fun `the explanation for bringing clients says what the app does and does not do`() {
        abrir(ContatosCaminho.TRAZER)
        mostra(
            "Trazer clientes dos contatos",
            "Escolha quem vira cliente e quem o robô nunca responde.",
            "Você escolhe cada pessoa",
            "Nada entra sozinho.",
            "Bloqueie antes de escreverem",
            "Fornecedor, família, amigos.",
            "Só quem você escolher fica guardado no app",
            "O resto continua só nos contatos do celular.",
            "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.",
            "O Android vai perguntar. Toque em Permitir.",
            "Continuar",
            "Agora não",
        )
        assertTrue("em 07 'Você escolhe' vem antes de 'Bloqueie'", yDe("Você escolhe cada pessoa") < yDe("Bloqueie antes de escreverem"))
        assertTrue("o aviso dos dados lidos fica logo abaixo dos benefícios", yDe("O resto continua só nos contatos do celular.") < yDe("O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular."))
        assertTrue("e antes do botão", yDe("O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.") < yDe("O Android vai perguntar. Toque em Permitir."))
        capturar("t11-07-importar-explicacao")
    }

    @Test
    fun `the explanation for blocking has its own title, subtitle and order`() {
        abrir(ContatosCaminho.BLOQUEAR)
        mostra(
            "Bloquear contatos",
            "Marque quem o robô nunca deve responder, mesmo antes de escrever.",
            "Bloqueie antes de escreverem",
            "Você escolhe cada pessoa",
            "Só quem você escolher fica guardado no app",
            "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.",
            "Continuar",
            "Agora não",
        )
        naoMostra("Trazer clientes dos contatos", "Escolha quem vira cliente e quem o robô nunca responde.")
        assertTrue("em 07b 'Bloqueie' vem antes de 'Você escolhe'", yDe("Bloqueie antes de escreverem") < yDe("Você escolhe cada pessoa"))
        capturar("t11-07b-importar-explicacao-bloquear")
    }

    @Test
    fun `never asks before continuar`() {
        for (caminho in ContatosCaminho.values()) {
            abrir(caminho)
            settle()
            assertEquals("só de abrir a tela ($caminho) nada é pedido", 0, celular.pedidos)
            assertFalse(celular.pediuAntes)
            clicar("Continuar")
            assertEquals("o toque em Continuar ($caminho) pede uma vez", 1, celular.pedidos)
            assertEquals(0, celular.fechou)
            fechaHarness()
        }
    }

    @Test
    fun `agora nao and the back arrow close without asking, on every screen`() {
        abrir()
        clicar("Agora não")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals(2, celular.fechou)
        assertEquals(0, celular.pedidos)
        fechaHarness()

        naTelaDe08()
        val pedidosAntes = celular.pedidos
        clicar("Agora não")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals(2, celular.fechou)
        assertEquals("fechar a tela 08 não pergunta de novo", pedidosAntes, celular.pedidos)
        fechaHarness()

        naTelaDe08b()
        clicar("Agora não")
        tocar(nodeWithDescription("Voltar"), "Voltar")
        assertEquals(2, celular.fechou)
        assertEquals(0, celular.pedidos)
        assertEquals(0, celular.configuracoes)
    }

    // ---- 08

    @Test
    fun `denied once shows tentar de novo`() {
        naTelaDe08()
        mostra(
            "Sem acesso aos contatos",
            "Tudo bem. Para escolher pelos contatos, o Android precisa da sua permissão. Ele ainda deixa perguntar de novo.",
            "Prefere não liberar? Dá para cadastrar à mão em Novo cliente.",
            "Tentar de novo",
            "Agora não",
        )
        naoMostra("Continuar", "Libere nas configurações", "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.")
        assertEquals(1, celular.pedidos)
        capturar("t11-08-permissao-negada")

        clicar("Tentar de novo")
        assertEquals("Tentar de novo pergunta outra vez", 2, celular.pedidos)
    }

    // ---- 08b

    @Test
    fun `dismissing the system dialog shows tentar de novo, not the settings steps`() {
        abrir()
        clicar("Continuar")
        controle.aoResponder(concedida = false)
        settle()
        mostra("Sem acesso aos contatos", "Tentar de novo")
        naoMostra("Libere nas configurações")
        clicar("Tentar de novo")
        assertEquals(2, celular.pedidos)
    }

    @Test
    fun `denied for good shows the four steps`() {
        naTelaDe08b()
        mostra(
            "Libere nas configurações",
            "O Android não pergunta mais. Faça assim:",
            "Toque em Abrir configurações",
            "Toque em Permissões",
            "Toque em Contatos",
            "Escolha Permitir",
            "Ao voltar para o app, a lista de contatos abre sozinha.",
            "Abrir configurações",
            "Agora não",
        )
        naoMostra("Continuar", "Tentar de novo", "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.")
        val passos = listOf("Toque em Abrir configurações", "Toque em Permissões", "Toque em Contatos", "Escolha Permitir")
        for ((i, passo) in passos.withIndex()) {
            val numero = (i + 1).toString()
            assertEquals("o número $numero fica na mesma linha do passo", yDe(passo), yDe(numero), 8f * density)
            assertTrue("o número $numero fica antes do texto do passo", xDe(numero) < xDe(passo))
        }
        for (i in 0 until passos.size - 1) {
            assertTrue("os passos descem na ordem 1, 2, 3, 4", yDe(passos[i]) < yDe(passos[i + 1]))
        }
        capturar("t11-08b-permissao-negada-de-vez")
    }

    @Test
    fun `abrir configuracoes opens the phone settings and never asks`() {
        naTelaDe08b()
        clicar("Abrir configurações")
        assertEquals(1, celular.configuracoes)
        assertEquals("os passos são numerados e a janela do Android nem aparece mais", 0, celular.pedidos)
        mostra("Libere nas configurações")
    }

    @Test
    fun `a phone that cannot open the settings gets the way written out, and nothing crashes`() {
        abrir(celularPronto = Celular(pediuAntes = true, configuracaoAbre = false))
        naoMostra("Não deu para abrir as configurações. Abra Configurações do celular, toque em Apps, depois em Salão em Dia, Permissões e Contatos.")
        clicar("Abrir configurações")
        assertEquals(1, celular.configuracoes)
        mostra("Não deu para abrir as configurações. Abra Configurações do celular, toque em Apps, depois em Salão em Dia, Permissões e Contatos.")
        mostra("Toque em Abrir configurações", "Escolha Permitir")
        assertEquals(0, celular.pedidos)
    }

    @Test
    fun `returning with permission opens the list by itself`() {
        naTelaDe08b()
        clicar("Abrir configurações")
        voltarAoApp()
        assertEquals("voltou sem liberar: não abre a lista", 0, celular.liberada)
        mostra("Libere nas configurações")

        celular.concedida = true
        voltarAoApp()
        assertEquals("voltou com a permissão: a lista abre sozinha", 1, celular.liberada)
        assertEquals(0, celular.pedidos)
    }

    @Test
    fun `permission already granted opens the list at once and shows no screen`() {
        abrir(celularPronto = Celular(concedida = true))
        assertEquals(1, celular.liberada)
        assertEquals(0, celular.pedidos)
        naoMostra("Continuar", "Trazer clientes dos contatos", "Sem acesso aos contatos", "Libere nas configurações")
    }

    @Test
    fun `granting in the system dialog opens the list once`() {
        abrir()
        clicar("Continuar")
        celular.concedida = true
        controle.aoResponder(concedida = true)
        settle()
        voltarAoApp()
        assertEquals("responder e voltar ao app abrem a lista uma vez só", 1, celular.liberada)
    }

    // ---- aparência e acessibilidade

    @Test
    fun `buttons keep the approved size and titles are headings`() {
        abrir()
        val continuar = clickableWithText("Continuar")
        val agoraNao = clickableWithText("Agora não")
        assertEquals(56f, continuar.heightDp(), 0.6f)
        assertEquals("o botão ocupa a largura toda", 312f, continuar.widthDp(), 1f)
        assertTrue("Agora não tem ${agoraNao.heightDp()} dp", agoraNao.heightDp() >= 48f)
        assertTrue("o título é título para o leitor de tela", nodeWithText("Trazer clientes dos contatos").config.getOrNull(SemanticsProperties.Heading) != null)
        fechaHarness()

        naTelaDe08()
        assertTrue(nodeWithText("Sem acesso aos contatos").config.getOrNull(SemanticsProperties.Heading) != null)
        assertEquals(56f, clickableWithText("Tentar de novo").heightDp(), 0.6f)
        fechaHarness()

        naTelaDe08b()
        assertTrue(nodeWithText("Libere nas configurações").config.getOrNull(SemanticsProperties.Heading) != null)
        assertEquals(56f, clickableWithText("Abrir configurações").heightDp(), 0.6f)
    }

    @Test
    fun `decorative icons say nothing and only the back arrow has a description`() {
        for (preparar in listOf<() -> Unit>({ abrir() }, { naTelaDe08() }, { naTelaDe08b() })) {
            preparar()
            assertEquals(listOf("Voltar"), descriptions())
            fechaHarness()
        }
    }

    @Test
    fun `with big letters nothing leaves the screen and the buttons stay reachable`() {
        for (escala in listOf(1.3f, 2f)) {
            val telas = listOf<() -> Unit>(
                { abrir(ContatosCaminho.TRAZER, escala) },
                { abrir(ContatosCaminho.BLOQUEAR, escala) },
                { abrir(escala = escala); clicar("Continuar"); celular.androidAindaPergunta = true; controle.aoResponder(false); settle() },
                { abrir(escala = escala, celularPronto = Celular(pediuAntes = true)) },
            )
            for (abrirTela in telas) {
                abrirTela()
                val tela = roots().first().boundsInRoot
                for (no in allUnmergedNodes()) {
                    val texto = no.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: continue
                    val b = no.boundsInRoot
                    if (b.width <= 0f) continue
                    assertTrue("em ${escala}x '$texto' vaza dos lados: $b em $tela", b.left >= tela.left - 0.5f && b.right <= tela.right + 0.5f)
                }
                for (botao in tocaveis().filterNot { it.isBack() }) {
                    assertTrue("em ${escala}x o botão tem ${botao.heightDp()} dp", botao.heightDp() >= 48f)
                    assertTrue(
                        "em ${escala}x o botão fica fora da tela: ${botao.boundsInRoot} em $tela",
                        botao.boundsInRoot.top >= tela.top && botao.boundsInRoot.bottom <= tela.bottom + 0.5f,
                    )
                }
                fechaHarness()
            }
        }
    }

    @Test
    fun `samples at 2x for the capture`() {
        abrir(escala = 2f)
        capturar("t11-07-2x")
        mostra("Continuar", "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.")
        fechaHarness()
        abrir(ContatosCaminho.BLOQUEAR, escala = 2f)
        capturar("t11-07b-2x")
        mostra("Continuar", "O app lê só o nome e o telefone dos seus contatos e não envia nada para fora do celular.")
    }

    private fun SemanticsNode.isBack(): Boolean = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar")

    /** O celular volta para o app: sai e entra de novo (como depois de abrir as configurações). */
    private fun voltarAoApp() {
        val ciclo = activity.lifecycle as LifecycleRegistry
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        ciclo.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        settle()
    }
}
