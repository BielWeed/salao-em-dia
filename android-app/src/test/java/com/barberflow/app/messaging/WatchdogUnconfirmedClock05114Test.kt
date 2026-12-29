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
import com.barberflow.app.activation.ActivationProblem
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
 * Lote 0.5.114: alinha [RobotWatchdog.run] e [RobotWatchdog.onBootOrUpdate] com [KeepAlive.reconcile]
 * sob `expiredByUnconfirmedClock`: preserva `7113`/`7109`/`7110`, chaves de dedupe e o alarme do
 * vigia (e grava `stoppedForUnconfirmedClock = true`) quando o relógio não está confirmado, inclusive
 * se a dúvida surgir durante `licenseRound` ou `raiseLicenseAlert`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchdogUnconfirmedClock05114Test {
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
            "$label: BatteryReminder deve preservar last_reminded_at",
            context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).contains("last_reminded_at"),
        )
        assertNotNull(
            "$label: TrialReminder deve preservar notified_license_id",
            context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).getString("notified_license_id", null),
        )
        assertNotNull(
            "$label: PaidReminder deve preservar notified_license_id",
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

    private class ClockActivationFixture(
        val controller: ActivationController,
        private val flipAction: () -> Unit,
    ) {
        fun flipToUnconfirmedExpired() {
            flipAction()
            assertTrue("após virada de relógio, expiredByUnconfirmedClock deve ser true", controller.expiredByUnconfirmedClock())
        }
    }

    private val fixtureSeq = AtomicInteger(0)

    private fun installUnactivatedFixture(keysDir: File): ClockActivationFixture {
        val issuedBase = Instant.parse("2026-03-18T15:00:00Z")
        var fakeNow = issuedBase
        val caseDir = File(keysDir, "keys-${fixtureSeq.incrementAndGet()}").apply { mkdirs() }
        val keys = TestKeys(caseDir)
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
        assertFalse("antes da ativação, expiredByUnconfirmedClock deve ser false", controller.expiredByUnconfirmedClock())
        ActivationRuntime.setForTest(controller)
        return ClockActivationFixture(controller) {
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
            fakeNow = issued.expiresAt.plus(Duration.ofDays(3))
        }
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

    @Test fun `run keeps all three reminders and alarm under unconfirmedClock and cancels all three when confirmed invalid`() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        val keysDir = File(context.cacheDir, "wd-run-unconfirmed-05114-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1) Relógio não confirmado (ativo e pausado): preserva 7113/7109/7110, dedupe e alarme.
            for (paused in listOf(false, true)) {
                val tag = "run/paused=$paused/unconfirmedClock"
                resetScenario(paused = paused)
                val fixture = installUnactivatedFixture(keysDir)
                fixture.flipToUnconfirmedExpired()
                robotLicenseProvider = ::readLicenseFromActivation
                postAllReminders()
                val state = watch()
                state.keepAliveStartRefused = true

                RobotWatchdog.run(context)

                assertAllRemindersKept(tag)
                assertReminderDedupeKeysPreserved(tag)
                assertEquals("$tag: alarme permanece armado", 1, alarms().size)
                assertTrue("$tag: stoppedForLicense", state.keepAliveStoppedForLicense)
                assertTrue("$tag: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
                assertFalse("$tag: keepAliveStartRefused", state.keepAliveStartRefused)
                assertNotNull("$tag: para serviço KeepAlive", appShadow.nextStoppedService)
                if (paused) {
                    assertNull("$tag: pausado não posta 7101", notification(RobotAlerts.NOTIFICATION_ID))
                }

                // Idempotência: segunda rodada mantém lembretes e alarme intactos.
                nowMs += minute
                RobotWatchdog.run(context)
                assertAllRemindersKept("$tag/repeat")
                assertReminderDedupeKeysPreserved("$tag/repeat")
                assertEquals("$tag/repeat: alarme permanece armado", 1, alarms().size)
                assertTrue("$tag/repeat: stoppedForLicense", state.keepAliveStoppedForLicense)
                assertTrue("$tag/repeat: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
            }

            // 2) Inválido confirmado (unconfirmedClock == false): cancela 7113/7109/7110 preservando dedupe e alarme sai.
            resetScenario(paused = false)
            postAllReminders()
            val confirmedState = watch()
            confirmedState.keepAliveStartRefused = true

            RobotWatchdog.run(context)

            assertAllRemindersGone("run/confirmedInvalid")
            assertReminderDedupeKeysPreserved("run/confirmedInvalid")
            assertNotNull("run/confirmedInvalid: 7101 deve sair", notification(RobotAlerts.NOTIFICATION_ID))
            assertTrue("run/confirmedInvalid: alarme cancelado", alarms().isEmpty())
            assertTrue("run/confirmedInvalid: stoppedForLicense", confirmedState.keepAliveStoppedForLicense)
            assertFalse("run/confirmedInvalid: stoppedForUnconfirmedClock", confirmedState.keepAliveStoppedForUnconfirmedClock)
            assertFalse("run/confirmedInvalid: keepAliveStartRefused", confirmedState.keepAliveStartRefused)
            assertNotNull("run/confirmedInvalid: para serviço KeepAlive", appShadow.nextStoppedService)
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `onBootOrUpdate keeps all three reminders and alarm when unconfirmedClock turns true during licenseRound or raiseLicenseAlert`() {
        val keysDir = File(context.cacheDir, "wd-boot-mid-unconfirmed-05114-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1) Virada durante licenseRound: pula raiseLicenseAlert (sem 7101), preserva 7113/7109/7110, dedupe e alarme.
            resetScenario()
            val roundFixture = installUnactivatedFixture(keysDir)
            postAllReminders()
            val roundState = watch()
            val roundReads = AtomicInteger(0)
            robotLicenseProvider = { ctx ->
                roundReads.incrementAndGet()
                readLicenseFromActivation(ctx)
            }
            RobotWatchdog.licenseRoundRunner = {
                roundFixture.flipToUnconfirmedExpired()
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                )
            }

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals("round: leituras de licença", 2, roundReads.get())
            assertNull("round: não deve postar 7101 após virada em licenseRound", notification(RobotAlerts.NOTIFICATION_ID))
            assertAllRemindersKept("round")
            assertReminderDedupeKeysPreserved("round")
            assertEquals("round: alarme permanece armado", 1, alarms().size)
            assertTrue("round: stoppedForLicense", roundState.keepAliveStoppedForLicense)
            assertTrue("round: stoppedForUnconfirmedClock", roundState.keepAliveStoppedForUnconfirmedClock)
            assertFalse("round: keepAliveStartRefused", roundState.keepAliveStartRefused)
            assertTrue("round: nunca inicia serviço", starts.isEmpty())

            // Idempotência: segunda chamada encontra unconfirmedClock logo na entrada sem licenseRound nem cancelamento.
            nowMs += minute
            RobotWatchdog.onBootOrUpdate(context)
            assertEquals("round/repeat: apenas leitura inicial de licença", 3, roundReads.get())
            assertNull("round/repeat: segue sem 7101", notification(RobotAlerts.NOTIFICATION_ID))
            assertAllRemindersKept("round/repeat")
            assertReminderDedupeKeysPreserved("round/repeat")
            assertEquals("round/repeat: alarme permanece armado", 1, alarms().size)
            assertTrue("round/repeat: stoppedForUnconfirmedClock", roundState.keepAliveStoppedForUnconfirmedClock)

            // 2) Virada durante raiseLicenseAlert (stillInvalid): recheca após alerta, preserva 7113/7109/7110, dedupe e alarme.
            resetScenario()
            val alertFixture = installUnactivatedFixture(keysDir)
            postAllReminders()
            val alertState = watch()
            val alertReads = AtomicInteger(0)
            robotLicenseProvider = { ctx ->
                if (alertReads.incrementAndGet() == 3) {
                    alertFixture.flipToUnconfirmedExpired()
                }
                readLicenseFromActivation(ctx)
            }

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals("stillInvalid: leituras de licença", 4, alertReads.get())
            val alert = requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)) {
                "stillInvalid: 7101 já saiu porque stillInvalid ainda leu INVALID"
            }
            assertEquals(
                "stillInvalid: texto de ATIVACAO",
                RobotAlerts.TEXT_ATIVACAO,
                alert.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            assertAllRemindersKept("stillInvalid")
            assertReminderDedupeKeysPreserved("stillInvalid")
            assertEquals("stillInvalid: alarme permanece armado", 1, alarms().size)
            assertTrue("stillInvalid: stoppedForLicense", alertState.keepAliveStoppedForLicense)
            assertTrue("stillInvalid: stoppedForUnconfirmedClock", alertState.keepAliveStoppedForUnconfirmedClock)
            assertFalse("stillInvalid: keepAliveStartRefused", alertState.keepAliveStartRefused)
            assertTrue("stillInvalid: nunca inicia serviço", starts.isEmpty())
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `run with real licenseRoundRunner keeps all three reminders while posting PLANO_VENCIDO under unconfirmedClock`() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        val keysDir = File(context.cacheDir, "wd-run-real-round-05114-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1) Relógio não confirmado com runLicenseRound real: reconciliação não cancela 7109/7110,
            //    run() mantém 7113/7109/7110, dedupe e alarme, e ainda posta 7101 PLANO_VENCIDO (PaidRobotTest).
            resetScenario(paused = false)
            val fixture = installUnactivatedFixture(keysDir)
            fixture.flipToUnconfirmedExpired()
            robotLicenseProvider = ::readLicenseFromActivation
            RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
            postAllReminders()
            val state = watch()

            RobotWatchdog.run(context)

            val alert = requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)) {
                "unconfirmedClock em run() deve manter o aviso 7101 PLANO_VENCIDO"
            }
            assertEquals(
                "texto de PLANO_VENCIDO",
                RobotAlerts.TEXT_PLANO_VENCIDO,
                alert.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            assertAllRemindersKept("run/realRound/unconfirmedClock")
            assertReminderDedupeKeysPreserved("run/realRound/unconfirmedClock")
            assertEquals("run/realRound/unconfirmedClock: alarme permanece armado", 1, alarms().size)
            assertTrue("run/realRound/unconfirmedClock: stoppedForLicense", state.keepAliveStoppedForLicense)
            assertTrue("run/realRound/unconfirmedClock: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
            assertFalse("run/realRound/unconfirmedClock: keepAliveStartRefused", state.keepAliveStartRefused)
            assertNotNull("run/realRound/unconfirmedClock: para serviço KeepAlive", appShadow.nextStoppedService)

            // 2) Controle confirmado com view PAID_EXPIRED: cancela os 3 lembretes preservando dedupe e alarme sai.
            resetScenario(paused = false)
            RobotWatchdog.licenseRoundRunner = {
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                )
            }
            postAllReminders()
            val confirmedState = watch()

            RobotWatchdog.run(context)

            val confirmedAlert = requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)) {
                "confirmedInvalid em run() deve postar 7101 PLANO_VENCIDO"
            }
            assertEquals(
                "texto de PLANO_VENCIDO confirmado",
                RobotAlerts.TEXT_PLANO_VENCIDO,
                confirmedAlert.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            assertAllRemindersGone("run/paidExpired/confirmed")
            assertReminderDedupeKeysPreserved("run/paidExpired/confirmed")
            assertTrue("run/paidExpired/confirmed: alarme cancelado", alarms().isEmpty())
            assertTrue("run/paidExpired/confirmed: stoppedForLicense", confirmedState.keepAliveStoppedForLicense)
            assertFalse("run/paidExpired/confirmed: stoppedForUnconfirmedClock", confirmedState.keepAliveStoppedForUnconfirmedClock)
            assertNotNull("run/paidExpired/confirmed: para serviço KeepAlive", appShadow.nextStoppedService)
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }
}
