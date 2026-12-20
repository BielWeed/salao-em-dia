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
import com.barberflow.app.messaging.setPausedByOwner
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
 * Restaurar ou apagar pausa o robô antes de gravar. Se a troca falha ANTES de gravar (o banco volta atrás e a tela diz
 * "Nada foi alterado"), o robô tem de voltar ao estado de antes: ligado, na pausa da hora ou pausado pelo dono.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackupRobotStateTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri: Uri = Uri.parse("content://teste/copia")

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

    private suspend fun backupBytes(db: AppDatabase): ByteArray = LocalDataTransfer(db, context = context).exportJson().toByteArray(Charsets.UTF_8)

    /** Restauração real, com a pausa de produção (os valores padrão), que falha ANTES de gravar: o banco volta atrás. */
    private suspend fun restoreThatFailsBeforeCommit(db: AppDatabase, bytes: ByteArray, failure: () -> Throwable): Throwable? =
        runCatching {
            restoreBackupFromUri(
                context = context,
                db = db,
                uri = uri,
                openInputStream = { _, _ -> ByteArrayInputStream(bytes) },
                restoreValidated = { validated ->
                    LocalDataTransfer(db, context = context).restoreValidated(validated, beforeTransactionCommit = { throw failure() })
                },
            )
        }.exceptionOrNull()

    private fun freshMessaging(operational: Boolean = true, paused: Boolean = false): MessagingSettings {
        val messaging = MessagingSettings(context)
        messaging.clearLocalData()
        messaging.operationalEnabled = operational
        messaging.paused = paused
        return messaging
    }

    // --- Achado 1: a falha da troca não pode deixar o robô desligado sem ninguém saber ---------------------------

    @Test fun `restore that fails before commit gives the running robot back`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            val failure = restoreThatFailsBeforeCommit(db, bytes) { IllegalStateException("sem espaço no aparelho") }
            assertNotNull(failure)
            assertFalse("a cópia falhou e o banco voltou atrás: o robô tem de continuar ligado", messaging.paused)
            assertTrue(messaging.operationalEnabled)
            assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `restore that fails with out of memory before commit also gives the robot back`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            val failure = restoreThatFailsBeforeCommit(db, bytes) { OutOfMemoryError("oom") }
            assertTrue(failure is BackupValidationException)
            assertTrue((failure as BackupValidationException).userMessage.contains("Nada foi alterado"))
            assertFalse(messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `failed restore keeps the hourly limit pause that comes back by itself and its warning`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            messaging.pauseForGlobalHourlyLimit()
            assertTrue(messaging.pausedOnlyForHourlyLimit())
            restoreThatFailsBeforeCommit(db, bytes) { IllegalStateException("disco") }
            assertTrue("a pausa da hora tem de continuar sendo a pausa da hora", messaging.pausedOnlyForHourlyLimit())
            assertTrue(messaging.takeAlertSignal() is AlertSignal.HourlyPause)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `failed restore never turns an owner pause into a running robot`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging(paused = true)
        try {
            restoreThatFailsBeforeCommit(db, bytes) { IllegalStateException("disco") }
            assertTrue(messaging.paused)
            assertTrue(messaging.operationalEnabled)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `owner who pauses the robot while a restore runs keeps it paused when the restore fails`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            // A dona aperta "Pausar" (Instalacao > Conversas) com a restauracao ja em andamento.
            val failure = restoreThatFailsBeforeCommit(db, bytes) {
                messaging.setPausedByOwner(context, true)
                IllegalStateException("sem espaco no aparelho")
            }
            assertNotNull(failure)
            assertTrue("a ordem da dona vale mais que o desfazer da manutencao", messaging.paused)
            assertTrue(messaging.operationalEnabled)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `owner who pauses and resumes during a failed restore leaves the robot as the owner left it`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            val failure = restoreThatFailsBeforeCommit(db, bytes) {
                messaging.setPausedByOwner(context, true)
                messaging.setPausedByOwner(context, false)
                IllegalStateException("disco")
            }
            assertNotNull(failure)
            assertFalse("a dona religou: nada a desfazer, segue ligado", messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `owner who pauses during an erase that fails keeps the robot paused`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            val pause = MaintenancePause(messaging)
            val failure = runCatching {
                eraseAllLocalData(
                    pauseBeforeWrite = pause::pause,
                    undoPauseOnFailure = pause::undo,
                    erase = {
                        messaging.setPausedByOwner(context, true)
                        throw IllegalStateException("sqlite ocupado")
                    },
                    clearPreferences = { messaging.clearLocalData() },
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `undo of the maintenance pause runs only once`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            val undo = messaging.pauseForMaintenance()
            assertTrue(messaging.paused)
            undo()
            assertFalse(messaging.paused)
            // Segunda chamada (ou uma pausa da dona entre as duas) nao pode religar nada.
            messaging.setPausedByOwner(context, true)
            undo()
            assertTrue(messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `failure after the commit keeps the robot paused because the data really changed`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            val result = restoreBackupFromUri(
                context = context,
                db = db,
                uri = uri,
                openInputStream = { _, _ -> ByteArrayInputStream(bytes) },
                clearPreferences = { throw OutOfMemoryError("oom ao limpar") },
            )
            assertEquals(RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result)
            assertTrue("o banco já foi trocado: o robô fica pausado", messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `cancelled restore keeps the robot paused because the point of the cancel is unknown`() = withDatabase { db ->
        seed(db)
        val bytes = backupBytes(db)
        val messaging = freshMessaging()
        try {
            val failure = restoreThatFailsBeforeCommit(db, bytes) { CancellationException("tela fechada") }
            assertTrue(failure is CancellationException)
            assertTrue(messaging.paused)
        } finally { messaging.clearLocalData() }
    }

    @Test fun `erase that fails before commit gives the running robot back`() = withDatabase { db ->
        seed(db)
        val messaging = freshMessaging()
        try {
            val pause = MaintenancePause(messaging)
            val failure = runCatching {
                eraseAllLocalData(
                    pauseBeforeWrite = pause::pause,
                    undoPauseOnFailure = pause::undo,
                    erase = { throw IllegalStateException("sqlite ocupado") },
                    clearPreferences = { messaging.clearLocalData() },
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertFalse("nada foi apagado: o robô tem de continuar ligado", messaging.paused)
            assertTrue(messaging.operationalEnabled)
            assertNotNull(db.dao().client("client"))
        } finally { messaging.clearLocalData() }
    }

    // --- Caca H extra 4: a pausa falha NO MEIO (o robo ja ficou pausado e ninguem recebeu o "desfazer") -----------------

    private fun safetyPrefsContext(prefsFor: (SharedPreferences) -> SharedPreferences): Context =
        object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                return if (name == "messaging_safety") prefsFor(real) else real
            }
        }

    /** O `paused = true` da pausa de manutencao grava, e a gravacao da marca da manutencao (a 2a) falha. */
    private class MarkerCommitFailsPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = MarkerFailingEditor(real.edit())
    }

    private class MarkerFailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor by real {
        private var putsMarker = false
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
            if (key == "op_maintenance_pause" && value) putsMarker = true
            real.putBoolean(key, value)
            return this
        }
        override fun commit(): Boolean = if (putsMarker) false else real.commit()
    }

    private fun flakyMessaging(): MessagingSettings {
        val messaging = MessagingSettings(safetyPrefsContext { MarkerCommitFailsPrefs(it) })
        messaging.clearLocalData()
        messaging.operationalEnabled = true
        messaging.paused = false
        return messaging
    }

    private suspend fun <T> withMaintenanceResets(block: suspend (() -> Int) -> T): T {
        var resets = 0
        val hook: () -> Unit = { resets++ }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            return block { resets }
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }

    @Test fun `restore whose pause fails halfway gives the running robot back and keeps its memory`() = runBlocking {
        val messaging = flakyMessaging()
        try {
            val pause = MaintenancePause(messaging)
            withMaintenanceResets { resets ->
                val failure = runCatching {
                    validateAndRestoreWithCompletion(
                        prepare = { "validado" },
                        pauseBeforeWrite = pause::pause,
                        restore = { RestoreCompletion.COMPLETE },
                        clearPreferences = { messaging.clearLocalData() },
                        undoPauseOnFailure = pause::undo,
                    )
                }.exceptionOrNull()
                assertTrue("a falha da pausa sobe", failure is IllegalStateException)
                assertFalse("nada foi gravado: o robô tem de continuar ligado, não pausado para sempre", messaging.paused)
                assertTrue(messaging.operationalEnabled)
                assertEquals("nada foi gravado: a memória do robô não pode ser zerada", 0, resets())
            }
        } finally { messaging.clearLocalData() }
    }

    @Test fun `erase whose pause fails halfway gives the running robot back and keeps its memory`() = runBlocking {
        val messaging = flakyMessaging()
        try {
            val pause = MaintenancePause(messaging)
            withMaintenanceResets { resets ->
                var erased = false
                val failure = runCatching {
                    eraseAllLocalData(
                        pauseBeforeWrite = pause::pause,
                        undoPauseOnFailure = pause::undo,
                        erase = { erased = true; RestoreCompletion.COMPLETE },
                        clearPreferences = { messaging.clearLocalData() },
                    )
                }.exceptionOrNull()
                assertTrue("a falha da pausa sobe", failure is IllegalStateException)
                assertFalse("a pausa falhou antes de apagar: nada pode ser apagado", erased)
                assertFalse("o robô tem de continuar ligado, não pausado para sempre", messaging.paused)
                assertTrue(messaging.operationalEnabled)
                assertEquals("nada foi apagado: a memória do robô não pode ser zerada", 0, resets())
            }
        } finally { messaging.clearLocalData() }
    }

    @Test fun `pause that fails halfway keeps the hourly limit pause that comes back by itself`() = runBlocking {
        val messaging = flakyMessaging()
        try {
            messaging.pauseForGlobalHourlyLimit()
            assertTrue(messaging.pausedOnlyForHourlyLimit())
            val failure = runCatching { messaging.pauseForMaintenance() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue("a pausa da hora, que volta sozinha, segue como estava", messaging.pausedOnlyForHourlyLimit())
        } finally { messaging.clearLocalData() }
    }

    @Test fun `pause that fails halfway keeps a pause the owner had already asked for`() = runBlocking {
        val messaging = flakyMessaging()
        try {
            messaging.paused = true
            val failure = runCatching { messaging.pauseForMaintenance() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue("a dona já tinha pausado: continua pausado", messaging.paused)
            assertFalse(messaging.pausedOnlyForHourlyLimit())
        } finally { messaging.clearLocalData() }
    }
}
