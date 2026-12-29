package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.service.notification.StatusBarNotification
import com.barberflow.app.data.AppDatabase
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Com a tela apagada o Android pode colocar a CPU para dormir no meio da cadência de resposta (2,5–6 s) ou
 * da espera de reenvio. O serviço segura um wake lock parcial durante a tentativa e o solta no `finally`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReplyWakeLockTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before fun useSynchronousListenerBackground() {
        WhatsAppNotificationService.background = { it.run() }
    }

    @After fun restoreListenerBackground() {
        WhatsAppNotificationService.background = originalListenerBackground
        AppDatabase.resetForTest()
    }

    private fun enabledSettings(): MessagingSettings {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        manager.cancelAll()
        KeepAlive.resetPendingForTest()
        return MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
    }

    private fun cleanup(settings: MessagingSettings) {
        settings.setListenerConnected(false)
        settings.clearLocalData()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        manager.cancelAll()
        KeepAlive.resetPendingForTest()
    }

    private fun postedAlert(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)

    private fun sbn(id: Int, body: String, at: Long): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente $id").setKey("peer-$id").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat-$id")
            .setStyle(style)
            .build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0, value, Process.myUserHandle(), at)
    }

    @Test(timeout = 30_000)
    fun `reply attempt runs under a partial wake lock that is released afterwards`() {
        val settings = enabledSettings()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val proceed = CompletableDeferred<Unit>()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val entered = CountDownLatch(1)
            val lockInside = AtomicReference<PowerManager.WakeLock?>()
            val heldInside = AtomicBoolean(false)
            service.operationalAttemptHandler = {
                val currentLock = ShadowPowerManager.getLatestWakeLock()
                lockInside.set(currentLock)
                heldInside.set(currentLock?.isHeld == true)
                entered.countDown()
                proceed.await()
                null
            }
            service.activeNotificationsProvider = { arrayOf(sbn(1, "oi", System.currentTimeMillis())) }

            assertNull("nenhum wake lock deve existir antes de processar uma resposta", ShadowPowerManager.getLatestWakeLock())
            service.onListenerConnected()

            assertTrue("operationalAttemptHandler não foi chamado", entered.await(5, TimeUnit.SECONDS))
            val lock = requireNotNull(lockInside.get())
            assertSame(lock, ShadowPowerManager.getLatestWakeLock())
            assertTrue("wake lock deve estar segurado dentro da tentativa", heldInside.get())
            assertTrue("wake lock deve continuar segurado enquanto a tentativa roda", lock.isHeld)

            proceed.complete(Unit)

            val deadline = System.currentTimeMillis() + 5_000L
            while (lock.isHeld) {
                check(System.currentTimeMillis() < deadline) { "wake lock não foi solto após a tentativa" }
                Thread.sleep(10)
            }
            assertFalse("wake lock deve estar solto depois da tentativa", lock.isHeld)
            assertFalse(settings.paused)
            assertFalse(service.operationalDispatcherFatalHandled)
        } finally {
            proceed.complete(Unit)
            controller.destroy()
            cleanup(settings)
        }
    }

    @Test(timeout = 30_000)
    fun `wake lock is released when the attempt throws`() {
        val settings = enabledSettings()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val lockInside = AtomicReference<PowerManager.WakeLock?>()
            val heldInside = AtomicBoolean(false)
            service.operationalAttemptHandler = {
                val currentLock = ShadowPowerManager.getLatestWakeLock()
                lockInside.set(currentLock)
                heldInside.set(currentLock?.isHeld == true)
                throw IllegalStateException("falha simulada na tentativa")
            }
            service.activeNotificationsProvider = { arrayOf(sbn(2, "oi", System.currentTimeMillis())) }

            service.onListenerConnected()

            val deadline = System.currentTimeMillis() + 10_000L
            while (!service.operationalDispatcherFatalHandled) {
                check(System.currentTimeMillis() < deadline) { "caminho fatal do dispatcher não terminou" }
                Thread.sleep(10)
            }

            val lock = requireNotNull(lockInside.get())
            assertTrue("wake lock deve estar segurado durante a tentativa antes da exceção", heldInside.get())
            assertFalse("wake lock deve ser solto quando a tentativa lança exceção", lock.isHeld)
            assertTrue("erro fatal deve pausar o robô exatamente como antes", settings.paused)
            assertEquals(
                "Automação pausada após falha. Confira a conversa antes de retomar.",
                settings.lastDiagnostic,
            )
            val alert = requireNotNull(postedAlert())
            assertEquals(
                RobotAlerts.TEXT_FALHAS,
                alert.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
        } finally {
            controller.destroy()
            cleanup(settings)
        }
    }

    @Test(timeout = 30_000)
    fun `retry delay holds a wake lock while waiting and releases it when cancelled`() {
        val settings = enabledSettings()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        var destroyed = false
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            val attempt0Lock = AtomicReference<PowerManager.WakeLock?>()
            val attempt0Finished = CountDownLatch(1)
            service.operationalAttemptHandler = { work ->
                if (work.attempt == 0) {
                    attempt0Lock.set(ShadowPowerManager.getLatestWakeLock())
                    attempt0Finished.countDown()
                    RetryDirective(System.currentTimeMillis() + OperationalEventDispatcher.MAX_RETRY_DELAY_MS)
                } else {
                    null
                }
            }
            service.activeNotificationsProvider = { arrayOf(sbn(3, "oi", System.currentTimeMillis())) }

            service.onListenerConnected()

            assertTrue("tentativa inicial não executou", attempt0Finished.await(5, TimeUnit.SECONDS))
            val firstLock = requireNotNull(attempt0Lock.get())

            var retryLock: PowerManager.WakeLock? = null
            val acquireDeadline = System.currentTimeMillis() + 5_000L
            while (retryLock == null) {
                val latest = ShadowPowerManager.getLatestWakeLock()
                if (latest != null && latest !== firstLock && latest.isHeld) {
                    retryLock = latest
                    break
                }
                check(System.currentTimeMillis() < acquireDeadline) { "espera de retry não segurou wake lock" }
                Thread.sleep(10)
            }
            val waitingLock = requireNotNull(retryLock)
            assertTrue("wake lock do retry deve estar segurado durante o delay", waitingLock.isHeld)

            destroyed = true
            controller.destroy()

            val releaseDeadline = System.currentTimeMillis() + 5_000L
            while (waitingLock.isHeld) {
                check(System.currentTimeMillis() < releaseDeadline) { "wake lock do retry não foi solto ao cancelar" }
                Thread.sleep(10)
            }
            assertFalse("wake lock do retry deve ser solto após o cancelamento", waitingLock.isHeld)
            assertFalse("wake lock da tentativa inicial também deve estar solto", firstLock.isHeld)
        } finally {
            if (!destroyed) controller.destroy()
            cleanup(settings)
        }
    }
}
