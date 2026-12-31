package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T15: a Instalação perde a linha Conversas e a Hoje e a Orientação passam a abrir Clientes. Aqui está o app inteiro
 * (OperationalApp), para provar o caminho de verdade: toque, navegação, tela de destino. Também guarda o que o painel
 * apagado (OperationalConversationsPanel) fazia e que continua valendo na tela Clientes.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class InstalacaoSemConversasTest : ShellHarness() {

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun ShellTestActivity.clickFiltro(nome: String) {
        val no = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .any { it == nome || it.startsWith("$nome, ") }
        } ?: error("nenhum filtro '$nome' na tela; textos: ${texts(this)}")
        check(no.config[SemanticsActions.OnClick].action!!.invoke()) { "o filtro '$nome' recusou o toque" }
        settle()
    }

    /** O chip do filtro (descrição "Com você, 1") está escolhido? `null` = não há chip com esse nome na tela. */
    private fun ShellTestActivity.filtroEscolhido(nome: String): Boolean? =
        roots(this).flatMap { it.walk().toList() }
            .filter { node -> node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(nome) } }
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Selected) }

    private fun ShellTestActivity.abaEscolhida(): String? = roots(this).flatMap { it.walk().toList() }
        .filter { it.config.getOrNull(SemanticsProperties.Selected) == true }
        .flatMap { node -> node.walk().toList() }
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        .firstOrNull { it in barLabels }

    private fun recriarActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val ativa = requireNotNull(controller)
        ativa.recreate()
        settle()
        return ativa.get()
    }

    /** Dois toques no mesmo quadro, antes de a tela recompor. Pega o botão do diálogo de cima (o último na árvore). */
    private fun ShellTestActivity.tocarDuasVezes(rotulo: String) {
        val no = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { filho -> filho.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }
        } ?: error("nenhum botão '$rotulo' na tela; tem: ${texts(this)}")
        val acao = no.config[SemanticsActions.OnClick].action!!
        acao.invoke()
        acao.invoke()
        settle()
    }

    private fun semearUmaConversaQuePrecisaDeVoce() {
        val idLoop = "wa:" + "3".repeat(56) + "cafebabe"
        val idAtiva = "wa:" + "1".repeat(56) + "0314adc9"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Lucas Andrade", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c2", "Maria Souza", "", source = "whatsapp", nameConfirmed = true))
            // O robô não entendeu 3 vezes: precisa de você (Hoje conta, Clientes mostra em Com você).
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(idLoop, "Lucas Zap", "c1", paused = true, lastSeenAt = System.currentTimeMillis() - 60_000L, invalidStreak = 3),
            )
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(idAtiva, "Maria Zap", "c2", paused = false, lastSeenAt = System.currentTimeMillis() - 120_000L),
            )
        }
    }

    // ---- Instalação ---------------------------------------------------------------------------------------------------

    @Test
    fun `instalacao has no conversas row and shows abrir clientes card`() {
        runBlocking { db.dao().saveClient(ClientEntity("c1", "André Souza", "(34) 99811-2020")) }
        val activity = launch(AppNavigationState().navigate(Destination.Instalacao))
        activity.shows(
            "Para o robô funcionar", "ROBÔ DO WHATSAPP", "Mensagens do robô", "Histórico e lembretes",
            "Conversas agora ficam em Clientes.", "Abrir Clientes",
            "ESTE APARELHO", "Funcionamento", "Cópia de segurança",
        )
        // A linha "Conversas" e o resumo dela ("Nenhuma conversa ainda") saíram; ficou só o cartão que aponta para Clientes.
        val todos = texts(activity)
        assertTrue("não devia sobrar a linha Conversas; tem: $todos", todos.none { it == "Conversas" })
        assertTrue("o resumo da linha saiu junto; tem: $todos", todos.none { it.contains("Nenhuma conversa ainda") })
        // O cartão é um botão só (a seta e os dois textos juntos) e leva a Clientes, no filtro de sempre.
        activity.click("Abrir Clientes")
        activity.shows("Novo cliente")
        activity.showsUnmerged("André Souza")
        activity.shows(*barLabels.toTypedArray())
        activity.doesNotShow("Para o robô funcionar")
        assertEquals("Clientes", activity.abaEscolhida())
        assertEquals("o toque no cartão abre Clientes comum, não Com você", true, activity.filtroEscolhido("Todos"))
    }

    // ---- Hoje ---------------------------------------------------------------------------------------------------------

    @Test
    fun `hoje attention card opens clientes on com voce`() {
        semearUmaConversaQuePrecisaDeVoce()
        val activity = launch(AppNavigationState())
        activity.shows("Conversas esperando você", "1 conversa precisa de você")
        activity.click("Conversas esperando você")
        activity.showsUnmerged("Lucas Andrade")
        activity.shows("Novo cliente")
        activity.shows(*barLabels.toTypedArray())
        assertEquals("Clientes", activity.abaEscolhida())
        assertEquals("abriu no filtro Com você", true, activity.filtroEscolhido("Com você"))
        assertEquals("e Todos não está escolhido", false, activity.filtroEscolhido("Todos"))
        // Quem o robô atende normalmente fica de fora do filtro.
        activity.doesNotShowUnmerged("Maria Souza")
        activity.doesNotShow("Conversas esperando você")
    }

    @Test
    fun `com voce request beats the filter the clientes tab was left on`() {
        semearUmaConversaQuePrecisaDeVoce()
        // O dono estava em Clientes, no filtro Todos, e foi para Hoje pela barra de baixo.
        val clientes = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        clientes.showsUnmerged("Lucas Andrade", "Maria Souza")
        assertEquals(true, clientes.filtroEscolhido("Todos"))
        clientes.click("Hoje")
        clientes.shows("Conversas esperando você")
        clientes.click("Conversas esperando você")
        clientes.showsUnmerged("Lucas Andrade")
        assertEquals("o pedido da Hoje vale mais que o filtro em que a aba ficou", true, clientes.filtroEscolhido("Com você"))
        clientes.doesNotShowUnmerged("Maria Souza")
    }

    @Test
    fun `com voce request is used once so a rotation keeps the filter the person chose afterwards`() {
        semearUmaConversaQuePrecisaDeVoce()
        val activity = launch(AppNavigationState().openClientesComVoce())
        activity.showsUnmerged("Lucas Andrade")
        assertEquals(true, activity.filtroEscolhido("Com você"))
        // Ele mesmo troca para Todos. Se o pedido da Hoje ficasse vivo no estado salvo, girar a tela o traria de volta a Com você.
        activity.clickFiltro("Todos")
        activity.showsUnmerged("Maria Souza")
        assertEquals(true, activity.filtroEscolhido("Todos"))
        val girada = recriarActivity()
        girada.showsUnmerged("Maria Souza")
        assertEquals("a rotação não pode refazer o pedido já atendido", true, girada.filtroEscolhido("Todos"))
        assertEquals(false, girada.filtroEscolhido("Com você"))
    }

    // ---- Orientação ---------------------------------------------------------------------------------------------------

    @Test
    fun `onboarding robot step opens clientes`() {
        runBlocking { db.dao().saveClient(ClientEntity("c1", "André Souza", "(34) 99811-2020")) }
        finishOnboarding(false)
        val activity = launch(null)
        activity.shows("Vamos preparar seu salão")
        fun robotStep() = roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    .contains("Ligar o robô no WhatsApp, pendente")
        }
        var found = robotStep()
        var tries = 0
        while (found == null && tries++ < 200) {
            Thread.sleep(25)
            settle()
            found = robotStep()
        }
        val stepNode = found ?: error("nenhum botão 'Ligar o robô no WhatsApp, pendente' na tela; tem: ${texts(activity)}")
        check(stepNode.config[SemanticsActions.OnClick].action!!.invoke()) {
            "o botão 'Ligar o robô no WhatsApp, pendente' recusou o toque"
        }
        settle()
        activity.shows("Novo cliente")
        activity.showsUnmerged("André Souza")
        activity.shows(*barLabels.toTypedArray())
        activity.doesNotShow("Vamos preparar seu salão", "Para o robô funcionar")
        assertEquals("Clientes", activity.abaEscolhida())
        assertEquals("a Orientação abre Clientes comum, sem filtro de Com você", true, activity.filtroEscolhido("Todos"))
    }

    // ---- O que o painel Conversas fazia e continua valendo em Clientes ------------------------------------------------

    @Test
    fun `resolver in clientes with the device not activated goes to ativacao and does not loop back`() {
        // Era o teste "Ativar o aparelho do guia aberto pela Conversas vai à Ativação em vez de girar".
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        try {
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.operationalEnabled = true
            settings.setListenerConnected(true)

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            activity.shows("Falta ativar este aparelho na Instalação.", "Resolver")
            activity.click("Resolver")
            activity.shows("Ativação", "Código deste aparelho")
            activity.doesNotShow("Falta ativar este aparelho na Instalação.")
            activity.doesNotShow(*barLabels.toTypedArray())
        } finally {
            settings.setListenerConnected(false)
        }
    }

    @Test
    fun `clientes shows conferindo before the first activation read, reads off the main thread and refreshes on resume`() {
        // Era o teste "Conversas mostra Conferindo antes da primeira leitura e atualiza na hora ao voltar".
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val leituraComecou = CountDownLatch(1)
        val podeTerminar = CountDownLatch(1)
        val leituraNaThreadPrincipal = AtomicBoolean(false)
        var pastaDeChaves: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            pastaDeChaves = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val chaves = TestKeys(pastaDeChaves)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val token = chaves.issuer().issue(deviceId)
            val controlador = ActivationController(
                store = object : ActivationStore {
                    override fun read(): String? {
                        leituraNaThreadPrincipal.set(Looper.getMainLooper().thread == Thread.currentThread())
                        leituraComecou.countDown()
                        podeTerminar.await(5, TimeUnit.SECONDS)
                        return token
                    }

                    override fun write(value: String) = Unit
                    override fun clear() = Unit
                },
                verifier = chaves.verifier,
                deviceId = { deviceId },
            )
            ActivationRuntime.setForTest(controlador)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            val info = PackageInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
                applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
            }
            shadowOf(context.packageManager).installPackage(info)
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(true)

            val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            assertTrue("a primeira leitura da ativação começa em segundo plano", leituraComecou.await(2, TimeUnit.SECONDS))
            assertFalse("a leitura da ativação não pode rodar na thread principal", leituraNaThreadPrincipal.get())

            // Enquanto a 1ª leitura não termina: estado neutro, sem piscar "falta ativar" nem "Robô ligado".
            activity.shows("Conferindo…")
            activity.doesNotShow("Falta ativar este aparelho na Instalação.", "Resolver", "Robô ligado", "Desligar o robô")
            val chaveEnquantoConfere = roots(activity).flatMap { it.walk().toList() }.first { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.Off, chaveEnquantoConfere.config[SemanticsProperties.ToggleableState])
            assertTrue(chaveEnquantoConfere.config.contains(SemanticsProperties.Disabled))

            podeTerminar.countDown()
            activity.shows("Robô ligado")
            activity.doesNotShow("Conferindo…", "Falta ativar este aparelho na Instalação.")
            val chaveLigada = roots(activity).flatMap { it.walk().toList() }.first { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.On, chaveLigada.config[SemanticsProperties.ToggleableState])
            assertFalse(chaveLigada.config.contains(SemanticsProperties.Disabled))

            // Ao voltar do segundo plano (RESUMED) relê na hora, sem esperar o ciclo de 1,5 s.
            controller!!.pause(); settle()
            settings.paused = true
            controller!!.resume(); settle()
            var tentativas = 0
            while (texts(activity).none { it.contains("Robô desligado para todos") } && tentativas++ < 20) {
                Thread.sleep(25)
                settle()
            }
            assertTrue(
                "ao voltar para RESUMED o estado do robô atualiza na hora; tem: ${texts(activity)}",
                texts(activity).any { it.contains("Robô desligado para todos") },
            )
        } finally {
            podeTerminar.countDown()
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            pastaDeChaves?.deleteRecursively()
        }
    }

    @Test
    fun `double tap on the confirmations of corrigir and bloquear in clientes acts once and does not crash`() {
        // Era o teste "toque duplo nos diálogos Trocar cliente, Separar e Bloquear não derruba". O trava-toque agora é o
        // `execute` do host (OperationalApp), que descarta a segunda gravação enquanto a primeira roda.
        val idChat = "wa:" + "7".repeat(56) + "aaaaaaaa"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Lucas", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c2", "Pedro", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idChat, "Lucas Zap", "c1", paused = false, lastSeenAt = System.currentTimeMillis() - 60_000L))
        }
        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.showsUnmerged("Lucas", "Pedro")

        // 1) Toque duplo em "Confirmar" do É outro cliente.
        activity.clickLinha("Lucas")
        activity.shows("Aparece como")
        val corrigirOutro = roots(activity).asReversed().flatMap { it.walk().toList() }.first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Corrigir conversa Lucas Zap")
        }
        check(corrigirOutro.config[SemanticsActions.OnClick].action!!.invoke()) { "Corrigir recusou o toque" }
        settle()
        activity.click("É outro cliente")
        activity.shows("Pedro", "Confirmar")
        activity.click("Pedro")
        activity.tocarDuasVezes("Confirmar")
        val religada = awaitDb({ db.dao().messagingBinding(idChat) }, { it?.clientId == "c2" })
        assertEquals("c2", religada?.clientId)
        assertEquals("o cliente antigo continua existindo", true, runBlocking { db.dao().client("c1") != null })

        // 2) Toque duplo em "Separar".
        var tentativas = 0
        while (texts(activity).any { it == "Corrigir conversa" } && tentativas++ < 40) { Thread.sleep(25); settle() }
        activity.clickLinha("Pedro")
        activity.shows("Aparece como")
        val corrigirSeparar = roots(activity).asReversed().flatMap { it.walk().toList() }.first { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Corrigir conversa Lucas Zap")
        }
        check(corrigirSeparar.config[SemanticsActions.OnClick].action!!.invoke()) { "Corrigir recusou o toque" }
        settle()
        activity.click("Separar de Pedro")
        activity.shows("Separar")
        activity.tocarDuasVezes("Separar")
        val separada = awaitDb({ db.dao().messagingBinding(idChat) }, { it?.clientId == null })
        assertNull(separada?.clientId)
        assertFalse(separada?.blocked == true)

        // 3) Toque duplo em "Bloquear" (agora é alguém que não é cliente).
        tentativas = 0
        while (texts(activity).any { it == "Corrigir conversa" || it == "Separar" } && tentativas++ < 40) { Thread.sleep(25); settle() }
        activity.shows("Pessoas sem cadastro")
        activity.click("Pessoas sem cadastro")
        repeat(2) { settle() }
        activity.showsUnmerged("Lucas Zap")
        activity.clickLinha("Lucas Zap")
        activity.shows("Bloquear")
        activity.click("Bloquear")
        activity.shows("Bloquear Lucas Zap?")
        activity.tocarDuasVezes("Bloquear")
        val bloqueada = awaitDb({ db.dao().messagingBinding(idChat) }, { it?.blocked == true })
        assertTrue(bloqueada?.blocked == true)
    }
}
