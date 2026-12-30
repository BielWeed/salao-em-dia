package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Testes da correção de precedência em `hasOwnBetween` para ecos carregados em `carriedOwnEvents`
 * (timestamps truncados para segundos pelo WhatsApp e rajadas de mensagens repetidas).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class OwnInCarriedRepeat05100Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private val fake = FakeMessagingAdapter()
    private val chat = "wa:" + "a".repeat(64)
    private val otherChat = "wa:" + "b".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()

    @Before
    fun setup() = runBlocking {
        context.deleteDatabase("oic05100.db")
        db = Room.databaseBuilder(context, AppDatabase::class.java, "oic05100.db").build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "Cliente", ""))
        db.dao().saveClient(ClientEntity("client-other", "Outro", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        bindings.observe(chat, "Cliente", clock - 60_000L)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0))
        bindings.observe(otherChat, "Outro", clock - 60_000L)
        assertTrue(bindings.link(otherChat, "client-other"))
        assertTrue(bindings.resume(otherChat, 0))
    }

    @After
    fun teardown() {
        db.close()
        context.deleteDatabase("oic05100.db")
    }

    private fun event(
        id: String,
        body: String = "1",
        own: Boolean = false,
        time: Long = clock - 1_000L,
    ) = OperationalEvent(id, body, time, own)

    private fun batch(vararg events: OperationalEvent, conv: String = chat, label: String = "Cliente") =
        OperationalBatch(conv, OperationalIdentitySource.SHORTCUT, label, events.toList())

    private fun processor(
        now: Long = clock,
        replyPacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
    ) = OperationalMessageProcessor(
        db = db,
        adapter = fake,
        enabled = { true },
        now = { now },
        replyPacing = replyPacing,
        snapshotCurrent = snapshotCurrent,
    )

    private fun hasInboundEvent(eventKey: String): Boolean =
        db.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("SELECT 1 FROM inbound_events WHERE eventKey = ? LIMIT 1", arrayOf<Any>(eventKey)),
        ).use { cursor -> cursor.moveToFirst() }

    private suspend fun sendGreetingForEcho(prefix: String, conv: String = chat, label: String = "Cliente"): String {
        val hi = event("$prefix-hi", "oi", time = clock - 10_000L)
        assertEquals(SendResult.Sent, processor().process(batch(hi, conv = conv, label = label)))
        return fake.sent.last { it.first == conv }.second
    }

    private class MemoryCacheStore(
        private val initial: DispatcherCacheSnapshot,
    ) : DispatcherCacheStore {
        override fun read(): DispatcherCacheSnapshot = initial
        override fun write(snapshot: DispatcherCacheSnapshot, capturedEpoch: Long): Boolean = true
        override fun clear() {}
    }

    @Test(timeout = 30_000)
    fun `same second burst with carried echo before first message ignores repeated one`() = runBlocking {
        val echoBody = sendGreetingForEcho("c1")
        val repliesBefore = fake.sent.size
        val t = clock - 1_000L
        val own = event("c1-own", echoBody, own = true, time = t)
        val e1 = event("c1-e1", "1", time = t)
        val e2 = event("c1-e2", "1.", time = t)

        val result = processor().process(
            batch = batch(e1, e2),
            carriedOwnEvents = listOf(own),
            carriedOwnPrecedence = mapOf(own.eventKey to emptySet()),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertEquals(repliesBefore + 1, fake.sent.size)
        assertEquals("SENT", db.dao().outboxMessage("reply:${e1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${e2.eventKey}"))
        assertTrue(hasInboundEvent(e2.eventKey))
    }

    @Test(timeout = 30_000)
    fun `same second burst with carried echo after unrelated inbound still ignores repeated one`() = runBlocking {
        val echoBody = sendGreetingForEcho("c2")
        val repliesBefore = fake.sent.size
        val t = clock - 1_000L
        val own = event("c2-own", echoBody, own = true, time = t)
        val e1 = event("c2-e1", "1", time = t)
        val e2 = event("c2-e2", "1.", time = t)

        val result = processor().process(
            batch = batch(e1, e2),
            carriedOwnEvents = listOf(own),
            carriedOwnPrecedence = mapOf(own.eventKey to setOf("c2-e0")),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertEquals(repliesBefore + 1, fake.sent.size)
        assertEquals("SENT", db.dao().outboxMessage("reply:${e1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${e2.eventKey}"))
        assertTrue(hasInboundEvent(e2.eventKey))
    }

    @Test(timeout = 30_000)
    fun `same second burst with carried echo between messages processes both messages`() = runBlocking {
        val echoBody = sendGreetingForEcho("c3")
        val t = clock - 1_000L
        val own = event("c3-own", echoBody, own = true, time = t)
        val e1 = event("c3-e1", "1", time = t)
        val e2 = event("c3-e2", "1.", time = t)

        val result = processor().process(
            batch = batch(e1, e2),
            carriedOwnEvents = listOf(own),
            carriedOwnPrecedence = mapOf(own.eventKey to setOf(e1.eventKey)),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:${e1.eventKey}")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:${e2.eventKey}")?.state)
    }

    @Test(timeout = 30_000)
    fun `same second burst with carried echo after second message ignores repeated one`() = runBlocking {
        val echoBody = sendGreetingForEcho("c4")
        val repliesBefore = fake.sent.size
        val t = clock - 1_000L
        val own = event("c4-own", echoBody, own = true, time = t)
        val e1 = event("c4-e1", "1", time = t)
        val e2 = event("c4-e2", "1.", time = t)

        val result = processor().process(
            batch = batch(e1, e2),
            carriedOwnEvents = listOf(own),
            carriedOwnPrecedence = mapOf(own.eventKey to setOf(e1.eventKey, e2.eventKey)),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertEquals(repliesBefore + 1, fake.sent.size)
        assertEquals("SENT", db.dao().outboxMessage("reply:${e1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${e2.eventKey}"))
        assertTrue(hasInboundEvent(e2.eventKey))
    }

    @Test(timeout = 30_000)
    fun `cross second boundary with carried echo at prev second after prev processes both`() = runBlocking {
        val echoBody = sendGreetingForEcho("c5")
        val prevT = clock - 2_000L
        val currT = clock - 1_000L
        val own = event("c5-own", echoBody, own = true, time = prevT)
        val e1 = event("c5-e1", "1", time = prevT)
        val e2 = event("c5-e2", "1.", time = currT)

        val result = processor().process(
            batch = batch(e1, e2),
            carriedOwnEvents = listOf(own),
            carriedOwnPrecedence = mapOf(own.eventKey to setOf(e1.eventKey)),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:${e1.eventKey}")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:${e2.eventKey}")?.state)
    }

    @Test(timeout = 30_000)
    fun `cross second boundary with carried echo at curr second before curr processes both`() = runBlocking {
        val echoBody = sendGreetingForEcho("c6")
        val prevT = clock - 2_000L
        val currT = clock - 1_000L
        val own = event("c6-own", echoBody, own = true, time = currT)
        val e1 = event("c6-e1", "1", time = prevT)
        val e2 = event("c6-e2", "1.", time = currT)

        val result = processor().process(
            batch = batch(e1, e2),
            carriedOwnEvents = listOf(own),
            carriedOwnPrecedence = mapOf(own.eventKey to emptySet()),
        )

        assertEquals(SendResult.Sent, result)
        assertFalse(bindings.get(chat)!!.paused)
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:${e1.eventKey}")?.state)
        assertEquals("SENT", db.dao().outboxMessage("reply:${e2.eventKey}")?.state)
    }

    @Test(timeout = 30_000)
    fun `cross second boundary with carried echo before prev or after curr ignores repeated one`() = runBlocking {
        val echoA = sendGreetingForEcho("c7a", conv = chat, label = "Cliente")
        val prevT = clock - 2_000L
        val currT = clock - 1_000L
        val ownBeforePrev = event("c7a-own", echoA, own = true, time = prevT)
        val a1 = event("c7a-e1", "1", time = prevT)
        val a2 = event("c7a-e2", "1.", time = currT)

        val resA = processor().process(
            batch = batch(a1, a2, conv = chat, label = "Cliente"),
            carriedOwnEvents = listOf(ownBeforePrev),
            carriedOwnPrecedence = mapOf(ownBeforePrev.eventKey to emptySet()),
        )
        assertEquals(SendResult.Sent, resA)
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertEquals("SERVICES", db.menus().get(chat)?.kind)
        assertEquals("SENT", db.dao().outboxMessage("reply:${a1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${a2.eventKey}"))
        assertTrue(hasInboundEvent(a2.eventKey))

        val echoB = sendGreetingForEcho("c7b", conv = otherChat, label = "Outro")
        val ownAfterCurr = event("c7b-own", echoB, own = true, time = currT)
        val b1 = event("c7b-e1", "1", time = prevT)
        val b2 = event("c7b-e2", "1.", time = currT)

        val resB = processor().process(
            batch = batch(b1, b2, conv = otherChat, label = "Outro"),
            carriedOwnEvents = listOf(ownAfterCurr),
            carriedOwnPrecedence = mapOf(ownAfterCurr.eventKey to setOf(b2.eventKey)),
        )
        assertEquals(SendResult.Sent, resB)
        assertEquals("SERVICE", db.dao().conversation(otherChat)?.step)
        assertEquals("SERVICES", db.menus().get(otherChat)?.kind)
        assertEquals("SENT", db.dao().outboxMessage("reply:${b1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${b2.eventKey}"))
        assertTrue(hasInboundEvent(b2.eventKey))
    }

    @Test(timeout = 30_000)
    fun `legacy fallback without metadata ignores same second echo and honors strict cross second range`() = runBlocking {
        // Sem metadado e mesmo segundo: não trata eco anterior como estando entre dois "1" em rajada.
        val echoA = sendGreetingForEcho("c8a", conv = chat, label = "Cliente")
        val t = clock - 1_000L
        val aOwn = event("c8a-own", echoA, own = true, time = t)
        val a1 = event("c8a-e1", "1", time = t)
        val a2 = event("c8a-e2", "1.", time = t)

        assertEquals(SendResult.Sent, processor().process(batch(a1, a2), carriedOwnEvents = listOf(aOwn)))
        assertEquals("SERVICE", db.dao().conversation(chat)?.step)
        assertNull(db.dao().outboxMessage("reply:${a2.eventKey}"))
        assertTrue(hasInboundEvent(a2.eventKey))

        // Sem metadado e segundos distintos com eco em prev.timestamp: processa ambos.
        val echoB = sendGreetingForEcho("c8b", conv = otherChat, label = "Outro")
        val prevT = clock - 2_000L
        val currT = clock - 1_000L
        val bOwn = event("c8b-own", echoB, own = true, time = prevT)
        val b1 = event("c8b-e1", "1", time = prevT)
        val b2 = event("c8b-e2", "1.", time = currT)

        assertEquals(
            SendResult.Sent,
            processor().process(batch(b1, b2, conv = otherChat, label = "Outro"), carriedOwnEvents = listOf(bOwn)),
        )
        assertEquals("PROFESSIONAL", db.dao().conversation(otherChat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:${b2.eventKey}")?.state)
    }

    @Test(timeout = 30_000)
    fun `legacy fallback without metadata accepts curr second echo and rejects echo outside range`() = runBlocking {
        val echoA = sendGreetingForEcho("c9a", conv = chat, label = "Cliente")
        val prevT = clock - 2_000L
        val currT = clock - 1_000L
        val aOwn = event("c9a-own", echoA, own = true, time = currT)
        val a1 = event("c9a-e1", "1", time = prevT)
        val a2 = event("c9a-e2", "1.", time = currT)

        assertEquals(SendResult.Sent, processor().process(batch(a1, a2), carriedOwnEvents = listOf(aOwn)))
        assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
        assertEquals("SENT", db.dao().outboxMessage("reply:${a2.eventKey}")?.state)

        // Eco antes de prev.timestamp (prevT - 1) ou depois de curr.timestamp (currT + 1) fica fora do intervalo.
        val echoB = sendGreetingForEcho("c9b", conv = otherChat, label = "Outro")
        val bOwnBefore = event("c9b-own-before", echoB, own = true, time = prevT - 1L)
        val bOwnAfter = event("c9b-own-after", echoB, own = true, time = currT + 1L)
        val b1 = event("c9b-e1", "1", time = prevT)
        val b2 = event("c9b-e2", "1.", time = currT)

        assertEquals(
            SendResult.Sent,
            processor().process(
                batch(b1, b2, conv = otherChat, label = "Outro"),
                carriedOwnEvents = listOf(bOwnBefore, bOwnAfter),
            ),
        )
        assertEquals("SERVICE", db.dao().conversation(otherChat)?.step)
        assertNull(db.dao().outboxMessage("reply:${b2.eventKey}"))
        assertTrue(hasInboundEvent(b2.eventKey))
    }

    @Test(timeout = 30_000)
    fun `continued pending repeat honors carried echo precedence on seen middle message`() = runBlocking {
        // Caso A: eco anterior (preceded = emptySet) não quebra a cadeia de repetição de e1 PENDING -> e2 visto -> e3 novo.
        val echoA = sendGreetingForEcho("c10a", conv = chat, label = "Cliente")
        val t = clock - 1_000L
        val aOwn = event("c10a-own", echoA, own = true, time = t)
        val a1 = event("c10a-e1", "1", time = t)
        val a2 = event("c10a-e2", "1.", time = t)
        val a3 = event("c10a-e3", "1..", time = t)
        var validA = true
        assertNull(
            processor(now = t, replyPacing = ReplyPacing { validA = false }, snapshotCurrent = { validA })
                .process(batch(a1)),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:${a1.eventKey}")?.state)
        db.dao().insertEvent(InboundEventEntity(a2.eventKey, t))

        assertEquals(
            SendResult.Sent,
            processor().process(
                batch = batch(a1, a2, a3),
                carriedOwnEvents = listOf(aOwn),
                carriedOwnPrecedence = mapOf(aOwn.eventKey to emptySet()),
            ),
        )
        assertEquals("SENT", db.dao().outboxMessage("reply:${a1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${a2.eventKey}"))
        assertNull(db.dao().outboxMessage("reply:${a3.eventKey}"))
        assertTrue(hasInboundEvent(a3.eventKey))

        // Caso B: eco entre e1 e e2 (preceded = {e1}) quebra a cadeia -> e3 torna-se elegível e substitui e1 PENDING.
        val echoB = sendGreetingForEcho("c10b", conv = otherChat, label = "Outro")
        val bOwn = event("c10b-own", echoB, own = true, time = t)
        val b1 = event("c10b-e1", "1", time = t)
        val b2 = event("c10b-e2", "1.", time = t)
        val b3 = event("c10b-e3", "1..", time = t)
        var validB = true
        assertNull(
            processor(now = t, replyPacing = ReplyPacing { validB = false }, snapshotCurrent = { validB })
                .process(batch(b1, conv = otherChat, label = "Outro")),
        )
        assertEquals("PENDING", db.dao().outboxMessage("reply:${b1.eventKey}")?.state)
        db.dao().insertEvent(InboundEventEntity(b2.eventKey, t))

        assertEquals(
            SendResult.Sent,
            processor().process(
                batch = batch(b1, b2, b3, conv = otherChat, label = "Outro"),
                carriedOwnEvents = listOf(bOwn),
                carriedOwnPrecedence = mapOf(bOwn.eventKey to setOf(b1.eventKey)),
            ),
        )
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:${b1.eventKey}")?.state)
        assertNull(db.dao().outboxMessage("reply:${b2.eventKey}"))
        assertEquals("SENT", db.dao().outboxMessage("reply:${b3.eventKey}")?.state)
        assertTrue(hasInboundEvent(b3.eventKey))
    }

    @Test(timeout = 30_000)
    fun `dispatcher preserves empty precedence when replacing queued snapshot and suppresses false split`() = runBlocking {
        val echoBody = sendGreetingForEcho("c11")
        val repliesBefore = fake.sent.size
        val t = clock - 1_000L
        val own = event("c11-own", echoBody, own = true, time = t)
        val e1 = event("c11-e1", "1", time = t)
        val e2 = event("c11-e2", "1.", time = t)
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                when (work.batch.identityHash) {
                    otherChat -> {
                        blockerStarted.complete(Unit)
                        releaseBlocker.await()
                    }
                    chat -> delivered.complete(work)
                }
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch(event("blk", "oi", time = t), conv = otherChat, label = "Outro"), "k-blk"))
            withTimeout(10_000L) { blockerStarted.await() }
            assertTrue(dispatcher.enqueue(batch(own), "k-1"))
            assertTrue(dispatcher.enqueue(batch(e1, e2), "k-2"))
            releaseBlocker.complete(Unit)

            val work = withTimeout(10_000L) { delivered.await() }
            assertEquals(listOf(own), work.carriedOwnEvents)
            assertTrue("precedência vazia deve permanecer presente no mapa", own.eventKey in work.carriedOwnPrecedence)
            assertEquals(emptySet<String>(), work.carriedOwnPrecedence[own.eventKey])

            val result = processor().process(
                batch = work.batch,
                receivedAt = work.receivedAt,
                carriedOwnEvents = work.carriedOwnEvents,
                carriedOwnPrecedence = work.carriedOwnPrecedence,
            )
            assertEquals(SendResult.Sent, result)
            assertEquals("SERVICE", db.dao().conversation(chat)?.step)
            assertEquals(repliesBefore + 1, fake.sent.size)
            assertNull(db.dao().outboxMessage("reply:${e2.eventKey}"))
            assertTrue(hasInboundEvent(e2.eventKey))
        } finally {
            releaseBlocker.complete(Unit)
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher preserves precedence across rememberOwn chained replacement and retry`() = runBlocking {
        val echoBody = sendGreetingForEcho("c12")
        val t = clock - 1_000L
        val e1 = event("c12-e1", "1", time = t)
        val own = event("c12-own", echoBody, own = true, time = t)
        val e2 = event("c12-e2", "1.", time = t)
        val e3 = event("c12-e3", "2", time = t)
        val s1Started = CompletableDeferred<Unit>()
        val releaseS1 = CompletableDeferred<Unit>()
        val retryDone = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                when {
                    work.notificationKey == "k-1" -> {
                        s1Started.complete(Unit)
                        releaseS1.await()
                        null
                    }
                    work.notificationKey == "k-3" && work.attempt == 0 -> RetryDirective(clock + 10L)
                    work.notificationKey == "k-3" && work.attempt == 1 -> {
                        retryDone.complete(work)
                        null
                    }
                    else -> null
                }
            },
        )
        try {
            // s1 entra em execução (rememberOwn grava {e1}); s2 sem own substitui na fila e s3 substitui s2.
            assertTrue(dispatcher.enqueue(batch(e1, own), "k-1"))
            withTimeout(10_000L) { s1Started.await() }
            assertTrue(dispatcher.enqueue(batch(e2), "k-2"))
            assertTrue(dispatcher.enqueue(batch(e1, e2, e3), "k-3"))
            releaseS1.complete(Unit)

            val retried = withTimeout(10_000L) { retryDone.await() }
            assertEquals(listOf(own), retried.carriedOwnEvents)
            assertEquals(setOf(e1.eventKey), retried.carriedOwnPrecedence[own.eventKey])

            // Processa só o par (e1, e2) carregando o metadado que atravessou rememberOwn + s2 -> s3 + retry.
            val result = processor().process(
                batch = batch(e1, e2),
                receivedAt = retried.receivedAt,
                carriedOwnEvents = retried.carriedOwnEvents,
                carriedOwnPrecedence = retried.carriedOwnPrecedence,
            )
            assertEquals(SendResult.Sent, result)
            assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)
            assertEquals("SENT", db.dao().outboxMessage("reply:${e2.eventKey}")?.state)
        } finally {
            releaseS1.complete(Unit)
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher keeps own restored from legacy cache absent from carriedOwnPrecedence`() = runBlocking {
        val t = clock - 1_000L
        val restoredOwn = event("c13-own", "eco restaurado", own = true, time = t)
        val e1 = event("c13-e1", "1", time = t)
        val e2 = event("c13-e2", "1.", time = t)
        val store = MemoryCacheStore(
            DispatcherCacheSnapshot(
                ownConversations = listOf(
                    PersistedOwnConversation(
                        id = chat,
                        displayLabel = "Cliente",
                        identitySource = OperationalIdentitySource.SHORTCUT,
                        rememberedAt = clock - 500L,
                        receivedAt = mapOf(restoredOwn.eventKey to t),
                        events = listOf(restoredOwn),
                    ),
                ),
            ),
        )
        val delivered = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            cacheStore = store,
            processAttempt = { work ->
                delivered.complete(work)
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch(e1, e2), "k-restored"))
            val work = withTimeout(10_000L) { delivered.await() }
            assertEquals(listOf(restoredOwn), work.carriedOwnEvents)
            assertFalse(
                "eco restaurado sem metadado não pode ganhar emptySet falso",
                restoredOwn.eventKey in work.carriedOwnPrecedence,
            )
        } finally {
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher enforces 25 key precedence cap and omits keys outside carried own window`() = runBlocking {
        val t = clock - 1_000L
        val own = event("c14-own", "eco", own = true, time = t)
        val inbounds25 = (0 until 25).map { event("c14-in-$it", "msg $it", time = t) }
        val inbounds26 = (0 until 26).map { event("c14-ov-$it", "msg $it", time = t) }
        val own30 = (0 until 30).map { event("c14-own-$it", "eco $it", own = true, time = t + it) }
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        val deliveredChat = CompletableDeferred<QueuedOperationalWork>()
        val deliveredOther = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                when (work.notificationKey) {
                    "k-blk" -> {
                        blockerStarted.complete(Unit)
                        releaseBlocker.await()
                    }
                    "k-ov-end" -> deliveredChat.complete(work)
                    "k-25-end" -> deliveredOther.complete(work)
                }
                null
            },
        )
        try {
            val blkChat = "wa:" + "c".repeat(64)
            assertTrue(dispatcher.enqueue(batch(event("blk", "oi", time = t), conv = blkChat, label = "Blk"), "k-blk"))
            withTimeout(10_000L) { blockerStarted.await() }

            // 26 inbounds antes do mesmo own excede o teto de 25: chave omitida (fallback legado seguro).
            assertTrue(dispatcher.enqueue(batch(*(inbounds26 + own).toTypedArray(), conv = chat, label = "Cliente"), "k-ov"))
            assertTrue(dispatcher.enqueue(batch(event("c14-next", "1", time = t), conv = chat, label = "Cliente"), "k-ov-end"))

            // Exatamente 25 inbounds é aceito, e ao substituir 30 ecos apenas os 25 mais recentes ficam no mapa.
            assertTrue(dispatcher.enqueue(batch(*(inbounds25 + own).toTypedArray(), conv = otherChat, label = "Outro"), "k-25"))
            assertTrue(dispatcher.enqueue(batch(*own30.toTypedArray(), conv = otherChat, label = "Outro"), "k-30"))
            assertTrue(dispatcher.enqueue(batch(event("c14-o-next", "1", time = t + 40), conv = otherChat, label = "Outro"), "k-25-end"))
            releaseBlocker.complete(Unit)

            val ovWork = withTimeout(10_000L) { deliveredChat.await() }
            assertEquals(listOf(own), ovWork.carriedOwnEvents)
            assertFalse("overflow acima de 25 chaves deve cair no fallback", own.eventKey in ovWork.carriedOwnPrecedence)

            val capWork = withTimeout(10_000L) { deliveredOther.await() }
            assertEquals(25, capWork.carriedOwnEvents.size)
            val keptKeys = capWork.carriedOwnEvents.mapTo(HashSet()) { it.eventKey }
            assertTrue(
                "precedência não pode reter chaves descartadas pelo takeLast(25)",
                capWork.carriedOwnPrecedence.keys.all { it in keptKeys },
            )
            assertFalse("eco descartado pelo takeLast(25) não fica na janela", own.eventKey in capWork.carriedOwnPrecedence)
        } finally {
            releaseBlocker.complete(Unit)
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher keeps exact 25 inbound precedence keys without overflow`() = runBlocking {
        val t = clock - 1_000L
        val own = event("c15-own", "eco", own = true, time = t)
        val inbounds25 = (0 until 25).map { event("c15-in-$it", "msg $it", time = t) }
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                when (work.notificationKey) {
                    "k-blk" -> {
                        blockerStarted.complete(Unit)
                        releaseBlocker.await()
                    }
                    "k-25-end" -> delivered.complete(work)
                }
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch(event("blk", "oi", time = t), conv = otherChat, label = "Outro"), "k-blk"))
            withTimeout(10_000L) { blockerStarted.await() }
            assertTrue(dispatcher.enqueue(batch(*(inbounds25 + own).toTypedArray()), "k-25"))
            assertTrue(dispatcher.enqueue(batch(event("c15-next", "1", time = t)), "k-25-end"))
            releaseBlocker.complete(Unit)

            val work = withTimeout(10_000L) { delivered.await() }
            assertEquals(listOf(own), work.carriedOwnEvents)
            assertEquals(inbounds25.mapTo(HashSet()) { it.eventKey }, work.carriedOwnPrecedence[own.eventKey])
        } finally {
            releaseBlocker.complete(Unit)
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `dispatcher shares immutable precedence set across consecutive echoes at same timestamp`() = runBlocking {
        val t = clock - 1_000L
        val e1 = event("c16-e1", "msg 1", time = t)
        val own1 = event("c16-own-1", "eco 1", own = true, time = t)
        val own2 = event("c16-own-2", "eco 2", own = true, time = t)
        val e2 = event("c16-e2", "msg 2", time = t)
        val own3 = event("c16-own-3", "eco 3", own = true, time = t)
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<QueuedOperationalWork>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dispatcher = OperationalEventDispatcher(
            scope = scope,
            now = { clock },
            processAttempt = { work ->
                when (work.notificationKey) {
                    "k-blk" -> {
                        blockerStarted.complete(Unit)
                        releaseBlocker.await()
                    }
                    "k-end" -> delivered.complete(work)
                }
                null
            },
        )
        try {
            assertTrue(dispatcher.enqueue(batch(event("blk", "oi", time = t), conv = otherChat, label = "Outro"), "k-blk"))
            withTimeout(10_000L) { blockerStarted.await() }
            assertTrue(dispatcher.enqueue(batch(e1, own1, own2, e2, own3), "k-src"))
            assertTrue(dispatcher.enqueue(batch(event("c16-next", "1", time = t)), "k-end"))
            releaseBlocker.complete(Unit)

            val work = withTimeout(10_000L) { delivered.await() }
            val p1 = work.carriedOwnPrecedence[own1.eventKey]
            val p2 = work.carriedOwnPrecedence[own2.eventKey]
            val p3 = work.carriedOwnPrecedence[own3.eventKey]
            assertEquals(setOf(e1.eventKey), p1)
            assertSame("ecos seguidos no mesmo timestamp devem compartilhar o mesmo Set imutável", p1, p2)
            assertEquals(setOf(e1.eventKey, e2.eventKey), p3)
            assertNotSame("novo inbound deve gerar novo snapshot de precedência", p1, p3)
        } finally {
            releaseBlocker.complete(Unit)
            dispatcher.stopAndJoin()
            scope.cancel()
        }
    }
}
