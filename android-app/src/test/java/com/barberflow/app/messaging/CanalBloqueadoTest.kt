package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.VerifiedUpdate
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
import java.time.ZoneId

/**
 * Canal de notificação desligado pelo dono nas configurações do celular: o Android descarta o aviso em silêncio, sem
 * erro. Quem avisa não pode contar isso como "avisei" (gravaria "já avisei" e a guarda de som no vazio).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CanalBloqueadoTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private var clock = 1_700_000_000_000L
    private val minute = 60_000L
    private val watch get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

    private fun alerts() = RobotAlerts(context, now = { clock }, zone = { saoPaulo })
    private fun posted(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun block(channel: String) {
        manager.deleteNotificationChannel(channel)
        manager.createNotificationChannel(NotificationChannel(channel, "bloqueado", NotificationManager.IMPORTANCE_NONE))
    }

    @Before fun configuredRobot() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        watch.edit().clear().commit()
        context.getSharedPreferences("barber_flow_update_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { setListenerConnected(false); operationalEnabled = true; paused = false }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        MessagingSettings(context).setListenerConnected(false)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        manager.deleteNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        manager.deleteNotificationChannel(BookingAlerts.CHANNEL_ID)
        manager.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        context.getSharedPreferences("barber_flow_update_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // ---------- canal desligado pela dona ----------

    @Test fun `a blocked loud channel posts nothing and burns neither the active alert nor the sound guard`() {
        block(RobotAlerts.CHANNEL_PARADO)

        assertFalse("o Android descarta o aviso: não é \"avisei\"", alerts().raise(RobotAlertKind.FALHAS))

        assertNull(posted())
        // Nada ficou gravado: quando a dona religar o canal, a MESMA parada em andamento avisa, com som, sem esperar 30 min.
        assertNull(watch.getString("alert_active_kind", null))
        assertEquals(0L, watch.getLong("alert_last_sound_at", 0L))
        assertEquals(0L, watch.getLong("alert_active_resume_at", 0L))
        assertFalse(RobotAlerts(context).hasActiveAlert())
    }

    @Test fun `a blocked hourly pause channel posts nothing and keeps the pause notice pending`() {
        block(RobotAlerts.CHANNEL_PAUSA)
        val resumeAt = clock + 47 * minute

        assertFalse(alerts().raise(RobotAlertKind.PAUSA_HORA, resumeAt))

        assertNull(posted())
        assertNull(watch.getString("alert_active_kind", null))
        assertEquals(0L, watch.getLong("alert_active_resume_at", 0L))
    }

    @Test fun `a serious alert inside the sound guard is not lost when only the silent pause channel is blocked`() {
        watch.edit().putLong("alert_last_sound_at", clock - 10 * minute).commit() // tocou há 10 min: o aviso iria no silencioso
        block(RobotAlerts.CHANNEL_PAUSA)
        assertTrue("o canal que toca está aberto", RobotAlerts.areAlertsEnabled(context))

        assertTrue("o silencioso foi desligado, o que toca não: o aviso grave sai por ele", alerts().raise(RobotAlertKind.PLANO_VENCIDO))

        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals("PLANO_VENCIDO", watch.getString("alert_active_kind", null))
        assertEquals("tocou: a guarda de 30 min recomeça", clock, watch.getLong("alert_last_sound_at", 0L))
    }

    @Test fun `both channels blocked still posts nothing and burns nothing, even for a serious alert inside the guard`() {
        val soundAt = clock - 10 * minute
        watch.edit().putLong("alert_last_sound_at", soundAt).commit()
        block(RobotAlerts.CHANNEL_PAUSA)
        block(RobotAlerts.CHANNEL_PARADO)

        assertFalse(alerts().raise(RobotAlertKind.FALHAS))

        assertNull(posted())
        assertNull(watch.getString("alert_active_kind", null))
        assertEquals(soundAt, watch.getLong("alert_last_sound_at", 0L))
    }

    @Test fun `a blocked loud channel does not stop a silent alert that goes to the open pause channel`() {
        watch.edit().putLong("alert_last_sound_at", clock - 5 * minute).commit() // tocou há 5 min: o aviso sai silencioso
        block(RobotAlerts.CHANNEL_PARADO)

        assertTrue("o canal que toca está bloqueado, mas o aviso desta vez vai no silencioso, que está aberto", alerts().raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(posted()).channelId)
    }

    @Test fun `the Avisos desligados check still reports a blocked loud channel`() {
        assertTrue(RobotAlerts.areAlertsEnabled(context))
        block(RobotAlerts.CHANNEL_PARADO)
        assertFalse(RobotAlerts.areAlertsEnabled(context))
    }

    @Test fun `a blocked barber request channel posts nothing and reports it, so the thirty minute ring window is kept`() {
        manager.deleteNotificationChannel(BarberRequestAlerts.CHANNEL_ID)
        manager.createNotificationChannel(NotificationChannel(BarberRequestAlerts.CHANNEL_ID, "bloqueado", NotificationManager.IMPORTANCE_NONE))
        val chat = "wa:" + "a".repeat(64)

        assertFalse("false é o que impede o limite de 30 min de ser gasto no vazio", BarberRequestAlerts(context).raise(chat, "João Silva"))
        assertNull(shadowOf(manager).getNotification(chat, BarberRequestAlerts.NOTIFICATION_ID))
    }

    @Test fun `a blocked booking alerts channel posts nothing and returns false`() {
        block(BookingAlerts.CHANNEL_ID)
        val notice = BookingNotice(
            kind = BookingChangeKind.BOOKED,
            appointmentId = "a1",
            clientName = "Maria Souza",
            startsAtEpochMs = clock + 60 * minute,
            previousStartsAtEpochMs = null,
            serviceName = "Corte",
            professionalName = "Marcos",
            zone = saoPaulo,
            nowEpochMs = clock,
        )
        var notified = false

        assertFalse(BookingAlerts(context) { _, _, _ -> notified = true }.raise(notice))
        assertFalse(notified)
        assertNull(shadowOf(manager).getNotification("novo:a1", BookingAlerts.NOTIFICATION_ID))
    }

    @Test fun `a blocked new version channel does not burn the version code`() {
        val update = VerifiedUpdate(
            versionCode = 9, versionName = "0.6.9", downloadUrl = "https://updates.example.test/v9.apk",
            sha256 = "a".repeat(64), expiresAt = clock + 86_400_000L,
        )
        val notifier = UpdateNotification(context)
        manager.createNotificationChannel(NotificationChannel(UpdateNotification.CHANNEL_ID, "bloqueado", NotificationManager.IMPORTANCE_NONE))

        assertFalse(notifier.notifyIfNew(update, installedVersionCode = 1))
        assertNull(shadowOf(manager).getNotification(UpdateNotification.NOTIFICATION_ID))
        assertEquals("a versão continua por avisar", 0, SharedPrefsUpdateCheckStore(context).readLastNotifiedVersionCode())
    }

    @Test fun `alertsState detects blocked blind window, booking and barber request channels while ignoring the pause channel`() {
        assertEquals(RobotAlertsState.Enabled, RobotAlerts.alertsState(context))
        assertTrue(RobotAlerts.areAlertsEnabled(context))

        // Canal de pausa silenciosa desligado continua sendo aceito de propósito.
        block(RobotAlerts.CHANNEL_PAUSA)
        assertEquals(RobotAlertsState.Enabled, RobotAlerts.alertsState(context))
        assertTrue(RobotAlerts.areAlertsEnabled(context))

        block(BlindWindowNotice.CHANNEL_ID)
        assertFalse(RobotAlerts.areAlertsEnabled(context))
        assertEquals(
            RobotAlertsState.ChannelsOff(listOf(BlindWindowNotice.CHANNEL_NAME), includesBarberRequest = false),
            RobotAlerts.alertsState(context),
        )

        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        block(BookingAlerts.CHANNEL_ID)
        assertFalse(RobotAlerts.areAlertsEnabled(context))
        assertEquals(
            RobotAlertsState.ChannelsOff(listOf(BookingAlerts.CHANNEL_NAME), includesBarberRequest = false),
            RobotAlerts.alertsState(context),
        )

        block(BarberRequestAlerts.CHANNEL_ID)
        assertFalse(RobotAlerts.areAlertsEnabled(context))
        assertEquals(
            RobotAlertsState.ChannelsOff(
                listOf(BarberRequestAlerts.CHANNEL_NAME, BookingAlerts.CHANNEL_NAME),
                includesBarberRequest = true,
            ),
            RobotAlerts.alertsState(context),
        )

        // Quando o canal de parada está desligado, o alerta grave prevalece.
        block(RobotAlerts.CHANNEL_PARADO)
        assertEquals(RobotAlertsState.StopAlertsOff, RobotAlerts.alertsState(context))
    }
}
