package com.barberflow.app.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.instalacao.RoboGuiaActionViewModel
import com.barberflow.app.instalacao.RoboGuiaScreen
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.instalacao.roboGuiaAntesDeLigarHook
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class RoboGuiaBackGuard05101Test : ClientesHarness() {

    private fun findBackButton(): SemanticsNode =
        roots().asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Voltar")
                }
        } ?: error("nenhum botão 'Voltar' encontrado na tela; textos: ${texts()}")

    private fun awaitCondition(description: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 120) {
            Thread.sleep(25)
            settle()
        }
        assertTrue("$description; textos: ${texts()}", condition())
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
    fun `RoboGuiaScreen blocks header back button and system back while salvandoTermo is true`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            MessagingSettings(context).clearLocalData()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()

            var backCalls = 0
            var parentBackCalls = 0
            val launched = mostrar {
                BackHandler { parentBackCalls++ }
                RoboGuiaScreen(onBack = { backCalls++ })
            }

            // Controle inicial: com salvandoTermo e ligandoRobo falsos, ambos os caminhos de voltar funcionam.
            val initialBack = findBackButton()
            assertTrue("botão Voltar deve começar habilitado", initialBack.isEnabled())
            initialBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(1, backCalls)
            assertEquals(0, parentBackCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(2, backCalls)
            assertEquals(0, parentBackCalls)

            // Durante salvandoTermo=true, o botão Voltar desabilita e o BackHandler engole o voltar do sistema.
            val actionState = ViewModelProvider(launched)[RoboGuiaActionViewModel::class.java].state
            actionState.salvandoTermo = true
            settle()

            val blockedBack = findBackButton()
            assertFalse("botão Voltar deve ficar desabilitado durante salvandoTermo", blockedBack.isEnabled())
            blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals("onBack não pode rodar no cabeçalho enquanto salvandoTermo=true", 2, backCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals("BackHandler não pode chamar onBack enquanto salvandoTermo=true", 2, backCalls)
            assertEquals("BackHandler deve engolir voltar sem vazar ao pai", 0, parentBackCalls)
            assertFalse(launched.isFinishing)

            // Quando salvandoTermo volta para false, voltar volta a funcionar normalmente.
            actionState.salvandoTermo = false
            settle()

            val reenabledBack = findBackButton()
            assertTrue("botão Voltar deve reabilitar ao fim de salvandoTermo", reenabledBack.isEnabled())
            reenabledBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(3, backCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(4, backCalls)
            assertEquals(0, parentBackCalls)
        } finally {
            fechaHarness()
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `RoboGuiaScreen blocks header back button and system back while ligandoRobo is true`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            MessagingSettings(context).clearLocalData()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()

            var backCalls = 0
            var parentBackCalls = 0
            val launched = mostrar {
                BackHandler { parentBackCalls++ }
                RoboGuiaScreen(onBack = { backCalls++ })
            }

            val actionState = ViewModelProvider(launched)[RoboGuiaActionViewModel::class.java].state
            actionState.ligandoRobo = true
            settle()

            val blockedBack = findBackButton()
            assertFalse("botão Voltar deve ficar desabilitado durante ligandoRobo", blockedBack.isEnabled())
            blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals("onBack não pode rodar no cabeçalho enquanto ligandoRobo=true", 0, backCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals("BackHandler não pode chamar onBack enquanto ligandoRobo=true", 0, backCalls)
            assertEquals("BackHandler deve engolir voltar sem vazar ao pai", 0, parentBackCalls)
            assertFalse(launched.isFinishing)

            actionState.ligandoRobo = false
            settle()

            val reenabledBack = findBackButton()
            assertTrue("botão Voltar deve reabilitar ao fim de ligandoRobo", reenabledBack.isEnabled())
            reenabledBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(1, backCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(2, backCalls)
            assertEquals(0, parentBackCalls)
        } finally {
            fechaHarness()
            context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            ActivationRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `RoboGuiaScreen blocks back during real ligandoRobo flight and releases after completion`() {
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

            var backCalls = 0
            var parentBackCalls = 0
            val launched = mostrar {
                BackHandler { parentBackCalls++ }
                RoboGuiaScreen(onBack = { backCalls++ })
            }
            awaitCondition("esperava botão Ligar o robô agora na tela") {
                texts().contains("Ligar o robô agora")
            }

            roboGuiaAntesDeLigarHook = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "trava do teste venceu antes de liberar" }
            }
            clicar("Ligar o robô agora")
            assertTrue("esperava entrar no gancho de ligar o robô", entered.await(10, TimeUnit.SECONDS))
            settle()

            val blockedBack = findBackButton()
            assertFalse("botão Voltar deve ficar desabilitado enquanto o robô está ligando", blockedBack.isEnabled())
            blockedBack.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals("onBack não pode rodar enquanto o robô está ligando", 0, backCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals("BackHandler não pode chamar onBack enquanto o robô está ligando", 0, backCalls)
            assertEquals("BackHandler deve engolir voltar sem vazar ao pai", 0, parentBackCalls)
            assertFalse(launched.isFinishing)

            release.countDown()
            awaitCondition("esperava conclusão da ligação e reabilitação do botão Voltar") {
                texts().contains("Pronto! O robô está respondendo seus clientes.") && findBackButton().isEnabled()
            }
            assertFalse("robô deve ficar despausado após ligar", settings.paused)

            findBackButton().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
            settle()
            assertEquals(1, backCalls)

            launched.onBackPressedDispatcher.onBackPressed()
            settle()
            assertEquals(2, backCalls)
            assertEquals(0, parentBackCalls)
        } finally {
            release.countDown()
            fechaHarness()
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
}
