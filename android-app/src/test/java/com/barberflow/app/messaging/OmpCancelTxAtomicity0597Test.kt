package com.barberflow.app.messaging

import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.OutboxEntity
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Garante atomicidade transacional nos cancelamentos múltiplos de `outbox` em
 * [OperationalMessageProcessor]: falha SQLite no 2º item reverte o 1º para `PENDING`,
 * sem cancelamento parcial nem aviso falso em [MessagingSettings].
 */
class OmpCancelTxAtomicity0597Test : BarberWaitingTestBase() {
    private suspend fun seedConfirmation(eventId: String, appointmentId: String, offsetHours: Long) {
        val startsAt = clock + offsetHours * 3_600_000L
        db.dao().insertAppointment(
            AppointmentEntity(appointmentId, "client", "barber", "cut", startsAt, startsAt + 1_800_000L, "CONFIRMED"),
        )
        db.dao().insertEvent(InboundEventEntity(eventId, clock))
        db.dao().enqueue(
            OutboxEntity("reply:$eventId", chat, "Horário confirmado $eventId", "confirm:$eventId|a:$appointmentId"),
        )
    }

    private suspend fun saveLastProcessedAt(at: Long = clock) {
        db.dao().saveMessagingBinding(requireNotNull(bindings.get(chat)).copy(lastProcessedAt = at))
    }

    private fun processor(
        adapter: MessagingAdapter = gated,
        pacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
        notificationDismissed: suspend () -> Boolean = { false },
    ) = OperationalMessageProcessor(
        db = db,
        adapter = adapter,
        enabled = { !settings.paused },
        now = { t },
        onDispatch = { expected = it },
        settings = settings,
        replyPacing = pacing,
        snapshotCurrent = snapshotCurrent,
        notificationDismissed = notificationDismissed,
    )

    private suspend fun withCancelAbortTrigger(
        triggerName: String,
        targetOutboxId: String,
        block: suspend () -> Unit,
    ) {
        val sql = "CREATE TRIGGER $triggerName BEFORE UPDATE ON outbox " +
            "WHEN NEW.id = '$targetOutboxId' AND NEW.state = 'CANCELLED' " +
            "BEGIN SELECT RAISE(ABORT, 'test rollback'); END"
        db.openHelper.writableDatabase.execSQL(sql)
        try {
            block()
        } finally {
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS $triggerName")
        }
    }

