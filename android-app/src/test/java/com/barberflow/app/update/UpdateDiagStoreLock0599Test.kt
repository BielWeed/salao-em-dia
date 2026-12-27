package com.barberflow.app.update

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateDiagStoreLock0599Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private data class CommitRecord(
        val puts: Set<String>,
        val removes: Set<String>,
        val viaCommit: Boolean,
    )

    private class ConcurrencyProbe {
        val activeCommitters = AtomicInteger(0)
        val maxConcurrentCommitters = AtomicInteger(0)
        val overlapDetected = AtomicBoolean(false)

        fun recordMax(value: Int) {
            while (true) {
                val prev = maxConcurrentCommitters.get()
                if (value <= prev || maxConcurrentCommitters.compareAndSet(prev, value)) return
            }
        }
    }

    private class LockProbeSharedPreferences(
        private val delegate: SharedPreferences,
        private val probe: ConcurrencyProbe,
        private val onCommitEnter: (() -> Unit)? = null,
    ) : SharedPreferences by delegate {
        val commits: MutableList<CommitRecord> = Collections.synchronizedList(mutableListOf())

        fun clearRecords() {
            commits.clear()
        }

        override fun edit(): SharedPreferences.Editor {
            if (probe.activeCommitters.get() > 0) {
                probe.overlapDetected.set(true)
            }
            val inner = delegate.edit()
            val puts = LinkedHashSet<String>()
            val removes = LinkedHashSet<String>()
            return object : SharedPreferences.Editor by inner {
                override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putString(key, value)
                    return this
                }

                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putStringSet(key, values)
                    return this
                }

                override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putInt(key, value)
                    return this
                }

                override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putLong(key, value)
                    return this
                }

                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putFloat(key, value)
                    return this
                }

                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                    if (key != null) puts += key
                    inner.putBoolean(key, value)
                    return this
                }

                override fun remove(key: String?): SharedPreferences.Editor {
                    if (key != null) removes += key
                    inner.remove(key)
                    return this
                }

                override fun clear(): SharedPreferences.Editor {
                    inner.clear()
                    return this
                }

                override fun commit(): Boolean {
                    val concurrent = probe.activeCommitters.incrementAndGet()
                    probe.recordMax(concurrent)
                    if (concurrent > 1) {
                        probe.overlapDetected.set(true)
                    }
                    return try {
                        onCommitEnter?.invoke()
                        val ok = inner.commit()
                        commits.add(CommitRecord(puts.toSet(), removes.toSet(), viaCommit = true))
                        ok
                    } finally {
                        probe.activeCommitters.decrementAndGet()
                    }
                }

                override fun apply() {
                    inner.apply()
                    commits.add(CommitRecord(puts.toSet(), removes.toSet(), viaCommit = false))
                }
            }
        }
    }

    private class PrefsContextWrapper(
        base: Context,
        private val updatePrefs: SharedPreferences,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == SharedPrefsUpdateCheckStore.PREFS_NAME) updatePrefs else super.getSharedPreferences(name, mode)
    }

    private fun rawPrefs(): SharedPreferences =
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        rawPrefs().edit().clear().commit()
    }

    @After
    fun tearDown() {
        rawPrefs().edit().clear().commit()
    }

    @Test(timeout = 30_000)
    fun `writeLastBackgroundDiagnostic holds STORE_LOCK while commitBackgroundSuccess waits`() {
        val probe = ConcurrencyProbe()
        val diagEntered = CountDownLatch(1)
        val releaseDiag = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)

        val diagPrefs = LockProbeSharedPreferences(
            delegate = rawPrefs(),
            probe = probe,
            onCommitEnter = {
                if (pausedOnce.compareAndSet(false, true)) {
                    diagEntered.countDown()
                    releaseDiag.await(5, TimeUnit.SECONDS)
                }
            },
        )
        val commitPrefs = LockProbeSharedPreferences(delegate = rawPrefs(), probe = probe)
        val storeDiag = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, diagPrefs))
        val storeCommit = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, commitPrefs))
        storeCommit.writeLastBackgroundFailureMs(5_000L)

        val commitDone = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)

        val diagThread = Thread({
            runCatching { storeDiag.writeLastBackgroundDiagnostic("timeout") }
                .onFailure { error.compareAndSet(null, it) }
        }, "diag-writer").apply { isDaemon = true }

        val commitThread = Thread({
            runCatching {
                storeCommit.commitBackgroundSuccess(checkMs = 10_000L, successMs = 10_500L, clearFailure = true)
                commitDone.set(true)
            }.onFailure { error.compareAndSet(null, it) }
        }, "bg-success-writer").apply { isDaemon = true }

        try {
            diagThread.start()
            assertTrue("writeLastBackgroundDiagnostic deve entrar em commit()", diagEntered.await(5, TimeUnit.SECONDS))

            commitThread.start()
            Thread.sleep(100)
            assertFalse("commitBackgroundSuccess deve aguardar STORE_LOCK", commitDone.get())
            assertFalse("não pode haver reentrância no editor sem STORE_LOCK", probe.overlapDetected.get())

            releaseDiag.countDown()
            diagThread.join(5_000L)
            commitThread.join(5_000L)
            assertFalse(diagThread.isAlive)
            assertFalse(commitThread.isAlive)
            assertNull("erro inesperado: ${error.get()}", error.get())
            assertTrue(commitDone.get())
            assertFalse(probe.overlapDetected.get())
            assertEquals(1, probe.maxConcurrentCommitters.get())
            assertEquals("timeout", storeCommit.readLastBackgroundDiagnostic())
            assertEquals(10_000L, storeCommit.readLastBackgroundCheckMs())
            assertEquals(10_500L, storeCommit.readLastBackgroundSuccessMs())
            assertEquals(0L, storeCommit.readLastBackgroundFailureMs())
        } finally {
            releaseDiag.countDown()
            diagThread.join(5_000L)
            commitThread.join(5_000L)
        }
    }

    @Test(timeout = 30_000)
    fun `commitBackgroundSuccess holds STORE_LOCK while writeLastBackgroundDiagnostic waits`() {
        val probe = ConcurrencyProbe()
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val pausedOnce = AtomicBoolean(false)

        val commitPrefs = LockProbeSharedPreferences(
            delegate = rawPrefs(),
            probe = probe,
            onCommitEnter = {
                if (pausedOnce.compareAndSet(false, true)) {
                    commitEntered.countDown()
                    releaseCommit.await(5, TimeUnit.SECONDS)
                }
            },
        )
        val diagPrefs = LockProbeSharedPreferences(delegate = rawPrefs(), probe = probe)
        val storeCommit = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, commitPrefs))
        val storeDiag = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, diagPrefs))

        val diagDone = AtomicBoolean(false)
        val error = AtomicReference<Throwable?>(null)

        val commitThread = Thread({
            runCatching {
                storeCommit.commitBackgroundSuccess(checkMs = 20_000L, successMs = 20_500L, clearFailure = false)
            }.onFailure { error.compareAndSet(null, it) }
        }, "bg-success-holder").apply { isDaemon = true }

        val diagThread = Thread({
            runCatching {
                storeDiag.writeLastBackgroundDiagnostic("stale_manifest")
                diagDone.set(true)
            }.onFailure { error.compareAndSet(null, it) }
        }, "diag-waiter").apply { isDaemon = true }

        try {
            commitThread.start()
            assertTrue("commitBackgroundSuccess deve entrar em commit()", commitEntered.await(5, TimeUnit.SECONDS))

            diagThread.start()
            Thread.sleep(100)
            assertFalse("writeLastBackgroundDiagnostic deve aguardar STORE_LOCK", diagDone.get())
            assertFalse("não pode haver reentrância no editor sem STORE_LOCK", probe.overlapDetected.get())

            releaseCommit.countDown()
            commitThread.join(5_000L)
            diagThread.join(5_000L)
            assertFalse(commitThread.isAlive)
            assertFalse(diagThread.isAlive)
            assertNull("erro inesperado: ${error.get()}", error.get())
            assertTrue(diagDone.get())
            assertFalse(probe.overlapDetected.get())
            assertEquals(1, probe.maxConcurrentCommitters.get())
            assertEquals("stale_manifest", storeCommit.readLastBackgroundDiagnostic())
            assertEquals(20_000L, storeCommit.readLastBackgroundCheckMs())
            assertEquals(20_500L, storeCommit.readLastBackgroundSuccessMs())
        } finally {
            releaseCommit.countDown()
            commitThread.join(5_000L)
            diagThread.join(5_000L)
        }
    }

    @Test(timeout = 30_000)
    fun `concurrent writeLastBackgroundDiagnostic and commitBackgroundSuccess never overlap inside prefs editor`() {
        val probe = ConcurrencyProbe()
        val prefs = LockProbeSharedPreferences(
            delegate = rawPrefs(),
            probe = probe,
            onCommitEnter = { Thread.yield() },
        )
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, prefs))
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val error = AtomicReference<Throwable?>(null)

        val diagThread = Thread({
            try {
                start.await(5, TimeUnit.SECONDS)
                for (i in 1..100) {
                    val value = when (i % 3) {
                        0 -> null
                        1 -> "diag-$i"
                        else -> "x".repeat(150)
                    }
                    store.writeLastBackgroundDiagnostic(value)
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }, "diag-stress").apply { isDaemon = true }

        val commitThread = Thread({
            try {
                start.await(5, TimeUnit.SECONDS)
                for (i in 1..100) {
                    store.commitBackgroundSuccess(30_000L + i, 30_500L + i, clearFailure = i % 2 == 0)
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }, "commit-stress").apply { isDaemon = true }

        try {
            diagThread.start()
            commitThread.start()
            start.countDown()
            assertTrue("as 2 threads devem concluir sem deadlock", done.await(15, TimeUnit.SECONDS))
            assertNull("erro inesperado: ${error.get()}", error.get())
            assertFalse("não pode haver sobreposição em SharedPreferences.Editor", probe.overlapDetected.get())
            assertEquals(1, probe.maxConcurrentCommitters.get())
            assertEquals(30_100L, store.readLastBackgroundCheckMs())
            assertEquals(30_600L, store.readLastBackgroundSuccessMs())
            assertEquals("diag-100", store.readLastBackgroundDiagnostic())
        } finally {
            start.countDown()
            diagThread.join(5_000L)
            commitThread.join(5_000L)
        }
    }

    @Test(timeout = 30_000)
    fun `writeLastBackgroundDiagnostic commits synchronously truncates at 120 chars and removes on null`() {
        val probe = ConcurrencyProbe()
        val prefs = LockProbeSharedPreferences(delegate = rawPrefs(), probe = probe)
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, prefs))

        store.writeLastBackgroundDiagnostic("")
        assertEquals(1, prefs.commits.size)
        assertTrue(prefs.commits[0].viaCommit)
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_DIAGNOSTIC), prefs.commits[0].puts)
        assertTrue(prefs.commits[0].removes.isEmpty())
        assertEquals("", store.readLastBackgroundDiagnostic())

        prefs.clearRecords()
        val exact120 = "a".repeat(120)
        store.writeLastBackgroundDiagnostic(exact120)
        assertEquals(1, prefs.commits.size)
        assertTrue(prefs.commits[0].viaCommit)
        assertEquals(exact120, store.readLastBackgroundDiagnostic())

        prefs.clearRecords()
        store.writeLastBackgroundDiagnostic("b".repeat(150))
        assertEquals(1, prefs.commits.size)
        assertTrue(prefs.commits[0].viaCommit)
        assertEquals("b".repeat(120), store.readLastBackgroundDiagnostic())

        prefs.clearRecords()
        store.writeLastBackgroundDiagnostic(null)
        assertEquals(1, prefs.commits.size)
        assertTrue(prefs.commits[0].viaCommit)
        assertTrue(prefs.commits[0].puts.isEmpty())
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_DIAGNOSTIC), prefs.commits[0].removes)
        assertFalse(rawPrefs().contains(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_DIAGNOSTIC))
        assertNull(store.readLastBackgroundDiagnostic())
        assertFalse(probe.overlapDetected.get())
    }
}
