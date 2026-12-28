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
class ConversationPresetMigrationTest {
    @Test fun `installed version nine gains preset columns with factory defaults and keeps preferences`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "preset-migration.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/9.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    val entities = schema.getJSONArray("entities")
                    for (i in 0 until entities.length()) {
                        val entity = entities.getJSONObject(i)
                        val table = entity.getString("tableName")
                        db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                        val indices = entity.getJSONArray("indices")
                        for (j in 0 until indices.length()) db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                    db.execSQL("INSERT INTO conversation_preferences VALUES (1,25,'Olá da v9','Confira a v9',1)")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19).build()
        try {
            val preferences = db.dao().conversationPreferences()!!
            assertEquals(25, preferences.timeoutMinutes)
            assertEquals("Olá da v9", preferences.greeting)
            assertEquals("Confira a v9", preferences.invalidInput)
            assertTrue(preferences.metricsConsent)
            assertFalse(preferences.menusOnly)
            assertEquals("PADRAO", preferences.stylePresetId)
            assertTrue(preferences.styleEmojis)
            assertFalse(preferences.styleFormal)
            assertFalse(preferences.styleConcise)
            assertEquals("NENHUMA", preferences.frameStyle)
            assertEquals("", preferences.frameTitle)
            assertEquals(preferences, ConversationPreferencesEntity(timeoutMinutes = 25, greeting = "Olá da v9",
                invalidInput = "Confira a v9", metricsConsent = true))
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
