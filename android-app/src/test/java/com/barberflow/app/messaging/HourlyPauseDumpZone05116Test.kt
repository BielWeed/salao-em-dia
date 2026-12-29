package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Garante que o diário do robô, o `dump` do serviço e o fallback de `PAUSA_HORA` usam o fuso da loja
 * (ou [DEFAULT_STORE_ZONE] em caso de ausência/falha), nunca o fuso do aparelho (`ZoneId.systemDefault()`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HourlyPauseDumpZone05116Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val safetyPrefs: SharedPreferences
        get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val watchPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
    private val diaryPrefs: SharedPreferences
        get() = context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE)
    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before
    fun setUp() {
        manager.cancelAll()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        diaryPrefs.edit().clear().commit()
        FileDispatcherCacheStore.clear(context)
        WhatsAppNotificationService.activeInstance = null
        WhatsAppNotificationService.background = { it.run() }
        MessagingSettings(context).setListenerConnected(false)
    }

    @After
    fun tearDown() {
        WhatsAppNotificationService.background = originalListenerBackground
        WhatsAppNotificationService.activeInstance = null
        MessagingSettings(context).setListenerConnected(false)
        FileDispatcherCacheStore.clear(context)
        manager.cancelAll()
        safetyPrefs.edit().clear().commit()
        watchPrefs.edit().clear().commit()
        diaryPrefs.edit().clear().commit()
        AppDatabase.resetForTest()
    }

    private fun captureDump(service: WhatsAppNotificationService): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        service.dumpForTest(null, pw, null)
        pw.flush()
        return sw.toString()
    }

    @Test
    fun `robot diary report defaults to DEFAULT_STORE_ZONE when device zone is UTC`() {
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            RobotDiary(context, now = { 3_600_000L }).recordDisconnected()

            val lines = RobotDiary(context).report(null)

            val joined = lines.joinToString("\n")
            assertTrue(joined, lines.contains("31/12 22:00:00 Android desligou o ouvinte"))
            assertFalse(joined, lines.contains("01/01 01:00:00 Android desligou o ouvinte"))
        } finally {
            TimeZone.setDefault(prevTz)
        }
    }

    @Test
    fun `dump formats diary events using store timezone saved in bot_settings`() {
        val recordedAt = Instant.parse("2025-06-15T01:00:00Z").toEpochMilli()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            runBlocking {
                db.dao().saveSettings(BotSettingsEntity(timezone = "America/Rio_Branco"))
            }
            RobotDiary(context, now = { recordedAt }).recordDisconnected()
            val service = controller.get()
            service.databaseProvider = { db }

            val output = captureDump(service)

            assertTrue(output, output.contains("14/06 20:00:00 Android desligou o ouvinte"))
            assertFalse(output, output.contains("15/06 01:00:00 Android desligou o ouvinte"))
            assertFalse(output, output.contains("14/06 22:00:00 Android desligou o ouvinte"))
        } finally {
            controller.destroy()
            db.close()
            TimeZone.setDefault(prevTz)
        }
    }

    @Test
    fun `dump falls back to DEFAULT_STORE_ZONE when databaseProvider fails`() {
        val recordedAt = 3_600_000L
        val dbCalls = AtomicInteger(0)
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            RobotDiary(context, now = { recordedAt }).recordDisconnected()
            val service = controller.get()
            service.databaseProvider = {
                dbCalls.incrementAndGet()
                throw IllegalStateException("db")
            }

            val output = captureDump(service)

            assertTrue("Esperava consulta ao databaseProvider", dbCalls.get() >= 1)
            assertTrue(output, output.contains("31/12 22:00:00 Android desligou o ouvinte"))
            assertFalse(output, output.contains("01/01 01:00:00 Android desligou o ouvinte"))
        } finally {
            controller.destroy()
            TimeZone.setDefault(prevTz)
        }
    }

    @Test(timeout = 30_000)
    fun `hourly pause alert from service falls back to DEFAULT_STORE_ZONE when databaseProvider fails`() {
        val dbCalls = AtomicInteger(0)
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
            pauseForGlobalHourlyLimit()
        }
        val resumeAt = safetyPrefs.getLong("op_hourly_limit_resume_at", -1L)
        assertTrue("resumeAt deveria estar gravado", resumeAt > 0L)
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            val service = controller.get()
            service.databaseProvider = {
                dbCalls.incrementAndGet()
                throw IllegalStateException("db")
            }
            service.activeNotificationsProvider = { emptyArray() }

            service.onListenerConnected()

            val deadline = System.nanoTime() + 10_000_000_000L
            var posted = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
            while (posted == null && System.nanoTime() < deadline) {
                Thread.sleep(10L)
                posted = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
            }
            val notification = requireNotNull(posted) {
                "Esperava notificação de PAUSA_HORA publicada pelo serviço (dbCalls=${dbCalls.get()}, signal=${safetyPrefs.getString("op_alert_signal", null)})"
            }
            assertTrue("Esperava consulta ao databaseProvider em reconciliação e resolveAlertZone", dbCalls.get() >= 2)
            assertEquals(RobotAlerts.CHANNEL_PAUSA, notification.channelId)
            val actualTitle = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val actualText = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
            assertEquals(RobotAlerts.pauseTitle(resumeAt, DEFAULT_STORE_ZONE), actualTitle)
            assertNotEquals(RobotAlerts.pauseTitle(resumeAt, ZoneId.systemDefault()), actualTitle)
            assertEquals(RobotAlerts.pauseText(resumeAt, DEFAULT_STORE_ZONE), actualText)
            assertNotEquals(RobotAlerts.pauseText(resumeAt, ZoneId.systemDefault()), actualText)
            assertTrue(settings.paused)
        } finally {
            controller.destroy()
            TimeZone.setDefault(prevTz)
        }
    }
}
