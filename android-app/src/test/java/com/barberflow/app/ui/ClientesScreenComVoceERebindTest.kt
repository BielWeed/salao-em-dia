package com.barberflow.app.ui

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.messaging.MessagingSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tela Clientes inteira — parte 2 (Desfazer ocupado/descartado/reinício de 10s, pedido Com você, garantias do
 * painel Conversas, vazios honestos e religamento do ouvinte de notificações). Elenco inventado do desenho; agora são
 * 09:10 de 20/12/2026 em São Paulo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ClientesScreenComVoceERebindTest : ClientesScreenTestBase() {
    @Test(timeout = 30_000)
    fun `while another save is running the undo strip stays, is off, and works when the save ends`() {
        semearElenco()
        abrirTela()
        bloquearBruno()
        ocupado = true
        settle()
        assertTrue("desligado enquanto há outra gravação", desfazerEstaDesligado())
        clickableWithText("Desfazer").config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        settle()
        mostra("Bruno Lima bloqueado.", "Desfazer")
        assertTrue("nada foi desfeito", binding(conversaBruno.conversationId)!!.blocked)
        ocupado = false
        settle()
        clicar("Desfazer")
        esperar("desfez") { binding(conversaBruno.conversationId)?.blocked == false }
        esperar("a faixa saiu") { !texts().contains("Desfazer") }
    }

    @Test(timeout = 30_000)
    fun `an undo tap the host drops keeps the strip so the person is never left blocked without a way back`() {
        semearElenco()
        abrirTela()
        bloquearBruno()
        descartaBlocos = true
        clicar("Desfazer")
        mostra("Bruno Lima bloqueado.", "Desfazer")
        assertTrue("o bloqueio continua", binding(conversaBruno.conversationId)!!.blocked)
        // A outra gravação termina: o Desfazer volta a valer e agora o host roda o bloco.
        descartaBlocos = false
        ocupado = true
        settle()
        ocupado = false
        settle()
        clicar("Desfazer")
        esperar("desfez") { binding(conversaBruno.conversationId)?.blocked == false }
        esperar("a faixa saiu depois de rodar") { !texts().contains("Desfazer") }
    }

    @Test(timeout = 30_000)
    fun `searching in todos shows every stranger that matches and the counter agrees with the list`() {
        val rafaelA = conversa("e1", "Rafael Dias", null, lastSeenAt = at("09:05"))
        val rafaelB = conversa("e2", "Rafael Souza", null, lastSeenAt = at("09:01"))
        val rafaelC = conversa("e3", "Rafael Lima", null, lastSeenAt = at("08:30"))
        semear(listOf(andre), listOf(conversaAndre, rafaelA, rafaelB, rafaelC))
        abrirTela()
        mostra("Ver todos que escreveram (3)")
        buscar("Rafael")
        mostra("3 resultados em Todos")
        mostraUnmerged("Rafael Dias", "Rafael Souza", "Rafael Lima")
        naoMostra("Ver todos que escreveram (3)")
        naoMostraUnmerged("André Souza")
        buscar("")
        mostra("Ver todos que escreveram (3)")
        mostraUnmerged("André Souza")
        naoMostraUnmerged("Rafael Souza")
    }

    @Test(timeout = 30_000)
    fun `a draft typed in one edit sheet never leaks into the sheet for another client or a new one`() {
        semear(listOf(andre), listOf(conversaAndre))
        abrirTela()
        clicarLinha("André Souza")
        clicar("Editar")
        mostra("Editar cliente")
        digitar("Nome", "Rascunho que não é do próximo")
        // O botão por baixo da folha, chamado direto (como um leitor de tela poderia): a folha de "novo" tem de nascer limpa.
        clicar("Novo cliente")
        mostra("Adicionar cliente")
        assertEquals("o rascunho do outro cliente não vaza", "", valorDoCampoNome())
    }

    @Test(timeout = 30_000)
    fun `a second block of the same person with the very same strip text restarts the ten seconds on the screen`() {
        // O relógio do teste: cada espera da faixa vira um portão que o teste abre quando quiser.
        val esperas = mutableListOf<Long>()
        val portoes = mutableListOf<kotlinx.coroutines.CompletableDeferred<Unit>>()
        var canceladas = 0
        relogioDaFaixa = { ms ->
            esperas += ms
            val portao = kotlinx.coroutines.CompletableDeferred<Unit>().also { portoes += it }
            try {
                portao.await()
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                canceladas++
                throw e
            }
        }
        try {
            semearElenco()
            abrirTela()
            bloquearBruno()
            assertEquals("a primeira faixa começou os seus 10 s", 1, esperas.size)
            assertTrue("a faixa fica pelo menos 10 s: ${esperas[0]}", esperas[0] >= 10_000L)
            // A tela já releu o banco com o Bruno bloqueado: sem isso a leitura atrasada do host sobrescreveria a minha mais abaixo.
            esperar("a tela já mostra o Bruno bloqueado") { dados?.messagingBindings?.any { it.conversationId == conversaBruno.conversationId && it.blocked } == true }
            // Desbloqueia por fora (como outro aparelho ou o botão Desbloquear faria) e bloqueia de novo pela tela: o texto da faixa é o MESMO.
            runBlocking { db.dao().saveMessagingBinding(binding(conversaBruno.conversationId)!!.copy(blocked = false)) }
            dados = lerDados()
            settle()
            clicarLinha("Bruno Lima")
            clicar("Bloquear")
            clicar("Bloquear")
            esperar("o segundo bloqueio foi gravado") { binding(conversaBruno.conversationId)?.blocked == true }
            esperar("a segunda faixa pediu o seu relógio") { esperas.size == 2 }
            assertEquals("o relógio da primeira faixa foi cancelado", 1, canceladas)
            // O tempo da PRIMEIRA faixa passa: não pode apagar a segunda.
            portoes[0].complete(Unit)
            settle()
            mostra("Bruno Lima bloqueado.", "Desfazer")
            // O tempo da segunda faixa passa: aí sim ela sai.
            portoes[1].complete(Unit)
            settle()
            naoMostra("Desfazer")
        } finally {
            portoes.forEach { it.complete(Unit) }
        }
    }

    // ---- T15: a Hoje pede "abrir em Com você" -------------------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun `the com voce request opens that filter and is reported as used exactly once`() {
        semearElenco()
        pedidoComVoce = true
        abrirTela()
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        assertEquals("o aplicativo é avisado uma vez, para apagar o pedido", 1, pedidosAtendidos.get())
        assertTrue("Todos deixou de estar escolhido", filtroSelecionado("Todos") == false)
        mostraUnmerged("Bruno Lima", "Renato Dias")
        naoMostraUnmerged("André Souza")
        // O dono troca de filtro por conta própria: nada o puxa de volta a Com você, e o pedido não é refeito.
        clicarFiltro("Todos")
        assertTrue(filtroSelecionado("Todos") == true)
        settle()
        assertTrue("o filtro escolhido depois continua", filtroSelecionado("Com você, 3") == false)
        assertEquals(1, pedidosAtendidos.get())
    }

    @Test(timeout = 30_000)
    fun `the com voce request beats the filter and the search the person had left behind`() {
        semearElenco()
        abrirTela()
        clicarFiltro("Bloqueados")
        buscar("Rod")
        mostraUnmerged("Rodrigo Alves")
        pedidoComVoce = true
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        assertEquals("a busca antiga não esconde as pessoas de Com você", "", campoDeBusca().config.getOrNull(SemanticsProperties.EditableText)?.text)
        mostraUnmerged("Bruno Lima")
        naoMostraUnmerged("Rodrigo Alves")
        assertEquals(1, pedidosAtendidos.get())
    }

    @Test(timeout = 30_000)
    fun `without the request nothing is reported and Todos stays`() {
        semearElenco()
        abrirTela()
        settle()
        assertTrue(filtroSelecionado("Todos") == true)
        assertEquals(0, pedidosAtendidos.get())
    }

    @Test(timeout = 30_000)
    fun `the com voce request on a catalog with no clients and no blocked people falls back to todos instead of an empty filter without chips`() {
        // Sem cadastrado nem bloqueado os filtros somem: ficar em Com você deixaria uma lista vazia sem chip para sair dela.
        abrirTela()
        pedidoComVoce = true
        esperar("o pedido foi atendido") { pedidosAtendidos.get() == 1 }
        settle()
        mostra("Nenhum cliente ainda")
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TITULO)
    }

    @Test(timeout = 30_000)
    fun `the com voce request that arrives while the data is still loading keeps the filter for when the data comes`() {
        semearElenco()
        pedidoComVoce = true
        abrirTela(carregado = false)
        settle()
        assertEquals(1, pedidosAtendidos.get())
        dados = lerDados(carregado = true)
        settle()
        esperar("depois de carregar o filtro continua em Com você") { filtroSelecionado("Com você, 3") == true }
    }

    // ---- O que o painel Conversas apagado garantia e continua valendo na tela Clientes -------------------------------------

    @Test(timeout = 30_000)
    fun `no internal conversation code is ever shown in the list or in the sheet`() {
        // Era parte do teste "a tela Conversas é simples e não mostra texto técnico".
        semearElenco()
        abrirTela()
        val codigo = Regex("[0-9a-f]{8,}|wa:")
        assertTrue("a lista não mostra código de conversa; tem: ${textosUnmerged()}", textosUnmerged().none { codigo.containsMatchIn(it) })
        assertTrue("a descrição não mostra código de conversa; tem: ${descriptions()}", descriptions().none { codigo.containsMatchIn(it) })
        clicarLinha("Bruno Lima")
        mostra("Devolver ao robô")
        assertTrue("a folha não mostra código de conversa; tem: ${texts()}", texts().none { codigo.containsMatchIn(it) })
    }

    @Test(timeout = 30_000)
    fun `an action from the sheet always lands on the person it was opened for even when another person reorders the list underneath`() {
        // Era o teste "reordenar conversas ativas e bloqueadas preserva a identidade do cartão e age na conversa certa".
        semearElenco()
        abrirTela()
        clicarFiltro("Com você")
        mostraUnmerged("Bruno Lima", "Renato Dias")
        // Antes: Renato (não volta sozinho) vem antes de Bruno (volta 09:58).
        assertTrue("Renato primeiro", topoDaLinha("Renato Dias") < topoDaLinha("Bruno Lima"))
        clicarLinha("Renato Dias")
        mostra("Devolver ao robô", "Bloquear")
        // Por fora, a pausa do Renato passa a ter hora (volta 09:59) e Bruno passa à frente dele na lista.
        runBlocking { db.dao().saveMessagingBinding(binding(conversaRenato.conversationId)!!.copy(pausedAt = at("08:59"))) }
        dados = lerDados()
        settle()
        clicar("Bloquear")
        clicar("Bloquear")
        esperar("bloqueou o Renato") { binding(conversaRenato.conversationId)?.blocked == true }
        assertEquals("o Bruno não foi tocado", false, binding(conversaBruno.conversationId)?.blocked)
    }

    // ---- T15, revisão: o pedido "Com você" não ressuscita folha aberta, não esconde quem espera e não mente sobre o robô ------------

    @Test(timeout = 30_000)
    fun `the com voce request closes a detail sheet left open on the tab instead of reopening it on top of the list`() {
        semearElenco()
        abrirTela()
        clicarLinha("André Souza")
        mostra("Editar")
        pedidoComVoce = true
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        naoMostra("Editar")
        mostraUnmerged("Bruno Lima", "Renato Dias")
    }

    @Test(timeout = 30_000)
    fun `the com voce request closes the edit form left open on the tab`() {
        semearElenco()
        abrirTela()
        clicar("Novo cliente")
        mostra("Adicionar cliente")
        pedidoComVoce = true
        esperar("o filtro Com você ficou escolhido") { filtroSelecionado("Com você, 3") == true }
        naoMostra("Adicionar cliente", "Salvar cliente")
    }

    @Test(timeout = 30_000)
    fun `the request that falls to todos for lack of clients opens who wrote so the one waiting is not behind ver todos`() {
        // Sem cadastrados nem bloqueados os filtros somem e o pedido cai em Todos. Três pessoas escreveram e nenhuma é cliente:
        // a que espera (Thiago) é a segunda mais recente e ficaria atrás do "Ver todos que escreveram (3)".
        semear(emptyList(), listOf(estranho, estranhoDeOntem, thiago))
        abrirTela()
        // Controle: sem o pedido só a mais recente aparece e as outras ficam atrás do atalho.
        mostra("Ver todos que escreveram (3)")
        naoMostraUnmerged("+55 34 99102-7744")
        naoMostra("Mostrar menos")
        pedidoComVoce = true
        esperar("a lista de quem escreveu abriu sozinha") { texts().contains("Mostrar menos") }
        mostraUnmerged("Thiago", "+55 34 99877-1203", "+55 34 99102-7744")
        naoMostra("Ver todos que escreveram (3)")
        assertEquals(1, pedidosAtendidos.get())
    }

    @Test(timeout = 30_000)
    fun `com voce empty does not say the robot is taking care when the robot is off`() {
        semear(listOf(andre), emptyList())
        robo = robotLigado().copy(paused = true)
        abrirTela()
        clicarFiltro("Com você")
        mostra("Ninguém esperando você", ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO)
        // Quando o robô volta a atender, a frase boa volta.
        robo = robotLigado()
        settle()
        mostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
    }

    @Test(timeout = 30_000)
    fun `com voce empty also stays honest while a step is missing, not only when the robot was paused`() {
        semear(listOf(andre), emptyList())
        robo = robotLigado().copy(licensed = false)
        abrirTela()
        clicarFiltro("Com você")
        mostra("Ninguém esperando você", ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO)
    }

    @Test(timeout = 30_000)
    fun `com voce empty while the robot was not read yet says only what the data shows`() {
        semear(listOf(andre), emptyList())
        robo = null
        abrirTela()
        clicarFiltro("Com você")
        mostra("Ninguém esperando você", ClientesTextos.VAZIO_COM_VOCE_TEXTO_CONFERINDO)
        naoMostra(ClientesTextos.VAZIO_COM_VOCE_TEXTO, ClientesTextos.VAZIO_COM_VOCE_TEXTO_ROBO_PARADO)
    }

    @Test(timeout = 30_000)
    fun `the sheet never says respondendo while the card on top says a step is missing`() {
        semear(listOf(andre), listOf(conversa("a1", "André Souza", andre)))
        robo = robotLigado().copy(licensed = false)
        abrirTela()
        mostra("Falta ativar este aparelho na Instalação.")
        clicarLinha("André Souza")
        mostra(ClientesTextos.STATUS_PARADO_TITULO, ClientesTextos.STATUS_PARADO_TEXTO)
        naoMostra(ClientesTextos.STATUS_RESPONDE_TITULO, ClientesTextos.STATUS_RESPONDE_TEXTO)
    }

    // ---- T15, revisão: o ouvinte de notificações é religado ao abrir Clientes (o painel Conversas fazia) -------------------------

    private inner class EscutaReligada {
        val chamadas = AtomicInteger()
        val naThreadPrincipal = AtomicBoolean(false)
        private val contexto = ApplicationProvider.getApplicationContext<Context>()
        private val anterior = AppStartup.listenerRebinder

        init {
            // A permissão de acesso às notificações está dada e o ouvinte está caído: o caso que o religamento existe para consertar.
            Settings.Secure.putString(
                contexto.contentResolver, "enabled_notification_listeners",
                "${contexto.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            MessagingSettings(contexto).setListenerConnected(false)
            AppStartup.listenerRebinder = {
                if (Looper.getMainLooper().thread == Thread.currentThread()) naThreadPrincipal.set(true)
                chamadas.incrementAndGet()
            }
        }

        fun restaura() {
            AppStartup.listenerRebinder = anterior
            MessagingSettings(contexto).setListenerConnected(false)
        }
    }

    @Test(timeout = 30_000)
    fun `opening clientes with the permission given and the listener down rebinds it once and never on the main thread`() {
        val escuta = EscutaReligada()
        try {
            robo = robotLigado().copy(listenerConnected = false)
            abrirTela()
            esperar("religou o ouvinte") { escuta.chamadas.get() == 1 }
            assertFalse("o religamento nunca roda na thread principal", escuta.naThreadPrincipal.get())
            // O estado do robô muda por outro motivo e o ouvinte segue caído: na mesma entrada não religa de novo.
            robo = robo!!.copy(paused = true)
            settle()
            Thread.sleep(150)
            settle()
            assertEquals(1, escuta.chamadas.get())
        } finally {
            escuta.restaura()
        }
    }

    @Test(timeout = 30_000)
    fun `the rebind waits for the first read of the robot and does not happen when the listener is up`() {
        val escuta = EscutaReligada()
        try {
            robo = null
            abrirTela()
            settle()
            Thread.sleep(150)
            settle()
            assertEquals("sem a primeira leitura do robô não há o que conferir", 0, escuta.chamadas.get())
            // Ouvinte conectado: nada a religar.
            robo = robotLigado()
            settle()
            Thread.sleep(150)
            settle()
            assertEquals(0, escuta.chamadas.get())
        } finally {
            escuta.restaura()
        }
    }

    @Test(timeout = 30_000)
    fun `the rebind does not happen when the permission is missing even with the listener down`() {
        val escuta = EscutaReligada()
        try {
            // Sem a permissão o religamento não adianta (quem liga a permissão é o dono, no passo a passo). A conferência é feita na
            // PRIMEIRA leitura do robô de cada entrada, então esta leitura já chega sem a permissão e com o ouvinte caído.
            robo = robotLigado().copy(notificationPermission = false, listenerConnected = false)
            abrirTela()
            settle()
            Thread.sleep(150)
            settle()
            assertEquals(0, escuta.chamadas.get())
        } finally {
            escuta.restaura()
        }
    }
}
