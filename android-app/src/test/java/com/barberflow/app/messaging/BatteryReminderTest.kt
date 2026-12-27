package com.barberflow.app.messaging

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import com.barberflow.app.MainActivity
import com.barberflow.app.R
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

    private class EditorSpy(context: Context) {
        val applyCalls = AtomicInteger(0)
        val commitCalls = AtomicInteger(0)
        val wrapped: Context = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun apply() {
                                applyCalls.incrementAndGet()
                                editor.apply()
                            }
                            override fun commit(): Boolean {
                                commitCalls.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }

        fun resetCounts() {
            applyCalls.set(0)
            commitCalls.set(0)
        }
    }

    private fun runOnWorker(block: () -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        val thread = Thread({
            try {
                block()
            } catch (error: Throwable) {
                failure.set(error)
            }
        }, "battery-reminder-test-worker")
        thread.start()
        thread.join(5_000L)
        assertFalse("worker thread timed out", thread.isAlive)
        failure.get()?.let { throw it }
    }

    @Test fun `check uses apply on Main thread and commit on worker thread`() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        val spy = EditorSpy(context)
        val prefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)

        spy.resetCounts()
        BatteryReminder(spy.wrapped, now = { clock }).check(false)
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertEquals(clock, prefs.getLong("last_reminded_at", -1L))
        assertNotNull(posted())

        clock += BatteryReminder.INTERVAL_MS
        spy.resetCounts()
        runOnWorker {
            BatteryReminder(spy.wrapped, now = { clock }).check(false)
        }
        assertEquals(0, spy.applyCalls.get())
        assertEquals(1, spy.commitCalls.get())
        assertEquals(clock, prefs.getLong("last_reminded_at", -1L))
        assertNotNull(posted())
    }

    @Test fun `reset uses apply on Main thread and commit on worker thread`() {
        assertEquals(Looper.getMainLooper(), Looper.myLooper())
        val spy = EditorSpy(context)
        val prefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)

        reminder().check(false)
        assertTrue(prefs.contains("last_reminded_at"))
        assertNotNull(posted())

        spy.resetCounts()
        BatteryReminder.reset(spy.wrapped)
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertFalse(prefs.contains("last_reminded_at"))
        assertNull(posted())

        reminder().check(false)
        assertTrue(prefs.contains("last_reminded_at"))
        assertNotNull(posted())

        spy.resetCounts()
        runOnWorker {
            BatteryReminder.reset(spy.wrapped)
        }
        assertEquals(0, spy.applyCalls.get())
        assertEquals(1, spy.commitCalls.get())
        assertFalse(prefs.contains("last_reminded_at"))
        assertNull(posted())
    }

    @Test fun `failure in deliver calls neither commit nor apply`() {
        val spy = EditorSpy(context)
        val prefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)

        spy.resetCounts()
        BatteryReminder(spy.wrapped, now = { clock }) { _, _ -> throw SecurityException("sem permissão") }.check(false)
        assertEquals(0, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertFalse(prefs.contains("last_reminded_at"))
        assertNull(posted())

        spy.resetCounts()
        runOnWorker {
            BatteryReminder(spy.wrapped, now = { clock }) { _, _ -> throw SecurityException("sem permissão") }.check(false)
        }
        assertEquals(0, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertFalse(prefs.contains("last_reminded_at"))
        assertNull(posted())
    }
}
