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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ClientIdAndPriceFrozenMigrationTest {
    @Test
    fun `v15 migration adds nullable audit clientId and default zero priceFrozen without altering existing rows`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "client-id-price-frozen-16.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/15.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val startMs = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
        val durationMs = 30 * 60_000L

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(15) {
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
                        db.execSQL("INSERT INTO clients VALUES ('c2','Carlos Teste','11900000002',NULL,1)")
                        db.execSQL("INSERT INTO professionals VALUES ('p1','Rafael Teste',1)")
                        db.execSQL("INSERT INTO services VALUES ('s-cut','Corte',30,3500,1)")
                        db.execSQL("INSERT INTO services VALUES ('s-free','Avaliação',30,0,1)")
                        db.execSQL("INSERT INTO professional_services VALUES ('p1','s-cut')")
                        db.execSQL("INSERT INTO professional_services VALUES ('p1','s-free')")
                        db.execSQL("INSERT INTO working_hours VALUES ('wh-wed','p1',3,540,1080)")
                        db.execSQL("INSERT INTO bot_settings VALUES (1,1,'   ')")
                        db.execSQL(
                            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents) VALUES (?,?,?,?,?,?,?,?)",
                            arrayOf("a-priced", "c1", "p1", "s-cut", startMs, startMs + durationMs, "CONFIRMED", 3500L),
                        )
                        db.execSQL(
                            "INSERT INTO appointments(id,clientId,professionalId,serviceId,startsAtEpochMs,endsAtEpochMs,status,priceCents) VALUES (?,?,?,?,?,?,?,?)",
                            arrayOf("a-legacy-zero", "c1", "p1", "s-free", startMs + durationMs, startMs + 2 * durationMs, "CONFIRMED", 0L),
                        )
                        db.execSQL(
                            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt) VALUES (?,?,?,?)",
                            arrayOf("ev-book", "BOOKED", "a-priced", 1_000L),
                        )
                        db.execSQL(
                            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt) VALUES (?,?,?,?)",
                            arrayOf("ev-resched", "RESCHEDULED", "a-priced", 2_000L),
                        )
                        db.execSQL(
                            "INSERT INTO local_audit_events(id,kind,appointmentId,occurredAt) VALUES (?,?,?,?)",
                            arrayOf("ev-cancel", "CANCELLED", null, 3_000L),
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            assertEquals(19, db.openHelper.readableDatabase.version)

            val priced = requireNotNull(db.dao().appointment("a-priced"))
            assertEquals(
                AppointmentEntity("a-priced", "c1", "p1", "s-cut", startMs, startMs + durationMs, "CONFIRMED", priceCents = 3500L, priceFrozen = false),
                priced,
            )
            val legacyZero = requireNotNull(db.dao().appointment("a-legacy-zero"))
            assertEquals(
                AppointmentEntity("a-legacy-zero", "c1", "p1", "s-free", startMs + durationMs, startMs + 2 * durationMs, "CONFIRMED", priceCents = 0L, priceFrozen = false),
                legacyZero,
            )

            val oldEvents = db.dao().auditEvents().first().associateBy { it.id }
            assertEquals(3, oldEvents.size)
            assertEquals(AuditEventEntity("ev-book", "BOOKED", "a-priced", 1_000L, clientId = null), oldEvents["ev-book"])
            assertEquals(AuditEventEntity("ev-resched", "RESCHEDULED", "a-priced", 2_000L, clientId = null), oldEvents["ev-resched"])
            assertEquals(AuditEventEntity("ev-cancel", "CANCELLED", null, 3_000L, clientId = null), oldEvents["ev-cancel"])

            // Após migração, o preço > 0 legado segue protegido e o 0 legado segue o preço atual do serviço.
            db.dao().saveService(ServiceEntity("s-cut", "Corte", 30, 5000L))
            db.dao().saveService(ServiceEntity("s-free", "Avaliação", 30, 4000L))
            assertEquals(3500L, effectivePriceCents(priced, db.dao().service("s-cut")))
            assertEquals(4000L, effectivePriceCents(legacyZero, db.dao().service("s-free")))

            // Novo agendamento R$ 0 (com timezone em branco caindo em America/Sao_Paulo) nasce congelado.
            db.dao().saveService(ServiceEntity("s-free", "Avaliação", 30, 0L))
            val store = BookingStore(db) { 10_000L }
            val freeStart = startMs + 2 * durationMs
            assertTrue(
                store.reserve(
                    AppointmentEntity("a-new-free", "c1", "p1", "s-free", freeStart, freeStart + durationMs, "CONFIRMED"),
                ),
            )
            db.dao().saveService(ServiceEntity("s-free", "Avaliação", 30, 5000L))
            val newFree = requireNotNull(db.dao().appointment("a-new-free"))
            assertEquals(0L, newFree.priceCents)
            assertTrue(newFree.priceFrozen)
            assertEquals(0L, effectivePriceCents(newFree, db.dao().service("s-free")))

            // Troca de cliente ida e volta grava CLIENT_CHANGED distintos sem colisão e preserva BOOKED com o cliente original.
            assertTrue(store.changeClient("a-new-free", "c2").changed)
            assertTrue(store.changeClient("a-new-free", "c1").changed)
            assertTrue(store.cancel("a-new-free"))
            val newEvents = db.dao().auditEvents().first().filter { it.appointmentId == "a-new-free" }
            assertEquals("c1", newEvents.single { it.kind == "BOOKED" }.clientId)
            val changed = newEvents.filter { it.kind == "CLIENT_CHANGED" }
            assertEquals(2, changed.size)
            assertNotEquals(changed[0].id, changed[1].id)
            assertEquals(setOf("c2", "c1"), changed.map { it.clientId }.toSet())
            assertEquals("c1", newEvents.single { it.kind == "CANCELLED" }.clientId)

            // Falha ao gravar auditoria desfaz changeClient na mesma transação.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER reject_audit_cc BEFORE INSERT ON local_audit_events BEGIN SELECT RAISE(ABORT, 'audit failure'); END",
            )
            try {
                store.changeClient("a-priced", "c2")
                fail("Expected rollback when audit insert fails")
            } catch (_: android.database.sqlite.SQLiteException) {
                // esperado
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_audit_cc")
            }
            assertEquals("c1", db.dao().appointment("a-priced")?.clientId)
            assertNull(db.dao().auditEvents().first().find { it.id == "ev-book" }?.clientId)
            assertFalse(requireNotNull(db.dao().appointment("a-priced")).priceFrozen)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
