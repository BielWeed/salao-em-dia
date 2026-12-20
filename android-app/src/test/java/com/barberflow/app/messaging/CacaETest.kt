package com.barberflow.app.messaging

import androidx.sqlite.db.SimpleSQLiteQuery
import com.barberflow.app.conversation.HumanWaiting
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca E (20/12/2026): achados da revisao da Adega 0.3.3 que valem tambem no Barber Flow. Cada teste falha no codigo
 * anterior a correcao. Relogio `t` da base; nenhum teste depende de outro.
 */
class CacaETest : BarberWaitingTestBase() {
    private val hour = 60 * 60_000L

    private suspend fun goToReview() {
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1_000L
            proc().process(batch(event("pre$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
    }

    private fun eventSeen(key: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(key)),
        ).use { it.moveToFirst() }

    // ---------- Achado 2: confirmacao E aviso de atendente saem juntos quando o ultimo balao foi apagado ----------

    @Test fun `caca E2 - last balloon deleted still sends the confirmation and the barber notice`() = runBlocking {
        goToReview()
        t += 1_000L
        val ts1 = t
        val m1 = event("e2-m1", "1", ts1)
        var valid = true
        assertNull(proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(m1)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:e2-m1")?.state)

        t = ts1 + 2_000L
        val ts2 = t
        val m2 = event("e2-m2", "atendente", ts2)
        valid = true
        assertNull(proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(m1, m2)))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)

        t = ts2 + 2_000L
        val ts3 = t
        val m3 = event("e2-m3", "alô?", ts3)
        valid = true
        assertNull(proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(m1, m2, m3)))
        assertEquals(ts3, db.dao().messagingBinding(chat)?.lastProcessedAt)
        val pendingBefore = db.dao().pendingOutboxForConversation(chat)
        assertTrue("aviso pendente: $pendingBefore", pendingBefore.any { HumanWaiting.isNotice(it.deduplicationKey) })
        assertTrue("confirmacao pendente: $pendingBefore", pendingBefore.any { it.id == "reply:e2-m1" })
        assertTrue(sent().isEmpty())

        // O cliente apaga o balao 3 durante a espera: m1 e m2 seguem intactos.
        t = ts3 + 1_000L
        val deleted = OperationalEvent("e2-m3-gone", "🚫 Mensagem apagada", ts3, own = false, media = true, mediaFromBodyOnly = true)
        proc().process(batch(m1, m2, deleted))
        val all = sent().joinToString(" || ")
        assertTrue("a confirmacao do horario tem que sair: $all", all.contains("Horário confirmado"))
        assertTrue("o aviso de atendente tem que sair: $all", all.contains("avisei a equipe do salão"))
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
    }
}
