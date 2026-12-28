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
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AppointmentPriceAndReminderMigrationTest {
    @Test
    fun `v13 migration backfills appointment priceCents from service and reminder original start time while preserving data`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "apr14.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/13.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val startPriced = 1_790_000_000_000L
        val endPriced = startPriced + 30 * 60_000L
        val startZero = 1_790_010_000_000L
        val endZero = startZero + 15 * 60_000L
        val startMissingService = 1_790_020_000_000L
        val endMissingService = startMissingService + 30 * 60_000L
        val duePending = startPriced - 60 * 60_000L
        val dueDone = startZero - 60 * 60_000L

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(13) {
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
                        db.execSQL("INSERT INTO clients VALUES ('c1','Maria Teste','11900000001',NULL,1)")
                        db.execSQL("INSERT INTO professionals VALUES ('p1','Rafael Teste',1)")
                        db.execSQL("INSERT INTO services VALUES ('s-cut','Corte',30,3500,1)")
                        db.execSQL("INSERT INTO services VALUES ('s-zero','Avaliação',15,0,1)")
                        db.execSQL(
                            "INSERT INTO appointments VALUES ('a-priced','c1','p1','s-cut',?,?,'CONFIRMED')",
                            arrayOf(startPriced, endPriced),
                        )
                        db.execSQL(
                            "INSERT INTO appointments VALUES ('a-zero','c1','p1','s-zero',?,?,'CONFIRMED')",
                            arrayOf(startZero, endZero),
                        )
                        db.execSQL(
                            "INSERT INTO appointments VALUES ('a-missing-svc','c1','p1','s-inexistente',?,?,'CANCELLED')",
                            arrayOf(startMissingService, endMissingService),
                        )
                        db.execSQL(
                            "INSERT INTO reminders VALUES ('r-pending','a-priced',?,'PENDING','req-pending')",
                            arrayOf(duePending),
                        )
                        db.execSQL(
                            "INSERT INTO reminders VALUES ('r-done','a-zero',?,'DONE','req-done')",
                            arrayOf(dueDone),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            assertEquals(19, db.openHelper.readableDatabase.version)

            val priced = requireNotNull(db.dao().appointment("a-priced"))
            assertEquals(
                AppointmentEntity("a-priced", "c1", "p1", "s-cut", startPriced, endPriced, "CONFIRMED", priceCents = 3500L),
                priced,
            )

            val zeroPrice = requireNotNull(db.dao().appointment("a-zero"))
            assertEquals(0L, zeroPrice.priceCents)
            assertEquals(startZero, zeroPrice.startsAtEpochMs)

            val missingService = requireNotNull(db.dao().appointment("a-missing-svc"))
            assertEquals(
                AppointmentEntity("a-missing-svc", "c1", "p1", "s-inexistente", startMissingService, endMissingService, "CANCELLED", priceCents = 0L),
                missingService,
            )

            val pendingReminder = requireNotNull(db.dao().reminder("r-pending"))
            assertEquals(
                ReminderEntity("r-pending", "a-priced", duePending, "PENDING", "req-pending", appointmentStartsAtEpochMs = startPriced),
                pendingReminder,
            )

            val doneReminder = requireNotNull(db.dao().reminder("r-done"))
            assertEquals(
                ReminderEntity("r-done", "a-zero", dueDone, "DONE", "req-done", appointmentStartsAtEpochMs = startZero),
                doneReminder,
            )

            assertNotNull(db.dao().client("c1"))
            assertNotNull(db.dao().professional("p1"))
            assertEquals(3500L, db.dao().service("s-cut")?.priceCents)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
