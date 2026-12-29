package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.activation.ActivationClockStore
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStorageException
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * O teste grátis visto de fora do controller: o robô, o vigia, o aviso de parada e o estado da tela
 * (desenho 19/12/2026, emendas 3, 8 e 9). Controller real, relógio e disco falsos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrialRobotTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background

    private lateinit var keys: TestKeys
    private lateinit var device: UUID
    private val clockStore = MemoryClockStore()
    private val store = MemoryActivationStore()
    private val t0 = Instant.parse("2026-12-19T12:00:00Z")
    private var now = t0
    private lateinit var controller: ActivationController

    private fun alert(): Notification? = shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun reminder(): Notification? = shadowOf(notifications).getNotification(TrialReminder.NOTIFICATION_ID)
    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    @Before fun setUp() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        keys = TestKeys(temporary.newFolder("vault"))
        controller = ActivationController(store, keys.verifier, { device }, clockStore) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)

        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("trial_reminder", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        MessagingSettings(context).apply { setListenerConnected(true); operationalEnabled = true; paused = false }
        robotLicenseProvider = ::readLicenseFromActivation
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = { }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.cancelAll()
    }

    @After fun restore() {
        ActivationRuntime.resetForTest()
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)
        MessagingSettings(context).setListenerConnected(false)
        AppDatabase.resetForTest()
    }

    private fun activateTrial(days: Long = 7): Instant {
        val expires = now.plus(Duration.ofDays(days))
        assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(keys.trialToken(device, now, expires)) })
        return expires
    }

    // ---- a porta do robô ----

    @Test fun `the robot door follows the trial with the process alive - same for every reader`() {
        val expires = activateTrial()
        now = expires.minusSeconds(1)
        assertTrue(controller.view().automationAllowed)
        assertTrue("o vigia lê a licença pela mesma vista", readLicenseFromActivation(context))

        now = expires
        assertFalse(controller.view().automationAllowed)
        assertFalse("o vigia e o serviço do robô também veem o vencimento", readLicenseFromActivation(context))
    }

    // ---- o vigia ----

    @Test fun `watchdog round with two days left posts the reminder once, with its own id`() {
        val expires = activateTrial()
        now = expires.minus(Duration.ofHours(24)) // 09:00 de 25/12 em SP (de madrugada o lembrete espera)
        RobotWatchdog.run(context)
        assertEquals("Seu teste grátis termina sábado, 26/12", reminder()!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull("o espaço do aviso de parada (7101) não é usado", alert())
        assertEquals(1, alarms().size)

        notifications.cancelAll()
        RobotWatchdog.run(context)
        assertNull("já avisei: não repete", reminder())
    }

    @Test fun `watchdog round with a week left stays quiet`() {
        activateTrial()
        RobotWatchdog.run(context)
        assertNull(reminder())
        assertNull(alert())
    }

    @Test fun `expired trial - the watchdog says the trial ended, not that the device is not activated`() {
        val expires = activateTrial()
        RobotWatchdog.arm(context)
        now = expires.plusSeconds(1)

        RobotWatchdog.run(context)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TITLE_STOPPED, raised.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(RobotAlerts.TEXT_TESTE_VENCIDO, raised.text())
        assertTrue(raised.text().contains("Seu teste grátis acabou"))
        assertFalse(raised.text().contains("não está ativado"))
        assertTrue("toque abre a tela Ativação", MainActivity.wantsOpenActivation(shadowOf(requireNotNull(raised.contentIntent)).savedIntent))
        assertTrue("o vigia se desliga", alarms().isEmpty())

        RobotWatchdog.run(context)
        assertEquals("sem repetir o toque", 1, shadowOf(notifications).size())
    }

    @Test fun `expired trial with the robot paused by the owner - the watchdog turns off without any alarm`() {
        val expires = activateTrial()
        MessagingSettings(context).paused = true
        RobotWatchdog.arm(context)
        now = expires.plusSeconds(1)

        RobotWatchdog.run(context)

        assertNull("robô pausado pela dona: nem aviso de teste vencido nem de ativação", alert())
        assertTrue("o vigia se desliga mesmo assim", alarms().isEmpty())
    }

    @Test fun `not a trial - the old not-activated alert is untouched`() {
        now = t0
        RobotWatchdog.run(context) // nada guardado: licença falsa
        assertEquals(RobotAlerts.TEXT_ATIVACAO, requireNotNull(alert()).text())
    }

    @Test fun `the trial-ended alert goes away when the device gets activated, and survives a robot-running check without license`() {
        val expires = activateTrial()
        now = expires.plusSeconds(1)
        RobotWatchdog.run(context)
        assertNotNull(alert())

        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        RobotAlerts(context).clearIfRunning(settings, licensed = false)
        assertNotNull("sem licença o aviso de teste vencido permanece", alert())

        RobotAlerts(context).clearActivationAlert()
        assertNull("depois de ativar o aviso sai da bandeja", alert())
    }

    @Test fun `the watchdog saves the clock file and the round never fails if that fails`() {
        val expires = activateTrial()
        now = expires.minus(Duration.ofDays(3))
        clockStore.value = null
        RobotWatchdog.run(context)
        assertEquals("a rodada do vigia grava o maior instante visto", now, clockStore.value)
        // disco do relógio quebrado: a rodada segue e o robô continua ligado
        val broken = object : ActivationClockStore {
            override fun read(): Instant? = throw ActivationStorageException()
            override fun write(value: Instant) = throw ActivationStorageException()
        }
        val other = ActivationController(store, keys.verifier, { device }, broken) { now }
        runBlocking { other.initialize() }
        ActivationRuntime.setForTest(other)
        RobotWatchdog.run(context)
        assertEquals(1, alarms().size)
    }

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms

    // ---- o estado que a tela lê ----

    @Test fun `robot status carries the trial fields from the same view`(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val expires = activateTrial()
            now = expires.minus(Duration.ofDays(5))
            readRobotStatus(context, db).also {
                assertTrue(it.licensed)
                assertEquals(expires, it.trialEndsAt)
                assertFalse("faltam 5 dias", it.trialEndingSoon)
                assertFalse(it.trialExpired)
            }
            now = expires.minus(Duration.ofHours(40))
            readRobotStatus(context, db).also {
                assertTrue(it.licensed)
                assertTrue("faltam menos de 2 dias", it.trialEndingSoon)
            }
            now = expires.plusSeconds(1)
            readRobotStatus(context, db).also {
                assertFalse(it.licensed)
                assertTrue(it.trialExpired)
                assertNull("vencido não mostra data de término", it.trialEndsAt)
                assertFalse(it.isActive)
                assertEquals(DeviceCode.format(device), it.deviceCode)
            }
        } finally {
            db.close()
        }
    }

    @Test fun `robot status of a permanent license has no trial fields`(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            assertEquals(ActivationResult.ACTIVATED, controller.activate(keys.issuer().issue(device)))
            readRobotStatus(context, db).also {
                assertTrue(it.licensed)
                assertNull(it.trialEndsAt)
                assertFalse(it.trialExpired)
                assertFalse(it.trialEndingSoon)
            }
        } finally {
            db.close()
        }
    }
}
