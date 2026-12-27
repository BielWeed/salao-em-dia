package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Ajustes de borda de [RobotAlerts] (0.5.98): canal silenciado sem bloqueio não queima a guarda de 30 min,
 * entrega silenciosa bem-sucedida limpa carimbo futuro de som e `resumeAt` só é persistido em `PAUSA_HORA`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotAlertsPolish0598Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private var clock = 1_700_000_000_000L
    private val minute = 60_000L
    private val watch get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)

    private fun alerts() = RobotAlerts(context, now = { clock }, zone = { saoPaulo })
    private fun posted(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun setChannelImportance(channelId: String, importance: Int) {
        val existing = manager.getNotificationChannel(channelId)
        if (existing != null) {
            existing.importance = importance
        } else {
            manager.createNotificationChannel(NotificationChannel(channelId, channelId, importance))
        }
    }

    @Before fun configuredRobot() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        watch.edit().clear().commit()
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        MessagingSettings(context).apply { setListenerConnected(false); operationalEnabled = true; paused = false }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @After fun restore() {
        MessagingSettings(context).setListenerConnected(false)
        manager.cancel(RobotAlerts.NOTIFICATION_ID)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PARADO)
        manager.deleteNotificationChannel(RobotAlerts.CHANNEL_PAUSA)
        watch.edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @Test fun `muted loud channel IMPORTANCE_LOW delivers without burning sound guard and restores ringing`() {
        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_LOW)
        assertFalse(RobotAlerts.isChannelBlocked(context, RobotAlerts.CHANNEL_PARADO))
        assertFalse(RobotAlerts.isChannelAudible(context, RobotAlerts.CHANNEL_PARADO))
        assertEquals(RobotAlertsState.Enabled, RobotAlerts.alertsState(context))

        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertTrue(alerts.hasActiveAlert())
        assertEquals(RobotAlertKind.FALHAS.name, RobotWatchState(context).activeAlertKind)
        assertEquals(0L, RobotWatchState(context).activeAlertResumeAt)
        assertEquals(0L, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))

        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_HIGH)
        assertTrue(RobotAlerts.isChannelAudible(context, RobotAlerts.CHANNEL_PARADO))
        alerts.clear()
        clock += 10 * minute

        assertTrue(alerts.raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals(clock, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `muted loud channel IMPORTANCE_MIN also avoids burning sound guard`() {
        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_MIN)
        assertFalse(RobotAlerts.isChannelBlocked(context, RobotAlerts.CHANNEL_PARADO))
        assertFalse(RobotAlerts.isChannelAudible(context, RobotAlerts.CHANNEL_PARADO))

        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertTrue(alerts.hasActiveAlert())
        assertEquals(0L, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `serious alert inside sound guard stays silent on open pause channel and preserves lastSoundAt`() {
        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_HIGH)
        setChannelImportance(RobotAlerts.CHANNEL_PAUSA, NotificationManager.IMPORTANCE_LOW)
        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        val originalSoundAt = clock
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals(originalSoundAt, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))

        alerts.clear()
        clock += 10 * minute

        assertTrue(alerts.raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(posted()).channelId)
        assertEquals(originalSoundAt, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `silent PAUSA_HORA delivery clears a future lastSoundAt so later serious alert rings`() {
        val futureSound = clock + 20 * minute
        val resumeAt = clock + 40 * minute
        watch.edit().putLong(RobotWatchState.KEY_LAST_SOUND_AT, futureSound).commit()

        val alerts = alerts()
        assertTrue(alerts.raise(RobotAlertKind.PAUSA_HORA, resumeAt = resumeAt))
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(posted()).channelId)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        assertEquals(resumeAt, RobotWatchState(context).activeAlertResumeAt)
        assertEquals(0L, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, -1L))

        clock += 25 * minute
        assertTrue(alerts.raise(RobotAlertKind.FALHAS))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals(clock, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `blocked PAUSA_HORA delivery leaves future lastSoundAt and active alert untouched`() {
        val futureSound = clock + 20 * minute
        watch.edit().putLong(RobotWatchState.KEY_LAST_SOUND_AT, futureSound).commit()
        setChannelImportance(RobotAlerts.CHANNEL_PAUSA, NotificationManager.IMPORTANCE_NONE)

        assertFalse(alerts().raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute))
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
        assertEquals(0L, RobotWatchState(context).activeAlertResumeAt)
        assertEquals(futureSound, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `failed PAUSA_HORA delivery throwing SecurityException leaves future lastSoundAt untouched`() {
        val futureSound = clock + 20 * minute
        watch.edit().putLong(RobotWatchState.KEY_LAST_SOUND_AT, futureSound).commit()
        var attempts = 0
        val failing = RobotAlerts(
            context,
            now = { clock },
            zone = { saoPaulo },
            notifier = { _, _ ->
                attempts++
                throw SecurityException("falha simulada")
            },
        )

        assertFalse(failing.raise(RobotAlertKind.PAUSA_HORA, resumeAt = clock + 40 * minute))
        assertEquals(1, attempts)
        assertNull(RobotWatchState(context).activeAlertKind)
        assertEquals(0L, RobotWatchState(context).activeAlertResumeAt)
        assertEquals(futureSound, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `non PAUSA_HORA alerts ignore bogus resumeAt and store zero`() {
        val alerts = alerts()
        for (kind in RobotAlertKind.values().filter { it != RobotAlertKind.PAUSA_HORA }) {
            clock += 40 * minute
            val bogusResumeAt = clock + 40 * minute
            assertTrue("$kind deve sair", alerts.raise(kind, resumeAt = bogusResumeAt))
            assertEquals(kind.name, RobotWatchState(context).activeAlertKind)
            assertEquals(0L, RobotWatchState(context).activeAlertResumeAt)
            assertEquals(0L, watch.getLong(RobotWatchState.KEY_ACTIVE_RESUME_AT, -1L))
            alerts.clear()
        }
    }

    @Test fun `isChannelAudible defaults to true on missing channel null manager or exception and respects IMPORTANCE_DEFAULT`() {
        assertTrue(RobotAlerts.isChannelAudible(context, "canal_inexistente"))

        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_DEFAULT)
        assertTrue(RobotAlerts.isChannelAudible(context, RobotAlerts.CHANNEL_PARADO))

        val nullManagerContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }
        assertTrue(RobotAlerts.isChannelAudible(nullManagerContext, RobotAlerts.CHANNEL_PARADO))

        val throwingContext = object : ContextWrapper(context) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.NOTIFICATION_SERVICE) throw RuntimeException("sistema indisponível")
                return super.getSystemService(name)
            }
        }
        assertTrue(RobotAlerts.isChannelAudible(throwingContext, RobotAlerts.CHANNEL_PARADO))
    }

    @Test fun `fallback to muted loud channel when pause channel is blocked keeps original lastSoundAt`() {
        val originalSoundAt = clock - 10 * minute
        watch.edit().putLong(RobotWatchState.KEY_LAST_SOUND_AT, originalSoundAt).commit()
        setChannelImportance(RobotAlerts.CHANNEL_PAUSA, NotificationManager.IMPORTANCE_NONE)
        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_LOW)

        assertTrue(alerts().raise(RobotAlertKind.PLANO_VENCIDO))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals(RobotAlertKind.PLANO_VENCIDO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(originalSoundAt, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, 0L))
    }

    @Test fun `muted loud channel delivery with future lastSoundAt clears the future timestamp`() {
        val futureSound = clock + 20 * minute
        watch.edit().putLong(RobotWatchState.KEY_LAST_SOUND_AT, futureSound).commit()
        setChannelImportance(RobotAlerts.CHANNEL_PARADO, NotificationManager.IMPORTANCE_LOW)

        assertTrue(alerts().raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        assertEquals(RobotAlertKind.DESCONECTADO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(0L, watch.getLong(RobotWatchState.KEY_LAST_SOUND_AT, -1L))
    }
}
