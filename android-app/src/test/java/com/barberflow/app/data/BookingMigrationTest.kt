package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BookingMigrationTest {
    @Test fun `v1 migration preserves appointments and supports catalog`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "migration-test.db"
        val start = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
        val minute = 60_000L
        context.deleteDatabase(name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE appointments (id TEXT NOT NULL PRIMARY KEY, clientId TEXT NOT NULL, professionalId TEXT NOT NULL, serviceId TEXT NOT NULL, startsAtEpochMs INTEGER NOT NULL, endsAtEpochMs INTEGER NOT NULL, status TEXT NOT NULL)")
                        db.execSQL("CREATE INDEX index_appointments_professionalId ON appointments(professionalId)")
                        db.execSQL("CREATE INDEX index_appointments_clientId ON appointments(clientId)")
                        db.execSQL("CREATE TABLE inbound_events (eventKey TEXT NOT NULL PRIMARY KEY, receivedAt INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE outbox (id TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, body TEXT NOT NULL, deduplicationKey TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL)")
                        db.execSQL("CREATE UNIQUE INDEX index_outbox_deduplicationKey ON outbox(deduplicationKey)")
                        db.execSQL("CREATE TABLE bot_settings (singleton INTEGER NOT NULL PRIMARY KEY, paused INTEGER NOT NULL, timezone TEXT NOT NULL)")
                        db.execSQL("INSERT INTO appointments VALUES ('legacy','client','barber','cut',?,?, 'CONFIRMED')", arrayOf(start, start + 30 * minute))
                        db.execSQL("INSERT INTO appointments VALUES ('legacy-long','client','barber','cut',?,?, 'CONFIRMED')", arrayOf(start + 60 * minute, start + 105 * minute))
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19).build()
        try {
            assertEquals("legacy", db.dao().appointment("legacy")?.id)
            val service = requireNotNull(db.dao().service("cut"))
            val client = requireNotNull(db.dao().client("client"))
            val professional = requireNotNull(db.dao().professional("barber"))
            assertTrue(service.name.contains("importado", ignoreCase = true))
            assertTrue(client.name.contains("importado", ignoreCase = true))
            assertTrue(professional.name.contains("importado", ignoreCase = true))
            assertEquals("", client.phone)
            assertEquals(0L, service.priceCents)
            assertEquals(45, service.durationMinutes)
            assertEquals(30 * minute, db.dao().appointment("legacy")!!.let { it.endsAtEpochMs - it.startsAtEpochMs })
            assertEquals(45 * minute, db.dao().appointment("legacy-long")!!.let { it.endsAtEpochMs - it.startsAtEpochMs })
            assertTrue(db.dao().workingHours().first().isEmpty())
            val store = BookingStore(db)
            assertFalse(store.reschedule("legacy", start + 180 * minute, start + 210 * minute, "before-config"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
            assertTrue(store.reschedule("legacy", start + 180 * minute, start + 210 * minute, "legacy-reschedule"))
            assertTrue(store.reschedule("legacy-long", start + 240 * minute, start + 285 * minute, "legacy-long-reschedule"))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            assertEquals(1990L, db.dao().service("cut")?.priceCents)
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
