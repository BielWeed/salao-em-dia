package com.barberflow.app.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class OperationalConversationsPanelTest : ShellHarness() {

    private fun installFakeWhatsAppBusiness(context: Context) {
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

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

    private fun ShellTestActivity.clickByContentDescription(description: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")
        val ret = node.config[SemanticsActions.OnClick].action!!.invoke()
        check(ret) { "o botão '$description' recusou o toque" }
        settle()
    }

    @Test
    fun `conversas screen is simple shows summary badges collapsed blocked section hides technical copy and dismisses banner`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idActive = "wa:" + "1".repeat(56) + "0314adc9"
        val idOwner = "wa:" + "2".repeat(56) + "deadbeef"
        val idLoop = "wa:" + "3".repeat(56) + "cafebabe"
        val idBlocked = "wa:" + "4".repeat(56) + "feedface"
        val fiveMinutesAgo = System.currentTimeMillis() - 5 * 60_000L
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Lucas", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c2", "Rafael", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c3", "Contato Bot", "", source = "whatsapp", nameConfirmed = false))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idActive, "Lucas Zap", "c1", paused = false, lastSeenAt = fiveMinutesAgo))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idOwner, "Rafael Zap", "c2", paused = true, lastSeenAt = 300))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idLoop, "Bot Externo", "c3", paused = true, lastSeenAt = 200, invalidStreak = 3))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idBlocked, "Spam Comercial", null, paused = true, lastSeenAt = 100, blocked = true))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows(
            "Conversas",
            "Robô respondendo",
            "Ligar o robô",
            "Agora o robô responde todo mundo. Bloqueie aqui quem não é cliente.",
            "Entendi",
            "Lucas",
            "Última mensagem há 5 min",
            "Robô atendendo",
            "Rafael",
            "Você assumiu",
            "Bot Externo",
            "Precisa de você",
            "Devolver ao robô",
            "Bloqueados",
            "1 pessoa bloqueada",
        )

        // Seção Bloqueados nasce recolhida.
        activity.doesNotShow("Spam Comercial", "Bloqueado", "Desbloquear")

        val allTexts = texts(activity).joinToString("\n")
        assertFalse("Não deve exibir texto técnico de validação física", allTexts.contains("Validação física", ignoreCase = true))
        assertFalse("Não deve exibir texto técnico de metadados", allTexts.contains("metadados", ignoreCase = true))
        assertFalse("Não deve exibir texto antigo de consentimento", allTexts.contains("Autorizo observar conversas", ignoreCase = true))
        assertFalse("Não deve exibir código interno da conversa", allTexts.contains("0314adc9"))
        assertFalse("Não deve exibir código interno de conversa pausada", allTexts.contains("deadbeef"))

        // Expandir Bloqueados mostra o contato bloqueado e o botão Desbloquear.
        activity.click("Bloqueados")
        activity.shows("Spam Comercial", "Bloqueado", "Desbloquear")

        activity.click("Entendi")
        activity.doesNotShow("Agora o robô responde todo mundo. Bloqueie aqui quem não é cliente.")
        assertTrue(context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).getBoolean("everyone_banner_dismissed", false))
    }

    @Test
    fun `tapping Bloquear in card menu opens confirmation and only blocks after confirming`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idOwner = "wa:" + "2".repeat(56) + "deadbeef"
        runBlocking {
            db.dao().saveClient(ClientEntity("c2", "Rafael", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idOwner, "Rafael Zap", "c2", paused = true, lastSeenAt = 300))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows("Rafael", "Você assumiu", "Devolver ao robô")

        // Abre o menu de três pontinhos do cartão e escolhe Bloquear.
        activity.clickByContentDescription("Mais opções de Rafael")
        activity.shows("Trocar cliente", "Bloquear")
        activity.click("Bloquear")

        // Mostra a confirmação e ainda NÃO bloqueia no banco.
        activity.shows(
            "Bloquear Rafael?",
            "O robô não vai mais responder essa pessoa. Você pode desbloquear depois.",
            "Cancelar",
            "Bloquear",
        )
        assertFalse(
            "Tocar em Bloquear no menu não pode bloquear antes da confirmação",
            runBlocking { db.dao().messagingBinding(idOwner)?.blocked } == true,
        )

        // Cancelar mantém desbloqueado.
        activity.click("Cancelar")
        activity.doesNotShow("Bloquear Rafael?")
        assertFalse(
            "Cancelar a confirmação deve manter a conversa desbloqueada",
            runBlocking { db.dao().messagingBinding(idOwner)?.blocked } == true,
        )

        // Abre novamente o menu, escolhe Bloquear e confirma.
        activity.clickByContentDescription("Mais opções de Rafael")
        activity.click("Bloquear")
        activity.shows("Bloquear Rafael?")
        activity.click("Bloquear")

        val updated = awaitDb({ db.dao().messagingBinding(idOwner) }, { it?.blocked == true })
        assertTrue("Confirmar no diálogo deve bloquear a conversa no banco", updated?.blocked == true)
        activity.shows("Conversa bloqueada.", "Bloqueados")
    }

    @Test
    fun `empty conversas screen shows friendly empty state`() {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows(
            "Robô respondendo",
            "Robô atendendo",
            "Você assumiu",
            "Precisa de você",
            "Quando alguém escrever no WhatsApp Business, aparece aqui.",
        )
    }

    @Test
    fun `two conversations on the same client show needs-you guidance and menu separates after confirmation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idFirst = "wa:" + "5".repeat(56) + "11111111"
        val idSecond = "wa:" + "6".repeat(56) + "22222222"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Carlos", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idFirst, "João Zap", "c1", paused = false, lastSeenAt = 500))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idSecond, "Carlos Zap", "c1", paused = false, lastSeenAt = 400))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        val sharedNotice = "Duas conversas estão no mesmo cliente. Toque em ⋮ e escolha \"Separar\" numa delas."
        activity.shows(
            "Carlos",
            "WhatsApp: João Zap",
            "Precisa de você",
            sharedNotice,
            "Devolver ao robô",
        )

        // Tentar devolver ao robô antes de separar orienta a usar "Separar do cliente".
        activity.click("Devolver ao robô")
        activity.shows("Use \"Separar do cliente\" para o robô cadastrar essa pessoa de novo.")

        // Menu ⋮ mostra "Separar do cliente", que abre confirmação antes de mexer no banco.
        activity.clickByContentDescription("Mais opções de Carlos")
        activity.shows("Trocar cliente", "Separar do cliente", "Bloquear")
        activity.click("Separar do cliente")
        activity.shows(
            "Separar João Zap do cadastro Carlos?",
            "Os horários continuam no cadastro Carlos. Na próxima mensagem, o robô pergunta o nome dessa pessoa e cria um cadastro novo para ela.",
            "Cancelar",
            "Separar",
        )
        assertEquals(
            "Abrir confirmação não pode separar antes de confirmar",
            "c1",
            runBlocking { db.dao().messagingBinding(idFirst)?.clientId },
        )

        // Cancelar preserva o vínculo.
        activity.click("Cancelar")
        activity.doesNotShow("Separar João Zap do cadastro Carlos?")
        assertEquals("c1", runBlocking { db.dao().messagingBinding(idFirst)?.clientId })

        // Confirmar separa apenas esta conversa, deixa ativa e resolve o conflito da outra.
        activity.clickByContentDescription("Mais opções de Carlos")
        activity.click("Separar do cliente")
        activity.shows("Separar João Zap do cadastro Carlos?")
        activity.click("Separar")

        val updatedFirst = awaitDb({ db.dao().messagingBinding(idFirst) }, { it?.clientId == null })
        assertNull(updatedFirst?.clientId)
        assertFalse(updatedFirst?.paused == true)
        assertFalse(updatedFirst?.blocked == true)
        assertEquals("c1", runBlocking { db.dao().messagingBinding(idSecond)?.clientId })
        assertTrue(runBlocking { db.dao().client("c1") != null })

        activity.shows("Conversa separada do cliente.", "Bloquear")
        activity.doesNotShow(sharedNotice, "WhatsApp: João Zap", "Devolver ao robô")
    }

    private fun ShellTestActivity.doubleTapButton(label: String) {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; tem: ${texts(this)}")
        val action = node.config[SemanticsActions.OnClick].action!!
        action.invoke()
        // Segundo toque imediato no mesmo quadro, antes da recomposição.
        action.invoke()
        settle()
    }

    @Test
    fun `double tap on Trocar cliente, Separar and Bloquear confirmation dialogs does not crash`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idChat = "wa:" + "7".repeat(56) + "aaaaaaaa"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Lucas", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c2", "Pedro", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idChat, "Lucas Zap", "c1", paused = false, lastSeenAt = 500))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows("Lucas")

        // 1) Toque duplo em "Confirmar" do diálogo "Trocar cliente"
        activity.clickByContentDescription("Mais opções de Lucas")
        activity.click("Trocar cliente")
        activity.shows("Trocar cliente", "Pedro", "Confirmar")
        activity.click("Pedro")
        activity.doubleTapButton("Confirmar")
        val relinked = awaitDb({ db.dao().messagingBinding(idChat) }, { it?.clientId == "c2" })
        assertEquals("c2", relinked?.clientId)
        activity.shows("Cliente da conversa atualizado.")
        // The list comes from a Room flow on another thread: wait until the card shows the new client.
        activity.shows("Pedro")

        // 2) Toque duplo em "Separar" do diálogo de separação
        activity.clickByContentDescription("Mais opções de Pedro")
        activity.click("Separar do cliente")
        activity.shows("Separar Lucas Zap do cadastro Pedro?", "Separar")
        activity.doubleTapButton("Separar")
        val separated = awaitDb({ db.dao().messagingBinding(idChat) }, { it?.clientId == null })
        assertNull(separated?.clientId)
        activity.shows("Conversa separada do cliente.")
        // Same Room flow: wait until the card no longer carries the old client before opening the next dialog.
        var tries = 0
        while (texts(activity).any { it.contains("Pedro") } && tries++ < 40) { Thread.sleep(25); settle() }
        activity.doesNotShow("Pedro")

        // 3) Toque duplo em "Bloquear" do diálogo de bloqueio
        activity.click("Bloquear")
        activity.shows("Bloquear Lucas Zap?", "Bloquear")
        activity.doubleTapButton("Bloquear")
        val blocked = awaitDb({ db.dao().messagingBinding(idChat) }, { it?.blocked == true })
        assertTrue(blocked?.blocked == true)
        activity.shows("Conversa bloqueada.")
    }

    @Test
    fun `Ativar o aparelho from robot guide opened via Conversas navigates to Activation instead of looping`() {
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

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
            activity.shows("Robô respondendo", "Falta ativar este aparelho na Instalação.", "Ligar o robô")

            activity.click("Ligar o robô")
            activity.shows("Ligar o robô do WhatsApp", "Ative o aparelho primeiro", "Ativar o aparelho")

            activity.click("Ativar o aparelho")
            activity.shows("Ativação", "Código deste aparelho")
            activity.doesNotShow("Robô respondendo")
        } finally {
            settings.setListenerConnected(false)
        }
    }

    @Test
    fun `robot switch in Conversas is disabled without prerequisites and offers Pausar robo agora when unpaused`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        settings.operationalEnabled = false
        settings.paused = false

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows("Robô respondendo", "Pausar robô agora")

        val switchNode = roots(activity).flatMap { it.walk().toList() }
            .single { it.config.contains(SemanticsProperties.ToggleableState) }
        assertEquals(ToggleableState.Off, switchNode.config[SemanticsProperties.ToggleableState])
        assertTrue(
            "sem pré-requisitos o interruptor deve ficar desabilitado",
            switchNode.config.contains(SemanticsProperties.Disabled),
        )

        activity.click("Pausar robô agora")
        activity.shows("Robô pausado.")
        assertTrue("tocar em Pausar robô agora deve gravar paused = true", settings.paused)
        activity.doesNotShow("Pausar robô agora")
    }

    @Test
    fun `turning on robot in Conversas while listener is disconnected warns instead of showing switch on`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
            }
            ActivationRuntime.setForTest(activationController)

            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            installFakeWhatsAppBusiness(context)
            settings.operationalEnabled = true
            settings.paused = true
            settings.setListenerConnected(false)

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
            activity.shows("Robô respondendo", "Pausado — ninguém recebe resposta")

            val switchBefore = roots(activity).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.Off, switchBefore.config[SemanticsProperties.ToggleableState])
            assertFalse(switchBefore.config.contains(SemanticsProperties.Disabled))

            switchBefore.config[SemanticsActions.OnClick].action!!.invoke()
            settle()

            activity.shows(
                "Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”.",
                "Pausar robô agora",
            )
            activity.doesNotShow("Robô ligado para todo mundo.")

            val switchAfter = roots(activity).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.Off, switchAfter.config[SemanticsProperties.ToggleableState])
            assertTrue(
                "sem serviço conectado o interruptor em Conversas não pode ficar ligado ou habilitado",
                switchAfter.config.contains(SemanticsProperties.Disabled),
            )
        } finally {
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test
    fun `conversas shows neutral Conferindo state before first activation read and refreshes immediately on resume`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val readStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val readRanOnMainThread = AtomicBoolean(false)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val token = keys.issuer().issue(deviceId)
            val activationController = ActivationController(
                store = object : ActivationStore {
                    override fun read(): String? {
                        readRanOnMainThread.set(Looper.getMainLooper().thread == Thread.currentThread())
                        readStarted.countDown()
                        allowFinish.await(5, TimeUnit.SECONDS)
                        return token
                    }

                    override fun write(value: String) = Unit
                    override fun clear() = Unit
                },
                verifier = keys.verifier,
                deviceId = { deviceId },
            )
            ActivationRuntime.setForTest(activationController)

            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            installFakeWhatsAppBusiness(context)
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(true)

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
            assertTrue("primeira leitura da ativação deve iniciar em background", readStarted.await(2, TimeUnit.SECONDS))
            assertFalse("leitura da ativação não pode rodar na thread principal", readRanOnMainThread.get())

            // Enquanto a 1ª leitura não termina: cartão neutro ("Conferindo…"), sem piscar falta de ativação nem "Pausar robô agora".
            activity.shows("Robô respondendo", "Conferindo…")
            activity.doesNotShow(
                "Falta ativar este aparelho na Instalação.",
                "Pausar robô agora",
                "Ligar o robô",
            )
            val switchWhileChecking = roots(activity).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.Off, switchWhileChecking.config[SemanticsProperties.ToggleableState])
            assertTrue(switchWhileChecking.config.contains(SemanticsProperties.Disabled))

            allowFinish.countDown()
            activity.shows("Respondendo quem escrever")
            activity.doesNotShow(
                "Conferindo…",
                "Falta ativar este aparelho na Instalação.",
                "Pausar robô agora",
            )
            val switchActive = roots(activity).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.On, switchActive.config[SemanticsProperties.ToggleableState])
            assertFalse(switchActive.config.contains(SemanticsProperties.Disabled))

            // Ao voltar do segundo plano (RESUMED), relê na hora sem esperar o delay de 1,5 s.
            controller!!.pause(); settle()
            settings.paused = true
            controller!!.resume(); settle()

            var tries = 0
            while (texts(activity).none { it.contains("Pausado — ninguém recebe resposta") } && tries++ < 20) {
                Thread.sleep(25)
                settle()
            }
            assertTrue(
                "ao voltar para RESUMED o status deve atualizar na hora; tem: ${texts(activity)}",
                texts(activity).any { it.contains("Pausado — ninguém recebe resposta") },
            )
        } finally {
            allowFinish.countDown()
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test
    fun `settings shortcuts catching SecurityException keep Conversas alive and show specific fallback guidance`() {
        val previousLauncher = settingsActivityLauncher
        try {
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }

            val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
            activity.shows("Abrir acesso a notificações", "Abrir informações do app")

            activity.click("Abrir informações do app")
            assertFalse(activity.isFinishing)
            activity.shows("Não foi possível abrir as informações do app. Abra Configurações › Apps › Salão em Dia.")
            activity.doesNotShow(
                "Não foi possível abrir. Abra as Configurações do celular e procure “Acesso a notificações”.",
                "Abra as Configurações do celular e procure “Acesso a notificações”.",
            )

            activity.click("Abrir acesso a notificações")
            assertFalse(activity.isFinishing)
            activity.shows("Não foi possível abrir. Abra as Configurações do celular e procure “Acesso a notificações”.")
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    private fun ShellTestActivity.buttonsByLabel(label: String): List<SemanticsNode> =
        roots(this).asReversed().flatMap { it.walk().toList() }.filter { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        }

    private fun ShellTestActivity.buttonByContentDescription(description: String): SemanticsNode =
        roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(description) }
        } ?: error("nenhum botão com descrição '$description' na tela; textos: ${texts(this)}")

    @Test
    fun `reordering active and blocked conversations preserves card identity and applies action to the right conversation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idAlice = "wa:" + "a".repeat(56) + "11111111"
        val idBruno = "wa:" + "b".repeat(56) + "22222222"
        val idSpam1 = "wa:" + "c".repeat(56) + "33333333"
        val idSpam2 = "wa:" + "d".repeat(56) + "44444444"
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Alice", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c2", "Bruno", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idAlice, "Alice Zap", "c1", paused = true, lastSeenAt = 500))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idBruno, "Bruno Zap", "c2", paused = true, lastSeenAt = 300))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idSpam1, "Spam Um", null, paused = true, lastSeenAt = 200, blocked = true))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idSpam2, "Spam Dois", null, paused = true, lastSeenAt = 100, blocked = true))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows("Alice", "Bruno", "Devolver ao robô", "Bloqueados")
        val initialTexts = texts(activity)
        assertTrue(initialTexts.indexOf("Alice") in 0 until initialTexts.indexOf("Bruno"))

        val activeButtonsBefore = activity.buttonsByLabel("Devolver ao robô")
        assertEquals(2, activeButtonsBefore.size)
        val aliceButtonId = activeButtonsBefore[0].id
        val brunoButtonId = activeButtonsBefore[1].id
        assertNotEquals(aliceButtonId, brunoButtonId)
        val aliceMenuId = activity.buttonByContentDescription("Mais opções de Alice").id
        val brunoMenuId = activity.buttonByContentDescription("Mais opções de Bruno").id
        assertNotEquals(aliceMenuId, brunoMenuId)

        // Bruno recebe nova mensagem e sobe para o topo (ORDER BY lastSeenAt DESC).
        runBlocking {
            db.dao().saveMessagingBinding(MessagingBindingEntity(idBruno, "Bruno Zap", "c2", paused = true, lastSeenAt = 900))
        }
        var activeTries = 0
        while (activeTries++ < 40) {
            val on = texts(activity)
            val brunoIdx = on.indexOf("Bruno")
            val aliceIdx = on.indexOf("Alice")
            if (brunoIdx >= 0 && aliceIdx >= 0 && brunoIdx < aliceIdx) break
            Thread.sleep(25)
            settle()
        }
        val reorderedTexts = texts(activity)
        assertTrue(
            "Bruno deveria aparecer antes de Alice após reordenação; tem: $reorderedTexts",
            reorderedTexts.indexOf("Bruno") in 0 until reorderedTexts.indexOf("Alice"),
        )

        val activeButtonsAfter = activity.buttonsByLabel("Devolver ao robô")
        assertEquals(2, activeButtonsAfter.size)
        assertEquals("Botão da 1ª posição deve acompanhar Bruno", brunoButtonId, activeButtonsAfter[0].id)
        assertEquals("Botão da 2ª posição deve acompanhar Alice", aliceButtonId, activeButtonsAfter[1].id)
        assertEquals(
            "Menu ⋮ de Alice deve manter a identidade da conversa após reordenar",
            aliceMenuId,
            activity.buttonByContentDescription("Mais opções de Alice").id,
        )
        assertEquals(
            "Menu ⋮ de Bruno deve manter a identidade da conversa após reordenar",
            brunoMenuId,
            activity.buttonByContentDescription("Mais opções de Bruno").id,
        )

        val aliceButtonAfter = activeButtonsAfter.single { it.id == aliceButtonId }
        assertTrue(aliceButtonAfter.config[SemanticsActions.OnClick].action!!.invoke())
        settle()

        val aliceAfter = awaitDb({ db.dao().messagingBinding(idAlice) }, { it?.paused == false })
        assertFalse("Devolver ao robô deve agir sobre Alice", aliceAfter?.paused == true)
        assertTrue("Bruno deve permanecer pausado", runBlocking { db.dao().messagingBinding(idBruno)?.paused } == true)
        activity.shows("Conversa devolvida ao robô.")
        settle()

        // Mesmo teste para a seção Bloqueados (blockedConversations.forEach).
        activity.click("Bloqueados")
        activity.shows("Spam Um", "Spam Dois", "Desbloquear")
        val initialBlockedTexts = texts(activity)
        assertTrue(initialBlockedTexts.indexOf("Spam Um") in 0 until initialBlockedTexts.indexOf("Spam Dois"))

        val blockedButtonsBefore = activity.buttonsByLabel("Desbloquear")
        assertEquals(2, blockedButtonsBefore.size)
        val spam1ButtonId = blockedButtonsBefore[0].id
        val spam2ButtonId = blockedButtonsBefore[1].id
        assertNotEquals(spam1ButtonId, spam2ButtonId)

        runBlocking {
            db.dao().saveMessagingBinding(MessagingBindingEntity(idSpam2, "Spam Dois", null, paused = true, lastSeenAt = 600, blocked = true))
        }
        var blockedTries = 0
        while (blockedTries++ < 40) {
            val on = texts(activity)
            val twoIdx = on.indexOf("Spam Dois")
            val oneIdx = on.indexOf("Spam Um")
            if (twoIdx >= 0 && oneIdx >= 0 && twoIdx < oneIdx) break
            Thread.sleep(25)
            settle()
        }
        val reorderedBlockedTexts = texts(activity)
        assertTrue(
            "Spam Dois deveria aparecer antes de Spam Um após reordenação; tem: $reorderedBlockedTexts",
            reorderedBlockedTexts.indexOf("Spam Dois") in 0 until reorderedBlockedTexts.indexOf("Spam Um"),
        )

        val blockedButtonsAfter = activity.buttonsByLabel("Desbloquear")
        assertEquals(2, blockedButtonsAfter.size)
        assertEquals("Botão Desbloquear da 1ª posição deve acompanhar Spam Dois", spam2ButtonId, blockedButtonsAfter[0].id)
        assertEquals("Botão Desbloquear da 2ª posição deve acompanhar Spam Um", spam1ButtonId, blockedButtonsAfter[1].id)

        var enabledTries = 0
        while (
            activity.buttonsByLabel("Desbloquear").single { it.id == spam1ButtonId }.config.contains(SemanticsProperties.Disabled) &&
            enabledTries++ < 20
        ) {
            Thread.sleep(25)
            settle()
        }
        val spam1ButtonAfter = activity.buttonsByLabel("Desbloquear").single { it.id == spam1ButtonId }
        assertTrue(spam1ButtonAfter.config[SemanticsActions.OnClick].action!!.invoke())
        settle()

        val spam1After = awaitDb({ db.dao().messagingBinding(idSpam1) }, { it?.blocked == false })
        assertFalse("Desbloquear deve agir sobre Spam Um", spam1After?.blocked == true)
        assertTrue("Spam Dois deve permanecer bloqueado", runBlocking { db.dao().messagingBinding(idSpam2)?.blocked } == true)
        activity.shows("Conversa desbloqueada.")
    }

    @Test
    fun `Trocar cliente dialog in Conversas orders clients in pt-BR alphabetical order`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("conversas_ui", Context.MODE_PRIVATE).edit().clear().commit()
        val idChat = "wa:" + "e".repeat(56) + "12345678"
        val expectedOrder = listOf("ana", "Átila", "Carlos", "Érico", "Zélia")
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Carlos", "", source = "whatsapp", nameConfirmed = true))
            db.dao().saveClient(ClientEntity("c2", "Zélia", ""))
            db.dao().saveClient(ClientEntity("c3", "ana", ""))
            db.dao().saveClient(ClientEntity("c4", "Átila", ""))
            db.dao().saveClient(ClientEntity("c5", "Érico", ""))
            db.dao().saveMessagingBinding(MessagingBindingEntity(idChat, "Carlos Zap", "c1", paused = true, lastSeenAt = 500))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
        activity.shows("Carlos")
        activity.clickByContentDescription("Mais opções de Carlos")
        activity.click("Trocar cliente")
        activity.shows(
            "Escolha qual cliente cadastrado corresponde a esta conversa.",
            "ana",
            "Átila",
            "✓ Carlos",
            "Érico",
            "Zélia",
        )

        val dialogTexts = roots(activity).last().walk().toList()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        val visibleOrder = dialogTexts
            .map { it.removePrefix("✓ ").substringBefore(" · ") }
            .filter { it in expectedOrder }
        assertEquals("esperava clientes em ordem alfabética pt-BR no Trocar cliente", expectedOrder, visibleOrder)
    }
}
