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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Pico de mensagens (1.200 notificações / 300 clientes): fila por conversa, e prazo contado da chegada ao robô.
 * Banco com nome curto: caminho longo no Windows dá SQLITE_CANTOPEN no Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class PeakCoalescingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val fake = FakeMessagingAdapter()
    private val chat = "wa:" + "a".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L

    @Before fun setup() = runBlocking {
        context.deleteDatabase("pk.db")
        db = Room.databaseBuilder(context, AppDatabase::class.java, "pk.db").build()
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
        runCatching { MessagingSettings(context).setListenerConnected(false) }
        runCatching { MessagingSettings(context).clearLocalData() }
        runCatching { db.close() }
        context.deleteDatabase("pk.db")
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
    private fun processorAt(at: Long, settings: MessagingSettings? = null) =
        OperationalMessageProcessor(db, fake, { true }, now = { at }, settings = settings)
    private fun hasInboundEvent(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---------- fila: 1 entrada por conversa ----------

    @Test(timeout = 60_000)
    fun `1200 notifications from 300 conversations become 300 entries in first arrival order and none is lost`() =
        runBlocking {
            val fakeClock = AtomicLong(10_000_000L)
            val blocker = conv(9_999)
            val release = CompletableDeferred<Unit>()
            val blockerStarted = CompletableDeferred<Unit>()
            val allDone = CompletableDeferred<Unit>()
            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val scope = newScope()
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { fakeClock.get() },
                processAttempt = { work ->
                    if (work.batch.identityHash == blocker) {
                        blockerStarted.complete(Unit)
                        release.await()
                    } else {
                        handled += work
                        if (handled.size == 300) allDone.complete(Unit)
                    }
                    null
                },
            )
            try {
                assertTrue(dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker"))
                withTimeout(10_000) { blockerStarted.await() }

                val firstArrival = (0 until 300).shuffled(Random(7))
                val cumulative = HashMap<Int, MutableList<OperationalEvent>>()
                var accepted = 0
                for (round in 0 until 4) {
                    val order = if (round == 0) firstArrival else firstArrival.shuffled(Random(round))
                    for (i in order) {
                        fakeClock.addAndGet(10)
                        val list = cumulative.getOrPut(i) { mutableListOf() }
                        list += ev(conv(i), round, fakeClock.get())
                        if (dispatcher.enqueue(snapshot(conv(i), list.toList()), "k-$i")) accepted++
                    }
                }
                assertEquals("nenhuma notificação pode ser recusada", 1200, accepted)
                assertEquals("uma entrada por conversa", 300, dispatcher.pendingConversations)

                release.complete(Unit)
                withTimeout(30_000) { allDone.await() }
                delay(200)

                assertEquals("cada conversa é processada uma vez", 300, handled.size)
                assertEquals(firstArrival.map(::conv), handled.map { it.batch.identityHash })
                handled.forEach { work ->
                    assertEquals(listOf("msg 0", "msg 1", "msg 2", "msg 3"), work.batch.events.map { it.body })
                }
                assertEquals(0, dispatcher.pendingConversations)
                // O relógio do robô foi gravado na primeira vez que cada mensagem apareceu.
                val first = handled.first()
                first.batch.events.forEach { e -> assertEquals(e.timestamp, first.receivedAt[e.eventKey]) }
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
        }

    @Test(timeout = 30_000)
    fun `customer who sends more messages keeps first place and is processed once with the latest snapshot`() =
        runBlocking {
            val fakeClock = AtomicLong(5_000_000L)
            val blocker = conv(9_999)
            val a = conv(1)
            val b = conv(2)
            val release = CompletableDeferred<Unit>()
            val blockerStarted = CompletableDeferred<Unit>()
            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val twoDone = CompletableDeferred<Unit>()
            val scope = newScope()
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { fakeClock.get() },
                processAttempt = { work ->
                    if (work.batch.identityHash == blocker) {
                        blockerStarted.complete(Unit)
                        release.await()
                    } else {
                        handled += work
                        if (handled.size == 2) twoDone.complete(Unit)
                    }
                    null
                },
            )
            try {
                dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker")
                withTimeout(10_000) { blockerStarted.await() }

                val aEvents = mutableListOf<OperationalEvent>()
                aEvents += ev(a, 0, fakeClock.addAndGet(10))
                assertTrue(dispatcher.enqueue(snapshot(a, aEvents.toList()), "k-a"))
                assertTrue(dispatcher.enqueue(snapshot(b, listOf(ev(b, 0, fakeClock.addAndGet(10)))), "k-b"))
                repeat(3) { n ->
                    aEvents += ev(a, n + 1, fakeClock.addAndGet(10))
                    assertTrue(dispatcher.enqueue(snapshot(a, aEvents.toList()), "k-a-$n"))
                }
                assertEquals(2, dispatcher.pendingConversations)

                release.complete(Unit)
                withTimeout(10_000) { twoDone.await() }
                delay(200)

                assertEquals(listOf(a, b), handled.map { it.batch.identityHash })
                assertEquals(listOf("msg 0", "msg 1", "msg 2", "msg 3"), handled[0].batch.events.map { it.body })
                assertEquals("k-a-2", handled[0].notificationKey)
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
        }

    @Test(timeout = 30_000)
    fun `replacement never touches the item already in processing and goes behind those already waiting`() =
        runBlocking {
            val fakeClock = AtomicLong(5_000_000L)
            val a = conv(1)
            val b = conv(2)
            val release = CompletableDeferred<Unit>()
            val aStarted = CompletableDeferred<Unit>()
            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val threeDone = CompletableDeferred<Unit>()
            val scope = newScope()
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { fakeClock.get() },
                processAttempt = { work ->
                    handled += work
                    if (handled.size == 1) {
                        aStarted.complete(Unit)
                        release.await()
                    }
                    if (handled.size == 3) threeDone.complete(Unit)
                    null
                },
            )
            try {
                val first = snapshot(a, listOf(ev(a, 0, fakeClock.addAndGet(10))))
                dispatcher.enqueue(first, "k-a1")
                withTimeout(10_000) { aStarted.await() }
                assertTrue(dispatcher.enqueue(snapshot(b, listOf(ev(b, 0, fakeClock.addAndGet(10)))), "k-b"))
                val second = snapshot(a, first.events + ev(a, 1, fakeClock.addAndGet(10)))
                assertTrue(dispatcher.enqueue(second, "k-a2"))
                assertEquals("B e a nova versão de A esperando", 2, dispatcher.pendingConversations)

                release.complete(Unit)
                withTimeout(10_000) { threeDone.await() }

                assertEquals(listOf(a, b, a), handled.map { it.batch.identityHash })
                assertEquals("o item em andamento continua com a versão que ele recebeu", first, handled[0].batch)
                assertEquals(second, handled[2].batch)
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
        }

    @Test(timeout = 30_000)
    fun `retry of a conversation that already has a newer snapshot waiting does not take a second place`() =
        runBlocking {
            val fakeClock = AtomicLong(5_000_000L)
            val a = conv(1)
            val b = conv(2)
            val releaseA = CompletableDeferred<Unit>()
            val aStarted = CompletableDeferred<Unit>()
            val releaseB = CompletableDeferred<Unit>()
            val bStarted = CompletableDeferred<Unit>()
            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val scope = newScope()
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { fakeClock.get() },
                processAttempt = { work ->
                    handled += work
                    when {
                        work.batch.identityHash == a && work.attempt == 0 && handled.count { it.batch.identityHash == a } == 1 -> {
                            aStarted.complete(Unit)
                            releaseA.await()
                            RetryDirective(fakeClock.get() + 1)
                        }
                        work.batch.identityHash == b -> {
                            bStarted.complete(Unit)
                            releaseB.await()
                            null
                        }
                        else -> null
                    }
                },
            )
            try {
                val s1 = snapshot(a, listOf(ev(a, 0, fakeClock.addAndGet(10))))
                dispatcher.enqueue(s1, "k-a1")
                withTimeout(10_000) { aStarted.await() }
                dispatcher.enqueue(snapshot(b, listOf(ev(b, 0, fakeClock.addAndGet(10)))), "k-b")
                val s2 = snapshot(a, s1.events + ev(a, 1, fakeClock.addAndGet(10)))
                dispatcher.enqueue(s2, "k-a2")

                releaseA.complete(Unit) // A volta pedindo nova tentativa; B está na frente e A (versão nova) já espera.
                withTimeout(10_000) { bStarted.await() }
                delay(400) // o temporizador de 1 ms da nova tentativa dispara enquanto B é processado
                releaseB.complete(Unit)
                delay(400)

                assertEquals(
                    "a nova tentativa não pode ocupar uma segunda vaga nem passar na frente da versão nova",
                    listOf(a to 0, b to 0, a to 0),
                    handled.map { it.batch.identityHash to it.attempt },
                )
                assertEquals(s2, handled[2].batch)
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
        }

    @Test(timeout = 30_000)
    fun `own event of a replaced snapshot is carried to the replacement and arrival time keeps the first sighting`() =
        runBlocking {
            val fakeClock = AtomicLong(5_000_000L)
            val blocker = conv(9_999)
            val a = conv(1)
            val release = CompletableDeferred<Unit>()
            val blockerStarted = CompletableDeferred<Unit>()
            val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
            val done = CompletableDeferred<Unit>()
            val scope = newScope()
            val dispatcher = OperationalEventDispatcher(
                scope = scope,
                now = { fakeClock.get() },
                processAttempt = { work ->
                    if (work.batch.identityHash == blocker) {
                        blockerStarted.complete(Unit)
                        release.await()
                    } else {
                        handled += work
                        done.complete(Unit)
                    }
                    null
                },
            )
            try {
                dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker")
                withTimeout(10_000) { blockerStarted.await() }

                val m1 = ev(a, 1, fakeClock.get())
                val human = ev(a, 2, fakeClock.get() + 5, own = true, body = "Já respondi")
                val m3 = ev(a, 3, fakeClock.get() + 10)
                val m4 = ev(a, 4, fakeClock.get() + 20)
                fakeClock.addAndGet(100)
                dispatcher.enqueue(snapshot(a, listOf(m1, human)), "k-1")
                val firstSighting = fakeClock.get()
                fakeClock.addAndGet(10 * minute)
                // A notificação nova já não traz a resposta do dono; ela precisa chegar ao processador mesmo assim.
                dispatcher.enqueue(snapshot(a, listOf(m1, m3)), "k-2")
                dispatcher.enqueue(snapshot(a, listOf(m1, m3, m4)), "k-3")

                release.complete(Unit)
                withTimeout(10_000) { done.await() }

                val work = handled.single()
                assertEquals(listOf(m1, m3, m4), work.batch.events)
                assertEquals("evento próprio sai do 1º lote e continua carregado no 3º", listOf(human), work.carriedOwnEvents)
                assertEquals("batch.events só tem o que a notificação ao vivo tem", listOf(false, false, false), work.batch.events.map { it.own })
                assertEquals("chegada de m1 é a da 1ª vez que apareceu", firstSighting, work.receivedAt[m1.eventKey])
            } finally {
                dispatcher.stopAndJoin()
                scope.cancel()
            }
        }

    // ---------- prazo contado da chegada ----------

    @Test fun `message that arrived fresh is answered 20 minutes after it was sent`() = runBlocking {
        val sentAt = clock - 20 * minute
        val m = event("late-ok", "oi", time = sentAt)
        val result = processorAt(clock).process(batch(m), receivedAt = mapOf(m.eventKey to sentAt + 1_000L))
        assertEquals(SendResult.Sent, result)
        assertEquals(1, fake.sent.size)
    }

    @Test fun `message that arrived at the robot already 6 minutes old is not answered`() = runBlocking {
        val settings = settings()
        val sentAt = clock - 20 * minute
        val m = event("late-old", "oi", time = sentAt)
        val result = processorAt(clock, settings).process(batch(m), receivedAt = mapOf(m.eventKey to sentAt + 6 * minute))
        assertNull(result)
        assertTrue(fake.sent.isEmpty())
        assertNull(db.dao().conversation(chat))
        assertTrue(db.dao().outboxMessages().isEmpty())
        assertTrue(settings.lastDiagnostic.contains("5 minutos"))
    }

    @Test fun `message that arrived exactly 5 minutes old is still answered`() = runBlocking {
        val m = event("edge-arrival", "oi", time = clock - 10 * minute)
        assertEquals(
            SendResult.Sent,
            processorAt(clock).process(batch(m), receivedAt = mapOf(m.eventKey to m.timestamp + 5 * minute)),
        )
    }

    @Test fun `message that arrived fresh is answered at exactly 30 minutes`() = runBlocking {
        val m = event("edge-30", "oi", time = clock - 30 * minute)
        assertEquals(
            SendResult.Sent,
            processorAt(clock).process(batch(m), receivedAt = mapOf(m.eventKey to m.timestamp + 1_000L)),
        )
    }

    @Test fun `message that arrived fresh is not answered after 30 minutes`() = runBlocking {
        val settings = settings()
        val m = event("past-30", "oi", time = clock - 30 * minute - 1)
        assertNull(processorAt(clock, settings).process(batch(m), receivedAt = mapOf(m.eventKey to m.timestamp + 1_000L)))
        assertTrue(fake.sent.isEmpty())
        assertNull(db.dao().conversation(chat))
        assertFalse(hasReplyRow("reply:past-30"))
        assertTrue(settings.lastDiagnostic.contains("5 minutos"))
    }

    @Test fun `without arrival time the old five minute rule still applies`() = runBlocking {
        assertNull(processorAt(clock).process(batch(event("no-arrival", time = clock - 6 * minute))))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `future and invalid timestamps stay refused even with an arrival time`() = runBlocking {
        val future = event("fut", time = clock + 1)
        val invalid = event("inv", time = 0)
        assertNull(processorAt(clock).process(batch(future), receivedAt = mapOf(future.eventKey to clock)))
        assertNull(processorAt(clock).process(batch(invalid), receivedAt = mapOf(invalid.eventKey to clock)))
        assertTrue(fake.sent.isEmpty())
    }

    private suspend fun hasReplyRow(id: String) = db.dao().outboxMessage(id) != null

    // ---------- prazo no adaptador ----------

    private val self get() = Person.Builder().setName("Loja").setKey("self").build()
    private val peer get() = Person.Builder().setName("Cliente").setKey("peer").build()
    private fun notificationAt(messageAt: Long): StatusBarNotification {
        val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply"), PendingIntent.FLAG_UPDATE_CURRENT)
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build()).build()
        val style = Notification.MessagingStyle(self).setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message("oi", messageAt, peer))
        val value = Notification.Builder(RuntimeEnvironment.getApplication(), "test")
            .setShortcutId("chat").setStyle(style).addAction(action).build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, value, Process.myUserHandle(), messageAt)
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

    @Test fun `adapter answers a message that arrived fresh 20 minutes ago but refuses one that arrived 6 minutes old`() = runBlocking {
        val sentAt = 1_000L
        val current = notificationAt(sentAt)
        val parsed = requireNotNull(OperationalNotificationParser.parse(current.packageName, 7, current.notification))
        val key = parsed.events.last { !it.own }.eventKey
        val now = sentAt + 20 * minute

        assertEquals(
            SendResult.Sent,
            adapterFor(current, parsed, now, mapOf(key to sentAt + 1_000L)).send(parsed.identityHash, "Resposta"),
        )
        assertEquals(
            SendResult.Unavailable("Evento fora do prazo"),
            adapterFor(current, parsed, now, mapOf(key to sentAt + 6 * minute)).send(parsed.identityHash, "Resposta"),
        )
        assertEquals(
            "chegou fresca mas já passou de 30 min",
            SendResult.Unavailable("Evento fora do prazo"),
            adapterFor(current, parsed, sentAt + 31 * minute, mapOf(key to sentAt + 1_000L)).send(parsed.identityHash, "Resposta"),
        )
        assertEquals(
            "sem hora de chegada vale a regra antiga de 5 min",
            SendResult.Unavailable("Evento fora do prazo"),
            adapterFor(current, parsed, now, emptyMap()).send(parsed.identityHash, "Resposta"),
        )
        assertEquals(
            "relógio adiantado continua recusado",
            SendResult.Unavailable("Evento fora do prazo"),
            adapterFor(current, parsed, sentAt - 1, mapOf(key to sentAt)).send(parsed.identityHash, "Resposta"),
        )
    }

    // ---------- evento próprio carregado ----------

    @Test fun `carried own event pauses the conversation just like an unseen own event in the batch`() = runBlocking {
        val replies = fake.sent.size
        val human = event("owner-carried", "Pode deixar que eu te atendo por aqui", own = true, time = clock - 2)
        val m2 = event("m2", "oi", time = clock - 1)
        val result = processorAt(clock).process(
            batch(m2),
            receivedAt = mapOf(m2.eventKey to clock - 1, human.eventKey to clock - 2),
            carriedOwnEvents = listOf(human),
        )
        assertNull(result)
        assertTrue(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("owner-carried"))
        assertEquals(replies, fake.sent.size)
        assertFalse(hasReplyRow("reply:m2"))
    }

    @Test fun `carried echo of a robot reply does not pause`() = runBlocking {
        assertEquals(SendResult.Sent, processorAt(clock).process(batch(event("m1", "oi", time = clock - 3))))
        val robotReply = fake.sent.single().second
        val echo = event("echo-carried", robotReply, own = true, time = clock - 2)
        val m2 = event("m2", "1", time = clock - 1)

        val result = processorAt(clock).process(batch(m2), carriedOwnEvents = listOf(echo))

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent("echo-carried"))
        assertEquals(2, fake.sent.size)
    }

    @Test fun `carried own event is recorded as seen when the conversation is already with the owner`() = runBlocking {
        bindings.pause(chat, now = clock)
        val human = event("owner-while-paused", "já vi", own = true, time = clock - 2)
        assertNull(processorAt(clock).process(batch(event("m2", "oi", time = clock - 1)), carriedOwnEvents = listOf(human)))
        assertTrue(hasInboundEvent("owner-while-paused"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test fun `carried own event older than the window is ignored like any old event`() = runBlocking {
        // Fala do dono vale por 1 hora (prazo da pausa); com 70 min já é velha e o robô segue.
        val oldHuman = event("owner-old", "oi, sou eu", own = true, time = clock - 70 * minute)
        val m2 = event("m2", "oi", time = clock - 1)
        val result = processorAt(clock).process(
            batch(m2),
            receivedAt = mapOf(m2.eventKey to clock - 1, oldHuman.eventKey to oldHuman.timestamp + 1_000L),
            carriedOwnEvents = listOf(oldHuman),
        )
        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
    }

    @Test fun `owner reply seen 6 minutes late after a listener outage still pauses the conversation`() = runBlocking {
        val t1000 = Instant.parse("2026-09-16T13:00:00Z").toEpochMilli() // 10:00 America/Sao_Paulo
        val t100030 = t1000 + 30_000L
        val t100630 = t1000 + 6 * minute + 30_000L
        val oi = event("outage-oi", "oi", own = false, time = t1000)
        val owner = event("outage-owner", "Pode deixar que eu te atendo", own = true, time = t100030)
        val client = event("outage-client", "tudo bem?", own = false, time = t100630)
        val received = mapOf(
            oi.eventKey to t100630,
            owner.eventKey to t100630,
            client.eventKey to t100630,
        )

        val result = processorAt(t100630).process(batch(oi, owner, client), receivedAt = received)

        assertNull("fala do barbeiro vista 6 min depois de queda do ouvinte precisa calar o robô", result)
        assertTrue(bindings.get(chat)!!.paused)
        assertTrue(hasInboundEvent(owner.eventKey))
        assertTrue(fake.sent.isEmpty())
        assertFalse(hasReplyRow("reply:${client.eventKey}"))

        // Após devolver ao robô, a mesma fala já registrada (e anterior a automationSince) não pausa de novo.
        assertTrue(bindings.resume(chat, t100630))
        val later = t100630 + 1_000L
        val followUp = event("outage-after-resume", "oi", own = false, time = later)
        val afterResume = processorAt(later).process(
            batch(owner, followUp),
            receivedAt = mapOf(owner.eventKey to t100630, followUp.eventKey to later),
        )
        assertEquals(SendResult.Sent, afterResume)
        assertFalse(bindings.get(chat)!!.paused)
    }

    // ---------- fila + processador juntos ----------

    @Test(timeout = 60_000)
    fun `coalesced snapshot still pauses for the owner and leaves the earlier sent reply untouched`() = runBlocking {
        // Resposta anterior já ENVIADA: a "1" da adega depende dela continuar como está.
        assertEquals(SendResult.Sent, processorAt(clock).process(batch(event("m1", "oi", time = clock - 10_000))))
        val robotReply = fake.sent.single().second
        val before = requireNotNull(db.dao().outboxMessage("reply:m1"))
        assertEquals("SENT", before.state)

        val blocker = conv(9_999)
        val release = CompletableDeferred<Unit>()
        val blockerStarted = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val results = CopyOnWriteArrayList<SendResult?>()
        val calls = AtomicInteger(0)
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                if (work.batch.identityHash == blocker) {
                    blockerStarted.complete(Unit)
                    release.await()
                } else {
                    calls.incrementAndGet()
                    results += processorAt(clock).process(work.batch, work.receivedAt, work.carriedOwnEvents)
                    done.complete(Unit)
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, clock - 1))), "k-blocker")
            withTimeout(10_000) { blockerStarted.await() }

            val m1 = event("m1", "oi", time = clock - 10_000)
            val echo = event("echo-e2e", robotReply, own = true, time = clock - 5_000)
            val human = event("human-e2e", "Pode deixar que eu atendo", own = true, time = clock - 4_000)
            val m2 = event("m2", "1", time = clock - 3_000)
            // Versão 1 (esperando na fila) tem o eco do robô e a fala do dono; a versão 2 não traz nenhum dos dois.
            dispatcher.enqueue(snapshot(chat, listOf(m1, echo, human, m2)), "k-1")
            dispatcher.enqueue(snapshot(chat, listOf(m1, m2, event("m3", "quero cortar", time = clock - 2_000))), "k-2")
            assertEquals(1, dispatcher.pendingConversations)

            release.complete(Unit)
            withTimeout(20_000) { done.await() }

            assertEquals(1, calls.get())
            assertNull("o dono respondeu: sem resposta do robô", results.single())
            assertTrue(bindings.get(chat)!!.paused)
            assertTrue(hasInboundEvent("human-e2e"))
            assertEquals("nenhuma resposta nova", 1, fake.sent.size)
            val after = requireNotNull(db.dao().outboxMessage("reply:m1"))
            // A fala do dono zera só a hora do envio: um "ok" posterior não vale para o que estava na tela.
            assertEquals("a resposta já enviada não muda", before.copy(nextAttemptAt = 0L), after)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `owner reply of 62 minutes in a replaced snapshot is still carried to the replacement`() = runBlocking {
        // O ouvinte voltou depois de uma queda: A = [Você 08:58, cliente 09:30] espera atrás de outras conversas e B,
        // sem a linha "Você", a substitui. A fala já tem 62 min, mas a janela de cegueira ainda a faz valer.
        val fakeClock = AtomicLong(10_000_000_000L)
        val blocker = conv(9_999)
        val a = conv(1)
        val release = CompletableDeferred<Unit>()
        val blockerStarted = CompletableDeferred<Unit>()
        val handled = CopyOnWriteArrayList<QueuedOperationalWork>()
        val done = CompletableDeferred<Unit>()
        val scope = newScope()
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { fakeClock.get() },
            processAttempt = { work ->
                if (work.batch.identityHash == blocker) {
                    blockerStarted.complete(Unit)
                    release.await()
                } else {
                    handled += work
                    done.complete(Unit)
                }
                null
            },
        )
        try {
            dispatcher.enqueue(snapshot(blocker, listOf(ev(blocker, 0, fakeClock.get()))), "k-blocker")
            withTimeout(10_000) { blockerStarted.await() }

            val now = fakeClock.get()
            val human = ev(a, 2, now - 62 * minute, own = true, body = "Pode vir às 15h")
            val m1 = ev(a, 1, now - 30 * minute)
            val m4 = ev(a, 4, now - 1_000L)
            dispatcher.enqueue(snapshot(a, listOf(human, m1)), "k-1")
            fakeClock.addAndGet(20_000L)
            dispatcher.enqueue(snapshot(a, listOf(m1, m4)), "k-2")

            release.complete(Unit)
            withTimeout(10_000) { done.await() }

            val work = handled.single()
            assertEquals(listOf(m1, m4), work.batch.events)
            assertEquals("a fala de 62 min continua carregada", listOf(human), work.carriedOwnEvents)
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }
}
