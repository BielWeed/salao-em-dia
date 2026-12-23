package com.barberflow.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MessageStorageTest {
    @Test fun `version eleven exports customization but restore never revives conversation choices`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        try {
            assertEquals(15, db.openHelper.writableDatabase.version)
            db.dao().saveClient(ClientEntity("customer", "Cliente teste", ""))
            db.openHelper.writableDatabase.execSQL("INSERT INTO message_templates (`key`,body) VALUES ('greeting','Olá!')")
            db.openHelper.writableDatabase.execSQL("INSERT INTO conversation_menus (conversationId,kind,itemsJson,createdAt) VALUES ('test-chat','SERVICES','[]',1)")
            val export = LocalDataTransfer(db).exportJson()
            val tables = JSONObject(export).getJSONObject("tables")
            assertEquals(1, tables.getJSONArray("message_templates").length())
            assertTrue(tables.has("conversation_menus"))
            assertEquals(0, tables.getJSONArray("conversation_menus").length())
            LocalDataTransfer(db).restoreJson(export)
            assertNotNull(db.dao().client("customer"))
            for (table in listOf("message_templates", "conversation_menus")) {
                db.openHelper.readableDatabase.query("SELECT count(*) FROM $table").use { cursor ->
                    assertTrue(cursor.moveToFirst()); assertEquals(0, cursor.getInt(0))
                }
            }
            assertTrue(db.dao().settingsValue()!!.paused)
        } finally { db.close() }
    }
}
