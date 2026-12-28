package com.barberflow.app.conversas

import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.PAUSE_AUTO_RESUME_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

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
        val list = waitingForBarber(bindings, sessions, clients, now = now)
        assertEquals(listOf("a"), list.map { it.conversationId })
        assertEquals("Maria Souza", list.single().name)
    }

    @Test fun `a paused conversation still waits when the session is human, and does not when it is not`() {
        val bindings = listOf(binding("a", "c1", paused = true), binding("b", "c2", paused = true))
        val list = waitingForBarber(bindings, listOf(session("a")), clients, now = now)
        assertEquals(listOf("a"), list.map { it.conversationId })
    }

    @Test fun `the provisional client name never shows, the contact label does`() {
        val list = waitingForBarber(listOf(binding("b", "c2", label = "Marcos Alves")), listOf(session("b")), clients, now = now)
        assertEquals("Marcos Alves", list.single().name)
    }

    @Test fun `a client with two conversations keeps both entries and the oldest request comes first`() {
        val bindings = listOf(binding("a", "c1"), binding("b", "c1", label = "Outro"))
        val sessions = listOf(session("a", at = now - 60_000L), session("b", at = now - 3_600_000L))
        val list = waitingForBarber(bindings, sessions, clients, now = now)
        assertEquals(listOf("b", "a"), list.map { it.conversationId })
        assertEquals(setOf("c1"), list.mapNotNull { it.clientId }.toSet())
    }

    @Test fun `no human session means an empty list`() {
        assertTrue(waitingForBarber(listOf(binding("a", "c1")), listOf(session("a", step = "REVIEW")), clients, now = now).isEmpty())
        assertTrue(waitingForBarber(emptyList(), emptyList(), clients, now = now).isEmpty())
    }

    @Test fun `an unreliable request time becomes null`() {
        val list = waitingForBarber(listOf(binding("a", "c1")), listOf(session("a", at = 0L)), clients, now = now)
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
        assertEquals(listOf("unanswered", "permanent", "answered-active"), list.map { it.conversationId })
    }

    @Test fun `resumesAt follows ConversaEstado pause rule and stays null when unanswered, permanent, limit-paused or shared`() {
        val pausedAt = now - 20 * 60_000L
        val bindings = listOf(
            MessagingBindingEntity("answered", "Bruno", "c1", paused = true, lastSeenAt = pausedAt, pausedAt = pausedAt),
            MessagingBindingEntity("unanswered", "Diego", "c2", paused = false, lastSeenAt = pausedAt, pausedAt = 0L),
            MessagingBindingEntity("permanent", "Paulo", "c3", paused = true, lastSeenAt = pausedAt, pausedAt = 0L),
            MessagingBindingEntity(
                "limit", "Renato", "c4", paused = true, lastSeenAt = pausedAt, pausedAt = pausedAt,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
            ),
            MessagingBindingEntity("shared-a", "Marcos A", "c5", paused = true, lastSeenAt = pausedAt, pausedAt = pausedAt),
            MessagingBindingEntity("shared-b", "Marcos B", "c5", paused = false, lastSeenAt = pausedAt, pausedAt = 0L),
        )
        val sessions = listOf("answered", "unanswered", "permanent", "limit", "shared-a").map { session(it) }
        val byId = waitingForBarber(bindings, sessions, clients, now = now).associateBy { it.conversationId }
        assertEquals(pausedAt + PAUSE_AUTO_RESUME_MS, byId.getValue("answered").resumesAt)
        assertNull(byId.getValue("unanswered").resumesAt)
        assertNull(byId.getValue("permanent").resumesAt)
        assertNull(byId.getValue("limit").resumesAt)
        assertNull(byId.getValue("shared-a").resumesAt)
    }

    @Test fun `unanswered requests come before answered ones and each group keeps oldest-first order`() {
        val bindings = listOf(
            MessagingBindingEntity("resp-antiga", "Carlos", "c1", paused = true, lastSeenAt = now, pausedAt = now - 10 * 60_000L),
            MessagingBindingEntity("resp-recente", "André", "c2", paused = true, lastSeenAt = now, pausedAt = now - 40 * 60_000L),
            MessagingBindingEntity("sem-recente", "Lucas", "c3", paused = false, lastSeenAt = now, pausedAt = 0L),
            MessagingBindingEntity("sem-antiga", "Rafael", "c4", paused = false, lastSeenAt = now, pausedAt = 0L),
        )
        val sessions = listOf(
            session("resp-antiga", at = now - 2 * 3_600_000L),
            session("resp-recente", at = now - 3_600_000L),
            session("sem-recente", at = now - 5 * 60_000L),
            session("sem-antiga", at = now - 30 * 60_000L),
        )
        val list = waitingForBarber(bindings, sessions, clients, now = now)
        assertEquals(listOf("sem-antiga", "sem-recente", "resp-antiga", "resp-recente"), list.map { it.conversationId })
    }

    @Test fun `loop breaker wait in HUMAN is not listed as waiting for barber while explicit requests stay`() {
        val pausedAt = now - 10 * 60_000L
        val bindings = listOf(
            MessagingBindingEntity(
                "loop-human", "Lucas", "c1", paused = false, lastSeenAt = pausedAt,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT, pausedAt = pausedAt,
            ),
            MessagingBindingEntity("explicit-ask", "Maria", "c2", paused = false, lastSeenAt = pausedAt, pausedAt = 0L),
        )
        val sessions = listOf(session("loop-human", at = pausedAt), session("explicit-ask", at = pausedAt))
        val list = waitingForBarber(bindings, sessions, clients, now = now)
        assertEquals(listOf("explicit-ask"), list.map { it.conversationId })
    }

    @Test fun `equal requestedAt ties break by pt-BR collation and conversationId even under Turkish locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val sameAt = now - 10 * 60_000L
            val atila = binding("c-atila", null, label = "Átila")
            val igor = binding("c-igor", null, label = "Igor")
            val zelia = binding("c-zelia", null, label = "Zélia")
            val sessions = listOf(atila, igor, zelia).map { session(it.conversationId, at = sameAt) }

            val list1 = waitingForBarber(listOf(zelia, igor, atila), sessions, emptyList(), now = now)
            val list2 = waitingForBarber(listOf(igor, zelia, atila), sessions, emptyList(), now = now)
            assertEquals(listOf("Átila", "Igor", "Zélia"), list1.map { it.name })
            assertEquals(list1.map { it.conversationId }, list2.map { it.conversationId })

            // Empate só de caixa (SECONDARY) e empate idêntico desempatam por nome exato e conversationId.
            val mariaB = binding("b-maria", null, label = "Maria")
            val mariaA = binding("a-maria", null, label = "Maria")
            val igorLower = binding("z-igor", null, label = "igor")
            val tieSessions = listOf(igor, igorLower, mariaB, mariaA).map { session(it.conversationId, at = sameAt) }
            val tieList = waitingForBarber(listOf(igorLower, mariaB, igor, mariaA), tieSessions, emptyList(), now = now)
            assertEquals(listOf("c-igor", "z-igor", "a-maria", "b-maria"), tieList.map { it.conversationId })
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test(timeout = 30_000)
    fun `implausible pre-2020 and future timestamps become null and sort after valid requests by name`() {
        val minPlausible = 1_577_836_800_000L // 2020-01-01T00:00:00Z
        val maxSkew = 5 * 60_000L
        val validOld = binding("valid-old", null, label = "Zélia")
        val validSkewEdge = binding("valid-skew", null, label = "Bruno")
        val validMinEpoch = binding("valid-min", null, label = "Carlos")
        val pre2020 = binding("pre-2020", null, label = "Átila")
        val futureBeyond = binding("future-beyond", null, label = "Beatriz")
        val zeroAt = binding("zero-at", null, label = "Daniel")
        val negativeAt = binding("neg-at", null, label = "Eduardo")

        val bindings = listOf(negativeAt, futureBeyond, validSkewEdge, pre2020, validOld, zeroAt, validMinEpoch)
        val sessions = listOf(
            session("valid-min", at = minPlausible),
            session("valid-old", at = now - 60_000L),
            session("valid-skew", at = now + maxSkew),
            session("pre-2020", at = minPlausible - 1L),
            session("future-beyond", at = now + maxSkew + 1L),
            session("zero-at", at = 0L),
            session("neg-at", at = -10_000L),
        )

        val list = waitingForBarber(bindings, sessions, emptyList(), now = now)
        assertEquals(
            listOf("valid-min", "valid-old", "valid-skew", "pre-2020", "future-beyond", "zero-at", "neg-at"),
            list.map { it.conversationId },
        )
        val byId = list.associateBy { it.conversationId }
        assertEquals(minPlausible, byId.getValue("valid-min").requestedAt)
        assertEquals(now - 60_000L, byId.getValue("valid-old").requestedAt)
        assertEquals(now + maxSkew, byId.getValue("valid-skew").requestedAt)
        assertNull(byId.getValue("pre-2020").requestedAt)
        assertNull(byId.getValue("future-beyond").requestedAt)
        assertNull(byId.getValue("zero-at").requestedAt)
        assertNull(byId.getValue("neg-at").requestedAt)

        // Consistência exata com formatAskedAgo nas fronteiras.
        val fallback = "Pediu para falar com alguém do salão"
        assertEquals("Pediu agora", formatAskedAgo(now + maxSkew, now))
        assertEquals(fallback, formatAskedAgo(now + maxSkew + 1L, now))
        assertEquals(fallback, formatAskedAgo(minPlausible - 1L, now))
        assertEquals(fallback, formatAskedAgo(-10_000L, now))

        // Com relógio de referência inválido (now <= 0L), nenhum timestamp é confiável.
        val badClock = waitingForBarber(listOf(validOld), listOf(session("valid-old", at = now - 60_000L)), emptyList(), now = 0L)
        assertNull(badClock.single().requestedAt)
        assertEquals(fallback, formatAskedAgo(now - 60_000L, 0L))
    }
}
