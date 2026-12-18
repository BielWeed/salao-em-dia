package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Cliente sem nome de verdade: o rótulo "Conversa" (o parser, quando o WhatsApp não manda nome), "Contato" (a tela
 * Conversas, quando não há rótulo) e "Cliente WhatsApp" (o cadastro provisório do robô) são inventados pelo próprio
 * app. Não podem aparecer no aviso como se fossem o nome da pessoa.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BarberRequestNomeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app: android.app.Application get() = context as android.app.Application
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val chat = "wa:" + "a".repeat(64)

    private fun posted(): Notification? = shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    @Before fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun teardown() {
        manager.cancelAll()
    }

    // ---------- cliente sem nome de verdade ----------

    @Test fun `labels the robot invents are never shown as the customer name`() {
        for (label in listOf("", "   ", "Conversa", "Contato", "Cliente WhatsApp")) {
            assertTrue(BarberRequestAlerts(context).raise(chat, label))
            val notification = requireNotNull(posted())
            assertEquals("\"$label\"", BarberRequestAlerts.PUBLIC_TITLE, notification.title())
            assertEquals(
                "\"$label\"",
                "O robô parou de responder essa pessoa. Responda no WhatsApp e, quando terminar, devolva ao robô na tela Clientes.",
                notification.bigText(),
            )
        }
    }

    @Test fun `a real name keeps the personal title and first name`() {
        assertTrue(BarberRequestAlerts(context).raise(chat, "Marcos Alves"))
        val notification = requireNotNull(posted())
        assertEquals("Marcos Alves quer falar com alguém do salão", notification.title())
        assertTrue(notification.bigText().startsWith("O robô parou de responder Marcos."))
    }

    @Test fun `a contact whose real name only starts like a placeholder keeps its name`() {
        assertTrue(BarberRequestAlerts(context).raise(chat, "Conversa Fiada Barbearia"))
        assertEquals("Conversa Fiada Barbearia quer falar com alguém do salão", requireNotNull(posted()).title())
    }
}
