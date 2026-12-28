package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PauseAutoResumeMigrationTest {
    @Test
    fun `v14 migration initializes pausedAt near now for paused unblocked rows and keeps zero for unpaused and blocked`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "pause-auto-resume-15.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/14.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val pausedChat = "wa:" + "1".repeat(64)
        val unpausedChat = "wa:" + "2".repeat(64)
        val blockedChat = "wa:" + "3".repeat(64)
        val pausedUnlinkedChat = "wa:" + "4".repeat(64)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(14) {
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
                        db.execSQL("INSERT INTO clients VALUES ('c1','Maria','11900000001',NULL,1)")
                        db.execSQL("INSERT INTO clients VALUES ('c2','Carlos','11900000002',NULL,1)")
                        db.execSQL("INSERT INTO clients VALUES ('c3','Bloqueado','11900000003',NULL,1)")
                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(pausedChat, "Maria", "c1", 1, 1000L, 500L, 900L, 0, 2),
                        )
                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(unpausedChat, "Carlos", "c2", 0, 2000L, 600L, 1900L, 0, 0),
                        )
                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(blockedChat, "Bloqueado", "c3", 1, 3000L, 700L, 2900L, 1, 0),
                        )
                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(pausedUnlinkedChat, "Sem Cliente", null, 1, 4000L, 800L, 3900L, 0, 3),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()

        val before = System.currentTimeMillis()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            assertEquals(19, db.openHelper.readableDatabase.version)
            val after = System.currentTimeMillis()
            val expectedRange = (before - 1_000L)..(after + 1_000L)

            val paused = requireNotNull(db.dao().messagingBinding(pausedChat))
            assertTrue("pausa existente deve receber janela de 1h a partir do update; veio ${paused.pausedAt}", paused.pausedAt in expectedRange)
            assertEquals("Maria", paused.displayLabel)
            assertEquals("c1", paused.clientId)
            assertTrue(paused.paused)
            assertFalse(paused.blocked)
            assertEquals(1000L, paused.lastSeenAt)
            assertEquals(500L, paused.automationSince)
            assertEquals(900L, paused.lastProcessedAt)
            assertEquals(2, paused.invalidStreak)

            val pausedUnlinked = requireNotNull(db.dao().messagingBinding(pausedUnlinkedChat))
            assertTrue(pausedUnlinked.pausedAt in expectedRange)
            assertEquals("Sem Cliente", pausedUnlinked.displayLabel)
            assertNull(pausedUnlinked.clientId)
            assertTrue(pausedUnlinked.paused)
            assertFalse(pausedUnlinked.blocked)
            assertEquals(4000L, pausedUnlinked.lastSeenAt)
            assertEquals(800L, pausedUnlinked.automationSince)
            assertEquals(3900L, pausedUnlinked.lastProcessedAt)
            assertEquals(3, pausedUnlinked.invalidStreak)

            val unpaused = requireNotNull(db.dao().messagingBinding(unpausedChat))
            assertEquals(0L, unpaused.pausedAt)
            assertEquals("Carlos", unpaused.displayLabel)
            assertEquals("c2", unpaused.clientId)
            assertFalse(unpaused.paused)
            assertFalse(unpaused.blocked)
            assertEquals(2000L, unpaused.lastSeenAt)
            assertEquals(600L, unpaused.automationSince)
            assertEquals(1900L, unpaused.lastProcessedAt)
            assertEquals(0, unpaused.invalidStreak)

            val blocked = requireNotNull(db.dao().messagingBinding(blockedChat))
            assertEquals(0L, blocked.pausedAt)
            assertEquals("Bloqueado", blocked.displayLabel)
            assertEquals("c3", blocked.clientId)
            assertTrue(blocked.paused)
            assertTrue(blocked.blocked)
            assertEquals(3000L, blocked.lastSeenAt)
            assertEquals(700L, blocked.automationSince)
            assertEquals(2900L, blocked.lastProcessedAt)
            assertEquals(0, blocked.invalidStreak)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `v14 migration keeps pausedAt zero for HUMAN limit pause while stamping normal and owner-answered pauses`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "pause-auto-resume-15-human.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/14.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val humanLimitChat = "wa:" + "a".repeat(64)
        val humanAnsweredChat = "wa:" + "b".repeat(64)
        val serviceLimitChat = "wa:" + "c".repeat(64)
        val commonPausedChat = "wa:" + "d".repeat(64)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(14) {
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
                        db.execSQL("INSERT INTO clients VALUES ('c1','Ana','11900000001',NULL,1)")
                        db.execSQL("INSERT INTO clients VALUES ('c2','Bruno','11900000002',NULL,1)")
                        db.execSQL("INSERT INTO clients VALUES ('c3','Carla','11900000003',NULL,1)")
                        db.execSQL("INSERT INTO clients VALUES ('c4','Diego','11900000004',NULL,1)")

                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(humanLimitChat, "Ana", "c1", 1, 1000L, 500L, 900L, 0, 3),
                        )
                        db.execSQL(
                            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf(humanLimitChat, "c1", "HUMAN", null, null, null, null, 0, 1000L, "bk-human-limit", "BOOK", null),
                        )

                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(humanAnsweredChat, "Bruno", "c2", 1, 2000L, 600L, 1900L, 0, 0),
                        )
                        db.execSQL(
                            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf(humanAnsweredChat, "c2", "HUMAN", null, null, null, null, 0, 2000L, "bk-human-ans", "BOOK", null),
                        )

                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(serviceLimitChat, "Carla", "c3", 1, 3000L, 700L, 2900L, 0, 3),
                        )
                        db.execSQL(
                            "INSERT INTO conversation_sessions(conversationId,clientId,step,service,professional,date,time,paused,updatedAt,bookingKey,mode,targetAppointmentId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf(serviceLimitChat, "c3", "SERVICE", null, null, null, null, 0, 3000L, "bk-svc-limit", "BOOK", null),
                        )

                        db.execSQL(
                            "INSERT INTO messaging_bindings(conversationId,displayLabel,clientId,paused,lastSeenAt,automationSince,lastProcessedAt,blocked,invalidStreak) VALUES (?,?,?,?,?,?,?,?,?)",
                            arrayOf(commonPausedChat, "Diego", "c4", 1, 4000L, 800L, 3900L, 0, 0),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()

        val before = System.currentTimeMillis()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            assertEquals(19, db.openHelper.readableDatabase.version)
            val after = System.currentTimeMillis()
            val expectedRange = (before - 1_000L)..(after + 1_000L)

            val humanLimit = requireNotNull(db.dao().messagingBinding(humanLimitChat))
            assertEquals("pedido HUMAN com streak >= 3 deve permanecer permanente (pausedAt = 0)", 0L, humanLimit.pausedAt)
            assertTrue(humanLimit.paused)
            assertEquals(3, humanLimit.invalidStreak)

            val humanAnswered = requireNotNull(db.dao().messagingBinding(humanAnsweredChat))
            assertTrue("pedido HUMAN já respondido pelo dono (streak < 3) recebe janela de 1 h; veio ${humanAnswered.pausedAt}", humanAnswered.pausedAt in expectedRange)
            assertTrue(humanAnswered.paused)
            assertEquals(0, humanAnswered.invalidStreak)

            val serviceLimit = requireNotNull(db.dao().messagingBinding(serviceLimitChat))
            assertTrue("limite fora de HUMAN continua carimbado; veio ${serviceLimit.pausedAt}", serviceLimit.pausedAt in expectedRange)
            assertTrue(serviceLimit.paused)
            assertEquals(3, serviceLimit.invalidStreak)

            val commonPaused = requireNotNull(db.dao().messagingBinding(commonPausedChat))
            assertTrue("pausa comum continua carimbada; veio ${commonPaused.pausedAt}", commonPaused.pausedAt in expectedRange)
            assertTrue(commonPaused.paused)
            assertEquals(0, commonPaused.invalidStreak)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
