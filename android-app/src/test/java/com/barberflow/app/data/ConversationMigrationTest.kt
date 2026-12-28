package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationMigrationTest {
    @Test fun `v3 sessions migrate as bookings without losing key or outbox`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "conversation-migration.db"
        context.deleteDatabase(name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE appointments (id TEXT NOT NULL PRIMARY KEY, clientId TEXT NOT NULL, professionalId TEXT NOT NULL, serviceId TEXT NOT NULL, startsAtEpochMs INTEGER NOT NULL, endsAtEpochMs INTEGER NOT NULL, status TEXT NOT NULL)")
                        db.execSQL("CREATE INDEX index_appointments_professionalId ON appointments(professionalId)")
                        db.execSQL("CREATE INDEX index_appointments_clientId ON appointments(clientId)")
                        db.execSQL("CREATE TABLE inbound_events (eventKey TEXT NOT NULL PRIMARY KEY, receivedAt INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE outbox (id TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, body TEXT NOT NULL, deduplicationKey TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL)")
                        db.execSQL("CREATE UNIQUE INDEX index_outbox_deduplicationKey ON outbox(deduplicationKey)")
                        db.execSQL("CREATE TABLE bot_settings (singleton INTEGER NOT NULL PRIMARY KEY, paused INTEGER NOT NULL, timezone TEXT NOT NULL)")
                        AppDatabase.MIGRATION_1_2.migrate(db)
                        AppDatabase.MIGRATION_2_3.migrate(db)
                        db.execSQL("INSERT INTO conversation_sessions VALUES ('chat','client','REVIEW','cut','barber','2026-09-16','10:00',0,1000,'existing-key')")
                        db.execSQL("INSERT INTO outbox VALUES ('reply','chat','Revise os dados','reply','PENDING',0)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19).build()
        try {
            val session = requireNotNull(db.dao().conversation("chat"))
            assertEquals("BOOK", session.mode)
            assertNull(session.targetAppointmentId)
            assertEquals("REVIEW", session.step)
            assertEquals("existing-key", session.bookingKey)
            assertEquals("PENDING", db.dao().outboxMessage("reply")!!.state)
            assertEquals("Revise os dados", db.dao().outboxMessage("reply")!!.body)
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
