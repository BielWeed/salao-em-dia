package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.data.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OperationalMessageProcessorTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()
    private fun event(id: String, body: String = "oi", own: Boolean = false, time: Long = clock) = OperationalEvent(id, body, time, own)
    private fun batch(vararg events: OperationalEvent) = OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", events.toList())
    private fun processor(gate: suspend () -> Boolean = { true }) = OperationalMessageProcessor(db, fake, gate, now = { clock })
    private suspend fun advanceSteps(
        prefix: String,
        steps: List<String>,
        batchOf: (OperationalEvent) -> OperationalBatch = { batch(it) },
    ) {
        steps.forEachIndexed { i, text ->
            processor().process(batchOf(event("$prefix$i", text, time = clock - 20 + i)))
        }
    }
    private fun hasInboundEvent(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }
    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "op-proc.db").build()

    @Before fun setup() = runBlocking {
        context.deleteDatabase("op-proc.db")
        db = open()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true)) // Simulator consent must not authorize or block real mode.
        db.dao().saveClient(ClientEntity("client", "Cliente", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Cliente", clock)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
    }
    @After fun teardown() { db.close(); context.deleteDatabase("op-proc.db") }

    @Test fun `pending unavailable reply survives restart without replaying booking transition`() = runBlocking {
        var time = clock
        val unavailable = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("No current action")
        }
        val snapshot = batch(event("retry-start"))
        assertTrue(OperationalMessageProcessor(db, unavailable, { true }, { time }).process(snapshot) is SendResult.Unavailable)
        assertEquals("PENDING", db.dao().outboxMessage("reply:retry-start")!!.state)
        val session = db.dao().conversation(chat)!!
        db.close()
        db = open()
        bindings = ConversationBindings(db)
        assertNull(OperationalMessageProcessor(db, fake, { true }, { time }).process(snapshot))
        time += 1000
        assertEquals(SendResult.Sent, OperationalMessageProcessor(db, fake, { true }, { time }).process(snapshot))
        assertEquals(session, db.dao().conversation(chat))
        assertEquals(1, db.dao().outboxMessages().size)
        assertEquals(2, db.dao().outboxMessage("reply:retry-start")!!.attempts)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `ordered batch advances all transitions but dispatches only last reply`() = runBlocking {
        assertEquals(
            SendResult.Sent,
            processor().process(batch(event("e3", "1", time = clock), event("e1", "oi", time = clock - 2), event("e2", "agendar", time = clock - 1))),
        )
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals(1, fake.sent.size)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:e1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:e2")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:e3")?.state)
    }

    @Test fun `consent disabled paused unlinked and blocked never create session or send`() = runBlocking {
        val blockedChat = "wa:" + "b".repeat(64)
        bindings.observe(blockedChat, "Spam", clock - 10)
        assertTrue(bindings.block(blockedChat))
        processor { false }.process(batch(event("disabled")))
        bindings.pause(chat, now = clock)
        processor().process(batch(event("paused")))
        bindings.unlink(chat)
        processor().process(batch(event("unlinked")))
        processor().process(batch(event("blocked-msg")).copy(identityHash = blockedChat))
        assertNull(db.dao().conversation(chat))
        assertNull(db.dao().conversation(blockedChat))
        assertNull(bindings.get(blockedChat)?.clientId)
        assertTrue(db.dao().outboxMessages().isEmpty())
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `stale and future events cannot transition or send`() = runBlocking {
        processor().process(batch(event("old", time = clock - 300001)))
        processor().process(batch(event("future", time = clock + 1)))
        assertNull(db.dao().conversation(chat))
        assertTrue(fake.sent.isEmpty())
        assertEquals(SendResult.Sent, processor().process(batch(event("boundary", time = clock - 300000))))
    }

    @Test fun `unseen own event pauses entire batch before earlier confirmation can book`() = runBlocking {
        advanceSteps("setup", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val count = fake.sent.size
        db.dao().enqueue(OutboxEntity("pending", chat, "aguarde", "pending"))
        processor().process(batch(event("confirm", "1", time = clock - 1), event("manual", "Já respondi", own = true)))
        assertTrue(bindings.get(chat)!!.paused)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals(count, fake.sent.size)
        assertEquals("CANCELLED", db.dao().outboxMessage("pending")?.state)
    }

    @Test fun `own dedupe survives reopening and operator resume`() = runBlocking {
        val own = event("own", "manual", own = true, time = clock - 1)
        processor().process(batch(own))
        assertTrue(bindings.get(chat)!!.paused)
        db.close()
        db = open()
        bindings = ConversationBindings(db)
        assertTrue(bindings.resume(chat, 0))
        assertEquals(SendResult.Sent, processor().process(batch(own, event("new"))))
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
    }

    @Test(timeout = 30_000)
    fun `duplicate delivery across concurrent instances never duplicates reply`() = runBlocking {
        withTimeout(10_000L) {
            coroutineScope {
                val one = async { processor().process(batch(event("once"))) }
                val two = async { processor().process(batch(event("once"))) }
                one.await(); two.await()
            }
        }
        assertEquals(1, fake.sent.size)
        assertEquals(1, db.dao().outboxMessages().size)
    }

    @Test fun `license revoked before dispatch stops already persisted reply`() = runBlocking {
        val gate: suspend () -> Boolean = { db.inTransaction() || db.dao().outboxMessages().isEmpty() }
        processor(gate).process(batch(event("revoked")))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertTrue(fake.sent.isEmpty())
        assertNotEquals("SENT", db.dao().outboxMessage("reply:revoked")?.state)
    }

    @Test fun `relink before dispatch never sends old customer reply`() = runBlocking {
        db.dao().saveClient(ClientEntity("other", "Outro", ""))
        var changed = false
        val gate: suspend () -> Boolean = {
            if (!changed && !db.inTransaction() && db.dao().outboxMessages().isNotEmpty()) {
                changed = true
                bindings.unlink(chat)
                bindings.link(chat, "other")
                bindings.resume(chat, 0)
            }
            true
        }
        processor(gate).process(batch(event("old-customer")))
        assertEquals("other", bindings.get(chat)?.clientId)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:old-customer")?.state)
    }

    @Test fun `confirmation observed while disabled never replays after enabling`() = runBlocking {
        advanceSteps("setup", listOf("oi", "1", "1", "1", "1", "2"))
        val ignored = event("disabled-confirm", "1", time = clock - 1)
        processor { false }.process(batch(ignored))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        processor().process(batch(ignored, event("fresh", "mensagem inválida")))
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
    }

    @Test fun `own event while disabled persists human pause`() = runBlocking {
        processor { false }.process(batch(event("disabled-own", "resposta manual", own = true)))
        assertTrue(bindings.get(chat)!!.paused)
        processor().process(batch(event("later")))
        assertTrue(fake.sent.isEmpty())
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `resume excludes messages at or before activation boundary`() = runBlocking {
        bindings.resume(chat, clock - 1)
        processor().process(batch(event("before", "atendente", time = clock - 2),
            event("boundary", "atendente", time = clock - 1), event("after")))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `snapshot invalidated during confirmation rolls back reservation state and claims`() = runBlocking {
        advanceSteps("setup", listOf("oi", "1", "1", "1", "1", "2"))
        val gate: suspend () -> Boolean = { db.dao().appointments().first().isEmpty() }
        processor(gate).process(batch(event("snapshot-confirm", "1")))
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertNull(db.dao().outboxMessage("reply:snapshot-confirm"))
        assertEquals(SendResult.Sent, processor().process(batch(event("snapshot-confirm", "1"))))
        assertEquals(1, db.dao().appointments().first().size)
    }

    @Test fun `older batch cannot confirm after newer event advances watermark`() = runBlocking {
        advanceSteps("setup", listOf("oi", "1", "1", "1", "1", "2"))
        processor().process(batch(event("newer-invalid", "inválido", time = clock)))
        processor().process(batch(event("delayed-confirm", "1", time = clock - 1)))
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
    }

    @Test fun `human handoff within batch stays committed despite later inbound messages`() = runBlocking {
        processor().process(batch(event("human", "atendente", time = clock - 1), event("later-menu", "oi")))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        // Só o aviso do pedido sai (texto aprovado); a mensagem seguinte do mesmo lote não vira resposta nem cancela o aviso.
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.startsWith("Certo! Já avisei a equipe do salão."))
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
        assertEquals(-1L, db.dao().insertEvent(InboundEventEntity("later-menu", clock)))
    }

    @Test fun `newly revealed own event pauses even when older than inbound watermark`() = runBlocking {
        processor().process(batch(event("newer-inbound", time = clock)))
        assertEquals(1, fake.sent.size)
        processor().process(batch(event("late-own", "manual", own = true, time = clock - 1), event("newer-inbound", time = clock)))
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `new conversation creates provisional client asks name rejects invalid and greets after valid name`() = runBlocking {
        val newChat = "wa:" + "c".repeat(64)
        val longLabel = "Contato Muito Longo Que Passa Facilmente De Quarenta Caracteres"
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun send(id: String, body: String) = OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, longLabel, listOf(OperationalEvent(id, body, t, false)))

        assertEquals(SendResult.Sent, proc().process(send("m1", "Oi")))
        val binding = requireNotNull(bindings.get(newChat))
        assertFalse(binding.paused)
        assertFalse(binding.blocked)
        val clientId = requireNotNull(binding.clientId)
        val provisional = requireNotNull(db.dao().client(clientId))
        assertEquals("whatsapp", provisional.source)
        assertFalse(provisional.nameConfirmed)
        assertEquals("", provisional.phone)
        assertEquals(40, provisional.name.length)
        assertTrue(fake.sent.last().second.contains("nome", ignoreCase = true))

        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(send("m2", "12345")))
        assertFalse(db.dao().client(clientId)!!.nameConfirmed)
        assertEquals(1, bindings.get(newChat)!!.invalidStreak)
        assertTrue(fake.sent.last().second.contains("nome", ignoreCase = true))

        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(send("m3", "😀✂️")))
        assertFalse(db.dao().client(clientId)!!.nameConfirmed)
        assertEquals(2, bindings.get(newChat)!!.invalidStreak)

        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(send("m4", "  joão   pedro  ")))
        val confirmed = requireNotNull(db.dao().client(clientId))
        assertTrue(confirmed.nameConfirmed)
        assertEquals("João Pedro", confirmed.name)
        assertEquals("whatsapp", confirmed.source)
        assertEquals(0, bindings.get(newChat)!!.invalidStreak)
        val menuReply = fake.sent.last().second
        assertTrue("Deve cumprimentar com o nome gravado: $menuReply", menuReply.contains("Prazer, *João Pedro*!"))
        assertTrue(menuReply.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `manual client never receives name prompt`() = runBlocking {
        assertEquals(SendResult.Sent, processor().process(batch(event("manual-hi", "oi"))))
        val reply = fake.sent.single().second
        assertFalse(reply.contains("qual é o seu *nome*", ignoreCase = true))
        assertTrue(reply.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `blocked conversation ignores messages and unblock resumes on next message`() = runBlocking {
        val blockedChat = "wa:" + "d".repeat(64)
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun send(id: String, body: String, at: Long = t) =
            OperationalBatch(blockedChat, OperationalIdentitySource.SHORTCUT, "Contato", listOf(OperationalEvent(id, body, at, false)))

        bindings.observe(blockedChat, "Contato", t - 10)
        assertTrue(bindings.block(blockedChat))
        assertNull(proc().process(send("b1", "Oi")))
        assertNull(bindings.get(blockedChat)!!.clientId)
        assertTrue(fake.sent.isEmpty())

        t += 5_000L
        assertTrue(bindings.unblock(blockedChat, t))
        // Mensagem de antes do desbloqueio continua ignorada.
        assertNull(proc().process(send("b-old", "Oi antigo", at = t - 1)))
        assertTrue(fake.sent.isEmpty())

        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(send("b2", "Oi agora")))
        assertNotNull(bindings.get(blockedChat)!!.clientId)
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.contains("nome", ignoreCase = true))
    }

    @Test fun `two automatic conversations cannot list or cancel each other bookings`() = runBlocking {
        val chatA = "wa:" + "e".repeat(64)
        val chatB = "wa:" + "f".repeat(64)
        var t = clock
        var seq = 0
        suspend fun sendTo(target: String, label: String, body: String): SendResult? {
            t += 1_000L
            val batch = OperationalBatch(target, OperationalIdentitySource.SHORTCUT, label, listOf(OperationalEvent("ev-${seq++}", body, t, false)))
            return OperationalMessageProcessor(db, fake, { true }, now = { t }).process(batch)
        }

        // Conversa A se apresenta e agenda 10:00 (opção 2 do menu de horários).
        listOf("Oi", "Lucas", "1", "1", "1", "1", "2", "1").forEach {
            assertEquals(SendResult.Sent, sendTo(chatA, "Lucas", it))
        }
        val bookingA = db.dao().appointments().first().single()

        // Conversa B se apresenta e tenta listar e cancelar o agendamento de A.
        assertEquals(SendResult.Sent, sendTo(chatB, "Rafael", "Oi"))
        assertEquals(SendResult.Sent, sendTo(chatB, "Rafael", "Rafael"))
        assertEquals(SendResult.Sent, sendTo(chatB, "Rafael", "2"))
        val listReplyB = fake.sent.last().second
        assertFalse("Conversa B não pode listar reserva de A", listReplyB.contains("10:00"))
        assertTrue(listReplyB.contains("não tem próximos horários", ignoreCase = true))

        assertEquals(SendResult.Sent, sendTo(chatB, "Rafael", "cancelar ${bookingA.id}"))
        assertEquals(SendResult.Sent, sendTo(chatB, "Rafael", "1"))
        assertEquals("CONFIRMED", db.dao().appointment(bookingA.id)!!.status)
    }

    @Test fun `own message pauses automatic conversation and resume returns it to robot`() = runBlocking {
        val autoChat = "wa:" + "1".repeat(64)
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun send(id: String, body: String, own: Boolean = false) =
            OperationalBatch(autoChat, OperationalIdentitySource.SHORTCUT, "Pedro", listOf(OperationalEvent(id, body, t, own)))

        assertEquals(SendResult.Sent, proc().process(send("a1", "Oi")))
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(send("a2", "Pedro")))
        val repliesBefore = fake.sent.size

        t += 1_000L
        assertNull(proc().process(send("a3-own", "Fala Pedro, já te atendo", own = true)))
        assertTrue(bindings.get(autoChat)!!.paused)

        t += 1_000L
        assertNull(proc().process(send("a4", "Quero cortar")))
        assertEquals(repliesBefore, fake.sent.size)

        t += 1_000L
        assertTrue(bindings.resume(autoChat, t))
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(send("a5", "Oi de novo")))
        assertEquals(repliesBefore + 1, fake.sent.size)
        assertTrue(fake.sent.last().second.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `three consecutive invalid messages pause conversation and valid choice resets streak`() = runBlocking {
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun send(id: String, body: String) = OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(OperationalEvent(id, body, t, false)))

        assertEquals(SendResult.Sent, proc().process(send("s0", "oi")))
        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("inv1", "blablabla")))
        assertEquals(1, bindings.get(chat)!!.invalidStreak)
        assertFalse(bindings.get(chat)!!.paused)

        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("inv2", "outro texto")))
        assertEquals(2, bindings.get(chat)!!.invalidStreak)
        assertFalse(bindings.get(chat)!!.paused)

        // Escolha válida zera o contador.
        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("ok1", "1")))
        assertEquals(0, bindings.get(chat)!!.invalidStreak)
        assertFalse(bindings.get(chat)!!.paused)

        // Agora 3 inválidas seguidas disparam o corta-loop.
        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("loop1", "inexistente 1")))
        assertEquals(1, bindings.get(chat)!!.invalidStreak)
        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("loop2", "inexistente 2")))
        assertEquals(2, bindings.get(chat)!!.invalidStreak)
        val repliesBeforeThird = fake.sent.size

        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("loop3", "inexistente 3")))
        val afterThird = requireNotNull(bindings.get(chat))
        assertEquals(3, afterThird.invalidStreak)
        assertFalse(afterThird.paused)
        assertEquals(t, afterThird.pausedAt)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertEquals(repliesBeforeThird + 1, fake.sent.size)
        assertEquals(HumanWaiting.CONFIRMATION, fake.sent.last().second)

        t += 1_000L; assertNull(proc().process(send("loop4", "menu")))
        assertEquals(repliesBeforeThird + 1, fake.sent.size)
    }

    @Test fun `whatsapp client is limited to two future bookings while manual client has no limit`() = runBlocking {
        val waChat = "wa:" + "2".repeat(64)
        var t = clock
        var seq = 0
        suspend fun sendTo(target: String, label: String, body: String): SendResult? {
            t += 1_000L
            val batch = OperationalBatch(target, OperationalIdentitySource.SHORTCUT, label, listOf(OperationalEvent("lim-${seq++}", body, t, false)))
            return OperationalMessageProcessor(db, fake, { true }, now = { t }).process(batch)
        }

        // Cliente WhatsApp se identifica e marca 2 horários futuros pelo número.
        listOf("Oi", "Bruno", "1", "1", "1", "1", "1", "1").forEach { sendTo(waChat, "Bruno", it) }
        listOf("menu", "1", "1", "1", "1", "1", "1").forEach { sendTo(waChat, "Bruno", it) }
        val waClientId = requireNotNull(bindings.get(waChat)!!.clientId)
        assertEquals(2, db.dao().upcoming(waClientId, t).size)

        // 3º horário futuro do cliente WhatsApp é recusado com o menu de opções, já no "1" (Agendar).
        listOf("menu", "1").forEach { sendTo(waChat, "Bruno", it) }
        assertEquals("SERVICE", db.dao().conversation(waChat)?.step)
        assertEquals("MAIN", db.menus().get(waChat)?.kind)
        assertEquals(
            "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.\n\n" +
                "2️⃣ *Consultar ou alterar agendamento*\n" +
                "3️⃣ *Falar com atendente*\n" +
                "0️⃣ Menu principal",
            fake.sent.last().second,
        )
        assertEquals(2, db.dao().upcoming(waClientId, t).size)

        // Cliente manual (source == null) não tem limite: marca 3 horários futuros.
        listOf("oi", "1", "1", "1", "1", "1", "1").forEach { sendTo(chat, "Cliente", it) }
        listOf("menu", "1", "1", "1", "1", "1", "1").forEach { sendTo(chat, "Cliente", it) }
        listOf("menu", "1", "1", "1", "1", "1", "1").forEach { sendTo(chat, "Cliente", it) }
        assertEquals(3, db.dao().upcoming("client", t).size)
    }

    @Test fun `three thanks after booking confirmation do not trigger loop breaker and allow booking again`() = runBlocking {
        var t = clock
        var seq = 0
        suspend fun sendBody(body: String): SendResult? {
            t += 1_000L
            val batch = OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(OperationalEvent("thanks-${seq++}", body, t, false)))
            return OperationalMessageProcessor(db, fake, { true }, now = { t }).process(batch)
        }

        listOf("oi", "1", "1", "1", "1", "1", "1").forEach {
            assertEquals(SendResult.Sent, sendBody(it))
        }
        assertEquals("COMPLETE", db.dao().conversation(chat)!!.step)
        assertEquals(1, db.dao().upcoming("client", t).size)

        listOf("Obrigado", "Valeu", "👍").forEach { thanks ->
            assertEquals(SendResult.Sent, sendBody(thanks))
            val binding = requireNotNull(bindings.get(chat))
            assertFalse("Agradecimento '$thanks' não pode pausar a conversa", binding.paused)
            assertEquals(0, binding.invalidStreak)
        }

        listOf("menu", "1", "1", "1", "1", "1", "1").forEach {
            assertEquals(SendResult.Sent, sendBody(it))
        }
        assertEquals(2, db.dao().upcoming("client", t).size)
        assertFalse(bindings.get(chat)!!.paused)
    }

    @Test fun `duplicate client bindings pause conversation consume events cancel pending outbox and never leak appointments`() = runBlocking {
        val dupChatA = "wa:" + "7".repeat(64)
        val dupChatB = "wa:" + "8".repeat(64)
        db.dao().saveClient(ClientEntity("shared", "Carlos", ""))
        val start = Instant.parse("2026-09-16T14:00:00Z").toEpochMilli()
        val booking = AppointmentEntity("bk-shared", "shared", "barber", "cut", start, start + 1_800_000L, "CONFIRMED")
        assertTrue(BookingStore(db).reserve(booking))
        // A reserva congela o preço do serviço; o que importa aqui é que nada mude depois dela.
        val storedBooking = db.dao().appointment("bk-shared")
        // Simula dado antigo já gravado no aparelho com duas conversas ligadas ao mesmo cliente.
        db.dao().saveMessagingBinding(MessagingBindingEntity(dupChatA, "Carlos 1", "shared", paused = false, lastSeenAt = clock - 10))
        db.dao().saveMessagingBinding(MessagingBindingEntity(dupChatB, "Carlos 2", "shared", paused = false, lastSeenAt = clock - 10))
        db.dao().enqueue(OutboxEntity("pending-dup", dupChatA, "aguarde", "pending-dup"))

        val incoming = OperationalBatch(
            dupChatA,
            OperationalIdentitySource.SHORTCUT,
            "Carlos 1",
            listOf(event("dup-hi", "oi", time = clock - 1), event("dup-2", "2", time = clock)),
        )
        assertNull(processor().process(incoming))

        assertTrue("Nenhuma resposta pode ser enviada quando o cliente está duplicado", fake.sent.isEmpty())
        assertTrue("A conversa precisa ficar pausada para o barbeiro resolver", bindings.get(dupChatA)!!.paused)
        assertEquals("shared", bindings.get(dupChatA)!!.clientId)
        assertEquals("shared", bindings.get(dupChatB)!!.clientId)
        assertEquals("CANCELLED", db.dao().outboxMessage("pending-dup")?.state)
        assertNull(db.dao().outboxMessage("reply:dup-2"))
        assertEquals(-1L, db.dao().insertEvent(InboundEventEntity("dup-hi", clock)))
        assertEquals(-1L, db.dao().insertEvent(InboundEventEntity("dup-2", clock)))
        assertNotNull(db.dao().client("shared"))
        assertEquals(storedBooking, db.dao().appointment("bk-shared"))

        // Mesmo depois da primeira pausada, a outra conversa ligada ao mesmo cliente também não pode responder.
        val secondIncoming = OperationalBatch(dupChatB, OperationalIdentitySource.SHORTCUT, "Carlos 2", listOf(event("dup-b-2", "2", time = clock)))
        assertNull(processor().process(secondIncoming))
        assertTrue(fake.sent.isEmpty())
        assertTrue(bindings.get(dupChatB)!!.paused)
        assertEquals(-1L, db.dao().insertEvent(InboundEventEntity("dup-b-2", clock)))
    }

    @Test fun `single conversation linked to client keeps responding normally to consult bookings`() = runBlocking {
        val start = Instant.parse("2026-09-16T14:00:00Z").toEpochMilli()
        val booking = AppointmentEntity("bk-single", "client", "barber", "cut", start, start + 1_800_000L, "CONFIRMED")
        assertTrue(BookingStore(db).reserve(booking))

        assertEquals(SendResult.Sent, processor().process(batch(event("single-hi", "oi", time = clock - 1))))
        assertEquals(SendResult.Sent, processor().process(batch(event("single-2", "2", time = clock))))

        assertFalse(bindings.get(chat)!!.paused)
        assertEquals(2, fake.sent.size)
        assertTrue("Conversa única deve consultar seus horários normalmente: ${fake.sent.last().second}", fake.sent.last().second.contains("11:00"))
    }

    @Test fun `stale notification snapshot never records inbound events or cancels outbox so newer batch processes both messages`() = runBlocking {
        advanceSteps("setup", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val repliesBefore = fake.sent.size

        // Também valida que um outbox pendente não é cancelado por snapshot velho.
        db.dao().enqueue(OutboxEntity("pending-keep", chat, "aguarde", "confirm:pending-keep"))

        val m1 = event("m1-confirm", "1", time = clock - 1)
        val m2 = event("m2-thanks", "obrigado", time = clock)
        val batch1 = batch(m1)
        val batch2 = batch(m1, m2)
        // Notificação ativa já mudou para [m1, m2] antes de o 1º lote [m1] ser avaliado.
        val activeEvents = listOf(m1, m2)

        val firstResult = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            snapshotCurrent = { activeEvents == batch1.events },
        ).process(batch1)

        assertNull("Snapshot desatualizado deve abortar sem efeito", firstResult)
        assertFalse("m1 não pode ficar gravado em inbound_events após snapshot velho", hasInboundEvent(m1.eventKey))
        assertEquals("Outbox pendente não pode ser cancelado por snapshot velho", "PENDING", db.dao().outboxMessage("pending-keep")?.state)
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals(repliesBefore, fake.sent.size)

        db.dao().cancelOutboxById("pending-keep")

        val secondResult = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            snapshotCurrent = { activeEvents == batch2.events },
        ).process(batch2)

        assertEquals(SendResult.Sent, secondResult)
        assertTrue("m1 deve estar em inbound_events após o segundo lote", hasInboundEvent(m1.eventKey))
        assertTrue("m2 deve estar em inbound_events após o segundo lote", hasInboundEvent(m2.eventKey))
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:m1-confirm")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:m2-thanks")?.state)
        val sentReplies = fake.sent.drop(repliesBefore)
        assertEquals("Segundo lote deve processar e enviar confirmação de m1 e resposta de m2", 2, sentReplies.size)
        assertTrue("Confirmação de m1 deve sair primeiro: $sentReplies", sentReplies.first().second.contains("Horário confirmado"))
    }

    @Test fun `snapshot becoming stale during confirmation rolls back booking and inbound event without burning message`() = runBlocking {
        advanceSteps("setup", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        val confirmEvent = event("mid-stale-confirm", "1", time = clock - 1)
        val thanksEvent = event("mid-stale-thanks", "obrigado", time = clock)
        val staleDuringTx = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            snapshotCurrent = { db.dao().appointments().first().isEmpty() },
        ).process(batch(confirmEvent))

        assertNull(staleDuringTx)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertNull(db.dao().outboxMessage("reply:mid-stale-confirm"))
        assertFalse(hasInboundEvent(confirmEvent.eventKey))

        assertEquals(SendResult.Sent, processor().process(batch(confirmEvent, thanksEvent)))
        assertEquals(1, db.dao().appointments().first().size)
        assertEquals("SENT", db.dao().outboxMessage("reply:mid-stale-confirm")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:mid-stale-thanks")?.state)
    }

    @Test fun `resume after correcting ahead clock unblocks operational quota and replies to next message`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val ahead = clock + 86_400_000L
            assertTrue(bindings.resume(chat, ahead - 10_000L))
            val aheadGen = requireNotNull(bindings.get(chat)).automationSince
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, ahead, aheadGen),
            )
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { ahead }, settings = settings)
                    .process(batch(event("ahead-hi", "oi", time = ahead))),
            )
            assertEquals(1, fake.sent.size)

            assertTrue(bindings.resume(chat, clock))
            val afterFix = clock + 5_000L
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { afterFix }, settings = settings)
                    .process(batch(event("after-clock-fix", "oi", time = afterFix))),
            )
            assertEquals(2, fake.sent.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `reprocessing event seen while disabled never creates provisional ghost client after enabling`() = runBlocking {
        val newChat = "wa:" + "5".repeat(64)
        bindings.observe(newChat, "Visitante", clock - 10_000L)
        val clientsBefore = db.dao().clients().first().size

        val pausedEvent = event("seen-while-paused", "oi", time = clock - 1_000L)
        val pausedBatch = OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", listOf(pausedEvent))
        assertNull(processor { false }.process(pausedBatch))
        assertTrue(hasInboundEvent("seen-while-paused"))
        assertNull(bindings.get(newChat)!!.clientId)
        assertEquals(0L, bindings.get(newChat)!!.lastProcessedAt)

        assertNull(processor { true }.process(pausedBatch))
        assertNull("Evento já visto durante pausa não pode criar cliente provisório fantasma", bindings.get(newChat)!!.clientId)
        assertEquals(clientsBefore, db.dao().clients().first().size)
        assertTrue(fake.sent.isEmpty())

        val freshEvent = event("fresh-after-enable", "oi de novo", time = clock)
        val freshBatch = OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", listOf(pausedEvent, freshEvent))
        assertEquals(SendResult.Sent, processor { true }.process(freshBatch))
        assertNotNull(bindings.get(newChat)!!.clientId)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `relink after customer requested human keeps robot silent until explicit resume`() = runBlocking {
        db.dao().saveClient(ClientEntity("other-client", "Outro Cliente", ""))
        assertEquals(SendResult.Sent, processor().process(batch(event("ask-human", "atendente", time = clock - 2_000L))))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("só o aviso do pedido", 1, fake.sent.size)

        assertTrue(bindings.relink(chat, "other-client", clock - 1_000L))
        assertTrue(bindings.get(chat)!!.paused)

        assertNull(
            "Robô deve continuar em silêncio após Trocar cliente em conversa HUMAN",
            processor().process(batch(event("after-relink", "alguém aí?", time = clock))),
        )
        assertEquals("nada além do aviso do pedido", 1, fake.sent.size)
    }

    @Test fun `robot echo sent outbox does not pause`() = runBlocking {
        assertEquals(SendResult.Sent, processor().process(batch(event("m1", "oi", time = clock - 2))))
        val robotReply = fake.sent.single().second
        assertEquals("SENT", db.dao().outboxMessage("reply:m1")?.state)

        val result = processor().process(
            batch(
                event("echo-1", robotReply, own = true, time = clock - 1),
                event("m2", "1", time = clock),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("echo-1"))
        assertEquals(2, fake.sent.size)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertTrue(fake.sent.last().second.contains("Corte"))
    }

    @Test fun `own message different from outbox pauses`() = runBlocking {
        assertEquals(SendResult.Sent, processor().process(batch(event("m1", "oi", time = clock - 2))))
        assertEquals("SENT", db.dao().outboxMessage("reply:m1")?.state)
        val repliesBefore = fake.sent.size

        val result = processor().process(
            batch(
                event("owner-msg", "Pode deixar que eu te atendo por aqui", own = true, time = clock - 1),
                event("m2", "1", time = clock),
            ),
        )

        assertNull(result)
        assertTrue(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("owner-msg"))
        assertEquals(repliesBefore, fake.sent.size)
    }

    @Test fun `robot echo spaces and crlf recognized`() = runBlocking {
        assertEquals(SendResult.Sent, processor().process(batch(event("m1", "oi", time = clock - 2))))
        val robotReply = fake.sent.single().second
        val echoBody = "  ${robotReply.replace("\n", "\r\n")}   \r\n"

        val result = processor().process(
            batch(
                event("echo-crlf", echoBody, own = true, time = clock - 1),
                event("m2", "1", time = clock),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("echo-crlf"))
        assertEquals(2, fake.sent.size)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
    }

    @Test fun `cancelled or pending outbox is not echo`() = runBlocking {
        assertNotEquals(-1L, db.dao().enqueue(OutboxEntity("cancelled-1", chat, "Texto cancelado", "cancelled-1", state = "CANCELLED")))
        assertNull(
            processor().process(
                batch(
                    event("own-cancelled", "Texto cancelado", own = true, time = clock - 1),
                    event("after-cancelled", "oi", time = clock),
                ),
            ),
        )
        assertTrue("Linha CANCELLED não pode contar como eco", bindings.get(chat)!!.paused)
        assertTrue(fake.sent.isEmpty())

        assertTrue(bindings.resume(chat, 0))
        assertNotEquals(-1L, db.dao().enqueue(OutboxEntity("pending-1", chat, "Texto pendente", "pending-1", state = "PENDING")))
        assertNull(
            processor().process(
                batch(
                    event("own-pending", "Texto pendente", own = true, time = clock - 1),
                    event("after-pending", "oi", time = clock),
                ),
            ),
        )
        assertTrue("Linha PENDING não pode contar como eco", bindings.get(chat)!!.paused)
        assertEquals("CANCELLED", db.dao().outboxMessage("pending-1")?.state)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `robot echo uncertain outbox does not pause`() = runBlocking {
        assertNotEquals(-1L, db.dao().enqueue(OutboxEntity("uncertain-1", chat, "Já estou te atendendo", "uncertain-1", state = "UNCERTAIN", attempts = 1)))

        val result = processor().process(
            batch(
                event("echo-uncertain", "Já estou te atendendo", own = true, time = clock - 1),
                event("m1", "oi", time = clock),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("echo-uncertain"))
        assertEquals(1, fake.sent.size)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
    }

    @Test fun `robot echo while disabled does not pause`() = runBlocking {
        assertNotEquals(-1L, db.dao().enqueue(OutboxEntity("sent-before-disable", chat, "Olá! Como posso ajudar?", "sent-before-disable", state = "SENT", attempts = 1)))

        assertNull(
            processor { false }.process(
                batch(event("disabled-echo", "Olá! Como posso ajudar?", own = true, time = clock)),
            ),
        )

        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("disabled-echo"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `robot echo ignores bold markdown`() = runBlocking {
        assertNotEquals(
            -1L,
            db.dao().enqueue(
                OutboxEntity(
                    "sent-bold",
                    chat,
                    "Antes de começarmos, qual é o seu *nome*?",
                    "sent-bold",
                    state = "SENT",
                    attempts = 1,
                ),
            ),
        )

        val result = processor().process(
            batch(
                event("echo-bold", "Antes de começarmos, qual é o seu nome?", own = true, time = clock - 1),
                event("m1", "oi", time = clock),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("echo-bold"))
        assertEquals(1, fake.sent.size)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
    }

    @Test fun `robot echo ignores emoji fe0f`() = runBlocking {
        assertNotEquals(
            -1L,
            db.dao().enqueue(
                OutboxEntity(
                    "sent-emoji",
                    chat,
                    "1\uFE0F\u20E3 Agendar",
                    "sent-emoji",
                    state = "SENT",
                    attempts = 1,
                ),
            ),
        )

        val result = processor().process(
            batch(
                event("echo-emoji", "1\u20E3 Agendar", own = true, time = clock - 1),
                event("m1", "oi", time = clock),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("echo-emoji"))
        assertEquals(1, fake.sent.size)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
    }

    @Test fun `robot echo strips format keeps zwj`() = runBlocking {
        val zwjEmoji = "\uD83D\uDC68\u200D\uD83E\uDDB1"
        val withoutZwj = "\uD83D\uDC68\uD83E\uDDB1"
        assertNotEquals(
            -1L,
            db.dao().enqueue(
                OutboxEntity(
                    "sent-format",
                    chat,
                    "  _Olá_   ~mundo~  `ok`\r\n\r\n\r\n  1\uFE0F\u20E3\t$zwjEmoji  ",
                    "sent-format",
                    state = "SENT",
                    attempts = 1,
                ),
            ),
        )

        val matched = processor().process(
            batch(
                event("echo-format", "Olá mundo ok\n\n1\u20E3 $zwjEmoji", own = true, time = clock - 2),
                event("m1", "oi", time = clock - 1),
            ),
        )
        assertEquals(SendResult.Sent, matched)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals(1, fake.sent.size)

        // U+200D (ZWJ) não é removido: texto sem ZWJ não bate como eco e pausa a conversa.
        val mismatched = processor().process(
            batch(
                event("own-no-zwj", "Olá mundo ok\n\n1\u20E3 $withoutZwj", own = true, time = clock),
            ),
        )
        assertNull(mismatched)
        assertTrue(bindings.get(chat)!!.paused)
    }

    @Test fun `owner pause records diagnostic reason`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val proc = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            assertEquals(SendResult.Sent, proc.process(batch(event("m1", "oi", time = clock - 2))))
            assertNull(
                proc.process(
                    batch(
                        event("owner-1", "Fala amigo, já te atendo", own = true, time = clock - 1),
                        event("m2", "1", time = clock),
                    ),
                ),
            )
            assertTrue(bindings.get(chat)!!.paused)
            assertEquals(
                "Você respondeu nesta conversa; o robô volta nela 1 hora depois da sua última mensagem",
                settings.lastDiagnostic,
            )
            assertFalse(settings.lastDiagnostic.contains("Cliente"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `silence diagnostic omits customer name and phone from display label`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val proc = OperationalMessageProcessor(db, fake, { false }, now = { clock }, settings = settings)
            val batchWithPii = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Maria Silva +55 11 98765-4321",
                events = listOf(event("lgpd-off-1", "oi", time = clock - 10)),
            )
            assertNull(proc.process(batchWithPii))
            assertEquals("Robô desligado; não respondeu", settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("Maria"))
            assertFalse(settings.lastDiagnostic.contains("98765"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `silence reasons recorded without noise`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            fun proc(gate: suspend () -> Boolean = { true }) =
                OperationalMessageProcessor(db, fake, gate, now = { clock }, settings = settings)

            // Relógio adiantado (acima de MAX_RETRY_DELAY_MS: sem nova tentativa, grava diagnóstico)
            assertNull(proc().process(batch(event("ahead", "oi", time = clock + 60_000L))))
            assertTrue(settings.lastDiagnostic.contains("adiantado", ignoreCase = true))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Fora da janela de 5 minutos
            assertNull(proc().process(batch(event("old", "oi", time = clock - 300_001L))))
            assertTrue(settings.lastDiagnostic.contains("5 minutos"))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Robô desligado
            assertNull(proc { false }.process(batch(event("off-1", "oi", time = clock - 10))))
            assertTrue(settings.lastDiagnostic.contains("Robô desligado"))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Conversa pausada
            assertTrue(bindings.pause(chat, now = clock))
            val pausedEvent = event("paused-1", "oi", time = clock - 5)
            assertNull(proc().process(batch(pausedEvent)))
            assertEquals(
                "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver",
                settings.lastDiagnostic,
            )

            // Evento repetido já visto não deve sobrescrever o diagnóstico (sem ruído).
            settings.diagnostic("Estado anterior")
            assertNull(proc().process(batch(pausedEvent)))
            assertEquals("Estado anterior", settings.lastDiagnostic)

            // Evento repetido já visto em conversa ativa também não grava ruído.
            assertTrue(bindings.resume(chat, 0))
            val activeEvent = event("active-1", "oi", time = clock)
            assertEquals(SendResult.Sent, proc().process(batch(activeEvent)))
            settings.diagnostic("Estado ativo")
            assertNull(proc().process(batch(activeEvent)))
            assertEquals("Estado ativo", settings.lastDiagnostic)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    // ---------- Defeito A: adiantamento pequeno do relógio ----------

    @Test fun `small future clock skew refuses batch exposes futureSkewRetryAt without diagnostic and replies after that instant`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            var prepTime = clock - 30_000L
            for ((i, text) in listOf("oi", "1", "1", "1", "1", "2").withIndex()) {
                prepTime += 1_000L
                assertEquals(
                    SendResult.Sent,
                    OperationalMessageProcessor(db, fake, { true }, now = { prepTime })
                        .process(batch(event("skew-prep-$i", text, time = prepTime))),
                )
            }
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)
            val repliesBefore = fake.sent.size
            settings.diagnostic("Nenhum evento")

            var nowMs = clock
            val confirmEvent = event("skew-confirm", "1", time = clock + 800L)
            val proc = OperationalMessageProcessor(db, fake, { true }, now = { nowMs }, settings = settings)
            assertNull(proc.process(batch(confirmEvent)))
            val expectedRetryAt = confirmEvent.timestamp + OperationalMessageProcessor.FUTURE_SKEW_BUFFER_MS
            assertEquals(expectedRetryAt, proc.futureSkewRetryAt)
            assertEquals("Adiantamento pequeno com nova tentativa não deve gravar diagnóstico", "Nenhum evento", settings.lastDiagnostic)
            assertTrue(db.dao().appointments().first().isEmpty())
            assertEquals(repliesBefore, fake.sent.size)
            assertFalse(hasInboundEvent("skew-confirm"))

            nowMs = expectedRetryAt
            assertEquals(SendResult.Sent, proc.process(batch(confirmEvent)))
            assertNull(proc.futureSkewRetryAt)
            assertEquals(1, db.dao().appointments().first().size)
            assertEquals(repliesBefore + 1, fake.sent.size)
            assertTrue(fake.sent.last().second.contains("Horário confirmado"))

            // carriedOwnEvents levemente no futuro também recusa e expõe futureSkewRetryAt até esse instante passar.
            val carriedNow = clock + 10_000L
            val carriedOwner = event("skew-carried-own", "Já respondi", own = true, time = carriedNow + 800L)
            val clientAfter = event("skew-carried-client", "menu", time = carriedNow)
            var carriedClock = carriedNow
            val carriedProc = OperationalMessageProcessor(db, fake, { true }, now = { carriedClock }, settings = settings)
            settings.diagnostic("Nenhum evento")
            assertNull(carriedProc.process(batch(clientAfter), carriedOwnEvents = listOf(carriedOwner)))
            assertEquals(carriedOwner.timestamp + OperationalMessageProcessor.FUTURE_SKEW_BUFFER_MS, carriedProc.futureSkewRetryAt)
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            assertFalse(bindings.get(chat)!!.paused)

            carriedClock = requireNotNull(carriedProc.futureSkewRetryAt)
            assertNull(carriedProc.process(batch(clientAfter), carriedOwnEvents = listOf(carriedOwner)))
            assertNull(carriedProc.futureSkewRetryAt)
            assertTrue("Após o instante do evento próprio, a fala do dono pausa normalmente", bindings.get(chat)!!.paused)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `large future skew of 60s and mixed invalid timestamp expose no retry and record diagnostic`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            // 60 s no futuro: sem nova tentativa e diagnóstico gravado.
            val proc60s = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            assertNull(proc60s.process(batch(event("skew-60s", "oi", time = clock + 60_000L))))
            assertNull(proc60s.futureSkewRetryAt)
            assertTrue(settings.lastDiagnostic.contains("adiantado", ignoreCase = true))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Fronteira exata (MAX_RETRY_DELAY_MS = 5000 ms) vs 1 ms acima.
            settings.diagnostic("Nenhum evento")
            val procExact = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            assertNull(procExact.process(batch(event("skew-5s", "oi", time = clock + OperationalEventDispatcher.MAX_RETRY_DELAY_MS))))
            assertEquals(
                clock + OperationalEventDispatcher.MAX_RETRY_DELAY_MS + OperationalMessageProcessor.FUTURE_SKEW_BUFFER_MS,
                procExact.futureSkewRetryAt,
            )
            assertEquals("Nenhum evento", settings.lastDiagnostic)

            val procOver = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            assertNull(procOver.process(batch(event("skew-over", "oi", time = clock + OperationalEventDispatcher.MAX_RETRY_DELAY_MS + 1L))))
            assertNull(procOver.futureSkewRetryAt)
            assertTrue(settings.lastDiagnostic.contains("adiantado", ignoreCase = true))

            // Adiantamento pequeno misturado com timestamp <= 0: nunca agenda retry.
            settings.diagnostic("Nenhum evento")
            val procMixed = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            assertNull(procMixed.process(batch(event("skew-zero", "oi", time = 0L), event("skew-small", "oi", time = clock + 800L))))
            assertNull(procMixed.futureSkewRetryAt)
            assertTrue(settings.lastDiagnostic.contains("adiantado", ignoreCase = true))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `finalizeOperationalAttempt schedules retry for futureSkewRetryAt until MAX_SKEW_RETRIES without counting failure`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        try {
            val skewedBatch = batch(event("fin-skew", "1", time = clock + 800L))
            val proc = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
            assertNull(proc.process(skewedBatch))
            val retryAt = requireNotNull(proc.futureSkewRetryAt)
            settings.diagnostic("Nenhum evento")

            // skewAttempt = 0 e 1 (< MAX_SKEW_RETRIES): devolve RetryDirective(futureSkew = true) sem contar falha nem gravar diagnóstico.
            assertEquals(
                RetryDirective(retryAt, futureSkew = true),
                finalizeOperationalAttempt(
                    result = null,
                    work = QueuedOperationalWork(skewedBatch, "k-skew", attempt = 0, skewAttempt = 0),
                    settings = settings,
                    canRetry = { true },
                    findPendingRetryAt = { null },
                    futureSkewRetryAt = retryAt,
                    onFutureSkewExhausted = { proc.recordFutureSkewSilence(skewedBatch) },
                ),
            )
            assertEquals(
                RetryDirective(retryAt, futureSkew = true),
                finalizeOperationalAttempt(
                    result = null,
                    work = QueuedOperationalWork(skewedBatch, "k-skew", attempt = OperationalEventDispatcher.MAX_RETRIES, skewAttempt = 1),
                    settings = settings,
                    canRetry = { true },
                    findPendingRetryAt = { null },
                    futureSkewRetryAt = retryAt,
                    onFutureSkewExhausted = { proc.recordFutureSkewSilence(skewedBatch) },
                ),
            )
            assertEquals(0, prefs.getInt("op_failures", 0))
            assertEquals("Nenhum evento", settings.lastDiagnostic)

            // canRetry = false (ex.: snapshot trocado ou robô pausado): devolve null sem contar falha nem gravar diagnóstico.
            assertNull(
                finalizeOperationalAttempt(
                    result = null,
                    work = QueuedOperationalWork(skewedBatch, "k-skew", skewAttempt = 0),
                    settings = settings,
                    canRetry = { false },
                    findPendingRetryAt = { null },
                    futureSkewRetryAt = retryAt,
                    onFutureSkewExhausted = { proc.recordFutureSkewSilence(skewedBatch) },
                ),
            )
            assertEquals(0, prefs.getInt("op_failures", 0))
            assertEquals("Nenhum evento", settings.lastDiagnostic)

            // skewAttempt == MAX_SKEW_RETRIES: devolve null, grava diagnóstico e continua sem contar falha operacional.
            assertNull(
                finalizeOperationalAttempt(
                    result = null,
                    work = QueuedOperationalWork(skewedBatch, "k-skew", skewAttempt = OperationalEventDispatcher.MAX_SKEW_RETRIES),
                    settings = settings,
                    canRetry = { true },
                    findPendingRetryAt = { null },
                    futureSkewRetryAt = retryAt,
                    onFutureSkewExhausted = { proc.recordFutureSkewSilence(skewedBatch) },
                ),
            )
            assertEquals(0, prefs.getInt("op_failures", 0))
            assertFalse(settings.paused)
            assertTrue(settings.lastDiagnostic.contains("adiantado", ignoreCase = true))
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Também funciona sem callback explícito quando finalizeOperationalAttempt é chamado diretamente.
            settings.diagnostic("Nenhum evento")
            assertNull(
                finalizeOperationalAttempt(
                    result = null,
                    work = QueuedOperationalWork(skewedBatch, "k-skew", skewAttempt = OperationalEventDispatcher.MAX_SKEW_RETRIES),
                    settings = settings,
                    canRetry = { true },
                    findPendingRetryAt = { null },
                    futureSkewRetryAt = retryAt,
                ),
            )
            assertEquals(0, prefs.getInt("op_failures", 0))
            assertTrue(settings.lastDiagnostic.contains("adiantado", ignoreCase = true))
            assertEquals(OperationalMessageProcessor.FUTURE_TIMESTAMP_SILENCE_REASON, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains(skewedBatch.displayLabel))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `finalizeOperationalAttempt omits displayLabel from diagnostic when future skew exhausts`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
            diagnostic("Nenhum evento")
        }
        try {
            val privateBatch = OperationalBatch(
                identityHash = chat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Maria Silva",
                events = listOf(event("fin-skew-lgpd", "1", time = clock + 800L)),
            )
            assertNull(
                finalizeOperationalAttempt(
                    result = null,
                    work = QueuedOperationalWork(
                        privateBatch,
                        "k-skew-lgpd",
                        skewAttempt = OperationalEventDispatcher.MAX_SKEW_RETRIES,
                    ),
                    settings = settings,
                    canRetry = { true },
                    findPendingRetryAt = { null },
                    futureSkewRetryAt = clock + 850L,
                ),
            )
            assertEquals(OperationalMessageProcessor.FUTURE_TIMESTAMP_SILENCE_REASON, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("Maria Silva"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `loop breaker and dup client record reason`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            var t = clock
            fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)
            fun send(id: String, body: String) =
                OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", listOf(OperationalEvent(id, body, t, false)))

            assertEquals(SendResult.Sent, proc().process(send("lb0", "oi")))
            t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("lb1", "invalido 1")))
            t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("lb2", "invalido 2")))
            t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("lb3", "invalido 3")))
            val loopBinding = requireNotNull(bindings.get(chat))
            assertFalse(loopBinding.paused)
            assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, loopBinding.invalidStreak)
            assertEquals(t, loopBinding.pausedAt)
            assertEquals("HUMAN", db.dao().conversation(chat)?.step)
            assertEquals(HumanWaiting.CONFIRMATION, fake.sent.last().second)
            assertEquals(
                "O cliente mandou mensagens que o robô não entendeu; a conversa precisa de você",
                settings.lastDiagnostic,
            )
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            val dupA = "wa:" + "3".repeat(64)
            val dupB = "wa:" + "4".repeat(64)
            db.dao().saveClient(ClientEntity("dup-client", "Marcos", ""))
            db.dao().saveMessagingBinding(MessagingBindingEntity(dupA, "Marcos 1", "dup-client", paused = false, lastSeenAt = t - 10))
            db.dao().saveMessagingBinding(MessagingBindingEntity(dupB, "Marcos 2", "dup-client", paused = false, lastSeenAt = t - 10))
            t += 1_000L
            assertNull(
                proc().process(
                    OperationalBatch(
                        dupA,
                        OperationalIdentitySource.SHORTCUT,
                        "Marcos 1",
                        listOf(OperationalEvent("dup-msg", "oi", t, false)),
                    ),
                ),
            )
            assertTrue(bindings.get(dupA)!!.paused)
            assertEquals(
                "Cliente ligado a mais de uma conversa; o robô pausou por segurança",
                settings.lastDiagnostic,
            )
            assertFalse(settings.lastDiagnostic.contains("Marcos"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `burst before first reply does not save service text as name and accepts real name after prompt is sent`() = runBlocking {
        val newChat = "wa:" + "6".repeat(64)
        var t = clock
        var snapshotValid = true
        fun deferDuringPacingProc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        )
        fun normalProc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun newBatch(vararg evs: OperationalEvent) =
            OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Contato Novo", evs.toList())

        // 1) "Oi" enfileira a pergunta do nome, mas durante ReplyPacing chega outro balão (snapshot muda -> Defer).
        val e1 = OperationalEvent("burst-name-1", "Oi", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(newBatch(e1)))
        assertTrue(fake.sent.isEmpty())
        assertEquals(listOf("reply:burst-name-1"), db.dao().pendingOutboxForConversation(newChat).map { it.id })

        // 2) "Corte e barba" chega ainda antes do envio da pergunta do nome -> consumido em silêncio.
        t += 500L
        val e2 = OperationalEvent("burst-name-2", "Corte e barba", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(newBatch(e1, e2)))
        assertTrue("Nada foi enviado ainda", fake.sent.isEmpty())
        val binding = requireNotNull(bindings.get(newChat))
        assertFalse(binding.paused)
        assertEquals(0, binding.invalidStreak)
        val clientId = requireNotNull(binding.clientId)
        val clientBeforeSend = requireNotNull(db.dao().client(clientId))
        assertFalse("Nome não pode ser confirmado antes do envio da pergunta", clientBeforeSend.nameConfirmed)
        assertNotEquals("Corte E Barba", clientBeforeSend.name)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        val pendingBeforeSend = db.dao().pendingOutboxForConversation(newChat)
        assertEquals(1, pendingBeforeSend.size)
        assertEquals("reply:burst-name-1", pendingBeforeSend.single().id)
        assertTrue(pendingBeforeSend.single().body.contains("nome", ignoreCase = true))
        assertEquals(1, db.dao().outboxForConversation(newChat, 10).size)
        assertTrue(hasInboundEvent("burst-name-2"))

        // 3) Quando o cliente para de digitar, a mesma pergunta do nome pendente é enviada uma única vez.
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1, e2)))
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.contains("nome", ignoreCase = true))
        assertEquals("SENT", db.dao().outboxMessage("reply:burst-name-1")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(newChat).isEmpty())

        // 4) Agora que a pergunta foi enviada, "Gabriel" é gravado como nome normalmente.
        t += 2_000L
        val e3 = OperationalEvent("burst-name-3", "Gabriel", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1, e2, e3)))
        val confirmed = requireNotNull(db.dao().client(clientId))
        assertTrue(confirmed.nameConfirmed)
        assertEquals("Gabriel", confirmed.name)
        assertEquals("SERVICE", db.dao().conversation(newChat)?.step)
        assertTrue(fake.sent.last().second.contains("Prazer, *Gabriel*!"))
    }

    @Test fun `real name after the name question was sent is kept even while invalid-name reply is still queued`() = runBlocking {
        val newChat = "wa:" + "7".repeat(64)
        var t = clock
        var snapshotValid = true
        fun deferDuringPacingProc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        )
        fun normalProc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun newBatch(vararg evs: OperationalEvent) =
            OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Contato Novo", evs.toList())

        // 1) "Oi": a pergunta do nome CHEGA ao cliente.
        val e1 = OperationalEvent("seen-name-1", "Oi", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1)))
        assertEquals("SENT", db.dao().outboxMessage("reply:seen-name-1")?.state)

        // 2) "Bom dia" não é nome: o "não entendi" fica na fila durante a espera antes de responder.
        t += 2_000L
        val e2 = OperationalEvent("seen-name-2", "Bom dia", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(newBatch(e1, e2)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:seen-name-2")?.state)

        // 3) Logo depois o cliente manda o nome de verdade: ele vale, e o "não entendi" é descartado.
        t += 500L
        val e3 = OperationalEvent("seen-name-3", "Sou o João", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1, e2, e3)))
        val clientId = requireNotNull(bindings.get(newChat)?.clientId)
        val client = requireNotNull(db.dao().client(clientId))
        assertTrue(client.nameConfirmed)
        assertEquals("João", client.name)
        assertEquals("SERVICE", db.dao().conversation(newChat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:seen-name-2")?.state)
        assertTrue(fake.sent.last().second.contains("Prazer, *João*"))
    }

    @Test fun `chatty burst after name question was sent does not trip loop breaker and keeps real name`() = runBlocking {
        val newChat = "wa:" + "8".repeat(64)
        var t = clock
        var snapshotValid = true
        fun deferDuringPacingProc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        )
        fun normalProc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun newBatch(vararg evs: OperationalEvent) =
            OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Contato Novo", evs.toList())

        val e1 = OperationalEvent("chatty-name-1", "Oi", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1)))
        assertEquals("SENT", db.dao().outboxMessage("reply:chatty-name-1")?.state)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)

        t += 2_000L
        val e2 = OperationalEvent("chatty-name-2", "Bom dia", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(newBatch(e1, e2)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:chatty-name-2")?.state)
        assertEquals(1, bindings.get(newChat)!!.invalidStreak)
        assertFalse(bindings.get(newChat)!!.paused)

        t += 500L
        val e3 = OperationalEvent("chatty-name-3", "Tudo bem?", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(newBatch(e1, e2, e3)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:chatty-name-2")?.state)
        assertNull(db.dao().outboxMessage("reply:chatty-name-3"))
        assertEquals(1, bindings.get(newChat)!!.invalidStreak)
        assertFalse(bindings.get(newChat)!!.paused)

        t += 500L
        val e4 = OperationalEvent("chatty-name-4", "Quero marcar corte", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(newBatch(e1, e2, e3, e4)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:chatty-name-2")?.state)
        assertNull(db.dao().outboxMessage("reply:chatty-name-4"))
        assertEquals(1, bindings.get(newChat)!!.invalidStreak)
        assertFalse(bindings.get(newChat)!!.paused)

        t += 500L
        val e5 = OperationalEvent("chatty-name-5", "Gabriel", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1, e2, e3, e4, e5)))
        val binding = requireNotNull(bindings.get(newChat))
        assertFalse("Rajada tagarela não pode pausar a conversa", binding.paused)
        assertEquals(0, binding.invalidStreak)
        val client = requireNotNull(db.dao().client(requireNotNull(binding.clientId)))
        assertTrue(client.nameConfirmed)
        assertEquals("Gabriel", client.name)
        assertEquals("SERVICE", db.dao().conversation(newChat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:chatty-name-2")?.state)
        assertTrue(fake.sent.last().second.contains("Prazer, *Gabriel*!"))
    }

    @Test fun `failed name question is asked again instead of taking next text as name`() = runBlocking {
        val newChat = "wa:" + "4".repeat(64)
        var t = clock
        val failingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) =
                SendResult.Failed("A ação de resposta expirou")
        }
        fun failingProc() = OperationalMessageProcessor(db, failingAdapter, { true }, now = { t })
        fun normalProc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun newBatch(vararg evs: OperationalEvent) =
            OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", evs.toList())

        val e1 = OperationalEvent("fail-name-1", "Oi", t, own = false)
        assertTrue(failingProc().process(newBatch(e1)) is SendResult.Failed)
        assertEquals("FAILED", db.dao().outboxMessage("reply:fail-name-1")?.state)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        val clientId = requireNotNull(bindings.get(newChat)?.clientId)
        assertFalse(db.dao().client(clientId)!!.nameConfirmed)
        assertTrue(fake.sent.isEmpty())

        t += 2_000L
        val e2 = OperationalEvent("fail-name-2", "Corte", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1, e2)))
        val stillUnconfirmed = requireNotNull(db.dao().client(clientId))
        assertFalse("Texto não pode virar nome se a pergunta do nome falhou", stillUnconfirmed.nameConfirmed)
        assertNotEquals("Corte", stillUnconfirmed.name)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        assertEquals(0, bindings.get(newChat)!!.invalidStreak)
        assertEquals("SENT", db.dao().outboxMessage("reply:fail-name-2")?.state)
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.contains("qual é o seu *nome*"))

        t += 2_000L
        val e3 = OperationalEvent("fail-name-3", "Gabriel", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(newBatch(e1, e2, e3)))
        val confirmed = requireNotNull(db.dao().client(clientId))
        assertTrue(confirmed.nameConfirmed)
        assertEquals("Gabriel", confirmed.name)
        assertEquals("SERVICE", db.dao().conversation(newChat)?.step)
        assertTrue(fake.sent.last().second.contains("Prazer, *Gabriel*!"))
    }

    @Test fun `five short balloons before first send keep conversation active with zero invalid streak and one pending prompt`() = runBlocking {
        // Parte A: cliente novo (ASK_NAME) manda 5 balões antes do 1º envio (em lotes sucessivos durante ReplyPacing).
        val newChat = "wa:" + "9".repeat(64)
        var t = clock
        var snapshotValid = true
        fun deferDuringPacingProc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        )
        val balloons = listOf("oi", "tudo bem?", "queria marcar", "corte", "amanhã")
        val accumulated = mutableListOf<OperationalEvent>()
        balloons.forEachIndexed { idx, body ->
            t += 200L
            accumulated += OperationalEvent("short-new-$idx", body, t, own = false)
            snapshotValid = true
            assertNull(
                deferDuringPacingProc().process(
                    OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", accumulated.toList()),
                ),
            )
        }
        assertTrue(fake.sent.isEmpty())
        val newBinding = requireNotNull(bindings.get(newChat))
        assertFalse("Rajada antes do 1º envio não pode pausar a conversa", newBinding.paused)
        assertEquals(0, newBinding.invalidStreak)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        assertFalse(db.dao().client(requireNotNull(newBinding.clientId))!!.nameConfirmed)
        val pendingNew = db.dao().pendingOutboxForConversation(newChat)
        assertEquals(1, pendingNew.size)
        assertEquals("reply:short-new-0", pendingNew.single().id)
        assertEquals(1, db.dao().outboxForConversation(newChat, 10).size)

        // Parte B: cliente já cadastrado (MAIN) manda 5 balões curtos no mesmo lote antes do 1º envio.
        val linkedEvents = balloons.mapIndexed { idx, body ->
            t += 200L
            OperationalEvent("short-linked-$idx", body, t, own = false)
        }
        snapshotValid = true
        assertNull(
            deferDuringPacingProc().process(
                OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", linkedEvents),
            ),
        )
        assertTrue(fake.sent.isEmpty())
        val linkedBinding = requireNotNull(bindings.get(chat))
        assertFalse("Rajada antes do 1º envio em MAIN não pode pausar a conversa", linkedBinding.paused)
        assertEquals(0, linkedBinding.invalidStreak)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("MAIN", db.menus().get(chat)?.kind)
        val pendingLinked = db.dao().pendingOutboxForConversation(chat)
        assertEquals(1, pendingLinked.size)
        assertEquals("reply:short-linked-0", pendingLinked.single().id)
        assertEquals(1, db.dao().outboxForConversation(chat, 10).size)
    }

    @Test fun `repeated invalid replies after prompt is sent still trigger loop breaker`() = runBlocking {
        val newChat = "wa:" + "0".repeat(64)
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun send(id: String, body: String) =
            OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Novo Cliente", listOf(OperationalEvent(id, body, t, own = false)))

        // 1) Primeira pergunta é efetivamente enviada (SENT).
        assertEquals(SendResult.Sent, proc().process(send("ctrl-ask", "Oi")))
        assertEquals("SENT", db.dao().outboxMessage("reply:ctrl-ask")?.state)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        assertEquals(0, bindings.get(newChat)!!.invalidStreak)

        // 2) Depois que o cliente recebeu a pergunta, 3 respostas inválidas seguidas acionam o loop breaker.
        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("ctrl-inv-1", "12345")))
        assertEquals(1, bindings.get(newChat)!!.invalidStreak)
        assertFalse(bindings.get(newChat)!!.paused)

        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("ctrl-inv-2", "???")))
        assertEquals(2, bindings.get(newChat)!!.invalidStreak)
        assertFalse(bindings.get(newChat)!!.paused)

        val sentBeforeLimit = fake.sent.size
        t += 1_000L; assertEquals(SendResult.Sent, proc().process(send("ctrl-inv-3", "99999")))
        val waitBinding = requireNotNull(bindings.get(newChat))
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, waitBinding.invalidStreak)
        assertFalse("Na 3ª não entendida a trava é o passo HUMAN, não paused=true", waitBinding.paused)
        assertEquals(t, waitBinding.pausedAt)
        assertEquals("HUMAN", db.dao().conversation(newChat)?.step)
        assertEquals(sentBeforeLimit + 1, fake.sent.size)
        assertEquals(HumanWaiting.CONFIRMATION, fake.sent.last().second)
        assertTrue(db.dao().pendingOutboxForConversation(newChat).isEmpty())
    }

    @Test fun `global commands like atendente and agendamentos still take effect while prompt is pending`() = runBlocking {
        // 1) Em ASK_NAME com pergunta do nome PENDING, "atendente" não é engolido e entrega para humano.
        val newChat = "wa:" + "f".repeat(64)
        var t = clock
        var snapshotValid = true
        fun deferDuringPacingProc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        )
        fun normalProc() = OperationalMessageProcessor(db, fake, { true }, now = { t })

        val askEvent = OperationalEvent("cmd-ask", "Oi", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", listOf(askEvent))))
        assertEquals("PENDING", db.dao().outboxMessage("reply:cmd-ask")?.state)

        t += 500L
        val humanEvent = OperationalEvent("cmd-human", "atendente", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", listOf(askEvent, humanEvent))))
        assertEquals("HUMAN", db.dao().conversation(newChat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:cmd-ask")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(newChat).isEmpty())
        // A pergunta pendente morre, e só o aviso do pedido de barbeiro sai.
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.startsWith("Certo! Já avisei a equipe do salão."))

        // 2) Em MAIN com menu PENDING, "agendamentos" (entrada de cancelamento/remarcação) não é engolido.
        val bookingStart = Instant.parse("2026-09-16T14:00:00Z").toEpochMilli()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("bk-cmd", "client", "barber", "cut", bookingStart, bookingStart + 1_800_000L, "CONFIRMED")))
        t += 500L
        val hiEvent = OperationalEvent("cmd-main-hi", "oi", t, own = false)
        snapshotValid = true
        assertNull(deferDuringPacingProc().process(batch(hiEvent)))
        assertEquals("PENDING", db.dao().outboxMessage("reply:cmd-main-hi")?.state)

        t += 500L
        val apptsEvent = OperationalEvent("cmd-appts", "agendamentos", t, own = false)
        assertEquals(SendResult.Sent, normalProc().process(batch(hiEvent, apptsEvent)))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:cmd-main-hi")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:cmd-appts")?.state)
        assertEquals("APPOINTMENTS", db.menus().get(chat)?.kind)
        assertTrue(fake.sent.last().second.contains("11:00"))
    }

    @Test fun `media and deleted inbound events are ignored without setting name or pausing while the owner's real attachment still pauses`() = runBlocking {
        // 1) Foto em ASK_NAME não vira nome, não conta streak e fica marcada como vista.
        val newChat = "wa:" + "e".repeat(64)
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        fun sendTo(target: String, label: String, vararg evs: OperationalEvent) =
            OperationalBatch(target, OperationalIdentitySource.SHORTCUT, label, evs.toList())

        assertEquals(SendResult.Sent, proc().process(sendTo(newChat, "Visitante", OperationalEvent("ask-hi", "Oi", t, own = false))))
        val newClientId = requireNotNull(bindings.get(newChat)?.clientId)
        val repliesAfterAsk = fake.sent.size

        t += 1_000L
        assertNull(
            proc().process(
                sendTo(newChat, "Visitante", OperationalEvent("media-photo-ask", "📷 Foto", t, own = false, media = true)),
            ),
        )
        assertEquals(repliesAfterAsk, fake.sent.size)
        val stillProvisional = requireNotNull(db.dao().client(newClientId))
        assertFalse("Foto não pode confirmar nome do cliente", stillProvisional.nameConfirmed)
        assertNotEquals("Foto", stillProvisional.name)
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        assertEquals(0, bindings.get(newChat)!!.invalidStreak)
        assertTrue("Mídia ignorada precisa ficar registrada em inbound_events", hasInboundEvent("media-photo-ask"))

        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(sendTo(newChat, "Visitante", OperationalEvent("ask-name", "Lucas", t, own = false))))
        val confirmed = requireNotNull(db.dao().client(newClientId))
        assertTrue(confirmed.nameConfirmed)
        assertEquals("Lucas", confirmed.name)
        assertTrue(fake.sent.last().second.contains("Prazer, *Lucas*!"))

        // 2) 3 fotos seguidas e mensagens apagadas em SERVICE não pausam a conversa nem geram resposta.
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(sendTo(chat, "Cliente", OperationalEvent("svc-hi", "oi", t, own = false))))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        val repliesBeforeMedia = fake.sent.size

        for (i in 1..3) {
            t += 1_000L
            assertNull(
                proc().process(
                    sendTo(chat, "Cliente", OperationalEvent("svc-photo-$i", "📷 Foto", t, own = false, media = true)),
                ),
            )
            assertTrue(hasInboundEvent("svc-photo-$i"))
        }
        t += 1_000L
        assertNull(
            proc().process(
                sendTo(chat, "Cliente", OperationalEvent("svc-del-1", "🚫 Mensagem apagada", t, own = false, media = true)),
            ),
        )
        t += 1_000L
        assertNull(
            proc().process(
                sendTo(chat, "Cliente", OperationalEvent("svc-del-2", "Esta mensagem foi apagada", t, own = false, media = true)),
            ),
        )
        assertEquals(repliesBeforeMedia, fake.sent.size)
        assertFalse("3 fotos em SERVICE não podem pausar pelo corta-loop", bindings.get(chat)!!.paused)
        assertEquals(0, bindings.get(chat)!!.invalidStreak)
        assertTrue(hasInboundEvent("svc-del-1"))
        assertTrue(hasInboundEvent("svc-del-2"))

        // Texto normal depois das fotos continua funcionando normalmente.
        t += 1_000L
        assertEquals(SendResult.Sent, proc().process(sendTo(chat, "Cliente", OperationalEvent("svc-choose", "1", t, own = false))))
        assertEquals(repliesBeforeMedia + 1, fake.sent.size)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)

        // 3) ANEXO REAL do dono (own=true, media=true, mediaFromBodyOnly=false: a notificação traz mime/uri) continua pausando
        // a conversa como atendimento do barbeiro. Marcador só no texto, sem anexo, é outra regra (OwnMarkerEchoTest).
        t += 1_000L
        assertNull(
            proc().process(
                sendTo(
                    chat, "Cliente",
                    OperationalEvent("own-photo", "📷 Foto", t, own = true, media = true, mediaFromBodyOnly = false),
                ),
            ),
        )
        assertTrue("Anexo real enviado pelo barbeiro deve pausar a conversa", bindings.get(chat)!!.paused)
    }

    @Test fun `edited message at same timestamp is ignored without confirming while distinct same second message still replies`() = runBlocking {
        // 1) Em TIME, cliente escolhe "2" (avança para REVIEW) no timestamp T; ao editar para "1" no mesmo T, NÃO confirma.
        advanceSteps("edit-setup-", listOf("oi", "1", "1", "1", "1"))
        assertEquals("TIME", db.dao().conversation(chat)?.step)

        val editTs = clock - 5L
        val originalChoice = OperationalEvent("edit-orig", "2", editTs, own = false)
        assertEquals(SendResult.Sent, processor().process(batch(originalChoice)))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals(editTs, bindings.get(chat)!!.lastProcessedAt)
        assertTrue(db.dao().appointments().first().isEmpty())
        val reviewReply = fake.sent.last().second
        val repliesBeforeEdit = fake.sent.size

        // Edição in-place: ev1(T, "2") é substituído por ev1'(T, "1") no lote.
        val editedToConfirm = OperationalEvent("edit-replaced", "1", editTs, own = false)
        assertNull(processor().process(batch(editedToConfirm)))
        assertTrue("Mensagem editada no mesmo segundo não pode confirmar agendamento", db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals(repliesBeforeEdit, fake.sent.size)
        assertTrue("Mensagem editada ignorada precisa ficar registrada como vista", hasInboundEvent("edit-replaced"))

        // Mesmo com um eco own=true no mesmo timestamp T, não há evento recebido (!own) já visto em T no lote.
        val editedWithOwn = OperationalEvent("edit-replaced-own", "1", editTs, own = false)
        assertNull(
            processor().process(
                batch(
                    OperationalEvent("edit-own-echo", reviewReply, editTs, own = true),
                    editedWithOwn,
                ),
            ),
        )
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertTrue(hasInboundEvent("edit-replaced-own"))

        // 2) Mensagens distintas coexistindo no mesmo segundo: [ev1(T)] -> [ev1(T), ev2(T)] continua respondendo ev2.
        val sameSecChat = "wa:" + "d".repeat(64)
        db.dao().saveClient(ClientEntity("client-same-sec", "Pedro", ""))
        bindings.observe(sameSecChat, "Pedro", clock)
        assertTrue(bindings.link(sameSecChat, "client-same-sec"))
        assertTrue(bindings.resume(sameSecChat, 0))

        val sameTs = clock
        val ev1 = OperationalEvent("same-sec-1", "oi", sameTs, own = false)
        val ev2 = OperationalEvent("same-sec-2", "1", sameTs, own = false)
        fun sameSecBatch(vararg evs: OperationalEvent) =
            OperationalBatch(sameSecChat, OperationalIdentitySource.SHORTCUT, "Pedro", evs.toList())

        assertEquals(SendResult.Sent, processor().process(sameSecBatch(ev1)))
        assertEquals(sameTs, bindings.get(sameSecChat)!!.lastProcessedAt)
        val repliesAfterEv1 = fake.sent.size

        assertEquals(SendResult.Sent, processor().process(sameSecBatch(ev1, ev2)))
        assertEquals("Segunda mensagem no mesmo segundo ao lado de ev1 visto deve ser respondida", repliesAfterEv1 + 1, fake.sent.size)
        assertEquals("SERVICES", db.menus().get(sameSecChat)?.kind)
        assertTrue(fake.sent.last().second.contains("Corte"))
    }

    @Test fun `old own event before resume does not repause conversation when robot is globally disabled`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val ownAt1000 = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli() // 10:00 America/Sao_Paulo
            val resumedAt1001 = Instant.parse("2026-09-16T13:01:00Z").toEpochMilli() // 10:01 America/Sao_Paulo
            val clientAt1002 = Instant.parse("2026-09-16T13:02:00Z").toEpochMilli() // 10:02 America/Sao_Paulo

            assertTrue(bindings.pause(chat, now = clock))
            assertTrue(bindings.resume(chat, resumedAt1001))
            assertFalse(bindings.get(chat)!!.paused)
            assertEquals(resumedAt1001, bindings.get(chat)!!.automationSince)

            val disabledProcessor = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { false },
                now = { clientAt1002 },
                settings = settings,
            )
            val result = disabledProcessor.process(
                batch(
                    event("own-1000", "Já te respondi por aqui", own = true, time = ownAt1000),
                    event("client-1002", "oi", own = false, time = clientAt1002),
                ),
            )

            assertNull(result)
            assertFalse(
                "Mensagem própria anterior ao resume com robô global desligado não pode re-pausar a conversa",
                bindings.get(chat)!!.paused,
            )
            assertTrue("Mensagem própria antiga continua registrada em inbound_events", hasInboundEvent("own-1000"))
            assertTrue(hasInboundEvent("client-1002"))
            assertTrue(fake.sent.isEmpty())
            assertEquals("Robô desligado; não respondeu", settings.lastDiagnostic)

            // Ao religar o robô global, a conversa segue ativa e responde à próxima mensagem do cliente.
            val clientAt1003 = clientAt1002 + 60_000L
            val enabledProcessor = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clientAt1003 },
                settings = settings,
            )
            assertEquals(
                SendResult.Sent,
                enabledProcessor.process(batch(event("client-1003", "oi", own = false, time = clientAt1003))),
            )
            assertFalse(bindings.get(chat)!!.paused)
            assertEquals(1, fake.sent.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `notification update without new text during backoff resets confirmation backoff and sends`() = runBlocking {
        advanceSteps("e1-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        val unavailable = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação indisponível")
        }
        val t1 = clock
        val evConfirm = event("e1-confirm", "1", time = t1)
        assertTrue(OperationalMessageProcessor(db, unavailable, { true }, now = { t1 }).process(batch(evConfirm)) is SendResult.Unavailable)
        val afterFirst = requireNotNull(db.dao().outboxMessage("reply:e1-confirm"))
        assertEquals("PENDING", afterFirst.state)
        assertEquals(1, afterFirst.attempts)
        assertEquals(t1 + 1_000L, afterFirst.nextAttemptAt)
        assertEquals(1, db.dao().appointments().first().size)

        // Parte A: atualização com mídia nova (sem texto elegível) durante o backoff zera o backoff e envia a confirmação.
        val t2 = t1 + 200L
        val evMedia = OperationalEvent("e1-photo", "📷 Foto", t2, own = false, media = true)
        val repliesBefore = fake.sent.size
        assertEquals(
            SendResult.Sent,
            OperationalMessageProcessor(db, fake, { true }, now = { t2 }).process(batch(evConfirm, evMedia)),
        )
        assertEquals("SENT", db.dao().outboxMessage("reply:e1-confirm")?.state)
        assertEquals(repliesBefore + 1, fake.sent.size)
        assertTrue(fake.sent.last().second.contains("Horário confirmado"))

        // Parte B: notificação re-postada sem eventos novos vindo do enqueue (resetBackoffOnEmpty = true) também zera o backoff.
        val chat2 = "wa:" + "e".repeat(64)
        db.dao().saveClient(ClientEntity("client2", "Cliente 2", ""))
        bindings.observe(chat2, "Cliente 2", clock - 30)
        assertTrue(bindings.link(chat2, "client2"))
        assertTrue(bindings.resume(chat2, 0))
        fun batch2(vararg evs: OperationalEvent) =
            OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Cliente 2", evs.toList())
        advanceSteps("e1-setup2-", listOf("oi", "1", "1", "1", "1", "1")) { batch2(it) }
        assertEquals("REVIEW", db.dao().conversation(chat2)?.step)

        val evConfirm2 = event("e1-confirm-2", "1", time = t1)
        assertTrue(OperationalMessageProcessor(db, unavailable, { true }, now = { t1 }).process(batch2(evConfirm2)) is SendResult.Unavailable)
        assertEquals(t1 + 1_000L, db.dao().outboxMessage("reply:e1-confirm-2")?.nextAttemptAt)

        val repliesBefore2 = fake.sent.size
        assertEquals(
            SendResult.Sent,
            OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { t2 },
                resetBackoffOnEmpty = true,
            ).process(batch2(evConfirm2)),
        )
        assertEquals("SENT", db.dao().outboxMessage("reply:e1-confirm-2")?.state)
        assertEquals(repliesBefore2 + 1, fake.sent.size)
        assertTrue(fake.sent.last().second.contains("Horário confirmado"))
    }

    @Test fun `snapshot change between claim and send unclaims confirmation to pending so next batch sends it`() = runBlocking {
        advanceSteps("e3-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        val repliesBefore = fake.sent.size
        val evConfirm = event("e3-confirm", "1", time = clock - 1)
        // Simula a notificação mudando exatamente depois do claimOutbox (quando a linha vira UNCERTAIN).
        val racingProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            snapshotCurrent = { db.dao().outboxMessage("reply:e3-confirm")?.state != "UNCERTAIN" },
        )
        assertNull(racingProcessor.process(batch(evConfirm)))
        assertEquals(repliesBefore, fake.sent.size)
        val afterUnclaim = requireNotNull(db.dao().outboxMessage("reply:e3-confirm"))
        assertEquals("PENDING", afterUnclaim.state)
        assertEquals(0, afterUnclaim.attempts)

        val evThanks = event("e3-thanks", "obrigado", time = clock)
        assertEquals(SendResult.Sent, processor().process(batch(evConfirm, evThanks)))
        assertEquals("SENT", db.dao().outboxMessage("reply:e3-confirm")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:e3-thanks")?.state)
        val sent = fake.sent.drop(repliesBefore)
        assertEquals(2, sent.size)
        assertTrue(sent.first().second.contains("Horário confirmado"))
    }

    @Test fun `terminal confirmation failure cancels trailing batch reply records failure and schedules no retry`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        try {
            advanceSteps("e4-setup-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            val t1 = clock - 1L
            val t2 = clock
            val combined = batch(event("e4-confirm", "1", time = t1), event("e4-extra", "obrigado", time = t2))
            val unavailable = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Unavailable("Sem ação de resposta compatível")
            }
            fun procAt(at: Long) = OperationalMessageProcessor(
                db = db,
                adapter = unavailable,
                enabled = { true },
                now = { at },
                settings = settings,
            )

            val r1 = procAt(t2).process(combined)
            assertTrue(r1 is SendResult.Unavailable)
            assertEquals("PENDING", db.dao().outboxMessage("reply:e4-confirm")?.state)
            assertEquals(1, db.dao().outboxMessage("reply:e4-confirm")?.attempts)
            assertEquals("PENDING", db.dao().outboxMessage("reply:e4-extra")?.state)
            assertEquals(0, db.dao().outboxMessage("reply:e4-extra")?.attempts)
            val retry1 = finalizeOperationalAttempt(
                result = r1,
                work = QueuedOperationalWork(combined, "key-e4", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { findOperationalPendingRetryAt(db, combined) },
            )
            assertEquals(RetryDirective(t2 + 1_000L), retry1)
            assertEquals(0, prefs.getInt("op_failures", 0))

            val r2 = procAt(t2 + 1_000L).process(combined)
            assertTrue(r2 is SendResult.Unavailable)
            assertEquals(2, db.dao().outboxMessage("reply:e4-confirm")?.attempts)
            val retry2 = finalizeOperationalAttempt(
                result = r2,
                work = QueuedOperationalWork(combined, "key-e4", attempt = 1),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { findOperationalPendingRetryAt(db, combined) },
            )
            assertEquals(RetryDirective(t2 + 6_000L), retry2)
            assertEquals(0, prefs.getInt("op_failures", 0))

            // 3ª falha da confirmação (mesmo com work.attempt == 0): terminal -> cancela reply:e4-extra, registra falha e não agenda retry.
            val r3 = procAt(t2 + 6_000L).process(combined)
            assertTrue(r3 is SendResult.Unavailable)
            assertEquals("FAILED", db.dao().outboxMessage("reply:e4-confirm")?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:e4-extra")?.state)
            assertNull(findOperationalPendingRetryAt(db, combined))
            val retry3 = finalizeOperationalAttempt(
                result = r3,
                work = QueuedOperationalWork(combined, "key-e4", attempt = 0),
                settings = settings,
                canRetry = { true },
                findPendingRetryAt = { findOperationalPendingRetryAt(db, combined) },
            )
            assertNull(retry3)
            assertEquals(1, prefs.getInt("op_failures", 0))
            assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())

            val repliesBefore = fake.sent.size
            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { t2 + 7_000L }, settings = settings)
                    .process(combined),
            )
            assertEquals(repliesBefore, fake.sent.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `dismissed notification during pacing after confirmation records barber warning while new balloon does not`() = runBlocking {
        val settings = MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            advanceSteps("e2-setup-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            // Parte A: notificação sumiu durante a espera humana -> registra o aviso com o nome salvo do cliente.
            var snapshotValid = true
            var dismissed = false
            val repliesBefore = fake.sent.size
            val dismissedProc = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
                settings = settings,
                replyPacing = ReplyPacing {
                    snapshotValid = false
                    dismissed = true
                },
                snapshotCurrent = { snapshotValid },
                notificationDismissed = { dismissed },
            )
            assertNull(dismissedProc.process(batch(event("e2-confirm", "1", time = clock))))
            assertEquals(1, db.dao().appointments().first().size)
            assertEquals(repliesBefore, fake.sent.size)
            val expectedWarningE2 =
                "A resposta para Cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarningE2, clock)),
                settings.dismissedConfirmationWarnings,
            )
            assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Parte B: notificação mudou por balão novo (não sumiu) -> NÃO registra o aviso.
            val chatB = "wa:" + "b".repeat(64)
            db.dao().saveClient(ClientEntity("clientB", "Lucas", ""))
            bindings.observe(chatB, "Lucas", clock - 30)
            assertTrue(bindings.link(chatB, "clientB"))
            assertTrue(bindings.resume(chatB, 0))
            fun batchB(vararg evs: OperationalEvent) =
                OperationalBatch(chatB, OperationalIdentitySource.SHORTCUT, "Lucas", evs.toList())
            advanceSteps("e2-setupB-", listOf("oi", "1", "1", "1", "1", "1")) { batchB(it) }
            assertEquals("REVIEW", db.dao().conversation(chatB)?.step)

            settings.diagnostic("Nenhum evento")
            var snapshotValidB = true
            val newBalloonProc = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
                settings = settings,
                replyPacing = ReplyPacing { snapshotValidB = false },
                snapshotCurrent = { snapshotValidB },
                notificationDismissed = { false },
            )
            assertNull(newBalloonProc.process(batchB(event("e2-confirm-b", "1", time = clock))))
            assertEquals("PENDING", db.dao().outboxMessage("reply:e2-confirm-b")?.state)
            assertEquals("Nenhum evento", settings.lastDiagnostic)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test
    @Config(sdk = [26])
    fun `android 8 does not create client session or outbox and records silence reason`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val newChat = "wa:" + "6".repeat(64)
            val clientsBefore = db.dao().clients().first().size
            val incoming = OperationalBatch(
                newChat,
                OperationalIdentitySource.SHORTCUT,
                "Visitante",
                listOf(event("api26-hi", "oi")),
            )

            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)
                    .process(incoming),
            )
            assertNull(bindings.get(newChat))
            assertEquals(clientsBefore, db.dao().clients().first().size)
            assertNull(db.dao().conversation(newChat))
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertTrue(fake.sent.isEmpty())
            assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, settings.lastDiagnostic)

            // API 27 (Android 8.1) também recusa sem criar dados.
            settings.diagnostic("Nenhum evento")
            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings, sdkInt = 27)
                    .process(incoming),
            )
            assertNull(bindings.get(newChat))
            assertEquals(clientsBefore, db.dao().clients().first().size)
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, settings.lastDiagnostic)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `three-failure pause diagnostic survives later paused message and dismissed confirmation survives other client sent`() = runBlocking {
        val settings = MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            // Parte 1 (N2a): 3 falhas pausam e próxima mensagem recebida com robô pausado não sobrescreve a causa.
            repeat(3) { settings.recordOperationalResult(SendResult.Failed("erro-$it")) }
            assertTrue(settings.paused)
            assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

            val pausedProc = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { !settings.paused },
                now = { clock },
                settings = settings,
            )
            assertNull(pausedProc.process(batch(event("n2a-while-paused", "oi", time = clock))))
            assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, settings.lastDiagnostic)

            // Religar limpa a trava e permite novos diagnósticos.
            settings.paused = false
            settings.diagnostic("Robô retomado.")
            assertEquals("Robô retomado.", settings.lastDiagnostic)

            // Parte 2 (N2b): aviso de confirmação gravada mas não enviada sobrevive ao próximo Sent de outro cliente.
            advanceSteps("n2b-setup-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            var snapshotValid = true
            var dismissed = false
            val dismissedProc = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
                settings = settings,
                replyPacing = ReplyPacing {
                    snapshotValid = false
                    dismissed = true
                },
                snapshotCurrent = { snapshotValid },
                notificationDismissed = { dismissed },
            )
            assertNull(dismissedProc.process(batch(event("n2b-confirm", "1", time = clock))))
            val expectedWarning =
                "A resposta para Cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarning, clock)),
                settings.dismissedConfirmationWarnings,
            )

            // Outro cliente escreve e recebe Sent -> sobrescreve lastDiagnostic, mas preserva dismissedConfirmationWarnings.
            val otherChat = "wa:" + "c".repeat(64)
            db.dao().saveClient(ClientEntity("other-n2b", "Lucas", ""))
            bindings.observe(otherChat, "Lucas", clock - 30)
            assertTrue(bindings.link(otherChat, "other-n2b"))
            assertTrue(bindings.resume(otherChat, 0))
            val otherResult = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock + 1_000L },
                settings = settings,
            ).process(
                OperationalBatch(
                    otherChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Lucas",
                    listOf(event("n2b-other-hi", "oi", time = clock + 1_000L)),
                ),
            )
            assertEquals(SendResult.Sent, otherResult)
            settings.recordOperationalResult(requireNotNull(otherResult))

            assertEquals("Resposta encaminhada à ação Android; entrega não confirmada.", settings.lastDiagnostic)
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarning, clock)),
                settings.dismissedConfirmationWarnings,
            )
            assertEquals(1, settings.clearDismissedConfirmationWarnings())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `echo of confirmation cancelled during send race does not pause while barber message still pauses`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            advanceSteps("race-setup-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            var sentConfirmationBody = ""
            val racingAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    sentConfirmationBody = body
                    val booking = db.dao().appointments().first().single()
                    assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:race-confirm")?.state)
                    assertTrue(BookingStore(db).cancel(booking.id))
                    assertEquals("CANCELLED", db.dao().outboxMessage("reply:race-confirm")?.state)
                    return SendResult.Sent
                }
            }

            val dispatchResult = OperationalMessageProcessor(
                db = db,
                adapter = racingAdapter,
                enabled = { true },
                now = { clock - 3 },
                settings = settings,
            ).process(batch(event("race-confirm", "1", time = clock - 3)))

            assertEquals(SendResult.Sent, dispatchResult)
            assertTrue(sentConfirmationBody.isNotBlank())
            val outboxRow = requireNotNull(db.dao().outboxMessage("reply:race-confirm"))
            assertEquals("CANCELLED", outboxRow.state)
            assertEquals(1, outboxRow.attempts)
            assertTrue(outboxRow.deduplicationKey.startsWith("confirm:"))

            // O eco do próprio envio volta na notificação -> reconhecido como eco do robô e NÃO pausa a conversa.
            val repliesBeforeEcho = fake.sent.size
            val afterEcho = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock - 1 },
                settings = settings,
            ).process(
                batch(
                    event("race-echo", sentConfirmationBody, own = true, time = clock - 2),
                    event("race-client-after", "oi", time = clock - 1),
                ),
            )

            assertEquals(SendResult.Sent, afterEcho)
            assertFalse("Eco de confirmação cancelada durante o envio não pode pausar a conversa", bindings.get(chat)!!.paused)
            assertTrue(hasInboundEvent("race-echo"))
            assertEquals(repliesBeforeEcho + 1, fake.sent.size)

            // Controle: mensagem diferente enviada pelo barbeiro continua pausando a conversa.
            val repliesBeforeBarber = fake.sent.size
            val afterBarber = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
                settings = settings,
            ).process(
                batch(
                    event("race-barber-msg", "Oi, precisei cancelar seu horário", own = true, time = clock),
                    event("race-client-ignored", "tudo bem?", time = clock),
                ),
            )

            assertNull(afterBarber)
            assertTrue("Mensagem diferente do barbeiro deve continuar pausando a conversa", bindings.get(chat)!!.paused)
            assertEquals(repliesBeforeBarber, fake.sent.size)
            assertEquals(
                "Você respondeu nesta conversa; o robô volta nela 1 hora depois da sua última mensagem",
                settings.lastDiagnostic,
            )
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `cancelled confirmation without send attempt or from another chat is not robot echo`() = runBlocking {
        assertNotEquals(
            -1L,
            db.dao().enqueue(
                OutboxEntity(
                    id = "never-sent-confirm",
                    conversationId = chat,
                    body = "✅ Horário confirmado",
                    deduplicationKey = "confirm:never-sent|a:a1",
                    state = "CANCELLED",
                    attempts = 0,
                ),
            ),
        )
        assertNull(
            processor().process(
                batch(
                    event("own-never-sent", "✅ Horário confirmado", own = true, time = clock - 1),
                    event("after-never-sent", "oi", time = clock),
                ),
            ),
        )
        assertTrue("Confirmação cancelada antes de qualquer tentativa de envio não conta como eco", bindings.get(chat)!!.paused)
        assertTrue(fake.sent.isEmpty())

        assertTrue(bindings.resume(chat, 0))
        val otherChat = "wa:" + "b".repeat(64)
        assertNotEquals(
            -1L,
            db.dao().enqueue(
                OutboxEntity(
                    id = "other-chat-confirm",
                    conversationId = otherChat,
                    body = "✅ Horário em outra conversa",
                    deduplicationKey = "confirm:other|a:a2",
                    state = "CANCELLED",
                    attempts = 1,
                ),
            ),
        )
        assertNull(
            processor().process(
                batch(
                    event("own-other-chat", "✅ Horário em outra conversa", own = true, time = clock - 1),
                    event("after-other-chat", "oi", time = clock),
                ),
            ),
        )
        assertTrue("Confirmação cancelada de outra conversa não pode contar como eco", bindings.get(chat)!!.paused)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `100 media-only contacts do not consume unknown binding cap and owner speech in unseen chat still pauses`() = runBlocking {
        repeat(100) { n ->
            val mediaChat = "wa:" + (n + 1).toString(16).padStart(64, '0')
            val mediaBatch = OperationalBatch(
                identityHash = mediaChat,
                identitySource = OperationalIdentitySource.SHORTCUT,
                displayLabel = "Mídia $n",
                events = listOf(
                    OperationalEvent("n6-media-$n", "📷 Foto", clock, own = false, media = true, mediaFromBodyOnly = true),
                ),
            )
            assertNull(processor().process(mediaBatch))
            assertNull("Contato novo que só mandou mídia não pode ocupar vínculo desconhecido", bindings.get(mediaChat))
        }
        assertEquals(0, db.dao().unknownBindingCount())

        // 101º contato novo manda texto e precisa ser atendido normalmente.
        val freshTextChat = "wa:" + "9".repeat(64)
        val textBatch = OperationalBatch(
            identityHash = freshTextChat,
            identitySource = OperationalIdentitySource.SHORTCUT,
            displayLabel = "Cliente Novo",
            events = listOf(event("n6-text-101", "Oi", time = clock)),
        )
        assertEquals(SendResult.Sent, processor().process(textBatch))
        assertNotNull(bindings.get(freshTextChat)?.clientId)

        // Fala do dono em conversa que ainda não existe precisa criar vínculo já pausado e calar o robô.
        val ownerFirstChat = "wa:" + "8".repeat(64)
        val ownerBatch = OperationalBatch(
            identityHash = ownerFirstChat,
            identitySource = OperationalIdentitySource.SHORTCUT,
            displayLabel = "Contato Manual",
            events = listOf(event("n6-own-first", "Fala amigo, já te atendo", own = true, time = clock - 1_000L)),
        )
        assertNull(processor().process(ownerBatch))
        val pausedBinding = requireNotNull(bindings.get(ownerFirstChat))
        assertTrue("Fala do dono em conversa nova precisa pausar", pausedBinding.paused)

        val repliesBefore = fake.sent.size
        assertNull(
            processor().process(
                OperationalBatch(
                    identityHash = ownerFirstChat,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Contato Manual",
                    events = listOf(event("n6-after-own", "Oi", own = false, time = clock)),
                ),
            ),
        )
        assertEquals(repliesBefore, fake.sent.size)

        // Conversa já existente continua atualizando nome e lastSeenAt ao receber só mídia.
        val later = clock + 5_000L
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { later }).process(
                OperationalBatch(
                    identityHash = chat,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente Renomeado",
                    events = listOf(
                        OperationalEvent("n6-existing-media", "📷 Foto", later, own = false, media = true, mediaFromBodyOnly = true),
                    ),
                ),
            ),
        )
        assertEquals("Cliente Renomeado", bindings.get(chat)!!.displayLabel)
        assertEquals(later, bindings.get(chat)!!.lastSeenAt)
    }

    @Test fun `failed confirmation records unsent barber warning once while uncertain confirmation relies on uncertain outbox alert`() = runBlocking {
        var procClock = clock
        val settings = MessagingSettings(context, now = { procClock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            // Parte A: confirmação falha imediatamente com SendResult.Failed -> grava aviso ao barbeiro 1 vez e cancela secundária.
            advanceSteps("n5-a-setup-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            val failingAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Failed("A ação de resposta expirou")
            }
            val failedBatch = batch(
                event("n5-fail-confirm", "1", time = clock - 1),
                event("n5-fail-extra", "obrigado", time = clock),
            )
            val failedResult = OperationalMessageProcessor(db, failingAdapter, { true }, now = { clock }, settings = settings)
                .process(failedBatch)
            assertTrue(failedResult is SendResult.Failed)
            assertEquals(1, db.dao().appointments().first().size)
            assertEquals("FAILED", db.dao().outboxMessage("reply:n5-fail-confirm")?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:n5-fail-extra")?.state)
            val expectedWarningA =
                "A resposta para Cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarningA, clock)),
                settings.dismissedConfirmationWarnings,
            )
            assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("Cliente"))

            // Reprocessar o mesmo lote não gera segundo aviso.
            assertNull(
                OperationalMessageProcessor(db, fake, { true }, now = { clock + 1_000L }, settings = settings)
                    .process(failedBatch),
            )
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarningA, clock)),
                settings.dismissedConfirmationWarnings,
            )

            // Parte B: confirmação esgotando 3 tentativas Unavailable -> só avisa na 3ª (quando vira FAILED).
            settings.clearDismissedConfirmationWarnings()
            val chatB = "wa:" + "b".repeat(64)
            db.dao().saveClient(ClientEntity("client-n5-b", "Lucas", ""))
            bindings.observe(chatB, "Lucas", clock - 30)
            assertTrue(bindings.link(chatB, "client-n5-b"))
            assertTrue(bindings.resume(chatB, 0))
            fun batchB(vararg evs: OperationalEvent) =
                OperationalBatch(chatB, OperationalIdentitySource.SHORTCUT, "Lucas", evs.toList())
            advanceSteps("n5-b-setup-", listOf("oi", "1", "1", "1", "1", "1")) { batchB(it) }
            assertEquals("REVIEW", db.dao().conversation(chatB)?.step)

            val unavailableAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Unavailable("Sem ação de resposta compatível")
            }
            fun procBAt(at: Long): OperationalMessageProcessor {
                procClock = at
                return OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { at }, settings = settings)
            }
            val unavailBatch = batchB(
                event("n5-unavail-confirm", "1", time = clock - 1),
                event("n5-unavail-extra", "obrigado", time = clock),
            )
            assertTrue(procBAt(clock).process(unavailBatch) is SendResult.Unavailable)
            assertEquals("PENDING", db.dao().outboxMessage("reply:n5-unavail-confirm")?.state)
            assertTrue("1ª tentativa ainda vai tentar de novo: não deve avisar", settings.dismissedConfirmationWarnings.isEmpty())

            assertTrue(procBAt(clock + 1_000L).process(unavailBatch) is SendResult.Unavailable)
            assertEquals("PENDING", db.dao().outboxMessage("reply:n5-unavail-confirm")?.state)
            assertTrue("2ª tentativa ainda vai tentar de novo: não deve avisar", settings.dismissedConfirmationWarnings.isEmpty())

            assertTrue(procBAt(clock + 6_000L).process(unavailBatch) is SendResult.Unavailable)
            assertEquals("FAILED", db.dao().outboxMessage("reply:n5-unavail-confirm")?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:n5-unavail-extra")?.state)
            val expectedWarningB =
                "A resposta para Lucas já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarningB, clock + 6_000L)),
                settings.dismissedConfirmationWarnings,
            )

            // Parte C: confirmação que estoura em voo fica UNCERTAIN -> cancela secundária, mas não grava aviso de "não foi enviada"
            // (o envio pode ter saído e outbox.uncertain já acende o alerta dedicado de conferência).
            settings.clearDismissedConfirmationWarnings()
            val chatC = "wa:" + "c".repeat(64)
            db.dao().saveClient(ClientEntity("client-n5-c", "Marcos", ""))
            bindings.observe(chatC, "Marcos", clock - 30)
            assertTrue(bindings.link(chatC, "client-n5-c"))
            assertTrue(bindings.resume(chatC, 0))
            fun batchC(vararg evs: OperationalEvent) =
                OperationalBatch(chatC, OperationalIdentitySource.SHORTCUT, "Marcos", evs.toList())
            advanceSteps("n5-c-setup-", listOf("oi", "1", "1", "1", "1", "1")) { batchC(it) }
            assertEquals("REVIEW", db.dao().conversation(chatC)?.step)

            val throwingAdapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult =
                    throw IllegalStateException("falha em voo")
            }
            val uncertainBatch = batchC(
                event("n5-unc-confirm", "1", time = clock - 1),
                event("n5-unc-extra", "obrigado", time = clock),
            )
            val uncResult = OperationalMessageProcessor(db, throwingAdapter, { true }, now = { clock }, settings = settings)
                .process(uncertainBatch)
            assertTrue(uncResult is SendResult.Failed)
            assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:n5-unc-confirm")?.state)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:n5-unc-extra")?.state)
            assertTrue(
                "UNCERTAIN pode ter saído e já tem alerta próprio em outbox.uncertain",
                settings.dismissedConfirmationWarnings.isEmpty(),
            )
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `unavailable confirmation after dismissal between gate and send records warning`() = runBlocking {
        val settings = MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            advanceSteps("b1-setup-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            var snapshotValid = true
            var dismissed = false
            val dismissedBetweenGateAndSend = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    // A notificação some exatamente entre o gate (OutboxDispatcher) e a entrega.
                    snapshotValid = false
                    dismissed = true
                    return SendResult.Unavailable("Notificação indisponível")
                }
            }
            val result = OperationalMessageProcessor(
                db = db,
                adapter = dismissedBetweenGateAndSend,
                enabled = { true },
                now = { clock },
                settings = settings,
                snapshotCurrent = { snapshotValid },
                notificationDismissed = { dismissed },
            ).process(batch(event("b1-confirm", "1", time = clock)))

            assertEquals(SendResult.Unavailable("Notificação indisponível"), result)
            assertEquals(1, db.dao().appointments().first().size)
            val row = requireNotNull(db.dao().outboxMessage("reply:b1-confirm"))
            assertEquals("confirmação dispensada é cancelada antes de avisar para não reenviar tarde", "CANCELLED", row.state)
            assertEquals(1, row.attempts)
            assertEquals(clock + 1_000L, row.nextAttemptAt)
            assertTrue(settings.isConfirmationWarningRecorded("reply:b1-confirm"))
            val expectedWarning =
                "A resposta para Cliente já foi gravada na agenda, mas não foi enviada. Confira a conversa no WhatsApp."
            assertEquals(
                listOf(DismissedConfirmationWarning(expectedWarning, clock)),
                settings.dismissedConfirmationWarnings,
            )
            assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
            assertFalse(settings.lastDiagnostic.contains("Cliente"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `echo of reply acknowledged with Ja conferi does not pause conversation`() = runBlocking {
        val throwingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult =
                throw IllegalStateException("falha em voo")
        }
        val first = OperationalMessageProcessor(db, throwingAdapter, { true }, now = { clock - 2 })
            .process(batch(event("b4-hi", "oi", time = clock - 2)))
        assertTrue(first is SendResult.Failed)
        val uncertainRow = requireNotNull(db.dao().outboxMessage("reply:b4-hi"))
        assertEquals("UNCERTAIN", uncertainRow.state)
        assertEquals(1, uncertainRow.attempts)

        // Barbeiro toca "Já conferi": a linha UNCERTAIN vira FAILED mantendo attempts > 0.
        assertEquals(1, db.dao().acknowledgeUncertainOutbox())
        val failedRow = requireNotNull(db.dao().outboxMessage("reply:b4-hi"))
        assertEquals("FAILED", failedRow.state)
        assertEquals(1, failedRow.attempts)

        // Eco da própria resposta chega depois: não pode pausar a conversa como fala humana.
        val afterEcho = processor().process(
            batch(
                event("b4-echo", failedRow.body, own = true, time = clock - 1),
                event("b4-next", "1", time = clock),
            ),
        )
        assertEquals(SendResult.Sent, afterEcho)
        assertFalse("eco de resposta marcada com Já conferi não pode pausar a conversa", bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("b4-echo"))
        assertEquals(1, fake.sent.size)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)

        // Controle: linha FAILED sem nenhuma tentativa de envio (attempts == 0) não conta como eco.
        assertNotEquals(
            -1L,
            db.dao().enqueue(
                OutboxEntity("failed-never-tried", chat, "Texto nunca tentado", "failed-never-tried", state = "FAILED", attempts = 0),
            ),
        )
        assertNull(
            processor().process(
                batch(event("b4-own-zero-attempts", "Texto nunca tentado", own = true, time = clock)),
            ),
        )
        assertTrue(bindings.get(chat)!!.paused)
    }

    @Test fun `owner message pauses with pausedAt and a second owner message 50 min later renews the hour`() = runBlocking {
        var t = clock
        val minute = 60_000L
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })

        assertNull(proc().process(batch(event("own-1", "Já te respondo", own = true, time = t))))
        val firstPause = requireNotNull(bindings.get(chat))
        assertTrue(firstPause.paused)
        assertEquals(clock, firstPause.pausedAt)

        // 50 minutos depois: segunda mensagem do dono renova a contagem de 1 hora.
        t = clock + 50 * minute
        assertNull(proc().process(batch(event("own-2", "Pode vir às 14h", own = true, time = t))))
        val renewed = requireNotNull(bindings.get(chat))
        assertTrue(renewed.paused)
        assertEquals(clock + 50 * minute, renewed.pausedAt)

        // 65 minutos depois da 1ª (15 min depois da 2ª): ainda está pausada.
        t = clock + 65 * minute
        assertNull(proc().process(batch(event("c-still-paused", "Beleza", time = t))))
        assertTrue(bindings.get(chat)!!.paused)
        assertTrue(fake.sent.isEmpty())

        // 61 minutos depois da 2ª (111 min depois da 1ª): volta sozinha e responde.
        t = clock + 111 * minute
        assertEquals(SendResult.Sent, proc().process(batch(event("c-after-renewed", "oi", time = t))))
        val resumed = requireNotNull(bindings.get(chat))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `owner message 35 min old that only shows up with the customer's next message still renews the hour`() = runBlocking {
        var t = clock
        val minute = 60_000L
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })

        assertNull(proc().process(batch(event("own-a", "Já te respondo", own = true, time = t))))
        assertEquals(clock, bindings.get(chat)!!.pausedAt)

        // O dono respondeu de novo aos 40 min, mas o robô só vê essa fala aos 75 min, junto da mensagem nova do cliente.
        t = clock + 75 * minute
        assertNull(
            proc().process(
                batch(
                    event("own-b", "Pode vir às 14h", own = true, time = clock + 40 * minute),
                    event("c-75", "Beleza, obrigado", time = t),
                ),
            ),
        )
        assertTrue("a fala de 35 min atrás renova a pausa", bindings.get(chat)!!.paused)
        assertTrue(bindings.get(chat)!!.pausedAt >= clock + 40 * minute)
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `customer message 59 min after owner stays silent and 61 min after auto-resumes and restarts session`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            var t = clock
            val minute = 60_000L
            fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)

            // Inicia sessão no meio do fluxo de agendamento antes de o dono assumir.
            assertEquals(SendResult.Sent, proc().process(batch(event("start-hi", "oi", time = t))))
            t += 1_000L
            assertEquals(SendResult.Sent, proc().process(batch(event("start-1", "1", time = t))))
            assertEquals("SERVICES", db.menus().get(chat)?.kind)
            val repliesBefore = fake.sent.size

            // Dono fala manualmente em t0.
            t += 1_000L
            val pausedAt = t
            assertNull(proc().process(batch(event("owner-takeover", "Eu te atendo por aqui", own = true, time = t))))
            assertEquals(pausedAt, bindings.get(chat)!!.pausedAt)
            assertEquals(
                "Você respondeu nesta conversa; o robô volta nela 1 hora depois da sua última mensagem",
                settings.lastDiagnostic,
            )

            // 59 min depois: continua em silêncio com o novo texto.
            t = pausedAt + 59 * minute
            assertNull(proc().process(batch(event("c-59", "oi", time = t))))
            assertEquals(repliesBefore, fake.sent.size)
            assertTrue(bindings.get(chat)!!.paused)
            assertEquals(
                "Conversa com você; o robô volta 1 hora depois da sua última mensagem, ou quando você devolver",
                settings.lastDiagnostic,
            )

            // 61 min depois: retoma sozinho, zera pausedAt, reinicia sessão/menu e responde.
            t = pausedAt + 61 * minute
            assertEquals(SendResult.Sent, proc().process(batch(event("c-61", "oi", time = t))))
            val resumed = requireNotNull(bindings.get(chat))
            assertFalse(resumed.paused)
            assertEquals(0L, resumed.pausedAt)
            assertEquals(pausedAt + PAUSE_AUTO_RESUME_MS - 1L, resumed.automationSince)
            assertEquals(repliesBefore + 1, fake.sent.size)
            assertEquals("MAIN", db.menus().get(chat)?.kind)
            assertTrue("sessão reiniciada envia o menu principal", fake.sent.last().second.contains("1️⃣ *Agendar horário*"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `batch after expiry with messages inside the hour and after the hour answers only the one after the hour`() = runBlocking {
        var t = clock
        val minute = 60_000L
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })

        assertNull(proc().process(batch(event("owner-0", "Fala amigo", own = true, time = t))))
        val pausedAt = t

        // Mensagem vista durante a hora pausada (58 min -> dentro de MAX_EVENT_AGE_MS quando o lote das 61 min chegar).
        t = pausedAt + 58 * minute
        val insideSeen = event("inside-seen", "1", time = t)
        assertNull(proc().process(batch(insideSeen)))
        assertTrue(fake.sent.isEmpty())

        // Em 61 min chega um lote com a vista de 58 min, uma não vista de 59 min ("atendente") e uma nova de 61 min ("oi").
        // Como automationSince = pausedAt + 60 min, só a mensagem de 61 min é processada.
        t = pausedAt + 61 * minute
        val insideUnseen = event("inside-unseen", "atendente", time = pausedAt + 59 * minute)
        val afterHour = event("after-hour", "oi", time = t)
        assertEquals(SendResult.Sent, proc().process(batch(insideSeen, insideUnseen, afterHour)))

        assertEquals(1, fake.sent.size)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNotEquals("mensagem de dentro da hora não pode levar para HUMAN", "HUMAN", db.dao().conversation(chat)?.step)
        assertTrue(fake.sent.single().second.contains("1️⃣ *Agendar horário*"))
        assertNull(db.dao().outboxMessage("reply:inside-unseen"))
        assertEquals("SENT", db.dao().outboxMessage("reply:after-hour")?.state)
    }

    @Test fun `batch at 61 min containing a new owner message renews pause instead of resuming`() = runBlocking {
        var t = clock
        val minute = 60_000L
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })

        assertNull(proc().process(batch(event("own-first", "Já vejo", own = true, time = t))))
        val pausedAt = t

        t = pausedAt + 61 * minute
        assertNull(
            proc().process(
                batch(
                    event("own-new", "Pronto, confirmado!", own = true, time = t - 1_000L),
                    event("client-at-61", "oi", time = t),
                ),
            ),
        )
        val renewed = requireNotNull(bindings.get(chat))
        assertTrue("nova fala do dono no lote das 61 min renova a pausa sem retomar", renewed.paused)
        // A hora da pausa conta da fala da dona (t - 1 s), nao de quando o robo a viu.
        assertEquals(t - 1_000L, renewed.pausedAt)
        assertTrue(fake.sent.isEmpty())
        assertNull(db.dao().conversation(chat))
    }

    @Test fun `blocked, client linked elsewhere, missing client and link-unlink pauses never auto-resume`() = runBlocking {
        val minute = 60_000L
        val t0 = clock
        val t61 = t0 + 61 * minute
        fun procAt(at: Long) = OperationalMessageProcessor(db, fake, { true }, now = { at })

        // 1) Conversa bloqueada.
        val blockedChat = "wa:" + "b".repeat(64)
        bindings.observe(blockedChat, "Bloqueado", t0)
        assertTrue(bindings.block(blockedChat))
        assertNull(
            procAt(t61).process(
                OperationalBatch(blockedChat, OperationalIdentitySource.SHORTCUT, "Bloqueado", listOf(event("blk-61", "oi", time = t61))),
            ),
        )
        assertTrue(bindings.get(blockedChat)!!.blocked)
        assertTrue(bindings.get(blockedChat)!!.paused)

        // 2) Cliente ligado a outra conversa.
        val dupA = "wa:" + "c".repeat(64)
        val dupB = "wa:" + "d".repeat(64)
        db.dao().saveClient(ClientEntity("shared-exp", "Carlos", ""))
        db.dao().saveMessagingBinding(MessagingBindingEntity(dupA, "Carlos A", "shared-exp", paused = true, lastSeenAt = t0, pausedAt = t0))
        db.dao().saveMessagingBinding(MessagingBindingEntity(dupB, "Carlos B", "shared-exp", paused = false, lastSeenAt = t0))
        assertNull(
            procAt(t61).process(
                OperationalBatch(dupA, OperationalIdentitySource.SHORTCUT, "Carlos A", listOf(event("dup-61", "oi", time = t61))),
            ),
        )
        assertTrue(bindings.get(dupA)!!.paused)

        // 3) Cliente apagado / inexistente.
        val missingChat = "wa:" + "e".repeat(64)
        db.dao().saveMessagingBinding(MessagingBindingEntity(missingChat, "Fantasma", "deleted-client", paused = true, lastSeenAt = t0, pausedAt = t0))
        assertNull(
            procAt(t61).process(
                OperationalBatch(missingChat, OperationalIdentitySource.SHORTCUT, "Fantasma", listOf(event("miss-61", "oi", time = t61))),
            ),
        )
        assertTrue(bindings.get(missingChat)!!.paused)

        // 4) Pausa permanente de link() e unlink() (pausedAt = 0).
        val linkedChat = "wa:" + "f".repeat(64)
        db.dao().saveClient(ClientEntity("c-link", "Pedro", ""))
        bindings.observe(linkedChat, "Pedro", t0)
        assertTrue(bindings.link(linkedChat, "c-link"))
        assertEquals(0L, bindings.get(linkedChat)!!.pausedAt)
        assertNull(
            procAt(t61).process(
                OperationalBatch(linkedChat, OperationalIdentitySource.SHORTCUT, "Pedro", listOf(event("link-61", "oi", time = t61))),
            ),
        )
        assertTrue(bindings.get(linkedChat)!!.paused)

        assertTrue(bindings.unlink(linkedChat))
        assertEquals(0L, bindings.get(linkedChat)!!.pausedAt)
        assertNull(
            procAt(t61 + minute).process(
                OperationalBatch(linkedChat, OperationalIdentitySource.SHORTCUT, "Pedro", listOf(event("unlink-62", "oi", time = t61 + minute))),
            ),
        )
        assertTrue(bindings.get(linkedChat)!!.paused)
        assertTrue("nenhuma das exceções pode responder", fake.sent.isEmpty())
    }

    @Test fun `rate-limit and loop-breaker pauses record pausedAt and auto-resume after 1 hour`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            var t = clock
            val minute = 60_000L
            fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)

            // Parte A: pausa por limite de cota por conversa (pré-checagem no processador).
            val gen = bindings.get(chat)!!.automationSince
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) {
                assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome(chat, t, gen))
            }
            assertNull(proc().process(batch(event("rl-hit", "oi", time = t))))
            val quotaPaused = requireNotNull(bindings.get(chat))
            assertTrue(quotaPaused.paused)
            assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, quotaPaused.invalidStreak)
            assertEquals(t, quotaPaused.pausedAt)

            // 59 min depois: ainda pausada.
            t = clock + 59 * minute
            assertNull(proc().process(batch(event("rl-59", "oi", time = t))))
            assertTrue(bindings.get(chat)!!.paused)
            assertTrue(fake.sent.isEmpty())

            // 61 min depois: expira, sobe geração (libera cota) e responde normalmente.
            t = clock + 61 * minute
            assertEquals(SendResult.Sent, proc().process(batch(event("rl-61", "oi", time = t))))
            val afterQuota = requireNotNull(bindings.get(chat))
            assertFalse(afterQuota.paused)
            assertEquals(0L, afterQuota.pausedAt)
            assertEquals(0, afterQuota.invalidStreak)
            assertEquals(1, fake.sent.size)

            // Parte B: pausa por limite via deliverOperationalReply (caminho de entrega do serviço).
            val serviceChat = "wa:" + "1".repeat(64)
            db.dao().saveClient(ClientEntity("c-svc", "Lucas", ""))
            bindings.observe(serviceChat, "Lucas", t)
            assertTrue(bindings.link(serviceChat, "c-svc"))
            assertTrue(bindings.resume(serviceChat, t))
            val expectedSvc = requireNotNull(bindings.get(serviceChat))
            repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) {
                assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome(serviceChat, t, expectedSvc.automationSince))
            }
            val deliverAt = t
            val deliveryResult = deliverOperationalReply(
                bindings = bindings,
                settings = settings,
                expected = expectedSvc,
                conversationId = serviceChat,
                now = { deliverAt },
                extraPermitted = { true },
                effect = { SendResult.Sent },
            )
            assertTrue(deliveryResult is SendResult.Unavailable)
            val svcPaused = requireNotNull(bindings.get(serviceChat))
            assertTrue(svcPaused.paused)
            assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, svcPaused.invalidStreak)
            assertEquals(deliverAt, svcPaused.pausedAt)

            // Parte C: anti-loop (3 mensagens inválidas seguidas) entra em HUMAN com paused=false, envia o aviso, grava pausedAt e expira em 1 hora.
            t += 1_000L
            assertEquals(SendResult.Sent, proc().process(batch(event("lp-1", "invalido 1", time = t))))
            t += 1_000L
            assertEquals(SendResult.Sent, proc().process(batch(event("lp-2", "invalido 2", time = t))))
            t += 1_000L
            val loopAt = t
            assertEquals(SendResult.Sent, proc().process(batch(event("lp-3", "invalido 3", time = t))))
            val loopWaiting = requireNotNull(bindings.get(chat))
            assertFalse(loopWaiting.paused)
            assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, loopWaiting.invalidStreak)
            assertEquals(loopAt, loopWaiting.pausedAt)
            assertEquals("HUMAN", db.dao().conversation(chat)?.step)
            assertEquals(HumanWaiting.CONFIRMATION, fake.sent.last().second)

            t = loopAt + 61 * minute
            val repliesBeforeLoopResume = fake.sent.size
            assertEquals(SendResult.Sent, proc().process(batch(event("lp-after", "oi", time = t))))
            val afterLoop = requireNotNull(bindings.get(chat))
            assertFalse(afterLoop.paused)
            assertEquals(0L, afterLoop.pausedAt)
            assertEquals(0, afterLoop.invalidStreak)
            assertEquals("SERVICE", db.dao().conversation(chat)?.step)
            assertEquals(repliesBeforeLoopResume + 1, fake.sent.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `auto-resume clears HUMAN session and emits LeftWaiting after commit while unanswered HUMAN never expires`() = runBlocking {
        var t = clock
        val minute = 60_000L
        val notices = mutableListOf<Pair<OwnerNotice, Boolean>>()
        fun proc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            onOwnerNotice = { notice -> notices += notice to db.inTransaction() },
        )

        // 1) Cliente pede barbeiro e o barbeiro NÃO responde (binding.paused = false): 61 min depois segue em HUMAN.
        assertEquals(SendResult.Sent, proc().process(batch(event("ask-1", "atendente", time = t))))
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertFalse(bindings.get(chat)!!.paused)
        t += 61 * minute
        assertEquals(SendResult.Sent, proc().process(batch(event("still-human", "alguém aí?", time = t))))
        assertEquals("sem resposta do dono, HUMAN não expira sozinho", "HUMAN", db.dao().conversation(chat)?.step)
        assertTrue(notices.none { it.first is OwnerNotice.LeftWaiting })

        // 2) Agora o barbeiro responde (paused = true, pausedAt = t): 61 min depois expira, limpa sessão e emite LeftWaiting fora da transação.
        t += minute
        val barberAt = t
        assertNull(proc().process(batch(event("barber-ans", "Oi, já falo com você", own = true, time = t))))
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals(barberAt, bindings.get(chat)!!.pausedAt)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)

        notices.clear()
        t = barberAt + 61 * minute
        assertEquals(SendResult.Sent, proc().process(batch(event("after-barber-hour", "oi", time = t))))
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals(0L, bindings.get(chat)!!.pausedAt)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true) to false), notices)
    }

    @Test fun `owner speech with no binding yet sets pausedAt and expires after 1 hour`() = runBlocking {
        val freshChat = "wa:" + "9".repeat(64)
        val minute = 60_000L
        val t0 = clock
        assertNull(
            OperationalMessageProcessor(db, fake, { false }, now = { t0 }).process(
                OperationalBatch(
                    freshChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Novo Contato",
                    listOf(event("fresh-own", "Já te chamo", own = true, time = t0)),
                ),
            ),
        )
        val created = requireNotNull(bindings.get(freshChat))
        assertTrue(created.paused)
        assertEquals(t0, created.pausedAt)

        val t61 = t0 + 61 * minute
        assertEquals(
            SendResult.Sent,
            OperationalMessageProcessor(db, fake, { true }, now = { t61 }).process(
                OperationalBatch(
                    freshChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Novo Contato",
                    listOf(event("fresh-hi", "oi", time = t61)),
                ),
            ),
        )
        val resumed = requireNotNull(bindings.get(freshChat))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertNotNull(resumed.clientId)
        assertTrue(fake.sent.last().second.contains("nome", ignoreCase = true))
    }

    @Test fun `relink mid-pause ignores pre-relink owner speech after the hour and answers customer`() = runBlocking {
        val minute = 60_000L
        var t = clock
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })
        db.dao().saveClient(ClientEntity("client2", "Outro Cliente", ""))

        // Dono pausa a conversa em t0.
        assertNull(proc().process(batch(event("own-start", "Já te respondo", own = true, time = t))))
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals(clock, bindings.get(chat)!!.pausedAt)

        // Aos 30 min (no meio da pausa), dono troca o cliente: automationSince > pausedAt, pausedAt preservado.
        val relinkAt = clock + 30 * minute
        assertTrue(bindings.relink(chat, "client2", relinkAt))
        val afterRelink = requireNotNull(bindings.get(chat))
        assertTrue(afterRelink.paused)
        assertEquals(clock, afterRelink.pausedAt)
        assertEquals(relinkAt, afterRelink.automationSince)
        assertEquals("client2", afterRelink.clientId)

        // Aos 61 min chega uma fala do dono anterior ao relink (aos 15 min: > pausedAt, < automationSince) junto da mensagem do cliente.
        t = clock + 61 * minute
        val result = proc().process(
            batch(
                event("own-before-relink", "Te aviso já", own = true, time = clock + 15 * minute),
                event("client-after-hour", "oi", own = false, time = t),
            ),
        )
        assertEquals("fala do dono anterior ao relink não pode bloquear retomada nem silenciar o cliente", SendResult.Sent, result)
        val resumed = requireNotNull(bindings.get(chat))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertEquals("client2", resumed.clientId)
        assertEquals("client2", db.dao().conversation(chat)?.clientId)
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.contains("1️⃣ *Agendar horário*"))

        // Controle negativo: fala do dono POSTERIOR ao relink (> automationSince) continua bloqueando a retomada e renovando a pausa.
        val chat2 = "wa:" + "2".repeat(64)
        db.dao().saveClient(ClientEntity("client3", "Terceiro Cliente", ""))
        bindings.observe(chat2, "Cliente 2", clock)
        assertTrue(bindings.link(chat2, "client"))
        assertTrue(bindings.resume(chat2, 0))
        fun batch2(vararg events: OperationalEvent) =
            OperationalBatch(chat2, OperationalIdentitySource.SHORTCUT, "Cliente 2", events.toList())

        t = clock
        assertNull(proc().process(batch2(event("own-c2-start", "Já te atendo", own = true, time = t))))
        assertTrue(bindings.relink(chat2, "client3", relinkAt))

        val repliesBefore = fake.sent.size
        t = clock + 61 * minute
        assertNull(
            proc().process(
                batch2(
                    event("own-after-relink", "Pode deixar que eu vejo", own = true, time = clock + 40 * minute),
                    event("client2-after-hour", "oi", own = false, time = t),
                ),
            ),
        )
        val stillPaused = requireNotNull(bindings.get(chat2))
        assertTrue("fala do dono após o relink deve renovar a pausa", stillPaused.paused)
        // A hora da pausa conta da fala da dona (aos 40 min), nao de quando o robo a viu (aos 61).
        assertEquals(clock + 40 * minute, stillPaused.pausedAt)
        assertEquals(repliesBefore, fake.sent.size)
    }

    @Test fun `migrated unanswered HUMAN limit pause with non-zero pausedAt stays silent after 1 hour until owner answers`() = runBlocking {
        val minute = 60_000L
        var t = clock
        val notices = mutableListOf<Pair<OwnerNotice, Boolean>>()
        fun proc() = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { t },
            onOwnerNotice = { notice -> notices += notice to db.inTransaction() },
        )

        // Simula linha com pausedAt > 0 sobre pedido HUMAN pausado por limite (como deixada pela migration antiga).
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-mig-proc"))
        db.dao().saveMessagingBinding(
            bindings.get(chat)!!.copy(
                paused = true,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = clock,
            ),
        )

        // 61 min depois, sem resposta do dono: NÃO retoma automaticamente.
        t = clock + 61 * minute
        assertNull(proc().process(batch(event("client-still-waiting", "oi", own = false, time = t))))
        assertTrue(fake.sent.isEmpty())
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals(OperationalMessageProcessor.LOOP_BREAKER_LIMIT, bindings.get(chat)!!.invalidStreak)
        assertEquals("HUMAN", db.dao().conversation(chat)?.step)
        assertTrue(notices.none { it.first is OwnerNotice.LeftWaiting })

        // Aos 62 min o dono responde: streak zera e pausa passa a contar 1 h a partir da resposta dele.
        t = clock + 62 * minute
        val ownerAnsweredAt = t
        assertNull(proc().process(batch(event("owner-answers-after-limit", "Oi, já estou vendo aqui", own = true, time = t))))
        val afterOwner = requireNotNull(bindings.get(chat))
        assertTrue(afterOwner.paused)
        assertEquals(0, afterOwner.invalidStreak)
        assertEquals(ownerAnsweredAt, afterOwner.pausedAt)

        // 61 min depois da resposta do dono: retoma automaticamente, limpa HUMAN e envia o menu.
        t = ownerAnsweredAt + 61 * minute
        assertEquals(SendResult.Sent, proc().process(batch(event("client-after-owner-hour", "oi", own = false, time = t))))
        val resumed = requireNotNull(bindings.get(chat))
        assertFalse(resumed.paused)
        assertEquals(0L, resumed.pausedAt)
        assertEquals(0, resumed.invalidStreak)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals(1, fake.sent.size)
        assertEquals(listOf(OwnerNotice.LeftWaiting(chat, resetThrottle = true) to false), notices)
    }

    // ---------- Defeito B: repetição da mesma mensagem antes de resposta ----------

    @Test fun `repeated 1 in same batch at REVIEW confirms once without already-completed message and marks second seen`() = runBlocking {
        advanceSteps("rep-rev-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val repliesBefore = fake.sent.size

        val result = processor().process(
            batch(
                event("rep-c1", "1", time = clock - 1),
                event("rep-c2", "1", time = clock),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
        val newReplies = fake.sent.drop(repliesBefore).map { it.second }
        assertEquals("Deve enviar apenas uma resposta de confirmação: $newReplies", 1, newReplies.size)
        assertTrue(newReplies.single().contains("Horário confirmado"))
        assertFalse(newReplies.any { it.contains("Esta ação já foi concluída") })
        assertTrue(hasInboundEvent("rep-c1"))
        assertTrue("Segunda mensagem repetida deve ficar gravada como vista", hasInboundEvent("rep-c2"))
        assertEquals("SENT", db.dao().outboxMessage("reply:rep-c1")?.state)
        assertNull(db.dao().outboxMessage("reply:rep-c2"))
    }

    @Test fun `same choice written as 1 and then with punctuation or opcao counts as a repeat`() = runBlocking {
        // Menu principal: a segunda bolha não pode escolher um serviço de uma lista que o cliente ainda não viu.
        assertEquals(SendResult.Sent, processor().process(batch(event("form-hi", "oi", time = clock - 40))))
        val beforeServices = fake.sent.size
        assertEquals(
            SendResult.Sent,
            processor().process(batch(event("form-m1", "1", time = clock - 39), event("form-m2", "opção 1", time = clock - 38))),
        )
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals(1, fake.sent.size - beforeServices)
        assertTrue(hasInboundEvent("form-m2"))
        assertNull(db.dao().outboxMessage("reply:form-m2"))

        // Revisão: confirma uma vez só, sem "já foi concluída".
        advanceSteps("form-rev-", listOf("1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val beforeConfirm = fake.sent.size
        assertEquals(
            SendResult.Sent,
            processor().process(batch(event("form-c1", "1.", time = clock - 1), event("form-c2", "1", time = clock))),
        )
        assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
        assertEquals(1, db.dao().appointments().first().size)
        val confirmReplies = fake.sent.drop(beforeConfirm).map { it.second }
        assertEquals("Deve enviar só a confirmação: $confirmReplies", 1, confirmReplies.size)
        assertTrue(confirmReplies.single().contains("Horário confirmado"))
    }

    @Test fun `repeated 1 with robot echo between them processes both messages`() = runBlocking {
        assertEquals(SendResult.Sent, processor().process(batch(event("echo-rep-hi", "oi", time = clock - 10))))
        val mainMenuReply = fake.sent.last().second

        val result = processor().process(
            batch(
                event("echo-rep-1a", "1", time = clock - 3),
                event("echo-rep-mid", mainMenuReply, own = true, time = clock - 2),
                event("echo-rep-1b", "1", time = clock - 1),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:echo-rep-1a")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:echo-rep-1b")?.state)
    }

    @Test fun `seen previous 1 whose reply is already SENT without echo in snapshot still processes new 1`() = runBlocking {
        assertEquals(SendResult.Sent, processor().process(batch(event("sent-rep-hi", "oi", time = clock - 10))))
        val m1 = event("sent-rep-1a", "1", time = clock - 5)
        assertEquals(SendResult.Sent, processor().process(batch(m1)))
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertEquals("SENT", db.dao().outboxMessage("reply:sent-rep-1a")?.state)

        val m2 = event("sent-rep-1b", "1", time = clock - 1)
        assertEquals(SendResult.Sent, processor().process(batch(m1, m2)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:sent-rep-1b")?.state)
    }

    @Test fun `seen previous 1 with reply still PENDING in pacing ignores repeated 1 and dispatches only original confirmation`() = runBlocking {
        advanceSteps("pend-rep-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val repliesBefore = fake.sent.size

        val c1 = event("pend-rep-c1", "1", time = clock - 2)
        var snapshotValid = true
        val deferred = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock - 2 },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        ).process(batch(c1))
        assertNull(deferred)
        assertEquals("PENDING", db.dao().outboxMessage("reply:pend-rep-c1")?.state)
        assertEquals(1, db.dao().appointments().first().size)
        assertEquals(repliesBefore, fake.sent.size)

        val c2 = event("pend-rep-c2", "1", time = clock - 1)
        assertEquals(SendResult.Sent, processor().process(batch(c1, c2)))
        val newReplies = fake.sent.drop(repliesBefore).map { it.second }
        assertEquals("Deve enviar só a confirmação pendente sem segunda resposta: $newReplies", 1, newReplies.size)
        assertTrue(newReplies.single().contains("Horário confirmado"))
        assertFalse(newReplies.any { it.contains("Esta ação já foi concluída") })
        assertEquals("SENT", db.dao().outboxMessage("reply:pend-rep-c1")?.state)
        assertNull(db.dao().outboxMessage("reply:pend-rep-c2"))
        assertTrue(hasInboundEvent("pend-rep-c2"))
        assertEquals(clock - 1, bindings.get(chat)?.lastProcessedAt)
    }

    @Test fun `repeated oi and Oi with trim and case difference in same batch generates only one reply`() = runBlocking {
        val result = processor().process(
            batch(
                event("case-rep-1", "oi", time = clock - 2),
                event("case-rep-2", "Oi ", time = clock - 1),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:case-rep-1")?.state)
        assertNull(db.dao().outboxMessage("reply:case-rep-2"))
        assertTrue(hasInboundEvent("case-rep-2"))
    }

    @Test fun `distinct messages 1 and 2 in same batch are both processed`() = runBlocking {
        advanceSteps("dist-rep-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        val repliesBefore = fake.sent.size

        val result = processor().process(
            batch(
                event("dist-new-1", "1", time = clock - 1),
                event("dist-new-2", "2", time = clock),
            ),
        )
        assertEquals(SendResult.Sent, result)
        assertEquals("SENT", db.dao().outboxMessage("reply:dist-new-1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:dist-new-2")?.state)
        assertEquals(2, fake.sent.size - repliesBefore)

        // Também em etapas de menu: "1" (Hoje) e "2" (10:00) no mesmo lote avançam ambos.
        val otherChat = "wa:" + "d".repeat(64)
        db.dao().saveClient(ClientEntity("client-dist", "Outro", ""))
        bindings.observe(otherChat, "Outro", clock - 30)
        assertTrue(bindings.link(otherChat, "client-dist"))
        assertTrue(bindings.resume(otherChat, 0))
        fun otherBatch(vararg evs: OperationalEvent) =
            OperationalBatch(otherChat, OperationalIdentitySource.SHORTCUT, "Outro", evs.toList())
        advanceSteps("dist-menu-", listOf("oi", "1", "1", "1")) { otherBatch(it) }
        assertEquals("DATE", db.dao().conversation(otherChat)?.step)

        assertEquals(
            SendResult.Sent,
            processor().process(otherBatch(event("dist-m1", "1", time = clock - 1), event("dist-m2", "2", time = clock))),
        )
        assertEquals("REVIEW", db.dao().conversation(otherChat)?.step)
        assertNotNull("o \"2\" escolheu um horário", db.dao().conversation(otherChat)?.time)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:dist-m1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:dist-m2")?.state)
    }

    @Test fun `media event never suppresses a following text event with the same body`() = runBlocking {
        val result = processor().process(
            batch(
                OperationalEvent("med-rep-1", "oi", clock - 2, own = false, media = true),
                OperationalEvent("txt-rep-1", "oi", clock - 1, own = false, media = false),
            ),
        )

        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
        assertTrue(hasInboundEvent("med-rep-1"))
        assertEquals("SENT", db.dao().outboxMessage("reply:txt-rep-1")?.state)
    }

    @Test fun `repeated 1 with pending confirmation and quota REJECTED does not mark repeat seen or advance lastProcessedAt and dispatches once when ALLOWED`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            advanceSteps("rep-rej-a-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)
            val repliesBefore = fake.sent.size

            val unavailable = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String) =
                    SendResult.Unavailable("Notificação indisponível")
            }
            val c1 = event("rep-rej-c1", "1", time = clock - 2)
            assertTrue(
                OperationalMessageProcessor(db, unavailable, { true }, now = { clock - 2 }, settings = settings)
                    .process(batch(c1)) is SendResult.Unavailable,
            )
            val pendingBefore = requireNotNull(db.dao().outboxMessage("reply:rep-rej-c1"))
            assertEquals("PENDING", pendingBefore.state)
            assertEquals(1, pendingBefore.attempts)
            assertEquals(clock + 998L, pendingBefore.nextAttemptAt)
            assertEquals(1, db.dao().appointments().first().size)
            assertEquals(repliesBefore, fake.sent.size)
            assertEquals(clock - 2, bindings.get(chat)?.lastProcessedAt)

            // Cota temporariamente REJECTED antes do fim do backoff (quotaUnlockAt < nextAttemptAt).
            val gen = requireNotNull(bindings.get(chat)).automationSince
            val quotaUnlockAt = clock + 500L
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, quotaUnlockAt, gen),
            )
            assertEquals(
                OperationalQuotaResult.REJECTED,
                settings.checkOperationalQuota(chat, clock, gen),
            )

            val c2 = event("rep-rej-c2", "1", time = clock - 1)
            val rejected = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
                settings = settings,
            ).process(batch(c1, c2))
            assertNull(rejected)
            assertEquals(repliesBefore, fake.sent.size)
            assertFalse("Repetição não pode ficar gravada como vista quando a cota devolve REJECTED", hasInboundEvent("rep-rej-c2"))
            assertEquals("lastProcessedAt não pode avançar quando a cota devolve REJECTED", clock - 2, bindings.get(chat)?.lastProcessedAt)
            val pendingAfterReject = requireNotNull(db.dao().outboxMessage("reply:rep-rej-c1"))
            assertEquals("PENDING", pendingAfterReject.state)
            assertEquals(clock + 998L, pendingAfterReject.nextAttemptAt)
            assertNull(db.dao().outboxMessage("reply:rep-rej-c2"))
            assertEquals("Limite temporário de envio; o robô não respondeu", settings.lastDiagnostic)

            // Quando a cota libera, a repetição ainda não vista reaciona o reset de backoff e despacha a confirmação uma única vez.
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.checkOperationalQuota(chat, quotaUnlockAt, gen),
            )
            val sent = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { quotaUnlockAt },
                settings = settings,
            ).process(batch(c1, c2))
            assertEquals(SendResult.Sent, sent)
            val newReplies = fake.sent.drop(repliesBefore).map { it.second }
            assertEquals("Deve despachar a confirmação pendente uma única vez: $newReplies", 1, newReplies.size)
            assertTrue(newReplies.single().contains("Horário confirmado"))
            assertFalse(newReplies.any { it.contains("Esta ação já foi concluída") })
            assertEquals("SENT", db.dao().outboxMessage("reply:rep-rej-c1")?.state)
            assertNull(db.dao().outboxMessage("reply:rep-rej-c2"))
            assertTrue(hasInboundEvent("rep-rej-c2"))
            assertEquals(clock - 1, bindings.get(chat)?.lastProcessedAt)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `original and repeat in same batch with quota REJECTED records neither event and replies once when ALLOWED`() = runBlocking {
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            advanceSteps("rep-rej-c-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)
            val repliesBefore = fake.sent.size
            val lastProcessedBefore = requireNotNull(bindings.get(chat)).lastProcessedAt

            val gen = requireNotNull(bindings.get(chat)).automationSince
            val quotaUnlockAt = clock + 5_000L
            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.claimOperationalReplyOutcome(chat, quotaUnlockAt, gen),
            )
            assertEquals(
                OperationalQuotaResult.REJECTED,
                settings.checkOperationalQuota(chat, clock, gen),
            )

            val c1 = event("rep-rej-norm-1", "1", time = clock - 1)
            val c2 = event("rep-rej-norm-2", "1", time = clock)
            val rejected = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { clock },
                settings = settings,
            ).process(batch(c1, c2))
            assertNull(rejected)
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)
            assertTrue(db.dao().appointments().first().isEmpty())
            assertEquals(repliesBefore, fake.sent.size)
            assertFalse("Evento original não pode ficar gravado quando a cota devolve REJECTED", hasInboundEvent("rep-rej-norm-1"))
            assertFalse("Evento repetido não pode ficar gravado quando a cota devolve REJECTED", hasInboundEvent("rep-rej-norm-2"))
            assertEquals(lastProcessedBefore, bindings.get(chat)?.lastProcessedAt)
            assertNull(db.dao().outboxMessage("reply:rep-rej-norm-1"))
            assertNull(db.dao().outboxMessage("reply:rep-rej-norm-2"))
            assertEquals("Limite temporário de envio; o robô não respondeu", settings.lastDiagnostic)

            assertEquals(
                OperationalQuotaResult.ALLOWED,
                settings.checkOperationalQuota(chat, quotaUnlockAt, gen),
            )
            val sent = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { quotaUnlockAt },
                settings = settings,
            ).process(batch(c1, c2))
            assertEquals(SendResult.Sent, sent)
            assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
            assertEquals(1, db.dao().appointments().first().size)
            val newReplies = fake.sent.drop(repliesBefore).map { it.second }
            assertEquals("Deve enviar apenas uma resposta de confirmação: $newReplies", 1, newReplies.size)
            assertTrue(newReplies.single().contains("Horário confirmado"))
            assertFalse(newReplies.any { it.contains("Esta ação já foi concluída") })
            assertTrue(hasInboundEvent("rep-rej-norm-1"))
            assertTrue(hasInboundEvent("rep-rej-norm-2"))
            assertEquals(clock, bindings.get(chat)?.lastProcessedAt)
            assertEquals("SENT", db.dao().outboxMessage("reply:rep-rej-norm-1")?.state)
            assertNull(db.dao().outboxMessage("reply:rep-rej-norm-2"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    // ---------- nº8b: mensagem editada durante a espera com 0 tentativas ----------

    @Test fun `edited message during pacing rescues pending prompt with zero attempts without duplicating on replay`() = runBlocking {
        // Parte A: cliente vinculado manda "oi" e edita durante o ReplyPacing (mesmo timestamp, nova chave).
        val editTs = clock - 2_000L
        val original = event("edit-wait-orig", "oi", time = editTs)
        var snapshotValid = true
        val deferredProc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { editTs },
            replyPacing = ReplyPacing { snapshotValid = false },
            snapshotCurrent = { snapshotValid },
        )
        assertNull(deferredProc.process(batch(original)))
        val pending = requireNotNull(db.dao().outboxMessage("reply:edit-wait-orig"))
        assertEquals("PENDING", pending.state)
        assertEquals(0, pending.attempts)
        assertEquals(editTs, bindings.get(chat)?.lastProcessedAt)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertTrue(fake.sent.isEmpty())

        val edited = event("edit-wait-replaced", "oii", time = editTs)
        val editedBatch = batch(edited)
        val rescueProc = processor()
        assertEquals(SendResult.Sent, rescueProc.process(editedBatch))
        assertEquals("reply:edit-wait-orig", rescueProc.lastCarriedOutboxId)
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.contains("1️⃣ *Agendar horário*"))
        assertEquals("SENT", db.dao().outboxMessage("reply:edit-wait-orig")?.state)
        assertNull(db.dao().outboxMessage("reply:edit-wait-replaced"))
        assertTrue(hasInboundEvent("edit-wait-replaced"))

        // Reprocessar a notificação editada não duplica a resposta.
        assertNull(processor().process(editedBatch))
        assertEquals(1, fake.sent.size)

        // Parte B: cliente novo em ASK_NAME edita durante o pacing, e o resgate também sofre Defer antes do envio;
        // ao reprocessar (ex.: reconexão do ouvinte), a pergunta do nome com 0 tentativas ainda é entregue.
        val newChat = "wa:" + "e".repeat(64)
        val askTs = clock - 3_000L
        val firstAsk = OperationalEvent("edit-ask-orig", "Oi", askTs, own = false)
        fun newBatch(vararg evs: OperationalEvent) =
            OperationalBatch(newChat, OperationalIdentitySource.SHORTCUT, "Visitante", evs.toList())
        var askSnapshotValid = true
        val askDeferredProc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { askTs },
            replyPacing = ReplyPacing { askSnapshotValid = false },
            snapshotCurrent = { askSnapshotValid },
        )
        assertNull(askDeferredProc.process(newBatch(firstAsk)))
        assertEquals("ASK_NAME", db.dao().conversation(newChat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:edit-ask-orig")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:edit-ask-orig")?.attempts)

        val editedAsk = OperationalEvent("edit-ask-replaced", "Oi, boa tarde", askTs, own = false)
        val editedAskBatch = newBatch(editedAsk)
        askSnapshotValid = true
        assertNull(askDeferredProc.process(editedAskBatch))
        assertEquals("PENDING", db.dao().outboxMessage("reply:edit-ask-orig")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:edit-ask-orig")?.attempts)
        assertTrue(hasInboundEvent("edit-ask-replaced"))

        val sentAskProc = processor()
        assertEquals(SendResult.Sent, sentAskProc.process(editedAskBatch))
        assertEquals("reply:edit-ask-orig", sentAskProc.lastCarriedOutboxId)
        assertEquals("SENT", db.dao().outboxMessage("reply:edit-ask-orig")?.state)
        assertEquals(2, fake.sent.size)
        assertTrue(fake.sent.last().second.contains("qual é o seu *nome*", ignoreCase = true))

        // Depois que a pergunta do nome saiu, o nome enviado pelo cliente é confirmado normalmente.
        val nameEvent = OperationalEvent("edit-ask-name", "Lucas", clock, own = false)
        assertEquals(SendResult.Sent, processor().process(newBatch(editedAsk, nameEvent)))
        val clientId = requireNotNull(bindings.get(newChat)?.clientId)
        val confirmed = requireNotNull(db.dao().client(clientId))
        assertTrue(confirmed.nameConfirmed)
        assertEquals("Lucas", confirmed.name)
    }

    @Test fun `edited message during pacing rescues pending review via Unavailable retry without confirming booking`() = runBlocking {
        advanceSteps("edit-rev-", listOf("oi", "1", "1", "1", "1"))
        assertEquals("TIME", db.dao().conversation(chat)?.step)
        val repliesBefore = fake.sent.size

        // Em TIME, cliente escolhe "2" (10:00 -> REVIEW), mas a resposta fica adiada no ReplyPacing (0 tentativas).
        val editTs = clock - 5L
        var nowMs = clock
        var snapshotValid = true
        val pickTwo = event("edit-rev-pick", "2", time = editTs)
        assertNull(
            OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { nowMs },
                replyPacing = ReplyPacing { snapshotValid = false },
                snapshotCurrent = { snapshotValid },
            ).process(batch(pickTwo)),
        )
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals("PENDING", db.dao().outboxMessage("reply:edit-rev-pick")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:edit-rev-pick")?.attempts)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals(repliesBefore, fake.sent.size)

        // Cliente edita "2" para "1" no mesmo segundo: a edição não confirma o horário, mas resgata o resumo pendente;
        // se essa tentativa der Unavailable, agenda retry e entrega o resumo depois do backoff.
        val editedBatch = batch(event("edit-rev-edited", "1", time = editTs))
        val unavailable = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) =
                SendResult.Unavailable("Notificação indisponível")
        }
        val firstRescue = OperationalMessageProcessor(db, unavailable, { true }, now = { nowMs })
        assertTrue(firstRescue.process(editedBatch) is SendResult.Unavailable)
        assertEquals("reply:edit-rev-pick", firstRescue.lastCarriedOutboxId)
        val afterUnavail = requireNotNull(db.dao().outboxMessage("reply:edit-rev-pick"))
        assertEquals("PENDING", afterUnavail.state)
        assertEquals(1, afterUnavail.attempts)
        assertEquals(afterUnavail.nextAttemptAt, findOperationalPendingRetryAt(db, editedBatch, firstRescue.lastCarriedOutboxId))
        assertTrue("Mensagem editada para '1' no mesmo segundo não pode confirmar agendamento", db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        nowMs = afterUnavail.nextAttemptAt
        assertEquals(SendResult.Sent, OperationalMessageProcessor(db, fake, { true }, now = { nowMs }).process(editedBatch))
        assertEquals("SENT", db.dao().outboxMessage("reply:edit-rev-pick")?.state)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
        assertEquals(repliesBefore + 1, fake.sent.size)
        assertTrue(fake.sent.last().second.contains("*Hora:* 10:00"))
    }

    @Test fun `future pausedAt, lastProcessedAt, lastSeenAt and automationSince pull back automatically without answering old or already seen messages`() = runBlocking {
        val farAhead = clock + 3 * 60 * 60_000L
        val current = requireNotNull(bindings.get(chat))

        // 1) Conversa ativa com marcas horas no futuro: puxa de volta e responde só a mensagem nova (nem antiga, nem já vista).
        db.dao().saveMessagingBinding(
            current.copy(
                paused = false,
                pausedAt = 0L,
                lastSeenAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        db.dao().insertEvent(InboundEventEntity("b2-already", clock - 2_000L))
        val oldMsg = event("b2-old", "oi antigo", time = clock - 6 * 60_000L)
        val alreadySeen = event("b2-already", "oi repetido", time = clock - 2_000L)
        val freshMsg = event("b2-fresh", "oi", time = clock - 1_000L)

        assertEquals(SendResult.Sent, processor().process(batch(oldMsg, alreadySeen, freshMsg)))
        assertEquals(1, fake.sent.size)
        assertNull("mensagem antiga (> 5 min) não é respondida", db.dao().outboxMessage("reply:b2-old"))
        assertNull("mensagem já gravada em inbound_events não é respondida", db.dao().outboxMessage("reply:b2-already"))
        assertEquals("SENT", db.dao().outboxMessage("reply:b2-fresh")?.state)
        val afterActive = requireNotNull(bindings.get(chat))
        assertEquals(clock, afterActive.lastSeenAt)
        assertEquals(clock - 1_000L, afterActive.lastProcessedAt)
        assertTrue(afterActive.automationSince < clock - 1_000L)

        // 2) Conversa pausada com pausedAt, automationSince e lastProcessedAt horas no futuro: fica calada neste lote e puxa pausedAt para now.
        fake.sent.clear()
        db.dao().saveMessagingBinding(
            afterActive.copy(
                paused = true,
                pausedAt = farAhead,
                lastSeenAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val afterPauseMsg = event("b2-after-pause", "oi", time = clock - 500L)
        assertNull(processor().process(batch(afterPauseMsg)))
        assertTrue("robô deve continuar calado quando a pausa foi gravada com relógio adiantado", fake.sent.isEmpty())
        val afterPull = requireNotNull(bindings.get(chat))
        assertTrue(afterPull.paused)
        assertEquals(clock, afterPull.pausedAt)
        assertTrue(afterPull.automationSince < clock - 500L)
        assertTrue(afterPull.lastProcessedAt < clock - 500L)

        // 3) Com pausedAt/automationSince no futuro mas fala NOVA do dono no lote: não retoma e corrige pausedAt para a fala real.
        fake.sent.clear()
        db.dao().saveMessagingBinding(
            afterPull.copy(
                paused = true,
                pausedAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val clientNow = event("b2-client-now", "oi", time = clock - 2_000L)
        val ownerNow = event("b2-owner-now", "Já te atendo", own = true, time = clock - 1_000L)
        assertNull(processor().process(batch(clientNow, ownerNow)))
        assertTrue(fake.sent.isEmpty())
        val afterOwner = requireNotNull(bindings.get(chat))
        assertTrue(afterOwner.paused)
        assertEquals(clock - 1_000L, afterOwner.pausedAt)

        // 3b) Pausa já vencida mas com automationSince horas no futuro e fala NOVA do dono no lote: ownerSpeechCutoff não pode ignorar a fala.
        fake.sent.clear()
        db.dao().saveMessagingBinding(
            afterOwner.copy(
                paused = true,
                pausedAt = clock - 61 * 60_000L,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val clientExpired = event("b2-client-exp", "oi", time = clock - 2_000L)
        val ownerExpired = event("b2-owner-exp", "Já falo com você", own = true, time = clock - 1_000L)
        assertNull(processor().process(batch(clientExpired, ownerExpired)))
        assertTrue(fake.sent.isEmpty())
        val afterExpiredOwner = requireNotNull(bindings.get(chat))
        assertTrue(afterExpiredOwner.paused)
        assertEquals(clock - 1_000L, afterExpiredOwner.pausedAt)

        // 4) Controle: marcas apenas 5 s no futuro (dentro da tolerância) não são puxadas de volta.
        fake.sent.clear()
        val slightAhead = clock + 5_000L
        db.dao().saveMessagingBinding(
            afterExpiredOwner.copy(
                paused = false,
                pausedAt = 0L,
                lastSeenAt = slightAhead,
                automationSince = slightAhead,
                lastProcessedAt = slightAhead,
            ),
        )
        assertNull(processor().process(batch(event("b2-small-skew", "oi", time = clock - 1_000L))))
        assertTrue(fake.sent.isEmpty())
        val afterSmall = requireNotNull(bindings.get(chat))
        assertEquals(slightAhead, afterSmall.lastSeenAt)
        assertEquals(slightAhead, afterSmall.automationSince)
        assertEquals(slightAhead, afterSmall.lastProcessedAt)
    }

    @Test fun `owner reply recorded with ahead clock stays silent when customer writes on real clock and resumes one hour later`() = runBlocking {
        val minute = 60_000L
        val realOwnerAt = clock
        var t = realOwnerAt + 3 * 60 * minute // relógio 3 h adiantado
        fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t })

        // Às 14:00 reais (relógio marcando 17:00), o dono responde o cliente.
        assertNull(proc().process(batch(event("ahead-owner-reply", "Já te respondo por aqui", own = true, time = t))))
        val afterOwner = requireNotNull(bindings.get(chat))
        assertTrue(afterOwner.paused)
        assertEquals(realOwnerAt + 3 * 60 * minute, afterOwner.pausedAt)
        assertTrue(fake.sent.isEmpty())

        // Relógio corrigido; às 14:05 reais o cliente continua o assunto (notificação traz só a mensagem dele).
        t = realOwnerAt + 5 * minute
        assertNull(proc().process(batch(event("real-client-1", "Tranquilo, fico esperando", time = t))))
        assertTrue("robô não pode responder por cima do dono 5 min depois", fake.sent.isEmpty())
        val afterFirstClient = requireNotNull(bindings.get(chat))
        assertTrue(afterFirstClient.paused)
        assertEquals("pausedAt deve ser corrigido para a hora certa", realOwnerAt + 5 * minute, afterFirstClient.pausedAt)

        // Às 14:25 o cliente escreve outra vez: continua calado e pausedAt não anda para a frente.
        t = realOwnerAt + 25 * minute
        assertNull(proc().process(batch(event("real-client-2", "Pode ser às 16h?", time = t))))
        assertTrue(fake.sent.isEmpty())
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals("pausedAt é corrigido uma única vez", realOwnerAt + 5 * minute, bindings.get(chat)!!.pausedAt)

        // 1 h depois da primeira mensagem com o relógio certo (15:05), o robô retoma e responde.
        t = realOwnerAt + 65 * minute
        assertEquals(SendResult.Sent, proc().process(batch(event("real-client-after-hour", "Oi", time = t))))
        val afterResume = requireNotNull(bindings.get(chat))
        assertFalse(afterResume.paused)
        assertEquals(0L, afterResume.pausedAt)
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().second.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `pull back of future marks still pauses for owner speech from 6 to 59 minutes ago in active, expired-pause and stale batches`() = runBlocking {
        val minute = 60_000L
        val farAhead = clock + 3 * 60 * minute
        val current = requireNotNull(bindings.get(chat))

        // 1) Lote ativo com marcas horas no futuro: fala do dono de 30 min atrás ainda pausa em vez de o robô responder por cima.
        db.dao().saveMessagingBinding(
            current.copy(
                paused = false,
                pausedAt = 0L,
                lastSeenAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val owner30m = event("pb-own-30m", "Pode deixar que eu resolvo", own = true, time = clock - 30 * minute)
        val clientFresh = event("pb-cli-fresh", "oi", own = false, time = clock - 1_000L)
        assertNull(processor().process(batch(owner30m, clientFresh)))
        assertTrue("fala do dono de 30 min atrás precisa calar o robô no lote do pull-back", fake.sent.isEmpty())
        val afterActive = requireNotNull(bindings.get(chat))
        assertTrue(afterActive.paused)
        assertEquals(clock - 30 * minute, afterActive.pausedAt)
        assertTrue("corte salvo em automationSince continua na janela de 5 min", afterActive.automationSince < clock - 5 * minute)
        assertTrue(hasInboundEvent("pb-own-30m"))

        // 2) Pausa já vencida com automationSince no futuro: fala do dono de 20 min atrás impede auto-resume e renova a pausa.
        fake.sent.clear()
        db.dao().saveMessagingBinding(
            afterActive.copy(
                paused = true,
                pausedAt = clock - 61 * minute,
                lastSeenAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val owner20m = event("pb-own-20m", "Já confirmo para você", own = true, time = clock - 20 * minute)
        val clientExp = event("pb-cli-exp", "oi", own = false, time = clock - 1_000L)
        assertNull(processor().process(batch(owner20m, clientExp)))
        assertTrue(fake.sent.isEmpty())
        val afterExpired = requireNotNull(bindings.get(chat))
        assertTrue(afterExpired.paused)
        assertEquals(clock - 20 * minute, afterExpired.pausedAt)

        // 3) Lote descartado (pauseForOwnerSpeechOfStaleBatch) com marcas no futuro: fala de 25 min atrás pausa a conversa.
        val staleChat = "wa:" + "9".repeat(64)
        db.dao().saveClient(ClientEntity("client-stale-pb", "Renato", ""))
        bindings.observe(staleChat, "Renato", clock - 120 * minute)
        assertTrue(bindings.link(staleChat, "client-stale-pb"))
        assertTrue(bindings.resume(staleChat, 0))
        db.dao().saveMessagingBinding(
            requireNotNull(bindings.get(staleChat)).copy(
                paused = false,
                pausedAt = 0L,
                lastSeenAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val staleOwner25m = event("pb-stale-own-25m", "Combinado, te espero", own = true, time = clock - 25 * minute)
        val staleBatch = OperationalBatch(
            staleChat,
            OperationalIdentitySource.SHORTCUT,
            "Renato",
            listOf(staleOwner25m, event("pb-stale-cli", "oi", own = false, time = clock - 1_000L)),
        )
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { clock }, snapshotCurrent = { false })
                .process(staleBatch),
        )
        val afterStale = requireNotNull(bindings.get(staleChat))
        assertTrue("lote descartado com marca futura precisa pausar pela fala do dono de 25 min atrás", afterStale.paused)
        assertEquals(clock - 25 * minute, afterStale.pausedAt)
        assertTrue(hasInboundEvent("pb-stale-own-25m"))

        // 3b) Lote descartado em conversa já pausada com pausedAt futuro: fala de 15 min atrás corrige pausedAt.
        db.dao().saveMessagingBinding(
            afterStale.copy(paused = true, pausedAt = farAhead, automationSince = farAhead),
        )
        val staleOwner15m = event("pb-stale-own-15m", "Mandei lá no seu WhatsApp", own = true, time = clock - 15 * minute)
        OperationalMessageProcessor(db, fake, { true }, now = { clock }).recordOwnerSpeechOfStaleBatch(
            OperationalBatch(staleChat, OperationalIdentitySource.SHORTCUT, "Renato", listOf(staleOwner15m)),
        )
        assertEquals(clock - 15 * minute, bindings.get(staleChat)!!.pausedAt)
    }

    @Test fun `pull back of future marks still ignores old customer message over 5 minutes and normal resume ignores older owner speech`() = runBlocking {
        val minute = 60_000L
        val farAhead = clock + 3 * 60 * minute
        val current = requireNotNull(bindings.get(chat))

        // 1) Mesmo com receivedAt fresco (dentro da fila de 30 min), mensagem antiga de cliente (> 5 min) segue bloqueada pelo pull-back.
        db.dao().saveMessagingBinding(
            current.copy(
                paused = false,
                pausedAt = 0L,
                lastSeenAt = farAhead,
                automationSince = farAhead,
                lastProcessedAt = farAhead,
            ),
        )
        val oldClient6m = event("pb-ctrl-old-6m", "oi antigo", own = false, time = clock - 6 * minute)
        assertNull(
            processor().process(
                batch(oldClient6m),
                receivedAt = mapOf(oldClient6m.eventKey to oldClient6m.timestamp + 1_000L),
            ),
        )
        assertTrue("mensagem de cliente de 6 min atrás não pode ser respondida após pull-back", fake.sent.isEmpty())
        assertNull(db.dao().outboxMessage("reply:pb-ctrl-old-6m"))
        assertFalse(bindings.get(chat)!!.paused)

        // 2) Relógio normal (sem pull-back): fala do dono anterior ao resume continua ignorada nos caminhos normal e stale.
        assertTrue(bindings.resume(chat, clock - 2 * minute))
        val ownBeforeResume = event("pb-ctrl-own-old", "Já falei antes", own = true, time = clock - 20 * minute)
        val clientAfterResume = event("pb-ctrl-cli-new", "oi", own = false, time = clock - 1_000L)
        assertNull(
            OperationalMessageProcessor(db, fake, { true }, now = { clock }, snapshotCurrent = { false })
                .process(batch(ownBeforeResume, clientAfterResume)),
        )
        assertFalse("fala anterior ao resume normal não pausa no caminho stale", bindings.get(chat)!!.paused)

        assertEquals(SendResult.Sent, processor().process(batch(ownBeforeResume, clientAfterResume)))
        assertFalse("fala anterior ao resume normal não pausa no caminho ativo", bindings.get(chat)!!.paused)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `stale owner speech cancels pending confirmation and records warning once`() = runBlocking {
        val settings = MessagingSettings(context, now = { clock }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            db.dao().saveClient(ClientEntity("client", "Diego Alves", ""))
            val slotStart = clock + 24 * 60 * 60_000L
            db.dao().insertAppointment(
                AppointmentEntity("apt-stale-own", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-stale-confirm", chat, "Horário confirmado", "confirm:ev-stale-confirm|a:apt-stale-own"),
            )
            val ownSpeech = event("own-stale-confirm", "Pode deixar que eu falo com ele", own = true, time = clock - 1_000L)
            val staleProcessor = OperationalMessageProcessor(db, fake, { true }, now = { clock }, settings = settings)

            staleProcessor.recordOwnerSpeechOfStaleBatch(batch(ownSpeech))

            assertTrue(bindings.get(chat)!!.paused)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-stale-confirm")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-stale-confirm"))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Diego Alves"))

            // Repetir o mesmo lote antigo não duplica o aviso.
            staleProcessor.recordOwnerSpeechOfStaleBatch(batch(ownSpeech))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `normal owner speech cancels pending confirmation and records warning once`() = runBlocking {
        var t = clock + 1_000L
        val settings = MessagingSettings(context, now = { t }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            db.dao().saveClient(ClientEntity("client", "Rafael Costa", ""))
            advanceSteps("own-warn-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            val repliesBefore = fake.sent.size
            var snapshotValid = true
            val confirmEvent = event("ev-own-confirm", "1", time = t)
            assertNull(
                OperationalMessageProcessor(
                    db = db,
                    adapter = fake,
                    enabled = { true },
                    now = { t },
                    settings = settings,
                    replyPacing = ReplyPacing { snapshotValid = false },
                    snapshotCurrent = { snapshotValid },
                ).process(batch(confirmEvent)),
            )
            assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("PENDING", db.dao().outboxMessage("reply:ev-own-confirm")?.state)
            assertEquals(repliesBefore, fake.sent.size)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            // Caminho normal (lote válido com fala do dono): pausa, cancela a confirmação PENDING e avisa o dono uma vez só.
            t += 1_000L
            val ownSpeech = event("own-normal-confirm", "Pode deixar que eu falo com você", own = true, time = t)
            val clientAfter = event("cli-normal-after", "valeu", time = t + 1L)
            t += 1L
            val proc = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)
            assertNull(proc.process(batch(ownSpeech, clientAfter)))

            assertTrue(bindings.get(chat)!!.paused)
            assertEquals("nenhuma mensagem ao cliente", repliesBefore, fake.sent.size)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-own-confirm")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-own-confirm"))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Rafael Costa"))

            // Repetir o lote não duplica o aviso.
            t += 1_000L
            assertNull(proc.process(batch(ownSpeech, clientAfter)))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)

            // Confirmação já avisada antes (mesmo depois de "Já conferi") não gera novo aviso.
            val chatWarned = "wa:" + "8".repeat(64)
            db.dao().saveClient(ClientEntity("client-warned", "Bruno Lima", ""))
            bindings.observe(chatWarned, "Bruno Lima", t - 10_000L)
            assertTrue(bindings.link(chatWarned, "client-warned"))
            assertTrue(bindings.resume(chatWarned, 0))
            val slotStart = t + 24 * 60 * 60_000L
            db.dao().insertAppointment(
                AppointmentEntity("apt-already-warned", "client-warned", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-already-warned", chatWarned, "Horário confirmado", "confirm:ev-already-warned|a:apt-already-warned"),
            )
            settings.recordDismissedConfirmationWarning("aviso anterior", t, listOf("reply:ev-already-warned"))
            settings.clearDismissedConfirmationWarnings()

            t += 1_000L
            val warnedBatch = OperationalBatch(
                chatWarned,
                OperationalIdentitySource.SHORTCUT,
                "Bruno Lima",
                listOf(event("own-already-warned", "Já te respondi aqui", own = true, time = t)),
            )
            assertNull(OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings).process(warnedBatch))
            assertTrue(bindings.get(chatWarned)!!.paused)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-already-warned")?.state)
            assertTrue("confirmação já avisada antes não repete o aviso", settings.dismissedConfirmationWarnings.isEmpty())
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `normal owner speech skips warning for cancelled booking, sent confirmation, blocked chat and does not duplicate on stale batch`() = runBlocking {
        var t = clock + 1_000L
        val settings = MessagingSettings(context, now = { t }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val slotStart = t + 24 * 60 * 60_000L
            fun proc(snapshotCurrent: suspend () -> Boolean = { true }) = OperationalMessageProcessor(
                db = db,
                adapter = fake,
                enabled = { true },
                now = { t },
                settings = settings,
                snapshotCurrent = snapshotCurrent,
            )

            // Controle positivo no caminho normal (prova o defeito).
            db.dao().saveClient(ClientEntity("client", "Lucas Prado", ""))
            db.dao().insertAppointment(
                AppointmentEntity("apt-own-pending", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-own-pending", chat, "Horário confirmado", "confirm:ev-own-pending|a:apt-own-pending"),
            )
            assertNull(proc().process(batch(event("own-pos", "Pode deixar comigo", own = true, time = t))))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-own-pending"))
            settings.clearDismissedConfirmationWarnings()

            // 1) Agendamento cancelado antes da fala do dono: não avisa.
            val chatCancelled = "wa:" + "1".repeat(64)
            db.dao().saveClient(ClientEntity("client-canc", "Tiago Nunes", ""))
            bindings.observe(chatCancelled, "Tiago Nunes", t - 10_000L)
            assertTrue(bindings.link(chatCancelled, "client-canc"))
            assertTrue(bindings.resume(chatCancelled, 0))
            db.dao().insertAppointment(
                AppointmentEntity("apt-own-canc", "client-canc", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-own-canc", chatCancelled, "Horário confirmado", "confirm:ev-own-canc|a:apt-own-canc"),
            )
            assertTrue(BookingStore(db).cancel("apt-own-canc"))
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-own-canc")?.state)
            t += 1_000L
            assertNull(
                proc().process(
                    OperationalBatch(
                        chatCancelled,
                        OperationalIdentitySource.SHORTCUT,
                        "Tiago Nunes",
                        listOf(event("own-canc", "Já cancelei aqui", own = true, time = t)),
                    ),
                ),
            )
            assertTrue(bindings.get(chatCancelled)!!.paused)
            assertTrue("agendamento cancelado não gera aviso", settings.dismissedConfirmationWarnings.isEmpty())

            // 2) Confirmação já enviada (SENT): não avisa.
            val chatSent = "wa:" + "2".repeat(64)
            db.dao().saveClient(ClientEntity("client-sent", "André Gomes", ""))
            bindings.observe(chatSent, "André Gomes", t - 10_000L)
            assertTrue(bindings.link(chatSent, "client-sent"))
            assertTrue(bindings.resume(chatSent, 0))
            db.dao().enqueue(
                OutboxEntity("reply:ev-own-sent", chatSent, "Horário confirmado", "confirm:ev-own-sent|a:apt-own-sent", state = "SENT", attempts = 1),
            )
            t += 1_000L
            assertNull(
                proc().process(
                    OperationalBatch(
                        chatSent,
                        OperationalIdentitySource.SHORTCUT,
                        "André Gomes",
                        listOf(event("own-sent", "Te espero lá", own = true, time = t)),
                    ),
                ),
            )
            assertTrue(bindings.get(chatSent)!!.paused)
            assertTrue("confirmação já enviada não gera aviso", settings.dismissedConfirmationWarnings.isEmpty())

            // 3) Conversa bloqueada: cancela fila pendente sem avisar.
            val chatBlocked = "wa:" + "3".repeat(64)
            db.dao().saveClient(ClientEntity("client-blk", "Vitor Melo", ""))
            bindings.observe(chatBlocked, "Vitor Melo", t - 10_000L)
            assertTrue(bindings.link(chatBlocked, "client-blk"))
            assertTrue(bindings.block(chatBlocked))
            db.dao().enqueue(
                OutboxEntity("reply:ev-own-blk", chatBlocked, "Horário confirmado", "confirm:ev-own-blk|a:apt-own-blk"),
            )
            t += 1_000L
            assertNull(
                proc().process(
                    OperationalBatch(
                        chatBlocked,
                        OperationalIdentitySource.SHORTCUT,
                        "Vitor Melo",
                        listOf(event("own-blk", "Ok", own = true, time = t)),
                    ),
                ),
            )
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-own-blk")?.state)
            assertTrue("conversa bloqueada nunca avisa", settings.dismissedConfirmationWarnings.isEmpty())

            // 4) StaleBatchException na checagem de unseenOwn: desfaz a transação e o caminho stale avisa uma única vez.
            val chatStale = "wa:" + "4".repeat(64)
            db.dao().saveClient(ClientEntity("client-stale", "Caio Rocha", ""))
            bindings.observe(chatStale, "Caio Rocha", t - 10_000L)
            assertTrue(bindings.link(chatStale, "client-stale"))
            assertTrue(bindings.resume(chatStale, 0))
            db.dao().insertAppointment(
                AppointmentEntity("apt-own-stale-tx", "client-stale", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-own-stale-tx", chatStale, "Horário confirmado", "confirm:ev-own-stale-tx|a:apt-own-stale-tx"),
            )
            t += 1_000L
            var snapshotChecks = 0
            assertNull(
                proc(snapshotCurrent = { ++snapshotChecks < 3 }).process(
                    OperationalBatch(
                        chatStale,
                        OperationalIdentitySource.SHORTCUT,
                        "Caio Rocha",
                        listOf(event("own-stale-tx", "Já te respondo", own = true, time = t)),
                    ),
                ),
            )
            assertEquals("abortou exatamente na checagem dentro de unseenOwn", 3, snapshotChecks)
            assertTrue(bindings.get(chatStale)!!.paused)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-own-stale-tx")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-own-stale-tx"))
            assertEquals("StaleBatchException não pode duplicar o aviso", 1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Caio Rocha"))
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    // ---- Bloqueio pelo nome novo com confirmação pendente na fila ---------------------------------------------------

    private suspend fun savePreBlockMarker(label: String, seed: String): String {
        val markerId = preBlockId(seed)
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = markerId,
                displayLabel = label,
                clientId = null,
                paused = true,
                lastSeenAt = 0L,
                blocked = true,
                pausedAt = 0L,
            ),
        )
        return markerId
    }

    private fun batchWithLabel(chatId: String, label: String, vararg events: OperationalEvent) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, label, events.toList())

    @Test fun `label block with pending confirmation cancels it, warns once with client name, never replies and does not repeat`() = runBlocking {
        var t = clock + 1_000L
        val settings = MessagingSettings(context, now = { t }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            db.dao().saveClient(ClientEntity("client", "Henrique Bastos", ""))
            advanceSteps("lbl-warn-", listOf("oi", "1", "1", "1", "1", "2"))
            assertEquals("REVIEW", db.dao().conversation(chat)?.step)

            val repliesBefore = fake.sent.size
            var snapshotValid = true
            val confirmAt = t
            val confirmEvent = event("ev-lbl-confirm", "1", time = confirmAt)
            assertNull(
                OperationalMessageProcessor(
                    db = db,
                    adapter = fake,
                    enabled = { true },
                    now = { t },
                    settings = settings,
                    replyPacing = ReplyPacing { snapshotValid = false },
                    snapshotCurrent = { snapshotValid },
                ).process(batch(confirmEvent)),
            )
            assertEquals(1, db.dao().appointments().first().count { it.status == "CONFIRMED" })
            assertEquals("PENDING", db.dao().outboxMessage("reply:ev-lbl-confirm")?.state)
            assertEquals(repliesBefore, fake.sent.size)
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            val markerId = savePreBlockMarker("Rodrigo", "contato-rodrigo")
            t += 2_000L
            val warnedAt = t
            val renamedBatch = batchWithLabel(chat, "Rodrigo", confirmEvent, event("ev-lbl-renamed", "Oi", time = t))
            val proc = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)

            assertNull(proc.process(renamedBatch))

            assertTrue(bindings.get(chat)!!.blocked)
            assertEquals("Rodrigo", bindings.get(chat)!!.displayLabel)
            assertNull("marcador sem cliente é consumido", bindings.get(markerId))
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-lbl-confirm")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-lbl-confirm"))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            val warning = settings.dismissedConfirmationWarnings.single()
            assertTrue("aviso traz o cliente certo: ${warning.message}", warning.message.contains("Henrique Bastos"))
            assertTrue(warning.message.contains("já foi gravada na agenda, mas não foi enviada"))
            assertEquals(warnedAt, warning.recordedAt)
            assertEquals("quem foi bloqueado não recebe mensagem", repliesBefore, fake.sent.size)

            // Repetir o mesmo lote e observar de novo não repete o aviso nem envia nada.
            t += 1_000L
            assertNull(proc.process(renamedBatch))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertEquals(warnedAt, settings.dismissedConfirmationWarnings.single().recordedAt)
            assertEquals(repliesBefore, fake.sent.size)

            assertEquals(1, settings.clearDismissedConfirmationWarnings())
            t += 1_000L
            assertNull(proc.process(renamedBatch))
            assertTrue("repetir o lote bloqueado após limpar o aviso não o reabre", settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals(repliesBefore, fake.sent.size)
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `label block warns using session client fallback and skips already warned confirmation`() = runBlocking {
        var t = clock + 1_000L
        val settings = MessagingSettings(context, now = { t }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val slotStart = t + 48 * 60 * 60_000L
            fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)

            // 1) Sem clientId no vínculo, mas com cliente na sessão: lê cliente e confirmação ANTES de apagar a sessão e avisa uma vez.
            val chatSess = "wa:" + "5".repeat(64)
            db.dao().saveClient(ClientEntity("client-sess", "Tiago Barros", ""))
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chatSess,
                    displayLabel = "Contato Sessão",
                    clientId = null,
                    paused = false,
                    lastSeenAt = t - 5_000L,
                    automationSince = t - 10_000L,
                    lastProcessedAt = t - 5_000L,
                ),
            )
            db.dao().saveConversation(
                ConversationSessionEntity(chatSess, "client-sess", "COMPLETE", null, null, null, null, false, t - 5_000L, "bk-lbl-sess"),
            )
            db.dao().insertAppointment(
                AppointmentEntity("apt-lbl-sess", "client-sess", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-lbl-sess", chatSess, "Horário confirmado", "confirm:ev-lbl-sess|a:apt-lbl-sess"),
            )
            savePreBlockMarker("Cláudio", "contato-claudio")

            assertNull(proc().process(batchWithLabel(chatSess, "Cláudio", event("ev-lbl-sess-msg", "Oi", time = t))))

            assertTrue(bindings.get(chatSess)!!.blocked)
            assertNull("sessão apagada no bloqueio", db.dao().conversation(chatSess))
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-lbl-sess")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-lbl-sess"))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Tiago Barros"))
            assertTrue(fake.sent.isEmpty())

            // 2) Confirmação PENDING já avisada antes (mesmo após "Já conferi") não avisa de novo ao bloquear pelo nome.
            settings.clearDismissedConfirmationWarnings()
            val chatWarned = "wa:" + "6".repeat(64)
            db.dao().saveClient(ClientEntity("client-lbl-warned", "Renato Viana", ""))
            bindings.observe(chatWarned, "Renato Antigo", t - 10_000L)
            assertTrue(bindings.link(chatWarned, "client-lbl-warned"))
            assertTrue(bindings.resume(chatWarned, 0))
            db.dao().insertAppointment(
                AppointmentEntity("apt-lbl-warned", "client-lbl-warned", "barber", "cut", slotStart + 3_600_000L, slotStart + 5_400_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-lbl-warned", chatWarned, "Horário confirmado", "confirm:ev-lbl-warned|a:apt-lbl-warned"),
            )
            settings.recordDismissedConfirmationWarning("aviso anterior", t, listOf("reply:ev-lbl-warned"))
            assertEquals(1, settings.clearDismissedConfirmationWarnings())
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-lbl-warned"))

            savePreBlockMarker("Sérgio", "contato-sergio")
            t += 1_000L
            assertNull(proc().process(batchWithLabel(chatWarned, "Sérgio", event("ev-lbl-warned-msg", "Oi", time = t))))

            assertTrue(bindings.get(chatWarned)!!.blocked)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-lbl-warned")?.state)
            assertTrue("confirmação já avisada não avisa de novo", settings.dismissedConfirmationWarnings.isEmpty())
            assertTrue(fake.sent.isEmpty())
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `label block skips warning when no pending confirmation exists, when already sent, when booking was cancelled, when rename does not block, or when transaction rolls back`() = runBlocking {
        var t = clock + 1_000L
        val settings = MessagingSettings(context, now = { t }).apply {
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        try {
            val slotStart = t + 48 * 60 * 60_000L
            fun proc() = OperationalMessageProcessor(db, fake, { true }, now = { t }, settings = settings)

            // Controle positivo (prova o defeito no código anterior).
            db.dao().saveClient(ClientEntity("client", "Fábio Lemos", ""))
            db.dao().insertAppointment(
                AppointmentEntity("apt-lbl-pos", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-lbl-pos", chat, "Horário confirmado", "confirm:ev-lbl-pos|a:apt-lbl-pos"),
            )
            savePreBlockMarker("Marcelo", "contato-marcelo")
            assertNull(proc().process(batchWithLabel(chat, "Marcelo", event("ev-lbl-pos-msg", "Oi", time = t))))
            assertTrue(bindings.get(chat)!!.blocked)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-lbl-pos")?.state)
            assertTrue(settings.isConfirmationWarningRecorded("reply:ev-lbl-pos"))
            assertEquals(1, settings.dismissedConfirmationWarnings.size)
            assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Fábio Lemos"))
            assertEquals(1, settings.clearDismissedConfirmationWarnings())

            // 1) Confirmação já enviada (SENT): bloqueia sem avisar e preserva SENT.
            val chatSent = "wa:" + "1".repeat(64)
            db.dao().saveClient(ClientEntity("client-lbl-sent", "Otávio Nunes", ""))
            bindings.observe(chatSent, "Otávio Antigo", t - 10_000L)
            assertTrue(bindings.link(chatSent, "client-lbl-sent"))
            assertTrue(bindings.resume(chatSent, 0))
            db.dao().enqueue(
                OutboxEntity("reply:ev-lbl-sent", chatSent, "Horário confirmado", "confirm:ev-lbl-sent|a:apt-lbl-sent", state = "SENT", attempts = 1),
            )
            savePreBlockMarker("Eduardo", "contato-eduardo")
            t += 1_000L
            assertNull(proc().process(batchWithLabel(chatSent, "Eduardo", event("ev-lbl-sent-msg", "Oi", time = t))))
            assertTrue(bindings.get(chatSent)!!.blocked)
            assertEquals("SENT", db.dao().outboxMessage("reply:ev-lbl-sent")?.state)
            assertFalse(settings.isConfirmationWarningRecorded("reply:ev-lbl-sent"))
            assertTrue("confirmação já enviada não gera aviso", settings.dismissedConfirmationWarnings.isEmpty())
            assertTrue(fake.sent.isEmpty())

            // 2) Sem confirmação pendente: resposta comum na fila e fila vazia bloqueiam sem avisar.
            val chatPlain = "wa:" + "2".repeat(64)
            db.dao().saveClient(ClientEntity("client-lbl-plain", "Igor Prado", ""))
            bindings.observe(chatPlain, "Igor Antigo", t - 10_000L)
            assertTrue(bindings.link(chatPlain, "client-lbl-plain"))
            assertTrue(bindings.resume(chatPlain, 0))
            db.dao().enqueue(OutboxEntity("reply:lbl-plain", chatPlain, "Escolha um serviço", "reply:lbl-plain"))
            savePreBlockMarker("Gustavo", "contato-gustavo")
            t += 1_000L
            assertNull(proc().process(batchWithLabel(chatPlain, "Gustavo", event("ev-lbl-plain-msg", "Oi", time = t))))
            assertTrue(bindings.get(chatPlain)!!.blocked)
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:lbl-plain")?.state)
            assertTrue("resposta comum não gera aviso de confirmação", settings.dismissedConfirmationWarnings.isEmpty())

            val chatEmpty = "wa:" + "3".repeat(64)
            bindings.observe(chatEmpty, "Vazio Antigo", t - 10_000L)
            savePreBlockMarker("Danilo", "contato-danilo")
            t += 1_000L
            assertNull(proc().process(batchWithLabel(chatEmpty, "Danilo", event("ev-lbl-empty-msg", "Oi", time = t))))
            assertTrue(bindings.get(chatEmpty)!!.blocked)
            assertTrue("fila vazia não gera aviso", settings.dismissedConfirmationWarnings.isEmpty())
            assertTrue(fake.sent.isEmpty())

            // 3) Horário cancelado antes via BookingStore: confirmação já foi cancelada e bloqueio pelo nome não avisa.
            val chatCancelled = "wa:" + "4".repeat(64)
            db.dao().saveClient(ClientEntity("client-lbl-canc", "Breno Costa", ""))
            bindings.observe(chatCancelled, "Breno Antigo", t - 10_000L)
            assertTrue(bindings.link(chatCancelled, "client-lbl-canc"))
            assertTrue(bindings.resume(chatCancelled, 0))
            db.dao().insertAppointment(
                AppointmentEntity("apt-lbl-canc", "client-lbl-canc", "barber", "cut", slotStart + 7_200_000L, slotStart + 9_000_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-lbl-canc", chatCancelled, "Horário confirmado", "confirm:ev-lbl-canc|a:apt-lbl-canc"),
            )
            assertTrue(BookingStore(db).cancel("apt-lbl-canc"))
            assertEquals("CANCELLED", db.dao().outboxMessage("reply:ev-lbl-canc")?.state)
            savePreBlockMarker("César", "contato-cesar")
            t += 1_000L
            assertNull(proc().process(batchWithLabel(chatCancelled, "César", event("ev-lbl-canc-msg", "Oi", time = t))))
            assertTrue(bindings.get(chatCancelled)!!.blocked)
            assertFalse(settings.isConfirmationWarningRecorded("reply:ev-lbl-canc"))
            assertTrue("horário já cancelado não gera aviso", settings.dismissedConfirmationWarnings.isEmpty())

            // 4) Mudança de rótulo SEM marcador de bloqueio: não bloqueia, envia a confirmação e não gera aviso.
            val chatFree = "wa:" + "7".repeat(64)
            db.dao().saveClient(ClientEntity("client-lbl-free", "Murilo Sales", ""))
            bindings.observe(chatFree, "Murilo Antigo", clock - 10_000L)
            assertTrue(bindings.link(chatFree, "client-lbl-free"))
            assertTrue(bindings.resume(chatFree, 0))
            advanceSteps("lbl-free-", listOf("oi", "1", "1", "1", "1", "2")) {
                batchWithLabel(chatFree, "Murilo Antigo", it)
            }
            assertEquals("REVIEW", db.dao().conversation(chatFree)?.step)
            fake.sent.clear()
            var freeSnapshotValid = true
            t += 1_000L
            val freeConfirmAt = t
            val freeConfirmEvent = event("ev-lbl-free-confirm", "1", time = freeConfirmAt)
            assertNull(
                OperationalMessageProcessor(
                    db = db,
                    adapter = fake,
                    enabled = { true },
                    now = { t },
                    settings = settings,
                    replyPacing = ReplyPacing { freeSnapshotValid = false },
                    snapshotCurrent = { freeSnapshotValid },
                ).process(batchWithLabel(chatFree, "Murilo Antigo", freeConfirmEvent)),
            )
            assertEquals("PENDING", db.dao().outboxMessage("reply:ev-lbl-free-confirm")?.state)
            t += 2_000L
            val freeResult = proc().process(
                batchWithLabel(chatFree, "Nome Sem Bloqueio", freeConfirmEvent, event("ev-lbl-free-hi", "Oi", time = t)),
            )
            assertEquals(SendResult.Sent, freeResult)
            assertFalse(bindings.get(chatFree)!!.blocked)
            assertEquals("Nome Sem Bloqueio", bindings.get(chatFree)!!.displayLabel)
            assertEquals("SENT", db.dao().outboxMessage("reply:ev-lbl-free-confirm")?.state)
            assertFalse(settings.isConfirmationWarningRecorded("reply:ev-lbl-free-confirm"))
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())

            // 5) Rollback na transação de observe: nada bloqueia, confirmação segue PENDING e nenhum aviso é gravado.
            val chatRollback = "wa:" + "8".repeat(64)
            db.dao().saveClient(ClientEntity("client-lbl-rb", "Vinícius Maia", ""))
            bindings.observe(chatRollback, "Vinícius Antigo", t - 10_000L)
            assertTrue(bindings.link(chatRollback, "client-lbl-rb"))
            assertTrue(bindings.resume(chatRollback, 0))
            db.dao().insertAppointment(
                AppointmentEntity("apt-lbl-rb", "client-lbl-rb", "barber", "cut", slotStart + 10_800_000L, slotStart + 12_600_000L, "CONFIRMED"),
            )
            db.dao().enqueue(
                OutboxEntity("reply:ev-lbl-rb", chatRollback, "Horário confirmado", "confirm:ev-lbl-rb|a:apt-lbl-rb"),
            )
            val markerRollback = savePreBlockMarker("Leandro", "contato-leandro")
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_label_block_cancel BEFORE UPDATE ON outbox BEGIN SELECT RAISE(ABORT, 'test rollback'); END",
            )
            try {
                t += 1_000L
                val thrown = runCatching {
                    proc().process(batchWithLabel(chatRollback, "Leandro", event("ev-lbl-rb-msg", "Oi", time = t)))
                }.exceptionOrNull()
                assertNotNull("a falha do banco interrompe a transação", thrown)
                assertFalse("o bloqueio voltou atrás", bindings.get(chatRollback)!!.blocked)
                assertNotNull("o marcador voltou atrás", bindings.get(markerRollback))
                assertEquals("a confirmação segue pendente", "PENDING", db.dao().outboxMessage("reply:ev-lbl-rb")?.state)
                assertFalse(settings.isConfirmationWarningRecorded("reply:ev-lbl-rb"))
                assertTrue("transação desfeita não avisa", settings.dismissedConfirmationWarnings.isEmpty())
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_label_block_cancel")
            }
        } finally {
            settings.setListenerConnected(false)
            settings.clearLocalData()
        }
    }

    @Test fun `label block still silences customer after small backward clock correction when message is newer than lastProcessedAt`() = runBlocking {
        val minute = 60_000L
        val realAt1000 = clock
        val aheadAt1005 = realAt1000 + 5 * minute
        val realAt1001 = realAt1000 + minute

        // 1. Celular 5 min adiantado (10:05); cliente escreve às 10:00 reais -> grava lastSeenAt 10:05 e lastProcessedAt 10:00.
        val firstResult = OperationalMessageProcessor(db, fake, { true }, now = { aheadAt1005 })
            .process(batchWithLabel(chat, "Cliente", event("skew-blk-1", "oi", time = realAt1000)))
        assertEquals(SendResult.Sent, firstResult)
        assertEquals(1, fake.sent.size)
        val afterFirst = requireNotNull(bindings.get(chat))
        assertEquals(aheadAt1005, afterFirst.lastSeenAt)
        assertEquals(realAt1000, afterFirst.lastProcessedAt)
        assertFalse(afterFirst.blocked)

        // 2. O relógio se corrige e o dono salva o contato com um nome bloqueado.
        val markerId = savePreBlockMarker("Carlos Bloqueado", "contato-carlos-skew")

        // 3. Cliente escreve às 10:01 (> lastProcessedAt), já com o nome bloqueado: bloqueia, mantém lastSeenAt e o robô não responde.
        val secondResult = OperationalMessageProcessor(db, fake, { true }, now = { realAt1001 })
            .process(batchWithLabel(chat, "Carlos Bloqueado", event("skew-blk-2", "1", time = realAt1001)))
        assertNull("robô não pode responder após bloqueio pelo nome com relógio atrás", secondResult)
        assertEquals(1, fake.sent.size)
        val blocked = requireNotNull(bindings.get(chat))
        assertTrue(blocked.blocked)
        assertTrue(blocked.paused)
        assertEquals(0L, blocked.pausedAt)
        assertEquals("Carlos Bloqueado", blocked.displayLabel)
        assertEquals("lastSeenAt não pode recuar", aheadAt1005, blocked.lastSeenAt)
        assertNull("marcador consumido", bindings.get(markerId))
        assertNull(db.dao().conversation(chat))
        assertNull(db.dao().outboxMessage("reply:skew-blk-2"))
        assertTrue(hasInboundEvent("skew-blk-2"))
    }
}
