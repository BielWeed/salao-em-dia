package com.barberflow.app.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiarioBlindSnapshot05100Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clean() {
        context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test(timeout = 30_000)
    fun `blindStatsSnapshot reads consistent outage counters across multiple disconnects`() {
        var clock = 1_700_000_000_000L
        val watch = RobotWatchState(context, now = { clock })
        val diary = RobotDiary(context, now = { clock })

        assertEquals(BlindStatsSnapshot(0, 0L, 0L, 0L), watch.blindStatsSnapshot())

        val durations = listOf(5 * 60_000L, 15 * 60_000L, 10 * 60_000L)
        for (duration in durations) {
            clock += 60 * 60_000L
            watch.recordAlive(at = clock, force = true)
            clock += duration
            assertTrue(watch.connectHeartbeat(at = clock, openWindow = true).opened)
        }

        assertEquals(
            BlindStatsSnapshot(
                windowCount = 3,
                totalDurationMs = 30 * 60_000L,
                maxDurationMs = 15 * 60_000L,
                lastDurationMs = 10 * 60_000L,
            ),
            watch.blindStatsSnapshot(),
        )
        assertEquals(
            "Quedas do ouvinte: 3; total 30 min; maior 15 min; última 10 min",
            diary.report(watch, ZoneId.of("UTC")).first(),
        )
    }

    @Test(timeout = 30_000)
    fun `blindStatsSnapshot and RobotDiary report wait for BLIND_LOCK instead of reading partial writes`() {
        val watch = RobotWatchState(context, now = { 1_700_000_000_000L })
        val diary = RobotDiary(context, now = { 1_700_000_000_000L })
        val prefs = context.getSharedPreferences(RobotWatchState.FILE, Context.MODE_PRIVATE)
        val lockHeld = CountDownLatch(1)
        val allowWriterFinish = CountDownLatch(1)
        val readerFinished = CountDownLatch(1)
        val writerError = AtomicReference<Throwable?>(null)
        val readerError = AtomicReference<Throwable?>(null)
        val snapRead = AtomicReference<BlindStatsSnapshot?>(null)
        val reportedLine = AtomicReference<String?>(null)

        val writer = thread(start = true, isDaemon = true, name = "blind-lock-writer") {
            try {
                synchronized(RobotWatchState.BLIND_LOCK) {
                    prefs.edit()
                        .putLong(RobotWatchState.KEY_BLIND_TOTAL_MS, 15 * 60_000L)
                        .putLong(RobotWatchState.KEY_BLIND_MAX_MS, 15 * 60_000L)
                        .putLong(RobotWatchState.KEY_BLIND_LAST_DURATION_MS, 15 * 60_000L)
                        .commit()
                    lockHeld.countDown()
                    assertTrue("writer aguardando liberação", allowWriterFinish.await(5, TimeUnit.SECONDS))
                    prefs.edit().putInt(RobotWatchState.KEY_BLIND_COUNT, 1).commit()
                }
            } catch (error: Throwable) {
                writerError.compareAndSet(null, error)
            }
        }

        var reader: Thread? = null
        try {
            assertTrue("writer não entrou em BLIND_LOCK", lockHeld.await(5, TimeUnit.SECONDS))
            reader = thread(start = true, isDaemon = true, name = "blind-lock-reader") {
                try {
                    snapRead.set(watch.blindStatsSnapshot())
                    reportedLine.set(diary.report(watch, ZoneId.of("UTC")).first())
                } catch (error: Throwable) {
                    readerError.compareAndSet(null, error)
                } finally {
                    readerFinished.countDown()
                }
            }

            assertFalse(
                "leitor deve respeitar BLIND_LOCK e não ler escrita parcial",
                readerFinished.await(80, TimeUnit.MILLISECONDS),
            )
            allowWriterFinish.countDown()
            assertTrue("leitor não terminou após liberação de BLIND_LOCK", readerFinished.await(5, TimeUnit.SECONDS))
        } finally {
            allowWriterFinish.countDown()
            writer.join(5_000L)
            reader?.join(5_000L)
        }

        assertFalse("thread escritora não deve ficar viva", writer.isAlive)
        assertFalse("thread leitora não deve ficar viva", reader?.isAlive == true)
        assertNull(writerError.get())
        assertNull(readerError.get())
        assertEquals(
            BlindStatsSnapshot(1, 15 * 60_000L, 15 * 60_000L, 15 * 60_000L),
            snapRead.get(),
        )
        assertEquals(
            "Quedas do ouvinte: 1; total 15 min; maior 15 min; última 15 min",
            reportedLine.get(),
        )
    }

    @Test(timeout = 30_000)
    fun `RobotDiary report keeps blind stats consistent under concurrent connectHeartbeat writes`() {
        val watch = RobotWatchState(context, now = { 1_700_000_000_000L })
        val diary = RobotDiary(context, now = { 1_700_000_000_000L })
        val durationMs = 15 * 60_000L
        val rounds = 250
        val started = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val writerError = AtomicReference<Throwable?>(null)
        val lineRegex = Regex("""^Quedas do ouvinte: (\d+); total ([^;]+); maior ([^;]+); última (.+)$""")

        val writer = thread(start = true, isDaemon = true, name = "blind-heartbeat-writer") {
            try {
                started.countDown()
                for (i in 1..rounds) {
                    val aliveAt = 1_700_000_000_000L + i * 3_600_000L
                    watch.recordAlive(at = aliveAt, force = true)
                    watch.connectHeartbeat(at = aliveAt + durationMs, openWindow = true)
                }
            } catch (error: Throwable) {
                writerError.compareAndSet(null, error)
            } finally {
                finished.set(true)
            }
        }

        try {
            assertTrue("thread escritora não iniciou", started.await(5, TimeUnit.SECONDS))
            var checks = 0
            while (!finished.get() || checks < 20) {
                val snap = watch.blindStatsSnapshot()
                if (snap.windowCount == 0) {
                    assertEquals(0L, snap.totalDurationMs)
                    assertEquals(0L, snap.maxDurationMs)
                    assertEquals(0L, snap.lastDurationMs)
                } else {
                    assertEquals(durationMs, snap.lastDurationMs)
                    assertEquals(durationMs, snap.maxDurationMs)
                    assertEquals(snap.windowCount.toLong() * durationMs, snap.totalDurationMs)
                }

                val lines = diary.report(watch, ZoneId.of("UTC"))
                val match = requireNotNull(lineRegex.matchEntire(lines[0])) { "linha inválida: ${lines[0]}" }
                val count = match.groupValues[1].toInt()
                if (count == 0) {
                    assertEquals("0 s", match.groupValues[2])
                    assertEquals("0 s", match.groupValues[3])
                    assertEquals("0 s", match.groupValues[4])
                } else {
                    assertEquals("${count * 15} min", match.groupValues[2])
                    assertEquals("15 min", match.groupValues[3])
                    assertEquals("15 min", match.groupValues[4])
                }
                checks++
            }
        } finally {
            writer.join(5_000L)
        }

        assertFalse("thread escritora não deve ficar viva", writer.isAlive)
        assertNull("erro inesperado na thread escritora", writerError.get())
        assertEquals(rounds, watch.blindStatsSnapshot().windowCount)
    }

    @Test(timeout = 30_000)
    fun `RobotDiary report reads blindStatsSnapshot outside RobotDiary LOCK`() {
        val diary = RobotDiary(context, now = { 1_700_000_000_000L })
        val armed = AtomicBoolean(true)
        val recordDone = CountDownLatch(1)
        val workerRef = AtomicReference<Thread?>(null)
        val workerError = AtomicReference<Throwable?>(null)

        val interceptingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                if (name != RobotWatchState.FILE) return delegate
                return object : SharedPreferences by delegate {
                    override fun getInt(key: String?, defValue: Int): Int {
                        if (key == RobotWatchState.KEY_BLIND_COUNT && armed.compareAndSet(true, false)) {
                            val worker = thread(start = true, isDaemon = true, name = "diary-lock-probe") {
                                try {
                                    diary.recordDisconnected()
                                } catch (error: Throwable) {
                                    workerError.compareAndSet(null, error)
                                } finally {
                                    recordDone.countDown()
                                }
                            }
                            workerRef.set(worker)
                            assertTrue(
                                "RobotDiary.LOCK não pode estar retido durante blindStatsSnapshot",
                                recordDone.await(5, TimeUnit.SECONDS),
                            )
                        }
                        return delegate.getInt(key, defValue)
                    }
                }
            }
        }

        val watch = RobotWatchState(interceptingContext, now = { 1_700_000_000_000L })
        try {
            val lines = diary.report(watch, ZoneId.of("UTC"))
            assertTrue(lines.first().startsWith("Quedas do ouvinte: 0;"))
        } finally {
            workerRef.get()?.join(5_000L)
        }

        assertFalse("thread auxiliar não deve ficar viva", workerRef.get()?.isAlive == true)
        assertNull(workerError.get())
        assertEquals(listOf(RobotDiary.DESCONECTOU), diary.events().map { it.type })
    }
}
