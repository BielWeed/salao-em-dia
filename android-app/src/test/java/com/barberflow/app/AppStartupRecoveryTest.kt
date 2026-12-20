package com.barberflow.app

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.robotLicenseProvider
import com.barberflow.app.ui.FreshSandboxRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class AppStartupRecoveryTest {

    private fun idleMain() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        }
    }

    @Test
    fun `recover skips healthy listener and rebindListenerIfDisconnected requires disconnected with permission`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val calls = AtomicInteger(0)
        try {
            AppStartup.listenerRebinder = { calls.incrementAndGet() }

            // Ouvinte saudável: recover nunca alterna nem chama rebindListener.
            settings.setListenerConnected(true)
            AppStartup.recover(context)
            assertEquals(0, calls.get())

            // Ouvinte desconectado: recover aciona rebindListener.
            settings.setListenerConnected(false)
            AppStartup.recover(context)
            assertEquals(1, calls.get())

            // ON_RESUME helper: só religa quando !listenerConnected && permissão concedida.
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/.messaging.WhatsAppNotificationService",
            )
            assertTrue(AppStartup.rebindListenerIfDisconnected(context))
            assertEquals(2, calls.get())

            settings.setListenerConnected(true)
            assertFalse(AppStartup.rebindListenerIfDisconnected(context))
            assertEquals(2, calls.get())

            settings.setListenerConnected(false)
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            assertFalse(AppStartup.rebindListenerIfDisconnected(context))
            assertEquals(2, calls.get())
        } finally {
            AppStartup.listenerRebinder = previousRebinder
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test
    fun `performRebindListener does not toggle the secure setting when the listener connected in the meantime`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val component = "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
        val before = "$component:outro.pacote/outro.Classe"
        try {
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", before)
            settings.setListenerConnected(true) // o Android religou entre a conferência e o religamento
            AppStartup.performRebindListener(context)
            assertEquals("ouvinte saudável: a configuração não pode ser mexida", before, Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))

            settings.setListenerConnected(false)
            AppStartup.performRebindListener(context)
            assertEquals("desconectado: a alternância acontece (o próprio sai e volta no fim)", "outro.pacote/outro.Classe:$component", Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"))
        } finally {
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test
    fun `performRebindListener skips WRITE_SECURE_SETTINGS toggle in play distribution`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousPlay = AppStartup.playDistribution
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        val component = "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
        val before = "$component:outro.pacote/outro.Classe"
        try {
            AppStartup.playDistribution = { true }
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", before)
            settings.setListenerConnected(false)

            AppStartup.performRebindListener(context)

            assertEquals(
                "na distribuição Play não tenta alternar WRITE_SECURE_SETTINGS",
                before,
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners"),
            )
        } finally {
            AppStartup.playDistribution = previousPlay
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test
    fun `returning to the foreground re-arms the watchdog and asks for the keep-alive again`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val previousEnabled = KeepAlive.enabled
        val previousStarter = KeepAlive.starter
        val previousLicense = robotLicenseProvider
        val starts = java.util.concurrent.CopyOnWriteArrayList<android.content.Intent>()
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            AppStartup.listenerRebinder = { }
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent -> starts += intent }
            robotLicenseProvider = { true }
            settings.operationalEnabled = true
            settings.paused = false
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.setListenerConnected(true)
            controller.setup()
            idleMain()
            Thread.sleep(200)
            idleMain()

            // Uma abertura anterior já tinha feito tudo isto; aqui o Android matou o serviço e o alarme sumiu.
            RobotWatchdog.cancel(context)
            KeepAlive.resetPendingForTest()
            starts.clear()
            controller.pause()
            idleMain()
            controller.resume()
            idleMain()

            fun alarms() = shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms
            val deadline = System.currentTimeMillis() + 5_000L
            while ((alarms().isEmpty() || starts.isEmpty()) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
                idleMain()
            }
            assertEquals("voltar ao app arma o vigia de novo", 1, alarms().size)
            assertTrue("e pede o modo robô ligado de novo", starts.isNotEmpty())
        } finally {
            runCatching { controller.pause().stop().destroy() }
            AppStartup.listenerRebinder = previousRebinder
            KeepAlive.enabled = previousEnabled
            KeepAlive.starter = previousStarter
            robotLicenseProvider = previousLicense
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }

    @Test
    fun `MainActivity rotation keeps healthy listener untouched and ON_RESUME rebinds only when disconnected with permission`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val previousRebinder = AppStartup.listenerRebinder
        val calls = AtomicInteger(0)
        val latch = AtomicReference<CountDownLatch?>(null)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            AppStartup.listenerRebinder = {
                calls.incrementAndGet()
                latch.get()?.countDown()
            }
            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            settings.setListenerConnected(true)

            controller.setup()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals("abertura com ouvinte saudável não deve chamar rebindListener", 0, calls.get())

            // Girar a tela com o robô saudável não pode derrubar nem alternar o ouvinte.
            controller.recreate()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals("rotação com ouvinte saudável não deve chamar rebindListener", 0, calls.get())

            // Voltar ao primeiro plano com o ouvinte ainda conectado não chama rebindListener.
            controller.pause()
            idleMain()
            controller.resume()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals(0, calls.get())

            // Voltar ao primeiro plano com !listenerConnected e permissão concedida chama rebindListener.
            controller.pause()
            idleMain()
            settings.setListenerConnected(false)
            val resumeLatch = CountDownLatch(1)
            latch.set(resumeLatch)
            controller.resume()
            idleMain()
            assertTrue(
                "voltar ao primeiro plano com ouvinte desconectado e permissão concedida deve chamar rebindListener",
                resumeLatch.await(5, TimeUnit.SECONDS),
            )
            assertEquals(1, calls.get())

            // Sem permissão concedida, voltar ao primeiro plano não chama rebindListener.
            latch.set(null)
            controller.pause()
            idleMain()
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            controller.resume()
            idleMain()
            Thread.sleep(100)
            idleMain()
            assertEquals(1, calls.get())
        } finally {
            runCatching { controller.pause().stop().destroy() }
            AppStartup.listenerRebinder = previousRebinder
            Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
            settings.setListenerConnected(false)
        }
    }
}
