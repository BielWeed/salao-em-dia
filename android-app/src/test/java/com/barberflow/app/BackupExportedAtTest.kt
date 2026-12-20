package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/** Data de exportacao fora da faixa do relogio e arquivo corrompido: nunca escapa do contrato de validacao. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackupExportedAtTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    private suspend fun backupWithExportedAt(db: AppDatabase, exportedAt: String): String {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Profissional", false))
        db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        db.dao().saveSettings(BotSettingsEntity())
        return JSONObject(LocalDataTransfer(db, context = context).exportJson()).put("exportedAt", exportedAt).toString()
    }

    @Test fun `exportedAt beyond the epoch millisecond range is a corrupted file not a crash`() = withDatabase { db ->
        val json = backupWithExportedAt(db, "+300000000-01-01T00:00:00Z")
        val failure = runCatching { LocalDataTransfer(db, context = context).restoreJson(json) }.exceptionOrNull()
        assertTrue("devia ser BackupValidationException, veio $failure", failure is BackupValidationException)
        assertEquals(BackupValidationError.CORRUPTED_DATA, (failure as BackupValidationException).error)
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
    }

    @Test fun `the same value is also refused by the streaming validation used when picking a file`() = withDatabase { db ->
        val json = backupWithExportedAt(db, "-300000000-01-01T00:00:00Z")
        val failure = runCatching {
            LocalDataTransfer(db, context = context).validateBackupStream(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
        }.exceptionOrNull()
        assertTrue("devia ser BackupValidationException, veio $failure", failure is BackupValidationException)
        assertEquals(BackupValidationError.CORRUPTED_DATA, (failure as BackupValidationException).error)
    }

    @Test fun `a normal exportedAt still restores`() = withDatabase { db ->
        val json = backupWithExportedAt(db, "2026-12-20T12:00:00Z")
        LocalDataTransfer(db, context = context).restoreJson(json)
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
    }
}
