package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertFalhasSafety05100Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private var clock = 1_700_000_000_000L

    private fun alerts() = RobotAlerts(context, now = { clock }, zone = { saoPaulo })
    private fun posted(): Notification? = shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun Notification.bigText(): String? = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

    @Before fun setup() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        RobotAlerts.resetBootAlertClearedForTest()
        MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(true)
            operationalEnabled = true
            paused = false
        }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After fun tearDown() {
        RobotAlerts(context).clear()
        RobotAlerts.resetBootAlertClearedForTest()
        MessagingSettings(context).setListenerConnected(false)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test(timeout = 30_000)
    fun `manual pause via setPausedByOwner after three failures clears alertStillApplies and stops FALHAS alert`() {
        val settings = MessagingSettings(context, now = { clock })
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("erro")) }
        assertTrue(settings.stoppedForSafety())
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))

        val pendingSignal = requireNotNull(settings.takeAlertSignal())
        assertEquals(AlertSignal.Failures, pendingSignal)

        settings.setPausedByOwner(context, true)

        assertFalse(settings.stoppedForSafety())
        assertFalse(settings.alertStillApplies(RobotAlertKind.FALHAS))

        alerts().deliverSignal(settings, pendingSignal)
        assertFalse(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `manual pause via paused setter after three failures clears alertStillApplies and stops FALHAS alert`() {
        val settings = MessagingSettings(context, now = { clock })
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("erro")) }
        assertTrue(settings.stoppedForSafety())
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))

        settings.paused = true

        assertFalse(settings.stoppedForSafety())
        assertFalse(settings.alertStillApplies(RobotAlertKind.FALHAS))
        assertFalse(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `manual pause via setPausedByOwner after pauseForSafety clears alertStillApplies and stops FALHAS alert`() {
        val settings = MessagingSettings(context, now = { clock })
        assertTrue(settings.pauseForSafety())
        assertTrue(settings.stoppedForSafety())
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))

        settings.setPausedByOwner(context, true)

        assertFalse(settings.stoppedForSafety())
        assertFalse(settings.alertStillApplies(RobotAlertKind.FALHAS))
        assertFalse(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `manual pause via paused setter after pauseForSafety clears alertStillApplies and stops FALHAS alert`() {
        val settings = MessagingSettings(context, now = { clock })
        assertTrue(settings.pauseForSafety())
        assertTrue(settings.stoppedForSafety())
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))

        settings.paused = true

        assertFalse(settings.stoppedForSafety())
        assertFalse(settings.alertStillApplies(RobotAlertKind.FALHAS))
        assertFalse(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `default pause and hourly pause do not make alertStillApplies true for FALHAS`() {
        val settings = MessagingSettings(context, now = { clock })
        settings.operationalEnabled = true // volta ao estado pausado por padrão (sem parada de segurança)
        assertFalse(settings.stoppedForSafety())
        assertFalse(settings.alertStillApplies(RobotAlertKind.FALHAS))
        assertFalse(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        assertNull(posted())

        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertFalse(settings.stoppedForSafety())
        assertFalse(settings.alertStillApplies(RobotAlertKind.FALHAS))
        assertFalse(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        assertNull(posted())
    }

    @Test(timeout = 30_000)
    fun `three failures keep alertStillApplies true and raise FALHAS alert`() {
        val settings = MessagingSettings(context, now = { clock })
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("erro")) }

        assertTrue(settings.stoppedForSafety())
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))

        alerts().drain(settings)
        val raised = posted()
        assertNotNull(raised)
        assertEquals(RobotAlerts.TEXT_FALHAS, raised?.bigText())
        assertEquals(RobotAlertKind.FALHAS.name, RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `pauseForSafety keeps alertStillApplies true and raises FALHAS alert`() {
        val settings = MessagingSettings(context, now = { clock })
        assertTrue(settings.pauseForSafety())

        assertTrue(settings.stoppedForSafety())
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))
        assertTrue(alerts().raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })

        val raised = posted()
        assertNotNull(raised)
        assertEquals(RobotAlerts.TEXT_FALHAS, raised?.bigText())
        assertEquals(RobotAlertKind.FALHAS.name, RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `claim recovers and prunes future entries when clock moves backwards beyond slack`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context, now = { clock })
        val now = 10_000L
        val ahead = now + 1_000_000L // > CLOCK_BACK_SLACK_MS (10 min)
        val futureEvent = IncomingMessage("ev-future", "chat-1", "Cliente", "teste", ahead)
        assertTrue(settings.claim(futureEvent, ahead))

        val futureEventKey = "event_${NotificationParser.digest("ev-future")}"
        val chatKey = "chat_${NotificationParser.digest("chat-1")}"
        assertTrue(prefs.contains(futureEventKey))
        assertEquals(ahead, prefs.getLong(chatKey, -1L))

        // Antes da poda por um evento novo, o mesmo eventKey ainda consta em preferences e segue bloqueado.
        assertFalse(settings.claim(futureEvent.copy(timestamp = now), now))

        // Recuo maior que CLOCK_BACK_SLACK_MS: novo evento destrava cooldown e poda as chaves futuras.
        val currentEvent = IncomingMessage("ev-now", "chat-1", "Cliente", "teste", now)
        assertTrue(settings.claim(currentEvent, now))
        assertFalse("chave futura deve ser podada após recuo grande do relógio", prefs.contains(futureEventKey))
        assertEquals(now, prefs.getLong("event_${NotificationParser.digest("ev-now")}", -1L))
        assertEquals(now, prefs.getLong(chatKey, -1L))

        // Cooldown normal de 60 s continua valendo após o ajuste do relógio.
        assertFalse(settings.claim(IncomingMessage("ev-cooldown", "chat-1", "Cliente", "teste", now + 1_000L), now + 1_000L))
        assertTrue(settings.claim(IncomingMessage("ev-after", "chat-1", "Cliente", "teste", now + 60_000L), now + 60_000L))
    }

    @Test(timeout = 30_000)
    fun `claim preserves eventKey dedup and 60s cooldown on small 1s NTP clock skew`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context, now = { clock })
        val t0 = 100_000L
        val first = IncomingMessage("ev-1", "chat-1", "Cliente", "teste", t0)
        assertTrue(settings.claim(first, t0))

        // Pequeno recuo NTP de 1 s (<= CLOCK_BACK_SLACK_MS): mantém dedup, cooldown de 60 s e retenção das chaves.
        val skewedNow = t0 - 1_000L
        assertFalse(settings.claim(first.copy(timestamp = skewedNow), skewedNow))
        assertFalse(
            "cooldown de 60 s deve continuar ativo em recuo pequeno de 1 s",
            settings.claim(IncomingMessage("ev-2", "chat-1", "Cliente", "teste", skewedNow), skewedNow),
        )

        // Um claim em outra conversa durante o recuo de 1 s não pode podar as chaves recém-gravadas de ev-1/chat-1.
        assertTrue(settings.claim(IncomingMessage("ev-other", "chat-other", "Cliente", "teste", skewedNow), skewedNow))
        assertTrue(
            "chave dentro da folga de 10 min deve continuar retida",
            prefs.contains("event_${NotificationParser.digest("ev-1")}"),
        )
        assertEquals(t0, prefs.getLong("chat_${NotificationParser.digest("chat-1")}", -1L))

        // Após 60 s de t0, o cooldown de chat-1 vence para novo evento, mantendo dedup de ev-1.
        assertFalse(settings.claim(first.copy(timestamp = t0 + 60_000L), t0 + 60_000L))
        assertTrue(settings.claim(IncomingMessage("ev-2", "chat-1", "Cliente", "teste", t0 + 60_000L), t0 + 60_000L))
    }
}
