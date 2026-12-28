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

/** Pausa de conversa que já tinha vencido quando a cópia foi feita não pode ressuscitar ao restaurar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestoreExpiredPauseTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun withDatabase(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            .also { it.openHelper.writableDatabase }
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

    @Test fun `restore does not revive a conversation pause that had already expired when the copy was made`() = withDatabase { db ->
        seed(db)
        db.dao().saveClient(ClientEntity("c2", "Carlos", ""))
        val hour = 3_600_000L
        val t0 = 1_700_000_000_000L
        val exportNow = t0 + 2 * hour
        val restoreNow = exportNow + 60_000L
        val expiredChat = "wa:" + "1".repeat(64)
        val freshChat = "wa:" + "2".repeat(64)
        val expiredUnlinked = "wa:" + "3".repeat(64)
        db.dao().saveMessagingBinding(MessagingBindingEntity(expiredChat, "Antiga", "client", paused = true, lastSeenAt = t0, pausedAt = t0))
        db.dao().saveMessagingBinding(MessagingBindingEntity(freshChat, "Recente", "c2", paused = true, lastSeenAt = exportNow, pausedAt = exportNow - 10 * 60_000L))
        db.dao().saveMessagingBinding(MessagingBindingEntity(expiredUnlinked, "Sem cliente", null, paused = true, lastSeenAt = t0, pausedAt = t0))

        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        LocalDataTransfer(db, now = { restoreNow }).restoreJson(exported)

        val expired = requireNotNull(db.dao().messagingBinding(expiredChat))
        assertFalse("pausa de 2 horas atrás já tinha voltado ao robô na tela; a cópia não pode pausar de novo", expired.paused)
        assertEquals(0L, expired.pausedAt)
        val fresh = requireNotNull(db.dao().messagingBinding(freshChat))
        assertTrue("pausa de 10 minutos atrás continua valendo", fresh.paused)
        assertEquals(restoreNow, fresh.pausedAt)
        assertNull("conversa sem cliente cuja pausa venceu não precisa ser guardada", db.dao().messagingBinding(expiredUnlinked))
    }

    @Test fun `restore keeps a blocked or permanent pause no matter how old`() = withDatabase { db ->
        seed(db)
        db.dao().saveClient(ClientEntity("c2", "Carlos", ""))
        val t0 = 1_700_000_000_000L
        val exportNow = t0 + 48 * 3_600_000L
        val blockedChat = "wa:" + "4".repeat(64)
        val permanentChat = "wa:" + "5".repeat(64)
        db.dao().saveMessagingBinding(MessagingBindingEntity(blockedChat, "Bloqueada", "client", paused = true, lastSeenAt = t0, blocked = true, pausedAt = 0L))
        db.dao().saveMessagingBinding(MessagingBindingEntity(permanentChat, "Permanente", "c2", paused = true, lastSeenAt = t0, pausedAt = 0L))
        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        LocalDataTransfer(db, now = { exportNow + 1_000L }).restoreJson(exported)
        assertTrue(requireNotNull(db.dao().messagingBinding(blockedChat)).blocked)
        assertTrue(requireNotNull(db.dao().messagingBinding(permanentChat)).paused)
    }

    @Test fun `restore expires old loop-breaker HUMAN wait and preserves active one without turning it into permanent barber request`() = withDatabase { db ->
        seed(db)
        db.dao().saveClient(ClientEntity("c2", "Carlos", ""))
        val hour = 3_600_000L
        val t0 = 1_700_000_000_000L
        val exportNow = t0 + 2 * hour
        val restoreNow = exportNow + 60_000L
        val expiredLoop = "wa:" + "6".repeat(64)
        val activeLoop = "wa:" + "7".repeat(64)

        db.dao().saveMessagingBinding(
            MessagingBindingEntity(expiredLoop, "Vencida", "client", paused = false, lastSeenAt = t0, invalidStreak = 3, pausedAt = t0),
        )
        db.dao().saveConversation(ConversationSessionEntity(expiredLoop, "client", "HUMAN", null, null, null, null, false, t0, "bk-exp"))

        val recentAt = exportNow - 10 * 60_000L
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(activeLoop, "Recente", "c2", paused = false, lastSeenAt = recentAt, invalidStreak = 3, pausedAt = recentAt),
        )
        db.dao().saveConversation(ConversationSessionEntity(activeLoop, "c2", "HUMAN", null, null, null, null, false, recentAt, "bk-act"))

        val exported = LocalDataTransfer(db, now = { exportNow }).exportJson()
        LocalDataTransfer(db, now = { restoreNow }).restoreJson(exported)

        val restoredExpired = requireNotNull(db.dao().messagingBinding(expiredLoop))
        assertFalse(restoredExpired.paused)
        assertEquals(0, restoredExpired.invalidStreak)
        assertEquals(0L, restoredExpired.pausedAt)
        assertNull("espera vencida não volta em HUMAN", db.dao().conversation(expiredLoop))

        val restoredActive = requireNotNull(db.dao().messagingBinding(activeLoop))
        assertFalse(restoredActive.paused)
        assertEquals(3, restoredActive.invalidStreak)
        assertEquals(restoreNow, restoredActive.pausedAt)
        assertEquals("HUMAN", db.dao().conversation(activeLoop)?.step)
    }
}
