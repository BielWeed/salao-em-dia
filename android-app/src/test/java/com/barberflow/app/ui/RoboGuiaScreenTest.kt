package com.barberflow.app.ui

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_MARKET_URI
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PLAY_WEB_URI
import com.barberflow.app.instalacao.abrirLojaWhatsAppBusiness
import com.barberflow.app.instalacao.isWhatsAppBusinessInstalled
import com.barberflow.app.instalacao.roboGuiaAntesDeLigarHook
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.licensing.LicenseVerifier
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.KeepAliveSnapshot
import com.barberflow.app.messaging.LIGAR_ROBO_DESCONECTADO_MESSAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.robotSdkIntProvider
import com.barberflow.app.ui.DOUBLE_TAP_GUARD_MS
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class RoboGuiaScreenTest : ShellHarness() {
    // Evita que o loop infinito do CircularProgressIndicator do passo 3 estoure o heap/timeout no Robolectric.
    override val semAnimacao = true

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun ShellTestActivity.awaitNotShowing(vararg unexpected: String) {
        var on = texts(this)
        var tries = 0
        while (unexpected.any { text -> on.any { it == text } } && tries++ < 40) {
            Thread.sleep(25)
            settle()
            on = texts(this)
        }
        doesNotShow(*unexpected)
    }

    private fun installFakePackage(context: Context, packageName: String, enabled: Boolean = true) {
        val info = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                this.enabled = enabled
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    @Test(timeout = 30_000)
    fun `robot guide shows dedicated number card and install button when WhatsApp Business is missing with market to web fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows(
            "Use um número só do salão",
            "Use um chip só do salão, não o seu número pessoal",
            "Para o WhatsApp confiar no número",
            "Instalar WhatsApp Business",
        )

        activity.click("Instalar WhatsApp Business")
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("Tocar em Instalar WhatsApp Business deve abrir a loja", started)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(WHATSAPP_BUSINESS_MARKET_URI, started.dataString)

        // Sem app para atender market://, deve cair para o link web da Play Store.
        val triedIntents = mutableListOf<Intent>()
        val noMarketWrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                triedIntents += intent
                if (intent.data?.scheme == "market") {
                    throw ActivityNotFoundException("Sem loja instalada")
                }
            }
        }
        assertTrue(abrirLojaWhatsAppBusiness(noMarketWrapper))
        assertEquals(2, triedIntents.size)
        assertEquals(Intent.ACTION_VIEW, triedIntents[0].action)
        assertEquals(WHATSAPP_BUSINESS_MARKET_URI, triedIntents[0].dataString)
        assertEquals(Intent.ACTION_VIEW, triedIntents[1].action)
        assertEquals(WHATSAPP_BUSINESS_PLAY_WEB_URI, triedIntents[1].dataString)

        // Quando nenhuma activity responde nem a market:// nem a https://, devolve false sem lançar exceção.
        val noHandlerWrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException("Nenhuma activity disponível")
            }
        }
        assertFalse(abrirLojaWhatsAppBusiness(noHandlerWrapper))
    }

    @Test(timeout = 30_000)
    fun `robot guide shows dedicated number card and hides install button when WhatsApp Business is installed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
        assertTrue(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows(
            "Use um número só do salão",
            "Use um chip só do salão, não o seu número pessoal",
            "Para o WhatsApp confiar no número",
        )
        activity.doesNotShow("Instalar WhatsApp Business")
    }

    @Test(timeout = 30_000)
    fun `regular WhatsApp package does not satisfy WhatsApp Business check and still shows install button`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakePackage(context, "com.whatsapp")
        assertFalse(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Use um número só do salão", "Instalar WhatsApp Business")
    }

    @Test(timeout = 30_000)
    fun `disabled WhatsApp Business package does not count as installed and still shows install button`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE, enabled = false)
        assertFalse(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Use um número só do salão", "Instalar WhatsApp Business")
    }

    @Test(timeout = 30_000)
    fun `without WhatsApp Business robot guide hides Pronto banner and Hoje shows install warning instead of green`() {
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
                // Cadastro completo: sem serviço, equipe ou jornada, Hoje mostra a falta no lugar de "Robô respondendo".
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            }
            ActivationRuntime.setForTest(activationController)

            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.operationalEnabled = true
            settings.paused = false
            settings.setListenerConnected(true)

            assertFalse(isWhatsAppBusinessInstalled(context))

            val guideWithoutBusiness = launch(AppNavigationState().navigate(Destination.RoboGuia))
            guideWithoutBusiness.shows(
                "Instale o WhatsApp Business para o robô responder",
                "Instalar WhatsApp Business",
            )
            guideWithoutBusiness.doesNotShow("Pronto! O robô está respondendo seus clientes.")

            val hojeWithoutBusiness = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
            hojeWithoutBusiness.shows("Instale o WhatsApp Business para o robô responder", "Instalar")
            hojeWithoutBusiness.doesNotShow("Robô respondendo no WhatsApp")

            installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
            assertTrue(isWhatsAppBusinessInstalled(context))

            val guideWithBusiness = relaunch(AppNavigationState().navigate(Destination.RoboGuia))
            guideWithBusiness.shows("Pronto! O robô está respondendo seus clientes.")
            guideWithBusiness.doesNotShow("Instalar WhatsApp Business")

            val hojeWithBusiness = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
            hojeWithBusiness.shows("Robô respondendo no WhatsApp")
            hojeWithBusiness.doesNotShow("Instale o WhatsApp Business para o robô responder")
        } finally {
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `app details shortcut failing with SecurityException keeps guide alive and points to Apps Salao em Dia`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousLauncher = settingsActivityLauncher
        try {
            settings.operationalEnabled = true
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Passo 2 de 3", "Abrir informações do app")

            activity.click("Abrir informações do app")
            assertFalse(activity.isFinishing)
            activity.shows("Não foi possível abrir as informações do app. Abra Configurações › Apps › Salão em Dia.")
            activity.doesNotShow("Abra as Configurações do celular e procure “Acesso a notificações”.")
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `android 8 disables robot in Clientes RoboGuia Hoje and Onboarding with unsupported message`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousSdkProvider = robotSdkIntProvider
        var keysDir: File? = null
        try {
            robotSdkIntProvider = { 26 }
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            }
            ActivationRuntime.setForTest(activationController)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
            settings.operationalEnabled = true
            settings.setListenerConnected(true)
            settings.paused = true

            // 1) Clientes (era a Conversas): o cartão do robô mostra o aviso, sem Resolver, sem Desligar e sem chave para ligar.
            val conversas = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
            conversas.shows(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            conversas.doesNotShow("Robô ligado", "Resolver", "Ligar o robô", "Desligar o robô")
            assertTrue(
                "Android 8 não oferece chave nenhuma para ligar o robô",
                roots(conversas).flatMap { it.walk().toList() }.none { it.config.contains(SemanticsProperties.ToggleableState) },
            )
            assertTrue("Android 8 não pode deixar gravar paused = false", settings.paused)

            // 2) RoboGuia: mostra mensagem de Android 9+ sem botão "Ligar o robô agora" nem banner verde "Pronto!".
            settings.paused = false
            val guide = relaunch(AppNavigationState().navigate(Destination.RoboGuia))
            guide.shows("Ligar o robô do WhatsApp", "Robô indisponível neste Android", UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            guide.doesNotShow(
                "Ligar o robô agora",
                "Pronto! O robô está respondendo seus clientes.",
                "Aceito",
                "Feito",
            )

            // 3) Hoje: banner mostra UNSUPPORTED_ANDROID_ROBOT_MESSAGE sem "Robô respondendo" nem botão "Ligar".
            val hoje = relaunch(AppNavigationState().navigate(Destination.Tab(MainTab.HOJE)))
            hoje.shows(UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            hoje.doesNotShow("Robô respondendo no WhatsApp", "Robô desligado no WhatsApp", "Ligar")

            // 4) Onboarding: mesmo com os outros 4 passos prontos, passo 5 não marca feito nem mostra botão "Ligar o robô".
            val onboarding = relaunch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.AJUDA)))
            onboarding.shows("4 de 5 prontos", UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            onboarding.doesNotShow("Tudo pronto!", "5 de 5 prontos", "Ligar o robô")
        } finally {
            robotSdkIntProvider = previousSdkProvider
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `android 8 hides continuar configuracao button in Instalacao when only robot is missing without claiming robot ready`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousSdkProvider = robotSdkIntProvider
        var keysDir: File? = null
        try {
            robotSdkIntProvider = { 27 }
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val token = keys.issuer().issue(deviceId)
            ActivationRuntime.setForTest(
                ActivationController(MemoryActivationStore(token), keys.verifier, { deviceId }, MemoryClockStore()),
            )
            shadowOf(context.getSystemService(PowerManager::class.java))
                .setIgnoringBatteryOptimizations(context.packageName, true)

            val instalacao = launch(AppNavigationState().navigate(Destination.Instalacao))
            instalacao.shows(
                "Atenção",
                "Aparelho ativado",
                "Robô indisponível neste Android",
                "Bateria sem restrição",
                UNSUPPORTED_ANDROID_ROBOT_MESSAGE,
            )
            instalacao.doesNotShow(
                "Continuar configuração · falta 1",
                "Configurar tudo",
                "Tudo certo",
                "Robô pronto para ligar",
            )
        } finally {
            robotSdkIntProvider = previousSdkProvider
            ActivationRuntime.resetForTest()
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `step shortcut guidance survives resume and rotation and clears when shortcut opens or step advances`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousLauncher = settingsActivityLauncher
        val fallbackNotificacoes = "Abra as Configurações do celular e procure “Acesso a notificações”."
        val fallbackAppInfo = "Não foi possível abrir as informações do app. Abra Configurações › Apps › Salão em Dia."
        try {
            settings.operationalEnabled = true
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Passo 2 de 3", "Abrir acesso a notificações")

            activity.click("Abrir acesso a notificações")
            activity.shows(fallbackNotificacoes)

            // Voltar das configurações sem resolver o passo 2 preserva o caminho escrito.
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            activity.shows(fallbackNotificacoes)

            // Girar a tela preserva o caminho escrito enquanto o passo 2 continua pendente.
            val rotated = recreateActivity()
            rotated.shows("Passo 2 de 3", fallbackNotificacoes)

            // Quando o atalho abre, o texto de erro some.
            settingsActivityLauncher = { _, _ -> }
            rotated.click("Abrir acesso a notificações")
            rotated.doesNotShow(fallbackNotificacoes)

            // Falha no segundo atalho e o passo muda: o erro some e não volta depois. Muda para o 1, e não para o 3, porque a
            // roda de espera do passo 3 nunca para e trava o relógio do Robolectric.
            settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
            rotated.click("Abrir informações do app")
            rotated.shows(fallbackAppInfo)

            settings.operationalEnabled = false
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            rotated.shows("Passo 1 de 3")
            rotated.doesNotShow(fallbackAppInfo)

            settings.operationalEnabled = true
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            rotated.shows("Passo 2 de 3")
            rotated.doesNotShow(fallbackAppInfo)
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `store guidance survives resume and rotation and clears when store opens or WhatsApp Business is installed`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        val fallbackLoja = "Abra a Play Store e procure “WhatsApp Business”."
        try {
            settingsActivityLauncher = { _, _ -> throw ActivityNotFoundException("sem loja") }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Instalar WhatsApp Business")

            activity.click("Instalar WhatsApp Business")
            activity.shows(fallbackLoja)

            // Voltar sem instalar mantém o caminho escrito.
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            activity.shows(fallbackLoja)

            // Girar a tela mantém o caminho escrito.
            val rotated = recreateActivity()
            rotated.shows("Instalar WhatsApp Business", fallbackLoja)

            // Quando a loja abre, o erro some.
            settingsActivityLauncher = { _, _ -> }
            rotated.click("Instalar WhatsApp Business")
            rotated.doesNotShow(fallbackLoja)

            // Falha de novo e o WhatsApp Business aparece instalado: erro some.
            settingsActivityLauncher = { _, _ -> throw ActivityNotFoundException("sem loja") }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DOUBLE_TAP_GUARD_MS))
            rotated.click("Instalar WhatsApp Business")
            rotated.shows(fallbackLoja)

            installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            rotated.awaitNotShowing("Instalar WhatsApp Business", fallbackLoja)

            val afterRotate = recreateActivity()
            afterRotate.awaitNotShowing("Instalar WhatsApp Business", fallbackLoja)
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `start robot error survives resume and rotation and clears when robot turns on`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val originalKeepAliveEnabled = KeepAlive.enabled
        val originalKeepAliveStarter = KeepAlive.starter
        val originalWatchdogBackground = RobotWatchdog.background
        val originalAntesDeLigarHook = roboGuiaAntesDeLigarHook
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationController(
                MemoryActivationStore(keys.issuer().issue(deviceId)),
                keys.verifier,
                { deviceId },
                MemoryClockStore(),
            )
            runBlocking { activationController.initialize() }
            ActivationRuntime.setForTest(activationController)

            installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.operationalEnabled = true
            settings.paused = true
            settings.setListenerConnected(true)

            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
            KeepAlive.enabled = { false }
            KeepAlive.starter = { _, _ -> }
            RobotWatchdog.background = { it.run() }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

            roboGuiaAntesDeLigarHook = { throw IllegalStateException("falha simulada") }
            activity.click("Ligar o robô agora")
            val erroMensagem = "Não foi possível ligar agora. Tente de novo."
            activity.shows(erroMensagem)
            assertTrue("falha antes de gravar paused=false deve manter o robô pausado", settings.paused)
            roboGuiaAntesDeLigarHook = {}

            // Voltar do segundo plano mantém o erro na tela.
            controller!!.pause(); settle()
            controller!!.resume(); settle()
            activity.shows("Falta só ligar o robô.", erroMensagem)

            // Girar a tela mantém o erro na tela.
            val rotated = recreateActivity()
            rotated.shows("Falta só ligar o robô.", erroMensagem)

            // Tentar de novo com sucesso limpa o erro e liga o robô.
            rotated.click("Ligar o robô agora")
            rotated.shows("Pronto! O robô está respondendo seus clientes.")
            rotated.doesNotShow(erroMensagem)
            assertFalse(settings.paused)
        } finally {
            roboGuiaAntesDeLigarHook = originalAntesDeLigarHook
            KeepAlive.enabled = originalKeepAliveEnabled
            KeepAlive.starter = originalKeepAliveStarter
            RobotWatchdog.background = originalWatchdogBackground
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir?.deleteRecursively()
        }
    }

    private fun ShellTestActivity.isButtonDisabled(label: String): Boolean {
        val node = roots(this).asReversed().flatMap { it.walk().toList() }.firstOrNull { candidate ->
            candidate.config.contains(SemanticsActions.OnClick) &&
                candidate.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")
        return node.config.contains(SemanticsProperties.Disabled)
    }

    @Test(timeout = 30_000)
    fun `rotating while starting robot keeps button disabled until failure then re-enables with error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val originalKeepAliveEnabled = KeepAlive.enabled
        val originalKeepAliveStarter = KeepAlive.starter
        val originalWatchdogBackground = RobotWatchdog.background
        val originalAntesDeLigarHook = roboGuiaAntesDeLigarHook
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var keysDir: File? = null
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationController(
                MemoryActivationStore(keys.issuer().issue(deviceId)),
                keys.verifier,
                { deviceId },
                MemoryClockStore(),
            )
            runBlocking { activationController.initialize() }
            ActivationRuntime.setForTest(activationController)

            installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.operationalEnabled = true
            settings.paused = true
            settings.setListenerConnected(true)

            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
            KeepAlive.enabled = { false }
            KeepAlive.starter = { _, _ -> }
            RobotWatchdog.background = { it.run() }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

            roboGuiaAntesDeLigarHook = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "trava do teste venceu antes de liberar" }
                throw IllegalStateException("falha simulada")
            }
            activity.click("Ligar o robô agora")
            assertTrue("esperava entrar no gancho antes de girar", entered.await(10, TimeUnit.SECONDS))

            val rotated = recreateActivity()
            rotated.shows("Falta só ligar o robô.", "Ligar o robô agora")
            assertTrue(
                "enquanto a gravação corre após girar, o botão continua travado",
                rotated.isButtonDisabled("Ligar o robô agora"),
            )

            release.countDown()
            val erroMensagem = "Não foi possível ligar agora. Tente de novo."
            rotated.shows("Falta só ligar o robô.", erroMensagem)
            var tries = 0
            while (rotated.isButtonDisabled("Ligar o robô agora") && tries++ < 40) {
                Thread.sleep(25)
                settle()
            }
            assertFalse(
                "após falha depois de girar, o botão não pode ficar preso desabilitado",
                rotated.isButtonDisabled("Ligar o robô agora"),
            )
            assertTrue("falha antes de gravar paused=false deve manter o robô pausado", settings.paused)

            roboGuiaAntesDeLigarHook = {}
            rotated.click("Ligar o robô agora")
            rotated.shows("Pronto! O robô está respondendo seus clientes.")
            rotated.doesNotShow(erroMensagem)
            assertFalse(settings.paused)
        } finally {
            release.countDown()
            roboGuiaAntesDeLigarHook = originalAntesDeLigarHook
            KeepAlive.enabled = originalKeepAliveEnabled
            KeepAlive.starter = originalKeepAliveStarter
            RobotWatchdog.background = originalWatchdogBackground
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir?.deleteRecursively()
        }
    }

    private fun prepareReadyToEnableGuide(
        context: Context,
        settings: MessagingSettings,
        keysDir: File,
    ): Triple<String, UUID, LicenseVerifier> {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val token = keys.issuer().issue(deviceId)
        val activationController = ActivationController(
            MemoryActivationStore(token),
            keys.verifier,
            { deviceId },
            MemoryClockStore(),
        )
        runBlocking { activationController.initialize() }
        ActivationRuntime.setForTest(activationController)

        installFakePackage(context, WHATSAPP_BUSINESS_PACKAGE)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        settings.operationalEnabled = true
        settings.paused = true
        settings.setListenerConnected(true)

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        return Triple(token, deviceId, keys.verifier)
    }

    @Test(timeout = 30_000)
    fun `start robot button routes through RobotToggle clearing license flags arming watchdog and running hook before unpause`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val watchState = RobotWatchState(context)
        val originalKeepAliveEnabled = KeepAlive.enabled
        val originalKeepAliveStarter = KeepAlive.starter
        val originalWatchdogBackground = RobotWatchdog.background
        val originalAntesDeLigarHook = roboGuiaAntesDeLigarHook
        val keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val pedidosDeServico = mutableListOf<Intent>()
        val hookCalls = AtomicInteger(0)
        val pausedDuringHook = AtomicReference<Boolean?>(null)
        try {
            prepareReadyToEnableGuide(context, settings, keysDir)
            KeepAlive.enabled = { true }
            RobotWatchdog.background = { it.run() }
            RobotWatchdog.cancel(context)
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = false,
                startRefused = true,
            )
            var snapshotDuringStart: KeepAliveSnapshot? = null
            var alarmsDuringStart = -1
            KeepAlive.starter = { _, intent ->
                snapshotDuringStart = watchState.keepAliveSnapshot()
                alarmsDuringStart = shadowOf(alarmManager).scheduledAlarms.size
                pedidosDeServico += intent
            }
            roboGuiaAntesDeLigarHook = {
                hookCalls.incrementAndGet()
                pausedDuringHook.set(settings.paused)
            }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

            activity.click("Ligar o robô agora")
            activity.shows("Pronto! O robô está respondendo seus clientes.")

            assertEquals("roboGuiaAntesDeLigarHook deve rodar uma vez", 1, hookCalls.get())
            assertEquals("roboGuiaAntesDeLigarHook deve rodar antes de paused = false", true, pausedDuringHook.get())
            assertFalse("robô deve ficar despausado", settings.paused)
            assertNotNull("KeepAlive.starter deve ter sido chamado via RobotToggle", snapshotDuringStart)
            assertFalse("stoppedForLicense deve estar limpo antes de KeepAlive.start", snapshotDuringStart!!.stoppedForLicense)
            assertFalse("stoppedForUnconfirmedClock deve seguir falso", snapshotDuringStart!!.stoppedForUnconfirmedClock)
            assertEquals("RobotWatchdog deve estar armado antes de KeepAlive.start", 1, alarmsDuringStart)
            val after = watchState.keepAliveSnapshot()
            assertFalse("stoppedForLicense deve permanecer limpo", after.stoppedForLicense)
            assertFalse("stoppedForUnconfirmedClock deve permanecer falso", after.stoppedForUnconfirmedClock)
            assertFalse("startRefused deve ser limpo após KeepAlive.start aceito", after.startRefused)
            assertEquals(1, pedidosDeServico.size)
            assertEquals(1, shadowOf(alarmManager).scheduledAlarms.size)
        } finally {
            roboGuiaAntesDeLigarHook = originalAntesDeLigarHook
            KeepAlive.enabled = originalKeepAliveEnabled
            KeepAlive.starter = originalKeepAliveStarter
            RobotWatchdog.background = originalWatchdogBackground
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `start robot button respects keepAlivePermanentFailure in apk unpausing and arming watchdog without starting KeepAlive`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val watchState = RobotWatchState(context)
        val originalKeepAliveEnabled = KeepAlive.enabled
        val originalKeepAliveStarter = KeepAlive.starter
        val originalWatchdogBackground = RobotWatchdog.background
        val keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val pedidosDeServico = mutableListOf<Intent>()
        try {
            prepareReadyToEnableGuide(context, settings, keysDir)
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent -> pedidosDeServico += intent }
            RobotWatchdog.background = { it.run() }
            RobotWatchdog.cancel(context)
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = false,
                startRefused = true,
            )
            watchState.keepAlivePermanentFailure = true

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

            activity.click("Ligar o robô agora")
            activity.shows("Pronto! O robô está respondendo seus clientes.")

            assertFalse("robô deve ficar despausado mesmo com permanentFailure", settings.paused)
            assertTrue("com permanentFailure no APK não pode chamar KeepAlive.starter", pedidosDeServico.isEmpty())
            assertEquals("RobotWatchdog deve ser armado mesmo com permanentFailure", 1, shadowOf(alarmManager).scheduledAlarms.size)
            val after = watchState.keepAliveSnapshot()
            assertTrue("no APK, permanentFailure deve permanecer true", after.permanentFailure)
            assertFalse("stoppedForLicense deve ser limpo", after.stoppedForLicense)
            assertFalse("stoppedForUnconfirmedClock deve seguir falso", after.stoppedForUnconfirmedClock)
            assertFalse("startRefused deve ser limpo quando KeepAlive não será iniciado", after.startRefused)
        } finally {
            KeepAlive.enabled = originalKeepAliveEnabled
            KeepAlive.starter = originalKeepAliveStarter
            RobotWatchdog.background = originalWatchdogBackground
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `start robot button with disconnected listener shows step 3 without error and still unpauses`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val originalKeepAliveEnabled = KeepAlive.enabled
        val originalKeepAliveStarter = KeepAlive.starter
        val originalWatchdogBackground = RobotWatchdog.background
        val originalAntesDeLigarHook = roboGuiaAntesDeLigarHook
        val keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val storeReads = AtomicInteger(0)
        val hookCalls = AtomicInteger(0)
        val pausedDuringHook = AtomicReference<Boolean?>(null)
        try {
            val (token, deviceId, verifier) = prepareReadyToEnableGuide(context, settings, keysDir)
            KeepAlive.enabled = { false }
            KeepAlive.starter = { _, _ -> }
            RobotWatchdog.background = { it.run() }
            RobotWatchdog.cancel(context)
            roboGuiaAntesDeLigarHook = {
                hookCalls.incrementAndGet()
                pausedDuringHook.set(settings.paused)
            }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

            // Troca para um controller ainda não inicializado para desconectar o serviço imediatamente antes de ligarRoboDetalhado ler listenerConnected.
            val disconnectingStore = object : ActivationStore {
                override fun read(): String? {
                    storeReads.incrementAndGet()
                    settings.setListenerConnected(false)
                    return token
                }

                override fun write(value: String) = Unit
                override fun clear() = Unit
            }
            ActivationRuntime.setForTest(
                ActivationController(disconnectingStore, verifier, { deviceId }, MemoryClockStore()),
            )

            activity.click("Ligar o robô agora")
            activity.shows("Passo 3 de 3", "Conectar o serviço", "Conferindo a conexão…")
            activity.doesNotShow(
                LIGAR_ROBO_DESCONECTADO_MESSAGE,
                "Não foi possível ligar agora. Tente de novo.",
                "Pronto! O robô está respondendo seus clientes.",
            )

            assertTrue("o controller de desconexão precisa ter rodado", storeReads.get() >= 1)
            assertEquals("roboGuiaAntesDeLigarHook deve rodar antes de paused = false", 1, hookCalls.get())
            assertEquals(true, pausedDuringHook.get())
            assertFalse("robô deve ficar despausado mesmo com serviço desconectado", settings.paused)
            assertEquals("RobotWatchdog deve ser armado", 1, shadowOf(alarmManager).scheduledAlarms.size)
        } finally {
            roboGuiaAntesDeLigarHook = originalAntesDeLigarHook
            KeepAlive.enabled = originalKeepAliveEnabled
            KeepAlive.starter = originalKeepAliveStarter
            RobotWatchdog.background = originalWatchdogBackground
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `start robot button skips hook and stays paused when prerequisites turn invalid before ligarRoboDetalhado`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val originalKeepAliveEnabled = KeepAlive.enabled
        val originalKeepAliveStarter = KeepAlive.starter
        val originalWatchdogBackground = RobotWatchdog.background
        val originalAntesDeLigarHook = roboGuiaAntesDeLigarHook
        val keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val pedidosDeServico = mutableListOf<Intent>()
        val storeReads = AtomicInteger(0)
        val hookCalls = AtomicInteger(0)
        try {
            val (_, deviceId, verifier) = prepareReadyToEnableGuide(context, settings, keysDir)
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent -> pedidosDeServico += intent }
            RobotWatchdog.background = { it.run() }
            RobotWatchdog.cancel(context)
            roboGuiaAntesDeLigarHook = { hookCalls.incrementAndGet() }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            activity.shows("Falta só ligar o robô.", "Ligar o robô agora")

            val missingActivationStore = object : ActivationStore {
                override fun read(): String? {
                    storeReads.incrementAndGet()
                    return null
                }

                override fun write(value: String) = Unit
                override fun clear() = Unit
            }
            ActivationRuntime.setForTest(
                ActivationController(missingActivationStore, verifier, { deviceId }, MemoryClockStore()),
            )

            activity.click("Ligar o robô agora")
            activity.shows("Ative o aparelho primeiro")
            activity.doesNotShow("Pronto! O robô está respondendo seus clientes.")

            assertTrue("o controller sem ativação precisa ter rodado", storeReads.get() >= 1)
            assertEquals("roboGuiaAntesDeLigarHook não pode rodar quando podeLigarRobo == false", 0, hookCalls.get())
            assertTrue("robô deve continuar pausado", settings.paused)
            assertTrue("não deve armar vigia", shadowOf(alarmManager).scheduledAlarms.isEmpty())
            assertTrue("não deve iniciar KeepAlive", pedidosDeServico.isEmpty())
        } finally {
            roboGuiaAntesDeLigarHook = originalAntesDeLigarHook
            KeepAlive.enabled = originalKeepAliveEnabled
            KeepAlive.starter = originalKeepAliveStarter
            RobotWatchdog.background = originalWatchdogBackground
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    @Test(timeout = 30_000)
    fun `step 3 waits REBIND_WAIT_MS on main looper before showing Como religar o servico`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val originalRebinder = AppStartup.listenerRebinder
        val keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val rebindDone = CountDownLatch(1)
        try {
            prepareReadyToEnableGuide(context, settings, keysDir)
            settings.setListenerConnected(false)
            AppStartup.listenerRebinder = { rebindDone.countDown() }

            val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
            assertTrue("rebindListener deve rodar ao entrar no passo 3", rebindDone.await(5, TimeUnit.SECONDS))

            var virtualMs = 0L
            fun advance(ms: Long) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
                val windows = listOf(activity.window.decorView) +
                    ShadowDialog.getShownDialogs()
                        .filter { it.isShowing }
                        .mapNotNull { it.window?.decorView }
                windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
                virtualMs += ms
            }

            // Antes de REBIND_WAIT_MS (5 s, já contando os 300 ms do launch), o aviso de demora não aparece.
            advance(3_500L)
            assertTrue(
                "deve seguir conferindo a conexão antes de 5 s; tem: ${texts(activity)}",
                texts(activity).any { it == "Conferindo a conexão…" },
            )
            assertFalse(
                "não deve mostrar 'Como religar o serviço' antes de 5 s; tem: ${texts(activity)}",
                texts(activity).any { it == "Como religar o serviço" },
            )

            // Avançar o Looper principal além de REBIND_WAIT_MS dispara o delay em Main.immediate (sem Thread.sleep).
            advance(1_700L)
            // Tolera eventual atraso raro da thread de IO devolvendo ao Looper após advance(3_500L), só em tempo virtual.
            var extraSteps = 0
            while (texts(activity).none { it == "Como religar o serviço" } && extraSteps++ < 10) {
                advance(500L)
            }
            assertTrue(
                "esperava 'Como religar o serviço' após ${virtualMs}ms no ShadowLooper; tem: ${texts(activity)}",
                texts(activity).any { it == "Como religar o serviço" },
            )
            assertTrue(
                "esperava 'Abrir acesso a notificações' junto do guia de demora; tem: ${texts(activity)}",
                texts(activity).any { it == "Abrir acesso a notificações" },
            )
        } finally {
            AppStartup.listenerRebinder = originalRebinder
            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", null)
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }
}
