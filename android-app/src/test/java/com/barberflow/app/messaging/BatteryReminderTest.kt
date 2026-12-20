package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class BatteryReminderTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private var clock = 1_700_000_000_000L

    private fun reminder(notifier: ((Int, Notification) -> Unit)? = null) =
        BatteryReminder(context, now = { clock }, notifier = notifier)

    private fun posted(): Notification? = shadowOf(manager).getNotification(BatteryReminder.NOTIFICATION_ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    @Before fun setUp() {
        clock = 1_700_000_000_000L
        context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        manager.cancelAll()
        manager.deleteNotificationChannel(BatteryReminder.CHANNEL_ID)
        shadowOf(manager).setNotificationsEnabled(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun `false posts one silent low-importance reminder on its own channel and id`() {
        assertNotEquals(RobotAlerts.NOTIFICATION_ID, BatteryReminder.NOTIFICATION_ID)
        reminder().check(false)

        val notice = requireNotNull(posted())
        assertEquals(BatteryReminder.TITLE, notice.title())
        assertEquals(BatteryReminder.TEXT, notice.text())
        assertEquals(BatteryReminder.TEXT, notice.bigText())
        assertEquals(BatteryReminder.CHANNEL_ID, notice.channelId)
        assertEquals(R.drawable.ic_stat_robo, notice.icon)
        assertTrue(notice.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertTrue(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        val channel = requireNotNull(manager.getNotificationChannel(BatteryReminder.CHANNEL_ID))
        assertEquals(BatteryReminder.CHANNEL_NAME, channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertNull(channel.sound)
    }

    @Test fun `false again within 24 hours does not repost`() {
        reminder().check(false)
        assertNotNull(posted())
        manager.cancelAll()

        clock += BatteryReminder.INTERVAL_MS - 1L
        reminder().check(false)
        assertNull(posted())
    }

    @Test fun `false after 24 hours reposts`() {
        reminder().check(false)
        manager.cancelAll()

        clock += BatteryReminder.INTERVAL_MS
        reminder().check(false)
        assertNotNull(posted())
    }

    @Test fun `clock moving backwards reposts and updates stored timestamp`() {
        reminder().check(false)
        manager.cancelAll()

        clock -= 60_000L
        reminder().check(false)
        assertNotNull(posted())
        manager.cancelAll()

        clock += 60_000L
        reminder().check(false)
        assertNull(posted())
    }

    @Test fun `true cancels the reminder without touching other alerts`() {
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        reminder().check(false)
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))

        reminder().check(true)
        assertNull(posted())
        assertNotNull(shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))

        reminder().check(true)
    }

    @Test fun `null does nothing`() {
        reminder().check(null)
        assertNull(posted())

        reminder().check(false)
        assertNotNull(posted())

        reminder().check(null)
        assertNotNull(posted())
    }

    @Test fun `without permission, notifications off, or SecurityException it does not throw and does not post`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        reminder().check(false)
        assertNull(posted())

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        reminder().check(false)
        assertNull(posted())

        shadowOf(manager).setNotificationsEnabled(true)
        reminder { _, _ -> throw SecurityException("sem permissão") }.check(false)
        assertNull(posted())

        reminder().check(false)
        assertNotNull(posted())
    }

    @Test fun `PendingIntent targets MainActivity with EXTRA_OPEN_BATERIA and request code 7114`() {
        reminder().check(false)
        val open = shadowOf(requireNotNull(requireNotNull(posted()).contentIntent))
        assertTrue(open.isActivityIntent)
        assertEquals(BatteryReminder.REQUEST_OPEN_BATERIA, open.requestCode)
        assertEquals(MainActivity::class.java.name, open.savedIntent.component!!.className)
        assertTrue(open.savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_BATERIA, false))
        assertTrue(MainActivity.wantsOpenBateria(open.savedIntent))
        assertFalse(MainActivity.wantsOpenRoboGuia(open.savedIntent))
        assertTrue(open.savedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(open.savedIntent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(open.savedIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(open.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertTrue(open.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
    }
}
