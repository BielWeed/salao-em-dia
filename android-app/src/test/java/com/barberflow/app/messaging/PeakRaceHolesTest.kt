package com.barberflow.app.messaging

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Buracos achados na revisão do pico de mensagens (Opus + Gemini): a fala do dono que se perde entre fila e processador,
 * retry velho que bloqueia o novo, robô que consome mensagem com o ouvinte desligado. Banco com nome curto (Windows).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class PeakRaceHolesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val fake = FakeMessagingAdapter()
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val originalListenerBackground = WhatsAppNotificationService.background

    @Before fun setup() = runBlocking {
        WhatsAppNotificationService.background = { it.run() }
        context.deleteDatabase("rh.db")
        db = Room.databaseBuilder(context, AppDatabase::class.java, "rh.db").build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "Cliente", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Cliente", clock)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
    }

    @After fun teardown() {
        try {
            runCatching { MessagingSettings(context).setListenerConnected(false) }
            runCatching { MessagingSettings(context).clearLocalData() }
        } finally {
            WhatsAppNotificationService.background = originalListenerBackground
            runCatching { db.close() }
            context.deleteDatabase("rh.db")
        }
    }

    // ---------- helpers ----------

    private fun conv(i: Int) = "wa:" + String.format(Locale.ROOT, "%064x", i)
    private fun ev(conversation: String, n: Int, at: Long, own: Boolean = false, body: String = "msg $n") =
        OperationalEvent("$conversation-$n-$own", body, at, own)
    private fun snapshot(conversation: String, events: List<OperationalEvent>) =
        OperationalBatch(conversation, OperationalIdentitySource.SHORTCUT, "Cliente", events)
    private fun event(id: String, body: String = "oi", own: Boolean = false, time: Long = clock) =
        OperationalEvent(id, body, time, own)
    private fun batch(vararg events: OperationalEvent) = snapshot(chat, events.toList())
    private fun settings() = MessagingSettings(context).apply {
        setListenerConnected(false)
        clearLocalData()
        operationalEnabled = true
        paused = false
        setListenerConnected(true)
    }
    private fun processorAt(
        at: Long,
        settings: MessagingSettings? = null,
        enabled: Boolean = true,
        snapshotCurrent: Boolean = true,
    ) = OperationalMessageProcessor(
        db, fake, { enabled }, now = { at }, settings = settings, snapshotCurrent = { snapshotCurrent },
    )
    private fun hasInboundEvent(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }
    private suspend fun hasReplyRow(id: String) = db.dao().outboxMessage(id) != null
    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---------- #1: item já pego pelo worker + notificação nova da mesma conversa ----------

    @Test(timeout = 30_000)
    fun `own event of the item the worker already took is carried to a snapshot that arrives meanwhile`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val a = conv(1)
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val second = CompletableDeferred<QueuedOperationalWork>()
        val calls = AtomicInteger(0)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                if (calls.incrementAndGet() == 1) {
                    started.complete(Unit)
                    release.await()
                } else {
                    second.complete(work)
                }
                null
            },
        )
        try {
            val m1 = ev(a, 1, fakeClock.get())
            val owner = ev(a, 2, fakeClock.get() + 5, own = true, body = "Já respondi")
            val m3 = ev(a, 3, fakeClock.get() + 10)
            dispatcher.enqueue(snapshot(a, listOf(m1, owner)), "k-1")
            val firstSighting = fakeClock.get()
            withTimeout(10_000) { started.await() }
            fakeClock.addAndGet(1_000)
            // O worker está com a versão 1; a versão 2 (sem a fala do dono) entra como item novo atrás.
            assertTrue(dispatcher.enqueue(snapshot(a, listOf(m1, m3)), "k-2"))
            release.complete(Unit)

            val work = withTimeout(10_000) { second.await() }
            assertEquals(listOf(m1, m3), work.batch.events)
            assertEquals("a fala do dono não pode se perder", listOf(owner), work.carriedOwnEvents)
            assertEquals(firstSighting, work.receivedAt[owner.eventKey])
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    // ---------- #2 (e Opus b): item descartado por defasado e mensagem nova depois ----------

    @Test(timeout = 30_000)
    fun `own event of an item discarded as stale is carried to the next entry of the same conversation`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val a = conv(1)
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work -> taken.send(work); null },
        )
        try {
            val m1 = ev(a, 1, fakeClock.get())
            val owner = ev(a, 2, fakeClock.get() + 5, own = true, body = "Já respondi")
            dispatcher.enqueue(snapshot(a, listOf(m1, owner)), "k-1")
            withTimeout(10_000) { taken.receive() } // o worker pegou e descartou (notificação sumiu)
            delay(100)
            fakeClock.addAndGet(2 * minute)
            val m3 = ev(a, 3, fakeClock.get())
            assertTrue(dispatcher.enqueue(snapshot(a, listOf(m3)), "k-2"))

            val work = withTimeout(10_000) { taken.receive() }
            assertEquals(listOf(owner), work.carriedOwnEvents)
            assertEquals(listOf(m3), work.batch.events)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `the memory of own events keeps at most 256 conversations and forgets the oldest`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work -> taken.send(work); null },
        )
        try {
            for (i in 0 until 300) {
                fakeClock.addAndGet(10)
                dispatcher.enqueue(
                    snapshot(conv(i), listOf(ev(conv(i), 0, fakeClock.get()), ev(conv(i), 1, fakeClock.get(), own = true))),
                    "k-$i",
                )
            }
            repeat(300) { withTimeout(20_000) { taken.receive() } }
            fakeClock.addAndGet(1_000)

            dispatcher.enqueue(snapshot(conv(299), listOf(ev(conv(299), 5, fakeClock.get()))), "k-new-299")
            val recent = withTimeout(10_000) { taken.receive() }
            assertEquals("a conversa recente ainda é lembrada", 1, recent.carriedOwnEvents.size)

            dispatcher.enqueue(snapshot(conv(0), listOf(ev(conv(0), 5, fakeClock.get()))), "k-new-0")
            val oldest = withTimeout(10_000) { taken.receive() }
            assertTrue("a memória é limitada: a mais antiga foi esquecida", oldest.carriedOwnEvents.isEmpty())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `owner reply of an item discarded as stale still pauses the conversation when the next message arrives`() = runBlocking {
        val owner = event("own-stale", "Pode deixar que eu atendo", own = true, time = clock - 4_000)
        val m1 = event("m1", "oi", time = clock - 6_000)
        val m3 = event("m3", "quero cortar", time = clock - 1_000)
        val calls = AtomicInteger(0)
        val firstDone = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val results = CopyOnWriteArrayList<SendResult?>()
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                if (calls.incrementAndGet() == 1) {
                    // Notificação sumiu (dono abriu o WhatsApp): o processador descarta sem gravar a fala do dono.
                    processorAt(clock, snapshotCurrent = false).process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    firstDone.complete(Unit)
                } else {
                    results += processorAt(clock).process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    secondDone.complete(Unit)
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(chat, listOf(m1, owner)), "k-1")
            withTimeout(10_000) { firstDone.await() }
            assertTrue("a fala do dono do lote descartado já fica gravada no banco", bindings.get(chat)!!.paused)
            dispatcher.enqueue(snapshot(chat, listOf(m3)), "k-2")
            withTimeout(20_000) { secondDone.await() }

            assertNull("o dono respondeu antes: o robô não responde", results.single())
            assertTrue(bindings.get(chat)!!.paused)
            assertTrue(fake.sent.isEmpty())
            assertFalse(hasReplyRow("reply:m3"))
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    // ---------- #6: hora de chegada não pode ser reiniciada ----------

    @Test(timeout = 30_000)
    fun `arrival time of events is kept from the replaced entry even after the first sighting was evicted`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val blocker = conv(9_999)
        val a = conv(1)
        val b = conv(2)
        val release = CompletableDeferred<Unit>()
        val blockerStarted = CompletableDeferred<Unit>()
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            maxReceipts = 4,
            processAttempt = { work ->
                if (work.batch.identityHash == blocker) {
                    blockerStarted.complete(Unit)
                    release.await()
                } else {
                    taken.send(work)
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker")
            withTimeout(10_000) { blockerStarted.await() }

            val t0 = fakeClock.get()
            val m1 = ev(a, 1, t0)
            val owner = ev(a, 2, t0 + 5, own = true, body = "Já respondi")
            dispatcher.enqueue(snapshot(a, listOf(m1, owner)), "k-1")
            // Muitas mensagens de outra conversa empurram a 1ª vista de A para fora do registro (teto pequeno).
            repeat(10) { n ->
                fakeClock.addAndGet(10)
                dispatcher.enqueue(snapshot(b, listOf(ev(b, n, fakeClock.get()))), "k-b-$n")
            }
            fakeClock.set(t0 + 6 * minute)
            val m3 = ev(a, 3, fakeClock.get())
            dispatcher.enqueue(snapshot(a, listOf(m1, m3)), "k-2")

            release.complete(Unit)
            val work = withTimeout(10_000) { taken.receive() }
            assertEquals(a, work.batch.identityHash)
            assertEquals("m1 foi vista em t0, não na substituição", t0, work.receivedAt[m1.eventKey])
            assertEquals(listOf(owner), work.carriedOwnEvents)
            assertEquals("a fala do dono também guarda a 1ª vista", t0, work.receivedAt[owner.eventKey])
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `a notification refused over capacity keeps its first sighting for when it is accepted later`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val blocker = conv(9_999)
        val a = conv(1)
        val b = conv(2)
        val release = CompletableDeferred<Unit>()
        val blockerStarted = CompletableDeferred<Unit>()
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            capacity = 1,
            processAttempt = { work ->
                if (work.batch.identityHash == blocker) {
                    blockerStarted.complete(Unit)
                    release.await()
                } else {
                    taken.send(work)
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker")
            withTimeout(10_000) { blockerStarted.await() }
            val t0 = fakeClock.get()
            assertTrue(dispatcher.enqueue(snapshot(a, listOf(ev(a, 0, t0))), "k-a"))
            val mb = ev(b, 0, t0)
            assertFalse("fila cheia: B fica de fora", dispatcher.enqueue(snapshot(b, listOf(mb)), "k-b"))
            release.complete(Unit)
            withTimeout(10_000) { taken.receive() } // A
            fakeClock.set(t0 + 4 * minute)
            assertTrue(dispatcher.enqueue(snapshot(b, listOf(mb)), "k-b2"))
            val work = withTimeout(10_000) { taken.receive() }
            // Mensagem fresca que não coube na fila continua fresca: a 1ª vista é a de t0 (decisão: não zerar ao recusar).
            assertEquals(t0, work.receivedAt[mb.eventKey])
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `an entry written by a clock that went back does not freeze the pruning of expired entries`() = runBlocking {
        val fakeClock = AtomicLong(100_000_000L)
        val blocker = conv(9_999)
        val release = CompletableDeferred<Unit>()
        val blockerStarted = CompletableDeferred<Unit>()
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                if (work.batch.identityHash == blocker) {
                    blockerStarted.complete(Unit)
                    release.await()
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker")
            withTimeout(10_000) { blockerStarted.await() }
            // Relógio adiantado grava uma vista "no futuro" na cabeça do registro...
            dispatcher.enqueue(snapshot(conv(1), listOf(ev(conv(1), 0, fakeClock.get()))), "k-future")
            // ...o relógio volta e entram várias mensagens...
            fakeClock.set(10_000_000L)
            for (i in 0 until 50) {
                dispatcher.enqueue(snapshot(conv(10 + i), listOf(ev(conv(10 + i), 0, fakeClock.get()))), "k-$i")
            }
            // ...que 40 minutos depois já venceram e precisam sair mesmo com aquela entrada na frente.
            fakeClock.addAndGet(40 * minute)
            dispatcher.enqueue(snapshot(conv(100), listOf(ev(conv(100), 0, fakeClock.get()))), "k-late")

            release.complete(Unit)
            assertEquals("ficam só as duas de relógio adiantado (bloqueio e F) e a nova", 3, dispatcher.trackedReceipts)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    // ---------- #7: corrida de retry ----------

    @Test(timeout = 30_000)
    fun `stale retry never returns to the queue after a newer snapshot of the same conversation was taken`() = runBlocking {
        val fakeClock = AtomicLong(5_000_000L)
        val a = conv(1)
        val release1 = CompletableDeferred<Unit>()
        val started1 = CompletableDeferred<Unit>()
        val release2 = CompletableDeferred<Unit>()
        val started2 = CompletableDeferred<Unit>()
        val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
        val scope = newScope()
        val s1 = snapshot(a, listOf(ev(a, 0, fakeClock.get())))
        val s2 = snapshot(a, s1.events + ev(a, 1, fakeClock.get() + 10))
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                handled += work
                when {
                    work.batch == s1 && work.attempt == 0 -> {
                        started1.complete(Unit)
                        release1.await()
                        RetryDirective(fakeClock.get() + 1)
                    }
                    work.batch == s2 && work.attempt == 0 -> {
                        started2.complete(Unit)
                        release2.await()
                        RetryDirective(fakeClock.get() + 1)
                    }
                    else -> null
                }
            },
        )
        try {
            dispatcher.enqueue(s1, "k-1")
            withTimeout(10_000) { started1.await() }
            dispatcher.enqueue(s2, "k-2") // a versão 2 passa na frente: o retry da versão 1 está obsoleto
            release1.complete(Unit)
            withTimeout(10_000) { started2.await() }
            delay(300) // o temporizador do retry obsoleto dispararia aqui
            release2.complete(Unit)
            delay(600)

            assertTrue(
                "o retry da versão antiga nunca pode voltar para a fila",
                handled.none { it.batch == s1 && it.attempt > 0 },
            )
            assertTrue("o retry da versão nova acontece", handled.any { it.batch == s2 && it.attempt == 1 })
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    // ---------- #3, #4, #5: processador ----------

    @Test fun `carried own event pauses even when every event of the batch is too old to be answered`() = runBlocking {
        val m1 = event("m1-old", "oi", time = clock - 31 * minute)
        val owner = event("owner-late", "Já falei com ela", own = true, time = clock - 21 * minute)
        val result = processorAt(clock).process(
            batch(m1),
            receivedAt = mapOf(m1.eventKey to m1.timestamp + 1_000L, owner.eventKey to owner.timestamp + 1_000L),
            carriedOwnEvents = listOf(owner),
        )
        assertNull(result)
        assertTrue("a fala do dono vale mesmo sem mensagem respondível", bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("owner-late"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `old message diagnostic is still recorded when there is nothing carried either`() = runBlocking {
        val settings = settings()
        val m1 = event("m1-old2", "oi", time = clock - 31 * minute)
        assertNull(processorAt(clock, settings).process(batch(m1), receivedAt = mapOf(m1.eventKey to m1.timestamp + 1_000L)))
        assertTrue(settings.lastDiagnostic.contains("5 minutos"))
        assertFalse(bindings.get(chat)!!.paused)
    }

    @Test fun `carried own event with a future timestamp refuses the batch like a future event inside it`() = runBlocking {
        val owner = event("owner-future", "Pode deixar", own = true, time = clock + 5_000)
        val m2 = event("m2", "oi", time = clock - 1_000)
        val result = processorAt(clock).process(
            batch(m2),
            receivedAt = mapOf(m2.eventKey to clock - 1_000, owner.eventKey to clock),
            carriedOwnEvents = listOf(owner),
        )
        assertNull(result)
        assertTrue("o robô não responde com dúvida sobre a fala do dono", fake.sent.isEmpty())
        assertFalse(hasReplyRow("reply:m2"))
        assertFalse(hasInboundEvent("m2"))
        assertFalse(bindings.get(chat)!!.paused)
    }

    @Test fun `own event already recorded and then handed back by the owner is not applied a second time`() = runBlocking {
        val owner = event("owner-twice", "Pode deixar que eu atendo", own = true, time = clock - 2_000)
        assertNull(processorAt(clock).process(batch(event("m1", "oi", time = clock - 3_000), owner)))
        assertTrue(bindings.get(chat)!!.paused)
        assertTrue("o dono devolve a conversa ao robô", bindings.resume(chat, clock - 500))

        // A fila lembra a fala do dono até a próxima mensagem e a entrega de novo: já foi gravada, não pausa outra vez.
        val result = processorAt(clock).process(batch(event("m2", "oi", time = clock - 1)), carriedOwnEvents = listOf(owner))

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
    }

    @Test fun `new conversation with an owner event while the robot is off is created already paused`() = runBlocking {
        val fresh = conv(77)
        val other = conv(78)
        val m1 = OperationalEvent("n-m1", "oi", clock - 3_000, false)
        val owner = OperationalEvent("n-owner", "Pode deixar que eu atendo", clock - 2_000, true)
        val result = processorAt(clock, settings = settings(), enabled = false)
            .process(snapshot(fresh, listOf(m1, owner)))
        assertNull(result)
        assertNotNull("a fala do dono precisa deixar rastro", bindings.get(fresh))
        assertTrue(bindings.get(fresh)!!.paused)

        // Contato novo SEM fala do dono continua sem vínculo enquanto o robô está desligado.
        assertNull(
            processorAt(clock, settings = settings(), enabled = false)
                .process(snapshot(other, listOf(OperationalEvent("o-m1", "oi", clock - 1_000, false)))),
        )
        assertNull(bindings.get(other))

        // O robô volta e o cliente escreve de novo: continua sem responder.
        val m2 = OperationalEvent("n-m2", "quero cortar", clock - 500, false)
        assertNull(processorAt(clock, settings = settings()).process(snapshot(fresh, listOf(m2))))
        assertTrue(fake.sent.isEmpty())
        assertTrue(bindings.get(fresh)!!.paused)
    }

    // ---------- #9: adaptador ----------

    private val self get() = Person.Builder().setName("Loja").setKey("self").build()
    private val peer get() = Person.Builder().setName("Cliente").setKey("peer").build()
    private fun notification(vararg messages: Notification.MessagingStyle.Message): StatusBarNotification {
        val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply"), PendingIntent.FLAG_UPDATE_CURRENT)
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build()).build()
        val style = Notification.MessagingStyle(self).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        val value = Notification.Builder(context, "test").setShortcutId("chat").setStyle(style).addAction(action).build()
        return StatusBarNotification(
            "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, value, Process.myUserHandle(), messages.last().timestamp,
        )
    }
    private fun adapterFor(
        current: StatusBarNotification,
        batch: OperationalBatch,
        now: Long,
        receivedAt: Map<String, Long>,
    ) = OperationalAndroidAdapter(
        context = context,
        expected = batch,
        notificationKey = current.key,
        currentNotification = { current },
        profileSerial = { 7 },
        authorized = { true },
        deliver = { effect -> effect() },
        now = { now },
        eventReceivedAt = receivedAt,
    )

    @Test fun `adapter answers the fresh message even when a later edited one is past its deadline`() = runBlocking {
        val sentAt = 1_000L
        val current = notification(
            Notification.MessagingStyle.Message("1", sentAt, peer),
            Notification.MessagingStyle.Message("quero barba (editada)", sentAt + 5_000, peer),
        )
        val parsed = requireNotNull(OperationalNotificationParser.parse(current.packageName, 7, current.notification))
        val fresh = parsed.events.first()
        val edited = parsed.events.last()
        val now = sentAt + 20 * minute
        val receivedAt = mapOf(fresh.eventKey to sentAt + 1_000L, edited.eventKey to sentAt + 5_000 + 6 * minute)

        assertEquals(SendResult.Sent, adapterFor(current, parsed, now, receivedAt).send(parsed.identityHash, "Resposta"))
        assertEquals(
            "se nenhuma mensagem do cliente vale, continua recusado",
            SendResult.Unavailable("Evento fora do prazo"),
            adapterFor(current, parsed, now, mapOf(fresh.eventKey to sentAt + 6 * minute, edited.eventKey to sentAt + 6 * minute))
                .send(parsed.identityHash, "Resposta"),
        )
    }

    @Test fun `adapter refuses when any event of the notification is in the future`() = runBlocking {
        val current = notification(
            Notification.MessagingStyle.Message("oi", 1_000L, peer),
            Notification.MessagingStyle.Message("resposta do dono", 9_000L, self),
        )
        val parsed = requireNotNull(OperationalNotificationParser.parse(current.packageName, 7, current.notification))
        assertEquals(listOf(false, true), parsed.events.map { it.own })
        assertEquals(
            SendResult.Unavailable("Evento fora do prazo"),
            adapterFor(current, parsed, 2_000L, emptyMap()).send(parsed.identityHash, "Resposta"),
        )
    }

    // ---------- #8: ouvinte desligado ----------

    @Test(timeout = 30_000)
    fun `while the listener is disconnected the worker leaves the message alone and the reconnect recovers it`() {
        File(context.noBackupFilesDir, "activation.v1").delete()
        ActivationRuntime.resetForTest()
        val settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
        }
        val memoryDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
        }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.databaseProvider = { memoryDb }
            service.profileSerialProvider = { 7L }
            val at = System.currentTimeMillis() - 1_000L
            val sbn = operationalSbn(1, "oi durante a queda", at, "chat-disconnected")
            val key = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification)).events.single().eventKey
            service.activeNotificationsProvider = { arrayOf(sbn) }

            val attemptDone = CompletableDeferred<Unit>()
            service.beforeTakeAlertSignalForTest = { attemptDone.complete(Unit) }
            try {
                service.onNotificationPosted(sbn)
                runBlocking { withTimeout(10_000L) { attemptDone.await() } }
            } finally {
                service.beforeTakeAlertSignalForTest = null
            }
            assertFalse("com o ouvinte desligado o banco não é tocado", hasInboundEvent(memoryDb, key))

            service.onListenerConnected()
            val deadline = System.currentTimeMillis() + 10_000L
            while (!hasInboundEvent(memoryDb, key)) {
                check(System.currentTimeMillis() < deadline) { "a releitura da reconexão não recuperou a mensagem" }
                Thread.sleep(10)
            }
        } finally {
            controller.destroy()
            memoryDb.close()
            settings.setListenerConnected(false)
            settings.clearLocalData()
            ActivationRuntime.resetForTest()
        }
    }

    private fun operationalSbn(id: Int, body: String, at: Long, shortcut: String): StatusBarNotification {
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, Person.Builder().setName("Cliente $id").setKey("peer-$id").build()))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0, value, Process.myUserHandle(), at)
    }

    private fun hasInboundEvent(database: AppDatabase, eventKey: String): Boolean =
        database.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    // ---------- Caca A, achado 3: fala do dono num lote descartado como velho sobrevive a queda do servico ----------

    @Test(timeout = 60_000)
    fun `caca A3 - owner reply of a discarded item still pauses after the service is recreated`() = runBlocking {
        val owner = event("a3-own", "Pode deixar que eu atendo", own = true, time = clock - 4_000)
        val m1 = event("a3-m1", "oi", time = clock - 6_000)
        val m3 = event("a3-m3", "quero cortar", time = clock - 1_000)
        val firstDone = CompletableDeferred<Unit>()
        val scope1 = newScope()
        val dispatcher1 = OperationalEventDispatcher(
            scope = scope1,
            now = { clock },
            processAttempt = { work ->
                // O dono respondeu pela notificacao e ela saiu da bandeja antes do worker chegar: lote descartado.
                processorAt(clock, snapshotCurrent = false).process(work.batch, work.receivedAt, work.carriedOwnEvents)
                firstDone.complete(Unit)
                null
            },
        )
        try {
            dispatcher1.enqueue(snapshot(chat, listOf(m1, owner)), "k-1")
            withTimeout(10_000) { firstDone.await() }
        } finally {
            dispatcher1.stopAndJoin()
            scope1.cancel()
        }
        // O servico foi recriado (religacao do ouvinte, processo morto): a fila nova nao lembra da fala do dono.
        val secondDone = CompletableDeferred<Unit>()
        val results = CopyOnWriteArrayList<SendResult?>()
        val scope2 = newScope()
        val dispatcher2 = OperationalEventDispatcher(
            scope = scope2,
            now = { clock },
            processAttempt = { work ->
                results += processorAt(clock).process(work.batch, work.receivedAt, work.carriedOwnEvents)
                secondDone.complete(Unit)
                null
            },
        )
        try {
            dispatcher2.enqueue(snapshot(chat, listOf(m3)), "k-2")
            withTimeout(20_000) { secondDone.await() }
            assertNull("o dono respondeu antes: o robo nao responde por cima", results.single())
            assertTrue(bindings.get(chat)!!.paused)
            assertTrue(fake.sent.isEmpty())
            assertFalse(hasReplyRow("reply:a3-m3"))
        } finally {
            dispatcher2.stopAndJoin()
            scope2.cancel()
        }
    }

    @Test(timeout = 60_000)
    fun `caca A3 - control - discarded item with only client messages does not pause and the next message is answered`() = runBlocking {
        val m1 = event("a3c-m1", "oi", time = clock - 6_000)
        val m3 = event("a3c-m3", "quero cortar", time = clock - 1_000)
        assertNull(processorAt(clock, snapshotCurrent = false).process(batch(m1)))
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals(SendResult.Sent, processorAt(clock).process(batch(m3)))
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals(1, fake.sent.size)
    }

    @Test(timeout = 30_000)
    fun `own event far in the future is discarded from ownMemory and carryOwnEvents after clock returns while recent skew stays protected`() = runBlocking {
        val farAhead = clock + 3 * 60 * minute
        val fakeClock = AtomicLong(farAhead)
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work -> taken.send(work); null },
        )
        try {
            // 1) Relógio 3 h adiantado grava fala do dono em ownMemory; quando o relógio volta, forgetOwn descarta.
            val futureOwn = event("b1-own-ahead", "Pode deixar comigo", own = true, time = farAhead)
            dispatcher.enqueue(snapshot(chat, listOf(event("b1-m0", "oi", time = farAhead - 1_000L), futureOwn)), "k-ahead")
            withTimeout(10_000) { taken.receive() }

            fakeClock.set(clock)
            assertTrue(bindings.resume(chat, clock - 5_000L))
            val freshClient = event("b1-m1", "oi", time = clock - 1_000L)
            dispatcher.enqueue(snapshot(chat, listOf(freshClient)), "k-real-1")
            val afterClockBack = withTimeout(10_000) { taken.receive() }
            assertTrue("fala própria horas no futuro não pode ser carregada após relógio voltar", afterClockBack.carriedOwnEvents.isEmpty())
            assertEquals(
                SendResult.Sent,
                processorAt(clock).process(afterClockBack.batch, afterClockBack.receivedAt, afterClockBack.carriedOwnEvents),
            )

            // 2) Mesmo com relógio já certo, um evento próprio > 10 min no futuro na notificação não fica preso em ownMemory.
            val conv2 = conv(42)
            val staleFutureOwn = ev(conv2, 1, farAhead, own = true, body = "Volto já")
            dispatcher.enqueue(snapshot(conv2, listOf(ev(conv2, 0, clock - 2_000L), staleFutureOwn)), "k-c2-1")
            withTimeout(10_000) { taken.receive() }

            dispatcher.enqueue(snapshot(conv2, listOf(ev(conv2, 2, clock - 1_000L))), "k-c2-2")
            val conv2Next = withTimeout(10_000) { taken.receive() }
            assertTrue("rememberOwn não pode guardar evento próprio além da tolerância", conv2Next.carriedOwnEvents.isEmpty())

            // 3) Controle: pequeno adiantamento dentro da tolerância (2 min) continua lembrado para não responder por cima do dono.
            val conv3 = conv(43)
            val slightAhead = clock + 2 * minute
            fakeClock.set(slightAhead)
            val recentOwn = ev(conv3, 1, slightAhead, own = true, body = "Já respondi")
            dispatcher.enqueue(snapshot(conv3, listOf(ev(conv3, 0, slightAhead - 1_000L), recentOwn)), "k-c3-1")
            withTimeout(10_000) { taken.receive() }

            fakeClock.set(clock)
            dispatcher.enqueue(snapshot(conv3, listOf(ev(conv3, 2, clock - 1_000L))), "k-c3-2")
            val conv3Next = withTimeout(10_000) { taken.receive() }
            assertEquals("pequeno recuo dentro da tolerância mantém a fala do dono", listOf(recentOwn), conv3Next.carriedOwnEvents)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `carryOwnEvents discards far-future own event from a replaced queued snapshot`() = runBlocking {
        val fakeClock = AtomicLong(clock)
        val blocker = conv(9_800)
        val target = conv(44)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val taken = Channel<QueuedOperationalWork>(Channel.UNLIMITED)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                if (work.batch.identityHash == blocker) {
                    started.complete(Unit)
                    release.await()
                } else {
                    taken.send(work)
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, clock))), "k-blk")
            withTimeout(10_000) { started.await() }

            val farFutureOwn = ev(target, 1, clock + 3 * 60 * minute, own = true, body = "Já falo")
            dispatcher.enqueue(snapshot(target, listOf(ev(target, 0, clock - 2_000L), farFutureOwn)), "k-t-1")
            dispatcher.enqueue(snapshot(target, listOf(ev(target, 2, clock - 1_000L))), "k-t-2")
            release.complete(Unit)

            val work = withTimeout(10_000) { taken.receive() }
            assertEquals(target, work.batch.identityHash)
            assertTrue("evento próprio > 10 min no futuro em snapshot substituído deve ser descartado", work.carriedOwnEvents.isEmpty())
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }
}
