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
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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

/**
 * Lote 0.5.113: em [RobotWatchdog.onBootOrUpdate], licença `INVALID` confirmada (sem
 * `unconfirmedClock` e com `postRoundStatus == INVALID`) cancela os lembretes `7113`/`7109`/`7110`
 * preservando as chaves de dedupe, e após `7101`. Com `unconfirmedClock` ou recuperação para
 * `VALID`/`UNREADABLE`, os 3 lembretes permanecem vivos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchdogBootReminders05113Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val watchPrefs get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
    private val saoPaulo: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val minute = 60_000L
    private val t0 = 1_800_000_000_000L

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalClock = RobotWatchdog.clock
    private val originalElapsedClock = RobotWatchdog.elapsedClock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner

    private var nowMs = t0
    private var elapsedMs = 5_000L
    private val starts = mutableListOf<Intent>()

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun notification(id: Int): Notification? = shadowOf(notifications).getNotification(id)
    private fun watch() = RobotWatchState(context, now = { nowMs })
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    private fun activeTrialView() = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = true,
        problem = null,
        plan = ActivationPlan.TRIAL,
        trialExpiresAt = Instant.parse("2026-12-27T02:59:59Z"),
        trialLicenseId = UUID.fromString("11111111-1111-4111-8111-111111111111"),
    )

    private fun activePaidView() = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = true,
        problem = null,
        plan = ActivationPlan.PAID,
        expiresAt = Instant.parse("2026-04-19T02:59:59Z"),
        licenseId = UUID.fromString("33333333-3333-4333-8333-333333333333"),
    )

    private fun postAllReminders() {
        assertTrue(TrialReminder(context, zone = { saoPaulo }).notifyIfDue(activeTrialView(), Instant.parse("2026-12-26T15:00:00Z")))
        assertTrue(PaidReminder(context, zone = { saoPaulo }).notifyIfDue(activePaidView(), Instant.parse("2026-04-14T15:00:00Z")))
        BatteryReminder(context, now = { nowMs }).check(false)
        assertNotNull(notification(TrialReminder.NOTIFICATION_ID))
        assertNotNull(notification(PaidReminder.NOTIFICATION_ID))
        assertNotNull(notification(BatteryReminder.NOTIFICATION_ID))
    }

    private fun assertAllRemindersGone(label: String) {
        assertNull("$label: BatteryReminder (7113) deve sair", notification(BatteryReminder.NOTIFICATION_ID))
        assertNull("$label: TrialReminder (7109) deve sair", notification(TrialReminder.NOTIFICATION_ID))
        assertNull("$label: PaidReminder (7110) deve sair", notification(PaidReminder.NOTIFICATION_ID))
    }

    private fun assertAllRemindersKept(label: String) {
        assertNotNull("$label: BatteryReminder (7113) deve permanecer", notification(BatteryReminder.NOTIFICATION_ID))
        assertNotNull("$label: TrialReminder (7109) deve permanecer", notification(TrialReminder.NOTIFICATION_ID))
        assertNotNull("$label: PaidReminder (7110) deve permanecer", notification(PaidReminder.NOTIFICATION_ID))
    }

    private fun assertReminderDedupeKeysPreserved(label: String) {
        assertTrue(
            "$label: BatteryReminder.cancel deve preservar last_reminded_at",
            context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).contains("last_reminded_at"),
        )
        assertNotNull(
            "$label: TrialReminder.cancel deve preservar notified_license_id",
            context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).getString("notified_license_id", null),
        )
        assertNotNull(
            "$label: PaidReminder.cancel deve preservar notified_license_id",
            context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).getString("notified_license_id", null),
        )
    }

    private fun clearReminderPrefs() {
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun clearStoppedServices() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        appShadow.clearStartedServices()
        while (appShadow.nextStoppedService != null) Unit
    }

    private fun resetScenario(paused: Boolean = false) {
        nowMs = t0
        elapsedMs = 5_000L
        starts.clear()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        watchPrefs.edit().clear().commit()
        clearReminderPrefs()
        ActivationRuntime.resetForTest()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        notifications.cancelAll()
        clearStoppedServices()
        grantListener(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessagingSettings(context, now = { nowMs }).apply {
            setListenerConnected(false)
            operationalEnabled = true
            this.paused = paused
        }
        AppStartup.listenerRebinder = {}
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, intent -> starts += intent }
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.clock = { nowMs }
        RobotWatchdog.elapsedClock = { elapsedMs }
        RobotWatchdog.licenseRoundRunner = { null }
        robotLicenseProvider = { false }
    }

    private fun installUnconfirmedExpiredActivation(keysDir: File): ActivationController {
        val issuedBase = Instant.parse("2026-03-18T15:00:00Z")
        var fakeNow = issuedBase
        val keys = TestKeys(keysDir)
        val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val controller = ActivationController(
            MemoryActivationStore(),
            keys.verifier,
            { device },
            MemoryClockStore(),
            uptime = { 0L },
        ) { fakeNow }
        runBlocking { controller.initialize() }
        val issued = keys.issuer(issuedAt = issuedBase).issuePaid(device, 1, null)
        assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
        fakeNow = issued.expiresAt.plus(Duration.ofDays(3))
        assertTrue(controller.expiredByUnconfirmedClock())
        ActivationRuntime.setForTest(controller)
        robotLicenseProvider = ::readLicenseFromActivation
        return controller
    }

    @Before fun setUp() {
        resetScenario()
    }

    @After fun tearDown() {
        ActivationRuntime.resetForTest()
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        RobotWatchdog.clock = originalClock
        RobotWatchdog.elapsedClock = originalElapsedClock
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        RobotWatchdog.cancel(context)
        KeepAlive.resetPendingForTest()
        clearReminderPrefs()
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        notifications.cancelAll()
        clearStoppedServices()
        AppDatabase.resetForTest()
    }

    @Test fun `onBootOrUpdate cancels all three reminders after 7101 on confirmed INVALID and preserves dedupe keys`() {
        for (trayCleared in listOf(true, false)) {
            val tag = "trayCleared=$trayCleared"
            resetScenario()
            postAllReminders()
            val state = watch()
            val reads = AtomicInteger(0)
            val observedStillInvalid = AtomicBoolean(false)
            robotLicenseProvider = {
                if (reads.incrementAndGet() == 3) {
                    observedStillInvalid.set(true)
                    assertAllRemindersKept("$tag/stillInvalid")
                    assertEquals("$tag/stillInvalid: vigia ainda armado", 1, alarms().size)
                }
                false
            }

            RobotWatchdog.onBootOrUpdate(context, trayCleared = trayCleared)

            assertTrue("$tag: deve conferir stillInvalid", observedStillInvalid.get())
            assertEquals("$tag: leituras de licença", 4, reads.get())
            val firstAlert = requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)) { "$tag: 7101 deve sair" }
            assertEquals("$tag: canal", RobotAlerts.CHANNEL_PARADO, firstAlert.channelId)
            assertEquals(
                "$tag: texto",
                RobotAlerts.TEXT_ATIVACAO,
                firstAlert.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            val firstSnapshot = state.activeAlertSnapshot()
            assertEquals("$tag: kind", RobotAlertKind.ATIVACAO.name, firstSnapshot.kind)
            assertAllRemindersGone(tag)
            assertReminderDedupeKeysPreserved(tag)
            assertTrue("$tag: vigia cancelado", alarms().isEmpty())
            assertTrue("$tag: stoppedForLicense", state.keepAliveStoppedForLicense)
            assertFalse("$tag: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)

            // Idempotência: repetir onBootOrUpdate mantém lembretes cancelados, dedupe intacto e 7101 sem reposto.
            nowMs += minute
            RobotWatchdog.onBootOrUpdate(context, trayCleared = trayCleared)
            val repeatSnapshot = state.activeAlertSnapshot()
            assertEquals("$tag/repeat: kind", firstSnapshot.kind, repeatSnapshot.kind)
            assertEquals("$tag/repeat: lastSoundAt", firstSnapshot.lastSoundAt, repeatSnapshot.lastSoundAt)
            assertEquals(
                "$tag/repeat: when",
                firstAlert.`when`,
                requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)).`when`,
            )
            assertAllRemindersGone("$tag/repeat")
            assertReminderDedupeKeysPreserved("$tag/repeat")
            assertTrue("$tag/repeat: vigia segue cancelado", alarms().isEmpty())
        }

        // Pausado pela dona: não posta 7101 nem roda licenseRound, mas ainda cancela 7113/7109/7110 preservando dedupe.
        resetScenario(paused = true)
        postAllReminders()
        val pausedState = watch()
        val pausedRoundCalls = AtomicInteger(0)
        RobotWatchdog.licenseRoundRunner = {
            pausedRoundCalls.incrementAndGet()
            null
        }
        RobotWatchdog.onBootOrUpdate(context)
        assertEquals(0, pausedRoundCalls.get())
        assertNull(notification(RobotAlerts.NOTIFICATION_ID))
        assertAllRemindersGone("paused")
        assertReminderDedupeKeysPreserved("paused")
        assertTrue(alarms().isEmpty())
        assertTrue(pausedState.keepAliveStoppedForLicense)
        assertFalse(pausedState.keepAliveStoppedForUnconfirmedClock)

        // Sem POST_NOTIFICATIONS: não posta 7101 nem roda licenseRound, mas cancela 7113/7109/7110 preservando dedupe.
        resetScenario()
        postAllReminders()
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val noPermState = watch()
        val noPermRoundCalls = AtomicInteger(0)
        RobotWatchdog.licenseRoundRunner = {
            noPermRoundCalls.incrementAndGet()
            null
        }
        RobotWatchdog.onBootOrUpdate(context)
        assertEquals(0, noPermRoundCalls.get())
        assertNull(notification(RobotAlerts.NOTIFICATION_ID))
        assertAllRemindersGone("noPostPerm")
        assertReminderDedupeKeysPreserved("noPostPerm")
        assertTrue(alarms().isEmpty())
        assertTrue(noPermState.keepAliveStoppedForLicense)
        assertFalse(noPermState.keepAliveStoppedForUnconfirmedClock)
    }

    @Test fun `onBootOrUpdate keeps all three reminders when unconfirmedClock is true`() {
        val keysDir = File(context.cacheDir, "wd-boot-unconfirmed-05113-${System.nanoTime()}").apply { mkdirs() }
        try {
            resetScenario()
            installUnconfirmedExpiredActivation(keysDir)
            postAllReminders()
            val state = watch()
            val licenseRoundCalls = AtomicInteger(0)
            RobotWatchdog.licenseRoundRunner = {
                licenseRoundCalls.incrementAndGet()
                null
            }

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals(0, licenseRoundCalls.get())
            assertNull(notification(RobotAlerts.NOTIFICATION_ID))
            assertAllRemindersKept("unconfirmedClock")
            assertEquals(1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `onBootOrUpdate keeps all three reminders when postRoundStatus recovers to VALID or UNREADABLE`() {
        data class RecoveryCase(
            val label: String,
            val recoverInRound: Boolean,
            val recoverToValid: Boolean,
            val expectedReads: Int,
        )

        val cases = listOf(
            RecoveryCase("round->VALID", recoverInRound = true, recoverToValid = true, expectedReads = 2),
            RecoveryCase("round->UNREADABLE", recoverInRound = true, recoverToValid = false, expectedReads = 2),
            RecoveryCase("stillInvalid->VALID", recoverInRound = false, recoverToValid = true, expectedReads = 4),
            RecoveryCase("stillInvalid->UNREADABLE", recoverInRound = false, recoverToValid = false, expectedReads = 4),
        )

        for (case in cases) {
            val tag = case.label
            resetScenario()
            postAllReminders()
            val recovered = AtomicBoolean(false)
            val reads = AtomicInteger(0)
            RobotWatchdog.licenseRoundRunner = {
                if (case.recoverInRound) recovered.set(true)
                null
            }
            robotLicenseProvider = {
                val readIndex = reads.incrementAndGet()
                val shouldRecover = if (case.recoverInRound) recovered.get() else readIndex >= 3
                if (!shouldRecover) {
                    false
                } else if (case.recoverToValid) {
                    true
                } else {
                    throw IllegalStateException("disco ocupado")
                }
            }

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals("$tag: leituras de licença", case.expectedReads, reads.get())
            assertNull("$tag: não deve postar 7101", notification(RobotAlerts.NOTIFICATION_ID))
            assertAllRemindersKept(tag)
            assertEquals("$tag: vigia segue armado", 1, alarms().size)
        }
    }
}
