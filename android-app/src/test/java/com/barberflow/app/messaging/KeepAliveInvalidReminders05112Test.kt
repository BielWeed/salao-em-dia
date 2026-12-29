package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
 * Lote 0.5.112 (Opção B): quando [KeepAlive.reconcile] encontra licença `INVALID` sem
 * `unconfirmedClock`, roda `licenseRound` e dispara `7101` (quando deve avisar) antes de
 * cancelar `7113`/`7109`/`7110` (fora de `startStopLock` e de `RobotAlerts.LOCK`), preservando
 * os lembretes se a licença se recuperar em `licenseRound` ou `stillInvalid`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeepAliveInvalidReminders05112Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val watchPrefs get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val saoPaulo: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val minute = 60_000L
    private val t0 = 1_800_000_000_000L

    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalClock = RobotWatchdog.clock
    private val originalElapsedClock = RobotWatchdog.elapsedClock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner

    private var nowMs = t0
    private var elapsedMs = 5_000L
    private val starts = mutableListOf<Intent>()

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun notification(id: Int): Notification? = shadowOf(notifications).getNotification(id)
    private fun watch() = RobotWatchState(context, now = { nowMs })

    private fun trialEndsAt() = Instant.parse("2026-12-27T02:59:59Z")
    private fun trialNow() = Instant.parse("2026-12-26T15:00:00Z")
    private fun paidEndsAt() = Instant.parse("2026-04-19T02:59:59Z")
    private fun paidNow() = Instant.parse("2026-04-14T15:00:00Z")

    private fun activeTrialView() = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = true,
        problem = null,
        plan = ActivationPlan.TRIAL,
        trialExpiresAt = trialEndsAt(),
        trialLicenseId = UUID.fromString("11111111-1111-4111-8111-111111111111"),
    )

    private fun activePaidView() = ActivationView(
        initialized = true,
        deviceCode = "ABCD-EFGH",
        activated = true,
        problem = null,
        plan = ActivationPlan.PAID,
        expiresAt = paidEndsAt(),
        licenseId = UUID.fromString("33333333-3333-4333-8333-333333333333"),
    )

    private fun postAllReminders() {
        assertTrue(TrialReminder(context, zone = { saoPaulo }).notifyIfDue(activeTrialView(), trialNow()))
        assertTrue(PaidReminder(context, zone = { saoPaulo }).notifyIfDue(activePaidView(), paidNow()))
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

    private fun resetScenario(keepAliveEnabled: Boolean, paused: Boolean = false) {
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
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessagingSettings(context, now = { nowMs }).apply {
            operationalEnabled = true
            this.paused = paused
        }
        KeepAlive.enabled = { keepAliveEnabled }
        KeepAlive.starter = { _, intent -> starts += intent }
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
        resetScenario(keepAliveEnabled = true)
    }

    @After fun tearDown() {
        ActivationRuntime.resetForTest()
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.clock = originalClock
        RobotWatchdog.elapsedClock = originalElapsedClock
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        RobotWatchdog.cancel(context)
        KeepAlive.resetPendingForTest()
        clearReminderPrefs()
        notifications.cancelAll()
        clearStoppedServices()
        AppDatabase.resetForTest()
    }

    @Test fun `confirmed INVALID posts 7101 before cancelling reminders and watchdog and is idempotent for both KeepAlive modes`() {
        data class AlertCase(
            val label: String,
            val view: ActivationView?,
            val expectedKind: RobotAlertKind,
            val expectedText: String,
            val expectPlanRemindersAliveInStillInvalid: Boolean,
        )

        val cases = listOf(
            AlertCase(
                label = "TESTE_VENCIDO",
                view = ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.TRIAL_EXPIRED,
                ),
                expectedKind = RobotAlertKind.TESTE_VENCIDO,
                expectedText = RobotAlerts.TEXT_TESTE_VENCIDO,
                // reconcilePlanReminders já cancela 7109/7110 quando a view inicializada não está ativa.
                expectPlanRemindersAliveInStillInvalid = false,
            ),
            AlertCase(
                label = "PLANO_VENCIDO",
                view = ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                ),
                expectedKind = RobotAlertKind.PLANO_VENCIDO,
                expectedText = RobotAlerts.TEXT_PLANO_VENCIDO,
                expectPlanRemindersAliveInStillInvalid = false,
            ),
            AlertCase(
                label = "ATIVACAO",
                view = null,
                expectedKind = RobotAlertKind.ATIVACAO,
                expectedText = RobotAlerts.TEXT_ATIVACAO,
                // Sem view de licenseRound, todos os 3 lembretes ficam vivos até cancelExpiredPlanReminders pós-7101.
                expectPlanRemindersAliveInStillInvalid = true,
            ),
        )

        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        for (keepAliveEnabled in listOf(true, false)) {
            for (case in cases) {
                val tag = "enabled=$keepAliveEnabled/${case.label}"
                resetScenario(keepAliveEnabled = keepAliveEnabled)
                postAllReminders()
                val state = watch()
                if (keepAliveEnabled) state.keepAliveStartRefused = true
                RobotWatchdog.arm(context)
                assertEquals(1, alarms().size)
                RobotWatchdog.licenseRoundRunner = { case.view }

                val reads = AtomicInteger(0)
                val observedStillInvalid = AtomicBoolean(false)
                robotLicenseProvider = {
                    val readIndex = reads.incrementAndGet()
                    if (readIndex == 3) {
                        observedStillInvalid.set(true)
                        // Opção B: antes de postar 7101, bateria (e 7109/7110 sem view) e vigia ainda estão ativos.
                        assertNotNull("$tag: 7113 ainda deve estar vivo em stillInvalid", notification(BatteryReminder.NOTIFICATION_ID))
                        if (case.expectPlanRemindersAliveInStillInvalid) {
                            assertNotNull("$tag: 7109 ainda deve estar vivo em stillInvalid", notification(TrialReminder.NOTIFICATION_ID))
                            assertNotNull("$tag: 7110 ainda deve estar vivo em stillInvalid", notification(PaidReminder.NOTIFICATION_ID))
                        }
                        assertEquals("$tag: vigia ainda deve estar armado antes de 7101", 1, alarms().size)
                    }
                    false
                }

                KeepAlive.reconcile(context)

                assertTrue("$tag: deve conferir stillInvalid", observedStillInvalid.get())
                assertEquals("$tag: deve ler licença 4 vezes", 4, reads.get())
                val firstAlert = requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)) { "$tag: 7101 deve sair" }
                assertEquals("$tag: canal deve ser robo_parado", RobotAlerts.CHANNEL_PARADO, firstAlert.channelId)
                assertEquals(
                    "$tag: texto de 7101",
                    case.expectedText,
                    firstAlert.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
                )
                val firstSnapshot = state.activeAlertSnapshot()
                assertEquals("$tag: activeAlertKind", case.expectedKind.name, firstSnapshot.kind)
                assertTrue("$tag: deve tocar som na primeira entrega", firstSnapshot.lastSoundAt > 0L)
                assertAllRemindersGone(tag)
                assertReminderDedupeKeysPreserved(tag)
                assertTrue("$tag: vigia deve ser cancelado", alarms().isEmpty())
                assertEquals("$tag: nextTickAt", 0L, state.nextTickAt)
                assertEquals("$tag: nextTickElapsed", 0L, state.nextTickElapsed)
                assertTrue("$tag: stoppedForLicense", state.keepAliveStoppedForLicense)
                assertFalse("$tag: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
                assertFalse("$tag: keepAliveStartRefused", state.keepAliveStartRefused)
                assertTrue("$tag: nunca inicia serviço", starts.isEmpty())
                if (keepAliveEnabled) {
                    assertNotNull("$tag: para serviço com KeepAlive ligado", appShadow.nextStoppedService)
                } else {
                    assertNull("$tag: não toca serviço com KeepAlive desligado", appShadow.nextStoppedService)
                }

                // Idempotência: repetir reconcile não reposta 7101 nem altera lastSoundAt/when.
                nowMs += minute
                KeepAlive.reconcile(context)
                val repeatedSnapshot = state.activeAlertSnapshot()
                assertEquals("$tag: repeat kind", firstSnapshot.kind, repeatedSnapshot.kind)
                assertEquals("$tag: repeat lastSoundAt", firstSnapshot.lastSoundAt, repeatedSnapshot.lastSoundAt)
                assertEquals(
                    "$tag: repeat when",
                    firstAlert.`when`,
                    requireNotNull(notification(RobotAlerts.NOTIFICATION_ID)).`when`,
                )
                assertAllRemindersGone("$tag/repeat")
                assertTrue("$tag/repeat: vigia permanece cancelado", alarms().isEmpty())
            }
        }
    }

    @Test fun `confirmed INVALID while paused by owner cancels all three reminders and watchdog without posting 7101`() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        for (keepAliveEnabled in listOf(true, false)) {
            val tag = "enabled=$keepAliveEnabled/paused"
            resetScenario(keepAliveEnabled = keepAliveEnabled, paused = true)
            postAllReminders()
            val state = watch()
            if (keepAliveEnabled) state.keepAliveStartRefused = true
            val licenseRoundCalls = AtomicInteger(0)
            RobotWatchdog.licenseRoundRunner = {
                licenseRoundCalls.incrementAndGet()
                null
            }
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)

            KeepAlive.reconcile(context)

            assertEquals("$tag: pausado pela dona não roda licenseRound", 0, licenseRoundCalls.get())
            assertNull("$tag: pausado pela dona não posta 7101", notification(RobotAlerts.NOTIFICATION_ID))
            assertAllRemindersGone(tag)
            assertReminderDedupeKeysPreserved(tag)
            assertTrue("$tag: vigia deve ser cancelado", alarms().isEmpty())
            assertTrue("$tag: stoppedForLicense", state.keepAliveStoppedForLicense)
            assertFalse("$tag: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
            assertFalse("$tag: keepAliveStartRefused", state.keepAliveStartRefused)
            assertTrue("$tag: nunca inicia serviço", starts.isEmpty())
            if (keepAliveEnabled) {
                assertNotNull("$tag: para serviço com KeepAlive ligado", appShadow.nextStoppedService)
            } else {
                assertNull("$tag: não toca serviço com KeepAlive desligado", appShadow.nextStoppedService)
            }
        }
    }

    @Test fun `INVALID with unconfirmedClock keeps all three reminders and watchdog without licenseRound or 7101`() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        for (keepAliveEnabled in listOf(true, false)) {
            val keysDir = File(context.cacheDir, "ka-unconfirmed-05112-$keepAliveEnabled-${System.nanoTime()}").apply { mkdirs() }
            try {
                val tag = "enabled=$keepAliveEnabled/unconfirmedClock"
                resetScenario(keepAliveEnabled = keepAliveEnabled)
                installUnconfirmedExpiredActivation(keysDir)
                postAllReminders()
                val state = watch()
                if (keepAliveEnabled) state.keepAliveStartRefused = true
                val licenseRoundCalls = AtomicInteger(0)
                RobotWatchdog.licenseRoundRunner = {
                    licenseRoundCalls.incrementAndGet()
                    null
                }
                RobotWatchdog.arm(context)
                assertEquals(1, alarms().size)

                KeepAlive.reconcile(context)

                assertEquals("$tag: unconfirmedClock não roda licenseRound", 0, licenseRoundCalls.get())
                assertNull("$tag: unconfirmedClock não posta 7101", notification(RobotAlerts.NOTIFICATION_ID))
                assertAllRemindersKept(tag)
                assertEquals("$tag: unconfirmedClock mantém vigia armado", 1, alarms().size)
                assertTrue("$tag: stoppedForLicense", state.keepAliveStoppedForLicense)
                assertTrue("$tag: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
                assertFalse("$tag: keepAliveStartRefused", state.keepAliveStartRefused)
                assertTrue("$tag: nunca inicia serviço", starts.isEmpty())
                if (keepAliveEnabled) {
                    assertNotNull("$tag: para serviço com KeepAlive ligado", appShadow.nextStoppedService)
                } else {
                    assertNull("$tag: não toca serviço com KeepAlive desligado", appShadow.nextStoppedService)
                }
            } finally {
                ActivationRuntime.resetForTest()
                keysDir.deleteRecursively()
            }
        }
    }

    @Test fun `INVALID recovering to VALID or UNREADABLE during licenseRound or stillInvalid keeps reminders watchdog and stoppedForLicense`() {
        data class RecoveryCase(
            val label: String,
            val recoverInRound: Boolean,
            val recoverToValid: Boolean,
            val initialStoppedForLicense: Boolean,
            val expectedReads: Int,
            val expectedStoppedForLicense: Boolean,
        )

        val cases = listOf(
            RecoveryCase("round->VALID", recoverInRound = true, recoverToValid = true, initialStoppedForLicense = false, expectedReads = 2, expectedStoppedForLicense = false),
            RecoveryCase("round->UNREADABLE(false)", recoverInRound = true, recoverToValid = false, initialStoppedForLicense = false, expectedReads = 2, expectedStoppedForLicense = false),
            RecoveryCase("round->UNREADABLE(true)", recoverInRound = true, recoverToValid = false, initialStoppedForLicense = true, expectedReads = 2, expectedStoppedForLicense = true),
            RecoveryCase("stillInvalid->VALID", recoverInRound = false, recoverToValid = true, initialStoppedForLicense = false, expectedReads = 4, expectedStoppedForLicense = false),
            RecoveryCase("stillInvalid->UNREADABLE(false)", recoverInRound = false, recoverToValid = false, initialStoppedForLicense = false, expectedReads = 4, expectedStoppedForLicense = false),
            RecoveryCase("stillInvalid->UNREADABLE(true)", recoverInRound = false, recoverToValid = false, initialStoppedForLicense = true, expectedReads = 4, expectedStoppedForLicense = true),
        )

        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        for (keepAliveEnabled in listOf(true, false)) {
            for (case in cases) {
                val tag = "enabled=$keepAliveEnabled/${case.label}"
                resetScenario(keepAliveEnabled = keepAliveEnabled)
                postAllReminders()
                val state = watch()
                state.keepAliveStoppedForLicense = case.initialStoppedForLicense
                RobotWatchdog.arm(context)
                assertEquals(1, alarms().size)

                val recovered = AtomicBoolean(false)
                val reads = AtomicInteger(0)
                RobotWatchdog.licenseRoundRunner = {
                    if (case.recoverInRound) recovered.set(true)
                    // Retorna null para isolar KeepAlive.reconcile (reconcilePlanReminders não cancela 7109/7110).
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

                KeepAlive.reconcile(context)

                assertEquals("$tag: contagem de leituras de licença", case.expectedReads, reads.get())
                assertAllRemindersKept(tag)
                assertNull("$tag: não deve postar 7101 após recuperação", notification(RobotAlerts.NOTIFICATION_ID))
                assertEquals("$tag: vigia deve continuar armado", 1, alarms().size)
                assertEquals("$tag: keepAliveStoppedForLicense", case.expectedStoppedForLicense, state.keepAliveStoppedForLicense)
                assertNull("$tag: não deve parar serviço após recuperação", appShadow.nextStoppedService)
            }
        }
    }

    @Test fun `confirmed INVALID without POST_NOTIFICATIONS cancels all three reminders and watchdog without error`() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        for (keepAliveEnabled in listOf(true, false)) {
            val tag = "enabled=$keepAliveEnabled/noPostPerm"
            resetScenario(keepAliveEnabled = keepAliveEnabled)
            postAllReminders()
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertFalse("$tag: sem permissão canPost deve ser false", RobotAlerts.canPost(context))
            val state = watch()
            if (keepAliveEnabled) state.keepAliveStartRefused = true
            val licenseRoundCalls = AtomicInteger(0)
            RobotWatchdog.licenseRoundRunner = {
                licenseRoundCalls.incrementAndGet()
                null
            }
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)

            KeepAlive.reconcile(context)

            assertEquals("$tag: sem POST_NOTIFICATIONS não roda licenseRound", 0, licenseRoundCalls.get())
            assertNull("$tag: não posta 7101", notification(RobotAlerts.NOTIFICATION_ID))
            assertAllRemindersGone(tag)
            assertReminderDedupeKeysPreserved(tag)
            assertTrue("$tag: vigia deve ser cancelado", alarms().isEmpty())
            assertTrue("$tag: stoppedForLicense", state.keepAliveStoppedForLicense)
            assertFalse("$tag: stoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
            assertFalse("$tag: keepAliveStartRefused", state.keepAliveStartRefused)
            assertTrue("$tag: nunca inicia serviço", starts.isEmpty())
            if (keepAliveEnabled) {
                assertNotNull("$tag: para serviço com KeepAlive ligado", appShadow.nextStoppedService)
            } else {
                assertNull("$tag: não toca serviço com KeepAlive desligado", appShadow.nextStoppedService)
            }
        }
    }

    @Test(timeout = 30_000)
    fun `INVALID handling runs outside startStopLock and Play mode skips updates when disabled during licenseRound`() {
        // 1) enabled = true: startStopLock está livre enquanto licenseRound roda sob INVALID.
        resetScenario(keepAliveEnabled = true)
        val enteredRound = CountDownLatch(1)
        val allowRoundFinish = CountDownLatch(1)
        RobotWatchdog.licenseRoundRunner = {
            enteredRound.countDown()
            assertTrue(allowRoundFinish.await(5, TimeUnit.SECONDS))
            null
        }
        val reconcileThread = Thread { KeepAlive.reconcile(context) }.apply { start() }
        assertTrue(enteredRound.await(5, TimeUnit.SECONDS))

        val pendingChecked = AtomicBoolean(false)
        val probe = Thread {
            KeepAlive.isStartPending()
            pendingChecked.set(true)
        }.apply { start() }
        probe.join(2_000L)
        allowRoundFinish.countDown()
        reconcileThread.join(5_000L)
        assertTrue("KeepAlive.isStartPending() não pode bloquear durante licenseRound em INVALID", pendingChecked.get())

        // 2) enabled = false: se operationalEnabled virar false durante licenseRound, não grava stoppedForLicense nem cancela lembretes/vigia.
        resetScenario(keepAliveEnabled = false)
        postAllReminders()
        val state = watch()
        RobotWatchdog.arm(context)
        assertEquals(1, alarms().size)
        RobotWatchdog.licenseRoundRunner = {
            MessagingSettings(context, now = { nowMs }).operationalEnabled = false
            null
        }

        KeepAlive.reconcile(context)

        assertNull("robô desligado durante licenseRound não posta 7101", notification(RobotAlerts.NOTIFICATION_ID))
        assertAllRemindersKept("robô desligado durante licenseRound")
        assertEquals("robô desligado durante licenseRound não cancela vigia aqui", 1, alarms().size)
        assertFalse("robô desligado durante licenseRound não marca stoppedForLicense", state.keepAliveStoppedForLicense)
    }
}
