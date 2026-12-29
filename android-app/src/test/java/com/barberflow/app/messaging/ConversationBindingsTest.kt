package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.clientesconversas.ClientesAcoes
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.isContactPreBlock
import com.barberflow.app.contatos.juntoEventKey
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.contatos.soltaEventKey
import com.barberflow.app.contatos.variosEventKey
import com.barberflow.app.conversation.ConversationMenuEntity
import com.barberflow.app.data.*
import com.barberflow.app.instalacao.FuncionamentoStatusTone
import com.barberflow.app.instalacao.buildFuncionamentoStatusLines
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationBindingsTest {
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val id = "wa:" + "a".repeat(64)
    private val other = "wa:" + "b".repeat(64)
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        db.dao().saveClient(ClientEntity("c1", "Maria", ""))
        db.dao().saveClient(ClientEntity("c2", "Maria", ""))
    }
    @After fun close() = db.close()
    @Test fun `resume after the clock was ahead pulls generation and last processed time back to now`() = runBlocking {
        val now = 1_000_000L
        val ahead = now + 86_400_000L
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(id, "Maria", "c1", paused = true, lastSeenAt = now, automationSince = ahead, lastProcessedAt = ahead),
        )
        assertTrue(bindings.resume(id, now))
        val resumed = bindings.get(id)!!
        assertEquals(now, resumed.automationSince)
        assertEquals(now, resumed.lastProcessedAt)
    }
    @Test fun `observed names never link clients and rename preserves confirmed link`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        bindings.observe(other, "Maria", 10)
        assertNotNull(bindings.get(id))
        assertNull(bindings.get(id)!!.clientId)
        assertFalse(bindings.get(id)!!.paused)
        assertFalse(bindings.get(id)!!.blocked)
        assertTrue(bindings.link(id, "c1"))
        bindings.observe(id, "Novo nome", 20)
        assertEquals("c1", bindings.get(id)!!.clientId)
        assertEquals("Novo nome", bindings.get(id)!!.displayLabel)
        assertNull(bindings.get(other)!!.clientId)
        assertFalse(bindings.link(id, "c2"))
        assertFalse(bindings.link(other, "missing"))
        assertTrue(bindings.get(id)!!.paused) // Linking alone never enables automation.
    }
    @Test fun `unlink cancels unsent state preserves delivery evidence and permits explicit relink`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "SERVICE", null, null, null, null, false, 10, "booking"))
        for (state in listOf("PENDING", "UNCERTAIN", "SENT")) db.dao().enqueue(OutboxEntity(state, id, "Resposta", state, state))
        assertTrue(bindings.unlink(id))
        assertNull(bindings.get(id)!!.clientId)
        assertTrue(bindings.get(id)!!.paused)
        assertNull(db.dao().conversation(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("PENDING")!!.state)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("UNCERTAIN")!!.state)
        assertEquals("SENT", db.dao().outboxMessage("SENT")!!.state)
        assertTrue(bindings.link(id, "c2"))
    }
    @Test fun `restore preserves saved pause state for linked paused and blocked conversation bindings`() = runBlocking {
        val blockedId = "wa:" + "c".repeat(64)
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, 20))
        assertFalse(bindings.get(id)!!.paused)

        bindings.observe(other, "Maria Pausada", 10)
        assertTrue(bindings.link(other, "c2"))
        assertTrue(bindings.resume(other, 20))
        assertTrue(bindings.pause(other))
        assertTrue(bindings.get(other)!!.paused)

        bindings.observe(blockedId, "Bloqueado", 10)
        assertTrue(bindings.block(blockedId))

        val backup = LocalDataTransfer(db).exportJson()
        LocalDataTransfer(db).restoreJson(backup)

        val restored = requireNotNull(bindings.get(id))
        assertEquals("c1", restored.clientId)
        assertEquals("Maria", restored.displayLabel)
        assertFalse(restored.paused)
        assertFalse(restored.blocked)
        assertEquals(0L, restored.lastProcessedAt)
        assertEquals(0, restored.invalidStreak)

        val restoredPaused = requireNotNull(bindings.get(other))
        assertEquals("c2", restoredPaused.clientId)
        assertEquals("Maria Pausada", restoredPaused.displayLabel)
        assertTrue(restoredPaused.paused)
        assertFalse(restoredPaused.blocked)
        assertEquals(0L, restoredPaused.lastProcessedAt)
        assertEquals(0, restoredPaused.invalidStreak)

        val restoredBlocked = requireNotNull(bindings.get(blockedId))
        assertNull(restoredBlocked.clientId)
        assertEquals("Bloqueado", restoredBlocked.displayLabel)
        assertTrue(restoredBlocked.paused)
        assertTrue(restoredBlocked.blocked)
        assertEquals(0L, restoredBlocked.lastProcessedAt)
        assertEquals(0, restoredBlocked.invalidStreak)

        assertNotNull(db.dao().client("c1"))
        assertNotNull(db.dao().client("c2"))
    }
    @Test fun `resume discards stale selections resets invalid streak and refuses blocked binding`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        db.dao().saveMessagingBinding(bindings.get(id)!!.copy(invalidStreak = 3))
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, true, 10, "booking"))
        assertTrue(bindings.resume(id))
        assertFalse(bindings.get(id)!!.paused)
        assertEquals(0, bindings.get(id)!!.invalidStreak)
        assertNull(db.dao().conversation(id))
        db.dao().enqueue(OutboxEntity("pending", id, "Resposta", "pending"))
        assertTrue(bindings.pause(id))
        assertTrue(bindings.get(id)!!.paused)
        assertEquals("CANCELLED", db.dao().outboxMessage("pending")!!.state)
        assertTrue(bindings.block(id))
        assertFalse(bindings.resume(id))
    }
    @Test fun `block cancels pending and session keeps client and bookings and survives 7 day prune`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 540, 1080))
        val start = java.time.Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("bk1", "c1", "barber", "cut", start, start + 1_800_000L, "CONFIRMED")))
        bindings.observe(id, "Maria", 10)
        bindings.link(id, "c1")
        bindings.resume(id, 20)
        val expected = bindings.get(id)!!
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "SERVICE", null, null, null, null, false, 20, "bk"))
        db.dao().enqueue(OutboxEntity("pending", id, "Resposta", "pending"))
        assertTrue(bindings.block(id))
        assertTrue(bindings.get(id)!!.blocked)
        assertTrue(bindings.get(id)!!.paused)
        assertNull(db.dao().conversation(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("pending")!!.state)
        assertNotNull(db.dao().client("c1"))
        assertNotNull(db.dao().appointment("bk1"))
        assertTrue(bindings.deliverIfCurrent(expected, { true }) { SendResult.Sent } is SendResult.Unavailable)

        // Vínculo bloqueado sem cliente sobrevive à limpeza de 7 dias e não ocupa o teto de 100 desconhecidos.
        bindings.observe(other, "Spam", 10)
        assertTrue(bindings.block(other))
        bindings.observe("wa:" + "c".repeat(64), "Novo", 10 + 8 * 86_400_000L)
        assertNotNull("Bloqueado deve sobreviver à limpeza de 7 dias", bindings.get(other))
        assertTrue(bindings.get(other)!!.blocked)

        // Desbloquear libera para a próxima mensagem.
        assertTrue(bindings.unblock(id, 100))
        val unblocked = bindings.get(id)!!
        assertFalse(unblocked.blocked)
        assertFalse(unblocked.paused)
        assertTrue(unblocked.automationSince >= 100L)
    }
    @Test fun `relink switches client atomically and invalidates previous session`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        bindings.link(id, "c1")
        bindings.resume(id, 20)
        val before = bindings.get(id)!!
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "SERVICE", null, null, null, null, false, 20, "bk"))
        db.dao().enqueue(OutboxEntity("p", id, "oi", "p"))
        assertTrue(bindings.relink(id, "c2", 30))
        val after = bindings.get(id)!!
        assertEquals("c2", after.clientId)
        assertFalse(after.paused)
        assertTrue(after.automationSince > before.automationSince)
        assertNull(db.dao().conversation(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("p")!!.state)
        assertFalse(bindings.relink(id, "missing", 40))
    }
    @Test fun `final delivery rejects relink and same millisecond resume generation`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        bindings.link(id, "c1")
        bindings.resume(id, 20)
        val expected = bindings.get(id)!!
        var sent = 0
        assertEquals(SendResult.Sent, bindings.deliverIfCurrent(expected, { true }) { sent++; SendResult.Sent })
        bindings.pause(id)
        bindings.resume(id, 20)
        assertTrue(bindings.get(id)!!.automationSince > expected.automationSince)
        assertTrue(bindings.deliverIfCurrent(expected, { true }) { sent++; SendResult.Sent } is SendResult.Unavailable)
        bindings.unlink(id)
        bindings.link(id, "c2")
        bindings.resume(id, 10)
        assertTrue(bindings.deliverIfCurrent(expected, { true }) { sent++; SendResult.Sent } is SendResult.Unavailable)
        assertEquals(1, sent)
    }
    @Test fun `paused unlinked binding survives 7 day prune while active unlinked is pruned`() = runBlocking {
        val staleActive = "wa:" + "d".repeat(64)
        bindings.observe(staleActive, "Antigo ativo", 10)
        bindings.observe(other, "Contato manual", 10)
        assertTrue(bindings.pause(other))
        bindings.observe("wa:" + "c".repeat(64), "Novo", 10 + 8 * 86_400_000L)
        assertNull("Vínculo sem cliente não pausado e antigo continua sendo limpo", bindings.get(staleActive))
        val preserved = bindings.get(other)
        assertNotNull("Vínculo sem cliente pausado pelo barbeiro deve sobreviver à limpeza de 7 dias", preserved)
        assertTrue(preserved!!.paused)
        assertNull(preserved.clientId)
        assertFalse(preserved.blocked)
    }
    @Test fun `link and relink refuse a client already linked to another conversation without modifying either`() = runBlocking {
        bindings.observe(id, "Primeira", 10)
        bindings.observe(other, "Segunda", 20)
        assertTrue(bindings.link(id, "c1"))
        val firstBefore = bindings.get(id)!!
        val secondUnlinkedBefore = bindings.get(other)!!

        assertTrue(bindings.clientLinkedElsewhere(other, "c1"))
        assertFalse(bindings.clientLinkedElsewhere(id, "c1"))

        assertFalse(bindings.link(other, "c1"))
        assertEquals(secondUnlinkedBefore, bindings.get(other))
        assertEquals(firstBefore, bindings.get(id))

        assertFalse(bindings.relink(other, "c1", 30))
        assertEquals(secondUnlinkedBefore, bindings.get(other))
        assertEquals(firstBefore, bindings.get(id))

        assertTrue(bindings.link(other, "c2"))
        assertTrue(bindings.resume(other, 40))
        val secondLinkedBefore = bindings.get(other)!!
        val sessionOther = ConversationSessionEntity(other, "c2", "SERVICE", null, null, null, null, false, 40, "bk-other")
        db.dao().saveConversation(sessionOther)
        db.dao().enqueue(OutboxEntity("pending-other", other, "oi", "pending-other"))

        assertFalse(bindings.relink(other, "c1", 50))
        assertEquals(secondLinkedBefore, bindings.get(other))
        assertEquals(firstBefore, bindings.get(id))
        assertEquals(sessionOther, db.dao().conversation(other))
        assertEquals("PENDING", db.dao().outboxMessage("pending-other")!!.state)
    }
    @Test fun `relink of the same conversation to its own client still returns true`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, 20))
        val before = bindings.get(id)!!
        assertFalse(bindings.clientLinkedElsewhere(id, "c1"))
        assertTrue(bindings.relink(id, "c1", 30))
        assertEquals(before, bindings.get(id))
    }
    @Test fun `shared client cannot be resumed and blocking the stranger frees the real customer`() = runBlocking {
        // Dado antigo: duas conversas no mesmo cadastro (gravadas direto, como no celular do dono).
        bindings.observe(id, "Estranho", 10)
        bindings.observe(other, "Carlos", 10)
        db.dao().saveMessagingBinding(bindings.get(id)!!.copy(clientId = "c1", paused = true))
        db.dao().saveMessagingBinding(bindings.get(other)!!.copy(clientId = "c1", paused = true))
        assertFalse("Devolver ao robô não pode liberar cadastro compartilhado", bindings.resume(other, 20))
        assertTrue(bindings.get(other)!!.paused)

        // Bloquear o estranho tira ele da disputa: o cliente verdadeiro volta a poder ser atendido.
        assertTrue(bindings.block(id))
        assertFalse(bindings.clientLinkedElsewhere(other, "c1"))
        assertTrue(bindings.resume(other, 30))
        assertFalse(bindings.get(other)!!.paused)

        // Desbloquear o estranho recria a disputa, e a checagem volta a enxergá-la.
        assertTrue(bindings.unblock(id, 40))
        assertTrue(bindings.clientLinkedElsewhere(other, "c1"))
    }
    @Test fun `paused unlinked conversations do not fill the 100 new-contact cap`() = runBlocking {
        repeat(100) { n ->
            val conversation = "wa:" + n.toString(16).padStart(64, '0')
            bindings.observe(conversation, "Contato $n", 10)
            assertTrue(bindings.pause(conversation))
        }
        val fresh = "wa:" + "f".repeat(64)
        bindings.observe(fresh, "Novo", 20)
        assertNotNull("Contato novo ainda é registrado depois de 100 conversas pausadas", bindings.get(fresh))
    }
    @Test fun `separate unlinks leaves active clears session menu and pending outbox keeps client and bookings and refuses blocked`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 540, 1080))
        val start = java.time.Instant.parse("2026-09-16T13:00:00Z").toEpochMilli()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("bk1", "c1", "barber", "cut", start, start + 1_800_000L, "CONFIRMED")))
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, 20))
        val before = bindings.get(id)!!
        db.dao().saveMessagingBinding(before.copy(paused = true, invalidStreak = 3))
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "SERVICE", null, null, null, null, false, 20, "bk"))
        db.menus().save(ConversationMenuEntity(id, "SERVICE", "{\"items\":[]}", 20))
        for (state in listOf("PENDING", "UNCERTAIN", "SENT")) db.dao().enqueue(OutboxEntity(state, id, "Resposta", state, state))

        assertTrue(bindings.separate(id, 15))
        val after = requireNotNull(bindings.get(id))
        assertNull(after.clientId)
        assertFalse(after.paused)
        assertFalse(after.blocked)
        assertEquals(0, after.invalidStreak)
        assertEquals(21L, after.automationSince)
        assertNull(db.dao().conversation(id))
        assertNull(db.menus().get(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("PENDING")!!.state)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("UNCERTAIN")!!.state)
        assertEquals("SENT", db.dao().outboxMessage("SENT")!!.state)
        assertNotNull(db.dao().client("c1"))
        assertNotNull(db.dao().appointment("bk1"))
        assertTrue(bindings.deliverIfCurrent(before, { true }) { SendResult.Sent } is SendResult.Unavailable)

        // Bloqueada recusa sem alterar estado nem outbox; inexistente recusa.
        bindings.observe(other, "Bloqueada", 10)
        assertTrue(bindings.link(other, "c2"))
        assertTrue(bindings.block(other))
        val blockedBefore = requireNotNull(bindings.get(other))
        assertFalse(bindings.separate(other, 100))
        assertEquals(blockedBefore, bindings.get(other))
        assertFalse(bindings.separate("wa:" + "9".repeat(64), 100))
    }
    @Test fun `separating one of two conversations on the same client clears clientLinkedElsewhere for the other`() = runBlocking {
        bindings.observe(id, "Estranho", 10)
        bindings.observe(other, "Carlos", 10)
        db.dao().saveMessagingBinding(bindings.get(id)!!.copy(clientId = "c1", paused = false))
        db.dao().saveMessagingBinding(bindings.get(other)!!.copy(clientId = "c1", paused = true))
        assertTrue(bindings.clientLinkedElsewhere(id, "c1"))
        assertTrue(bindings.clientLinkedElsewhere(other, "c1"))

        assertTrue(bindings.separate(id, 30))
        val separated = requireNotNull(bindings.get(id))
        assertNull(separated.clientId)
        assertFalse(separated.paused)
        assertEquals(30L, separated.automationSince)
        assertFalse(bindings.clientLinkedElsewhere(other, "c1"))
        assertTrue(bindings.resume(other, 40))
        assertFalse(bindings.get(other)!!.paused)
    }
    @Test(timeout = 30_000) fun `pause with needsAttention marks conversation as needs-you until operator resumes`() = runBlocking {
        bindings.observe(id, "Bot Ausência", 10)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, 20))
        db.dao().enqueue(OutboxEntity("pending-attn", id, "Resposta", "pending-attn"))

        assertTrue(bindings.pause(id, needsAttention = true))
        val paused = requireNotNull(bindings.get(id))
        assertTrue(paused.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, paused.invalidStreak)
        assertEquals(ConversationDisplayState.NEEDS_YOU, conversationDisplayState(paused, null))
        assertEquals("CANCELLED", db.dao().outboxMessage("pending-attn")!!.state)

        // Default pause without needsAttention keeps owner-took-over state.
        bindings.observe(other, "Cliente Manual", 10)
        assertTrue(bindings.link(other, "c2"))
        assertTrue(bindings.resume(other, 20))
        assertTrue(bindings.pause(other))
        val manualPaused = requireNotNull(bindings.get(other))
        assertTrue(manualPaused.paused)
        assertEquals(0, manualPaused.invalidStreak)
        assertEquals(ConversationDisplayState.OWNER_TOOK_OVER, conversationDisplayState(manualPaused, null))

        // Operator resume resets paused and invalidStreak cleanly.
        assertTrue(bindings.resume(id, 30))
        val resumed = requireNotNull(bindings.get(id))
        assertFalse(resumed.paused)
        assertEquals(0, resumed.invalidStreak)
        assertEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(resumed, null))
    }
    @Test fun `relink preserves pause when conversation is in HUMAN handoff or paused session`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, 20))
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, 20, "bk-human"))
        assertFalse(bindings.get(id)!!.paused)

        assertTrue(bindings.relink(id, "c2", 30))
        val afterHuman = requireNotNull(bindings.get(id))
        assertEquals("c2", afterHuman.clientId)
        assertTrue("Trocar cliente em conversa HUMAN não pode religar o robô", afterHuman.paused)
        assertNull(db.dao().conversation(id))
        assertNotEquals(ConversationDisplayState.ROBOT_ACTIVE, conversationDisplayState(afterHuman, null))

        db.dao().saveClient(ClientEntity("c3", "Carlos", ""))
        bindings.observe(other, "Carlos", 10)
        assertTrue(bindings.link(other, "c1"))
        assertTrue(bindings.resume(other, 20))
        db.dao().saveConversation(ConversationSessionEntity(other, "c1", "SERVICE", null, null, null, null, true, 20, "bk-paused"))

        assertTrue(bindings.relink(other, "c3", 30))
        val afterPausedSession = requireNotNull(bindings.get(other))
        assertEquals("c3", afterPausedSession.clientId)
        assertTrue("Trocar cliente em sessão pausada não pode religar o robô", afterPausedSession.paused)
    }
    @Test fun `observe preserves known contact name when generic fallback label arrives`() = runBlocking {
        bindings.observe(id, "João Zap", 10)
        assertEquals("João Zap", bindings.get(id)!!.displayLabel)

        bindings.observe(id, "Conversa", 20)
        val afterOwnOnly = requireNotNull(bindings.get(id))
        assertEquals("João Zap", afterOwnOnly.displayLabel)
        assertEquals(20L, afterOwnOnly.lastSeenAt)

        bindings.observe(id, "   ", 30)
        assertEquals("João Zap", bindings.get(id)!!.displayLabel)
        assertEquals(30L, bindings.get(id)!!.lastSeenAt)

        bindings.observe(id, "João Silva", 40)
        assertEquals("João Silva", bindings.get(id)!!.displayLabel)

        bindings.observe(other, "Conversa", 10)
        assertEquals("Conversa", bindings.get(other)!!.displayLabel)
        bindings.observe(other, "Maria Zap", 20)
        assertEquals("Maria Zap", bindings.get(other)!!.displayLabel)
    }

    @Test fun `pauseExpired respects exact 60 minute boundary, permanent zero, unpaused and blocked`() {
        val pausedAt = 1_700_000_000_000L
        val base = MessagingBindingEntity(id, "Maria", "c1", paused = true, lastSeenAt = pausedAt, pausedAt = pausedAt)

        assertEquals(60 * 60_000L, PAUSE_AUTO_RESUME_MS)
        assertFalse("60 min - 1 ms ainda está pausada", pauseExpired(base, pausedAt + PAUSE_AUTO_RESUME_MS - 1L))
        assertTrue("exatamente 60 min já expirou", pauseExpired(base, pausedAt + PAUSE_AUTO_RESUME_MS))
        assertTrue("61 min já expirou", pauseExpired(base, pausedAt + PAUSE_AUTO_RESUME_MS + 60_000L))
        assertFalse("pausedAt = 0 é pausa permanente (link/unlink)", pauseExpired(base.copy(pausedAt = 0L), pausedAt + PAUSE_AUTO_RESUME_MS * 10))
        assertFalse("conversa bloqueada nunca expira", pauseExpired(base.copy(blocked = true), pausedAt + PAUSE_AUTO_RESUME_MS * 10))
        assertFalse("conversa não pausada não está expirada", pauseExpired(base.copy(paused = false), pausedAt + PAUSE_AUTO_RESUME_MS * 10))
    }

    @Test fun `auto resume generation starts before the whole second in which the hour ended`() = runBlocking {
        // WhatsApp pode entregar o horário truncado no segundo: mensagem às 11:00:00.800 chega como 11:00:00.000.
        val t0 = 1_700_000_000_500L
        bindings.observe(id, "Maria", t0 - 10_000L)
        assertTrue(bindings.resume(id, t0 - 5_000L))
        assertTrue(bindings.pause(id, now = t0))
        val expirySecond = ((t0 + PAUSE_AUTO_RESUME_MS) / 1000L) * 1000L
        assertTrue(bindings.autoResumeIfExpired(id, t0 + PAUSE_AUTO_RESUME_MS + 300L))
        val resumed = bindings.get(id)!!
        assertFalse(resumed.paused)
        assertTrue("mensagem com horário truncado no segundo da virada entra na nova geração", expirySecond > resumed.automationSince)
        assertTrue("mensagem de dentro da hora pausada continua fora", t0 + PAUSE_AUTO_RESUME_MS - 2_000L <= resumed.automationSince)
    }

    @Test fun `pause records pausedAt while link, unlink, block, resume, unblock and separate reset pausedAt to zero`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.get(id)!!.paused)
        assertEquals("link cria pausa permanente (pausedAt = 0)", 0L, bindings.get(id)!!.pausedAt)
        assertFalse(pauseExpired(bindings.get(id)!!, t0 + PAUSE_AUTO_RESUME_MS * 2))

        assertTrue(bindings.resume(id, t0 + 1_000L))
        assertEquals(0L, bindings.get(id)!!.pausedAt)

        assertTrue(bindings.pause(id, now = t0 + 2_000L))
        assertEquals(t0 + 2_000L, bindings.get(id)!!.pausedAt)

        // unlink sobre uma conversa com pausa temporária volta para pausa permanente (pausedAt = 0).
        assertTrue(bindings.unlink(id))
        assertTrue(bindings.get(id)!!.paused)
        assertEquals(0L, bindings.get(id)!!.pausedAt)
        assertFalse(pauseExpired(bindings.get(id)!!, t0 + PAUSE_AUTO_RESUME_MS * 2))

        // link sobre conversa pausada mantém pausedAt = 0.
        assertTrue(bindings.link(id, "c1"))
        assertEquals(0L, bindings.get(id)!!.pausedAt)

        // block limpa pausedAt para 0 e unblock mantém 0.
        assertTrue(bindings.pause(id, now = t0 + 3_000L))
        assertTrue(bindings.block(id))
        assertEquals(0L, bindings.get(id)!!.pausedAt)
        assertTrue(bindings.unblock(id, t0 + 4_000L))
        assertEquals(0L, bindings.get(id)!!.pausedAt)

        // separate limpa pausedAt para 0.
        assertTrue(bindings.pause(id, now = t0 + 5_000L))
        assertTrue(bindings.separate(id, t0 + 6_000L))
        assertEquals(0L, bindings.get(id)!!.pausedAt)
    }

    @Test fun `rate-limit pause on an unanswered barber request never expires until the barber answers`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, t0))
        // Cliente pediu o barbeiro (HUMAN) e o vínculo não está pausado: ninguém respondeu ainda.
        val humanSession = ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, t0, "bk-h")
        db.dao().saveConversation(humanSession)
        assertTrue(bindings.pause(id, needsAttention = true, now = t0 + 1_000L))
        assertEquals("pedido sem resposta não ganha prazo", 0L, bindings.get(id)!!.pausedAt)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, bindings.get(id)!!.invalidStreak)
        assertFalse(pauseExpired(bindings.get(id)!!, t0 + PAUSE_AUTO_RESUME_MS * 5, humanSession))
        assertFalse(bindings.autoResumeIfExpired(id, t0 + PAUSE_AUTO_RESUME_MS * 5))
        // Outro limite em cima não cria prazo.
        assertTrue(bindings.pause(id, needsAttention = true, now = t0 + 2_000L))
        assertEquals(0L, bindings.get(id)!!.pausedAt)
        // O barbeiro respondeu: zera o streak e a hora passa a valer a partir da fala dele.
        assertTrue(bindings.pause(id, now = t0 + 3_000L))
        val afterBarber = requireNotNull(bindings.get(id))
        assertEquals(0, afterBarber.invalidStreak)
        assertEquals(t0 + 3_000L, afterBarber.pausedAt)
        assertTrue(pauseExpired(afterBarber, t0 + 3_000L + PAUSE_AUTO_RESUME_MS, humanSession))
        assertTrue(bindings.autoResumeIfExpired(id, t0 + 3_000L + PAUSE_AUTO_RESUME_MS))
        assertFalse(bindings.get(id)!!.paused)
        assertNull(db.dao().conversation(id))
    }

    @Test fun `unanswered HUMAN limit pause with non-zero pausedAt from migration stays permanent until owner answers and through relink`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, t0))
        val humanSession = ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, t0, "bk-mig")
        db.dao().saveConversation(humanSession)
        // Simula linha com pausedAt > 0 deixada por uma migration antiga sobre pedido HUMAN pausado por limite.
        db.dao().saveMessagingBinding(
            bindings.get(id)!!.copy(
                paused = true,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = t0,
            ),
        )

        val migrated = requireNotNull(bindings.get(id))
        assertTrue(isUnansweredHumanLimitPause(migrated, humanSession))
        assertFalse(pauseExpired(migrated, t0 + PAUSE_AUTO_RESUME_MS, humanSession))
        assertFalse(bindings.autoResumeIfExpired(id, t0 + PAUSE_AUTO_RESUME_MS))
        assertTrue(bindings.get(id)!!.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, bindings.get(id)!!.invalidStreak)
        assertEquals("HUMAN", db.dao().conversation(id)?.step)

        // Relink sobre essa linha mantém a pausa como permanente (pausedAt = 0), mesmo depois de 1 h.
        db.dao().saveClient(ClientEntity("c3", "Carlos", ""))
        bindings.observe(other, "Outro", t0)
        assertTrue(bindings.link(other, "c2"))
        assertTrue(bindings.resume(other, t0))
        db.dao().saveConversation(ConversationSessionEntity(other, "c2", "HUMAN", null, null, null, null, false, t0, "bk-other-mig"))
        db.dao().saveMessagingBinding(
            bindings.get(other)!!.copy(
                paused = true,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = t0,
            ),
        )
        assertTrue(bindings.relink(other, "c3", t0 + PAUSE_AUTO_RESUME_MS + 60_000L))
        val relinked = requireNotNull(bindings.get(other))
        assertEquals("c3", relinked.clientId)
        assertTrue("relink em pedido HUMAN sem resposta pausado por limite deve manter pausa", relinked.paused)
        assertEquals("relink em pedido HUMAN sem resposta pausado por limite deve tornar pausa permanente", 0L, relinked.pausedAt)
        assertEquals(0, relinked.invalidStreak)
        assertNull(db.dao().conversation(other))
        assertFalse(pauseExpired(relinked, t0 + PAUSE_AUTO_RESUME_MS * 5, null))

        // Quando o dono responde depois do limite (needsAttention = false), streak zera e volta em 1 h normalmente.
        val answeredAt = t0 + 10_000L
        assertTrue(bindings.pause(id, needsAttention = false, now = answeredAt))
        val afterOwner = requireNotNull(bindings.get(id))
        assertEquals(0, afterOwner.invalidStreak)
        assertEquals(answeredAt, afterOwner.pausedAt)
        assertFalse(isUnansweredHumanLimitPause(afterOwner, humanSession))
        assertFalse(bindings.autoResumeIfExpired(id, answeredAt + PAUSE_AUTO_RESUME_MS - 1L))
        assertTrue(pauseExpired(afterOwner, answeredAt + PAUSE_AUTO_RESUME_MS, humanSession))
        assertTrue(bindings.autoResumeIfExpired(id, answeredAt + PAUSE_AUTO_RESUME_MS))
        val resumed = requireNotNull(bindings.get(id))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertEquals(0, resumed.invalidStreak)
        assertNull(db.dao().conversation(id))
    }

    @Test fun `autoResumeIfExpired resumes at expiry generation clearing session and outbox and refuses exceptions`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, t0))

        // Cenário 1: pausa por limite (needsAttention = true) em sessão comum (não HUMAN) retoma após 1 h.
        assertTrue(bindings.pause(id, needsAttention = true, now = t0 + 1_000L))
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "SERVICE", null, null, null, null, false, t0, "bk-exp"))
        db.menus().save(ConversationMenuEntity(id, "MAIN", "[]", t0))
        db.dao().enqueue(OutboxEntity("pending-exp", id, "oi", "pending-exp"))

        // 1 ms antes da hora: não retoma.
        assertFalse(bindings.autoResumeIfExpired(id, t0 + 1_000L + PAUSE_AUTO_RESUME_MS - 1L))
        assertTrue(bindings.get(id)!!.paused)
        assertNotNull(db.dao().conversation(id))

        // 61 min depois: retoma com geração igual a pausedAt + 1h (não now).
        val afterHour = t0 + 1_000L + PAUSE_AUTO_RESUME_MS + 60_000L
        assertTrue(bindings.autoResumeIfExpired(id, afterHour))
        val resumed = requireNotNull(bindings.get(id))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertEquals(0, resumed.invalidStreak)
        assertEquals("geração = 1 ms antes do segundo da virada", t0 + 1_000L + PAUSE_AUTO_RESUME_MS - 1L, resumed.automationSince)
        assertNull(db.dao().conversation(id))
        assertNull(db.menus().get(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("pending-exp")?.state)

        // Cenário 2: pedido HUMAN respondido pelo dono (needsAttention = false -> streak 0) retoma após 1 h e limpa a sessão HUMAN.
        val t1 = afterHour + 1_000L
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, t1, "bk-human-ans"))
        db.menus().save(ConversationMenuEntity(id, "MAIN", "[]", t1))
        db.dao().enqueue(OutboxEntity("pending-human", id, "oi", "pending-human"))
        assertTrue(bindings.pause(id, needsAttention = false, now = t1))
        assertEquals(0, bindings.get(id)!!.invalidStreak)

        assertFalse(bindings.autoResumeIfExpired(id, t1 + PAUSE_AUTO_RESUME_MS - 1L))
        val afterHumanHour = t1 + PAUSE_AUTO_RESUME_MS + 60_000L
        assertTrue(bindings.autoResumeIfExpired(id, afterHumanHour))
        val resumedHuman = requireNotNull(bindings.get(id))
        assertFalse(resumedHuman.paused)
        assertEquals(0L, resumedHuman.pausedAt)
        assertEquals(0, resumedHuman.invalidStreak)
        assertEquals(t1 + PAUSE_AUTO_RESUME_MS - 1L, resumedHuman.automationSince)
        assertNull(db.dao().conversation(id))
        assertNull(db.menus().get(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("pending-human")?.state)

        // Recusa: pausedAt = 0, bloqueada, cliente ausente, HUMAN pausado por limite (mesmo com pausedAt > 0) e cliente duplicado.
        db.dao().saveMessagingBinding(resumedHuman.copy(paused = true, pausedAt = 0L))
        assertFalse(bindings.autoResumeIfExpired(id, afterHumanHour + PAUSE_AUTO_RESUME_MS * 2))

        db.dao().saveMessagingBinding(resumedHuman.copy(paused = true, blocked = true, pausedAt = t0))
        assertFalse(bindings.autoResumeIfExpired(id, afterHumanHour + PAUSE_AUTO_RESUME_MS * 2))

        db.dao().saveMessagingBinding(resumedHuman.copy(paused = true, blocked = false, clientId = "missing", pausedAt = t0))
        assertFalse(bindings.autoResumeIfExpired(id, afterHumanHour + PAUSE_AUTO_RESUME_MS * 2))

        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, t0, "bk-human-limit"))
        db.dao().saveMessagingBinding(
            resumedHuman.copy(
                paused = true,
                blocked = false,
                clientId = "c1",
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = t0,
            ),
        )
        assertFalse(bindings.autoResumeIfExpired(id, afterHumanHour + PAUSE_AUTO_RESUME_MS * 2))
        assertTrue(bindings.get(id)!!.paused)
        db.dao().deleteConversation(id)

        bindings.observe(other, "Outra", t0)
        db.dao().saveMessagingBinding(resumedHuman.copy(paused = true, blocked = false, clientId = "c1", invalidStreak = 0, pausedAt = t0))
        db.dao().saveMessagingBinding(bindings.get(other)!!.copy(clientId = "c1", paused = false, blocked = false))
        assertFalse(bindings.autoResumeIfExpired(id, afterHumanHour + PAUSE_AUTO_RESUME_MS * 2))
        assertTrue(bindings.get(id)!!.paused)
    }

    @Test fun `relink does not resurrect an expired pause and keeps active pause timestamp`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, t0))
        assertTrue(bindings.pause(id, now = t0))

        // Dentro da hora: relink mantém paused e pausedAt.
        assertTrue(bindings.relink(id, "c2", t0 + 30 * 60_000L))
        val activeAfterRelink = requireNotNull(bindings.get(id))
        assertTrue(activeAfterRelink.paused)
        assertEquals(t0, activeAfterRelink.pausedAt)

        // Depois de 1 hora: relink não transforma pausa expirada em pausa permanente.
        assertTrue(bindings.relink(id, "c1", t0 + PAUSE_AUTO_RESUME_MS + 60_000L))
        val expiredAfterRelink = requireNotNull(bindings.get(id))
        assertFalse(expiredAfterRelink.paused)
        assertEquals(0L, expiredAfterRelink.pausedAt)
    }

    @Test fun `unblock records solta marker in the same transaction, block clears it, undo helper omits it and restore keeps it`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "+55 34 99877-1203", t0)
        assertTrue(bindings.block(id))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(id)))

        // Desbloquear à mão grava solta:<id> na mesma transação.
        assertTrue(bindings.unblock(id, t0 + 1_000L))
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(id)))

        // Falha ao gravar solta: reverte também o desbloqueio.
        bindings.observe(other, "+55 34 98811-4455", t0)
        assertTrue(bindings.block(other))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER bloqueia_insert_solta BEFORE INSERT ON inbound_events BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        val falhaUnblock = runCatching { bindings.unblock(other, t0 + 2_000L) }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER bloqueia_insert_solta")
        assertTrue(falhaUnblock.isFailure)
        assertTrue("rollback mantém a conversa bloqueada", bindings.get(other)!!.blocked)
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(other)))

        // Bloquear de novo apaga a marca na mesma transação (e rollback mantém a marca).
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER bloqueia_delete_solta BEFORE DELETE ON inbound_events BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        val falhaBlock = runCatching { bindings.block(id) }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER bloqueia_delete_solta")
        assertTrue(falhaBlock.isFailure)
        assertFalse("rollback mantém a conversa desbloqueada", bindings.get(id)!!.blocked)
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(id)))

        assertTrue(bindings.block(id))
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(id)))

        // Desbloqueio do Desfazer da importação não grava solta:.
        assertTrue(bindings.unblockSemMarcaSolta(other, t0 + 3_000L))
        assertFalse(bindings.get(other)!!.blocked)
        assertEquals(0, db.dao().inboundEventCount(soltaEventKey(other)))

        // A cópia leva a marca solta: com a hora dela: restaurar não faz o desbloqueio à mão ser esquecido.
        assertTrue(bindings.unblock(id, t0 + 4_000L))
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(id)))
        val horaDaSolta = db.dao().inboundEventAt(soltaEventKey(id))
        val backup = LocalDataTransfer(db).exportJson()
        LocalDataTransfer(db).restoreJson(backup)
        assertEquals(1, db.dao().inboundEventCount(soltaEventKey(id)))
        assertEquals(horaDaSolta, db.dao().inboundEventAt(soltaEventKey(id)))
    }

    private inner class FonteFalsa(var leitura: LeituraContatos) : ContatosFonte {
        var chamadas = 0
        var lidaDentroDeTransacao = false
        override suspend fun ler(): LeituraContatos {
            chamadas++
            if (db.inTransaction()) lidaDentroDeTransacao = true
            return leitura
        }
    }

    private suspend fun comFonteFalsa(
        leituraInicial: LeituraContatos = LeituraContatos.Lidos(emptyList(), truncado = false),
        bloco: suspend (FonteFalsa) -> Unit,
    ) {
        val anterior = FonteDeContatos.atual
        val fonte = FonteFalsa(leituraInicial)
        FonteDeContatos.atual = fonte
        try {
            bloco(fonte)
        } finally {
            FonteDeContatos.atual = anterior
        }
    }

    private suspend fun salvarMarcador(semente: String, nome: String, clientId: String? = null): String {
        val marcadorId = preBlockId(semente)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(marcadorId, nome, clientId, paused = true, lastSeenAt = 0L, blocked = true, pausedAt = 0L),
        )
        return marcadorId
    }

    @Test fun `label change to name of another person pre-block keeps confirmed client served and still blocks the pre-blocked contact`() = runBlocking {
        comFonteFalsa { fonte ->
            val clock = java.time.Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
            val fake = FakeMessagingAdapter()
            fun processor(now: Long) = OperationalMessageProcessor(db, fake, { true }, now = { now })
            fun batch(chatId: String, label: String, key: String, body: String, time: Long) =
                OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, label, listOf(OperationalEvent(key, body, time, own = false)))

            db.dao().saveSettings(BotSettingsEntity(paused = false))
            db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
            db.dao().saveProfessional(ProfessionalEntity("barber", "Lucas"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
            db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 540, 1080))

            // 1. Dono bloqueia "João" pelos contatos antes de ele escrever: marcador sem cliente.
            val contatoBloqueado = ContatoCelular(1L, "k-joao-bloq", "João", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
            val marcadorId = salvarMarcador(contatoBloqueado.chave, "João")
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoBloqueado), truncado = false)

            // 2. Outra pessoa, não salva nos contatos, conversa com o robô (rótulo = telefone) e vira cliente confirmado.
            assertEquals(SendResult.Sent, processor(clock).process(batch(id, "+55 34 99877-2222", "e1", "Oi", clock)))
            assertEquals(
                SendResult.Sent,
                processor(clock + 1_000L).process(batch(id, "+55 34 99877-2222", "e2", "João Pereira", clock + 1_000L)),
            )
            val clienteId = requireNotNull(bindings.get(id)?.clientId)
            assertTrue("cliente confirmado após informar o nome", db.dao().client(clienteId)!!.nameConfirmed)
            assertEquals("mensagens iniciais com rótulo telefone não leem agenda", 0, fonte.chamadas)

            // 3. Dono salva essa pessoa nos contatos também como "João".
            val contatoCliente = ContatoCelular(2L, "k-joao-cli", "João", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoBloqueado, contatoCliente), truncado = false)

            // 4. Ela escreve e o rótulo muda para "João": segue atendida e o marcador do outro João fica.
            assertEquals(SendResult.Sent, processor(clock + 2_000L).process(batch(id, "João", "e3", "1", clock + 2_000L)))
            val conversaCliente = requireNotNull(bindings.get(id))
            assertFalse("cliente não pode ser bloqueado por marcador de outra pessoa", conversaCliente.blocked)
            assertFalse(conversaCliente.paused)
            assertEquals(clienteId, conversaCliente.clientId)
            assertEquals("João", conversaCliente.displayLabel)
            assertEquals("robô segue atendendo o cliente", 3, fake.sent.size)
            assertNotNull("marcador do João bloqueado continua intacto", bindings.get(marcadorId))
            assertEquals("lê a agenda uma vez na mudança de rótulo", 1, fonte.chamadas)
            assertFalse("agenda é lida fora da transação", fonte.lidaDentroDeTransacao)

            // 5. Quando o João bloqueado escreve pela primeira vez, nasce bloqueado e consome o marcador.
            assertNull(processor(clock + 3_000L).process(batch(other, "João", "e4", "Oi", clock + 3_000L)))
            val conversaBloqueado = requireNotNull(bindings.get(other))
            assertTrue("o João bloqueado nasce bloqueado", conversaBloqueado.blocked)
            assertTrue(conversaBloqueado.paused)
            assertNull(conversaBloqueado.clientId)
            assertFalse(isContactPreBlock(conversaBloqueado))
            assertNull("marcador foi gasto pelo João bloqueado", bindings.get(marcadorId))
            assertEquals("robô continua calado para o João bloqueado", 3, fake.sent.size)
            assertEquals("primeira mensagem bloqueada pelo nome não lê agenda", 1, fonte.chamadas)
        }
    }

    @Test fun `label change to pre-block of the same person still blocks keeping another person marker untouched`() = runBlocking {
        comFonteFalsa { fonte ->
            val t0 = 1_700_000_000_000L
            // Caso 1: telefone no rótulo antigo bate com o contato do marcador; marcador de outro João com o mesmo nome fica intacto.
            val contatoOutro = ContatoCelular(1L, "k-joao-outro", "João", listOf(NumeroContato("(34) 99555-0001", null, 2, null)))
            val contatoMesmo = ContatoCelular(2L, "k-joao-mesmo", "João", listOf(NumeroContato("(34) 99877-1203", null, 2, null)))
            val mOutro = salvarMarcador(contatoOutro.chave, "João")
            val mMesmo = salvarMarcador(contatoMesmo.chave, "João")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = id,
                    displayLabel = "+55 34 99877-1203",
                    clientId = "c1",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoOutro, contatoMesmo), truncado = false)

            bindings.observe(id, "João", t0)

            val b1 = requireNotNull(bindings.get(id))
            assertTrue("mesma pessoa deve bloquear", b1.blocked)
            assertTrue(b1.paused)
            assertEquals("c1", b1.clientId)
            assertEquals("João", b1.displayLabel)
            assertNull("marcador da mesma pessoa é consumido", bindings.get(mMesmo))
            assertNotNull("marcador de outra pessoa não é gasto", bindings.get(mOutro))
            assertEquals(1, fonte.chamadas)
            assertFalse(fonte.lidaDentroDeTransacao)

            // Caso 2: rótulo antigo é nome, mas o telefone do cliente da conversa bate com um dos números do contato do marcador.
            db.dao().saveClient(ClientEntity("c-pedro", "Pedro", "+55 34 99333-4444"))
            val contatoPedro = ContatoCelular(
                3L,
                "k-pedro",
                "Pedro",
                listOf(NumeroContato("(34) 3210-1010", null, 3, null), NumeroContato("(34) 99333-4444", null, 2, null)),
            )
            val mPedro = salvarMarcador(contatoPedro.chave, "Pedro")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = other,
                    displayLabel = "Pedro Antigo",
                    clientId = "c-pedro",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoPedro), truncado = false)

            bindings.observe(other, "Pedro", t0)

            val b2 = requireNotNull(bindings.get(other))
            assertTrue("mesmo telefone via cadastro do cliente deve bloquear", b2.blocked)
            assertEquals("c-pedro", b2.clientId)
            assertNull(bindings.get(mPedro))
            assertEquals(2, fonte.chamadas)
            assertFalse(fonte.lidaDentroDeTransacao)
        }
    }

    @Test fun `label change to unlinked pre-block still blocks without permission, with missing area code, or truncated read missing contact`() = runBlocking {
        comFonteFalsa { fonte ->
            val t0 = 1_700_000_000_000L

            // 1. Sem permissão para ler a agenda: fica no lado seguro e bloqueia.
            val mSemPerm = salvarMarcador("k-sem-perm", "João")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = id,
                    displayLabel = "+55 34 99877-2222",
                    clientId = "c1",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            fonte.leitura = LeituraContatos.SemPermissao

            bindings.observe(id, "João", t0)

            assertTrue("sem permissão deve bloquear", bindings.get(id)!!.blocked)
            assertNull(bindings.get(mSemPerm))
            assertEquals(1, fonte.chamadas)
            assertFalse(fonte.lidaDentroDeTransacao)

            // 2. Contato do marcador tem número sem DDD: dúvida, bloqueia.
            val contatoSemDdd = ContatoCelular(
                2L,
                "k-sem-ddd",
                "Carlos",
                listOf(NumeroContato("(34) 99111-1111", null, 2, null), NumeroContato("99888-7777", null, 2, null)),
            )
            val mSemDdd = salvarMarcador(contatoSemDdd.chave, "Carlos")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = other,
                    displayLabel = "+55 34 99877-2222",
                    clientId = "c2",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            // O outro Carlos, com o telefone da conversa, está na agenda: só o número sem DDD deixa a dúvida.
            val outroCarlos = ContatoCelular(5L, "k-outro-carlos", "Carlos", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoSemDdd, outroCarlos), truncado = false)

            bindings.observe(other, "Carlos", t0)

            assertTrue("contato com número sem DDD deve bloquear", bindings.get(other)!!.blocked)
            assertNull(bindings.get(mSemDdd))
            assertEquals(2, fonte.chamadas)
            assertFalse(fonte.lidaDentroDeTransacao)

            // 3. Leitura truncada sem achar o contato do marcador: dúvida, bloqueia.
            val chatTruncado = "wa:" + "c".repeat(64)
            val mTruncado = salvarMarcador("k-fora-do-corte", "Bruno")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chatTruncado,
                    displayLabel = "+55 34 99877-2222",
                    clientId = null,
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            // O outro Bruno, com o telefone da conversa, foi lido; o do marcador ficou fora do corte.
            val outroBruno = ContatoCelular(7L, "k-outro-bruno", "Bruno", listOf(NumeroContato("(34) 99877-2222", null, 2, null)))
            fonte.leitura = LeituraContatos.Lidos(listOf(outroBruno), truncado = true)

            bindings.observe(chatTruncado, "Bruno", t0)

            assertTrue("leitura truncada sem achar o contato deve bloquear", bindings.get(chatTruncado)!!.blocked)
            assertNull(bindings.get(mTruncado))
            assertEquals(3, fonte.chamadas)
            assertFalse(fonte.lidaDentroDeTransacao)

            // 4. Conversa sem telefone conhecido com DDD: dúvida, bloqueia sem precisar ler a agenda.
            val chatSemDdd = "wa:" + "d".repeat(64)
            db.dao().saveClient(ClientEntity("c-sem-ddd", "Diego", "99877-2222"))
            val contatoDiego = ContatoCelular(4L, "k-diego", "Diego", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
            val mDiego = salvarMarcador(contatoDiego.chave, "Diego")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chatSemDdd,
                    displayLabel = "Antigo",
                    clientId = "c-sem-ddd",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoDiego), truncado = false)

            bindings.observe(chatSemDdd, "Diego", t0)

            assertTrue("conversa sem telefone com DDD deve bloquear", bindings.get(chatSemDdd)!!.blocked)
            assertNull(bindings.get(mDiego))
            assertEquals("sem telefone com DDD não lê a agenda à toa", 3, fonte.chamadas)

            // 5. O telefone do cadastro é outro (fixo antigo), mas só existe um "Otávio" na agenda: é ele, bloqueia.
            val chatFixo = "wa:" + "e".repeat(64)
            db.dao().saveClient(ClientEntity("c-fixo", "Otávio", "(34) 3232-1111"))
            val contatoOtavio = ContatoCelular(6L, "k-otavio", "Otávio", listOf(NumeroContato("(34) 99999-1111", null, 2, null)))
            val mOtavio = salvarMarcador(contatoOtavio.chave, "Otávio")
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chatFixo,
                    displayLabel = "Tavinho",
                    clientId = "c-fixo",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoOtavio), truncado = false)

            bindings.observe(chatFixo, "Otávio", t0)

            assertTrue("telefone velho no cadastro não prova que é outra pessoa", bindings.get(chatFixo)!!.blocked)
            assertNull(bindings.get(mOtavio))
        }
    }

    @Test fun `ordinary messages with the same label or without unlinked pre-block never read the contacts agenda`() = runBlocking {
        comFonteFalsa { fonte ->
            val t0 = 1_700_000_000_000L
            val contatoJoao = ContatoCelular(1L, "k-joao-comum", "João", listOf(NumeroContato("(34) 99111-1111", null, 2, null)))
            val mJoao = salvarMarcador(contatoJoao.chave, "João")
            val mComCliente = salvarMarcador("cliente:c2", "Lucas", clientId = "c2")
            db.dao().saveClient(ClientEntity("c-com-ddd", "João Cliente", "(34) 99877-2222"))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = id,
                    displayLabel = "João",
                    clientId = "c-com-ddd",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            fonte.leitura = LeituraContatos.Lidos(listOf(contatoJoao), truncado = false)

            // Mensagens comuns com o mesmo rótulo (inclusive caixa, espaço, marca invisível e fallback) não leem a agenda.
            bindings.observe(id, "João", t0)
            bindings.observe(id, "\u200Ejoão  ", t0 + 1_000L)
            bindings.observe(id, "Conversa", t0 + 2_000L)
            bindings.observe(id, "   ", t0 + 3_000L)
            assertEquals("mensagem comum com o mesmo rótulo não lê agenda", 0, fonte.chamadas)
            assertFalse(bindings.get(id)!!.blocked)
            assertNotNull(bindings.get(mJoao))

            // Mudança para nome sem marcador ou só com marcador de cliente, e conversa já bloqueada, também não leem a agenda.
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = other,
                    displayLabel = "+55 34 99877-3333",
                    clientId = "c1",
                    paused = false,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            bindings.observe(other, "Sem Marcador", t0)
            bindings.observe(other, "Lucas", t0 + 1_000L)
            val chatBloqueada = "wa:" + "c".repeat(64)
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chatBloqueada,
                    displayLabel = "+55 34 99877-4444",
                    clientId = null,
                    paused = true,
                    blocked = true,
                    lastSeenAt = t0 - 5_000L,
                    automationSince = t0 - 10_000L,
                    lastProcessedAt = t0 - 5_000L,
                ),
            )
            bindings.observe(chatBloqueada, "João", t0 + 2_000L)

            assertEquals("nenhum caso fora do escopo lê a agenda", 0, fonte.chamadas)
            assertNotNull(bindings.get(mComCliente))
        }
    }

    @Test fun `a varios marker that blocks by name never ties the conversation to it, on first message or label change`() = runBlocking {
        val t0 = 1_700_000_000_000L
        val mAna = salvarMarcador("k-ana-varios-junto", "Ana")
        db.dao().insertEvent(InboundEventEntity(variosEventKey(mAna), t0 - 5_000L))

        // Primeira mensagem, e conversa antiga (só o telefone) que ganha o nome: as duas nascem bloqueadas só porque o nome casou.
        bindings.observe(id, "Ana", t0)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = other,
                displayLabel = "+55 34 99877-2222",
                clientId = null,
                paused = false,
                lastSeenAt = t0 - 1_000L,
            ),
        )
        bindings.observe(other, "Ana", t0 + 1_000L)
        for (conversa in listOf(id, other)) {
            assertTrue(bindings.get(conversa)!!.blocked)
            assertEquals(0, db.dao().inboundEventCount(juntoEventKey(mAna, conversa)))
        }

        // Soltar as duas conversas não solta quem o dono bloqueou pelos contatos.
        val acoes = ClientesAcoes(db)
        assertEquals(1, acoes.desbloquear(listOf(id, mAna), t0 + 2_000L))
        assertEquals(1, acoes.desbloquear(listOf(other, mAna), t0 + 3_000L))
        assertNotNull(bindings.get(mAna))
        assertEquals(1, db.dao().inboundEventCount(variosEventKey(mAna)))
        assertFalse(bindings.get(id)!!.blocked)
        assertFalse(bindings.get(other)!!.blocked)
    }

    @Test fun `future pausedAt and lastSeenAt beyond tolerance expire and pull back while small skew stays intact`() = runBlocking {
        val now = 1_700_000_000_000L
        val farAhead = now + 3 * 60 * 60_000L
        val smallAhead = now + 5 * 60_000L

        // 1) lastSeenAt horas no futuro não trava observe; pequeno adiantamento (5 min) continua ignorando.
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = id,
                displayLabel = "Antigo",
                clientId = "c1",
                paused = false,
                lastSeenAt = farAhead,
                automationSince = now - 10_000L,
                lastProcessedAt = now - 10_000L,
            ),
        )
        bindings.observe(id, "Renato Novo", now)
        val afterObserve = requireNotNull(bindings.get(id))
        assertEquals("Renato Novo", afterObserve.displayLabel)
        assertEquals(now, afterObserve.lastSeenAt)

        db.dao().saveMessagingBinding(afterObserve.copy(lastSeenAt = smallAhead))
        bindings.observe(id, "Ignorado por pequeno skew", now)
        assertEquals("Renato Novo", bindings.get(id)!!.displayLabel)
        assertEquals(smallAhead, bindings.get(id)!!.lastSeenAt)

        // 2) pausedAt horas no futuro NÃO expira em pauseExpired nem retoma em autoResumeIfExpired;
        // pullBackFutureMarksIfNeeded regrava pausedAt = now uma vez, mantendo a pausa por no máximo 1 h.
        val futurePaused = MessagingBindingEntity(
            conversationId = id,
            displayLabel = "Renato Novo",
            clientId = "c1",
            paused = true,
            lastSeenAt = farAhead,
            automationSince = farAhead,
            lastProcessedAt = farAhead,
            pausedAt = farAhead,
        )
        assertFalse("pausedAt no futuro não pode fazer a pausa cair na hora", pauseExpired(futurePaused, now))
        assertFalse("pequeno adiantamento (5 min) mantém pausa", pauseExpired(futurePaused.copy(pausedAt = smallAhead), now))
        assertFalse("bloqueada nunca expira mesmo com pausedAt futuro", pauseExpired(futurePaused.copy(blocked = true), now))
        val humanSession = ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, now, "bk-fut")
        assertEquals(
            "conversa HUMAN com pausedAt futuro segue esperando o barbeiro",
            ConversationDisplayState.NEEDS_YOU,
            conversationDisplayState(futurePaused, humanSession, now = now),
        )
        assertFalse(
            "pedido HUMAN sem resposta pausado por limite nunca expira mesmo com pausedAt futuro",
            pauseExpired(futurePaused.copy(invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT), now, humanSession),
        )

        db.dao().saveMessagingBinding(futurePaused)
        assertFalse("autoResumeIfExpired não pode retomar pausa gravada no futuro", bindings.autoResumeIfExpired(id, now))
        val pulled = requireNotNull(bindings.pullBackFutureMarksIfNeeded(futurePaused, now))
        val saved = requireNotNull(bindings.get(id))
        assertEquals(pulled, saved)
        assertTrue("conversa segue pausada após corrigir pausedAt", saved.paused)
        assertEquals("pausedAt deve virar now", now, saved.pausedAt)
        assertTrue("mensagem nova (now - 1s) deve passar pela nova geração", now - 1_000L > saved.automationSince)
        assertTrue("mensagem nova (now - 1s) deve passar por lastProcessedAt", now - 1_000L > saved.lastProcessedAt)
        assertTrue("mensagem antiga (> 5 min) segue abaixo da marca puxada", now - 6 * 60_000L <= saved.automationSince)
        assertNull("segunda chamada não regrava pausedAt", bindings.pullBackFutureMarksIfNeeded(saved, now + 5 * 60_000L))
        assertEquals(now, bindings.get(id)!!.pausedAt)
        assertFalse("1 ms antes de 1 h ainda está pausada", pauseExpired(saved, now + PAUSE_AUTO_RESUME_MS - 1L))
        assertTrue("1 h depois da correção a pausa vence", pauseExpired(saved, now + PAUSE_AUTO_RESUME_MS))
        assertTrue(bindings.autoResumeIfExpired(id, now + PAUSE_AUTO_RESUME_MS))
        assertFalse(bindings.get(id)!!.paused)
        assertEquals(0L, bindings.get(id)!!.pausedAt)

        // Exceções intactas: pausa sem prazo (pausedAt = 0), bloqueada, pequeno skew e pedido HUMAN sem resposta.
        val permanent = futurePaused.copy(pausedAt = 0L, automationSince = now - 10_000L, lastProcessedAt = now - 10_000L)
        db.dao().saveMessagingBinding(permanent)
        assertNull("pausa sem prazo continua intacta", bindings.pullBackFutureMarksIfNeeded(permanent, now))
        assertEquals(0L, bindings.get(id)!!.pausedAt)

        val blockedFuture = futurePaused.copy(blocked = true)
        db.dao().saveMessagingBinding(blockedFuture)
        assertNull("conversa bloqueada continua intacta", bindings.pullBackFutureMarksIfNeeded(blockedFuture, now))
        assertEquals(farAhead, bindings.get(id)!!.pausedAt)

        val smallFuture = futurePaused.copy(pausedAt = smallAhead, automationSince = now - 10_000L, lastProcessedAt = now - 10_000L)
        db.dao().saveMessagingBinding(smallFuture)
        assertNull("pequeno adiantamento em pausedAt fica intacto", bindings.pullBackFutureMarksIfNeeded(smallFuture, now))
        assertEquals(smallAhead, bindings.get(id)!!.pausedAt)

        val humanLimit = futurePaused.copy(
            invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
            automationSince = now - 10_000L,
            lastProcessedAt = now - 10_000L,
        )
        db.dao().saveMessagingBinding(humanLimit)
        db.dao().saveConversation(humanSession)
        assertNull("pedido HUMAN sem resposta pausado por limite fica intacto", bindings.pullBackFutureMarksIfNeeded(humanLimit, now))
        assertEquals(farAhead, bindings.get(id)!!.pausedAt)
    }

    @Test fun `observe label block delivers cancelled pending confirmations outside the transaction only when committed`() = runBlocking {
        val observedLeft = mutableListOf<String>()
        val received = mutableListOf<Pair<String?, List<String>>>()
        val callbackInTx = mutableListOf<Boolean>()
        val withCallbacks = ConversationBindings(
            db,
            onLeftWaiting = { observedLeft += it },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                received += clientId to confirmations.map { it.id }
                callbackInTx += db.inTransaction()
            },
        )

        bindings.observe(id, "Maria Antiga", 10)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, 20))
        db.dao().enqueue(OutboxEntity("reply:c1-pending", id, "Horário confirmado", "confirm:c1-pending|a:apt-1"))
        db.dao().enqueue(OutboxEntity("reply:c1-sent", id, "Horário anterior", "confirm:c1-sent|a:apt-2", state = "SENT", attempts = 1))
        db.dao().enqueue(OutboxEntity("reply:c1-plain", id, "Escolha um horário", "reply:c1-plain"))

        // Mudança de rótulo sem marcador não bloqueia nem dispara callback.
        withCallbacks.observe(id, "Maria Nova", 25)
        assertFalse(bindings.get(id)!!.blocked)
        assertTrue(observedLeft.isEmpty())
        assertTrue(received.isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1-pending")?.state)

        // Bloqueio pelo nome entrega só confirmações PENDING fora da transação, depois do commit.
        salvarMarcador("k-cb-bloq", "Bloqueado")
        withCallbacks.observe(id, "Bloqueado", 30)
        assertTrue(bindings.get(id)!!.blocked)
        assertEquals(listOf(id), observedLeft)
        assertEquals(listOf("c1" to listOf("reply:c1-pending")), received)
        assertEquals("callback precisa rodar fora da transação", listOf(false), callbackInTx)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1-pending")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1-plain")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:c1-sent")?.state)

        // Observar a mesma conversa de novo não repete os callbacks.
        withCallbacks.observe(id, "Bloqueado", 35)
        assertEquals(listOf(id), observedLeft)
        assertEquals(1, received.size)

        // Rollback na transação não dispara onLeftWaiting nem onLabelBlockedConfirmations.
        bindings.observe(other, "Outra Antiga", 10)
        assertTrue(bindings.link(other, "c2"))
        assertTrue(bindings.resume(other, 20))
        db.dao().enqueue(OutboxEntity("reply:c2-pending", other, "Horário confirmado", "confirm:c2-pending|a:apt-3"))
        salvarMarcador("k-cb-bloq-rb", "Bloqueado Rollback")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_cb_label_cancel BEFORE UPDATE ON outbox BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        try {
            assertTrue(runCatching { withCallbacks.observe(other, "Bloqueado Rollback", 40) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_cb_label_cancel")
        }
        assertFalse(bindings.get(other)!!.blocked)
        assertEquals("PENDING", db.dao().outboxMessage("reply:c2-pending")?.state)
        assertEquals(listOf(id), observedLeft)
        assertEquals(1, received.size)

        // Chamador padrão (sem callback opcional) mantém o mesmo comportamento.
        bindings.observe(other, "Bloqueado Rollback", 50)
        assertTrue(bindings.get(other)!!.blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c2-pending")?.state)
    }

    @Test fun `observe still blocks active conversation on pre-blocked label during small clock skew without moving lastSeenAt back`() = runBlocking {
        val now = 1_700_000_000_000L
        val smallAhead = now + 5 * 60_000L
        val leftWaiting = mutableListOf<String>()
        val withCallback = ConversationBindings(db, onLeftWaiting = { leftWaiting += it })

        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = id,
                displayLabel = "Renato Antigo",
                clientId = "c1",
                paused = false,
                lastSeenAt = smallAhead,
                automationSince = now - 10_000L,
                lastProcessedAt = now - 10_000L,
            ),
        )
        db.dao().saveConversation(
            ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, now - 10_000L, "bk-skew"),
        )
        db.dao().enqueue(OutboxEntity("pending-skew", id, "Resposta", "pending-skew"))
        val marcadorId = salvarMarcador("k-skew-bloq", "Renato Bloqueado")

        withCallback.observe(id, "Renato Bloqueado", now)

        val after = requireNotNull(bindings.get(id))
        assertTrue("bloqueio pelo nome precisa valer mesmo com pequeno recuo do relógio", after.blocked)
        assertTrue(after.paused)
        assertEquals(0L, after.pausedAt)
        assertEquals("c1", after.clientId)
        assertEquals("Renato Bloqueado", after.displayLabel)
        assertEquals("lastSeenAt não pode recuar", smallAhead, after.lastSeenAt)
        assertNull("marcador sem cliente é consumido", bindings.get(marcadorId))
        assertNull(db.dao().conversation(id))
        assertEquals("CANCELLED", db.dao().outboxMessage("pending-skew")?.state)
        assertEquals(listOf(id), leftWaiting)
    }

    private fun bindingsWithWarning(): Triple<ConversationBindings, MessagingSettings, MutableList<Boolean>> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = MessagingSettings(context)
        val callbackInTx = mutableListOf<Boolean>()
        val withWarning = ConversationBindings(
            db,
            onLabelBlockedConfirmations = { clientId, confirmations ->
                callbackInTx += db.inTransaction()
                recordUnsentConfirmationWarning(db, settings, clientId, confirmations)
            },
        )
        return Triple(withWarning, settings, callbackInTx)
    }

    @Test fun `returnToRobot and resume record unsent confirmation warning in Funcionamento`() = runBlocking {
        val (withWarning, settings, callbackInTx) = bindingsWithWarning()
        db.dao().saveClient(ClientEntity("c-dev-1", "Renato Alves", ""))
        db.dao().saveClient(ClientEntity("c-dev-2", "Paula Souza", ""))

        bindings.observe(id, "Renato Alves", 10)
        assertTrue(bindings.link(id, "c-dev-1"))
        assertTrue(bindings.resume(id, 20))
        db.dao().saveConversation(ConversationSessionEntity(id, "c-dev-1", "HUMAN", null, null, null, null, false, 20, "bk-dev"))
        db.dao().enqueue(OutboxEntity("reply:ev-dev-1", id, "Horário confirmado", "confirm:ev-dev-1|a:apt-dev-1"))

        assertEquals(ReturnToRobotResult.RETURNED, withWarning.returnToRobot(id, requireWaitingForBarber = true, now = 30))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-dev-1")?.state)
        assertEquals(listOf(false), callbackInTx)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-dev-1"))
        val expectedRenato = "A resposta para Renato Alves já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expectedRenato), settings.dismissedConfirmationWarnings.map { it.message })
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
        assertFalse(settings.lastDiagnostic.contains("Renato"))
        val statusLine = buildFuncionamentoStatusLines(
            robot = null,
            outbox = null,
            batteryRestricted = null,
            dismissedConfirmations = settings.dismissedConfirmationWarnings.size,
        ).single { it.id == "dismissed_confirmations" }
        assertEquals("1 confirmação gravada na agenda não foi enviada — confira no WhatsApp", statusLine.text)
        assertEquals(FuncionamentoStatusTone.ERROR, statusLine.tone)

        bindings.observe(other, "Paula Souza", 10)
        assertTrue(bindings.link(other, "c-dev-2"))
        db.dao().enqueue(OutboxEntity("reply:ev-res-1", other, "Horário confirmado", "confirm:ev-res-1|a:apt-res-1"))

        assertTrue(withWarning.resume(other, 40))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-res-1")?.state)
        assertEquals(listOf(false, false), callbackInTx)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-res-1"))
        val expectedPaula = "A resposta para Paula Souza já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expectedPaula, expectedRenato), settings.dismissedConfirmationWarnings.map { it.message })
    }

    @Test fun `relink records unsent confirmation warning with the previous clientId`() = runBlocking {
        val (withWarning, settings, callbackInTx) = bindingsWithWarning()
        db.dao().saveClient(ClientEntity("c-rel-old", "Henrique Prado", ""))
        db.dao().saveClient(ClientEntity("c-rel-new", "Sérgio Mota", ""))

        bindings.observe(id, "Henrique Prado", 10)
        assertTrue(bindings.link(id, "c-rel-old"))
        assertTrue(bindings.resume(id, 20))
        db.dao().enqueue(OutboxEntity("reply:ev-rel-1", id, "Horário confirmado", "confirm:ev-rel-1|a:apt-rel-1"))

        assertTrue(withWarning.relink(id, "c-rel-new", 30))
        assertEquals("c-rel-new", bindings.get(id)?.clientId)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-rel-1")?.state)
        assertEquals(listOf(false), callbackInTx)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-rel-1"))
        val expected = "A resposta para Henrique Prado já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expected), settings.dismissedConfirmationWarnings.map { it.message })
    }

    @Test fun `separate records unsent confirmation warning with the clientId the conversation had`() = runBlocking {
        val (withWarning, settings, callbackInTx) = bindingsWithWarning()
        db.dao().saveClient(ClientEntity("c-sep-1", "Fábio Nogueira", ""))

        bindings.observe(id, "Fábio Nogueira", 10)
        assertTrue(bindings.link(id, "c-sep-1"))
        assertTrue(bindings.resume(id, 20))
        db.dao().enqueue(OutboxEntity("reply:ev-sep-1", id, "Horário confirmado", "confirm:ev-sep-1|a:apt-sep-1"))

        assertTrue(withWarning.separate(id, 30))
        assertNull(bindings.get(id)?.clientId)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-sep-1")?.state)
        assertEquals(listOf(false), callbackInTx)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-sep-1"))
        val expected = "A resposta para Fábio Nogueira já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expected), settings.dismissedConfirmationWarnings.map { it.message })
    }

    @Test fun `block records unsent confirmation warning outside the transaction`() = runBlocking {
        val (withWarning, settings, callbackInTx) = bindingsWithWarning()
        db.dao().saveClient(ClientEntity("c-bloq-1", "Vitor Mendes", ""))

        bindings.observe(id, "Vitor Mendes", 10)
        assertTrue(bindings.link(id, "c-bloq-1"))
        assertTrue(bindings.resume(id, 20))
        db.dao().enqueue(OutboxEntity("reply:ev-bloq-1", id, "Horário confirmado", "confirm:ev-bloq-1|a:apt-bloq-1"))

        assertTrue(withWarning.block(id))
        assertTrue(bindings.get(id)!!.blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-bloq-1")?.state)
        assertEquals(listOf(false), callbackInTx)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ev-bloq-1"))
        val expected = "A resposta para Vitor Mendes já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
        assertEquals(listOf(expected), settings.dismissedConfirmationWarnings.map { it.message })
    }

    @Test fun `owner actions cancel plain replies, handoff and wait notices without recording warnings`() = runBlocking {
        val (withWarning, settings, callbackInTx) = bindingsWithWarning()
        val chats = listOf(
            "wa:" + "1".repeat(64) to "c-ctrl-1",
            "wa:" + "2".repeat(64) to "c-ctrl-2",
            "wa:" + "3".repeat(64) to "c-ctrl-3",
            "wa:" + "4".repeat(64) to "c-ctrl-4",
        )
        db.dao().saveClient(ClientEntity("c-ctrl-dest", "Cliente Destino", ""))
        for ((index, pair) in chats.withIndex()) {
            val (chatId, clientId) = pair
            db.dao().saveClient(ClientEntity(clientId, "Cliente $index", ""))
            bindings.observe(chatId, "Cliente $index", 10)
            assertTrue(bindings.link(chatId, clientId))
            assertTrue(bindings.resume(chatId, 20))
            db.dao().enqueue(OutboxEntity("reply:plain-$index", chatId, "Escolha o serviço", "reply:plain-$index"))
            db.dao().enqueue(OutboxEntity("reply:handoff-$index", chatId, "Chamei o barbeiro", "handoff:$chatId:100$index"))
            db.dao().enqueue(OutboxEntity("reply:wait-$index", chatId, "Ainda aguardando", "wait:$chatId:200$index"))
        }
        db.dao().saveConversation(ConversationSessionEntity(chats[0].first, chats[0].second, "HUMAN", null, null, null, null, false, 20, "bk-ctrl"))

        assertEquals(ReturnToRobotResult.RETURNED, withWarning.returnToRobot(chats[0].first, requireWaitingForBarber = true, now = 30))
        assertTrue(withWarning.relink(chats[1].first, "c-ctrl-dest", 30))
        assertTrue(withWarning.separate(chats[2].first, 30))
        assertTrue(withWarning.block(chats[3].first))

        for (index in chats.indices) {
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:plain-$index")?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:handoff-$index")?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:wait-$index")?.state)
        }
        assertTrue(callbackInTx.isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertTrue(
            buildFuncionamentoStatusLines(null, null, null, dismissedConfirmations = settings.dismissedConfirmationWarnings.size)
                .none { it.id == "dismissed_confirmations" },
        )
    }

    @Test fun `failed owner action transaction rolls back without recording warning and keeps confirmation pending`() = runBlocking {
        val (withWarning, settings, callbackInTx) = bindingsWithWarning()
        db.dao().saveClient(ClientEntity("c-rb-1", "Danilo Rocha", ""))
        bindings.observe(id, "Danilo Rocha", 10)
        assertTrue(bindings.link(id, "c-rb-1"))
        assertTrue(bindings.resume(id, 20))
        // Garante que existe linha solta: para o DELETE de block disparar o trigger depois do cancelPendingOutbox.
        db.dao().insertEvent(InboundEventEntity(soltaEventKey(id), 15))
        db.dao().enqueue(OutboxEntity("reply:ev-rb-1", id, "Horário confirmado", "confirm:ev-rb-1|a:apt-rb-1"))

        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_block_after_cancel BEFORE DELETE ON inbound_events BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        try {
            assertTrue(runCatching { withWarning.block(id) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_block_after_cancel")
        }
        assertFalse(bindings.get(id)!!.blocked)
        assertEquals("PENDING", db.dao().outboxMessage("reply:ev-rb-1")?.state)
        assertTrue(callbackInTx.isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertFalse(settings.isConfirmationWarningRecorded("reply:ev-rb-1"))

        // Falha após cancelPendingOutbox em separate (ao gravar separada:) também desfaz tudo sem avisar.
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_separate_after_cancel BEFORE INSERT ON inbound_events BEGIN SELECT RAISE(ABORT, 'falha'); END",
        )
        try {
            assertTrue(runCatching { withWarning.separate(id, 30) }.isFailure)
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_separate_after_cancel")
        }
        assertEquals("c-rb-1", bindings.get(id)?.clientId)
        assertEquals("PENDING", db.dao().outboxMessage("reply:ev-rb-1")?.state)
        assertTrue(callbackInTx.isEmpty())
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        assertFalse(settings.isConfirmationWarningRecorded("reply:ev-rb-1"))
    }

    @Test fun `loop breaker HUMAN wait expires after 1 hour, pulls back future pausedAt and quota pause keeps 1 hour expiry`() = runBlocking {
        val t0 = 1_700_000_000_000L
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, t0))
        val session = ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, t0, "bk-lb")
        db.dao().saveConversation(session)
        db.dao().saveMessagingBinding(
            bindings.get(id)!!.copy(
                paused = false,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = t0 + 2 * PAUSE_AUTO_RESUME_MS,
            ),
        )
        val futureBinding = requireNotNull(bindings.get(id))
        assertTrue(isLoopBreakerHumanWait(futureBinding, session))
        assertFalse(isUnansweredHumanLimitPause(futureBinding, session))

        // Relógio corrigido para trás: pullBackFutureMarksIfNeeded puxa pausedAt para `now`.
        val pulled = requireNotNull(bindings.pullBackFutureMarksIfNeeded(futureBinding, t0))
        assertEquals(t0, pulled.pausedAt)
        assertFalse(pauseExpired(pulled, t0 + PAUSE_AUTO_RESUME_MS - 1L, session))
        assertTrue(pauseExpired(pulled, t0 + PAUSE_AUTO_RESUME_MS, session))

        // Limite de mensagens durante a parada: nada muda, já está calada e a hora escrita no aviso continua valendo.
        assertTrue(bindings.pause(id, needsAttention = true, now = t0 + 10_000L))
        assertEquals(pulled, bindings.get(id))
        assertEquals("HUMAN", db.dao().conversation(id)?.step)

        // O dono respondeu: pausa comum dele, contada da fala, sem sobrar sessão de pedido.
        assertTrue(bindings.pause(id, now = t0 + 20_000L))
        val afterOwner = requireNotNull(bindings.get(id))
        assertTrue(afterOwner.paused)
        assertEquals(0, afterOwner.invalidStreak)
        assertEquals(t0 + 20_000L, afterOwner.pausedAt)
        assertNull(db.dao().conversation(id))
    }

    @Test fun `relink during the loop breaker wait keeps the return hour while an explicit request stays without one`() = runBlocking {
        val t0 = 1_700_000_000_000L
        db.dao().saveClient(ClientEntity("c3", "Carlos", ""))
        bindings.observe(id, "Maria", t0)
        assertTrue(bindings.link(id, "c1"))
        assertTrue(bindings.resume(id, t0))
        val limite = OperationalMessageProcessor.LOOP_BREAKER_LIMIT
        db.dao().saveConversation(ConversationSessionEntity(id, "c1", "HUMAN", null, null, null, null, false, t0, "bk-r1"))
        db.dao().saveMessagingBinding(bindings.get(id)!!.copy(paused = false, invalidStreak = limite, pausedAt = t0))

        assertTrue(bindings.relink(id, "c2", t0 + 60_000L))
        val trocado = requireNotNull(bindings.get(id))
        assertTrue(trocado.paused)
        assertEquals(t0, trocado.pausedAt)
        assertEquals("o motivo continua sendo o robô não ter entendido", limite, trocado.invalidStreak)
        assertFalse(pauseExpired(trocado, t0 + PAUSE_AUTO_RESUME_MS - 1L, null))
        assertTrue("sem a hora a conversa nunca voltaria ao robô", pauseExpired(trocado, t0 + PAUSE_AUTO_RESUME_MS, null))

        // Quem PEDIU o barbeiro continua sem prazo depois da troca.
        assertTrue(bindings.resume(id, t0 + 120_000L))
        db.dao().saveConversation(ConversationSessionEntity(id, "c2", "HUMAN", null, null, null, null, false, t0, "bk-r2"))
        assertTrue(bindings.relink(id, "c3", t0 + 180_000L))
        assertEquals(0L, bindings.get(id)!!.pausedAt)
        assertTrue(bindings.get(id)!!.paused)
    }

    @Test fun `returnToRobot returns MAINTENANCE for requireWaitingForBarber false while maintenance is active`() = runBlocking {
        val leftWaiting = mutableListOf<String>()
        val warned = mutableListOf<OutboxEntity>()
        val guarded = ConversationBindings(
            db,
            onLeftWaiting = { leftWaiting += it },
            onLabelBlockedConfirmations = { _, confirmations -> warned += confirmations },
        )
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        db.dao().enqueue(OutboxEntity("reply:ev-maint-1", id, "Horário confirmado", "confirm:ev-maint-1|a:apt-1"))

        val result = DataMaintenanceLock.withMaintenance {
            guarded.returnToRobot(id, requireWaitingForBarber = false, now = 20)
        }

        assertEquals(ReturnToRobotResult.MAINTENANCE, result)
        assertTrue("conversa continua pausada", requireNotNull(bindings.get(id)).paused)
        assertEquals("PENDING", db.dao().outboxMessage("reply:ev-maint-1")?.state)
        assertTrue(leftWaiting.isEmpty())
        assertTrue(warned.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `returnToRobot waits for processingMutex before running transaction`() = runBlocking {
        bindings.observe(id, "Maria", 10)
        assertTrue(bindings.link(id, "c1"))
        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()

        val holder = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            DataMaintenanceLock.withProcessingIfIdle {
                lockAcquired.complete(Unit)
                releaseLock.await()
            }
        }
        var attempt: Deferred<ReturnToRobotResult>? = null
        try {
            withTimeout(5_000L) { lockAcquired.await() }

            val pendingAttempt = async(Dispatchers.Default) {
                bindings.returnToRobot(id, requireWaitingForBarber = false, now = 20)
            }
            attempt = pendingAttempt
            // Dá tempo de a corrotina entrar na espera do processingMutex.
            kotlinx.coroutines.delay(100L)
            assertFalse("returnToRobot não pode concluir com processingMutex ocupado", pendingAttempt.isCompleted)
            assertTrue("vínculo não pode mudar enquanto processingMutex está preso", requireNotNull(bindings.get(id)).paused)

            releaseLock.complete(Unit)
            withTimeout(5_000L) { holder.await() }
            assertEquals(ReturnToRobotResult.RETURNED, withTimeout(5_000L) { pendingAttempt.await() })
            assertFalse(requireNotNull(bindings.get(id)).paused)
        } finally {
            withContext(NonCancellable) {
                releaseLock.complete(Unit)
                runCatching {
                    withTimeout(5_000L) {
                        if (holder.isActive) holder.cancel()
                        runCatching { holder.join() }
                        attempt?.let {
                            if (it.isActive) it.cancel()
                            runCatching { it.join() }
                        }
                    }
                }
            }
        }
    }
}
