package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.contatos.preBlockId
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConfirmationWarningNonCancellable0593Test {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var settings: MessagingSettings
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()

    private fun event(id: String, body: String = "oi", own: Boolean = false, time: Long = clock) =
        OperationalEvent(id, body, time, own)

    private fun batch(vararg events: OperationalEvent) =
        OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", events.toList())

    private fun batchWithLabel(chatId: String, label: String, vararg events: OperationalEvent) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, label, events.toList())

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "op-proc-0593.db").build()

    private suspend fun advanceSteps(prefix: String, steps: List<String>) {
        val proc = OperationalMessageProcessor(db, fake, { true }, now = { clock })
        steps.forEachIndexed { i, text ->
            proc.process(batch(event("$prefix$i", text, time = clock - 20 + i)))
        }
    }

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

    @Before fun setup() = runBlocking {
        context.deleteDatabase("op-proc-0593.db")
        db = open()
        bindings = ConversationBindings(db)
        settings = MessagingSettings(context, now = { clock }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db.dao().saveSettings(BotSettingsEntity(paused = true))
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

    @After fun teardown() {
        settings.setListenerConnected(false)
        settings.clearLocalData()
        db.close()
        context.deleteDatabase("op-proc-0593.db")
    }

    @Test(timeout = 30_000) fun `cancellation after FAILED confirmation preserves warning cancels remaining item and rethrows`() = runBlocking {
        advanceSteps("c1-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var caught: CancellationException? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                processJob.cancel()
                return SendResult.Failed("A ação de resposta expirou")
            }
        }
        val proc = OperationalMessageProcessor(db, cancellingAdapter, { true }, now = { clock }, settings = settings)
        val confirmBatch = batch(
            event("c1-confirm", "1", time = clock - 1),
            event("c1-extra", "obrigado", time = clock),
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(confirmBatch)
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertNotNull(caught)
        assertEquals("FAILED", db.dao().outboxMessage("reply:c1-confirm")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c1-extra")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c1-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        val message = settings.dismissedConfirmationWarnings.single().message
        assertTrue(message.contains("Cliente"))
        assertTrue(message.contains("já foi gravada na agenda, mas não foi enviada"))
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
    }

    @Test(timeout = 30_000) fun `cancellation after FAILED confirmation with cancelled appointment skips false warning`() = runBlocking {
        advanceSteps("c2-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var caught: CancellationException? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                val apt = db.dao().appointments().first().single()
                // Marca apenas a agenda como CANCELLED para manter outbox em UNCERTAIN -> FAILED e provar o filtro bookedSlotStillOnAgenda no catch.
                db.dao().updateAppointment(apt.copy(status = "CANCELLED"))
                processJob.cancel()
                return SendResult.Failed("A ação de resposta expirou")
            }
        }
        val proc = OperationalMessageProcessor(db, cancellingAdapter, { true }, now = { clock }, settings = settings)
        val confirmBatch = batch(
            event("c2-confirm", "1", time = clock - 1),
            event("c2-extra", "obrigado", time = clock),
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(confirmBatch)
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertNotNull(caught)
        assertEquals("FAILED", db.dao().outboxMessage("reply:c2-confirm")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c2-extra")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:c2-confirm"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancellation after BookingStore cancel during send keeps CANCELLED and skips false warning`() = runBlocking {
        advanceSteps("c3-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var caught: CancellationException? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                val apt = db.dao().appointments().first().single()
                assertTrue(BookingStore(db).cancel(apt.id))
                processJob.cancel()
                return SendResult.Failed("A ação de resposta expirou")
            }
        }
        val proc = OperationalMessageProcessor(db, cancellingAdapter, { true }, now = { clock }, settings = settings)
        val confirmBatch = batch(
            event("c3-confirm", "1", time = clock - 1),
            event("c3-extra", "obrigado", time = clock),
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(confirmBatch)
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertNotNull(caught)
        assertEquals("CANCELLED", db.dao().appointments().first().single().status)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c3-confirm")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:c3-confirm"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `cancellation after CANCELLED quota confirmation with booking on agenda preserves warning`() = runBlocking {
        advanceSteps("c4-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var caught: CancellationException? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                processJob.cancel()
                return SendResult.Unavailable(MessagingSettings.RATE_LIMIT_UNAVAILABLE_REASON)
            }
        }
        val proc = OperationalMessageProcessor(db, cancellingAdapter, { true }, now = { clock }, settings = settings)
        val confirmBatch = batch(
            event("c4-confirm", "1", time = clock - 1),
            event("c4-extra", "obrigado", time = clock),
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(confirmBatch)
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertNotNull(caught)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c4-confirm")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c4-extra")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c4-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `cancellation on PENDING confirmation when dispatchBlocked cancels remaining and warns`() = runBlocking {
        advanceSteps("c5-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var caught: CancellationException? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                assertTrue(bindings.pause(chat, now = clock))
                processJob.cancel()
                return SendResult.Unavailable("No current action")
            }
        }
        val proc = OperationalMessageProcessor(db, cancellingAdapter, { true }, now = { clock }, settings = settings)
        val confirmBatch = batch(
            event("c5-confirm", "1", time = clock - 1),
            event("c5-extra", "obrigado", time = clock),
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(confirmBatch)
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertNotNull(caught)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c5-confirm")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c5-extra")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c5-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000) fun `cancellation on FAILED confirmation already warned does not duplicate warning`() = runBlocking {
        advanceSteps("c11-setup-", listOf("oi", "1", "1", "1", "1", "2"))
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var caught: CancellationException? = null
        lateinit var processJob: Job
        val cancellingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                assertTrue(settings.recordUnsentConfirmationWarningIfNew("Cliente", listOf("reply:c11-confirm"), clock))
                processJob.cancel()
                return SendResult.Failed("A ação de resposta expirou")
            }
        }
        val proc = OperationalMessageProcessor(db, cancellingAdapter, { true }, now = { clock }, settings = settings)
        val confirmBatch = batch(
            event("c11-confirm", "1", time = clock - 1),
            event("c11-extra", "obrigado", time = clock),
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(confirmBatch)
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertNotNull(caught)
        assertEquals("FAILED", db.dao().outboxMessage("reply:c11-confirm")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c11-extra")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c11-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }

    @Test(timeout = 30_000) fun `expired confirmation warning persists even if onBlindOverdue cancels job`() = runBlocking {
        val blindFrom = clock - 90 * 60_000L
        val blindUntil = clock - 10 * 60_000L
        val slotStart = clock + 24 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-c6", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().enqueue(
            OutboxEntity("reply:c6-exp-blind", chat, "Horário confirmado", "confirm:c6-exp-blind|a:apt-c6"),
        )

        var overdueCalled = false
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            settings = settings,
            blindWindow = { blindFrom to blindUntil },
            onBlindOverdue = { _, _, _ ->
                overdueCalled = true
                processJob.cancel()
                throw CancellationException("cancelled in blind overdue")
            },
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(batch(event("c6-exp-blind", "oi", time = clock - 70 * 60_000L)))
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertTrue(overdueCalled)
        assertNotNull(caught)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c6-exp-blind")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c6-exp-blind"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `label block confirmation warning persists even if onOwnerNotice cancels job`() = runBlocking {
        val slotStart = clock + 24 * 60 * 60_000L
        db.dao().insertAppointment(
            AppointmentEntity("apt-c7", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().enqueue(
            OutboxEntity("reply:c7-lbl", chat, "Horário confirmado", "confirm:c7-lbl|a:apt-c7"),
        )
        savePreBlockMarker("Marcelo", "contato-marcelo")

        var noticeCalled = false
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = {
                noticeCalled = true
                processJob.cancel()
                throw CancellationException("cancelled in label block notice")
            },
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(batchWithLabel(chat, "Marcelo", event("c7-lbl-msg", "Oi", time = clock)))
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertTrue(noticeCalled)
        assertNotNull(caught)
        assertTrue(bindings.get(chat)!!.blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c7-lbl")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c7-lbl"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `post transaction confirmation warning persists even if onOwnerNotice cancels job`() = runBlocking {
        val slotStart = clock + 24 * 60 * 60_000L
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Cliente",
                clientId = "client",
                paused = true,
                lastSeenAt = clock - 70 * 60_000L,
                automationSince = 0L,
                lastProcessedAt = 0L,
                blocked = false,
                invalidStreak = 0,
                pausedAt = clock - 70 * 60_000L,
            ),
        )
        db.dao().insertAppointment(
            AppointmentEntity("apt-c8", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().enqueue(
            OutboxEntity("reply:c8-auto-resume", chat, "Horário confirmado", "confirm:c8-auto-resume|a:apt-c8"),
        )

        var noticeCalled = false
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            settings = settings,
            onOwnerNotice = {
                noticeCalled = true
                processJob.cancel()
                throw CancellationException("cancelled in post-tx notice")
            },
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(batch(event("c8-auto-msg", "oi", time = clock)))
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertTrue(noticeCalled)
        assertNotNull(caught)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c8-auto-resume")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c8-auto-resume"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `stale batch owner speech warning persists even if onOwnerNotice cancels job`() = runBlocking {
        val slotStart = clock + 24 * 60 * 60_000L
        db.dao().saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chat,
                displayLabel = "Cliente",
                clientId = "client",
                paused = false,
                lastSeenAt = clock - 10_000L,
                automationSince = 0L,
                lastProcessedAt = 0L,
                blocked = false,
                invalidStreak = OperationalMessageProcessor.LOOP_BREAKER_LIMIT,
                pausedAt = clock - 10_000L,
            ),
        )
        db.dao().saveConversation(
            ConversationSessionEntity(chat, "client", "HUMAN", null, null, null, null, false, clock - 10_000L, "bk-c9"),
        )
        db.dao().insertAppointment(
            AppointmentEntity("apt-c9", "client", "barber", "cut", slotStart, slotStart + 30 * 60_000L, "CONFIRMED"),
        )
        db.dao().enqueue(
            OutboxEntity("reply:c9-stale-loop", chat, "Horário confirmado", "confirm:c9-stale-loop|a:apt-c9"),
        )

        var noticeCalled = false
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
            settings = settings,
            snapshotCurrent = { false },
            onOwnerNotice = {
                noticeCalled = true
                processJob.cancel()
                throw CancellationException("cancelled in stale owner notice")
            },
        )
        processJob = launch(start = CoroutineStart.LAZY) {
            try {
                proc.process(batch(event("c9-stale-own", "Oi, já vi", own = true, time = clock)))
            } catch (c: CancellationException) {
                caught = c
                throw c
            }
        }
        processJob.start()
        processJob.join()

        assertTrue(noticeCalled)
        assertNotNull(caught)
        assertTrue(bindings.get(chat)!!.paused)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:c9-stale-loop")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:c9-stale-loop"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `MessagingSettings recordUnsentConfirmationWarning persists warning even when job is cancelled`() = runBlocking {
        db.dao().saveClient(ClientEntity("client", "Paula Souza", ""))
        val row = OutboxEntity("reply:ms-cancel-1", chat, "Horário confirmado", "confirm:ms-cancel-1|a:apt-ms-1", state = "CANCELLED")

        var ranAfterWarning = false
        lateinit var directJob: Job
        directJob = launch(start = CoroutineStart.LAZY) {
            directJob.cancel()
            recordUnsentConfirmationWarning(db, settings, "client", listOf(row))
            ranAfterWarning = true
        }
        directJob.start()
        directJob.join()

        assertTrue(directJob.isCancelled)
        assertTrue(ranAfterWarning)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ms-cancel-1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Paula Souza"))

        // Early return@withContext quando todos os IDs já foram avisados não duplica aviso.
        lateinit var dupJob: Job
        dupJob = launch(start = CoroutineStart.LAZY) {
            dupJob.cancel()
            recordUnsentConfirmationWarning(db, settings, "client", listOf(row))
        }
        dupJob.start()
        dupJob.join()

        assertTrue(dupJob.isCancelled)
        assertEquals(1, settings.dismissedConfirmationWarnings.size)

        // Fluxo real ConversationBindings.block com cancelamento em onLeftWaiting antes do callback.
        // Usa outro cliente/chat para não deduplicar a mensagem idêntica de "Paula Souza".
        val chat2 = "wa:" + "b".repeat(64)
        db.dao().saveClient(ClientEntity("client2", "Bruno Lima", ""))
        bindings.observe(chat2, "Bruno Lima", clock)
        assertTrue(bindings.link(chat2, "client2"))
        assertTrue(bindings.resume(chat2, 0))
        db.dao().enqueue(
            OutboxEntity("reply:ms-block-1", chat2, "Horário confirmado", "confirm:ms-block-1|a:apt-ms-block-1"),
        )
        lateinit var blockJob: Job
        val cancellingBindings = ConversationBindings(
            db,
            onLeftWaiting = { blockJob.cancel() },
            onLabelBlockedConfirmations = { clientId, confirmations ->
                recordUnsentConfirmationWarning(db, settings, clientId, confirmations)
            },
        )
        blockJob = launch(start = CoroutineStart.LAZY) {
            assertTrue(cancellingBindings.block(chat2))
        }
        blockJob.start()
        blockJob.join()

        assertTrue(blockJob.isCancelled)
        assertTrue(bindings.get(chat2)!!.blocked)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:ms-block-1")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:ms-block-1"))
        assertEquals(2, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.any { it.message.contains("Bruno Lima") })
    }
}
