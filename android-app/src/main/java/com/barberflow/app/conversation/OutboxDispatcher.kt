package com.barberflow.app.conversation

import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.SendResult
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException

class OutboxDispatcher(
    private val db: AppDatabase,
    private val adapter: MessagingAdapter,
    private val pauseGate: suspend (String) -> Boolean = { db.dao().settingsValue()?.paused != false },
    private val retryUnavailable: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
    private val cancelOnUnavailable: Boolean = false,
    private val deferGate: suspend (String) -> Boolean = { false },
) {
    suspend fun dispatch(id: String): SendResult? {
        val message = db.withTransaction {
            val dao = db.dao()
            if (DataMaintenanceLock.isMaintenanceActive) return@withTransaction null
            val item = dao.outboxMessage(id) ?: return@withTransaction null
            val conversation = dao.conversation(item.conversationId)
            if (pauseGate(item.conversationId) || deferGate(item.conversationId) || conversation?.paused == true || conversation?.step == "HUMAN") {
                return@withTransaction null
            }
            if (dao.claimOutbox(id, now()) != 1) return@withTransaction null
            item
        } ?: return null
        // Consent/license may have changed while the durable claim was being committed.
        if (DataMaintenanceLock.isMaintenanceActive) {
            db.dao().unclaimOutbox(id)
            return null
        }
        val conversation = db.dao().conversation(message.conversationId)
        if (pauseGate(message.conversationId) || conversation?.paused == true || conversation?.step == "HUMAN") {
            db.dao().finishOutbox(id, "CANCELLED")
            return null
        }
        if (deferGate(message.conversationId) || DataMaintenanceLock.isMaintenanceActive) {
            db.dao().unclaimOutbox(id)
            return null
        }
        if (db.dao().outboxMessage(id)?.state != "UNCERTAIN") {
            return null
        }
        // Claim before the external side effect. Process death or uncertain failure must never replay it.
        val result = try { adapter.send(message.conversationId, message.body) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return SendResult.Failed("Resultado incerto; verifique a conversa antes de qualquer novo envio.") }
        val quotaBlocked = MessagingSettings.isQuotaUnavailable(result)
        if (retryUnavailable && !quotaBlocked && result is SendResult.Unavailable && message.attempts < 2) {
            val delay = if (message.attempts == 0) 1_000L else 5_000L
            val next = Math.addExact(now(), delay)
            db.dao().retryOutbox(id, next)
        } else {
            val terminalState = when {
                result is SendResult.Sent -> "SENT"
                result is SendResult.Unavailable && (quotaBlocked || cancelOnUnavailable) -> "CANCELLED"
                else -> "FAILED"
            }
            db.dao().finishOutbox(id, terminalState)
        }
        return result
    }
}
