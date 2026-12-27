package com.barberflow.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.time.Instant

/** Higiene de exportedAt pré-1970 e proteção contra underflow em pausa com pausedAt > exportedAtMs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DataTransferExportedAt0593Test {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try { block(db) } finally { db.close() }
    }

    private suspend fun seedBasic(db: AppDatabase) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990, false))
        dao.saveProfessional(ProfessionalEntity("pro", "Profissional", false))
        dao.saveClient(ClientEntity("client", "Pessoa fictícia", "+5511999999999"))
        dao.saveSettings(BotSettingsEntity())
    }

    @Test fun `pre-1970 exportedAt is rejected as corrupted data without changing local rows`() = withDatabase { db ->
        seedBasic(db)
        val baseJson = LocalDataTransfer(db, context = context).exportJson()
        val preEpochValues = listOf(
            "1969-12-31T23:59:59.999Z",
            "1969-01-01T00:00:00Z",
            "-0001-01-01T00:00:00Z",
        )
        for (value in preEpochValues) {
            val json = JSONObject(baseJson).put("exportedAt", value).toString()
            val restoreFailure = runCatching {
                LocalDataTransfer(db, context = context).restoreJson(json)
            }.exceptionOrNull()
            assertTrue("restoreJson deveria recusar $value, veio $restoreFailure", restoreFailure is BackupValidationException)
            assertEquals(BackupValidationError.CORRUPTED_DATA, (restoreFailure as BackupValidationException).error)

            val streamFailure = runCatching {
                LocalDataTransfer(db, context = context).validateBackupStream(
                    ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)),
                )
            }.exceptionOrNull()
            assertTrue("validateBackupStream deveria recusar $value, veio $streamFailure", streamFailure is BackupValidationException)
            assertEquals(BackupValidationError.CORRUPTED_DATA, (streamFailure as BackupValidationException).error)
        }
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
    }

    @Test fun `epoch zero exportedAt is accepted`() = withDatabase { db ->
        seedBasic(db)
        val json = JSONObject(LocalDataTransfer(db, context = context).exportJson())
            .put("exportedAt", "1970-01-01T00:00:00Z")
            .toString()
        LocalDataTransfer(db, context = context).restoreJson(json)
        assertEquals("Pessoa fictícia", db.dao().client("client")?.name)
    }

    @Test fun `pausedAt after exportedAtMs does not expire pause or underflow`() = withDatabase { db ->
        seedBasic(db)
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-futuro", "Cliente Futuro", "+5511999990001"))
        dao.saveClient(ClientEntity("c-limite", "Cliente Limite", "+5511999990002"))
        dao.saveClient(ClientEntity("c-vencida", "Cliente Vencida", "+5511999990003"))

        val exportMs = Instant.parse("2026-12-20T12:00:00Z").toEpochMilli()
        val restoreMs = exportMs + 60_000L
        val chatFuturo = "wa:" + "a1".repeat(32)
        val chatLimite = "wa:" + "a2".repeat(32)
        val chatVencida = "wa:" + "a3".repeat(32)

        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatFuturo,
                displayLabel = "Cliente Futuro",
                clientId = "c-futuro",
                paused = true,
                lastSeenAt = exportMs - 1_000L,
                pausedAt = exportMs + 60_000L,
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatLimite,
                displayLabel = "Cliente Limite",
                clientId = "c-limite",
                paused = false,
                lastSeenAt = exportMs - 1_000L,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = exportMs + 1_000L,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatLimite,
                clientId = "c-limite",
                step = "HUMAN",
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = exportMs - 1_000L,
                bookingKey = "bk-limite",
            ),
        )
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatVencida,
                displayLabel = "Cliente Vencida",
                clientId = "c-vencida",
                paused = true,
                lastSeenAt = exportMs - PAUSE_AUTO_RESUME_MS,
                pausedAt = exportMs - PAUSE_AUTO_RESUME_MS,
            ),
        )

        val backup = LocalDataTransfer(db, now = { exportMs }, context = context).exportJson()
        LocalDataTransfer(db, now = { restoreMs }, context = context).restoreJson(backup)

        val futuro = dao.messagingBinding(chatFuturo)
        assertNotNull(futuro)
        assertTrue("pausedAt > exportedAtMs não pode vencer pausa", futuro!!.paused)
        assertEquals(restoreMs, futuro.pausedAt)

        val limite = dao.messagingBinding(chatLimite)
        assertNotNull(limite)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, limite!!.invalidStreak)
        assertEquals(restoreMs, limite.pausedAt)
        assertEquals("HUMAN", dao.conversation(chatLimite)?.step)

        val vencida = dao.messagingBinding(chatVencida)
        assertNotNull(vencida)
        assertFalse("controle: pausa exatamente vencida deve voltar ao robô", vencida!!.paused)
        assertEquals(0L, vencida.pausedAt)
        assertNull(dao.conversation(chatVencida))
    }

    @Test fun `epoch zero exportedAt with max long pausedAt keeps pause active`() = withDatabase { db ->
        seedBasic(db)
        val dao = db.dao()
        dao.saveClient(ClientEntity("c-max", "Cliente Máximo", "+5511999990004"))
        val chatMax = "wa:" + "b4".repeat(32)
        val restoreMs = 1_750_000_000_000L

        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatMax,
                displayLabel = "Cliente Máximo",
                clientId = "c-max",
                paused = true,
                lastSeenAt = 0L,
                pausedAt = Long.MAX_VALUE,
            ),
        )

        val json = JSONObject(LocalDataTransfer(db, now = { 0L }, context = context).exportJson())
            .put("exportedAt", "1970-01-01T00:00:00Z")
            .toString()

        LocalDataTransfer(db, now = { restoreMs }, context = context).restoreJson(json)

        val restored = dao.messagingBinding(chatMax)
        assertNotNull(restored)
        assertTrue("exportedAtMs = 0 com pausedAt = Long.MAX_VALUE não pode dar underflow", restored!!.paused)
        assertEquals(restoreMs, restored.pausedAt)
    }
}
