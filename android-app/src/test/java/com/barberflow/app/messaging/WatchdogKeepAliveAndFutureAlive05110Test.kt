package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationController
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
 * Lote 0.5.110: saneamento de `lastAliveAt` no futuro além da tolerância, cancelamento do vigia em
 * [KeepAlive.reconcile] sob licença `INVALID` confirmada, e cálculo tardio de queda/rebind em
 * [RobotWatchdog.onBootOrUpdate] para não contar strike nem religar com licença `INVALID`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchdogKeepAliveAndFutureAlive05110Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val watchPrefs get() = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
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
    private var rebinds = 0
    private val starts = mutableListOf<Intent>()

    private class SpyWatchEditor(
        private val delegate: SharedPreferences.Editor,
        private val applyCalls: AtomicInteger,
        private val commitCalls: AtomicInteger,
    ) : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { delegate.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { delegate.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { delegate.putInt(key, value) }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { delegate.putLong(key, value) }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { delegate.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { delegate.putBoolean(key, value) }
        override fun remove(key: String?): SharedPreferences.Editor = apply { delegate.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { delegate.clear() }
        override fun commit(): Boolean {
            commitCalls.incrementAndGet()
            return delegate.commit()
        }
        override fun apply() {
            applyCalls.incrementAndGet()
            delegate.apply()
        }
    }

    private class SpyWatchPrefs(
        private val delegate: SharedPreferences,
        private val applyCalls: AtomicInteger,
        private val commitCalls: AtomicInteger,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor =
            SpyWatchEditor(delegate.edit(), applyCalls, commitCalls)
    }

    private fun spyWatchContext(
        applyCalls: AtomicInteger,
        commitCalls: AtomicInteger,
    ): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val real = context.getSharedPreferences(name, mode)
            return if (name == RobotWatchState.FILE) {
                SpyWatchPrefs(real, applyCalls, commitCalls)
            } else {
                real
            }
        }
    }

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    private fun watch() = RobotWatchState(context, now = { nowMs })

    private fun clearStoppedServices() {
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        appShadow.clearStartedServices()
        while (appShadow.nextStoppedService != null) Unit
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
        nowMs = t0
        elapsedMs = 5_000L
        rebinds = 0
        starts.clear()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        watchPrefs.edit().clear().commit()
        ActivationRuntime.resetForTest()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        RobotWatchdogReceiver.resetTickInFlightForTest()
        MessagingSettings(context, now = { nowMs }).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
        }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.clock = { nowMs }
        RobotWatchdog.elapsedClock = { elapsedMs }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, intent -> starts += intent }
        AppStartup.listenerRebinder = { rebinds++ }
        grantListener(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.cancelAll()
        clearStoppedServices()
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
        RobotWatchdogReceiver.resetTickInFlightForTest()
        RobotWatchdog.cancel(context)
        KeepAlive.resetPendingForTest()
        RoboLigadoService.setRunningForTest(false)
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        notifications.cancelAll()
        AppDatabase.resetForTest()
    }

    @Test fun `markPauseReleasedAndAlive pulls future alive beyond tolerance keeps barrier and opens next window`() {
        val state = watch()

        // Sem sinal de vida gravado: não inventa um; at <= 0L é no-op seguro.
        assertTrue(state.markPauseReleasedAndAlive(0L))
        assertEquals(0L, state.lastAliveAt)
        assertTrue(state.markPauseReleasedAndAlive(t0))
        assertEquals(0L, state.lastAliveAt)

        // Janela anterior t0..t0+5, seguida de liberação em t0+40 (define barreira e sinal de vida em t0+40).
        state.recordAlive(t0, force = true)
        assertTrue(state.onListenerConnectedHeartbeat(at = t0 + 5 * minute))
        val barrier = t0 + 40 * minute
        assertTrue(state.markPauseReleasedAndAlive(barrier))
        assertEquals(barrier, state.lastAliveAt)
        assertEquals(barrier, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // Fronteira exata (== FUTURE_GENERATION_TOLERANCE_MS): preserva lastAliveAt e barreira.
        val exactBoundary = barrier - FUTURE_GENERATION_TOLERANCE_MS
        assertTrue(state.markPauseReleasedAndAlive(exactBoundary))
        assertEquals(barrier, state.lastAliveAt)
        assertEquals(barrier, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // Acima da tolerância (+1 ms): puxa lastAliveAt para at mantendo barreira intacta.
        val beyondBoundary = barrier - FUTURE_GENERATION_TOLERANCE_MS - 1L
        assertTrue(state.markPauseReleasedAndAlive(beyondBoundary))
        assertEquals(beyondBoundary, state.lastAliveAt)
        assertEquals(barrier, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // Idempotência: repetir com o mesmo instante mantém tudo igual.
        assertTrue(state.markPauseReleasedAndAlive(beyondBoundary))
        assertEquals(beyondBoundary, state.lastAliveAt)
        assertEquals(barrier, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // Próxima queda abre janela a partir do sinal de vida puxado, sem juntar com a janela anterior (t0..t0+5 < barreira).
        val reconnectAt = beyondBoundary + 5 * minute
        assertTrue(state.onListenerConnectedHeartbeat(at = reconnectAt, openWindow = true))
        assertEquals(beyondBoundary, state.blindFrom)
        assertEquals(reconnectAt, state.blindUntil)
        assertEquals(reconnectAt, state.blindResumeAt)

        // Borda Long.MAX_VALUE: sem overflow em stamp - at.
        watchPrefs.edit().clear().commit()
        state.recordAlive(Long.MAX_VALUE, force = true)
        assertTrue(state.markPauseReleasedAndAlive(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, state.lastAliveAt)
        assertEquals(Long.MAX_VALUE, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        assertTrue(state.markPauseReleasedAndAlive(Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS))
        assertEquals(Long.MAX_VALUE, state.lastAliveAt)
        assertEquals(Long.MAX_VALUE, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        val maxPullback = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS - 1L
        assertTrue(state.markPauseReleasedAndAlive(maxPullback))
        assertEquals(maxPullback, state.lastAliveAt)
        assertEquals(Long.MAX_VALUE, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // Sobrecarga de 2 parâmetros (at, clockNow) na borda Long.MAX_VALUE: usa clockNow e preserva barreira.
        watchPrefs.edit().clear().commit()
        state.recordAlive(Long.MAX_VALUE, force = true)
        assertTrue(state.markPauseReleasedAndAlive(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, state.lastAliveAt)
        assertEquals(Long.MAX_VALUE, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        val maxExactClock = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS
        assertTrue(state.markPauseReleasedAndAlive(at = t0, clockNow = maxExactClock))
        assertEquals(Long.MAX_VALUE, state.lastAliveAt)
        assertEquals(Long.MAX_VALUE, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        assertTrue(state.markPauseReleasedAndAlive(at = t0, clockNow = maxPullback))
        assertEquals(maxPullback, state.lastAliveAt)
        assertEquals(Long.MAX_VALUE, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
    }

    @Test fun `markPauseReleasedAndAlive via MessagingSettings pulls far-future alive back on clockWentBack`() {
        val state = watch()
        // Relógio adiantado 3 h quando o limite por hora pausa o robô.
        nowMs = t0 + 180 * minute
        val settings = MessagingSettings(context, now = { nowMs })
        state.recordAlive(nowMs, force = true)
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        assertEquals(t0 + 180 * minute, state.lastAliveAt)

        // Relógio corrigido de volta para t0 (> 70 min de recuo -> clockWentBack = true).
        nowMs = t0
        assertFalse("clockWentBack deve liberar a pausa por limite da hora", settings.paused)
        assertEquals(t0, state.lastAliveAt)
        assertEquals(t0, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // Queda após a liberação abre janela normalmente em vez de ficar bloqueada por lastAliveAt no futuro.
        val reconnectAt = t0 + 5 * minute
        assertTrue(state.onListenerConnectedHeartbeat(at = reconnectAt, openWindow = true))
        assertEquals(t0, state.blindFrom)
        assertEquals(reconnectAt, state.blindUntil)
    }

    @Test fun `releaseExpiredHourlyLimitPause uses currentTime not resumeAt for future check when clockWentBack is false`() {
        val resumeAt = t0 + MessagingSettings.HOUR_WINDOW_MS
        val delayedNow = resumeAt + FUTURE_GENERATION_TOLERANCE_MS + 5 * minute
        val safetyPrefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

        fun prepareDelayedHourlyPause(lastAliveAt: Long): Pair<MessagingSettings, RobotWatchState> {
            safetyPrefs.edit().clear().commit()
            watchPrefs.edit().clear().commit()
            nowMs = t0
            val settings = MessagingSettings(context, now = { nowMs }).apply {
                setListenerConnected(false)
                operationalEnabled = true
                paused = false
            }
            val state = watch()
            settings.pauseForGlobalHourlyLimit()
            assertTrue(settings.paused)
            nowMs = delayedNow
            state.lastAliveAt = lastAliveAt
            return settings to state
        }

        // (a) Heartbeat real recente (lastAliveAt == currentTime) após atraso/Doze: não recua para resumeAt.
        val (settingsA, stateA) = prepareDelayedHourlyPause(lastAliveAt = delayedNow)
        settingsA.releaseExpiredHourlyLimitPauseIfNeeded()
        assertFalse(settingsA.paused)
        assertEquals(delayedNow, stateA.lastAliveAt)
        assertEquals(resumeAt, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
        val reconnectAt = delayedNow + minute
        assertTrue(stateA.onListenerConnectedHeartbeat(at = reconnectAt, openWindow = true))
        assertEquals(delayedNow, stateA.blindFrom)
        assertEquals(reconnectAt, stateA.blindUntil)
        assertEquals(reconnectAt, stateA.blindResumeAt)

        // (b) Sinal de vida realmente futuro além da tolerância (+1 ms): puxa para currentTime, não para resumeAt.
        val beyondFuture = delayedNow + FUTURE_GENERATION_TOLERANCE_MS + 1L
        val (settingsB, stateB) = prepareDelayedHourlyPause(lastAliveAt = beyondFuture)
        settingsB.releaseExpiredHourlyLimitPauseIfNeeded()
        assertFalse(settingsB.paused)
        assertEquals(delayedNow, stateB.lastAliveAt)
        assertEquals(resumeAt, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))

        // (c) Fronteira exata (== currentTime + FUTURE_GENERATION_TOLERANCE_MS): mantém lastAliveAt intacto.
        val exactFuture = delayedNow + FUTURE_GENERATION_TOLERANCE_MS
        val (settingsC, stateC) = prepareDelayedHourlyPause(lastAliveAt = exactFuture)
        settingsC.releaseExpiredHourlyLimitPauseIfNeeded()
        assertFalse(settingsC.paused)
        assertEquals(exactFuture, stateC.lastAliveAt)
        assertEquals(resumeAt, watchPrefs.getLong(RobotWatchState.KEY_BLIND_MERGE_BARRIER_AT, 0L))
    }

    @Test fun `clearBlindWindowIfExpired handles future alive boundaries with and without blind window`() {
        val applyCalls = AtomicInteger(0)
        val commitCalls = AtomicInteger(0)
        val state = watch()
        val spyState = RobotWatchState(spyWatchContext(applyCalls, commitCalls), now = { nowMs })
        val exactFuture = t0 + FUTURE_GENERATION_TOLERANCE_MS
        val beyondFuture = exactFuture + 1L

        fun measureClear(
            label: String,
            expectedApply: Int,
            expectedCommit: Int,
            block: () -> Boolean,
        ): Boolean {
            applyCalls.set(0)
            commitCalls.set(0)
            val result = block()
            assertEquals("$label: applyCalls", expectedApply, applyCalls.get())
            assertEquals("$label: commitCalls", expectedCommit, commitCalls.get())
            return result
        }

        // 1) blindUntil == 0L e lastAliveAt na borda exata (== TOLERANCE): no-op (0 apply, 0 commit), retorna false.
        state.lastAliveAt = exactFuture
        assertFalse(measureClear("no-op exactFuture", 0, 0) { spyState.clearBlindWindowIfExpired(t0) })
        assertEquals(exactFuture, state.lastAliveAt)
        assertEquals(0L, state.blindUntil)

        // 2) blindUntil == 0L e lastAliveAt além da tolerância (TOLERANCE + 1L): só staleAlive (1 apply, 0 commit), retorna false.
        state.lastAliveAt = beyondFuture
        assertFalse(measureClear("staleAlive sem janela", 1, 0) { spyState.clearBlindWindowIfExpired(t0) })
        assertEquals(t0, state.lastAliveAt)
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)

        // 3) Janela futura válida (dentro da tolerância) + lastAliveAt além da tolerância: só staleAlive (1 apply, 0 commit), mantém janela, retorna false.
        val validFutureFrom = t0 - 5 * minute
        val validFutureUntil = t0 + 5 * minute
        state.blindFrom = validFutureFrom
        state.blindUntil = validFutureUntil
        state.blindResumeAt = validFutureUntil
        state.lastAliveAt = beyondFuture
        assertFalse(measureClear("staleAlive com janela válida", 1, 0) { spyState.clearBlindWindowIfExpired(t0) })
        assertEquals(validFutureFrom, state.blindFrom)
        assertEquals(validFutureUntil, state.blindUntil)
        assertEquals(validFutureUntil, state.blindResumeAt)
        assertEquals(t0, state.lastAliveAt)

        // 4) Janela futura além da tolerância + lastAliveAt além da tolerância: ambos (1 único apply, 0 commit), retorna true.
        state.blindFrom = t0 + 5 * minute
        state.blindUntil = beyondFuture
        state.blindResumeAt = beyondFuture
        state.lastAliveAt = beyondFuture
        assertTrue(measureClear("staleWindow+staleAlive futura", 1, 0) { spyState.clearBlindWindowIfExpired(t0) })
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)
        assertEquals(t0, state.lastAliveAt)

        // 5) Janela expirada no passado + lastAliveAt além da tolerância: ambos (1 único apply, 0 commit), retorna true.
        val expiredUntil = t0 - OperationalEventAge.BLIND_ANSWER_LIMIT_MS - 1L
        state.blindFrom = expiredUntil - 5 * minute
        state.blindUntil = expiredUntil
        state.blindResumeAt = expiredUntil
        state.lastAliveAt = beyondFuture
        assertTrue(measureClear("staleWindow+staleAlive expirada", 1, 0) { spyState.clearBlindWindowIfExpired(t0) })
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)
        assertEquals(t0, state.lastAliveAt)

        // 6) Janela futura além da tolerância + lastAliveAt na borda exata: só staleWindow (1 apply, 0 commit), preserva alive, retorna true.
        state.blindFrom = t0 + 5 * minute
        state.blindUntil = beyondFuture
        state.blindResumeAt = beyondFuture
        state.lastAliveAt = exactFuture
        assertTrue(measureClear("staleWindow sem staleAlive", 1, 0) { spyState.clearBlindWindowIfExpired(t0) })
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)
        assertEquals(exactFuture, state.lastAliveAt)

        // 7) at <= 0L: no-op (0 apply, 0 commit), não limpa janela nem puxa lastAliveAt.
        state.blindFrom = t0 + 5 * minute
        state.blindUntil = beyondFuture
        state.blindResumeAt = beyondFuture
        state.lastAliveAt = beyondFuture
        assertFalse(measureClear("at=0L", 0, 0) { spyState.clearBlindWindowIfExpired(0L) })
        assertFalse(measureClear("at=-1L", 0, 0) { spyState.clearBlindWindowIfExpired(-1L) })
        assertEquals(beyondFuture, state.blindUntil)
        assertEquals(beyondFuture, state.lastAliveAt)

        // 8) Borda Long.MAX_VALUE: sem overflow.
        state.blindFrom = 0L
        state.blindUntil = 0L
        state.blindResumeAt = 0L
        state.lastAliveAt = Long.MAX_VALUE
        assertFalse(measureClear("Long.MAX_VALUE exato", 0, 0) { spyState.clearBlindWindowIfExpired(Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS) })
        assertEquals(Long.MAX_VALUE, state.lastAliveAt)
        val maxPullback = Long.MAX_VALUE - FUTURE_GENERATION_TOLERANCE_MS - 1L
        assertFalse(measureClear("Long.MAX_VALUE pullback", 1, 0) { spyState.clearBlindWindowIfExpired(maxPullback) })
        assertEquals(maxPullback, state.lastAliveAt)
    }

    @Test fun `KeepAlive reconcile cancels watchdog alarm on confirmed INVALID for both enabled modes and preserves on unconfirmedClock`() {
        val state = watch()
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        val keysDir = File(context.cacheDir, "ka-reconcile-05110-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1) enabled = true + INVALID confirmado: cancela alarme, para serviço e marca stoppedForLicense.
            KeepAlive.enabled = { true }
            robotLicenseProvider = { false }
            state.keepAliveStartRefused = true
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)
            clearStoppedServices()

            KeepAlive.reconcile(context)

            assertTrue("enabled=true com INVALID confirmado cancela o alarme", alarms().isEmpty())
            assertEquals(0L, state.nextTickAt)
            assertEquals(0L, state.nextTickElapsed)
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)
            assertFalse(state.keepAliveStartRefused)
            assertNotNull(appShadow.nextStoppedService)
            assertTrue(starts.isEmpty())

            // Idempotência: repetir reconcile com INVALID confirmado mantém estado limpo.
            KeepAlive.reconcile(context)
            assertTrue(alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)

            // 2) enabled = false + INVALID confirmado: também cancela alarme sem tocar no serviço.
            KeepAlive.enabled = { false }
            state.clearKeepAliveFlags(clearPermanentFailure = true)
            clearStoppedServices()
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)

            KeepAlive.reconcile(context)

            assertTrue("enabled=false com INVALID confirmado cancela o alarme", alarms().isEmpty())
            assertEquals(0L, state.nextTickAt)
            assertEquals(0L, state.nextTickElapsed)
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)
            assertNull(appShadow.nextStoppedService)
            assertTrue(starts.isEmpty())

            // 3) enabled = true + INVALID por relógio não confirmado: mantém alarme armado e para serviço.
            installUnconfirmedExpiredActivation(keysDir)
            KeepAlive.enabled = { true }
            state.clearKeepAliveFlags(clearPermanentFailure = true)
            state.keepAliveStartRefused = true
            clearStoppedServices()
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)

            KeepAlive.reconcile(context)

            assertEquals("enabled=true com unconfirmedClock mantém o alarme", 1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
            assertFalse(state.keepAliveStartRefused)
            assertNotNull(appShadow.nextStoppedService)
            assertTrue(starts.isEmpty())

            // 4) enabled = false + INVALID por relógio não confirmado: mantém alarme armado sem tocar no serviço.
            KeepAlive.enabled = { false }
            state.clearKeepAliveFlags(clearPermanentFailure = true)
            clearStoppedServices()
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)

            KeepAlive.reconcile(context)

            assertEquals("enabled=false com unconfirmedClock mantém o alarme", 1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
            assertNull(appShadow.nextStoppedService)
            assertTrue(starts.isEmpty())
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `RobotWatchdog onBootOrUpdate skips rebind and strike on INVALID and executes them when postRoundStatus recovers`() {
        val state = watch()
        val keysDir = File(context.cacheDir, "wd-boot-05110-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1) INVALID confirmado: não conta strike nem chama AppStartup.recover.
            robotLicenseProvider = { false }
            RobotWatchdog.licenseRoundRunner = { null }
            rebinds = 0
            state.disconnectedStrikes = 0

            RobotWatchdog.onBootOrUpdate(context)

            assertTrue(alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)
            assertEquals(0, rebinds)
            assertEquals(0, state.disconnectedStrikes)

            // 2) INVALID por relógio não confirmado: mantém alarme, não conta strike nem chama AppStartup.recover.
            installUnconfirmedExpiredActivation(keysDir)
            watchPrefs.edit().clear().commit()
            rebinds = 0
            state.disconnectedStrikes = 0

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals(1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
            assertEquals(0, rebinds)
            assertEquals(0, state.disconnectedStrikes)

            // 3) Controle postRoundStatus == VALID: conta strike = 1 e chama AppStartup.recover (rebinds = 1).
            ActivationRuntime.resetForTest()
            watchPrefs.edit().clear().commit()
            RobotAlerts.resetBootAlertClearedForTest()
            notifications.cancelAll()
            rebinds = 0
            var recovered = false
            robotLicenseProvider = { recovered }
            RobotWatchdog.licenseRoundRunner = {
                recovered = true
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = true,
                    problem = null,
                )
            }

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals(1, alarms().size)
            assertFalse(state.keepAliveStoppedForLicense)
            assertEquals(1, rebinds)
            assertEquals(1, state.disconnectedStrikes)

            // 4) Controle postRoundStatus == UNREADABLE: conta strike = 1 e chama AppStartup.recover (rebinds = 1).
            watchPrefs.edit().clear().commit()
            RobotAlerts.resetBootAlertClearedForTest()
            notifications.cancelAll()
            rebinds = 0
            var reads = 0
            robotLicenseProvider = {
                if (++reads == 1) false else throw IllegalStateException("disco ocupado")
            }
            RobotWatchdog.licenseRoundRunner = { null }

            RobotWatchdog.onBootOrUpdate(context)

            assertEquals(1, alarms().size)
            assertEquals(1, rebinds)
            assertEquals(1, state.disconnectedStrikes)
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }
}
