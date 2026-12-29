package com.barberflow.app.messaging

import android.content.Context
import androidx.sqlite.db.SimpleSQLiteQuery
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Testes discriminativos do lote cirurgico 05116 em [OperationalMessageProcessor]:
 * - Achado 1: queda do ouvinte com robo ligado (`:342` e pos-ReadAgenda `:414`) grava fala da dona sem gravar cliente.
 * - Achado 2: fala humana >= 60 min cobrindo E1 + cliente E2 pos-expiracao (paused=false, expiredPause=true e borda 60:00.000).
 * - Achado 4: confirmacao nascida no escuro enviada no retry mesmo quando E2 regular posterior expirou aos 30 min.
 */
class OmpFixes05116Test : BarberWaitingTestBase() {
    private val minute = 60_000L

    @Before fun clearWatchState() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun clearWatchStateAfter() {
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun watch() = RobotWatchState(context, now = { t })

    private suspend fun binding() = requireNotNull(db.dao().messagingBinding(chat))

    private fun eventSeen(key: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(key)),
        ).use { it.moveToFirst() }

    private fun labeledBatch(label: String, vararg events: OperationalEvent, chatId: String = chat) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, label, events.toList())

    private fun procBlind(
        enabled: suspend () -> Boolean = { !settings.paused },
    ) = OperationalMessageProcessor(
        db = db,
        adapter = gated,
        enabled = enabled,
        now = { t },
        onDispatch = { expected = it },
        settings = settings,
        onOwnerNotice = { notice -> OwnerNoticeDelivery.deliver(context, db, notice) },
        blindWindow = { at -> watch().activeBlindWindow(at) },
        blindResumeAt = { at -> watch().activeBlindResumeAt(at) },
    )

    // ---------- Achado 1: !wasEnabled && listenerDroppedWhileOn() grava fala da dona ----------

    @Test(timeout = 30_000)
    fun `achado 1 direct listener drop pauses chat and records owner speech without recording client`() = runBlocking {
        t = clock
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(false)
        val own = event("a1d-own", "Pode deixar que eu respondo", time = clock - 1_000L, own = true)
        val client = event("a1d-cli", "oi", time = clock - 500L)

        assertNull(procBlind(enabled = { false }).process(batch(own, client)))
        val after = binding()
        assertTrue(after.paused)
        assertEquals(own.timestamp, after.pausedAt)
        assertTrue(eventSeen("a1d-own"))
        assertFalse("mensagem do cliente nao pode ser gravada com ouvinte caido", eventSeen("a1d-cli"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `achado 1 post ReadAgenda listener drop pauses chat and records owner speech without recording client`() = runBlocking {
        t = clock
        val agendaChat = "wa:" + "d".repeat(64)
        val previousFonte = FonteDeContatos.atual
        var lerCalls = 0
        var enabledCalls = 0
        try {
            db.dao().saveClient(
                ClientEntity(
                    "c-diego-05116",
                    "Diego Prado",
                    "34 99123-4567",
                    source = encodeOrigem(OrigemCliente.Contatos("Diego Prado")),
                ),
            )
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos {
                    lerCalls += 1
                    settings.setListenerConnected(false)
                    return LeituraContatos.Lidos(
                        listOf(
                            ContatoCelular(
                                77L,
                                "k77",
                                "Diego Prado",
                                listOf(NumeroContato("(34) 99123-4567", null, 2, null)),
                            ),
                        ),
                        truncado = false,
                    )
                }
            }
            val own = event("a1r-own", "Te atendo ja", time = clock - 1_000L, own = true)
            val client = event("a1r-cli", "oi", time = clock - 500L)

            val result = procBlind(enabled = { ++enabledCalls == 1 }).process(
                labeledBatch("Diego Prado", own, client, chatId = agendaChat),
            )
            assertNull(result)
            assertEquals("precisa ter atravessado ReadAgenda", 1, lerCalls)
            val created = db.dao().messagingBinding(agendaChat)
            assertNotNull(created)
            assertTrue(created!!.paused)
            assertEquals(own.timestamp, created.pausedAt)
            assertTrue(eventSeen("a1r-own"))
            assertFalse("mensagem do cliente nao pode ser gravada com ouvinte caido", eventSeen("a1r-cli"))
            assertTrue(fake.sent.isEmpty())
        } finally {
            FonteDeContatos.atual = previousFonte
        }
    }

    // ---------- Achado 2: fala antiga da dona >= 60 min + E1 + E2 pos-expiracao ----------

    @Test(timeout = 30_000)
    fun `achado 2A unpaused batch consumes E1 and answers E2 after expired owner speech`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 70 * minute; lastAliveAt = t0 + 70 * minute }
        t = t0 + 70 * minute
        db.dao().saveMessagingBinding(binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = t0))

        val own = event("a2a-own", "Ja te atendo", time = t0 + 5 * minute, own = true)
        val e1 = event("a2a-e1", "quero remarcar", time = t0 + 15 * minute)
        val e2 = event("a2a-e2", "oi", time = t0 + 69 * minute)
        val receivedAt = mapOf(own.eventKey to t, e1.eventKey to t, e2.eventKey to t)

        assertEquals(SendResult.Sent, procBlind().process(batch(own, e1, e2), receivedAt = receivedAt))
        assertTrue(eventSeen("a2a-own"))
        assertTrue(eventSeen("a2a-e1"))
        assertTrue(eventSeen("a2a-e2"))
        val after = binding()
        assertFalse(after.paused)
        assertEquals(0, after.invalidStreak)
        assertEquals(e2.timestamp, after.lastProcessedAt)
        assertNull("E1 nao pode gerar resposta na outbox", db.dao().outboxMessage("reply:a2a-e1"))
        assertEquals("SENT", db.dao().outboxMessage("reply:a2a-e2")?.state)
        assertEquals(1, fake.sent.size)
        assertEquals(db.dao().outboxMessage("reply:a2a-e2")?.body, sent().single())
    }

    @Test(timeout = 30_000)
    fun `achado 2A unpaused cancels only E1 confirmation and preserves E2 confirmation`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 70 * minute; lastAliveAt = t0 + 70 * minute }
        t = t0 + 70 * minute
        val own = event("a2ac-own", "Ja retorno", time = t0 + 5 * minute, own = true)
        val e1 = event("a2ac-e1", "1", time = t0 + 15 * minute)
        val e2 = event("a2ac-e2", "1", time = t0 + 69 * minute)
        db.dao().saveMessagingBinding(
            binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = e2.timestamp),
        )
        db.dao().insertAppointment(
            AppointmentEntity("apt-a2ac-1", "client", "barber", "cut", t0 + 180 * minute, t0 + 210 * minute, "CONFIRMED"),
        )
        db.dao().insertAppointment(
            AppointmentEntity("apt-a2ac-2", "client", "barber", "cut", t0 + 240 * minute, t0 + 270 * minute, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity(e1.eventKey, t))
        db.dao().insertEvent(InboundEventEntity(e2.eventKey, t))
        db.dao().enqueue(
            OutboxEntity("reply:a2ac-e1", chat, "Confirmado 1", "confirm:a2ac-e1|a:apt-a2ac-1", state = "PENDING", attempts = 0),
        )
        db.dao().enqueue(
            OutboxEntity("reply:a2ac-e2", chat, "Confirmado 2", "confirm:a2ac-e2|a:apt-a2ac-2", state = "PENDING", attempts = 0),
        )

        assertEquals(SendResult.Sent, procBlind().process(batch(own, e1, e2)))
        assertTrue(eventSeen("a2ac-own"))
        assertTrue(eventSeen("a2ac-e1"))
        assertFalse(binding().paused)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:a2ac-e1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:a2ac-e2")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:a2ac-e1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:a2ac-e2"))
        assertEquals(listOf("Confirmado 2"), sent())
    }

    @Test(timeout = 30_000)
    fun `achado 2A expired pause auto resumes consumes E1 and answers E2`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 70 * minute; lastAliveAt = t0 + 70 * minute }
        t = t0 + 70 * minute
        db.dao().saveMessagingBinding(
            binding().copy(paused = true, pausedAt = t0, automationSince = 0L, lastProcessedAt = t0),
        )
        val own = event("a2ep-own", "Ja te atendo", time = t0 + 5 * minute, own = true)
        val e1 = event("a2ep-e1", "quero remarcar", time = t0 + 15 * minute)
        val e2 = event("a2ep-e2", "oi", time = t0 + 69 * minute)
        val receivedAt = mapOf(own.eventKey to t, e1.eventKey to t, e2.eventKey to t)

        assertEquals(SendResult.Sent, procBlind().process(batch(own, e1, e2), receivedAt = receivedAt))
        assertTrue(eventSeen("a2ep-own"))
        assertTrue(eventSeen("a2ep-e1"))
        assertTrue(eventSeen("a2ep-e2"))
        val after = binding()
        assertFalse(after.paused)
        assertEquals(0, after.invalidStreak)
        assertEquals(e2.timestamp, after.lastProcessedAt)
        assertNull("E1 nao pode gerar resposta na outbox", db.dao().outboxMessage("reply:a2ep-e1"))
        assertEquals("SENT", db.dao().outboxMessage("reply:a2ep-e2")?.state)
        assertEquals(1, fake.sent.size)
        assertEquals(db.dao().outboxMessage("reply:a2ep-e2")?.body, sent().single())
    }

    @Test(timeout = 30_000)
    fun `achado 2A expired pause still suppresses E1 between old expiry and new owner speech expiry`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 70 * minute; lastAliveAt = t0 + 70 * minute }
        t = t0 + 70 * minute
        db.dao().saveMessagingBinding(
            binding().copy(paused = true, pausedAt = t0, automationSince = 0L, lastProcessedAt = t0),
        )
        val own = event("a2ep2-own", "Ja te atendo", time = t0 + 5 * minute, own = true)
        // E1 chegou depois do fim da pausa antiga (t0+60m), mas antes do fim da pausa de own (t0+65m).
        val e1 = event("a2ep2-e1", "quero remarcar", time = t0 + 62 * minute)
        val e2 = event("a2ep2-e2", "oi", time = t0 + 69 * minute)
        val receivedAt = mapOf(own.eventKey to t, e1.eventKey to t, e2.eventKey to t)

        assertEquals(SendResult.Sent, procBlind().process(batch(own, e1, e2), receivedAt = receivedAt))
        assertTrue(eventSeen("a2ep2-own"))
        assertTrue(eventSeen("a2ep2-e1"))
        assertTrue(eventSeen("a2ep2-e2"))
        val after = binding()
        assertFalse(after.paused)
        assertEquals(0, after.invalidStreak)
        assertEquals(e2.timestamp, after.lastProcessedAt)
        assertNull("E1 nao pode gerar resposta na outbox", db.dao().outboxMessage("reply:a2ep2-e1"))
        assertEquals("SENT", db.dao().outboxMessage("reply:a2ep2-e2")?.state)
        assertEquals(1, fake.sent.size)
        assertEquals(db.dao().outboxMessage("reply:a2ep2-e2")?.body, sent().single())
    }

    @Test(timeout = 30_000)
    fun `achado 2A quota REJECTED still persists E1 atomically with expired own so retry never answers E1`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 70 * minute; lastAliveAt = t0 + 70 * minute }
        t = t0 + 70 * minute
        db.dao().saveMessagingBinding(binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = t0))
        val digest = NotificationParser.digest(chat)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit()
            .putLong("op_window_$digest", t + minute)
            .putLong("op_chat_gen_$digest", 0L)
            .commit()

        val own = event("a2rej-own", "Ja te atendo", time = t0 + 5 * minute, own = true)
        val e1 = event("a2rej-e1", "quero remarcar", time = t0 + 15 * minute)
        val e2 = event("a2rej-e2", "oi", time = t0 + 69 * minute)
        val receivedAt = mapOf(own.eventKey to t, e1.eventKey to t, e2.eventKey to t)

        assertNull(procBlind().process(batch(own, e1, e2), receivedAt = receivedAt))
        assertTrue(eventSeen("a2rej-own"))
        assertTrue("E1 deve ser gravada junto de own mesmo com cota REJECTED", eventSeen("a2rej-e1"))
        assertFalse("E2 nao deve ser queimada quando a cota rejeita", eventSeen("a2rej-e2"))
        assertFalse(binding().paused)
        assertTrue(fake.sent.isEmpty())

        // Relogio alcanca op_window_: retry responde somente E2, nunca E1.
        t = t0 + 71 * minute
        assertEquals(SendResult.Sent, procBlind().process(batch(own, e1, e2), receivedAt = receivedAt))
        assertNull("E1 nao pode ser respondida no retry", db.dao().outboxMessage("reply:a2rej-e1"))
        assertEquals("SENT", db.dao().outboxMessage("reply:a2rej-e2")?.state)
        assertEquals(0, binding().invalidStreak)
        assertEquals(1, fake.sent.size)
        assertEquals(db.dao().outboxMessage("reply:a2rej-e2")?.body, sent().single())
    }

    @Test(timeout = 30_000)
    fun `achado 2B exact 60 minute boundary with E2 does not pause and answers E2`() = runBlocking {
        t = clock
        db.dao().saveMessagingBinding(binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = 0L))
        val own = event("a2b-own", "Ja retorno", time = t - PAUSE_AUTO_RESUME_MS, own = true)
        val e2 = event("a2b-e2", "oi", time = t)

        assertEquals(SendResult.Sent, procBlind().process(batch(own, e2)))
        assertFalse(binding().paused)
        assertTrue(eventSeen("a2b-own"))
        assertTrue(eventSeen("a2b-e2"))
        assertEquals(1, fake.sent.size)
    }

    @Test(timeout = 30_000)
    fun `achado 2 control without E2 after owner pause keeps chat paused and silences E1`() = runBlocking {
        val t0 = clock
        watch().apply { blindFrom = t0; blindUntil = t0 + 70 * minute; lastAliveAt = t0 + 70 * minute }
        t = t0 + 70 * minute
        db.dao().saveMessagingBinding(binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = t0))
        val own = event("a2c-own", "Ja te atendo", time = t0 + 5 * minute, own = true)
        val e1 = event("a2c-e1", "oi", time = t0 + 15 * minute)
        val receivedAt = mapOf(own.eventKey to t, e1.eventKey to t)

        assertNull(procBlind().process(batch(own, e1), receivedAt = receivedAt))
        val after = binding()
        assertTrue(after.paused)
        assertEquals(own.timestamp, after.pausedAt)
        assertTrue(fake.sent.isEmpty())
    }

    // ---------- Achado 4: confirm:E1 nascida no escuro quando E2 regular expirou aos 30 min ----------

    @Test(timeout = 30_000)
    fun `achado 4 sends pending blind confirmation when later regular message expired at 30 minutes`() = runBlocking {
        val t0 = clock // 09:00 BRT
        val blindUntil = t0 + 40 * minute // 09:40 BRT
        val e1 = event("a4-e1", "1", time = t0 + 30 * minute) // 09:30 BRT
        val e2 = event("a4-e2", "oi", time = t0 + 41 * minute) // 09:41 BRT
        watch().apply { blindFrom = t0; this.blindUntil = blindUntil; lastAliveAt = blindUntil }
        db.dao().insertAppointment(
            AppointmentEntity("apt-a4-1", "client", "barber", "cut", t0 + 180 * minute, t0 + 210 * minute, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity(e1.eventKey, blindUntil))
        db.dao().insertEvent(InboundEventEntity(e2.eventKey, e2.timestamp))
        db.dao().enqueue(
            OutboxEntity("reply:a4-e1", chat, "Horario confirmado!", "confirm:a4-e1|a:apt-a4-1", state = "PENDING", attempts = 0),
        )
        db.dao().saveMessagingBinding(
            binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = e2.timestamp),
        )

        t = t0 + 72 * minute // 10:12 BRT
        val result = procBlind().process(batch(e1, e2))
        assertEquals(SendResult.Sent, result)
        assertEquals("SENT", db.dao().outboxMessage("reply:a4-e1")?.state)
        assertEquals(listOf("Horario confirmado!"), sent())
    }

    @Test(timeout = 30_000)
    fun `achado 4 negative control without E2 in batch stays null and keeps confirmation pending`() = runBlocking {
        val t0 = clock
        val blindUntil = t0 + 40 * minute
        val e1 = event("a4n1-e1", "1", time = t0 + 30 * minute)
        val e2Time = t0 + 41 * minute
        watch().apply { blindFrom = t0; this.blindUntil = blindUntil; lastAliveAt = blindUntil }
        db.dao().insertAppointment(
            AppointmentEntity("apt-a4n1-1", "client", "barber", "cut", t0 + 180 * minute, t0 + 210 * minute, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity(e1.eventKey, blindUntil))
        db.dao().insertEvent(InboundEventEntity("a4n1-e2", e2Time))
        db.dao().enqueue(
            OutboxEntity("reply:a4n1-e1", chat, "Horario confirmado!", "confirm:a4n1-e1|a:apt-a4n1-1", state = "PENDING", attempts = 0),
        )
        db.dao().saveMessagingBinding(
            binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = e2Time),
        )

        t = t0 + 72 * minute
        assertNull(procBlind().process(batch(e1)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:a4n1-e1")?.state)
        assertTrue(fake.sent.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `achado 4 negative control regular prompt without confirm prefix stays null`() = runBlocking {
        val t0 = clock
        val blindUntil = t0 + 40 * minute
        val e1 = event("a4n2-e1", "oi", time = t0 + 30 * minute)
        val e2 = event("a4n2-e2", "tudo bem", time = t0 + 41 * minute)
        watch().apply { blindFrom = t0; this.blindUntil = blindUntil; lastAliveAt = blindUntil }
        db.dao().insertEvent(InboundEventEntity(e1.eventKey, blindUntil))
        db.dao().insertEvent(InboundEventEntity(e2.eventKey, e2.timestamp))
        db.dao().enqueue(
            OutboxEntity("reply:a4n2-e1", chat, "Menu antigo", "reply:a4n2-e1", state = "PENDING", attempts = 0),
        )
        db.dao().saveMessagingBinding(
            binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = e2.timestamp),
        )

        t = t0 + 72 * minute
        assertNull(procBlind().process(batch(e1, e2)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:a4n2-e1")?.state)
        assertTrue(fake.sent.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `achado 4 negative control E2 absent from inbound_events stays null`() = runBlocking {
        val t0 = clock
        val blindUntil = t0 + 40 * minute
        val e1 = event("a4n3-e1", "1", time = t0 + 30 * minute)
        val e2 = event("a4n3-e2", "oi", time = t0 + 41 * minute)
        watch().apply { blindFrom = t0; this.blindUntil = blindUntil; lastAliveAt = blindUntil }
        db.dao().insertAppointment(
            AppointmentEntity("apt-a4n3-1", "client", "barber", "cut", t0 + 180 * minute, t0 + 210 * minute, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity(e1.eventKey, blindUntil))
        db.dao().enqueue(
            OutboxEntity("reply:a4n3-e1", chat, "Horario confirmado!", "confirm:a4n3-e1|a:apt-a4n3-1", state = "PENDING", attempts = 0),
        )
        db.dao().saveMessagingBinding(
            binding().copy(paused = false, pausedAt = 0L, automationSince = 0L, lastProcessedAt = e2.timestamp),
        )

        t = t0 + 72 * minute
        assertNull(procBlind().process(batch(e1, e2)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:a4n3-e1")?.state)
        assertTrue(fake.sent.isEmpty())
    }
}
