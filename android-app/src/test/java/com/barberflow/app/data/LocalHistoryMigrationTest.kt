package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalHistoryMigrationTest {
    @Test fun `v7 migration preserves agenda settings and counters without inventing historical audit`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "local-history-migration.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/7.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    val entities = schema.getJSONArray("entities")
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        val table = entity.getString("tableName")
                        db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                        val indices = entity.getJSONArray("indices")
                        for (j in 0 until indices.length()) db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                    db.execSQL("INSERT INTO appointments VALUES ('kept','client','barber','cut',1000,2000,'CONFIRMED')")
                    db.execSQL("INSERT INTO conversation_preferences VALUES (1,5,'Oi','Erro',1)")
                    db.execSQL("INSERT INTO conversation_metrics VALUES ('operational',5,3,1,1)")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19).build()
        try {
            assertEquals(1000L, db.dao().appointment("kept")!!.startsAtEpochMs)
            assertEquals(5, db.dao().conversationPreferences()!!.timeoutMinutes)
            assertEquals(3L, db.dao().conversationMetrics("operational")!!.completed)
            assertTrue(db.dao().reminders().first().isEmpty())
            assertTrue(db.dao().auditEvents().first().isEmpty())
            assertNotNull(ReminderStore(db).create("kept", 900, "key", 1))
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
