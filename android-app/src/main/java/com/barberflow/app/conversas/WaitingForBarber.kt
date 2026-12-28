package com.barberflow.app.conversas

import com.barberflow.app.clientesconversas.voltaEmDaPausa
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.ConversationDisplayState
import com.barberflow.app.messaging.conversationDisplayState
import com.barberflow.app.messaging.isLoopBreakerHumanWait
import com.barberflow.app.messaging.sharedClientIds
import java.text.Collator
import java.util.Locale

private val LOCALE_PT_BR: Locale = Locale.forLanguageTag("pt-BR")

private const val MIN_PLAUSIBLE_EPOCH_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 86_400_000L
private const val MAX_CLOCK_SKEW_MS = 5L * MINUTE_MS

/**
 * Um cliente que pediu para falar com o barbeiro e o robô parou de responder (sessão da conversa em HUMAN, não bloqueada).
 * [requestedAt] é o `updatedAt` da sessão: no robô de verdade nada reescreve uma sessão que já está em HUMAN (a hora do
 * pedido não anda com as mensagens seguintes; há teste travando isso). `null` se a hora não for confiável.
 * [resumesAt] é a hora em que o robô volta sozinho (quando o dono já respondeu no WhatsApp); `null` para quem ainda não
 * teve resposta ou não volta sozinho.
 */
internal data class WaitingForBarber(
    val conversationId: String,
    val clientId: String?,
    val name: String,
    val requestedAt: Long?,
    val resumesAt: Long? = null,
)

/** Conversas esperando o barbeiro: quem ainda não teve resposta primeiro; dentro de cada grupo, a mais antiga primeiro. */
internal fun waitingForBarber(
    bindings: List<MessagingBindingEntity>,
    sessions: List<ConversationSessionEntity>,
    clients: List<ClientEntity>,
    now: Long = System.currentTimeMillis(),
): List<WaitingForBarber> {
    val humanByConversation = sessions.asSequence().filter { it.step == "HUMAN" }.associateBy { it.conversationId }
    if (humanByConversation.isEmpty()) return emptyList()
    val shared = sharedClientIds(bindings)
    val clientsById = clients.associateBy { it.id }
    val collator = Collator.getInstance(LOCALE_PT_BR).apply {
        strength = Collator.SECONDARY
        decomposition = Collator.CANONICAL_DECOMPOSITION
    }
    val byName = Comparator<WaitingForBarber> { a, b ->
        collator.compare(a.name, b.name).takeIf { it != 0 }
            ?: a.name.compareTo(b.name).takeIf { it != 0 }
            ?: a.conversationId.compareTo(b.conversationId)
    }
    return bindings.asSequence()
        .filter { binding ->
            val session = humanByConversation[binding.conversationId] ?: return@filter false
            !isLoopBreakerHumanWait(binding, session) &&
                conversationDisplayState(binding, session, shared, now) == ConversationDisplayState.NEEDS_YOU
        }
        .map { binding ->
            val session = humanByConversation.getValue(binding.conversationId)
            WaitingForBarber(
                conversationId = binding.conversationId,
                clientId = binding.clientId,
                name = safeConversationName(binding, binding.clientId?.let { clientsById[it] }),
                requestedAt = session.updatedAt.takeIf { isPlausibleRequestedAt(it, now) },
                // Com duas conversas no mesmo cliente o robô não volta sozinho (mesma regra de ConversaEstado).
                resumesAt = if (binding.clientId != null && binding.clientId in shared) {
                    null
                } else {
                    voltaEmDaPausa(binding, session)
                },
            )
        }
        .sortedWith(
            compareBy<WaitingForBarber> { it.resumesAt != null }
                .thenBy { it.requestedAt ?: Long.MAX_VALUE }
                .then(byName),
        )
        .toList()
}

private fun isPlausibleRequestedAt(requestedAt: Long, nowMs: Long): Boolean {
    if (requestedAt <= 0L || nowMs <= 0L) return false
    if (nowMs >= MIN_PLAUSIBLE_EPOCH_MS && requestedAt < MIN_PLAUSIBLE_EPOCH_MS) return false
    return nowMs - requestedAt >= -MAX_CLOCK_SKEW_MS
}

/** "Pediu há 12 min". Sem hora confiável (zero, antiga demais, no futuro) cai no texto sem tempo. */
internal fun formatAskedAgo(requestedAt: Long?, nowMs: Long): String {
    val fallback = "Pediu para falar com alguém do salão"
    if (requestedAt == null || !isPlausibleRequestedAt(requestedAt, nowMs)) return fallback
    val diff = nowMs - requestedAt
    return when {
        diff < MINUTE_MS -> "Pediu agora"
        diff < HOUR_MS -> "Pediu há ${diff / MINUTE_MS} min"
        diff < DAY_MS -> "Pediu há ${diff / HOUR_MS} h"
        diff < 2L * DAY_MS -> "Pediu ontem"
        else -> "Pediu há ${diff / DAY_MS} dias"
    }
}
