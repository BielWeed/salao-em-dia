package com.barberflow.app.messaging

import android.app.Notification
import android.os.Process
import android.service.notification.StatusBarNotification
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NotificationObservationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val preferences get() = context.getSharedPreferences("messaging_safety", 0)

    /**
     * O serviço processa o evento numa corrotina de fundo que segura a trava ÚNICA do [TestReplyProcessor].
     * Destruir o serviço antes de ela gravar deixava a corrotina presa no commit, segurando a trava, e o
     * próximo teste da mesma JVM (ex.: ReplyContextTest) esperava para sempre: CI estourou 15 min em 16/12/2026.
     */
    private fun awaitBackgroundReply() {
        val deadline = System.currentTimeMillis() + 5_000
        while (preferences.getString("diagnostic", null) == null) {
            check(System.currentTimeMillis() < deadline) { "o processamento de fundo do serviço não terminou" }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
    @Test fun `own sender diagnostic agrees with parser normalization`() {
        val value = Notification.Builder(context, "test").setStyle(
            Notification.MessagingStyle("Loja").addMessage("teste salão em dia", 1000, " Loja ")
        ).build()
        val parsed = NotificationParser.parse("com.whatsapp.w4b", "key", value, 1000)
        assertNull(parsed)
        assertTrue(NotificationParser.observation(value, parsed).contains("próprio: sim"))
    }
    private fun notification(body: String, pkg: String = "com.whatsapp.w4b", summary: Boolean = false): StatusBarNotification {
        val value = Notification.Builder(context, "test").setStyle(
            Notification.MessagingStyle("Loja fictícia").addMessage(body, 1000, "Contato privado")
        ).build()
        if (summary) value.flags = value.flags or Notification.FLAG_GROUP_SUMMARY
        return StatusBarNotification(pkg, pkg, 1, null, 0, 0, 0, value, Process.myUserHandle(), 1000)
    }

    @Test fun `callback persists safe observation without content and ignores unrelated notifications`() {
        preferences.edit().clear().commit()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            controller.get().onNotificationPosted(notification("segredo privado"))
            val observed = preferences.getString("notification_observation", "")!!
            assertTrue(observed.contains("Comando reconhecido: não"))
            assertFalse(observed.contains("segredo"))
            assertFalse(observed.contains("Contato"))
            assertTrue(preferences.getLong("notification_observed_at", 0) > 0)
            controller.get().onNotificationPosted(notification("teste salão em dia", pkg = "com.whatsapp"))
            controller.get().onNotificationPosted(notification("teste salão em dia", summary = true))
            assertEquals(observed, preferences.getString("notification_observation", ""))
            awaitBackgroundReply()
        } finally { controller.destroy() }
    }

    @Test fun `callback distinguishes recognized command from rejected metadata`() {
        preferences.edit().clear().commit()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            controller.get().onNotificationPosted(notification("teste salão em dia"))
            assertTrue(preferences.getString("notification_observation", "")!!.contains("Comando reconhecido: sim"))
            awaitBackgroundReply()
            preferences.edit().remove("diagnostic").commit()
            controller.get().onNotificationPosted(notification("teste salao em dia"))
            assertTrue(preferences.getString("notification_observation", "")!!.contains("Comando reconhecido: sim"))
            awaitBackgroundReply()
            preferences.edit().remove("diagnostic").commit()
            controller.get().onNotificationPosted(notification("teste barber flow"))
            assertTrue(preferences.getString("notification_observation", "")!!.contains("Comando reconhecido: não"))
            awaitBackgroundReply()
            val empty = StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 2, null, 0, 0, 0, Notification(), Process.myUserHandle(), 1000)
            controller.get().onNotificationPosted(empty)
            assertTrue(preferences.getString("notification_observation", "")!!.contains("Leitura segura: recusada"))
        } finally { controller.destroy() }
    }
}
