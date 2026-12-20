package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MessagingNotificationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun notification(body: String = "teste", sender: String? = "Cliente") =
        Notification.Builder(context, "test")
            .setStyle(Notification.MessagingStyle("Barbearia")
                .addMessage(body, 1000, sender))
            .setSmallIcon(android.R.drawable.ic_dialog_info).build()

    @Test fun `notification update preserves message identity`() {
        val value = notification()
        val first = NotificationParser.parse("com.whatsapp.w4b", "chat", value, 2000)
        assertNotNull(first)
        assertEquals(first!!.eventKey, NotificationParser.parse("com.whatsapp.w4b", "chat", value, 3000)!!.eventKey)
    }

    @Test fun `own reply is not inbound`() {
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", notification(sender = null), 2000))
    }

    @Test fun `summary notification is ignored`() {
        val value = notification().apply { flags = flags or Notification.FLAG_GROUP_SUMMARY }
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", value, 2000))
    }

    @Test fun `other package and missing payload are ignored`() {
        assertNull(NotificationParser.parse("com.whatsapp", "chat", notification(), 2000))
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", Notification(), 2000))
    }

    @Test fun `different chats and messages have independent identity`() {
        val first = NotificationParser.parse("com.whatsapp.w4b", "a", notification(), 2000)!!
        assertNotEquals(first.eventKey, NotificationParser.parse("com.whatsapp.w4b", "b", notification(), 2000)!!.eventKey)
        assertNotEquals(first.eventKey, NotificationParser.parse("com.whatsapp.w4b", "a", notification("outro"), 2000)!!.eventKey)
    }

    @Test fun `missing reply action is unavailable`() {
        assertNull(NotificationParser.replyAction(notification()))
    }

    @Test fun `cancelled reply intent is a recoverable race, nothing was delivered`() {
        val pending = PendingIntent.getBroadcast(context, 1, Intent("local.test"), PendingIntent.FLAG_UPDATE_CURRENT)
        val input = RemoteInput.Builder("answer").build()
        val action = Notification.Action.Builder(null, "Responder", pending).addRemoteInput(input).build()
        pending.cancel()
        val result = NotificationParser.reply(context, action, input, "teste")
        assertTrue(result is SendResult.Unavailable)
        assertTrue(MessagingSettings.isRaceUnavailable(result))
    }

    @Test fun `choice only input is not accepted for text reply`() {
        val pending = PendingIntent.getBroadcast(context, 2, Intent("local.test"), PendingIntent.FLAG_UPDATE_CURRENT)
        val input = RemoteInput.Builder("answer").setAllowFreeFormInput(false).setChoices(arrayOf("Sim")).build()
        val action = Notification.Action.Builder(null, "Responder", pending).addRemoteInput(input).build()
        val value = Notification.Builder(context, "test").addAction(action).build()
        assertNull(NotificationParser.replyAction(value))
    }

    @Test fun `real adapter reports unavailable notification and missing action`() = runTest {
        assertTrue(AndroidMessagingAdapter(context) { null }.send("chat", "teste") is SendResult.Unavailable)
        assertTrue(AndroidMessagingAdapter(context) { notification() }.send("chat", "teste") is SendResult.Unavailable)
    }

    @Test fun `conversation group is not eligible for automatic reply`() {
        val value = Notification.Builder(context, "test").setStyle(
            Notification.MessagingStyle("Barbearia").setConversationTitle("Grupo")
                .setGroupConversation(true).addMessage("teste salão em dia", 1000, "Cliente")
        ).build()
        assertNull(NotificationParser.parse("com.whatsapp.w4b", "chat", value, 2000))
    }
}
