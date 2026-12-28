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
class AutoAttendMigrationTest {
    @Test fun `v10 migration unpauses unlinked bindings preserves linked pause states and keeps clients confirmed`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "auto-attend-migration.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/10.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val unlinkedChat = "wa:" + "1".repeat(64)
        val linkedPausedChat = "wa:" + "2".repeat(64)
        val linkedActiveChat = "wa:" + "3".repeat(64)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        db.execSQL("INSERT INTO clients VALUES ('c1','Maria','11999990001')")
                        db.execSQL("INSERT INTO clients VALUES ('c2','Carlos','11999990002')")
                        db.execSQL("INSERT INTO messaging_bindings VALUES ('$unlinkedChat','Contato Novo',NULL,1,1000,0,0)")
                        db.execSQL("INSERT INTO messaging_bindings VALUES ('$linkedPausedChat','Maria','c1',1,2000,500,600)")
                        db.execSQL("INSERT INTO messaging_bindings VALUES ('$linkedActiveChat','Carlos','c2',0,3000,700,800)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            assertEquals(19, db.openHelper.readableDatabase.version)

            val unlinked = requireNotNull(db.dao().messagingBinding(unlinkedChat))
            assertNull(unlinked.clientId)
            assertFalse("Conversa sem cliente deve ser liberada pela migração 10->11", unlinked.paused)
            assertFalse(unlinked.blocked)
            assertEquals(0, unlinked.invalidStreak)

            val linkedPaused = requireNotNull(db.dao().messagingBinding(linkedPausedChat))
            assertEquals("c1", linkedPaused.clientId)
            assertTrue("Vínculo existente pausado deve continuar pausado", linkedPaused.paused)
            assertFalse(linkedPaused.blocked)
            assertEquals(0, linkedPaused.invalidStreak)
            assertEquals(500L, linkedPaused.automationSince)
            assertEquals(600L, linkedPaused.lastProcessedAt)

            val linkedActive = requireNotNull(db.dao().messagingBinding(linkedActiveChat))
            assertEquals("c2", linkedActive.clientId)
            assertFalse("Vínculo existente ativo deve continuar ativo", linkedActive.paused)
            assertFalse(linkedActive.blocked)
            assertEquals(0, linkedActive.invalidStreak)

            val c1 = requireNotNull(db.dao().client("c1"))
            assertEquals("Maria", c1.name)
            assertEquals("11999990001", c1.phone)
            assertNull(c1.source)
            assertTrue("Cliente existente deve manter nameConfirmed=true", c1.nameConfirmed)

            val c2 = requireNotNull(db.dao().client("c2"))
            assertEquals("Carlos", c2.name)
            assertNull(c2.source)
            assertTrue(c2.nameConfirmed)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
