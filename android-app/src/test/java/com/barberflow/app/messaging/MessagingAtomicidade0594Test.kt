package com.barberflow.app.messaging

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessagingAtomicidade0594Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalWatchdogElapsed = RobotWatchdog.elapsedClock
    private val originalLicenseRound = RobotWatchdog.licenseRoundRunner
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalLicenseProvider = robotLicenseProvider
    private val originalServiceBackground = WhatsAppNotificationService.background
    private var clock = 1_700_000_000_000L
    private var elapsed = 100_000L

    private data class PrefsWrite(
        val method: String,
        val values: Map<String, Any?>,
        val removed: Set<String>,
        val cleared: Boolean,
        val onMainThread: Boolean,
    )

    private class RecordingPrefsContext(
        base: Context,
        private val targetFile: String,
        private val forceCommitResult: Boolean? = null,
    ) : ContextWrapper(base) {
        val applyCalls = AtomicInteger(0)
        val commitCalls = AtomicInteger(0)
        val writes: MutableList<PrefsWrite> = Collections.synchronizedList(mutableListOf())

        fun resetCounters() {
            applyCalls.set(0)
            commitCalls.set(0)
            writes.clear()
        }

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            if (name != targetFile) return delegate
            return object : SharedPreferences by delegate {
                override fun edit(): SharedPreferences.Editor {
                    val editor = delegate.edit()
                    val pendingValues = LinkedHashMap<String, Any?>()
                    val pendingRemoved = LinkedHashSet<String>()
                    var pendingClear = false
                    return object : SharedPreferences.Editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                            if (key != null) pendingValues[key] = value
                            editor.putString(key, value)
                        }

                        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                            if (key != null) pendingValues[key] = values?.toSet()
                            editor.putStringSet(key, values)
                        }

                        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                            if (key != null) pendingValues[key] = value
                            editor.putInt(key, value)
                        }

                        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                            if (key != null) pendingValues[key] = value
                            editor.putLong(key, value)
                        }

                        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                            if (key != null) pendingValues[key] = value
                            editor.putFloat(key, value)
                        }

                        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                            if (key != null) pendingValues[key] = value
                            editor.putBoolean(key, value)
                        }

                        override fun remove(key: String?): SharedPreferences.Editor = apply {
                            if (key != null) pendingRemoved += key
                            editor.remove(key)
                        }

                        override fun clear(): SharedPreferences.Editor = apply {
                            pendingClear = true
                            editor.clear()
                        }

                        override fun commit(): Boolean {
                            commitCalls.incrementAndGet()
                            writes += PrefsWrite(
                                method = "commit",
                                values = LinkedHashMap(pendingValues),
                                removed = LinkedHashSet(pendingRemoved),
                                cleared = pendingClear,
                                onMainThread = Looper.myLooper() == Looper.getMainLooper(),
                            )
                            val real = editor.commit()
                            return forceCommitResult ?: real
                        }

                        override fun apply() {
                            applyCalls.incrementAndGet()
                            writes += PrefsWrite(
                                method = "apply",
                                values = LinkedHashMap(pendingValues),
                                removed = LinkedHashSet(pendingRemoved),
                                cleared = pendingClear,
                                onMainThread = Looper.myLooper() == Looper.getMainLooper(),
                            )
                            editor.apply()
                        }
                    }
                }
            }
        }
    }

    @Before
    fun setUp() {
        clock = 1_700_000_000_000L
        elapsed = 100_000L
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE).edit().clear().commit()
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.clock = { clock }
        RobotWatchdog.elapsedClock = { elapsed }
        RobotWatchdog.licenseRoundRunner = { null }
        RobotWatchdogReceiver.resetTickInFlightForTest()
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        WhatsAppNotificationService.background = { it.run() }
        WhatsAppNotificationService.activeInstance = null
        MessagingSettings(context).setListenerConnected(false)
    }

    @After
    fun tearDown() {
        RobotWatchdog.background = originalWatchdogBackground
        RobotWatchdog.clock = originalWatchdogClock
        RobotWatchdog.elapsedClock = originalWatchdogElapsed
        RobotWatchdog.licenseRoundRunner = originalLicenseRound
        RobotWatchdogReceiver.resetTickInFlightForTest()
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        KeepAlive.resetPendingForTest()
        robotLicenseProvider = originalLicenseProvider
        WhatsAppNotificationService.background = originalServiceBackground
        WhatsAppNotificationService.activeInstance = null
        RobotWatchdog.cancel(context)
        ActivationRuntime.resetForTest()
        context.getSystemService(NotificationManager::class.java)?.cancelAll()
        MessagingSettings(context).setListenerConnected(false)
        AppDatabase.resetForTest()
    }

    private fun runOnBackgroundThread(block: () -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        val worker = thread(start = true, isDaemon = true) {
            try {
                block()
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
            }
        }
        worker.join(5_000L)
        assertFalse("thread de fundo não terminou em 5 s", worker.isAlive)
        failure.get()?.let { throw it }
    }

    @Test
    fun `keepAlive mutators are atomic single-apply edits and idempotent`() {
        val spy = RecordingPrefsContext(context, "robot_watch")
        val state = RobotWatchState(spy, now = { clock })

        spy.resetCounters()
        assertTrue(state.recordKeepAliveStartFailure("IllegalStateException", startRefused = true))
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        var snap = state.keepAliveSnapshot()
        assertEquals("IllegalStateException", snap.failure)
        assertEquals(clock, snap.failureAt)
        assertTrue(snap.startRefused)
        assertFalse(snap.permanentFailure)

        spy.resetCounters()
        assertFalse(state.recordKeepAliveStartFailure("IllegalStateException", startRefused = true))
        assertEquals("repetição idêntica não grava de novo", 0, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())

        spy.resetCounters()
        state.recordKeepAliveForegroundRefusal(
            reason = "SecurityException",
            permanentFailure = true,
            startRefused = true,
        )
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        snap = state.keepAliveSnapshot()
        assertEquals("SecurityException", snap.failure)
        assertTrue(snap.permanentFailure)
        assertFalse("falha permanente sempre limpa startRefused", snap.startRefused)

        spy.resetCounters()
        state.setKeepAliveLicenseState(
            stoppedForLicense = true,
            stoppedForUnconfirmedClock = true,
            startRefused = true,
        )
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        snap = state.keepAliveSnapshot()
        assertTrue(snap.stoppedForLicense)
        assertTrue(snap.stoppedForUnconfirmedClock)
        assertTrue(snap.startRefused)
        assertTrue(snap.permanentFailure)

        spy.resetCounters()
        state.clearKeepAliveFlags(clearPermanentFailure = false)
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        snap = state.keepAliveSnapshot()
        assertFalse(snap.stoppedForLicense)
        assertFalse(snap.stoppedForUnconfirmedClock)
        assertFalse(snap.startRefused)
        assertTrue("preserva permanentFailure quando clearPermanentFailure = false", snap.permanentFailure)

        spy.resetCounters()
        state.recordKeepAliveForegroundSuccess()
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        snap = state.keepAliveSnapshot()
        assertNull(snap.failure)
        assertEquals(0L, snap.failureAt)
        assertFalse(snap.startRefused)
        assertFalse(snap.permanentFailure)

        spy.resetCounters()
        state.clearKeepAliveFlags(clearPermanentFailure = true)
        assertEquals("nada para limpar não faz apply()", 0, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
    }

    @Test(timeout = 30_000)
    fun `keepAliveSnapshot never exposes torn license state under concurrent writers`() {
        val state = RobotWatchState(context, now = { clock })
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit {
                try {
                    for (i in 0 until 400) {
                        val on = (i % 2) == 0
                        state.setKeepAliveLicenseState(
                            stoppedForLicense = on,
                            stoppedForUnconfirmedClock = on,
                            startRefused = !on,
                        )
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    stop.set(true)
                }
            }
            val reader = executor.submit {
                try {
                    while (!stop.get()) {
                        val snap = state.keepAliveSnapshot()
                        assertEquals(
                            "stoppedForLicense e stoppedForUnconfirmedClock devem mudar juntos",
                            snap.stoppedForLicense,
                            snap.stoppedForUnconfirmedClock,
                        )
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
            writer.get(10, TimeUnit.SECONDS)
            reader.get(10, TimeUnit.SECONDS)
            failure.get()?.let { throw it }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `consumePendingTick reads and clears atomically and run with expectedTickAt does not zero tick blindly`() {
        val spy = RecordingPrefsContext(context, "robot_watch")
        val state = RobotWatchState(spy, now = { clock })
        MessagingSettings(spy).apply {
            operationalEnabled = true
            paused = false
        }

        state.recordNextTick(at = clock + 60_000L, elapsed = elapsed + 60_000L)
        assertEquals(NextTick(clock + 60_000L, elapsed + 60_000L), state.nextTick())

        spy.resetCounters()
        assertEquals((clock + 60_000L) to (elapsed + 60_000L), RobotWatchdog.consumePendingTick(spy))
        assertEquals(NextTick(0L, 0L), state.nextTick())
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())

        spy.resetCounters()
        assertEquals(0L to 0L, RobotWatchdog.consumePendingTick(spy))
        assertEquals("tick já zerado não grava novamente", 0, spy.applyCalls.get())

        state.recordNextTick(at = clock + 500_000L, elapsed = elapsed + 500_000L)
        spy.resetCounters()
        RobotWatchdog.run(
            spy,
            expectedTickAt = clock + 10_000L,
            expectedTickElapsed = elapsed + 10_000L,
        )
        assertFalse(
            "run() com expectedTickAt != null não pode zerar tick armado em paralelo",
            spy.writes.any { it.values["watchdog_next_tick_at"] == 0L || it.values["watchdog_next_tick_elapsed"] == 0L },
        )

        state.recordNextTick(at = clock + 500_000L, elapsed = elapsed + 500_000L)
        spy.resetCounters()
        RobotWatchdog.run(spy)
        assertTrue(
            "run() sem expectedTickAt deve consumir (zerar) o tick pendente antes de rearmar",
            spy.writes.any { it.values["watchdog_next_tick_at"] == 0L && it.values["watchdog_next_tick_elapsed"] == 0L },
        )
    }

    @Test
    fun `RobotWatchdogReceiver consumes tick before background and preserves concurrent arm`() {
        val spy = RecordingPrefsContext(context, "robot_watch")
        val state = RobotWatchState(spy, now = { clock })
        MessagingSettings(spy).apply {
            operationalEnabled = true
            paused = false
        }
        RobotWatchdog.arm(spy)
        val firstTick = state.nextTick()
        assertTrue(firstTick.at > 0L && firstTick.elapsed > 0L)

        var captured: Runnable? = null
        RobotWatchdog.background = { captured = it }
        RobotWatchdogReceiver().onReceive(spy, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("onReceive zera tick imediatamente antes da fila", NextTick(0L, 0L), state.nextTick())

        clock += 5_000L
        elapsed += 5_000L
        RobotWatchdog.arm(spy)
        val secondTick = state.nextTick()
        assertTrue(secondTick.at > firstTick.at)

        spy.resetCounters()
        requireNotNull(captured).run()
        assertFalse(
            "tarefa atrasada do receiver não pode zerar o novo arm()",
            spy.writes.any { it.values["watchdog_next_tick_at"] == 0L || it.values["watchdog_next_tick_elapsed"] == 0L },
        )
    }

    @Test(timeout = 30_000)
    fun `consumePendingTick never observes torn wall and elapsed pair under concurrency`() {
        val state = RobotWatchState(context, now = { clock })
        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit {
                try {
                    for (i in 1L..400L) {
                        state.recordNextTick(at = i, elapsed = i + 1_000L)
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    stop.set(true)
                }
            }
            val consumer = executor.submit {
                try {
                    while (!stop.get()) {
                        val (at, el) = RobotWatchdog.consumePendingTick(context)
                        assertTrue(
                            "par lido deve ser (0,0) ou coerente, veio ($at,$el)",
                            (at == 0L && el == 0L) || el == at + 1_000L,
                        )
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
            writer.get(10, TimeUnit.SECONDS)
            consumer.get(10, TimeUnit.SECONDS)
            failure.get()?.let { throw it }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `activeAlertSnapshot recordActiveAlert and clearActiveAlert are atomic and preserve lastSoundAt`() {
        val spy = RecordingPrefsContext(context, "robot_watch")
        val state = RobotWatchState(spy, now = { clock })

        spy.resetCounters()
        state.recordActiveAlert(RobotAlertKind.DESCONECTADO.name, resumeAt = 0L, soundAt = clock)
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertEquals(
            ActiveAlertSnapshot(RobotAlertKind.DESCONECTADO.name, 0L, clock),
            state.activeAlertSnapshot(),
        )

        spy.resetCounters()
        state.recordActiveAlert(RobotAlertKind.PAUSA_HORA.name, resumeAt = clock + 60_000L, soundAt = null)
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertEquals(
            ActiveAlertSnapshot(RobotAlertKind.PAUSA_HORA.name, clock + 60_000L, clock),
            state.activeAlertSnapshot(),
        )

        spy.resetCounters()
        state.clearActiveAlert()
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertEquals(
            ActiveAlertSnapshot(null, 0L, clock),
            state.activeAlertSnapshot(),
        )

        val stop = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit {
                try {
                    for (i in 1L..400L) {
                        if (i % 2L == 0L) {
                            state.recordActiveAlert(RobotAlertKind.PAUSA_HORA.name, resumeAt = i, soundAt = i * 2L)
                        } else {
                            state.clearActiveAlert()
                        }
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    stop.set(true)
                }
            }
            val reader = executor.submit {
                try {
                    while (!stop.get()) {
                        val snap = state.activeAlertSnapshot()
                        if (snap.kind == null) {
                            assertEquals(0L, snap.resumeAt)
                        } else {
                            assertTrue(snap.resumeAt > 0L)
                        }
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
            writer.get(10, TimeUnit.SECONDS)
            reader.get(10, TimeUnit.SECONDS)
            failure.get()?.let { throw it }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `setLastKnownConnected and setListenerConnected choose apply on main and commit on background`() {
        val spy = RecordingPrefsContext(context, "robot_watch")
        val state = RobotWatchState(spy, now = { clock })
        val settings = MessagingSettings(spy, now = { clock })

        spy.resetCounters()
        state.lastKnownConnected = false
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())

        spy.resetCounters()
        assertTrue(state.setLastKnownConnected(true, commit = true))
        assertEquals(0, spy.applyCalls.get())
        assertEquals(1, spy.commitCalls.get())
        assertTrue(state.lastKnownConnected)

        val failingSpy = RecordingPrefsContext(context, "robot_watch", forceCommitResult = false)
        assertFalse(RobotWatchState(failingSpy).setLastKnownConnected(false, commit = true))

        spy.resetCounters()
        settings.setListenerConnected(true)
        assertEquals("Main thread usa apply()", 1, spy.applyCalls.get())
        assertEquals("Main thread nunca usa commit()", 0, spy.commitCalls.get())

        spy.resetCounters()
        runOnBackgroundThread { settings.setListenerConnected(false) }
        assertEquals("background usa commit()", 1, spy.commitCalls.get())
        assertEquals(0, spy.applyCalls.get())
        assertFalse(state.lastKnownConnected)
    }

    @Test
    fun `clearBlindWindow uses apply on main and commit on background while preserving lastAliveAt`() {
        val spy = RecordingPrefsContext(context, "robot_watch")
        val state = RobotWatchState(spy, now = { clock })

        fun seedWindow() {
            state.lastAliveAt = clock
            state.blindFrom = clock - 60_000L
            state.blindUntil = clock - 10_000L
            state.blindResumeAt = clock - 20_000L
            state.markPauseReleased(clock - 5_000L)
        }

        seedWindow()
        spy.resetCounters()
        state.clearBlindWindow()
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertEquals(clock, state.lastAliveAt)
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)

        seedWindow()
        spy.resetCounters()
        runOnBackgroundThread { state.clearBlindWindow() }
        assertEquals(0, spy.applyCalls.get())
        assertEquals(1, spy.commitCalls.get())
        assertEquals(clock, state.lastAliveAt)
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)
    }

    @Test(timeout = 30_000)
    fun `connectHeartbeat uses apply on main and commit on background while persisting window fields`() {
        val prefs = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
        val spy = RecordingPrefsContext(context, RobotWatchState.FILE)
        val state = RobotWatchState(spy, now = { clock })

        prefs.edit().clear().commit()
        val mainPrevAlive = clock - 120_000L
        val mainAt = clock
        state.lastAliveAt = mainPrevAlive
        spy.resetCounters()
        val mainBeat = state.connectHeartbeat(at = mainAt, openWindow = true)
        assertTrue(mainBeat.opened)
        assertEquals(mainAt, mainBeat.at)
        assertEquals("Main thread usa apply()", 1, spy.applyCalls.get())
        assertEquals("Main thread nunca usa commit()", 0, spy.commitCalls.get())
        assertEquals(1, spy.writes.size)
        assertEquals("apply", spy.writes.single().method)
        assertTrue(spy.writes.single().onMainThread)
        assertEquals(mainAt, prefs.getLong(RobotWatchState.KEY_LAST_ALIVE_AT, 0L))
        assertEquals(mainPrevAlive, state.blindFrom)
        assertEquals(mainAt, state.blindUntil)
        assertEquals(mainAt, state.blindResumeAt)
        assertEquals(120_000L, state.lastBlindDurationMs)
        assertEquals(1, state.blindWindowCount)
        assertEquals(120_000L, state.blindTotalDurationMs)
        assertEquals(120_000L, state.maxBlindDurationMs)

        prefs.edit().clear().commit()
        val bgPrevAlive = clock + 10_000L
        val bgAt = clock + 190_000L
        val bgDuration = bgAt - bgPrevAlive
        state.lastAliveAt = bgPrevAlive
        spy.resetCounters()
        val bgBeatRef = AtomicReference<ListenerHeartbeat>()
        runOnBackgroundThread {
            bgBeatRef.set(state.connectHeartbeat(at = bgAt, openWindow = true))
        }
        val bgBeat = requireNotNull(bgBeatRef.get())
        assertTrue(bgBeat.opened)
        assertEquals(bgAt, bgBeat.at)
        assertEquals("background usa commit()", 1, spy.commitCalls.get())
        assertEquals("background nunca usa apply()", 0, spy.applyCalls.get())
        assertEquals(1, spy.writes.size)
        assertEquals("commit", spy.writes.single().method)
        assertFalse(spy.writes.single().onMainThread)
        assertEquals(bgAt, prefs.getLong(RobotWatchState.KEY_LAST_ALIVE_AT, 0L))
        assertEquals(bgPrevAlive, prefs.getLong(RobotWatchState.KEY_BLIND_FROM, 0L))
        assertEquals(bgAt, prefs.getLong(RobotWatchState.KEY_BLIND_UNTIL, 0L))
        assertEquals(bgAt, prefs.getLong(RobotWatchState.KEY_BLIND_RESUME_AT, 0L))
        assertEquals(bgDuration, state.lastBlindDurationMs)
        assertEquals(1, state.blindWindowCount)
        assertEquals(bgDuration, state.blindTotalDurationMs)
        assertEquals(bgDuration, state.maxBlindDurationMs)

        val closeAt = bgAt + 60_000L
        spy.resetCounters()
        runOnBackgroundThread {
            val closedBeat = state.connectHeartbeat(at = closeAt, openWindow = false)
            assertFalse(closedBeat.opened)
            assertEquals(closeAt, closedBeat.at)
        }
        assertEquals("fechamento em background usa commit()", 1, spy.commitCalls.get())
        assertEquals(0, spy.applyCalls.get())
        assertEquals(closeAt, prefs.getLong(RobotWatchState.KEY_LAST_ALIVE_AT, 0L))
        assertEquals(0L, prefs.getLong(RobotWatchState.KEY_BLIND_FROM, 0L))
        assertEquals(0L, prefs.getLong(RobotWatchState.KEY_BLIND_UNTIL, 0L))
        assertEquals(0L, prefs.getLong(RobotWatchState.KEY_BLIND_RESUME_AT, 0L))

        spy.resetCounters()
        runOnBackgroundThread {
            val invalidBeat = state.connectHeartbeat(at = 0L, openWindow = true)
            assertFalse(invalidBeat.opened)
            assertEquals(0L, invalidBeat.at)
        }
        assertEquals(0, spy.commitCalls.get())
        assertEquals(0, spy.applyCalls.get())
        assertEquals(closeAt, prefs.getLong(RobotWatchState.KEY_LAST_ALIVE_AT, 0L))
    }

    @Test(timeout = 30_000)
    fun `MessagingSettings recordResult serializes concurrent failures and pauses cleanly at three`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        repeat(10) { round ->
            prefs.edit().clear().commit()
            val settings = MessagingSettings(context, now = { clock + round })
            settings.testRepliesEnabled = true
            settings.paused = false

            val start = CountDownLatch(1)
            val done = CountDownLatch(3)
            val executor = Executors.newFixedThreadPool(3)
            try {
                repeat(3) {
                    executor.submit {
                        start.await()
                        try {
                            settings.recordResult(SendResult.Failed("falha"))
                        } finally {
                            done.countDown()
                        }
                    }
                }
                start.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
            }

            assertEquals("rodada $round não pode perder incremento", 3, prefs.getInt("failures", 0))
            assertTrue("rodada $round deve pausar na 3ª falha", settings.paused)
            assertEquals(
                "Pausado após três falhas; confira permissões e notificações.",
                settings.lastDiagnostic,
            )
            assertEquals(clock + round, settings.lastDiagnosticAt)
        }
    }

    @Test(timeout = 30_000)
    fun `MessagingSettings diagnostic respects pauses and stays consistent with lastDiagnosticAt`() {
        val settings = MessagingSettings(context, now = { clock })
        settings.operationalEnabled = true
        settings.paused = false
        settings.pauseForGlobalHourlyLimit()

        clock += 5_000L
        settings.diagnostic("não deve sobrescrever limite da hora")
        assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)

        settings.paused = false
        settings.testRepliesEnabled = true
        settings.paused = false
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val f1 = executor.submit {
                try {
                    for (i in 0 until 100) {
                        settings.recordResult(SendResult.Sent)
                        settings.recordResult(SendResult.Failed("erro-$i"))
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
            val f2 = executor.submit {
                try {
                    for (i in 0 until 100) {
                        settings.diagnostic("obs-$i")
                        assertTrue(settings.lastDiagnostic.isNotBlank())
                        assertTrue(settings.lastDiagnosticAt >= 0L)
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
            f1.get(10, TimeUnit.SECONDS)
            f2.get(10, TimeUnit.SECONDS)
            failure.get()?.let { throw it }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test(timeout = 30_000)
    fun `BarberRequestThrottle forget and clear apply on main and commit on background and tolerate concurrency`() {
        val spy = RecordingPrefsContext(context, "barber_request_throttle")
        val throttle = BarberRequestThrottle(spy)
        val id = "wa:abc"

        throttle.record(id, clock)
        assertFalse(throttle.allows(id, clock + 1_000L))
        assertTrue(throttle.allows(id, clock + BarberRequestThrottle.WINDOW_MS))

        spy.resetCounters()
        throttle.forget(id)
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())
        assertTrue(throttle.allows(id, clock + 1_000L))

        throttle.record(id, clock)
        spy.resetCounters()
        runOnBackgroundThread { throttle.forget(id) }
        assertEquals(0, spy.applyCalls.get())
        assertEquals(1, spy.commitCalls.get())
        assertTrue(throttle.allows(id, clock + 1_000L))

        throttle.record(id, clock)
        spy.resetCounters()
        throttle.clear()
        assertEquals(1, spy.applyCalls.get())
        assertEquals(0, spy.commitCalls.get())

        throttle.record(id, clock)
        spy.resetCounters()
        runOnBackgroundThread { throttle.clear() }
        assertEquals(0, spy.applyCalls.get())
        assertEquals(1, spy.commitCalls.get())

        val oldId = "wa:old"
        val newId = "wa:new"
        throttle.record(oldId, clock)
        throttle.record(newId, clock + BarberRequestThrottle.WINDOW_MS)
        assertTrue(throttle.allows(oldId, clock + BarberRequestThrottle.WINDOW_MS))
        assertFalse(throttle.allows(newId, clock + BarberRequestThrottle.WINDOW_MS + 1_000L))
        val raw = context.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE).all
        assertFalse("entrada expirada deve ser removida na gravação", raw.containsKey("last_$oldId"))
        assertTrue(raw.containsKey("last_$newId"))

        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { worker ->
                executor.submit {
                    try {
                        for (i in 0 until 80) {
                            val key = "wa:c${i % 4}"
                            val stamp = clock + i * 1_000L
                            when ((worker + i) % 4) {
                                0 -> throttle.record(key, stamp)
                                1 -> throttle.allows(key, stamp)
                                2 -> throttle.forget(key)
                                else -> if (i % 20 == 0) throttle.clear()
                            }
                        }
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    }
                }
            }
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
            failure.get()?.let { throw it }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `WhatsAppNotificationService onListenerDisconnected does not overwrite a newer connected instance`() {
        val controller1 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val controller2 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service1 = controller1.get()
        val service2 = controller2.get()
        listOf(service1, service2).forEach {
            it.activeNotificationsProvider = { emptyArray() }
            it.listenerAccessReader = { true }
            it.rebindRequester = {}
            it.clock = { clock }
        }
        try {
            MessagingSettings(context).operationalEnabled = false
            service1.onListenerConnected()
            assertTrue(MessagingSettings(context).listenerConnected)
            assertTrue(RobotWatchState(context).lastKnownConnected)

            var pendingDisconnect: Runnable? = null
            WhatsAppNotificationService.background = { pendingDisconnect = it }
            service1.onListenerDisconnected()
            assertFalse("listenerConnected zera na hora em memória", MessagingSettings(context).listenerConnected)
            assertTrue("sem escrita dupla na Main: persistência fica para o background", RobotWatchState(context).lastKnownConnected)

            WhatsAppNotificationService.background = { it.run() }
            service2.onListenerConnected()
            assertTrue(MessagingSettings(context).listenerConnected)
            assertTrue(RobotWatchState(context).lastKnownConnected)

            runOnBackgroundThread { requireNotNull(pendingDisconnect).run() }
            assertTrue("reconexão mais nova deve sobreviver", MessagingSettings(context).listenerConnected)
            assertTrue("lastKnownConnected deve continuar true", RobotWatchState(context).lastKnownConnected)
            assertTrue(WhatsAppNotificationService.isLiveListenerConnected())

            var finalDisconnect: Runnable? = null
            WhatsAppNotificationService.background = { finalDisconnect = it }
            service2.onListenerDisconnected()
            assertFalse(MessagingSettings(context).listenerConnected)
            assertTrue(RobotWatchState(context).lastKnownConnected)
            runOnBackgroundThread { requireNotNull(finalDisconnect).run() }
            assertFalse("background sem nova conexão persiste lastKnownConnected = false", RobotWatchState(context).lastKnownConnected)
        } finally {
            controller1.destroy()
            controller2.destroy()
            assertFalse(MessagingSettings(context).listenerConnected)
            assertFalse(RobotWatchState(context).lastKnownConnected)
        }
    }

    @Test
    fun `WhatsAppNotificationService onDestroy clears lastKnownConnected only for the active instance`() {
        val controller1 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val controller2 = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service1 = controller1.get()
        val service2 = controller2.get()
        listOf(service1, service2).forEach {
            it.activeNotificationsProvider = { emptyArray() }
            it.listenerAccessReader = { true }
            it.rebindRequester = {}
            it.clock = { clock }
        }
        try {
            MessagingSettings(context).operationalEnabled = false
            service1.onListenerConnected()
            assertTrue(RobotWatchState(context).lastKnownConnected)

            service2.onListenerConnected()
            assertTrue(RobotWatchState(context).lastKnownConnected)

            controller1.destroy()
            assertTrue("onDestroy da instância antiga não pode apagar a nova", MessagingSettings(context).listenerConnected)
            assertTrue("onDestroy da instância antiga não pode apagar lastKnownConnected", RobotWatchState(context).lastKnownConnected)

            controller2.destroy()
            assertFalse(MessagingSettings(context).listenerConnected)
            assertFalse(RobotWatchState(context).lastKnownConnected)
            assertFalse(WhatsAppNotificationService.isLiveListenerConnected())
        } finally {
            WhatsAppNotificationService.activeInstance = null
        }
    }
}
