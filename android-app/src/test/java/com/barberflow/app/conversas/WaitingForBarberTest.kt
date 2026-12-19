package com.barberflow.app.conversas

import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Quem aparece em "Esperando atendimento" e como o tempo é escrito (plano 18/12, parte B). */
class WaitingForBarberTest {
    private val now = 1_800_000_000_000L
    private fun binding(id: String, client: String?, label: String = "Contato", paused: Boolean = false, blocked: Boolean = false) =
        MessagingBindingEntity(id, label, client, paused, now, blocked = blocked)
    private fun session(id: String, step: String = "HUMAN", at: Long = now - 5 * 60_000L) =
        ConversationSessionEntity(id, "c", step, null, null, null, null, false, at, "k-$id")
    private val clients = listOf(
        ClientEntity("c1", "Maria Souza", "", nameConfirmed = true),
        ClientEntity("c2", "Cliente WhatsApp", "", nameConfirmed = false),
    )

    @Test fun `only human sessions on unblocked conversations wait for the barber`() {
        val bindings = listOf(
            binding("a", "c1"), binding("b", "c2"), binding("blocked", null, blocked = true), binding("none", null),
        )
        val sessions = listOf(session("a"), session("b", step = "SERVICE"), session("blocked"))
        val list = waitingForBarber(bindings, sessions, clients)
        assertEquals(listOf("a"), list.map { it.conversationId })
        assertEquals("Maria Souza", list.single().name)
    }

    @Test fun `a paused conversation still waits when the session is human, and does not when it is not`() {
        val bindings = listOf(binding("a", "c1", paused = true), binding("b", "c2", paused = true))
        val list = waitingForBarber(bindings, listOf(session("a")), clients)
        assertEquals(listOf("a"), list.map { it.conversationId })
    }

    @Test fun `the provisional client name never shows, the contact label does`() {
        val list = waitingForBarber(listOf(binding("b", "c2", label = "Marcos Alves")), listOf(session("b")), clients)
        assertEquals("Marcos Alves", list.single().name)
    }

    @Test fun `a client with two conversations keeps both entries and the oldest request comes first`() {
        val bindings = listOf(binding("a", "c1"), binding("b", "c1", label = "Outro"))
        val sessions = listOf(session("a", at = now - 60_000L), session("b", at = now - 3_600_000L))
        val list = waitingForBarber(bindings, sessions, clients)
        assertEquals(listOf("b", "a"), list.map { it.conversationId })
        assertEquals(setOf("c1"), list.mapNotNull { it.clientId }.toSet())
    }

    @Test fun `no human session means an empty list`() {
        assertTrue(waitingForBarber(listOf(binding("a", "c1")), listOf(session("a", step = "REVIEW")), clients).isEmpty())
        assertTrue(waitingForBarber(emptyList(), emptyList(), clients).isEmpty())
    }

    @Test fun `an unreliable request time becomes null`() {
        val list = waitingForBarber(listOf(binding("a", "c1")), listOf(session("a", at = 0L)), clients)
        assertNull(list.single().requestedAt)
    }

    @Test fun `asked-ago texts`() {
        fun ago(ms: Long) = formatAskedAgo(now - ms, now)
        assertEquals("Pediu agora", ago(10_000L))
        assertEquals("Pediu há 12 min", ago(12 * 60_000L))
        assertEquals("Pediu há 3 h", ago(3 * 3_600_000L))
        assertEquals("Pediu ontem", ago(30 * 3_600_000L))
        assertEquals("Pediu há 4 dias", ago(4 * 86_400_000L))
    }

    @Test fun `without a reliable time the text has no time at all`() {
        val fallback = "Pediu para falar com alguém do salão"
        assertEquals(fallback, formatAskedAgo(null, now))
        assertEquals(fallback, formatAskedAgo(0L, now))
        assertEquals(fallback, formatAskedAgo(1_000L, now)) // 1970: relógio sintético
        assertEquals(fallback, formatAskedAgo(now + 3_600_000L, now)) // no futuro
    }

    @Test fun `answered HUMAN conversation leaves waiting list after 1 hour while unanswered and permanent stay`() {
        val t0 = now - PAUSE_AUTO_RESUME_MS
        val bindings = listOf(
            MessagingBindingEntity("answered-expired", "Maria", "c1", paused = true, lastSeenAt = t0, pausedAt = t0),
            MessagingBindingEntity("answered-active", "Carlos", "c2", paused = true, lastSeenAt = t0, pausedAt = now - 30 * 60_000L),
            MessagingBindingEntity("unanswered", "João", "c3", paused = false, lastSeenAt = t0, pausedAt = 0L),
            MessagingBindingEntity("permanent", "Ana", "c4", paused = true, lastSeenAt = t0, pausedAt = 0L),
        )
        val sessions = bindings.mapIndexed { idx, b -> session(b.conversationId, at = t0 + idx * 1_000L) }
        val list = waitingForBarber(bindings, sessions, clients, now = now)
        assertEquals(listOf("answered-active", "unanswered", "permanent"), list.map { it.conversationId })
    }
}
