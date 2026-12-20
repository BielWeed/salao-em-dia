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

    // ---------- G3: ouvinte caido nao pode fazer a fala da dona (notificacao dispensada) se perder ----------

    @Test fun `caca G3 - service path - listener down - records the owner speech of a dismissed notification and pauses with a deadline`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3a-own", "Pode deixar que eu atendo", own = true, time = clock - 1_000L)
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(own))
        assertTrue(binding().paused)
        assertEquals("a pausa conta da fala da dona, com prazo", own.timestamp, binding().pausedAt)
        assertTrue(eventSeen("g3a-own"))
        assertTrue("so grava, nunca responde", fake.sent.isEmpty())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test fun `caca G3 - process path - listener down - dismissed notification records the owner speech and never answers`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3b-own", "Pode deixar que eu atendo", own = true, time = clock - 1_000L)
        val client = event("g3b-m1", "oi", clock - 500L)
        assertNull(processorWithListenerDown(snapshotCurrent = { false }).process(batch(own, client)))
        assertTrue(binding().paused)
        assertEquals(own.timestamp, binding().pausedAt)
        assertTrue(eventSeen("g3b-own"))
        assertFalse("a mensagem do cliente nao e gravada nem respondida: volta na releitura", eventSeen("g3b-m1"))
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test fun `caca G3 - listener back - the tray re-read neither answers the client nor pauses twice`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3c-own", "Pode deixar que eu atendo", own = true, time = clock - 2_000L)
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(own))
        val pausedAt = binding().pausedAt
        assertEquals(own.timestamp, pausedAt)

        // O ouvinte volta e a bandeja traz a mesma fala da dona e uma mensagem nova do cliente.
        settings.setListenerConnected(true)
        t += 3_000L
        assertNull(proc().process(batch(own, event("g3c-m1", "oi", t - 500L))))
        assertTrue("o robo nao responde por cima da dona", fake.sent.isEmpty())
        assertTrue(binding().paused)
        assertEquals("a releitura nao pausa de novo nem mexe na hora", pausedAt, binding().pausedAt)
    }

    @Test fun `caca G3 - listener down - the robot echo is not taken for the owner and the chat is not stuck`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val echo = robotEchoes(1, firstAt = clock - 2_000L, stepMs = 0L).single()
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(echo))
        assertFalse("eco do robo nao e fala da dona", binding().paused)

        settings.setListenerConnected(true)
        t += 3_000L
        assertEquals(SendResult.Sent, proc().process(batch(echo, event("g3d-m1", "oi", t - 500L))))
        assertEquals(1, fake.sent.size)
    }

    @Test fun `caca G3 - listener down - repeating the recording is harmless`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val own = event("g3e-own", "Pode deixar que eu atendo", own = true, time = clock - 2_000L)
        val down = processorWithListenerDown()
        down.recordOwnerSpeechOfStaleBatch(batch(own))
        val first = binding()
        t += 10 * minute
        down.recordOwnerSpeechOfStaleBatch(batch(own))
        assertEquals("o evento ja gravado nao pausa duas vezes", first.pausedAt, binding().pausedAt)
        assertEquals(first.invalidStreak, binding().invalidStreak)
    }

    @Test fun `caca G3 - listener down - chat without a binding records nothing and leaves the speech for the re-read`() = runBlocking {
        t = clock
        settings.setListenerConnected(false)
        val stranger = "wa:" + "c".repeat(64)
        val own = event("g3f-own", "Pode deixar que eu atendo", own = true, time = clock - 1_000L)
        processorWithListenerDown().recordOwnerSpeechOfStaleBatch(batch(own, chatId = stranger))
        assertNull(db.dao().messagingBinding(stranger))
        assertFalse(eventSeen("g3f-own"))
    }

    // ---------- G4: pausa sem prazo ganha a hora da dona tambem pela notificacao dispensada ----------

    @Test fun `caca G4 - dismissed notification - pause without deadline becomes a one hour pause from the owner speech`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, pausedAt = 0L))
        val own = event("g4a-own", "Já falo com você", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        assertEquals(own.timestamp, binding().pausedAt)
        assertTrue(binding().paused)
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())

        // 61 min depois da fala a hora acabou e o robo volta; antes disso (59 min) ele segue calado.
        assertFalse(pauseExpired(binding(), own.timestamp + PAUSE_AUTO_RESUME_MS - 1L))
        assertTrue(pauseExpired(binding(), own.timestamp + PAUSE_AUTO_RESUME_MS))
    }

    @Test fun `caca G4 - service path - pause without deadline becomes a one hour pause from the owner speech`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, pausedAt = 0L))
        val own = event("g4b-own", "Já falo com você", own = true, time = clock - 40 * minute)
        proc().recordOwnerSpeechOfStaleBatch(batch(own))
        assertEquals("a hora conta da fala, nao de quando o robo a viu", own.timestamp, binding().pausedAt)
    }

    @Test fun `caca G4 - unanswered barber request paused by the limit becomes a one hour pause when the owner answers`() = runBlocking {
        t = clock
        val human = ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 10 * minute, "bk-g4")
        db.dao().saveConversation(human)
        db.dao().saveMessagingBinding(
            binding().copy(paused = true, invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT, pausedAt = 0L),
        )
        assertTrue(isUnansweredHumanLimitPause(binding(), human))

        val own = event("g4c-own", "Oi, aqui é o barbeiro", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        val after = binding()
        assertTrue(after.paused)
        assertEquals("a dona respondeu: a hora conta da fala dela", own.timestamp, after.pausedAt)
        assertEquals("o pedido deixa de ser 'sem resposta'", 0, after.invalidStreak)
        assertFalse(isUnansweredHumanLimitPause(after, human))
        assertTrue(pauseExpired(after, own.timestamp + PAUSE_AUTO_RESUME_MS, human))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `caca G4 - control - normal path gives the same result for the same two cases`() = runBlocking {
        t = clock
        val human = ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 10 * minute, "bk-g4n")
        db.dao().saveConversation(human)
        db.dao().saveMessagingBinding(
            binding().copy(paused = true, invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT, pausedAt = 0L),
        )
        val own = event("g4d-own", "Oi, aqui é o barbeiro", own = true, time = clock - 1_000L)
        assertNull(proc().process(batch(own)))
        assertEquals(own.timestamp, binding().pausedAt)
        assertEquals(0, binding().invalidStreak)
    }

    @Test fun `caca G4 - dismissed notification - a robot echo does not give a deadline to a pause without one`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, pausedAt = 0L))
        val echo = robotEchoes(1, firstAt = clock - 1_000L, stepMs = 0L).single()
        assertNull(proc(snapshotCurrent = { false }).process(batch(echo)))
        assertEquals(0L, binding().pausedAt)
    }

    @Test fun `caca G4 - dismissed notification - blocked chat stays blocked without deadline`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = true, blocked = true, pausedAt = 0L))
        val own = event("g4f-own", "Já falo com você", own = true, time = clock - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(own)))
        assertEquals(0L, binding().pausedAt)
        assertTrue(binding().blocked)
        assertFalse(eventSeen("g4f-own"))
    }

    @Test fun `caca G4 - dismissed notification - an older speech never moves a later pause backwards`() = runBlocking {
        t = clock
        assertTrue(bindings.pause(chat, now = clock - 5 * minute))
        val older = event("g4g-own", "Falei antes", own = true, time = clock - 30 * minute)
        assertNull(proc(snapshotCurrent = { false }).process(batch(older)))
        assertEquals(clock - 5 * minute, binding().pausedAt)
        assertNotNull(db.dao().messagingBinding(chat))
    }
}
