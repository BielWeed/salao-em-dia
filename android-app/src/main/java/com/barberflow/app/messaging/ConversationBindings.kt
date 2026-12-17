package com.barberflow.app.messaging

import com.barberflow.app.data.AppDatabase
import androidx.room.withTransaction

typealias ConversationBinding = com.barberflow.app.data.MessagingBindingEntity

/** Tracks WhatsApp Business conversations, operator overrides (pause/relink) and block list. */
class ConversationBindings(private val db: AppDatabase) {
    suspend fun observe(id: String, label: String, now: Long) = db.withTransaction {
        require(id.matches(Regex("wa:[0-9a-f]{64}")) && now >= 0)
        val dao = db.dao()
        val current = dao.messagingBinding(id)
        if (current != null && current.lastSeenAt > now) return@withTransaction
        dao.pruneUnknownBindings(now - 7 * 86_400_000L)
        if (current == null && dao.unknownBindingCount() >= 100) return@withTransaction
        val incomingLabel = label.take(120)
        val preservedLabel = if (
            current != null &&
            (incomingLabel.isBlank() || incomingLabel == "Conversa") &&
            current.displayLabel.isNotBlank() &&
            current.displayLabel != "Conversa"
        ) {
            current.displayLabel
        } else {
            incomingLabel
        }
        val updated = current?.copy(displayLabel = preservedLabel, lastSeenAt = now)
            ?: ConversationBinding(
                conversationId = id,
                displayLabel = incomingLabel,
                clientId = null,
                paused = false,
                lastSeenAt = now,
                automationSince = 0,
                lastProcessedAt = 0,
                blocked = false,
                invalidStreak = 0,
            )
        dao.saveMessagingBinding(updated)
    }
    suspend fun get(id: String): ConversationBinding? = db.dao().messagingBinding(id)
    suspend fun clientLinkedElsewhere(id: String, clientId: String): Boolean =
        db.dao().bindingsForClient(clientId).any { it.conversationId != id }
    suspend fun link(id: String, clientId: String): Boolean = db.withTransaction {
        val current = get(id) ?: return@withTransaction false
        if (db.dao().client(clientId) == null || current.clientId != null && current.clientId != clientId) return@withTransaction false
        if (clientLinkedElsewhere(id, clientId)) return@withTransaction false
        db.dao().saveMessagingBinding(current.copy(clientId = clientId, paused = true, invalidStreak = 0))
        db.dao().cancelPendingOutbox(id)
        true
    }
    /** Atomically switches which registered customer owns this conversation, discarding in-flight session state. */
    suspend fun relink(id: String, clientId: String, now: Long = System.currentTimeMillis()): Boolean = db.withTransaction {
        require(now >= 0)
        val current = get(id) ?: return@withTransaction false
        if (db.dao().client(clientId) == null) return@withTransaction false
        if (clientLinkedElsewhere(id, clientId)) return@withTransaction false
        if (current.clientId == clientId) return@withTransaction true
        val session = db.dao().conversation(id)
        val keepPaused = current.paused || session?.paused == true || session?.step == "HUMAN"
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        db.dao().saveMessagingBinding(
            current.copy(
                clientId = clientId,
                paused = keepPaused,
                invalidStreak = 0,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        true
    }
    /**
     * Pauses automation for a single conversation. When [needsAttention] is true (e.g., per-conversation rate limit),
     * raises invalidStreak to LOOP_BREAKER_LIMIT so the existing UI surfaces it under "Precisa de você".
     */
    suspend fun pause(id: String, needsAttention: Boolean = false): Boolean = db.withTransaction {
        val current = get(id) ?: return@withTransaction false
        val nextStreak = if (needsAttention) {
            maxOf(current.invalidStreak, OperationalMessageProcessor.LOOP_BREAKER_LIMIT)
        } else {
            current.invalidStreak
        }
        db.dao().saveMessagingBinding(current.copy(paused = true, invalidStreak = nextStreak))
        db.dao().cancelPendingOutbox(id)
        true
    }
    suspend fun resume(id: String, now: Long = System.currentTimeMillis()): Boolean = db.withTransaction {
        require(now >= 0)
        val current = get(id) ?: return@withTransaction false
        if (current.blocked) return@withTransaction false
        if (current.clientId != null && db.dao().client(current.clientId) == null) return@withTransaction false
        // Never hand a shared customer record back to the robot: the other conversation would see this one's bookings.
        if (current.clientId != null && clientLinkedElsewhere(id, current.clientId)) return@withTransaction false
        db.dao().cancelPendingOutbox(id)
        // A deliberate operator restart cannot resurrect a previous customer's selections.
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        db.dao().saveMessagingBinding(
            current.copy(
                paused = false,
                invalidStreak = 0,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        true
    }
    /** Blocks this conversation without deleting the customer record or existing appointments. */
    suspend fun block(id: String): Boolean = db.withTransaction {
        val current = get(id) ?: return@withTransaction false
        db.dao().saveMessagingBinding(current.copy(blocked = true, paused = true, invalidStreak = 0))
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        true
    }
    /** Unblocks this conversation so the next incoming message is handled again. */
    suspend fun unblock(id: String, now: Long = System.currentTimeMillis()): Boolean = db.withTransaction {
        require(now >= 0)
        val current = get(id) ?: return@withTransaction false
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        db.dao().saveMessagingBinding(
            current.copy(
                blocked = false,
                paused = false,
                invalidStreak = 0,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        true
    }
    /** Serializes the final effect with operator rebind/pause/block transactions. Claim is committed separately. */
    suspend fun deliverIfCurrent(expected: ConversationBinding, permitted: () -> Boolean, effect: () -> SendResult): SendResult = db.withTransaction {
        val current = get(expected.conversationId)
        val session = db.dao().conversation(expected.conversationId)
        if (current == null || current.blocked || current.paused || current.clientId == null || current.clientId != expected.clientId ||
            current.automationSince != expected.automationSince || session?.paused == true || session?.step == "HUMAN" ||
            clientLinkedElsewhere(expected.conversationId, current.clientId) || !permitted()) {
            SendResult.Unavailable("Vínculo ou autorização alterados")
        } else effect()
    }
    suspend fun unlink(id: String): Boolean = db.withTransaction {
        val current = get(id) ?: return@withTransaction false
        db.dao().saveMessagingBinding(current.copy(clientId = null, paused = true, invalidStreak = 0))
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        true
    }
    /** Unlinks this conversation and leaves it active so the next message creates a fresh customer record. */
    suspend fun separate(id: String, now: Long = System.currentTimeMillis()): Boolean = db.withTransaction {
        require(now >= 0)
        val current = get(id) ?: return@withTransaction false
        if (current.blocked) return@withTransaction false
        db.dao().cancelPendingOutbox(id)
        db.dao().deleteConversation(id)
        db.menus().delete(id)
        db.dao().saveMessagingBinding(
            current.copy(
                clientId = null,
                paused = false,
                invalidStreak = 0,
                automationSince = nextGeneration(current.automationSince, now),
                lastProcessedAt = current.lastProcessedAt.coerceAtMost(now),
            ),
        )
        true
    }
}

/**
 * Next automation generation: always different from the current one (so stale work is rejected),
 * and never in the future. A generation recorded while the clock was ahead would otherwise make the
 * conversation ignore every new message until the real clock caught up.
 */
internal fun nextGeneration(current: Long, now: Long): Long =
    if (current - now > FUTURE_GENERATION_TOLERANCE_MS) now.coerceAtLeast(0L) else maxOf(now, current + 1)

// Small backward clock steps keep the generation increasing; only a generation far in the future is pulled back.
internal const val FUTURE_GENERATION_TOLERANCE_MS = 10 * 60_000L
