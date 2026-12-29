package com.barberflow.app

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.BarberRequestThrottle
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrefsCommitSigkill05116Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private class CommitSpyContext(
        base: Context,
        private val targetFile: String,
    ) : ContextWrapper(base) {
        val commitCalls = AtomicInteger(0)
        val applyCalls = AtomicInteger(0)

        fun resetCounters() {
            commitCalls.set(0)
            applyCalls.set(0)
        }

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            if (name != targetFile) return delegate
            return object : SharedPreferences by delegate {
                override fun edit(): SharedPreferences.Editor {
                    val inner = delegate.edit()
                    return object : SharedPreferences.Editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                            inner.putString(key, value)
                        }

                        override fun putStringSet(
                            key: String?,
                            values: MutableSet<String>?,
                        ): SharedPreferences.Editor = apply {
                            inner.putStringSet(key, values)
                        }

                        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                            inner.putInt(key, value)
                        }

                        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                            inner.putLong(key, value)
                        }

                        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                            inner.putFloat(key, value)
                        }

                        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                            inner.putBoolean(key, value)
                        }

                        override fun remove(key: String?): SharedPreferences.Editor = apply {
                            inner.remove(key)
                        }

                        override fun clear(): SharedPreferences.Editor = apply {
                            inner.clear()
                        }

                        override fun commit(): Boolean {
                            commitCalls.incrementAndGet()
                            return inner.commit()
                        }

                        override fun apply() {
                            applyCalls.incrementAndGet()
                            inner.apply()
                        }
                    }
                }
            }
        }
    }

    @Before
    fun setUp() {
        clearAllTargetPrefs()
    }

    @After
    fun tearDown() {
        BlindWindowNotice(app).clear()
        clearAllTargetPrefs()
    }

    private fun clearAllTargetPrefs() {
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("barber_request_throttle", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun assertUsedCommitOnly(label: String, spy: CommitSpyContext) {
        assertTrue("$label deve usar commit() (commitCalls=${spy.commitCalls.get()})", spy.commitCalls.get() >= 1)
        assertEquals("$label não pode usar apply()", 0, spy.applyCalls.get())
    }

    @Test(timeout = 30_000)
    fun `update check timestamp writes use commit instead of apply`() {
        val spy = CommitSpyContext(app, SharedPrefsUpdateCheckStore.PREFS_NAME)
        val store = SharedPrefsUpdateCheckStore(spy)
        val baseMs = 1_800_000_000_000L

        spy.resetCounters()
        store.writeLastCheckMs(baseMs)
        assertUsedCommitOnly("writeLastCheckMs", spy)
        assertEquals(baseMs, store.readLastCheckMs())

        spy.resetCounters()
        store.writeLastFailureMs(baseMs + 1_000L)
        assertUsedCommitOnly("writeLastFailureMs(positive)", spy)
        assertEquals(baseMs + 1_000L, store.readLastFailureMs())

        spy.resetCounters()
        store.writeLastFailureMs(0L)
        assertUsedCommitOnly("writeLastFailureMs(clear)", spy)
        assertEquals(0L, store.readLastFailureMs())

        spy.resetCounters()
        store.writeLastBackgroundCheckMs(baseMs + 2_000L)
        assertUsedCommitOnly("writeLastBackgroundCheckMs", spy)
        assertEquals(baseMs + 2_000L, store.readLastBackgroundCheckMs())

        spy.resetCounters()
        store.writeLastBackgroundSuccessMs(baseMs + 3_000L)
        assertUsedCommitOnly("writeLastBackgroundSuccessMs", spy)
        assertEquals(baseMs + 3_000L, store.readLastBackgroundSuccessMs())
    }

    @Test(timeout = 30_000)
    fun `BarberRequestThrottle record uses commit instead of apply`() {
        val spy = CommitSpyContext(app, "barber_request_throttle")
        val throttle = BarberRequestThrottle(spy)
        val baseMs = 1_800_000_000_000L

        spy.resetCounters()
        throttle.record("wa:old", baseMs)
        assertUsedCommitOnly("BarberRequestThrottle.record(initial)", spy)
        assertFalse(throttle.allows("wa:old", baseMs + 1_000L))

        val afterWindowMs = baseMs + BarberRequestThrottle.WINDOW_MS
        spy.resetCounters()
        throttle.record("wa:new", afterWindowMs)
        assertUsedCommitOnly("BarberRequestThrottle.record(pruneAndWrite)", spy)
        assertTrue(throttle.allows("wa:old", afterWindowMs))
        assertFalse(throttle.allows("wa:new", afterWindowMs + 1_000L))
    }

    @Test(timeout = 30_000)
    fun `BlindWindowNotice clear and expired clear use commit even on main thread`() {
        val rawPrefs = app.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
        val spy = CommitSpyContext(app, BlindWindowNotice.PREFS_FILE)
        val baseMs = 1_800_000_000_000L
        val entriesJson = """[{"id":"wa:1","name":"Ana"}]"""

        // 1) clear() usa commit() diretamente (sem desviar para apply() na Main thread).
        assertTrue(
            rawPrefs.edit()
                .clear()
                .putLong("window_from", baseMs)
                .putString("entries", entriesJson)
                .putBoolean("post_pending", true)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseMs)
                .commit(),
        )
        spy.resetCounters()
        BlindWindowNotice(spy, now = { baseMs }).clear()
        assertUsedCommitOnly("BlindWindowNotice.clear", spy)
        assertTrue(rawPrefs.all.isEmpty())

        // 2) retryPending() expirado (pendência > 24 h) limpa via commit().
        assertTrue(
            rawPrefs.edit()
                .clear()
                .putLong("window_from", baseMs)
                .putString("entries", entriesJson)
                .putBoolean("post_pending", true)
                .putLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, baseMs)
                .commit(),
        )
        spy.resetCounters()
        assertFalse(
            BlindWindowNotice(spy, now = { baseMs + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L }).retryPending(),
        )
        assertUsedCommitOnly("BlindWindowNotice.retryPending(expiredPending)", spy)
        assertTrue(rawPrefs.all.isEmpty())

        // 3) retryPending() com entrega já feita e expirada (> 24 h) também limpa via commit().
        assertTrue(
            rawPrefs.edit()
                .clear()
                .putLong("window_from", baseMs)
                .putString("entries", entriesJson)
                .putBoolean("post_pending", false)
                .putLong(BlindWindowNotice.KEY_POSTED_AT, baseMs)
                .commit(),
        )
        spy.resetCounters()
        assertFalse(
            BlindWindowNotice(spy, now = { baseMs + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L }).retryPending(),
        )
        assertUsedCommitOnly("BlindWindowNotice.retryPending(expiredDelivered)", spy)
        assertTrue(rawPrefs.all.isEmpty())
    }
}
