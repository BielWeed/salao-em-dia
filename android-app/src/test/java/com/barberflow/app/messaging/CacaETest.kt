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

    @Test fun `caca E3 - expired pause - owner speech in a dismissed notification opens a new pause counted from it`() = runBlocking {
        t = clock
        assertTrue(bindings.pause(chat, now = clock - 2 * hour))
        val speech = event("e3e-own", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        assertNull(proc(snapshotCurrent = { false }).process(batch(speech)))
        assertTrue("a pausa nova conta da fala", db.dao().messagingBinding(chat)!!.pausedAt >= speech.timestamp)

        // 30 min depois a mensagem do cliente continua sem resposta: a hora da dona ainda nao acabou.
        t = clock + 30 * 60_000L
        assertNull(proc().process(batch(event("e3e-m1", "oi", t - 500L))))
        assertTrue(fake.sent.isEmpty())
        assertTrue(db.dao().messagingBinding(chat)!!.paused)
    }

    // Caca G4 (20/12/2026) INVERTEU este teste: ele travava "pausa sem prazo nao ganha prazo pela notificacao dispensada",
    // mas o caminho normal da a hora a ela (pausa sem prazo + fala da dona = 1 hora contada da fala) e deixar a conversa presa
    // sem prazo so porque a notificacao sumiu era a diferenca. O cliente ligado a outra conversa continua sem prazo (teste abaixo).
    @Test fun `caca E3 - pause without deadline gets the one hour from the owner speech in a dismissed notification (caca G4)`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(db.dao().messagingBinding(chat)!!.copy(paused = true, pausedAt = 0L))
        val own = event("e3c-own", "Já falo com você", own = true, time = t - 1_000L)
        proc(snapshotCurrent = { false }).process(batch(own))
        assertEquals(own.timestamp, db.dao().messagingBinding(chat)?.pausedAt)
        assertTrue(fake.sent.isEmpty())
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

    // Caca G3 (20/12/2026) INVERTEU este teste: ele travava "ouvinte caido adia a fala da dona para a releitura da bandeja",
    // mas de uma notificacao DISPENSADA a fala nao volta na releitura e se perdia (o robo respondia por cima da dona na
    // proxima mensagem). Agora grava e pausa com prazo; a releitura (notificacao so ilegivel) traz a mesma fala ja gravada
    // e nao pausa de novo (provado em CacaGTest, caca G3).
    @Test fun `caca E4 - listener dropped - records the owner speech of a dismissed notification (caca G3)`() = runBlocking {
        settings.setListenerConnected(false)
        val own = event("e4d-own", "Pode deixar que eu atendo", own = true, time = t - 1_000L)
        // No servico, authorized() e falso com o ouvinte caido.
        OperationalMessageProcessor(db, gated, { false }, now = { t }, settings = settings).recordOwnerSpeechOfStaleBatch(batch(own))
        assertTrue(db.dao().messagingBinding(chat)!!.paused)
        assertTrue(eventSeen("e4d-own"))
        assertTrue(fake.sent.isEmpty())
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

    // ---------- Achado 7: a hora da pausa conta da fala da dona, nao de quando o robo a viu ----------

    @Test fun `caca E7 - pause counts one hour from the owner speech even when the robot sees it late`() = runBlocking {
        t = clock
        val speech = event("e7-own", "Pode deixar que eu atendo", own = true, time = clock - 40 * 60_000L)
        assertNull(proc().process(batch(speech, event("e7-m1", "oi", clock - 500L))))
        assertEquals("a pausa conta da fala, nao do momento em que o robo a viu", speech.timestamp, db.dao().messagingBinding(chat)?.pausedAt)
        assertTrue(db.dao().messagingBinding(chat)!!.paused)

        // 61 min depois da fala (21 depois de o robo ve-la): a hora acabou e o robo volta.
        t = speech.timestamp + 61 * 60_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("e7-m2", "quero cortar", t - 500L))))
        assertEquals(1, fake.sent.size)
    }

    @Test fun `caca E7 - same rule for a dismissed notification handled by the service path`() = runBlocking {
        t = clock
        val speech = event("e7b-own", "Pode deixar que eu atendo", own = true, time = clock - 40 * 60_000L)
        proc().recordOwnerSpeechOfStaleBatch(batch(speech))
        assertEquals(speech.timestamp, db.dao().messagingBinding(chat)?.pausedAt)
    }

    @Test fun `caca E7 - a late older speech never moves a later pause backwards`() = runBlocking {
        t = clock
        assertTrue(bindings.pause(chat, now = clock - 5 * 60_000L))
        val older = event("e7c-own", "Já falo com você", own = true, time = clock - 30 * 60_000L)
        assertNull(proc().process(batch(older, event("e7c-m1", "oi", clock - 500L))))
        assertEquals(clock - 5 * 60_000L, db.dao().messagingBinding(chat)?.pausedAt)
    }

    @Test fun `caca E7 - fresh owner speech pauses from its own time`() = runBlocking {
        t = clock
        val speech = event("e7d-own", "Pode deixar que eu atendo", own = true, time = clock - 2_000L)
        assertNull(proc().process(batch(speech)))
        assertEquals(speech.timestamp, db.dao().messagingBinding(chat)?.pausedAt)
    }
}