    @Test(timeout = 30_000) fun `cancelRemainingItems rolls back first confirmation and records no warning when second update aborts`() = runBlocking {
        seedConfirmation("c1", "apt-c1", 1)
        seedConfirmation("c2", "apt-c2", 2)
        saveLastProcessedAt()

        val replayBatch = batch(event("c1", "1", clock), event("c2", "1", clock))
        val target = processor(pacing = ReplyPacing { settings.paused = true })

        withCancelAbortTrigger("fail_cancel_remaining_c2", "reply:c2") {
            val thrown = runCatching { target.process(replayBatch) }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:c1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:c2")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:c1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:c2"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancelRemainingItems commits all confirmations and records warning when no error occurs`() = runBlocking {
        seedConfirmation("ck1", "apt-ck1", 1)
        seedConfirmation("ck2", "apt-ck2", 2)
        saveLastProcessedAt()

        val replayBatch = batch(event("ck1", "1", clock), event("ck2", "1", clock))
        val result = processor(pacing = ReplyPacing { settings.paused = true }).process(replayBatch)

        assertNull(result)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ck1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ck2")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ck1"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:ck2"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000) fun `recordDismissedConfirmationIfNeeded with multiple confirmations rolls back first row and records no warning`() = runBlocking {
        seedConfirmation("d1", "apt-d1", 1)
        seedConfirmation("d2", "apt-d2", 2)
        saveLastProcessedAt()

        var valid = true
        val replayBatch = batch(event("d1", "1", clock), event("d2", "1", clock))
        val target = processor(
            pacing = ReplyPacing { valid = false },
            snapshotCurrent = { valid },
            notificationDismissed = { true },
        )

        withCancelAbortTrigger("fail_dismissed_d2", "reply:d2") {
            val thrown = runCatching { target.process(replayBatch) }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:d1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:d2")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:d1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:d2"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `recordDismissedConfirmationIfNeeded with combined notice confirmationIds rolls back first row and records no warning`() = runBlocking {
        db.dao().saveConversation(ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock, "bk-n"))
        seedConfirmation("n1", "apt-n1", 1)
        seedConfirmation("n2", "apt-n2", 2)
        db.dao().insertEvent(InboundEventEntity("notice", clock))
        db.dao().enqueue(OutboxEntity("reply:notice", chat, confirmation, HumanWaiting.handoffKey(chat, clock, "notice")))
        saveLastProcessedAt()

        var valid = true
        val replayBatch = batch(
            event("n1", "1", clock),
            event("n2", "1", clock),
            event("notice", "atendente", clock),
        )
        val target = processor(
            pacing = ReplyPacing { valid = false },
            snapshotCurrent = { valid },
            notificationDismissed = { true },
        )

        withCancelAbortTrigger("fail_dismissed_notice_n2", "reply:n2") {
            val thrown = runCatching { target.process(replayBatch) }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertTrue(sent().isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:n1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:n2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:notice")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:n1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:n2"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `recordDismissedConfirmationIfNeeded commits multiple confirmations and warns once when no error occurs`() = runBlocking {
        seedConfirmation("dk1", "apt-dk1", 1)
        seedConfirmation("dk2", "apt-dk2", 2)
        saveLastProcessedAt()

        var valid = true
        val replayBatch = batch(event("dk1", "1", clock), event("dk2", "1", clock))
        val result = processor(
            pacing = ReplyPacing { valid = false },
            snapshotCurrent = { valid },
            notificationDismissed = { true },
        ).process(replayBatch)

        assertNull(result)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:dk1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:dk2")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:dk1"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:dk2"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000) fun `cancelFollowingPrompts via cancelPromptOutboxIds rolls back first prompt when second update aborts`() = runBlocking {
        db.dao().enqueue(OutboxEntity("reply:p1", chat, "Prompt 1", "reply:p1"))
        db.dao().enqueue(OutboxEntity("reply:p2", chat, "Prompt 2", "reply:p2"))

        withCancelAbortTrigger("fail_prompts_p2", "reply:p2") {
            val thrown = runCatching {
                processor().cancelPromptOutboxIds(listOf("reply:p1", "reply:p2"))
            }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertEquals("PENDING", db.dao().outboxMessage("reply:p1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:p2")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancelFollowingPrompts cancels trailing prompt after booking change without false warning`() = runBlocking {
        seedConfirmation("fp-c1", "apt-fp1", 1)
        db.dao().insertEvent(InboundEventEntity("fp-p1", clock))
        db.dao().enqueue(OutboxEntity("reply:fp-p1", chat, "Pergunta seguinte", "reply:fp-p1"))
        saveLastProcessedAt()

        var valid = true
        val replayBatch = batch(event("fp-c1", "1", clock), event("fp-p1", "oi", clock))
        val result = processor(
            pacing = ReplyPacing {
                assertTrue(BookingStore(db).cancel("apt-fp1"))
                valid = false
            },
            snapshotCurrent = { valid },
        ).process(replayBatch)

        assertNull(result)
        assertTrue(sent().isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:fp-c1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:fp-p1")?.state)
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `FAILED confirmation branch rolls back first remaining cancellation and records no warning on trigger abort`() = runBlocking {
        seedConfirmation("f1", "apt-f1", 1)
        seedConfirmation("f2", "apt-f2", 2)
        seedConfirmation("f3", "apt-f3", 3)
        saveLastProcessedAt()

        val failingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult =
                SendResult.Failed("falha no envio")
        }
        val replayBatch = batch(event("f1", "1", clock), event("f2", "1", clock), event("f3", "1", clock))

        withCancelAbortTrigger("fail_branch_failed_f3", "reply:f3") {
            val thrown = runCatching { processor(adapter = failingAdapter).process(replayBatch) }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertEquals("FAILED", db.dao().outboxMessage("reply:f1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:f2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:f3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:f1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:f2"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:f3"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `UNCERTAIN confirmation branch rolls back first remaining cancellation and records no warning on trigger abort`() = runBlocking {
        seedConfirmation("u1", "apt-u1", 1)
        seedConfirmation("u2", "apt-u2", 2)
        seedConfirmation("u3", "apt-u3", 3)
        saveLastProcessedAt()

        val throwingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                throw IllegalStateException("timeout incerto")
            }
        }
        val replayBatch = batch(event("u1", "1", clock), event("u2", "1", clock), event("u3", "1", clock))

        withCancelAbortTrigger("fail_branch_uncertain_u3", "reply:u3") {
            val thrown = runCatching { processor(adapter = throwingAdapter).process(replayBatch) }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:u1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:u2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:u3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:u1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:u2"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:u3"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `UNCERTAIN confirmation branch cancels remaining and skips warning for uncertain primary row`() = runBlocking {
        seedConfirmation("uk1", "apt-uk1", 1)
        seedConfirmation("uk2", "apt-uk2", 2)
        seedConfirmation("uk3", "apt-uk3", 3)
        saveLastProcessedAt()

        val throwingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                throw IllegalStateException("timeout incerto")
            }
        }
        val replayBatch = batch(event("uk1", "1", clock), event("uk2", "1", clock), event("uk3", "1", clock))
        val result = processor(adapter = throwingAdapter).process(replayBatch)

        assertTrue(result is SendResult.Failed)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:uk1")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:uk2")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:uk3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:uk1"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:uk2"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:uk3"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000) fun `CANCELLED quota confirmation branch rolls back first remaining cancellation and records no warning on trigger abort`() = runBlocking {
        seedConfirmation("x1", "apt-x1", 1)
        seedConfirmation("x2", "apt-x2", 2)
        seedConfirmation("x3", "apt-x3", 3)
        saveLastProcessedAt()

        val quotaAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult =
                SendResult.Unavailable(MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON)
        }
        val replayBatch = batch(event("x1", "1", clock), event("x2", "1", clock), event("x3", "1", clock))

        withCancelAbortTrigger("fail_branch_cancelled_x3", "reply:x3") {
            val thrown = runCatching { processor(adapter = quotaAdapter).process(replayBatch) }.exceptionOrNull()
            assertNotNull(thrown)
        }

        assertEquals("CANCELLED", db.dao().outboxMessage("reply:x1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:x2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:x3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:x1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:x2"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:x3"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancellation after FAILED confirmation rolls back first remaining cancellation and records no warning on trigger abort`() = runBlocking {
        seedConfirmation("cf1", "apt-cf1", 1)
        seedConfirmation("cf2", "apt-cf2", 2)
        seedConfirmation("cf3", "apt-cf3", 3)
        saveLastProcessedAt()

        var thrown: Throwable? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                processJob.cancel()
                return SendResult.Failed("A ação de resposta expirou")
            }
        }
        val replayBatch = batch(event("cf1", "1", clock), event("cf2", "1", clock), event("cf3", "1", clock))

        withCancelAbortTrigger("fail_catch_failed_cf3", "reply:cf3") {
            supervisorScope {
                processJob = launch(start = CoroutineStart.LAZY) {
                    try {
                        processor(adapter = cancellingAdapter).process(replayBatch)
                    } catch (error: Throwable) {
                        thrown = error
                    }
                }
                processJob.start()
                processJob.join()
            }
        }

        val error = thrown
        assertNotNull(error)
        assertFalse(error is CancellationException)
        assertEquals("FAILED", db.dao().outboxMessage("reply:cf1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cf2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cf3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:cf1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:cf2"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:cf3"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancellation after UNCERTAIN confirmation rolls back first remaining cancellation and records no warning on trigger abort`() = runBlocking {
        seedConfirmation("cu1", "apt-cu1", 1)
        seedConfirmation("cu2", "apt-cu2", 2)
        seedConfirmation("cu3", "apt-cu3", 3)
        saveLastProcessedAt()

        var thrown: Throwable? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                val outboxSend = checkNotNull(coroutineContext[OutboxSend])
                outboxSend.sendStarted.set(true)
                processJob.cancel()
                throw CancellationException("interrompido apos inicio")
            }
        }
        val replayBatch = batch(event("cu1", "1", clock), event("cu2", "1", clock), event("cu3", "1", clock))

        withCancelAbortTrigger("fail_catch_uncertain_cu3", "reply:cu3") {
            supervisorScope {
                processJob = launch(start = CoroutineStart.LAZY) {
                    try {
                        processor(adapter = cancellingAdapter).process(replayBatch)
                    } catch (error: Throwable) {
                        thrown = error
                    }
                }
                processJob.start()
                processJob.join()
            }
        }

        val error = thrown
        assertNotNull(error)
        assertFalse(error is CancellationException)
        assertEquals("UNCERTAIN", db.dao().outboxMessage("reply:cu1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cu2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cu3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:cu1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:cu2"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:cu3"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancellation after CANCELLED confirmation rolls back first remaining cancellation and records no warning on trigger abort`() = runBlocking {
        seedConfirmation("cc1", "apt-cc1", 1)
        seedConfirmation("cc2", "apt-cc2", 2)
        seedConfirmation("cc3", "apt-cc3", 3)
        saveLastProcessedAt()

        var thrown: Throwable? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                processJob.cancel()
                return SendResult.Unavailable(MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON)
            }
        }
        val replayBatch = batch(event("cc1", "1", clock), event("cc2", "1", clock), event("cc3", "1", clock))

        withCancelAbortTrigger("fail_catch_cancelled_cc3", "reply:cc3") {
            supervisorScope {
                processJob = launch(start = CoroutineStart.LAZY) {
                    try {
                        processor(adapter = cancellingAdapter).process(replayBatch)
                    } catch (error: Throwable) {
                        thrown = error
                    }
                }
                processJob.start()
                processJob.join()
            }
        }

        val error = thrown
        assertNotNull(error)
        assertFalse(error is CancellationException)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:cc1")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cc2")?.state)
        assertEquals("PENDING", db.dao().outboxMessage("reply:cc3")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:cc1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:cc2"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:cc3"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }
}
