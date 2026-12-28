package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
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
class LocalSettingsMigrationTest {
    @Test fun `v6 migration preserves runtime evidence and defaults metrics off`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "local-settings-migration.db"
        context.deleteDatabase(name)
        val relative = "schemas/com.barberflow.app.data.AppDatabase/6.json"
        val fixture = listOf(File(relative), File("android-app/$relative")).first { it.isFile }
        val schema = JSONObject(fixture.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    val entities = schema.getJSONArray("entities")
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        val table = entity.getString("tableName")
                        db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                        val indices = entity.getJSONArray("indices")
                        for (j in 0 until indices.length()) db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                    db.execSQL("INSERT INTO clients VALUES ('kept','Cliente','')")
                    db.execSQL("INSERT INTO outbox(id,conversationId,body,deduplicationKey,state,attempts,nextAttemptAt) VALUES ('e','c','message','d','UNCERTAIN',1,0)")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19).build()
        try {
            assertNotNull(db.dao().client("kept"))
            assertEquals("UNCERTAIN", db.dao().outboxMessage("e")!!.state)
            assertEquals(ConversationPreferencesEntity(), db.dao().conversationPreferences() ?: ConversationPreferencesEntity())
            assertNull(db.dao().conversationMetrics("operational"))
            LocalConversationSettings(db).save(1, "Oi", "Erro")
            assertEquals(1, db.dao().conversationPreferences()!!.timeoutMinutes)
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
