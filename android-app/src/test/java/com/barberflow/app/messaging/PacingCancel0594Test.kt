package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PacingCancel0594Test {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var settings: MessagingSettings
    private val chat = "wa:" + "b".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val fake = FakeMessagingAdapter()

    private fun event(id: String, body: String = "oi", own: Boolean = false, time: Long = clock) =
        OperationalEvent(id, body, time, own)

    private fun batch(vararg events: OperationalEvent) =
        OperationalBatch(chat, OperationalIdentitySource.SHORTCUT, "Cliente", events.toList())

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "op-proc-0594.db").build()

    private suspend fun advanceToReview(prefix: String) {
        val proc = OperationalMessageProcessor(db, FakeMessagingAdapter(), { true }, now = { clock })
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { i, text ->
            proc.process(batch(event("$prefix$i", text, time = clock - 20 + i)))
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)
    }

    @Before fun setup() = runBlocking {
        context.deleteDatabase("op-proc-0594.db")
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
        context.deleteDatabase("op-proc-0594.db")
    }

    @Test(timeout = 30_000) fun `cancellation during beforeSend after global pause cancels PENDING confirmation warns and rethrows`() = runBlocking {
        advanceToReview("p1-setup-")

        var pacingCalls = 0
        var sawTransaction = true
        var stateDuringWait: String? = null
        var attemptsDuringWait = -1
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                sawTransaction = db.inTransaction()
                val row = db.dao().outboxMessage("reply:p1-confirm")
                stateDuringWait = row?.state
                attemptsDuringWait = row?.attempts ?: -1
                settings.paused = true
                assertEquals("PENDING", db.dao().outboxMessage("reply:p1-confirm")?.state)
                processJob.cancel()
                currentCoroutineContext().ensureActive()
            },
        )
        val confirmBatch = batch(
            event("p1-confirm", "1", time = clock - 1),
            event("p1-extra", "obrigado", time = clock),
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

        assertEquals(1, pacingCalls)
        assertFalse(sawTransaction)
        assertEquals("PENDING", stateDuringWait)
        assertEquals(0, attemptsDuringWait)
        assertNotNull(caught)
        assertTrue(processJob.isCancelled)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p1-confirm")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p1-confirm")?.attempts)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p1-extra")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p1-extra")?.attempts)
        assertTrue(settings.isConfirmationWarningRecorded("reply:p1-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        val message = settings.dismissedConfirmationWarnings.single().message
        assertTrue(message.contains("Cliente"))
        assertTrue(message.contains("já foi gravada na agenda, mas não foi enviada"))
        assertEquals(MessagingSettings.UNSENT_CONFIRMATION_DIAGNOSTIC, settings.lastDiagnostic)
    }

    @Test(timeout = 30_000) fun `cancellation during beforeSend after conversation pause cancels remaining warns and rethrows`() = runBlocking {
        advanceToReview("p2-setup-")

        var pacingCalls = 0
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                assertTrue(bindings.pause(chat, now = clock))
                processJob.cancel()
                currentCoroutineContext().ensureActive()
            },
        )
        val confirmBatch = batch(
            event("p2-confirm", "1", time = clock - 1),
            event("p2-extra", "obrigado", time = clock),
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

        assertEquals(1, pacingCalls)
        assertNotNull(caught)
        assertTrue(processJob.isCancelled)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p2-confirm")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p2-confirm")?.attempts)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p2-extra")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p2-extra")?.attempts)
        assertTrue(settings.isConfirmationWarningRecorded("reply:p2-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `cancellation during beforeSend after client link change cancels PENDING confirmation warns and rethrows`() = runBlocking {
        db.dao().saveClient(ClientEntity("client-other", "Outro Cliente", ""))
        advanceToReview("p3-setup-")

        var pacingCalls = 0
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                val current = requireNotNull(db.dao().messagingBinding(chat))
                db.dao().saveMessagingBinding(current.copy(clientId = "client-other"))
                assertEquals("PENDING", db.dao().outboxMessage("reply:p3-confirm")?.state)
                processJob.cancel()
                currentCoroutineContext().ensureActive()
            },
        )
        val confirmBatch = batch(
            event("p3-confirm", "1", time = clock - 1),
            event("p3-extra", "obrigado", time = clock),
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

        assertEquals(1, pacingCalls)
        assertNotNull(caught)
        assertTrue(processJob.isCancelled)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p3-confirm")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p3-confirm")?.attempts)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p3-extra")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p3-extra")?.attempts)
        assertTrue(settings.isConfirmationWarningRecorded("reply:p3-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertTrue(settings.dismissedConfirmationWarnings.single().message.contains("Cliente"))
    }

    @Test(timeout = 30_000) fun `pure cancellation during beforeSend with listenerDroppedWhileOn keeps PENDING without false warning`() = runBlocking {
        advanceToReview("p4-setup-")

        var pacingCalls = 0
        var caught: CancellationException? = null
        lateinit var processJob: Job
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                settings.setListenerConnected(false)
                processJob.cancel()
                currentCoroutineContext().ensureActive()
            },
        )
        val confirmBatch = batch(
            event("p4-confirm", "1", time = clock - 1),
            event("p4-extra", "obrigado", time = clock),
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

        assertEquals(1, pacingCalls)
        assertNotNull(caught)
        assertTrue(processJob.isCancelled)
        assertTrue(fake.sent.isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:p4-confirm")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p4-confirm")?.attempts)
        assertEquals("PENDING", db.dao().outboxMessage("reply:p4-extra")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p4-extra")?.attempts)
        assertFalse(settings.isConfirmationWarningRecorded("reply:p4-confirm"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }

    @Test(timeout = 30_000) fun `beforeSend returning into Cancel gate without cancellation cancels remaining warns and records silence`() = runBlocking {
        advanceToReview("p5-setup-")

        var pacingCalls = 0
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                settings.paused = true
            },
        )
        val result = proc.process(
            batch(
                event("p5-confirm", "1", time = clock - 1),
                event("p5-extra", "obrigado", time = clock),
            ),
        )

        assertNull(result)
        assertEquals(1, pacingCalls)
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p5-confirm")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p5-confirm")?.attempts)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:p5-extra")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p5-extra")?.attempts)
        assertTrue(settings.isConfirmationWarningRecorded("reply:p5-confirm"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
        assertEquals("Robô desligado; não respondeu", settings.lastDiagnostic)
    }

    @Test(timeout = 30_000) fun `beforeSend returning into Defer gate with listenerDroppedWhileOn keeps PENDING without warning`() = runBlocking {
        advanceToReview("p6-setup-")

        var pacingCalls = 0
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                settings.setListenerConnected(false)
            },
        )
        val result = proc.process(
            batch(
                event("p6-confirm", "1", time = clock - 1),
                event("p6-extra", "obrigado", time = clock),
            ),
        )

        assertNull(result)
        assertEquals(1, pacingCalls)
        assertTrue(fake.sent.isEmpty())
        assertEquals("PENDING", db.dao().outboxMessage("reply:p6-confirm")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p6-confirm")?.attempts)
        assertEquals("PENDING", db.dao().outboxMessage("reply:p6-extra")?.state)
        assertEquals(0, db.dao().outboxMessage("reply:p6-extra")?.attempts)
        assertFalse(settings.isConfirmationWarningRecorded("reply:p6-confirm"))
        assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
    }
}
