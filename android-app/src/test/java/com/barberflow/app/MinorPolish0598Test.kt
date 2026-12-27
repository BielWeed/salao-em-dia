package com.barberflow.app

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.barbearia.EMPTY_CLIENT_STATUS
import com.barberflow.app.barbearia.buildClientStatus
import com.barberflow.app.barbearia.buildClientStatuses
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MinorPolish0598Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private data class CommitRecord(
        val puts: Set<String>,
        val removes: Set<String>,
        val viaCommit: Boolean,
    )

    private class RecordingSharedPreferences(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        val commits: MutableList<CommitRecord> = Collections.synchronizedList(mutableListOf())

        fun clearRecords() {
            commits.clear()
        }

        override fun edit(): SharedPreferences.Editor {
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
                    val ok = inner.commit()
                    commits.add(CommitRecord(puts.toSet(), removes.toSet(), viaCommit = true))
                    return ok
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

    private fun appointment(
        id: String,
        clientId: String,
        startsAtEpochMs: Long,
        status: String = "CONFIRMED",
    ): AppointmentEntity = AppointmentEntity(
        id = id,
        clientId = clientId,
        professionalId = "pro-1",
        serviceId = "svc-1",
        startsAtEpochMs = startsAtEpochMs,
        endsAtEpochMs = startsAtEpochMs + 1_800_000L,
        status = status,
    )

    @Before
    fun setUp() {
        rawPrefs().edit().clear().commit()
    }

    @Test
    fun `summarizeClientStatus on St Johns 2010-11-07 ignores repeated 23_01 from 2010-11-06`() {
        val stJohns = ZoneId.of("America/St_Johns")
        val day6 = LocalDate.of(2010, 11, 6)
        val day7 = LocalDate.of(2010, 11, 7)
        val day7First0000Ms = Instant.parse("2010-11-07T02:30:00Z").toEpochMilli()
        val day6Fallback2301Ms = Instant.parse("2010-11-07T02:31:00Z").toEpochMilli()
        val day7Second0000Ms = Instant.parse("2010-11-07T03:30:00Z").toEpochMilli()

        assertEquals(day6, Instant.ofEpochMilli(day6Fallback2301Ms).atZone(stJohns).toLocalDate())
        assertTrue(day6Fallback2301Ms > day7.atStartOfDay(stJohns).toInstant().toEpochMilli())

        val entries = listOf(
            appointment("prev-2301", "cli-prev", day6Fallback2301Ms),
            appointment("mix-prev-2301", "cli-today", day6Fallback2301Ms),
            appointment("mix-day7-0000", "cli-today", day7Second0000Ms),
        )

        for (nowMs in listOf(day7First0000Ms, day7Second0000Ms)) {
            val prevOnly = buildClientStatus("cli-prev", entries, nowMs, stJohns)
            assertEquals(EMPTY_CLIENT_STATUS, prevOnly)

            val todayClient = buildClientStatus("cli-today", entries, nowMs, stJohns)
            assertEquals("Hoje, 00:00", todayClient.text)
            assertTrue(todayClient.isToday)

            val batch = buildClientStatuses(entries, nowMs, stJohns)
            assertEquals(EMPTY_CLIENT_STATUS, batch["cli-prev"])
            assertEquals("Hoje, 00:00", batch["cli-today"]?.text)
            assertEquals(true, batch["cli-today"]?.isToday)
        }
    }

    @Test
    fun `summarizeClientStatus on St Johns 2010-11-06 treats repeated 23_01 as Hoje and day 7 as Amanha`() {
        val stJohns = ZoneId.of("America/St_Johns")
        val nowMs = LocalDateTime.of(2010, 11, 6, 22, 0).atZone(stJohns).toInstant().toEpochMilli()
        val day7First0000Ms = Instant.parse("2010-11-07T02:30:00Z").toEpochMilli()
        val day6Fallback2301Ms = Instant.parse("2010-11-07T02:31:00Z").toEpochMilli()
        val day7Second0000Ms = Instant.parse("2010-11-07T03:30:00Z").toEpochMilli()

        val entries = listOf(
            appointment("d6-2301", "cli-fallback", day6Fallback2301Ms),
            appointment("d7-0000", "cli-tomorrow", day7First0000Ms),
            appointment("mix-2301", "cli-both", day6Fallback2301Ms),
            appointment("mix-d7", "cli-both", day7Second0000Ms),
        )

        val fallbackOnly = buildClientStatus("cli-fallback", entries, nowMs, stJohns)
        assertEquals("Hoje, 23:01", fallbackOnly.text)
        assertTrue(fallbackOnly.isToday)

        val tomorrowOnly = buildClientStatus("cli-tomorrow", entries, nowMs, stJohns)
        assertEquals("Amanhã, 00:00", tomorrowOnly.text)
        assertFalse(tomorrowOnly.isToday)

        val both = buildClientStatus("cli-both", entries, nowMs, stJohns)
        assertEquals("Hoje, 23:01", both.text)
        assertTrue(both.isToday)

        val batch = buildClientStatuses(entries, nowMs, stJohns)
        assertEquals("Hoje, 23:01", batch["cli-fallback"]?.text)
        assertEquals(true, batch["cli-fallback"]?.isToday)
        assertEquals("Amanhã, 00:00", batch["cli-tomorrow"]?.text)
        assertEquals(false, batch["cli-tomorrow"]?.isToday)
        assertEquals("Hoje, 23:01", batch["cli-both"]?.text)
        assertEquals(true, batch["cli-both"]?.isToday)
    }

    @Test
    fun `summarizeClientStatus normal control preserves today upcoming past tomorrow weekday and Volta`() {
        val sp = ZoneId.of("America/Sao_Paulo")
        val today = LocalDate.of(2025, 12, 16)
        val nowMs = LocalDateTime.of(today, LocalTime.of(10, 0)).atZone(sp).toInstant().toEpochMilli()
        fun at(daysOffset: Long, hour: Int, minute: Int): Long =
            LocalDateTime.of(today.plusDays(daysOffset), LocalTime.of(hour, minute)).atZone(sp).toInstant().toEpochMilli()

        val entries = listOf(
            appointment("y1", "cli-yesterday", at(-1, 23, 30)),
            appointment("p1", "cli-today-past", at(0, 8, 30)),
            appointment("p2", "cli-today-past", at(1, 9, 0)),
            appointment("u1", "cli-today-up", at(0, 8, 30)),
            appointment("u2", "cli-today-up", at(0, 14, 15)),
            appointment("t1", "cli-tomorrow", at(1, 9, 0)),
            appointment("w1", "cli-weekday", at(3, 11, 0)),
            appointment("v1", "cli-volta", at(8, 11, 0)),
        )

        val batch = buildClientStatuses(entries, nowMs, sp)
        assertEquals(EMPTY_CLIENT_STATUS, batch["cli-yesterday"])
        assertEquals(EMPTY_CLIENT_STATUS, buildClientStatus("cli-yesterday", entries, nowMs, sp))
        assertEquals("Hoje, 08:30", batch["cli-today-past"]?.text)
        assertEquals(true, batch["cli-today-past"]?.isToday)
        assertEquals("Hoje, 14:15", batch["cli-today-up"]?.text)
        assertEquals(true, batch["cli-today-up"]?.isToday)
        assertEquals("Amanhã, 09:00", batch["cli-tomorrow"]?.text)
        assertEquals(false, batch["cli-tomorrow"]?.isToday)
        assertEquals("Sex, 19 dez", batch["cli-weekday"]?.text)
        assertEquals(false, batch["cli-weekday"]?.isToday)
        assertEquals("Volta 24 dez", batch["cli-volta"]?.text)
        assertEquals(false, batch["cli-volta"]?.isToday)
    }

    @Test
    fun `writeLastBackgroundFailureMs uses commit instead of apply for positive and cleared values`() {
        val recording = RecordingSharedPreferences(rawPrefs())
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, recording))

        store.writeLastBackgroundFailureMs(12_345L)
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_FAILURE_MS), recording.commits[0].puts)
        assertTrue(recording.commits[0].removes.isEmpty())
        assertEquals(12_345L, store.readLastBackgroundFailureMs())

        recording.clearRecords()
        store.writeLastBackgroundFailureMs(0L)
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertTrue(recording.commits[0].puts.isEmpty())
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_FAILURE_MS), recording.commits[0].removes)
        assertEquals(0L, store.readLastBackgroundFailureMs())
    }

    @Test
    fun `writeLastBackgroundDiagnostic uses commit instead of apply for value truncation and clear`() {
        val recording = RecordingSharedPreferences(rawPrefs())
        val store = SharedPrefsUpdateCheckStore(PrefsContextWrapper(app, recording))

        store.writeLastBackgroundDiagnostic("timeout")
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_DIAGNOSTIC), recording.commits[0].puts)
        assertTrue(recording.commits[0].removes.isEmpty())
        assertEquals("timeout", store.readLastBackgroundDiagnostic())

        recording.clearRecords()
        store.writeLastBackgroundDiagnostic("x".repeat(150))
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertEquals("x".repeat(120), store.readLastBackgroundDiagnostic())

        recording.clearRecords()
        store.writeLastBackgroundDiagnostic(null)
        assertEquals(1, recording.commits.size)
        assertTrue(recording.commits[0].viaCommit)
        assertTrue(recording.commits[0].puts.isEmpty())
        assertEquals(setOf(SharedPrefsUpdateCheckStore.KEY_LAST_BACKGROUND_DIAGNOSTIC), recording.commits[0].removes)
        assertNull(store.readLastBackgroundDiagnostic())
    }
}
