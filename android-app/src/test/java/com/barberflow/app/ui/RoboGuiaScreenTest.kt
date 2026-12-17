package com.barberflow.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_MARKET_URI
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PLAY_WEB_URI
import com.barberflow.app.instalacao.abrirLojaWhatsAppBusiness
import com.barberflow.app.instalacao.isWhatsAppBusinessInstalled
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.UNSUPPORTED_ANDROID_ROBOT_MESSAGE
import com.barberflow.app.messaging.robotSdkIntProvider
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import com.barberflow.licensing.DeviceCode
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class RoboGuiaScreenTest : ShellHarness() {

    private fun installFakePackage(context: Context, packageName: String) {
        val info = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    @Test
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

    @Test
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

    @Test
    fun `regular WhatsApp package does not satisfy WhatsApp Business check and still shows install button`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        installFakePackage(context, "com.whatsapp")
        assertFalse(isWhatsAppBusinessInstalled(context))

        val activity = launch(AppNavigationState().navigate(Destination.RoboGuia))
        activity.shows("Use um número só do salão", "Instalar WhatsApp Business")
    }

    @Test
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

    @Test
    fun `app details shortcut failing with SecurityException keeps guide alive and points to Apps Salão em Dia`() {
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

    @Test
    fun `android 8 disables robot in Conversas RoboGuia Hoje and Onboarding with unsupported message`() {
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

            // 1) Conversas: interruptor desligado e travado, sem "Respondendo quem escrever" nem botão "Ligar o robô".
            val conversas = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.CONVERSAS)))
            conversas.shows("Robô respondendo", UNSUPPORTED_ANDROID_ROBOT_MESSAGE)
            conversas.doesNotShow("Respondendo quem escrever", "Ligar o robô")
            val switchNode = roots(conversas).flatMap { it.walk().toList() }
                .single { it.config.contains(SemanticsProperties.ToggleableState) }
            assertEquals(ToggleableState.Off, switchNode.config[SemanticsProperties.ToggleableState])
            assertTrue(switchNode.config.contains(SemanticsProperties.Disabled))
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
}
