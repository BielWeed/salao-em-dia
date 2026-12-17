package com.barberflow.app

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.MessagingSettings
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
