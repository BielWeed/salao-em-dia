package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.room.Room
import com.barberflow.app.AppStartup
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A PROVA de que a versão da Play Store não depende do modo "robô ligado" (spec F):
 * com KeepAlive desligado (BuildConfig.KEEP_ALIVE_FGS = false), o robô liga, lê, responde, o vigia o traz de volta
 * e os avisos tocam. Qualquer chamada ao serviço em primeiro plano derruba o teste.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotWithoutKeepAliveTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalLicense = robotLicenseProvider
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalBackground = RobotWatchdog.background
    private val originalListenerBackground = WhatsAppNotificationService.background
    private lateinit var db: AppDatabase
    private val starterCalls = mutableListOf<Intent>()
    private val chat = "wa:" + "b".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    @Before fun playVersion() = runBlocking {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.enabled = { false } // a versão da Play Store
        starterCalls.clear()
        KeepAlive.resetPendingForTest()
        // Registra em vez de lançar: um starter que lança é engolido pelo catch de KeepAlive.start e o teste não veria nada.
        KeepAlive.starter = { _, intent -> starterCalls += intent }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        WhatsAppNotificationService.background = { it.run() }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", listener)
        context.deleteDatabase("nk.db")
        db = Room.databaseBuilder(context, AppDatabase::class.java, "nk.db").build()
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "Cliente", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        Unit
    }

    @After fun restore() {
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        robotLicenseProvider = originalLicense
        AppStartup.listenerRebinder = originalRebinder
        RobotWatchdog.background = originalBackground
        WhatsAppNotificationService.background = originalListenerBackground
        MessagingSettings(context).setListenerConnected(false)
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        db.close()
        context.deleteDatabase("nk.db")
        AppDatabase.resetForTest()
    }

    private fun alert(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun noServiceStarted() {
        assertTrue("o starter foi chamado ${starterCalls.size} vez(es) com a flag desligada", starterCalls.isEmpty())
        assertNull("nenhum serviço em primeiro plano foi iniciado", shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        assertNull("nenhum serviço foi parado (a flag desligada não toca no serviço)", shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
        assertNull("e nenhuma falha do modo foi gravada", RobotWatchState(context).keepAliveFailure)
    }

    private fun sbn(body: String, at: Long): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente").setKey("peer").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat-nk")
            .setStyle(style)
            .build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, value, Process.myUserHandle(), at)
    }

    @Test(timeout = 30_000)
    fun `the owner turns the robot on without the always-on mode`() {
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.setPausedByOwner(context, false)
        KeepAlive.start(context) // o único ponto de chamada: com a flag desligada não faz nada
        KeepAlive.reconcile(context)
        assertTrue(!settings.paused)
        noServiceStarted()
    }

    @Test(timeout = 30_000)
    fun `stop and reconcile with a dead license also leave the service alone when the flag is off`() {
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        KeepAlive.stop(context)
        robotLicenseProvider = { false }
        KeepAlive.reconcile(context) // com a flag ligada isto pararia o serviço
        noServiceStarted()
    }

    @Test(timeout = 30_000)
    fun `the same calls with the flag ON do reach the starter, so the checks above can fail`() {
        KeepAlive.enabled = { true }
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        KeepAlive.start(context)
        assertEquals("controle: com a flag ligada o starter é chamado", 1, starterCalls.size)
    }

    @Test(timeout = 30_000)
    fun `the listener reads the notification and queues the reply without the always-on mode`() {
        val settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.activeNotificationsProvider = { arrayOf(sbn("oi", System.currentTimeMillis())) }
            val handled = CountDownLatch(1)
            service.operationalAttemptHandler = { handled.countDown(); null }
            service.onListenerConnected()
            assertTrue("a notificação entrou na fila de resposta", handled.await(5, TimeUnit.SECONDS))
            assertTrue(settings.listenerConnected)
            noServiceStarted()
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000)
    fun `the processor answers a customer with the always-on mode off`() = runBlocking {
        val bindings = ConversationBindings(db)
        bindings.observe(chat, "Cliente", clock)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
        val settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false; setListenerConnected(true) }
        val fake = FakeMessagingAdapter()
        val processor = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
        val result = processor.process(
            OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(OperationalEvent("m1", "oi", clock, false))),
        )
        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
    }

    @Test(timeout = 30_000)
    fun `the watchdog brings a dropped listener back and no alert rings`() {
        val settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false; setListenerConnected(false) }
        // O religar do Android funciona: a "reconexão" acontece quando o vigia a pede.
        AppStartup.listenerRebinder = { settings.setListenerConnected(true) }
        RobotWatchdog.run(context)
        assertTrue("o vigia religou", settings.listenerConnected)
        RobotWatchdog.run(context)
        assertNull(alert())
        assertEquals("e rearmou o próximo", 1, alarms.size)
        noServiceStarted()
    }

    @Test(timeout = 30_000)
    fun `the alerts fire without the always-on mode - disconnected, failures and hourly limit`() {
        val settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false; setListenerConnected(false) }
        AppStartup.listenerRebinder = { } // o religar não adianta
        RobotWatchdog.run(context)
        RobotWatchdog.run(context)
        assertEquals(RobotAlerts.TEXT_DESCONECTADO, alert()!!.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())

        RobotAlerts(context).clear()
        settings.setPausedByOwner(context, false)
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        RobotAlerts(context).drain(settings)
        assertNotNull(alert())

        RobotAlerts(context).clear()
        settings.setPausedByOwner(context, false)
        settings.pauseForGlobalHourlyLimit()
        RobotAlerts(context).drain(settings)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, alert()!!.channelId)
        noServiceStarted()
    }

    @Test(timeout = 30_000)
    fun `boot and update re-arm the watchdog and still never touch the service`() {
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, alarms.size)
        noServiceStarted()
    }
}
