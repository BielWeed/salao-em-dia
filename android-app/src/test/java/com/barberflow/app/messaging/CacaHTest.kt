package com.barberflow.app.messaging

import android.Manifest
import androidx.sqlite.db.SimpleSQLiteQuery
import com.barberflow.app.RestoreCompletion
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.eraseAllLocalData
import com.barberflow.app.restoreThenClearPreferences
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import com.barberflow.app.validateAndRestoreWithCompletion
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import org.robolectric.Shadows.shadowOf

/**
 * Caca H (20/12/2026): sete achados da terceira leitura do Gemini no robo do Barber Flow, cada um conferido por um teste que roda
 * de ponta a ponta pelo OperationalMessageProcessor. Relogio `t` da base.
 *
 * Aqui ficam so os que REPRODUZEM (H2 a H7), todos @Ignore ate a correcao. O H1 (pausa sem prazo ganha 1 hora com a fala da dona numa
 * notificacao viva) NAO e defeito: a caca G4 decidiu esse desenho de proposito (ver CacaGTest G4 e CacaETest E3).
 */
class CacaHTest : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    private suspend fun binding() = requireNotNull(db.dao().messagingBinding(chat))

    private fun watch() = RobotWatchState(context, now = { t })

    /** O processador do servico com a janela de cegueira lida do mesmo estado de vigia que o servico usa. */
    private fun procBlind(
        adapter: MessagingAdapter = gated,
        pacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
    ) = OperationalMessageProcessor(
        db, adapter, { !settings.paused }, now = { t }, onDispatch = { expected = it }, settings = settings,
        replyPacing = pacing, snapshotCurrent = snapshotCurrent,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    /** Leva a conversa ate a tela de revisao ("1" confirma), um segundo entre cada mensagem. */
    private suspend fun goToReview() {
        for ((i, body) in listOf("oi", "1", "1", "1", "1", "1").withIndex()) {
            t += 1000
            proc().process(batch(event("pre$i", body, t)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        fake.sent.clear()
    }

    private suspend fun confirmedBookings(): List<AppointmentEntity> = db.dao().appointments().first().filter { it.status == "CONFIRMED" }

    private fun eventSeen(key: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(key)),
        ).use { it.moveToFirst() }

    // ---------- H2: a notificacao some DENTRO da transacao e a fala da dona se perde ----------

    @Test fun `caca H2 - notification dismissed inside the transaction - the owner speech still pauses the chat`() = runBlocking {
        t = clock
        val client = event("h2-m1", "Quero 15h", clock - 2_000L)
        val own = event("h2-own", "Pode vir", clock - 1_000L, own = true)
        var calls = 0
        // 1a consulta (antes da transacao): a notificacao esta la. Da 2a em diante: a dona abriu o WhatsApp e ela sumiu.
        assertNull(proc(snapshotCurrent = { ++calls <= 1 }).process(batch(client, own)))
        val afterTurn1 = "pausada=${binding().paused} falaGravada=${eventSeen("h2-own")}"

        // O servico reinicia (memoria da fila perdida): a proxima mensagem do cliente chega sozinha.
        t += 15 * minute
        proc().process(batch(event("h2-m2", "Fechado, obrigado", t - 500L)))
        assertTrue("o robo respondeu por cima da dona ($afterTurn1): ${fake.sent}", fake.sent.isEmpty())

        // Terceiro turno: a pausa de 1 hora conta da fala da dona. Passada ela o robo volta e responde UMA vez so.
        t += 50 * minute
        proc().process(batch(event("h2-m3", "Oi", t - 500L)))
        assertEquals("depois da pausa o robo volta e responde uma vez: ${fake.sent}", 1, fake.sent.size)
    }

    // ---------- H3: fala da dona feita ANTES da janela de cegueira cobre a mensagem respondida depois ----------

    @Test fun `caca H3 - blind window - an owner speech before the window still covers the client message answered after it`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 65 * minute; lastAliveAt = t0 + 65 * minute }
        t = t0 + 65 * minute
        val own = event("h3a-own", "Pode vir às 15h", time = t0 - 10 * minute, own = true)
        val client = event("h3a-m1", "Fechado, obrigado!", time = t0 + 20 * minute)
        assertNull(procBlind().process(batch(own, client), receivedAt = mapOf(own.eventKey to t, client.eventKey to t)))
        assertTrue("a dona falou 30 min antes da mensagem: o robo nao responde por cima: ${fake.sent}", fake.sent.isEmpty())
        assertTrue(binding().paused)

        // Proximo turno: a pausa de 1 hora da fala da dona ja passou, o cliente fala de novo e o robo responde UMA vez so.
        t += minute
        procBlind().process(batch(own, client, event("h3a-m2", "Oi", t - 500L)), receivedAt = mapOf(own.eventKey to t, client.eventKey to t))
        assertEquals("a conversa voltou depois da pausa: ${fake.sent}", 1, fake.sent.size)
    }

    @Test fun `caca H3 - blind window - the same owner speech carried from a replaced notification also covers the client message`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 65 * minute; lastAliveAt = t0 + 65 * minute }
        t = t0 + 65 * minute
        val own = event("h3b-own", "Pode vir às 15h", time = t0 - 10 * minute, own = true)
        val client = event("h3b-m1", "Fechado, obrigado!", time = t0 + 20 * minute)
        assertNull(
            procBlind().process(
                batch(client),
                receivedAt = mapOf(own.eventKey to t, client.eventKey to t),
                carriedOwnEvents = listOf(own),
            ),
        )
        assertTrue("a fala carregada da dona cobre a mensagem: ${fake.sent}", fake.sent.isEmpty())
        assertTrue(binding().paused)

        t += minute
        procBlind().process(
            batch(client, event("h3b-m2", "Oi", t - 500L)),
            receivedAt = mapOf(own.eventKey to t, client.eventKey to t),
            carriedOwnEvents = listOf(own),
        )
        assertEquals("a conversa voltou depois da pausa: ${fake.sent}", 1, fake.sent.size)
    }

    // ---------- H4: nova tentativa na janela de cegueira descarta a 2a mensagem e a confirmacao fica PENDING ----------

    @Test fun `caca H4 - blind window retry - the confirmation of a booked slot is still sent when a second message of the batch left no outbox row`() = runBlocking {
        goToReview()
        val t0 = t + minute
        watch().apply { blindFrom = t0; blindUntil = t0 + 20 * minute; lastAliveAt = t0 + 20 * minute }
        t = t0 + 20 * minute
        val e1 = event("h4-e1", "1", time = t0 + 5 * minute)
        val e2 = event("h4-e2", "1", time = t0 + 6 * minute)
        val receivedAt = mapOf(e1.eventKey to t, e2.eventKey to t)
        var failNext = true
        val flaky = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult =
                if (failNext) {
                    failNext = false
                    SendResult.Unavailable("queda transitoria")
                } else {
                    gated.send(conversationId, body)
                }
        }

        procBlind(adapter = flaky).process(batch(e1, e2), receivedAt)
        assertEquals("o horario ja esta na agenda", 1, confirmedBookings().size)
        assertEquals("PENDING", db.dao().outboxMessage("reply:h4-e1")?.state)
        assertTrue(fake.sent.isEmpty())
        assertEquals(e2.timestamp, binding().lastProcessedAt)

        // O mesmo lote volta na nova tentativa, com a mesma hora de chegada.
        t += 10_000L
        val retry = procBlind(adapter = flaky).process(batch(e1, e2), receivedAt)
        assertEquals("a confirmacao pendente tem que sair na nova tentativa (linha: ${db.dao().outboxMessage("reply:h4-e1")?.state})", SendResult.Sent, retry)
        assertEquals("SENT", db.dao().outboxMessage("reply:h4-e1")?.state)
        assertEquals("a confirmacao sai UMA vez so: ${sent()}", 1, sent().size)
        val confirmationText = sent().single()

        // O mesmo lote volta de novo (a bandeja repete o historico): nada sai de novo e a agenda segue com um horario so.
        t += 10_000L
        procBlind(adapter = flaky).process(batch(e1, e2), receivedAt)
        assertEquals(listOf(confirmationText), sent())
        assertEquals(1, confirmedBookings().size)

        // Proximo turno do cliente: o robo segue o fluxo e nao repete a confirmacao.
        t += 5_000L
        val e3 = event("h4-e3", "obrigado", t - 500L)
        procBlind(adapter = flaky).process(batch(e1, e2, e3), receivedAt + (e3.eventKey to t))
        assertEquals("a confirmacao nao se repete no turno seguinte: ${sent()}", 1, sent().count { it == confirmationText })
        assertEquals(1, confirmedBookings().size)
    }

    // ---------- H5: 2a reconexao junta as janelas e a mensagem da 1a queda, ainda na fila em RAM, e descartada ----------

    @Test fun `caca H5 - merged blind windows - a message of the first outage still waiting in the queue is answered`() = runBlocking {
        val t0 = clock
        val state = watch()
        state.recordAlive(t0, force = true)
        val u1 = t0 + 20 * minute
        t = u1
        state.onListenerConnectedHeartbeat(at = u1)
        val mB = event("h5-b", "oi", time = t0 + 6 * minute)

        // O ouvinte oscila na MESMA instancia do servico (a fila em RAM, com a hora de chegada de mB = u1, nao e limpa).
        t = u1 + 2_000L
        state.recordAlive(t, force = true)
        val u2 = u1 + 4_000L
        t = u2
        state.onListenerConnectedHeartbeat(at = u2)
        assertEquals("as janelas se juntam", t0 to u2, watch().activeBlindWindow(t))

        val result = procBlind().process(batch(mB), receivedAt = mapOf(mB.eventKey to u1))
        assertEquals("a mensagem da 1a queda (14 min) ainda e respondivel pela janela de cegueira", SendResult.Sent, result)
        assertEquals(1, sent().size)

        // A mesma mensagem volta (a bandeja repete o historico): a resposta nao se repete.
        t += 2_000L
        procBlind().process(batch(mB), receivedAt = mapOf(mB.eventKey to u1))
        assertEquals(1, sent().size)

        // Proximo turno do cliente: o robo responde UMA vez a mensagem nova.
        t += 2_000L
        val mC = event("h5-c", "1", time = t - 500L)
        procBlind().process(batch(mB, mC), receivedAt = mapOf(mB.eventKey to u1, mC.eventKey to t))
        assertEquals("a mensagem nova recebe uma resposta so: ${sent()}", 2, sent().size)
    }

    @Test fun `caca H5 control - a message first seen mid-window of a single outage is still not born in the dark`() = runBlocking {
        val t0 = clock
        val state = watch()
        state.recordAlive(t0, force = true)
        val u1 = t0 + 45 * minute
        t = u1
        state.onListenerConnectedHeartbeat(at = u1)
        val m = event("h5c-m", "oi", time = t0 + 5 * minute)
        // Janela de uma queda so (sem juntar): "vista" no meio do escuro e impossivel, e o prazo de 30 min vale como sempre.
        procBlind().process(batch(m), receivedAt = mapOf(m.eventKey to t0 + 6 * minute))
        assertTrue(sent().isEmpty())
        assertEquals(u1, watch().activeBlindResumeAt(t))
    }

    @Test fun `caca H5 - merged blind windows - a message refused live between the two outages is not answered again`() = runBlocking {
        val t0 = clock
        val state = watch()
        state.recordAlive(t0, force = true)
        val u1 = t0 + 5 * minute
        t = u1
        state.onListenerConnectedHeartbeat(at = u1)

        // Robo VIVO entre as quedas: chega atrasada (6 min) uma mensagem nascida DEPOIS da 1a reconexao. Recusada, nada gravado.
        val m1 = event("h5b-m1", "oi", time = t0 + 10 * minute)
        t = t0 + 16 * minute
        assertNull(procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t)))
        assertTrue(sent().isEmpty())

        // 2a queda curta na MESMA instancia (a hora de chegada em RAM de m1 continua t0+16): as janelas se juntam.
        t = t0 + 20 * minute
        state.recordAlive(t, force = true)
        val u2 = t0 + 21 * minute
        t = u2
        state.onListenerConnectedHeartbeat(at = u2)
        assertEquals("as janelas se juntam", t0 to u2, watch().activeBlindWindow(t))

        // Nasceu com o robo vivo: nao nasceu no escuro, e a recusa de antes continua valendo.
        val again = procBlind().process(batch(m1), receivedAt = mapOf(m1.eventKey to t0 + 16 * minute))
        assertNull("a mensagem recusada ao vivo voltou a ser respondida: ${sent()}", again)
        assertTrue("a mensagem recusada ao vivo voltou a ser respondida: ${sent()}", sent().isEmpty())
    }

    // ---------- H6: apagar o 2o balao durante a espera trava a resposta do 1o ----------

    @Test fun `caca H6 - barber request - deleting the second bubble while waiting still delivers the notice of the first`() = runBlocking {
        t = clock
        var valid = true
        val defer = ReplyPacing { valid = false }
        val e1 = event("h6a-e1", "atendente", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6a-e1")?.state)

        t += 2_000L
        valid = true
        val e2 = event("h6a-e2", "alô?", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6a-e1")?.state)
        assertEquals(e2.timestamp, binding().lastProcessedAt)

        // A cliente apaga o 2o balao: a notificacao troca o texto por um marcador de midia, no mesmo segundo.
        t += 1_000L
        val e2Deleted = OperationalEvent("h6a-e2-del", "🚫 Mensagem apagada", e2.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        val result = proc().process(batch(e1, e2Deleted))
        assertEquals("o aviso do pedido de atendente tem que sair: ${db.dao().outboxMessage("reply:h6a-e1")?.state}", SendResult.Sent, result)
        assertEquals(listOf(confirmation), sent())

        // O mesmo lote volta e o cliente escreve de novo: o aviso nao se repete e a conversa segue calada ate a dona devolver.
        t += 1_000L
        proc().process(batch(e1, e2Deleted))
        assertEquals(listOf(confirmation), sent())
        t += 1_000L
        proc().process(batch(e1, e2Deleted, event("h6a-e3", "ok", t)))
        assertEquals(listOf(confirmation), sent())
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
    }

    @Test fun `caca H6 - double tap - deleting the repeated bubble while waiting still delivers the reply of the first`() = runBlocking {
        t = clock
        var valid = true
        val defer = ReplyPacing { valid = false }
        val e1 = event("h6b-e1", "Oi", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6b-e1")?.state)

        t += 2_000L
        valid = true
        val e2 = event("h6b-e2", "Oi", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6b-e1")?.state)

        t += 1_000L
        val e2Deleted = OperationalEvent("h6b-e2-del", "🚫 Mensagem apagada", e2.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        val result = proc().process(batch(e1, e2Deleted))
        assertEquals("a resposta do 1o balao tem que sair: ${db.dao().outboxMessage("reply:h6b-e1")?.state}", SendResult.Sent, result)
        assertEquals(1, sent().size)

        // O mesmo lote volta: a resposta nao se repete. O cliente responde a pergunta: o fluxo anda uma resposta so.
        t += 1_000L
        proc().process(batch(e1, e2Deleted))
        assertEquals(1, sent().size)
        t += 1_000L
        proc().process(batch(e1, e2Deleted, event("h6b-e3", "Maria", t)))
        assertEquals("o fluxo segue com uma resposta nova: ${sent()}", 2, sent().size)
    }

    @Test fun `caca H6 - three bubble burst - deleting the third bubble while waiting still delivers the reply of the first`() = runBlocking {
        t = clock
        var valid = true
        val defer = ReplyPacing { valid = false }
        val e1 = event("h6c-e1", "Oi", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6c-e1")?.state)

        t += 2_000L
        valid = true
        val e2 = event("h6c-e2", "Tudo bem?", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6c-e1")?.state)
        assertNull(db.dao().outboxMessage("reply:h6c-e2"))

        t += 2_000L
        valid = true
        val e3 = event("h6c-e3", "Quero cortar", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2, e3))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6c-e1")?.state)
        assertNull(db.dao().outboxMessage("reply:h6c-e2"))
        assertNull(db.dao().outboxMessage("reply:h6c-e3"))
        assertEquals(e3.timestamp, binding().lastProcessedAt)
        assertTrue(sent().isEmpty())

        t += 1_000L
        val e3Deleted = OperationalEvent("h6c-e3-del", "🚫 Mensagem apagada", e3.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        val result = proc().process(batch(e1, e2, e3Deleted))
        assertEquals("a resposta do 1o balao tem que sair: ${db.dao().outboxMessage("reply:h6c-e1")?.state}", SendResult.Sent, result)
        assertEquals("SENT", db.dao().outboxMessage("reply:h6c-e1")?.state)
        assertEquals(1, sent().size)

        // O mesmo lote volta: a resposta nao se repete.
        t += 1_000L
        assertNull(proc().process(batch(e1, e2, e3Deleted)))
        assertEquals(1, sent().size)
    }

    @Test fun `caca H6 - triple tap - deleting the third repeated option while waiting still delivers the reply of the first`() = runBlocking {
        t = clock
        assertEquals(SendResult.Sent, proc().process(batch(event("h6d-open", "oi", t))))
        fake.sent.clear()

        var valid = true
        val defer = ReplyPacing { valid = false }
        t += 2_000L
        val e1 = event("h6d-e1", "1", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6d-e1")?.state)

        t += 2_000L
        valid = true
        val e2 = event("h6d-e2", "1", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6d-e1")?.state)
        assertNull(db.dao().outboxMessage("reply:h6d-e2"))

        t += 2_000L
        valid = true
        val e3 = event("h6d-e3", "1", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2, e3))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6d-e1")?.state)
        assertNull(db.dao().outboxMessage("reply:h6d-e2"))
        assertNull(db.dao().outboxMessage("reply:h6d-e3"))
        assertEquals(e3.timestamp, binding().lastProcessedAt)
        assertTrue(sent().isEmpty())

        t += 1_000L
        val e3Deleted = OperationalEvent("h6d-e3-del", "🚫 Mensagem apagada", e3.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        val result = proc().process(batch(e1, e2, e3Deleted))
        assertEquals("a resposta do 1o balao tem que sair: ${db.dao().outboxMessage("reply:h6d-e1")?.state}", SendResult.Sent, result)
        assertEquals("SENT", db.dao().outboxMessage("reply:h6d-e1")?.state)
        assertEquals(1, sent().size)

        // O mesmo lote volta: a resposta nao se repete.
        t += 1_000L
        assertNull(proc().process(batch(e1, e2, e3Deleted)))
        assertEquals(1, sent().size)
    }

    @Test fun `caca H6 control - three bubble burst - deleting the third bubble after the first reply was sent sends nothing`() = runBlocking {
        t = clock
        val e1 = event("h6e-e1", "Oi", t)
        val e2 = event("h6e-e2", "Tudo bem?", t + 1_000L)
        val e3 = event("h6e-e3", "Quero cortar", t + 2_000L)
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(e1, e2, e3)))
        assertEquals("SENT", db.dao().outboxMessage("reply:h6e-e1")?.state)
        assertNull(db.dao().outboxMessage("reply:h6e-e2"))
        assertNull(db.dao().outboxMessage("reply:h6e-e3"))
        assertEquals(e3.timestamp, binding().lastProcessedAt)
        assertEquals(1, sent().size)

        t += 1_000L
        val e3Deleted = OperationalEvent("h6e-e3-del", "🚫 Mensagem apagada", e3.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        assertNull(proc().process(batch(e1, e2, e3Deleted)))
        assertEquals(1, sent().size)
    }

    @Test fun `caca H6 control - three bubble burst - deleting all bubbles while waiting sends nothing`() = runBlocking {
        t = clock
        var valid = true
        val defer = ReplyPacing { valid = false }
        val e1 = event("h6f-e1", "Oi", t)
        val e2 = event("h6f-e2", "Tudo bem?", t + 1_000L)
        val e3 = event("h6f-e3", "Quero cortar", t + 2_000L)
        t += 2_000L
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2, e3))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6f-e1")?.state)
        assertEquals(e3.timestamp, binding().lastProcessedAt)
        assertTrue(sent().isEmpty())

        t += 1_000L
        val e1Deleted = OperationalEvent("h6f-e1-del", "🚫 Mensagem apagada", e1.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        val e2Deleted = OperationalEvent("h6f-e2-del", "🚫 Mensagem apagada", e2.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        val e3Deleted = OperationalEvent("h6f-e3-del", "🚫 Mensagem apagada", e3.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        assertNull(proc().process(batch(e1Deleted, e2Deleted, e3Deleted)))
        assertTrue(sent().isEmpty())
    }

    @Test fun `caca H6 control - three bubble burst - the third one moved the conversation and was deleted - the old prompt never comes back`() = runBlocking {
        t = clock
        assertEquals(SendResult.Sent, proc().process(batch(event("h6g-open", "oi", t))))
        fake.sent.clear()
        var valid = true
        val defer = ReplyPacing { valid = false }
        t += 2_000L
        val e1 = event("h6g-e1", "abc", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6g-e1")?.state)

        t += 2_000L
        valid = true
        val e2 = event("h6g-e2", "abc", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2))
        assertNull(db.dao().outboxMessage("reply:h6g-e2"))

        t += 2_000L
        valid = true
        val e3 = event("h6g-e3", "1", t)
        proc(pacing = defer, snapshotCurrent = { valid }).process(batch(e1, e2, e3))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:h6g-e1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:h6g-e3")?.state)

        t += 1_000L
        val e3Deleted = OperationalEvent("h6g-e3-del", "🚫 Mensagem apagada", e3.timestamp, own = false, media = true, mediaFromBodyOnly = true)
        assertNull(proc().process(batch(e1, e2, e3Deleted)))
        assertTrue("o menu antigo nao pode voltar: ${sent()}", sent().isEmpty())
    }

    // ---------- H7: confirmacao de horario ja gravado cancelada sem avisar a dona ----------

    @Test fun `caca H7 - global hourly limit during the wait - the booked slot confirmation that is cancelled warns the owner`() = runBlocking {
        goToReview()
        t += 2_000L
        assertNull(proc(pacing = ReplyPacing { settings.pauseForGlobalHourlyLimit() }).process(batch(event("h7a-c1", "1", t))))
        assertEquals("o horario esta na agenda", 1, confirmedBookings().size)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:h7a-c1")?.state)
        assertFalse("a dona precisa saber que a confirmacao nao saiu", settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:h7a-c1"))
    }

    @Test fun `caca H7 control - a confirmation that went out does not warn the owner`() = runBlocking {
        goToReview()
        t += 2_000L
        assertEquals(SendResult.Sent, proc().process(batch(event("h7k-c1", "1", t))))
        assertEquals(1, sent().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:h7k-c1")?.state)
        assertTrue("confirmacao enviada nao avisa nada", settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test fun `caca H7 - owner pauses the chat during the wait - the booked slot confirmation that is cancelled warns the owner`() = runBlocking {
        goToReview()
        t += 2_000L
        assertNull(proc(pacing = ReplyPacing { bindings.pause(chat, now = t) }).process(batch(event("h7b-c1", "1", t))))
        assertEquals(1, confirmedBookings().size)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:h7b-c1")?.state)
        assertFalse("a dona precisa saber que a confirmacao nao saiu", settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(settings.isConfirmationWarningRecorded("reply:h7b-c1"))
    }

    @Test fun `caca H7 - conversation quota hit by the next batch - the booked slot confirmation that is cancelled warns the owner`() = runBlocking {
        goToReview()
        t += 2_000L
        var valid = true
        proc(pacing = ReplyPacing { valid = false }, snapshotCurrent = { valid }).process(batch(event("h7c-c1", "1", t)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:h7c-c1")?.state)
        assertEquals(1, confirmedBookings().size)

        // A conversa ja gastou a cota do minuto: o lote seguinte estoura o limite e cancela a fila.
        val generation = binding().automationSince
        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { settings.claimOperationalReply(chat, t, generation) }
        t += 1_000L
        assertNull(proc().process(batch(event("h7c-c1", "1", t - 1_000L), event("h7c-c2", "valeu", t))))
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:h7c-c1")?.state)
        assertFalse("a dona precisa saber que a confirmacao nao saiu", settings.dismissedConfirmationWarnings.isEmpty())
    }

    // ---------- Extras do Salao: restauracao/apagar dados e aviso de versao retirada ----------

    @Test fun `caca H extra1 - restore - an Error that is not out of memory while clearing preferences after the commit reports cleanup pending`() = runBlocking {
        val result = runCatching {
            restoreThenClearPreferences(restore = {}, clearPreferences = { throw NoClassDefFoundError("falha ao limpar as preferencias") })
        }
        assertEquals("o banco ja gravou: nunca pode escapar como falha", RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result.getOrNull())
    }

    @Test fun `caca H extra1 - erase all - an Error that is not out of memory while clearing preferences after the commit reports cleanup pending`() = runBlocking {
        val result = runCatching {
            eraseAllLocalData(
                pauseBeforeWrite = {},
                erase = { RestoreCompletion.COMPLETE },
                clearPreferences = { throw NoClassDefFoundError("falha ao limpar as preferencias") },
            )
        }
        assertEquals("o banco ja apagou: nunca pode escapar como falha", RestoreCompletion.PREFERENCES_CLEANUP_PENDING, result.getOrNull())
    }

    @Test fun `caca H extra3 - opening the app with the update withdrawn takes the notice off the tray`() = runBlocking {
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val prefs = context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        UpdateRuntime.resetForTest()
        var now = 1_800_000_000_000L
        val installed = 34
        try {
            UpdateRuntime.selfUpdateEnabled = { true }
            UpdateRuntime.configProvider = {
                UpdateConfiguration(
                    manifestUrl = "https://updates.example.test/manifest.json",
                    publicKey = java.util.Base64.getEncoder().encodeToString(
                        java.security.KeyPairGenerator.getInstance("EC")
                            .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                            .generateKeyPair().public.encoded,
                    ),
                )
            }
            UpdateRuntime.clockMillis = { now }
            UpdateRuntime.installedVersionCodeProvider = { installed }
            val v35 = VerifiedUpdate(
                versionCode = installed + 1,
                versionName = "0.6.35",
                downloadUrl = "https://updates.example.test/releases/v35.apk",
                sha256 = "a".repeat(64),
                expiresAt = now + 30L * 86_400_000L,
            )
            val store = SharedPrefsUpdateCheckStore(context)
            val noticeIssuedAt = 1_799_000_000_000L
            assertTrue(UpdateNotification(context, notifier = { _, _ -> }).notifyIfNew(v35, installed, noticeIssuedAt))
            assertFalse("o aviso da versao 35 esta na bandeja", store.isNotificationCleared())

            // A versao 35 sai do canal; uma hora depois a dona abre o app e a consulta de abertura da rede da resposta "sem versao".
            now += 65 * 60_000L
            // Retirada: o canal serve um manifesto da versao instalada, assinado DEPOIS do que gerou o aviso.
            UpdateRuntime.manifestReader = { com.barberflow.app.update.ManifestReading(null, noticeIssuedAt + 60_000L) }
            UpdateRuntime.runStartupTasks(context)
            assertTrue("a consulta de abertura confirmou que a versao saiu: o aviso dela tem que sair da bandeja", store.isNotificationCleared())
        } finally {
            UpdateRuntime.resetForTest()
            prefs.edit().clear().commit()
        }
    }

    @Test fun `caca H extra4 - restore - a pause that fails before writing leaves the robot memory alone`() = runBlocking {
        var resets = 0
        val hook: () -> Unit = { resets++ }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            val failure = runCatching {
                validateAndRestoreWithCompletion(
                    prepare = { "validado" },
                    pauseBeforeWrite = { error("nao consegui pausar o robo") },
                    restore = { RestoreCompletion.COMPLETE },
                    clearPreferences = {},
                ).let { }
            }.exceptionOrNull()
            assertTrue("a falha da pausa sobe", failure != null)
            assertEquals("nada foi gravado no banco: a memoria do robo (fala da dona, fila) nao pode ser zerada", 0, resets)
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }

    @Test fun `caca H extra4 - erase all - a pause that fails before writing leaves the robot memory alone`() = runBlocking {
        var resets = 0
        val hook: () -> Unit = { resets++ }
        DataMaintenanceLock.addMaintenanceHook(hook)
        try {
            val failure = runCatching {
                eraseAllLocalData(
                    pauseBeforeWrite = { error("nao consegui pausar o robo") },
                    erase = { RestoreCompletion.COMPLETE },
                    clearPreferences = {},
                ).let { }
            }.exceptionOrNull()
            assertTrue("a falha da pausa sobe", failure != null)
            assertEquals("nada foi apagado: a memoria do robo nao pode ser zerada", 0, resets)
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(hook)
        }
    }
}
