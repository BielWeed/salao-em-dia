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
class ProfessionalServicesMigrationTest {
    @Test fun `v11 migration creates professional_services with all existing pairs and cascades deletes`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "ps-migration.db"
        context.deleteDatabase(name)
        val path = "schemas/com.barberflow.app.data.AppDatabase/11.json"
        val schema = JSONObject(listOf(File(path), File("android-app/$path")).first { it.isFile }.readText()).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(11) {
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
                        db.execSQL("INSERT INTO professionals VALUES ('p1','Ana',1)")
                        db.execSQL("INSERT INTO professionals VALUES ('p2','Bia',1)")
                        db.execSQL("INSERT INTO services VALUES ('s1','Manicure',45,4500,1)")
                        db.execSQL("INSERT INTO services VALUES ('s2','Coloração',90,15000,1)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18, AppDatabase.MIGRATION_18_19)
            .build()
        try {
            assertEquals(19, db.openHelper.readableDatabase.version)
            val links = db.dao().allProfessionalServices().toSet()
            assertEquals(
                setOf(
                    ProfessionalServiceEntity("p1", "s1"),
                    ProfessionalServiceEntity("p1", "s2"),
                    ProfessionalServiceEntity("p2", "s1"),
                    ProfessionalServiceEntity("p2", "s2"),
                ),
                links,
            )

            // Desativar serviço não apaga vínculos.
            db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4500, active = false))
            assertEquals(4, db.dao().allProfessionalServices().size)

            // Excluir profissional ou serviço limpa os vínculos via ON DELETE CASCADE.
            db.dao().deleteProfessional("p2")
            assertEquals(
                setOf(
                    ProfessionalServiceEntity("p1", "s1"),
                    ProfessionalServiceEntity("p1", "s2"),
                ),
                db.dao().allProfessionalServices().toSet(),
            )
            db.dao().deleteService("s2")
            assertEquals(
                setOf(ProfessionalServiceEntity("p1", "s1")),
                db.dao().allProfessionalServices().toSet(),
            )
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
