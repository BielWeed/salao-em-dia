package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationProblem
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.runBlocking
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
 * Lote 0.5.96: recuperação imediata de [RobotWatchdog.onBootOrUpdate] quando a 1ª leitura da licença é `INVALID`,
 * `licenseRound` ativa/valida a licença e a 2ª leitura deixa de ser `INVALID`, espelhando as guardas de `run()`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotWatchdogReativa0596Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalClock = RobotWatchdog.clock
    private val originalElapsedClock = RobotWatchdog.elapsedClock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private fun alert(): Notification? = shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    @Before fun setUp() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        RobotWatchdogReceiver.resetTickInFlightForTest()
        MessagingSettings(context).apply { setListenerConnected(true); operationalEnabled = true; paused = false }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = { }
        grantListener(true)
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
        RobotWatchdog.clock = originalClock
        RobotWatchdog.elapsedClock = originalElapsedClock
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        RobotWatchdogReceiver.resetTickInFlightForTest()
        RobotWatchdog.cancel(context)
        KeepAlive.resetPendingForTest()
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
    }

    @Test fun `onBootOrUpdate clears stoppedForLicense and starts KeepAlive when license becomes VALID during licenseRound`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }

        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            notifications.cancelAll()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            KeepAlive.resetPendingForTest()
            RobotAlerts.resetBootAlertClearedForTest()
            starts = 0
            state.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = true,
                startRefused = true,
            )

            var licenseValid = false
            robotLicenseProvider = { licenseValid }
            RobotWatchdog.licenseRoundRunner = {
                licenseValid = true
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = true,
                    problem = null,
                )
            }

            RobotWatchdogReceiver().onReceive(context, Intent(action))

            assertNull(action, alert())
            assertNull(action, state.activeAlertKind)
            assertEquals(action, 1, alarms().size)
            assertFalse(action, state.keepAliveStoppedForLicense)
            assertFalse(action, state.keepAliveStoppedForUnconfirmedClock)
            assertFalse(action, state.keepAliveStartRefused)
            assertEquals("$action deve iniciar KeepAlive imediatamente após licença virar VALID", 1, starts)
        }
    }

    @Test fun `onBootOrUpdate clears stoppedForLicense and starts KeepAlive when license recovers during stillInvalid`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = false,
            startRefused = false,
        )

        var reads = 0
        robotLicenseProvider = { ++reads >= 3 }
        RobotWatchdog.licenseRoundRunner = {
            ActivationView(
                initialized = true,
                deviceCode = "ABCD-EFGH",
                activated = false,
                problem = ActivationProblem.PAID_EXPIRED,
            )
        }

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertNull(alert())
        assertNull(state.activeAlertKind)
        assertEquals(1, alarms().size)
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStoppedForUnconfirmedClock)
        assertEquals(1, starts)
    }

    @Test fun `onBootOrUpdate clears active activation alert even when trayCleared is false upon recovery`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = false,
            startRefused = false,
        )

        var licenseValid = false
        robotLicenseProvider = { licenseValid }
        RobotWatchdog.licenseRoundRunner = {
            licenseValid = true
            ActivationView(
                initialized = true,
                deviceCode = "ABCD-EFGH",
                activated = true,
                problem = null,
            )
        }

        RobotWatchdog.onBootOrUpdate(context, trayCleared = false, packageReplaced = false)

        assertNull(alert())
        assertNull(state.activeAlertKind)
        assertEquals(1, alarms().size)
        assertFalse(state.keepAliveStoppedForLicense)
        assertEquals(1, starts)
    }

    @Test fun `onBootOrUpdate does NOT start KeepAlive when paused is true or robot is disabled manually`() {
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }

        // 1) Pausado pela dona antes do boot: não chama licenseRound, não inicia KeepAlive e marca parada por licença.
        settings.paused = true
        var reads = 0
        var roundCalls = 0
        robotLicenseProvider = { ++reads >= 2 }
        RobotWatchdog.licenseRoundRunner = {
            roundCalls++
            null
        }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(0, roundCalls)
        assertEquals(0, starts)
        assertTrue(alarms().isEmpty())
        assertTrue(state.keepAliveStoppedForLicense)

        // 2) Robô desligado manualmente antes do boot: não arma vigia nem inicia KeepAlive.
        settings.setPausedByOwner(context, false)
        settings.operationalEnabled = false
        RobotAlerts.resetBootAlertClearedForTest()
        starts = 0
        reads = 0
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(0, starts)
        assertTrue(alarms().isEmpty())

        // 3) Pausado pela dona DURANTE licenseRound enquanto a licença volta a VALID: limpa parada por licença, mas NÃO inicia KeepAlive.
        settings.operationalEnabled = true
        settings.paused = false
        RobotAlerts.resetBootAlertClearedForTest()
        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = false,
            startRefused = true,
        )
        var licenseValid = false
        robotLicenseProvider = { licenseValid }
        RobotWatchdog.licenseRoundRunner = {
            settings.paused = true
            licenseValid = true
            ActivationView(initialized = true, deviceCode = "ABCD-EFGH", activated = true, problem = null)
        }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("robô pausado durante licenseRound não pode iniciar KeepAlive", 0, starts)
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStartRefused)
        assertNull(alert())

        // 4) Robô desligado manualmente DURANTE licenseRound enquanto a licença volta a VALID: NÃO inicia KeepAlive e cancela o vigia.
        settings.setPausedByOwner(context, false)
        RobotAlerts.resetBootAlertClearedForTest()
        KeepAlive.resetPendingForTest()
        while (shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService != null) Unit
        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = false,
            startRefused = true,
        )
        licenseValid = false
        RobotWatchdog.licenseRoundRunner = {
            settings.operationalEnabled = false
            licenseValid = true
            ActivationView(initialized = true, deviceCode = "ABCD-EFGH", activated = true, problem = null)
        }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("robô desligado manualmente durante licenseRound não pode iniciar KeepAlive", 0, starts)
        assertEquals(
            "robô desligado manualmente durante licenseRound deve chamar KeepAlive.stop",
            RoboLigadoService::class.java.name,
            shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService?.component?.className,
        )
        assertTrue(alarms().isEmpty())
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStartRefused)
    }

    @Test fun `onBootOrUpdate respects KeepAlive disabled permanentFailure and hourly pause on VALID recovery`() {
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }

        // 1) Modo Play (KeepAlive desabilitado): limpa stoppedForLicense e startRefused sem iniciar KeepAlive.
        KeepAlive.enabled = { false }
        state.setKeepAliveLicenseState(stoppedForLicense = true, stoppedForUnconfirmedClock = false, startRefused = true)
        var licenseValid = false
        robotLicenseProvider = { licenseValid }
        RobotWatchdog.licenseRoundRunner = {
            licenseValid = true
            null
        }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStartRefused)
        assertEquals(0, starts)

        // 2) Falha permanente no boot (sem troca de pacote): limpa stoppedForLicense e startRefused, mas NÃO inicia KeepAlive em loop.
        KeepAlive.enabled = { true }
        RobotAlerts.resetBootAlertClearedForTest()
        state.keepAlivePermanentFailure = true
        state.setKeepAliveLicenseState(stoppedForLicense = true, stoppedForUnconfirmedClock = false, startRefused = true)
        licenseValid = false
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStartRefused)
        assertTrue(state.keepAlivePermanentFailure)
        assertEquals(0, starts)

        // 3) Pausa horária (que volta sozinha): espelha run() e inicia KeepAlive na recuperação.
        RobotAlerts.resetBootAlertClearedForTest()
        state.keepAlivePermanentFailure = false
        settings.pauseForGlobalHourlyLimit()
        state.setKeepAliveLicenseState(stoppedForLicense = true, stoppedForUnconfirmedClock = false, startRefused = false)
        licenseValid = false
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(state.keepAliveStoppedForLicense)
        assertEquals(1, starts)
    }

    @Test fun `onBootOrUpdate keeps stoppedForLicense and skips KeepAlive when 2nd read is UNREADABLE`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = false,
            startRefused = true,
        )

        var reads = 0
        robotLicenseProvider = {
            if (++reads == 1) {
                false
            } else {
                throw IllegalStateException("disco ocupado")
            }
        }
        RobotWatchdog.licenseRoundRunner = { null }

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertNull(alert())
        assertEquals(1, alarms().size)
        assertTrue("erro transitório de leitura na 2ª leitura deve preservar stoppedForLicense", state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStartRefused)
        assertEquals(0, starts)
    }

    @Test fun `onBootOrUpdate skips KeepAlive when activation alert is active and 4th read turns UNREADABLE`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        state.setKeepAliveLicenseState(
            stoppedForLicense = false,
            stoppedForUnconfirmedClock = false,
            startRefused = true,
        )

        var reads = 0
        robotLicenseProvider = {
            if (++reads <= 3) {
                false
            } else {
                throw IllegalStateException("disco ocupado")
            }
        }
        RobotWatchdog.licenseRoundRunner = {
            ActivationView(
                initialized = true,
                deviceCode = "ABCD-EFGH",
                activated = false,
                problem = ActivationProblem.PAID_EXPIRED,
            )
        }

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(RobotAlertKind.PLANO_VENCIDO.name, state.activeAlertKind)
        assertEquals(
            RobotAlerts.TEXT_PLANO_VENCIDO,
            alert()?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
        )
        assertEquals(1, alarms().size)
        assertFalse(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStartRefused)
        assertEquals("alerta de ativação ativo após raiseLicenseAlert deve impedir KeepAlive.start em UNREADABLE", 0, starts)
    }

    @Test fun `onBootOrUpdate maintains alert cancel and stoppedForLicense when 2nd read stays INVALID`() {
        val state = RobotWatchState(context)
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        robotLicenseProvider = { false }
        RobotWatchdog.licenseRoundRunner = {
            ActivationView(
                initialized = true,
                deviceCode = "ABCD-EFGH",
                activated = false,
                problem = ActivationProblem.PAID_EXPIRED,
            )
        }

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(RobotAlertKind.PLANO_VENCIDO.name, state.activeAlertKind)
        assertEquals(
            RobotAlerts.TEXT_PLANO_VENCIDO,
            requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
        )
        assertTrue(alarms().isEmpty())
        assertTrue(state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStoppedForUnconfirmedClock)
        assertEquals(0, starts)
    }

    @Test fun `onBootOrUpdate stays silent keeps alarm armed and skips KeepAlive on unconfirmedClock`() {
        val keysDir = File(context.cacheDir, "wd-reativa-unconfirmed-${System.nanoTime()}").apply { mkdirs() }
        val state = RobotWatchState(context)
        var starts = 0
        var roundCalls = 0
        KeepAlive.starter = { _, _ -> starts++ }
        try {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            val t0 = Instant.parse("2026-03-18T15:00:00Z")
            var fakeNow = t0
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore(), uptime = { 0L }) { fakeNow }
            runBlocking { controller.initialize() }
            ActivationRuntime.setForTest(controller)
            robotLicenseProvider = ::readLicenseFromActivation
            RobotWatchdog.clock = { fakeNow.toEpochMilli() }
            RobotWatchdog.licenseRoundRunner = { roundCalls++; null }
            val issued = keys.issuer(issuedAt = t0).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
            fakeNow = issued.expiresAt.plus(Duration.ofDays(3))
            assertTrue(controller.expiredByUnconfirmedClock())

            RobotWatchdog.cancel(context)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

            assertEquals(0, roundCalls)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertEquals(1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
            assertEquals(0, starts)
        } finally {
            keysDir.deleteRecursively()
        }
    }
}
