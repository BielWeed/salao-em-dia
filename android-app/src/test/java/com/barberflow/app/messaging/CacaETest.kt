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

    // ---------- Achado 3: segunda fala da dona (notificacao dispensada) renova a hora da pausa ----------

    @Test fun `caca E3 - second owner speech in a dismissed notification renews the one hour pause`() = runBlocking {
        t = clock
        val first = event("e3-own1", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(first)))
        assertTrue(db.dao().messagingBinding(chat)!!.pausedAt >= first.timestamp)

        t = clock + 50 * 60_000L
        val second = event("e3-own2", "Já estou vendo seu horário", own = true, time = t - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(first, second)))
        assertTrue("a pausa conta da ultima fala", db.dao().messagingBinding(chat)!!.pausedAt >= second.timestamp)

        // 61 min depois da 1a fala, 11 min depois da 2a: o robo continua calado.
        t = clock + 61 * 60_000L
        assertNull(proc().process(batch(first, second, event("e3-m1", "oi", t - 500L))))
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().messagingBinding(chat)!!.paused)
    }

    @Test fun `caca E3 - control - pause without deadline is not turned into a timed one by a dismissed notification`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(db.dao().messagingBinding(chat)!!.copy(paused = true, pausedAt = 0L))
        proc(snapshotCurrent = { false }).process(batch(event("e3c-own", "Já falo com você", own = true, time = t - 1_000L)))
        assertEquals(0L, db.dao().messagingBinding(chat)?.pausedAt)
    }

    @Test fun `caca E3 - control - client linked to another chat keeps the pause without deadline`() = runBlocking {
        t = clock
        val other = "wa:" + "b".repeat(64)
        bindings.observe(other, "Outro", clock)
        db.dao().saveMessagingBinding(db.dao().messagingBinding(other)!!.copy(clientId = "client", paused = true, pausedAt = 0L))
        db.dao().saveMessagingBinding(db.dao().messagingBinding(chat)!!.copy(paused = true, pausedAt = 5_000L))
        proc(snapshotCurrent = { false }).process(batch(event("e3d-own", "Já falo com você", own = true, time = t - 1_000L)))
        assertEquals(5_000L, db.dao().messagingBinding(chat)?.pausedAt)
    }

    // ---------- Achado 4: pausa global do robo nao impede gravar a pausa da conversa ----------

    @Test fun `caca E4 - owner speech in a dismissed notification pauses the chat even while the robot is paused`() = runBlocking {
        settings.paused = true
        val own = event("e4-own", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        assertTrue("a fala da dona tem que pausar a conversa no banco", db.dao().messagingBinding(chat)!!.paused)
    }

    @Test fun `caca E4 - service path records the owner speech while the robot is paused`() = runBlocking {
        settings.paused = true
        val own = event("e4b-own", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        proc().recordOwnerSpeechOfStaleBatch(batch(own))
        assertTrue(db.dao().messagingBinding(chat)!!.paused)
    }

    @Test fun `caca E4 - control - normal path already pauses the chat while the robot is paused`() = runBlocking {
        settings.paused = true
        val own = event("e4c-own", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        assertNull(proc().process(batch(own)))
        assertTrue(db.dao().messagingBinding(chat)!!.paused)
    }

    @Test fun `caca E4 - control - listener dropped leaves the owner speech for the tray re-read`() = runBlocking {
        settings.setListenerConnected(false)
        val own = event("e4d-own", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        // No servico, authorized() e falso com o ouvinte caido.
        OperationalMessageProcessor(db, gated, { false }, now = { t }, settings = settings).recordOwnerSpeechOfStaleBatch(batch(own))
        assertFalse(db.dao().messagingBinding(chat)!!.paused)
        assertFalse(eventSeen("e4d-own"))
    }

    // ---------- Achado 5: pausa vencida + queda do ouvinte no meio nao queima a mensagem do cliente ----------

    @Test fun `caca E5 - expired pause and listener drop in the middle do not burn the client message`() = runBlocking {
        t = clock
        assertTrue(bindings.pause(chat, now = t - 2 * hour))
        settings.setListenerConnected(false)
        val calls = AtomicInteger(0)
        val dropping = OperationalMessageProcessor(
            db, gated, { calls.getAndIncrement() == 0 }, now = { t }, onDispatch = { expected = it }, settings = settings,
        )
        val m = event("e5-m1", "oi", t - 1_000L)
        assertNull(dropping.process(batch(m)))
        assertFalse("a mensagem do cliente nao pode ser marcada como vista", eventSeen("e5-m1"))
        assertTrue(db.dao().messagingBinding(chat)!!.paused)

        // O ouvinte volta e a releitura da bandeja traz a mensagem: a pausa venceu e o robo responde.
        settings.setListenerConnected(true)
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(m)))
        assertEquals(1, fake.sent.size)
    }

    @Test fun `caca E5 - control - expired pause with the robot really off still records and stays silent`() = runBlocking {
        t = clock
        assertTrue(bindings.pause(chat, now = t - 2 * hour))
        val calls = AtomicInteger(0)
        val off = OperationalMessageProcessor(
            db, gated, { calls.getAndIncrement() == 0 }, now = { t }, onDispatch = { expected = it }, settings = settings,
        )
        assertNull(off.process(batch(event("e5c-m1", "oi", t - 1_000L))))
        assertTrue(eventSeen("e5c-m1"))
        assertTrue(fake.sent.isEmpty())
    }
}
