package com.barberflow.app.messaging

import androidx.sqlite.db.SimpleSQLiteQuery
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca G (20/12/2026): achados da segunda leitura do Gemini na revisao do Salao 0.5.29, conferidos no Barber Flow.
 * G2 (teto de 25 falas pegava as MAIS ANTIGAS), G3 (ouvinte caido nao gravava a fala da dona de uma notificacao dispensada)
 * e G4 (a fala da dona numa notificacao dispensada nao dava prazo a uma pausa sem prazo). Relogio `t` da base.
 */
class CacaGTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    private fun eventSeen(key: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(key)),
        ).use { it.moveToFirst() }

    /** `n` respostas do robo ja enviadas (linhas SENT na fila) e o eco de cada uma como fala "propria" da notificacao. */
    private suspend fun robotEchoes(n: Int, firstAt: Long, stepMs: Long): List<OperationalEvent> =
        (0 until n).map { i ->
            val body = "Resposta do robô número $i"
            db.dao().enqueue(OutboxEntity("echo-$i", chat, body, "echo-$i", state = "SENT", attempts = 1))
            OperationalEvent("g-echo-$i", body, firstAt + i * stepMs, own = true)
        }

    /** O processador do servico com o ouvinte caido: `authorized()` e falso (ver WhatsAppNotificationService). */
    private fun processorWithListenerDown(snapshotCurrent: suspend () -> Boolean = { true }) =
        OperationalMessageProcessor(db, gated, { false }, now = { t }, settings = settings, snapshotCurrent = snapshotCurrent)

    private suspend fun binding() = requireNotNull(db.dao().messagingBinding(chat))

    // ---------- G2: o teto de 25 falas guarda as MAIS RECENTES ----------

    @Test fun `caca G2 - process - more than 25 carried events - the latest owner speech still keeps the robot silent`() = runBlocking {
        t = clock
        val echoes = robotEchoes(30, firstAt = clock - 50 * minute, stepMs = 10_000L)
        val speech = event("g2a-own", "Pode deixar que eu atendo", own = true, time = clock - 20 * minute)
        assertNull(proc().process(batch(event("g2a-m1", "oi", clock - 1_000L)), emptyMap(), echoes + speech))
        assertTrue("o robo nao pode responder por cima da dona: ${fake.sent}", fake.sent.isEmpty())
        assertTrue(binding().paused)
        assertEquals("a pausa conta da ultima fala da dona", speech.timestamp, binding().pausedAt)
    }

    @Test fun `caca G2 - process - more than 25 carried owner speeches - the pause counts from the newest`() = runBlocking {
        t = clock
        val speeches = (0 until 30).map { i ->
            event("g2b-own$i", "Falei de novo $i", own = true, time = clock - 50 * minute + i * minute)
        }
        assertNull(proc().process(batch(event("g2b-m1", "oi", clock - 1_000L)), emptyMap(), speeches))
        assertTrue(fake.sent.isEmpty())
        assertEquals(speeches.last().timestamp, binding().pausedAt)
    }

    @Test fun `caca G2 - dismissed notification - more than 25 carried events - the latest owner speech still pauses the chat`() = runBlocking {
        t = clock
        val echoes = robotEchoes(30, firstAt = clock - 50 * minute, stepMs = 10_000L)
        val speech = event("g2c-own", "Pode deixar que eu atendo", own = true, time = clock - 20 * minute)
        proc().recordOwnerSpeechOfStaleBatch(batch(speech), echoes)
        assertTrue("a fala mais recente da dona tem que pausar a conversa", binding().paused)
        assertEquals(speech.timestamp, binding().pausedAt)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `caca G2 - control - up to 25 carried events behave as before`() = runBlocking {
        t = clock
        val echoes = robotEchoes(24, firstAt = clock - 50 * minute, stepMs = 10_000L)
        val speech = event("g2d-own", "Pode deixar que eu atendo", own = true, time = clock - 20 * minute)
        assertNull(proc().process(batch(event("g2d-m1", "oi", clock - 1_000L)), emptyMap(), echoes + speech))
        assertTrue(fake.sent.isEmpty())
        assertEquals(speech.timestamp, binding().pausedAt)
    }
}
