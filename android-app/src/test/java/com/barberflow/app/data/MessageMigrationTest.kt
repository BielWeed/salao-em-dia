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
class MessageMigrationTest {
    @Test fun `installed version eight keeps agenda consent and pending replies during upgrade`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "message-migration.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/8.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(8) {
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
                    db.execSQL("INSERT INTO conversation_preferences VALUES (1,5,'Olá da minha barbearia','Confira a resposta',1)")
                    db.execSQL("INSERT INTO conversation_sessions VALUES ('chat','client','REVIEW','cut','barber','2026-09-17','10:00',0,1000,'kept-key','BOOK',NULL)")
                    db.execSQL("INSERT INTO outbox VALUES ('reply','chat','Texto já confirmado','reply','PENDING',0,1234)")
                    db.execSQL("INSERT INTO bot_settings VALUES (1,1,'America/Sao_Paulo')")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build())
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10, AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19).build()
        try {
            assertEquals(1000L, db.dao().appointment("kept")!!.startsAtEpochMs)
            assertEquals("Olá da minha barbearia", db.dao().conversationPreferences()!!.greeting)
            assertTrue(db.dao().conversationPreferences()!!.metricsConsent)
            assertEquals("kept-key", db.dao().conversation("chat")!!.bookingKey)
            assertEquals("Texto já confirmado", db.dao().outboxMessage("reply")!!.body)
            assertEquals(1234L, db.dao().outboxMessage("reply")!!.nextAttemptAt)
            assertTrue(db.dao().settingsValue()!!.paused)
            assertNull(db.menus().get("chat"))
            assertTrue(db.templates().observe().first().isEmpty())
        } finally { db.close(); context.deleteDatabase(name) }
    }
}
