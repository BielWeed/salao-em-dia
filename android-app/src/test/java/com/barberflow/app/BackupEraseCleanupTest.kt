package com.barberflow.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import com.barberflow.app.messaging.AlertSignal
import com.barberflow.app.messaging.MessagingSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * Apagar tudo: o banco já foi apagado quando a limpeza do aparelho (preferência de encaixe, robô) falha. Isso nunca pode
 * subir como "Seus dados anteriores foram preservados" nem deixar o robô ligado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackupEraseCleanupTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    private suspend fun seed(db: AppDatabase) {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Profissional", false))
        db.dao().saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        db.dao().saveSettings(BotSettingsEntity())
    }

    private fun freshMessaging(operational: Boolean = true, paused: Boolean = false): MessagingSettings {
        val messaging = MessagingSettings(context)
        messaging.clearLocalData()
        messaging.operationalEnabled = operational
        messaging.paused = paused
        return messaging
    }

    private fun agendaPrefsContext(prefsFor: (SharedPreferences) -> SharedPreferences): Context =
        object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                return if (name == "barber_flow_agenda") prefsFor(real) else real
            }
        }

    private class CommitFailsPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = FailingEditor(real.edit())
    }

    private class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor by real {
        override fun clear(): SharedPreferences.Editor { real.clear(); return this }
        override fun commit(): Boolean = false
    }

    private suspend fun eraseEverything(db: AppDatabase, messaging: MessagingSettings, target: Context): RestoreCompletion {
        val pause = MaintenancePause(messaging)
        return eraseAllLocalData(
            pauseBeforeWrite = pause::pause,
            undoPauseOnFailure = pause::undo,
            erase = { LocalDataTransfer(db).erase(target) },
            clearPreferences = { messaging.clearLocalData() },
        )
    }

    @Test fun `erase whose agenda preference throws still stops the robot and reports cleanup pending`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            val broken = agendaPrefsContext { throw RuntimeException("armazenamento indisponível") }
            val result = eraseEverything(db, messaging, broken)
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
            assertNull("o banco já foi apagado", db.dao().client("client"))
            assertFalse("a limpeza do robô tem de rodar mesmo assim", messaging.operationalEnabled)
            assertTrue(messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `erase whose agenda preference commit returns false reports cleanup pending`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            val result = eraseEverything(db, messaging, agendaPrefsContext { CommitFailsPrefs(it) })
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
            assertNull(db.dao().client("client"))
            assertFalse(messaging.operationalEnabled)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `erase whose robot cleanup runs out of memory reports cleanup pending instead of crashing`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            val result = eraseAllLocalData(
                pauseBeforeWrite = { messaging.paused = true },
                erase = { LocalDataTransfer(db).erase(context) },
                clearPreferences = { throw OutOfMemoryError("oom") },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
            assertNull(db.dao().client("client"))
        } finally { messaging.clearLocalData() }
    }

    @Test fun `plain erase still completes`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            assertEquals(RestoreCompletion.COMPLETE, eraseEverything(db, messaging, context))
            assertNull(db.dao().client("client"))
            assertFalse(messaging.operationalEnabled)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `erase runs afterErase outside maintenance lock, ignores its failure, and skips it when erase fails`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            var afterEraseCalls = 0
            val failedErase = runCatching {
                eraseAllLocalData(
                    pauseBeforeWrite = { messaging.paused = true },
                    erase = { throw IllegalStateException("banco ocupado") },
                    clearPreferences = { messaging.clearLocalData() },
                    afterErase = { afterEraseCalls++ },
                )
            }
            assertTrue(failedErase.exceptionOrNull() is IllegalStateException)
            assertEquals("falha antes de apagar não pode rodar afterErase", 0, afterEraseCalls)

            var activeInsideAfterErase: Boolean? = null
            val completedWithAfterFailure = eraseAllLocalData(
                pauseBeforeWrite = { messaging.paused = true },
                erase = { LocalDataTransfer(db).erase(context) },
                clearPreferences = { messaging.clearLocalData() },
                afterErase = {
                    activeInsideAfterErase = DataMaintenanceLock.isMaintenanceActive
                    throw IllegalStateException("falha na adoção do fuso")
                },
            )
            assertEquals(RestoreCompletion.COMPLETE, completedWithAfterFailure)
            assertEquals("afterErase precisa rodar fora da trava de manutenção", false, activeInsideAfterErase)
            assertNull(db.dao().client("client"))

            seed(db)
            val pendingWithAfterFailure = eraseAllLocalData(
                pauseBeforeWrite = { messaging.paused = true },
                erase = { LocalDataTransfer(db).erase(context) },
                clearPreferences = { throw IllegalStateException("preferências presas") },
                afterErase = { throw IllegalStateException("falha na adoção do fuso") },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, pendingWithAfterFailure)
        } finally { messaging.clearLocalData() }
    }
}
