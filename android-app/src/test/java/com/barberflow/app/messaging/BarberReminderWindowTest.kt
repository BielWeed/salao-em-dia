package com.barberflow.app.messaging

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A regra 2 do dono (18/12/2026): enquanto o barbeiro nao responde, no maximo UM lembrete a cada 10 minutos e TRES por espera.
 * Aqui a borda do aviso/lembrete ADIADO: a janela de 10 min conta de quando ele realmente saiu, nao de quando foi criado.
 */
class BarberReminderWindowTest : BarberWaitingTestBase() {
    /** Adia a confirmacao do pedido: a notificacao foi trocada enquanto o robo esperava o ritmo de resposta. */
    private suspend fun askAndDefer(id: String, atMinutes: Long) {
        t = clock + atMinutes * 60_000L
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event(id, "atendente", t)))
    }

    @Test fun `a request that was deferred and only goes out 10 minutes later starts the reminder window when it really left`() = runBlocking {
        askAndDefer("ask", 0)
        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:ask")?.state)
        clientSays("bubble", "alô?", 10)
        assertEquals("o aviso adiado sai no balão seguinte", listOf(confirmation), sent())
        t += 1_000L
        proc().process(batch(event("again", "aguardo", t)))
        assertEquals("um segundo depois do aviso NÃO vem lembrete", listOf(confirmation), sent())
        clientSays("m19", "oi", 19)
        assertEquals("9 min depois do aviso ainda é silêncio", listOf(confirmation), sent())
        clientSays("m21", "oi", 21)
        assertEquals("10 min depois de quando o aviso saiu, sai o lembrete", listOf(confirmation, reminder), sent())
    }

    @Test fun `a reminder that was deferred and only goes out later also restarts the window`() = runBlocking {
        clientSays("ask", "atendente", 0)
        // Aos 11 min o lembrete fica adiado (notificação trocada); a linha existe, PENDENTE, com a hora de 11 min.
        t = clock + 11 * 60_000L
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("m11", "oi", t)))
        assertEquals(listOf(confirmation), sent())
        assertEquals("PENDING", db.dao().outboxMessage("reply:m11")?.state)
        clientSays("m25", "oi?", 25)
        assertEquals("o lembrete adiado sai", listOf(confirmation, reminder), sent())
        t += 1_000L
        proc().process(batch(event("m25b", "oi??", t)))
        assertEquals("um segundo depois do lembrete não vem outro", listOf(confirmation, reminder), sent())
        clientSays("m36", "oi", 36)
        assertEquals("10 min depois de quando ele saiu, sim", listOf(confirmation, reminder, reminder), sent())
    }
}
