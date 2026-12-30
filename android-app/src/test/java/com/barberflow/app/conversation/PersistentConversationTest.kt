package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import com.barberflow.app.messaging.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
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
class PersistentConversationTest {
    private lateinit var db: AppDatabase
    private lateinit var coordinator: PersistentConversationCoordinator
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val start = now + 60 * 60_000L
    private var event = 0
    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "conversation-test.db").build()

    @Before fun setUp() = runBlocking {
        context.deleteDatabase("conversation-test.db")
        db = open()
        coordinator = PersistentConversationCoordinator(db)
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }
    @After fun tearDown() { db.close(); context.deleteDatabase("conversation-test.db") }
    private suspend fun send(text: String, at: Long = now) = coordinator.process("e${event++}", "chat", "client", text, at)
    private suspend fun review() { listOf("oi", "1", "1", "1", "1", "2").forEach { send(it) } }

    @Test fun `confirmation atomically persists booking completed session and outbox`() = runBlocking {
        review()
        val result = send("1")
        assertEquals(Step.COMPLETE, result.session.step)
        assertTrue(result.reply!!.contains("confirmado", ignoreCase = true))
        val bookings = db.dao().appointments().first()
        assertEquals(1, bookings.size)
        assertEquals(result.bookingId, bookings.single().id)
        assertEquals(start, bookings.single().startsAtEpochMs)
        assertEquals(7, db.dao().outboxMessages().size)
        assertEquals(result.reply, db.dao().outboxMessage(result.outboxId!!)!!.body)
        assertEquals("COMPLETE", db.dao().conversation("chat")!!.step)
    }
    @Test fun `duplicate event cannot duplicate reservation or reply`() = runBlocking {
        review()
        val first = coordinator.process("confirm-event", "chat", "client", "1", now)
        val again = coordinator.process("confirm-event", "chat", "client", "1", now)
        assertTrue(again.duplicate)
        assertNull(again.reply)
        assertEquals(first.bookingId, again.bookingId)
        assertEquals(1, db.dao().appointments().first().size)
        assertEquals(7, db.dao().outboxMessages().size)
    }
    @Test fun `restart restores selected service professional and booking key`() = runBlocking {
        review()
        val key = db.dao().conversation("chat")!!.bookingKey
        db.close()
        db = open()
        coordinator = PersistentConversationCoordinator(db)
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals(key, confirmed.bookingId)
    }
    @Test fun `conflict returns to time without success or second reservation`() = runBlocking {
        review()
        assertTrue(BookingStore(db).reserve(AppointmentEntity("other", "client", "barber", "cut", start, start + 30 * 60_000, "CONFIRMED")))
        val result = send("1")
        assertEquals(Step.TIME, result.session.step)
        assertFalse(result.reply!!.contains("confirmado", ignoreCase = true))
        assertEquals(1, db.dao().appointments().first().size)
    }
    @Test fun `outbox insertion failure rolls back reservation state and inbound dedupe`() = runBlocking {
        review()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_reply BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT, 'test rollback'); END")
        try {
            coordinator.process("confirm-event", "chat", "client", "1", now)
            fail("Expected transaction failure")
        } catch (_: android.database.sqlite.SQLiteException) { }
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals("REVIEW", db.dao().conversation("chat")!!.step)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_reply")
        assertEquals(Step.COMPLETE, coordinator.process("confirm-event", "chat", "client", "1", now).session.step)
    }
    @Test fun `paused and human sessions send nothing until operator resumes`() = runBlocking {
        assertNull(coordinator.process("paused", "chat", "client", "oi", now, paused = true).reply)
        assertTrue(db.dao().outboxMessages().isEmpty())
        send("atendente")
        val count = db.dao().outboxMessages().size
        assertNull(send("menu", now + 60 * 60_000).reply)
        assertEquals(count, db.dao().outboxMessages().size)
        assertTrue(coordinator.resume("chat", now + 60 * 60_000))
        assertTrue(send("oi", now + 60 * 60_000).reply!!.contains("1️⃣ *Agendar horário*"))
        send("1", now + 60 * 60_000)
        assertEquals(Step.PROFESSIONAL, send("1", now + 60 * 60_000).session.step)
    }
    @Test fun `missing settings default to paused for processing and dispatch`() = runBlocking {
        db.openHelper.writableDatabase.execSQL("DELETE FROM bot_settings")
        val result = send("oi")
        assertEquals(Step.START, result.session.step)
        assertNull(result.reply)
        assertTrue(db.dao().outboxMessages().isEmpty())
        db.dao().enqueue(OutboxEntity("reply", "chat", "Olá", "reply"))
        val fake = FakeMessagingAdapter()
        assertNull(OutboxDispatcher(db, fake).dispatch("reply"))
        assertTrue(fake.sent.isEmpty())
    }
    @Test fun `persisted global pause prevents confirmation even when caller omits paused flag`() = runBlocking {
        review()
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        val result = send("1")
        assertEquals(Step.REVIEW, result.session.step)
        assertNull(result.reply)
        assertTrue(db.dao().appointments().first().isEmpty())
        assertEquals(6, db.dao().outboxMessages().size)
    }
    @Test fun `invalid service and professional inputs cannot advance`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut2", "Corte", 45, 2500))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut2"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut2"))
        send("oi")
        send("1")
        assertEquals(Step.SERVICE, send("Corte").session.step)
        assertEquals(Step.SERVICE, send("99").session.step)
        assertEquals(Step.PROFESSIONAL, send("1").session.step)
        assertEquals(Step.PROFESSIONAL, send("unknown").session.step)
        assertEquals(Step.PROFESSIONAL, send("99").session.step)
    }
    @Test fun `past date and past time are not offered and typed values are rejected with business timezone`() = runBlocking {
        listOf("oi", "1", "1").forEach { send(it) }
        val dates = send("1")
        assertEquals(Step.DATE, dates.session.step)
        assertFalse(dates.reply!!.contains("15/09"))
        assertEquals(Step.DATE, send("15/09").session.step)
        val times = send("1")
        assertEquals(Step.TIME, times.session.step)
        assertFalse(times.reply!!.contains("08:00"))
        assertEquals(Step.TIME, send("08:00").session.step)
    }
    @Test fun `expired session clears selections and offers new menu`() = runBlocking {
        review()
        val result = send("1", now + 31 * 60_000)
        assertEquals(Step.SERVICE, result.session.step)
        assertNull(result.session.service)
        assertTrue(db.dao().appointments().first().isEmpty())
    }
    @Test fun `any professional chooses available registered professional`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))
        db.dao().saveTimeBlock(TimeBlockEntity("off", "barber", start, start + 60 * 60_000, "Folga"))
        // Profissionais: 1=João, 2=Pedro, 3=Qualquer disponível; horários: 1=09:30, 2=10:00 (start).
        listOf("oi", "1", "1", "3", "1", "2", "1").forEach { send(it) }
        assertEquals("barber2", db.dao().appointments().first().single().professionalId)
    }
    @Test fun `dispatcher claims persisted reply and never sends twice`() = runBlocking {
        db.dao().enqueue(OutboxEntity("reply", "chat", "Olá", "reply"))
        val fake = FakeMessagingAdapter()
        val dispatcher = OutboxDispatcher(db, fake)
        assertEquals(SendResult.Sent, dispatcher.dispatch("reply"))
        assertNull(dispatcher.dispatch("reply"))
        assertEquals(1, fake.sent.size)
        assertEquals("SENT", db.dao().outboxMessage("reply")!!.state)
        assertEquals(1, db.dao().outboxMessage("reply")!!.attempts)
    }
    @Test fun `new transition cancels obsolete pending replies but duplicate event does not`() = runBlocking {
        val first = send("oi")
        val second = send("1")
        assertEquals("CANCELLED", db.dao().outboxMessage(first.outboxId!!)!!.state)
        assertEquals("PENDING", db.dao().outboxMessage(second.outboxId!!)!!.state)
        coordinator.process("e1", "chat", "client", "1", now)
        assertEquals("PENDING", db.dao().outboxMessage(second.outboxId)!!.state)
        val fake = FakeMessagingAdapter()
        assertNull(OutboxDispatcher(db, fake).dispatch(first.outboxId))
        assertTrue(fake.sent.isEmpty())
    }
    @Test fun `human handoff cancels pending without unreachable acknowledgement`() = runBlocking {
        val pending = send("oi")
        val result = send("atendente")
        assertEquals(Step.HUMAN, result.session.step)
        assertNull(result.reply)
        assertNull(result.outboxId)
        assertEquals("CANCELLED", db.dao().outboxMessage(pending.outboxId!!)!!.state)
        assertTrue(db.dao().pendingOutboxForConversation("chat").isEmpty())
    }
    @Test fun `operator resume cancels pending and preserves nonpending delivery evidence`() = runBlocking {
        send("atendente")
        for (state in listOf("PENDING", "UNCERTAIN", "SENT", "FAILED")) {
            db.dao().enqueue(OutboxEntity(state, "chat", "Olá", state, state))
        }
        assertTrue(coordinator.resume("chat", now))
        assertEquals("CANCELLED", db.dao().outboxMessage("PENDING")!!.state)
        for (state in listOf("UNCERTAIN", "SENT", "FAILED")) assertEquals(state, db.dao().outboxMessage(state)!!.state)
    }
    @Test fun `paused process cancels already queued reply`() = runBlocking {
        val first = send("oi")
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        send("1")
        assertEquals("CANCELLED", db.dao().outboxMessage(first.outboxId!!)!!.state)
        assertTrue(db.dao().pendingOutboxForConversation("chat").isEmpty())
    }
    @Test fun `menu and timeout replace old pending reply`() = runBlocking {
        val first = send("oi")
        val menu = send("menu")
        assertEquals("CANCELLED", db.dao().outboxMessage(first.outboxId!!)!!.state)
        val expired = send("1", now + 31 * 60_000)
        assertEquals("CANCELLED", db.dao().outboxMessage(menu.outboxId!!)!!.state)
        assertEquals(listOf(expired.outboxId), db.dao().pendingOutboxForConversation("chat").map { it.id })
    }
    @Test fun `outbox conversation query is bounded newest first and excludes others`() = runBlocking {
        repeat(4) { db.dao().enqueue(OutboxEntity("r$it", "chat", "Olá", "r$it")) }
        db.dao().enqueue(OutboxEntity("other", "other-chat", "Olá", "other"))
        assertEquals(listOf("r3", "r2"), db.dao().outboxForConversation("chat", 2).map { it.id })
        assertTrue(db.dao().outboxForConversation("chat", -1).isEmpty())
        db.dao().cancelAllPendingOutbox()
        assertTrue(db.dao().pendingOutboxForConversation("chat").isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("other")!!.state)
    }
    @Test fun `operational gate blocks confirmation independently of simulator switch`() = runBlocking {
        review()
        val operational = PersistentConversationCoordinator(db, pauseGate = { true })
        val result = operational.process("operational-confirm", "chat", "client", "1", now)
        assertNull(result.reply)
        assertEquals(Step.REVIEW, result.session.step)
        assertTrue(db.dao().appointments().first().isEmpty())
    }
    @Test fun `simulator pause does not override separately authorized operational mode`() = runBlocking {
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        val operational = PersistentConversationCoordinator(db, pauseGate = { false })
        val result = operational.process("operational-start", "chat", "client", "oi", now)
        assertNotNull(result.reply)
        val fake = FakeMessagingAdapter()
        assertEquals(SendResult.Sent, OutboxDispatcher(db, fake, pauseGate = { false }).dispatch(result.outboxId!!))
        assertEquals(1, fake.sent.size)
    }
    @Test fun `revocation after claim cancels reply without sending`() = runBlocking {
        db.dao().enqueue(OutboxEntity("reply", "chat", "Olá", "reply"))
        var checks = 0
        val fake = FakeMessagingAdapter()
        val dispatcher = OutboxDispatcher(db, fake, pauseGate = { ++checks > 1 })
        assertNull(dispatcher.dispatch("reply"))
        assertEquals(2, checks)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply")!!.state)
        assertNull(dispatcher.dispatch("reply"))
    }
    @Test fun `failed send retains reply with failed state`() = runBlocking {
        db.dao().enqueue(OutboxEntity("reply", "chat", "Olá", "reply"))
        assertTrue(OutboxDispatcher(db, FakeMessagingAdapter(fail = true)).dispatch("reply") is SendResult.Failed)
        assertEquals("FAILED", db.dao().outboxMessage("reply")!!.state)
    }
    @Test fun `proven unavailable retries with bounded backoff but not before due time`() = runBlocking {
        db.dao().enqueue(OutboxEntity("retry", "chat", "Olá", "retry"))
        var time = 1000L
        var sends = 0
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult { sends++; return SendResult.Unavailable("Sem ação") }
        }
        val dispatcher = OutboxDispatcher(db, adapter, retryUnavailable = true, now = { time })
        assertTrue(dispatcher.dispatch("retry") is SendResult.Unavailable)
        assertEquals("PENDING", db.dao().outboxMessage("retry")!!.state)
        time = 1999
        assertNull(dispatcher.dispatch("retry"))
        time = 2000
        assertTrue(dispatcher.dispatch("retry") is SendResult.Unavailable)
        time = 6999
        assertNull(dispatcher.dispatch("retry"))
        time = 7000
        assertTrue(dispatcher.dispatch("retry") is SendResult.Unavailable)
        assertEquals("FAILED", db.dao().outboxMessage("retry")!!.state)
        time = 100000
        assertNull(dispatcher.dispatch("retry"))
        assertEquals(3, sends)
    }
    @Test fun `retry option cannot replay an uncertain or explicit failed send`() = runBlocking {
        for (throws in listOf(false, true)) {
            val id = "failure:$throws"
            db.dao().enqueue(OutboxEntity(id, "chat", "Olá", id))
            var sends = 0
            val adapter = object : MessagingAdapter {
                override suspend fun send(conversationId: String, body: String): SendResult {
                    sends++
                    if (throws) throw IllegalStateException("Uncertain effect")
                    return SendResult.Failed("Failed")
                }
            }
            val dispatcher = OutboxDispatcher(db, adapter, retryUnavailable = true)
            assertTrue(dispatcher.dispatch(id) is SendResult.Failed)
            assertNull(dispatcher.dispatch(id))
            assertEquals(1, sends)
            assertEquals(if (throws) "UNCERTAIN" else "FAILED", db.dao().outboxMessage(id)!!.state)
        }
    }
    @Test fun `dispatcher respects global pause even for already queued replies`() = runBlocking {
        db.dao().enqueue(OutboxEntity("reply", "chat", "Olá", "reply"))
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        val fake = FakeMessagingAdapter()
        assertNull(OutboxDispatcher(db, fake).dispatch("reply"))
        assertTrue(fake.sent.isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply")!!.state)
    }
    @Test fun `uncertain send remains claimed and cannot be replayed after restart`() = runBlocking {
        db.dao().enqueue(OutboxEntity("reply", "chat", "Olá", "reply"))
        val throwing = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult = throw IllegalStateException("connection lost")
        }
        OutboxDispatcher(db, throwing).dispatch("reply")
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply")!!.state)
        db.close()
        db = open()
        val fake = FakeMessagingAdapter()
        assertNull(OutboxDispatcher(db, fake).dispatch("reply"))
        assertTrue(fake.sent.isEmpty())
    }
    @Test fun `simulator direct coordinator marks confirmation rows and dispatches cleanly without breaking`() = runBlocking {
        review()
        val booked = coordinator.process("sim-book-confirm", "chat", "client", "1", now)
        assertEquals(Step.COMPLETE, booked.session.step)
        val bookRow = requireNotNull(db.dao().outboxMessage("reply:sim-book-confirm"))
        assertEquals("confirm:sim-book-confirm|a:${requireNotNull(booked.bookingId)}", bookRow.deduplicationKey)
        assertEquals("PENDING", bookRow.state)

        // Follow-up message does not cancel pending confirmation; simulator dispatches pending rows in order.
        val thanks = coordinator.process("sim-thanks", "chat", "client", "obrigado", now)
        assertEquals("PENDING", db.dao().outboxMessage("reply:sim-book-confirm")?.state)
        assertEquals("reply:sim-thanks", db.dao().outboxMessage(thanks.outboxId!!)?.deduplicationKey)
        val fake = FakeMessagingAdapter()
        val dispatcher = OutboxDispatcher(db, fake)
        db.dao().pendingOutboxForConversation("chat").forEach { dispatcher.dispatch(it.id) }
        assertEquals(2, fake.sent.size)
        assertTrue("Confirmação deve sair primeiro no simulador", fake.sent.first().second.contains("confirmado", ignoreCase = true))
        assertEquals("SENT", db.dao().outboxMessage("reply:sim-book-confirm")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:sim-thanks")?.state)

        // Reschedule confirmation also gets confirm: deduplicationKey.
        listOf("menu", "2", "1", "1", "1", "2").forEach { send(it) }
        val rescheduled = coordinator.process("sim-resched-confirm", "chat", "client", "1", now)
        assertEquals(Step.COMPLETE, rescheduled.session.step)
        assertEquals("confirm:sim-resched-confirm|a:${requireNotNull(rescheduled.bookingId)}", db.dao().outboxMessage("reply:sim-resched-confirm")?.deduplicationKey)
        db.dao().pendingOutboxForConversation("chat").forEach { dispatcher.dispatch(it.id) }

        // Cancellation confirmation also gets confirm: deduplicationKey.
        listOf("menu", "2", "1", "2").forEach { send(it) }
        val cancelled = coordinator.process("sim-cancel-confirm", "chat", "client", "1", now)
        assertEquals(Step.COMPLETE, cancelled.session.step)
        assertEquals("confirm:sim-cancel-confirm|a:${requireNotNull(cancelled.bookingId)}", db.dao().outboxMessage("reply:sim-cancel-confirm")?.deduplicationKey)
        db.dao().pendingOutboxForConversation("chat").forEach { dispatcher.dispatch(it.id) }

        // Failed booking attempt (slot conflict) must NOT be marked with confirm:.
        listOf("menu", "1", "1", "1", "1", "2").forEach { send(it) }
        assertTrue(BookingStore(db).reserve(AppointmentEntity("busy-slot", "client", "barber", "cut", start, start + 30 * 60_000, "CONFIRMED")))
        val conflict = coordinator.process("sim-conflict", "chat", "client", "1", now)
        assertEquals(Step.TIME, conflict.session.step)
        assertEquals("reply:sim-conflict", db.dao().outboxMessage("reply:sim-conflict")?.deduplicationKey)
    }
    @Test fun `pause human handoff resume and cancelOutboxById cancel pending confirmations cleanly`() = runBlocking {
        // 1) Operator resume cancels pending confirmation.
        review()
        val c1 = coordinator.process("c-resume", "chat", "client", "1", now)
        assertEquals("confirm:c-resume|a:${requireNotNull(c1.bookingId)}", db.dao().outboxMessage("reply:c-resume")?.deduplicationKey)
        assertEquals(1, db.dao().pendingConfirmations("chat").size)
        assertTrue(coordinator.resume("chat", now))
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c-resume")?.state)
        assertTrue(db.dao().pendingConfirmations("chat").isEmpty())
        assertTrue(BookingStore(db).cancel(requireNotNull(c1.bookingId)))

        // 2) Global pause cancels pending confirmation on subsequent inbound event.
        review()
        val c2 = coordinator.process("c-pause", "chat", "client", "1", now)
        assertEquals(1, db.dao().pendingConfirmations("chat").size)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        send("oi")
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c-pause")?.state)
        assertTrue(db.dao().pendingConfirmations("chat").isEmpty())
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        assertTrue(BookingStore(db).cancel(requireNotNull(c2.bookingId)))

        // 3) Human handoff cancels pending confirmation.
        send("menu")
        listOf("1", "1", "1", "1", "2").forEach { send(it) }
        coordinator.process("c-human", "chat", "client", "1", now)
        assertEquals(1, db.dao().pendingConfirmations("chat").size)
        assertEquals(Step.HUMAN, send("atendente").session.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c-human")?.state)
        assertTrue(db.dao().pendingConfirmations("chat").isEmpty())

        // 4) cancelOutboxById cancels only the targeted PENDING row.
        db.dao().enqueue(OutboxEntity("p1", "other", "A", "confirm:p1", "PENDING"))
        db.dao().enqueue(OutboxEntity("p2", "other", "B", "reply:p2", "PENDING"))
        db.dao().enqueue(OutboxEntity("s1", "other", "C", "confirm:s1", "SENT"))
        assertEquals(1, db.dao().cancelOutboxById("p1"))
        assertEquals(0, db.dao().cancelOutboxById("s1"))
        assertEquals("CANCELLED", db.dao().outboxMessage("p1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("p2")?.state)
        assertEquals("SENT", db.dao().outboxMessage("s1")?.state)
    }
    @Test fun `expired session still hands off to human when client asks for atendente`() = runBlocking {
        listOf("atendente", "falar com atendente").forEachIndexed { index, phrase ->
            val chat = "expired-human-$index"
            val initial = coordinator.process("exp-init-$index", chat, "client", "oi", now)
            assertEquals(Step.SERVICE, initial.session.step)
            assertNotNull(initial.outboxId)

            val handoff = coordinator.process("exp-human-$index", chat, "client", phrase, now + 31 * 60_000L)
            assertEquals(Step.HUMAN, handoff.session.step)
            assertNull(handoff.reply)
            assertNull(handoff.outboxId)
            assertEquals("HUMAN", db.dao().conversation(chat)?.step)
            assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())

            val followUp = coordinator.process("exp-after-$index", chat, "client", "oi", now + 32 * 60_000L)
            assertEquals(Step.HUMAN, followUp.session.step)
            assertNull(followUp.reply)
        }
    }

    @Test fun `defer gate after claim unclaims outbox back to pending with same attempts without sending`() = runBlocking {
        db.dao().enqueue(OutboxEntity("confirm-defer", "chat", "Horário confirmado", "confirm:defer", state = "PENDING", attempts = 1))
        var deferChecks = 0
        val fake = FakeMessagingAdapter()
        val deferredDispatcher = OutboxDispatcher(
            db = db,
            adapter = fake,
            pauseGate = { false },
            deferGate = { ++deferChecks > 1 },
        )
        assertNull(deferredDispatcher.dispatch("confirm-defer"))
        assertEquals(2, deferChecks)
        assertTrue(fake.sent.isEmpty())
        val afterUnclaim = requireNotNull(db.dao().outboxMessage("confirm-defer"))
        assertEquals("PENDING", afterUnclaim.state)
        assertEquals(1, afterUnclaim.attempts)

        val readyDispatcher = OutboxDispatcher(db = db, adapter = fake, pauseGate = { false }, deferGate = { false })
        assertEquals(SendResult.Sent, readyDispatcher.dispatch("confirm-defer"))
        assertEquals(1, fake.sent.size)
        val afterSend = requireNotNull(db.dao().outboxMessage("confirm-defer"))
        assertEquals("SENT", afterSend.state)
        assertEquals(2, afterSend.attempts)
    }

    @Test fun `acknowledgeUncertainOutbox marks uncertain as failed without touching other states or resending`() = runBlocking {
        db.dao().enqueue(OutboxEntity("u1", "chat", "Msg 1", "confirm:u1", state = "UNCERTAIN", attempts = 1))
        db.dao().enqueue(OutboxEntity("u2", "chat", "Msg 2", "reply:u2", state = "UNCERTAIN", attempts = 2))
        db.dao().enqueue(OutboxEntity("p1", "chat", "Msg 3", "reply:p1", state = "PENDING", attempts = 0))
        db.dao().enqueue(OutboxEntity("s1", "chat", "Msg 4", "reply:s1", state = "SENT", attempts = 1))
        db.dao().enqueue(OutboxEntity("f1", "chat", "Msg 5", "reply:f1", state = "FAILED", attempts = 3))
        db.dao().enqueue(OutboxEntity("c1", "chat", "Msg 6", "reply:c1", state = "CANCELLED", attempts = 0))

        assertEquals(2, db.dao().acknowledgeUncertainOutbox())
        assertEquals("FAILED", db.dao().outboxMessage("u1")?.state)
        assertEquals("FAILED", db.dao().outboxMessage("u2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("p1")?.state)
        assertEquals("SENT", db.dao().outboxMessage("s1")?.state)
        assertEquals("FAILED", db.dao().outboxMessage("f1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("c1")?.state)

        // Nunca reenvia item conferido.
        val fake = FakeMessagingAdapter()
        assertNull(OutboxDispatcher(db, fake, pauseGate = { false }).dispatch("u1"))
        assertNull(OutboxDispatcher(db, fake, pauseGate = { false }).dispatch("u2"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test(timeout = 30_000) fun `dispatcher defers and unclaims without sending while data maintenance is active`() = runBlocking {
        withTimeout(10_000) {
            db.dao().enqueue(OutboxEntity("maint-before", "chat", "Horário confirmado", "confirm:maint-before|a:a1"))
            db.dao().enqueue(OutboxEntity("maint-after-claim", "chat", "Horário confirmado", "confirm:maint-after-claim|a:a2"))
            val fake = FakeMessagingAdapter()

            // 1) Manutenção já ativa antes do dispatch: não reivindica nem envia.
            val entered1 = CompletableDeferred<Unit>()
            val release1 = CompletableDeferred<Unit>()
            val maint1 = async(Dispatchers.IO) {
                DataMaintenanceLock.withMaintenance {
                    entered1.complete(Unit)
                    release1.await()
                }
            }
            try {
                entered1.await()
                assertTrue(DataMaintenanceLock.isMaintenanceActive)
                assertNull(OutboxDispatcher(db, fake, pauseGate = { false }).dispatch("maint-before"))
                assertTrue(fake.sent.isEmpty())
                val row1 = requireNotNull(db.dao().outboxMessage("maint-before"))
                assertEquals("PENDING", row1.state)
                assertEquals(0, row1.attempts)
            } finally {
                release1.complete(Unit)
                maint1.await()
            }

            // 2) Manutenção fica ativa após claimOutbox: desfaz claim (unclaim) e não envia.
            val release2 = CompletableDeferred<Unit>()
            var maint2: kotlinx.coroutines.Deferred<Unit>? = null
            var checks = 0
            try {
                val dispatcher = OutboxDispatcher(
                    db = db,
                    adapter = fake,
                    pauseGate = { false },
                    deferGate = {
                        if (++checks == 2) {
                            val started = CompletableDeferred<Unit>()
                            maint2 = async(Dispatchers.IO) {
                                DataMaintenanceLock.withMaintenance {
                                    started.complete(Unit)
                                    release2.await()
                                }
                            }
                            started.await()
                        }
                        false
                    },
                )
                assertNull(dispatcher.dispatch("maint-after-claim"))
                assertEquals(2, checks)
                assertTrue(fake.sent.isEmpty())
                val row2 = requireNotNull(db.dao().outboxMessage("maint-after-claim"))
                assertEquals("PENDING", row2.state)
                assertEquals(0, row2.attempts)
            } finally {
                release2.complete(Unit)
                maint2?.await()
            }
        }
    }

    @Test(timeout = 30_000)
    fun `cancellation after Sent still records SENT`() = runBlocking {
        db.dao().enqueue(OutboxEntity("cancel-sent", "chat", "Olá", "cancel-sent"))
        lateinit var dispatchJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                // O serviço é cancelado logo depois que o envio já saiu, antes de gravar SENT.
                dispatchJob.cancel()
                return SendResult.Sent
            }
        }
        dispatchJob = launch(start = CoroutineStart.LAZY) {
            OutboxDispatcher(db, cancellingAdapter, pauseGate = { false }).dispatch("cancel-sent")
        }
        dispatchJob.start()
        withTimeout(10_000L) { dispatchJob.join() }
        assertEquals("SENT", db.dao().outboxMessage("cancel-sent")?.state)
    }
}
