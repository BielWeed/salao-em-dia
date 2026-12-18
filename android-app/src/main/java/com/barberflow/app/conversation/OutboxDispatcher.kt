package com.barberflow.app.conversation

import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.messaging.MessagingAdapter
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.SendResult
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Diz, pelo contexto da corrotina, QUAL linha da fila está saindo agora. O despachante o coloca em volta de `adapter.send`;
 * as camadas de baixo (`ConversationBindings.deliverIfCurrent`) leem para saber se a linha é a única que HUMAN deixa passar.
 * Assim a interface `MessagingAdapter` não muda.
 */
class OutboxSend(val outboxId: String) : AbstractCoroutineContextElement(OutboxSend) {
    companion object Key : CoroutineContext.Key<OutboxSend>
}

class OutboxDispatcher(
    private val db: AppDatabase,
    private val adapter: MessagingAdapter,
    private val pauseGate: suspend (String) -> Boolean = { db.dao().settingsValue()?.paused != false },
    private val retryUnavailable: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
    private val cancelOnUnavailable: Boolean = false,
    private val deferGate: suspend (String) -> Boolean = { false },
) {
    /**
     * HUMAN cala o robô, com UMA exceção: o aviso e o lembrete do pedido de barbeiro (`handoff:`/`wait:`) saem enquanto a
     * conversa ainda está em HUMAN. Esses mesmos, se a conversa já NÃO está mais em HUMAN (o dono devolveu), ficaram velhos
     * e não saem. Qualquer outra linha segue barrada em HUMAN.
     */
    private fun humanBlocks(deduplicationKey: String, step: String?): Boolean =
        if (HumanWaiting.isNotice(deduplicationKey)) step != "HUMAN" else step == "HUMAN"

    suspend fun dispatch(id: String): SendResult? {
        val message = db.withTransaction {
            val dao = db.dao()
            if (DataMaintenanceLock.isMaintenanceActive) return@withTransaction null
            val item = dao.outboxMessage(id) ?: return@withTransaction null
            val conversation = dao.conversation(item.conversationId)
            if (pauseGate(item.conversationId) || deferGate(item.conversationId) || conversation?.paused == true ||
                humanBlocks(item.deduplicationKey, conversation?.step)
            ) {
                return@withTransaction null
            }
            val claimedAt = now()
            if (dao.claimOutbox(id, claimedAt) != 1) return@withTransaction null
            // Aviso/lembrete adiado: a janela de 10 min conta de quando a linha SAI, não de quando foi criada.
            HumanWaiting.rekeyedAt(item.conversationId, item.deduplicationKey, claimedAt)?.let { dao.rekeyClaimedOutbox(id, it) }
            item
        } ?: return null
        // Consent/license may have changed while the durable claim was being committed.
        if (DataMaintenanceLock.isMaintenanceActive) {
            db.dao().unclaimOutbox(id)
            return null
        }
        val conversation = db.dao().conversation(message.conversationId)
        if (pauseGate(message.conversationId) || conversation?.paused == true || humanBlocks(message.deduplicationKey, conversation?.step)) {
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
        val result = try { withContext(OutboxSend(id)) { adapter.send(message.conversationId, message.body) } }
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
