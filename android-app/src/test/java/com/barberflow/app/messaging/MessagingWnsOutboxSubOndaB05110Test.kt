package com.barberflow.app.messaging

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.OutboxSend
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regressões da Sub-onda B do super-lote 05110-messaging-wns-outbox:
 * 1) OutboxDispatcher.claimOutbox não separa aviso de confirmação parceira em backoff
 *    (sem chamar claimOutbox nem rekeyClaimedOutbox); parceiros terminais ou attempts>=3 ficam fora.
 * 2) OutboxDispatcher catch(Exception) com tracksSendStart=true antes de sendStarted=true faz
 *    unclaimGroup, anexa cleanupError via addSuppressed e relança o erro original (vs adaptador sem
 *    tracksSendStart ou após sendStarted retornando Resultado incerto).
 * 3) OMP retorna null (não Sent) quando erase/manutenção conclui em NeedsPacing ou NeedsDismissedCheck,
 *    e preenche pendingBackoffRetryAt mesmo quando finalResult já é SendResult.Sent.
 * 4) OMP usa hasPendingConfirmationFrom para acionar NeedsDismissedCheck apenas enquanto restar
 *    confirmação PENDING com attempts < 3.
 * 5) OMP reseta nextAttemptAt != 0L (inclusive <= currentTime e negativo) em lote novo, e calcula
 *    maxPartnerRetryAt para confirmationIds em evaluateDispatchGateLocked e pós-dispatch == null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MessagingWnsOutboxSubOndaB05110Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val chat = "wa:" + "b".repeat(64)
    private val baseTime = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()

    private val claimExecutions = AtomicInteger(0)
    private val rekeyExecutions = AtomicInteger(0)
    private val unclaimExecutions = AtomicInteger(0)
    private val onUnclaimExecute = AtomicReference<((Int) -> Unit)?>(null)

    private lateinit var db: AppDatabase
    private lateinit var settings: MessagingSettings

    private fun openHookedDatabase(): AppDatabase {
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            wrapHelper(delegateFactory.create(config))
        }
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(factory)
            .build()
            .also { it.openHelper.writableDatabase }
    }

    private fun wrapHelper(delegate: SupportSQLiteOpenHelper): SupportSQLiteOpenHelper {
        val lock = Any()
        var cachedRaw: SupportSQLiteDatabase? = null
        var cachedWrapped: SupportSQLiteDatabase? = null
        fun wrapped(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (cachedRaw === raw && cachedWrapped != null) {
                cachedWrapped!!
            } else {
                val created = wrapDatabase(raw)
                cachedRaw = raw
                cachedWrapped = created
                created
            }
        }
        return Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getWritableDatabase" -> wrapped(delegate.writableDatabase)
                "getReadableDatabase" -> wrapped(delegate.readableDatabase)
                "toString" -> "SubOndaB05110HookedOpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "compileStatement" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    val stmt = invokeTarget(delegate, method, args) as SupportSQLiteStatement
                    when {
                        sql.contains("UPDATE outbox SET state='PENDING'", ignoreCase = true) &&
                            sql.contains("AND state='UNCERTAIN'", ignoreCase = true) &&
                            !sql.contains("nextAttemptAt", ignoreCase = true) ->
                            wrapCountingStatement(stmt, unclaimExecutions, "SubOndaBUnclaimStmt") { count ->
                                onUnclaimExecute.get()?.invoke(count)
                            }
                        sql.contains("UPDATE outbox SET state='UNCERTAIN'", ignoreCase = true) ->
                            wrapCountingStatement(stmt, claimExecutions, "SubOndaBClaimStmt")
                        sql.contains("UPDATE outbox SET deduplicationKey=", ignoreCase = true) ->
                            wrapCountingStatement(stmt, rekeyExecutions, "SubOndaBRekeyStmt")
                        else -> stmt
                    }
                }
                "toString" -> "SubOndaB05110HookedDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase

    private fun wrapCountingStatement(
        delegate: SupportSQLiteStatement,
        counter: AtomicInteger,
        label: String,
        onExecute: ((Int) -> Unit)? = null,
    ): SupportSQLiteStatement =
        Proxy.newProxyInstance(
            SupportSQLiteStatement::class.java.classLoader,
            arrayOf(SupportSQLiteStatement::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "executeUpdateDelete" -> {
                    val count = counter.incrementAndGet()
                    onExecute?.invoke(count)
                    invokeTarget(delegate, method, args)
                }
                "toString" -> label
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteStatement

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    @Before
    fun setUp() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        claimExecutions.set(0)
        rekeyExecutions.set(0)
        unclaimExecutions.set(0)
        onUnclaimExecute.set(null)
        db = openHookedDatabase()
        settings = MessagingSettings(context, now = { baseTime }).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
    }

    @After
    fun tearDown() {
        settings.setListenerConnected(false)
        settings.clearLocalData()
        db.close()
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun event(id: String, body: String, time: Long = baseTime, own: Boolean = false) =
        OperationalEvent(id, body, time, own)

    private fun batch(vararg events: OperationalEvent, chatId: String = chat) =
        OperationalBatch(chatId, OperationalIdentitySource.SHORTCUT, "Ana", events.toList())

    private suspend fun seedShop(
        chatId: String = chat,
        clientId: String = "client-1",
        step: String = "HUMAN",
        lastProcessedAt: Long = baseTime,
        nameConfirmed: Boolean = true,
    ) {
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(clientId, "Ana", "", nameConfirmed = nameConfirmed))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 1990))
        dao.saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        dao.saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        for (day in 1..7) {
            dao.saveWorkingHours(WorkingHoursEntity("wh-$day", "barber", day, 0, 24 * 60))
        }
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "Ana",
                clientId = clientId,
                paused = false,
                lastSeenAt = baseTime,
                automationSince = 0L,
                lastProcessedAt = lastProcessedAt,
            ),
        )
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chatId,
                clientId = clientId,
                step = step,
                service = null,
                professional = null,
                date = null,
                time = null,
                paused = false,
                updatedAt = lastProcessedAt,
                bookingKey = "bk-$chatId",
            ),
        )
    }

    private suspend fun seedAppointment(
        appointmentId: String,
        offsetMs: Long = 3_600_000L,
        clientId: String = "client-1",
    ) {
        val start = baseTime + offsetMs
        db.dao().insertAppointment(
            AppointmentEntity(
                id = appointmentId,
                clientId = clientId,
                professionalId = "barber",
                serviceId = "cut",
                startsAtEpochMs = start,
                endsAtEpochMs = start + 1_800_000L,
                status = "CONFIRMED",
                priceCents = 1990L,
                priceFrozen = true,
            ),
        )
    }

    // ---------- 1. OutboxDispatcher.claimOutbox não separa aviso de parceiro em backoff ----------

    @Test(timeout = 30_000)
    fun `dispatch does not claim or rekey notice when confirmation partner is in backoff`() = runBlocking {
        seedShop(step = "HUMAN", lastProcessedAt = 1_000L)
        val initialNoticeKey = HumanWaiting.handoffKey(chat, 1_000L, "ev-n")
        val dao = db.dao()
        dao.enqueue(
            OutboxEntity(
                id = "reply:n",
                conversationId = chat,
                body = "Já avisei a equipe.",
                deduplicationKey = initialNoticeKey,
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:c",
                conversationId = chat,
                body = "Horário confirmado!",
                deduplicationKey = "confirm:ev-c|a:apt-1",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = 5_000L,
            ),
        )
        val fake = FakeMessagingAdapter()
        val dispatcher = OutboxDispatcher(db = db, adapter = fake, pauseGate = { false }, now = { 2_000L })

        assertNull(dispatcher.dispatch("reply:n", withConfirmations = listOf("reply:c")))
        assertEquals("claimOutbox não deve disparar quando parceiro aguarda backoff", 0, claimExecutions.get())
        assertEquals("rekeyClaimedOutbox não deve alterar chave do aviso", 0, rekeyExecutions.get())
        assertTrue(fake.sent.isEmpty())

        val noticeAfter = requireNotNull(dao.outboxMessage("reply:n"))
        val partnerAfter = requireNotNull(dao.outboxMessage("reply:c"))
        assertEquals("PENDING", noticeAfter.state)
        assertEquals(0, noticeAfter.attempts)
        assertEquals(initialNoticeKey, noticeAfter.deduplicationKey)
        assertEquals("PENDING", partnerAfter.state)
        assertEquals(1, partnerAfter.attempts)
        assertEquals(5_000L, partnerAfter.nextAttemptAt)

        // Controle 1: parceiro CANCELLED (mesmo com nextAttemptAt futuro) fica fora de partnerRows e aviso sai sozinho.
        dao.cancelOutboxById("reply:c")
        assertEquals("CANCELLED", dao.outboxMessage("reply:c")?.state)

        assertEquals(SendResult.Sent, dispatcher.dispatch("reply:n", withConfirmations = listOf("reply:c")))
        assertEquals(1, claimExecutions.get())
        assertEquals(1, rekeyExecutions.get())
        assertEquals(listOf(chat to "Já avisei a equipe."), fake.sent)

        val noticeSent = requireNotNull(dao.outboxMessage("reply:n"))
        assertEquals("SENT", noticeSent.state)
        assertEquals(HumanWaiting.handoffKey(chat, 2_000L, "ev-n"), noticeSent.deduplicationKey)
        assertEquals("CANCELLED", dao.outboxMessage("reply:c")?.state)

        // Controle 2: parceiro PENDING com attempts >= 3 (esgotado) também fica fora de partnerRows.
        val notice2Key = HumanWaiting.waitKey(chat, 1_500L, "ev-n2")
        dao.enqueue(
            OutboxEntity(
                id = "reply:n2",
                conversationId = chat,
                body = "Lembrete da equipe.",
                deduplicationKey = notice2Key,
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:c-exhausted",
                conversationId = chat,
                body = "Confirmação esgotada.",
                deduplicationKey = "confirm:ev-ce|a:apt-2",
                state = "PENDING",
                attempts = 3,
                nextAttemptAt = 9_000L,
            ),
        )
        assertEquals(SendResult.Sent, dispatcher.dispatch("reply:n2", withConfirmations = listOf("reply:c-exhausted")))
        assertEquals("Lembrete da equipe.", fake.sent.last().second)
        assertEquals("SENT", dao.outboxMessage("reply:n2")?.state)
        assertEquals("PENDING", dao.outboxMessage("reply:c-exhausted")?.state)
    }

    // ---------- 2. OutboxDispatcher catch(Exception) com tracksSendStart ----------

    @Test(timeout = 30_000)
    fun `dispatch unclaims with suppressed error and rethrows when tracksSendStart throws before sendStarted`() = runBlocking {
        seedShop(step = "HUMAN", lastProcessedAt = 1_000L)
        val dao = db.dao()
        val originalBody = "Já avisei a equipe."
        dao.enqueue(
            OutboxEntity(
                id = "reply:n",
                conversationId = chat,
                body = originalBody,
                deduplicationKey = HumanWaiting.handoffKey(chat, 1_000L, "ev-n"),
                state = "PENDING",
                attempts = 0,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:c",
                conversationId = chat,
                body = "Horário confirmado!",
                deduplicationKey = "confirm:ev-c|a:apt-1",
                state = "PENDING",
                attempts = 0,
            ),
        )

        // Subcaso A: tracksSendStart=true sem sendStarted -> faz unclaimGroup, restaura body e relança erro original.
        val preSendError = IllegalStateException("pre-send adapter boom")
        val trackingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                requireNotNull(currentCoroutineContext()[OutboxSend]).tracksSendStart.set(true)
                throw preSendError
            }
        }
        val dispatcher = OutboxDispatcher(db = db, adapter = trackingAdapter, pauseGate = { false }, now = { 2_000L })
        try {
            dispatcher.dispatch("reply:n", withConfirmations = listOf("reply:c"))
            fail("esperava relançamento de preSendError")
        } catch (caught: IllegalStateException) {
            // withContext(sendContext) pode clonar a exceção via recovery de stack trace do kotlinx.coroutines.
            assertEquals(preSendError::class, caught::class)
            assertEquals(preSendError.message, caught.message)
            assertTrue(caught.suppressed.isEmpty())
        }
        assertEquals(2, unclaimExecutions.get())
        val noticeAfterUnclaim = requireNotNull(dao.outboxMessage("reply:n"))
        val partnerAfterUnclaim = requireNotNull(dao.outboxMessage("reply:c"))
        assertEquals("PENDING", noticeAfterUnclaim.state)
        assertEquals(0, noticeAfterUnclaim.attempts)
        assertEquals(originalBody, noticeAfterUnclaim.body)
        assertEquals("PENDING", partnerAfterUnclaim.state)
        assertEquals(0, partnerAfterUnclaim.attempts)

        // Subcaso B: falha no unclaimGroup é anexada via addSuppressed sem mascarar o erro original.
        unclaimExecutions.set(0)
        val suppressedError = IllegalStateException("pre-send with cleanup boom")
        val cleanupAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                requireNotNull(currentCoroutineContext()[OutboxSend]).tracksSendStart.set(true)
                onUnclaimExecute.set { throw SQLiteException("cleanup boom") }
                throw suppressedError
            }
        }
        try {
            OutboxDispatcher(db = db, adapter = cleanupAdapter, pauseGate = { false }, now = { 2_000L })
                .dispatch("reply:n", withConfirmations = listOf("reply:c"))
            fail("esperava relançamento de suppressedError")
        } catch (caught: IllegalStateException) {
            assertEquals(suppressedError::class, caught::class)
            assertEquals(suppressedError.message, caught.message)
            assertEquals(1, caught.suppressed.size)
            assertTrue(caught.suppressed[0] is SQLiteException)
            assertEquals("cleanup boom", caught.suppressed[0].message)
        }
        assertEquals(1, unclaimExecutions.get())
        onUnclaimExecute.set(null)

        // Controle 1: adaptador sem tracksSendStart falha fechado com Resultado incerto e mantém UNCERTAIN.
        val unknownAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                throw IllegalStateException("unknown adapter boom")
            }
        }
        dao.setClaimedOutboxBody("reply:n", originalBody)
        dao.unclaimOutbox("reply:n")
        dao.unclaimOutbox("reply:c")
        val unknownResult = OutboxDispatcher(db = db, adapter = unknownAdapter, pauseGate = { false }, now = { 2_000L })
            .dispatch("reply:n", withConfirmations = listOf("reply:c"))
        assertEquals(
            SendResult.Failed("Resultado incerto; verifique a conversa antes de qualquer novo envio."),
            unknownResult,
        )
        assertEquals("UNCERTAIN", dao.outboxMessage("reply:n")?.state)
        assertEquals(1, dao.outboxMessage("reply:n")?.attempts)
        assertEquals("UNCERTAIN", dao.outboxMessage("reply:c")?.state)
        assertEquals(1, dao.outboxMessage("reply:c")?.attempts)

        // Controle 2: tracksSendStart=true MAS sendStarted=true também falha fechado com Resultado incerto.
        dao.setClaimedOutboxBody("reply:n", originalBody)
        dao.unclaimOutbox("reply:n")
        dao.unclaimOutbox("reply:c")
        val startedAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                val outboxSend = requireNotNull(currentCoroutineContext()[OutboxSend])
                outboxSend.tracksSendStart.set(true)
                outboxSend.sendStarted.set(true)
                throw IllegalStateException("post-send boom")
            }
        }
        val startedResult = OutboxDispatcher(db = db, adapter = startedAdapter, pauseGate = { false }, now = { 2_000L })
            .dispatch("reply:n", withConfirmations = listOf("reply:c"))
        assertEquals(
            SendResult.Failed("Resultado incerto; verifique a conversa antes de qualquer novo envio."),
            startedResult,
        )
        assertEquals("UNCERTAIN", dao.outboxMessage("reply:n")?.state)
        assertEquals("UNCERTAIN", dao.outboxMessage("reply:c")?.state)
    }

    // ---------- 3. OMP aborto pós-manutenção (NeedsPacing / NeedsDismissedCheck) e backoff com finalResult=Sent ----------

    @Test(timeout = 30_000)
    fun `omp returns null when maintenance runs during NeedsPacing or NeedsDismissedCheck after Sent`() = runBlocking {
        // Parte A: manutenção conclui durante NeedsPacing -> retorna null.
        seedShop(step = "SERVICE", lastProcessedAt = baseTime - 1_000L)
        val epochBeforePacing = DataMaintenanceLock.currentMaintenanceEpoch
        val pacingFake = FakeMessagingAdapter()
        val pacingProcessor = OperationalMessageProcessor(
            db = db,
            adapter = pacingFake,
            enabled = { true },
            now = { baseTime },
            settings = settings,
            replyPacing = ReplyPacing {
                LocalDataTransfer(db).erase()
            },
        )
        assertNull(pacingProcessor.process(batch(event("ev-pace", "oi", baseTime))))
        assertTrue(DataMaintenanceLock.currentMaintenanceEpoch > epochBeforePacing)
        assertTrue(pacingFake.sent.isEmpty())

        // Parte B: confirm1 envia (Sent) e manutenção conclui durante NeedsDismissedCheck de confirm2 -> retorna null (não Sent).
        seedShop(step = "COMPLETE", lastProcessedAt = baseTime + 1L)
        seedAppointment("apt-m1", 3_600_000L)
        seedAppointment("apt-m2", 7_200_000L)
        val dao = db.dao()
        dao.insertEvent(InboundEventEntity("m-c1", baseTime))
        dao.insertEvent(InboundEventEntity("m-c2", baseTime + 1L))
        dao.enqueue(
            OutboxEntity(
                id = "reply:m-c1",
                conversationId = chat,
                body = "Horário 1 confirmado",
                deduplicationKey = "confirm:m-c1|a:apt-m1",
                state = "PENDING",
                attempts = 0,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:m-c2",
                conversationId = chat,
                body = "Horário 2 confirmado",
                deduplicationKey = "confirm:m-c2|a:apt-m2",
                state = "PENDING",
                attempts = 0,
            ),
        )
        val snapshotValid = AtomicBoolean(true)
        val dismissedCalled = AtomicInteger(0)
        val sentBodies = mutableListOf<String>()
        val epochBeforeDismissed = DataMaintenanceLock.currentMaintenanceEpoch
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sentBodies += body
                snapshotValid.set(false)
                return SendResult.Sent
            }
        }
        val dismissedProcessor = OperationalMessageProcessor(
            db = db,
            adapter = adapter,
            enabled = { true },
            now = { baseTime + 1L },
            settings = settings,
            snapshotCurrent = { snapshotValid.get() },
            notificationDismissed = {
                dismissedCalled.incrementAndGet()
                LocalDataTransfer(db).erase()
                true
            },
        )
        val result = dismissedProcessor.process(
            batch(event("m-c1", "1", baseTime), event("m-c2", "1", baseTime + 1L)),
        )
        assertNull("manutenção em NeedsDismissedCheck após Sent deve retornar null", result)
        assertEquals(listOf("Horário 1 confirmado"), sentBodies)
        assertEquals(1, dismissedCalled.get())
        assertTrue(DataMaintenanceLock.currentMaintenanceEpoch > epochBeforeDismissed)
    }

    @Test(timeout = 30_000)
    fun `omp populates pendingBackoffRetryAt for second confirmation in backoff even after first Sent`() = runBlocking {
        seedShop(step = "COMPLETE", lastProcessedAt = baseTime + 1L)
        seedAppointment("apt-s1", 3_600_000L)
        seedAppointment("apt-s2", 7_200_000L)
        val dao = db.dao()
        dao.insertEvent(InboundEventEntity("s-c1", baseTime))
        dao.insertEvent(InboundEventEntity("s-c2", baseTime + 1L))
        dao.enqueue(
            OutboxEntity(
                id = "reply:s-c1",
                conversationId = chat,
                body = "Horário 1 confirmado",
                deduplicationKey = "confirm:s-c1|a:apt-s1",
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        val retryAt = baseTime + 15_000L
        dao.enqueue(
            OutboxEntity(
                id = "reply:s-c2",
                conversationId = chat,
                body = "Horário 2 confirmado",
                deduplicationKey = "confirm:s-c2|a:apt-s2",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = retryAt,
            ),
        )
        val sentBodies = mutableListOf<String>()
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                sentBodies += body
                return SendResult.Sent
            }
        }
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = adapter,
            enabled = { true },
            now = { baseTime + 1L },
            settings = settings,
            resetBackoffOnEmpty = false,
        )
        val result = processor.process(
            batch(event("s-c1", "1", baseTime), event("s-c2", "1", baseTime + 1L)),
        )
        assertEquals(SendResult.Sent, result)
        assertEquals(listOf("Horário 1 confirmado"), sentBodies)
        assertEquals(
            "pendingBackoffRetryAt deve ser preenchido mesmo com finalResult == SendResult.Sent",
            retryAt,
            processor.pendingBackoffRetryAt,
        )
        assertEquals("SENT", dao.outboxMessage("reply:s-c1")?.state)
        assertEquals("PENDING", dao.outboxMessage("reply:s-c2")?.state)
    }

    // ---------- 4. OMP hasPendingConfirmationFrom ----------

    @Test(timeout = 30_000)
    fun `hasPendingConfirmationFrom triggers NeedsDismissedCheck only when a confirmation remains pending`() = runBlocking {
        // Caso A: [confirm1 (CANCELLED com apt-h1 cancelado durante pacing), confirm2 (PENDING)] com !snapshotCurrent() -> chama notificationDismissed().
        seedShop(step = "COMPLETE", lastProcessedAt = baseTime + 1L)
        seedAppointment("apt-h1", 3_600_000L)
        seedAppointment("apt-h2", 7_200_000L)
        val dao = db.dao()
        dao.insertEvent(InboundEventEntity("h-c1", baseTime))
        dao.insertEvent(InboundEventEntity("h-c2", baseTime + 1L))
        dao.enqueue(
            OutboxEntity(
                id = "reply:h-c1",
                conversationId = chat,
                body = "Horário 1 confirmado",
                deduplicationKey = "confirm:h-c1|a:apt-h1",
                state = "PENDING",
                attempts = 0,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:h-c2",
                conversationId = chat,
                body = "Horário 2 confirmado",
                deduplicationKey = "confirm:h-c2|a:apt-h2",
                state = "PENDING",
                attempts = 0,
            ),
        )
        val validA = AtomicBoolean(true)
        val dismissedA = AtomicInteger(0)
        val procA = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { baseTime + 1L },
            settings = settings,
            replyPacing = ReplyPacing {
                dao.cancelOutboxById("reply:h-c1")
                assertTrue(BookingStore(db, now = { baseTime + 1L }).cancel("apt-h1"))
                validA.set(false)
            },
            snapshotCurrent = { validA.get() },
            notificationDismissed = {
                dismissedA.incrementAndGet()
                false
            },
        )
        assertNull(procA.process(batch(event("h-c1", "1", baseTime), event("h-c2", "1", baseTime + 1L))))
        assertEquals("confirm2 ainda PENDING deve acionar notificationDismissed()", 1, dismissedA.get())
        assertEquals("CANCELLED", dao.outboxMessage("reply:h-c1")?.state)
        assertEquals("PENDING", dao.outboxMessage("reply:h-c2")?.state)

        // Caso B: aviso combinado em HUMAN (notice permanece PENDING com confirmationIds = [reply:hb-c1],
        // reply:hb-c1 CANCELLED durante pacing) com !snapshotCurrent() -> NÃO chama notificationDismissed().
        val chatB = "wa:" + "c".repeat(64)
        seedShop(chatId = chatB, clientId = "client-b", step = "HUMAN", lastProcessedAt = baseTime)
        seedAppointment("apt-hb1", 3_600_000L, clientId = "client-b")
        dao.insertEvent(InboundEventEntity("hb-c1", baseTime - 1L))
        dao.insertEvent(InboundEventEntity("hb-n", baseTime))
        dao.enqueue(
            OutboxEntity(
                id = "reply:hb-n",
                conversationId = chatB,
                body = "Já avisei a equipe.",
                deduplicationKey = HumanWaiting.handoffKey(chatB, baseTime - 1_000L, "hb-n"),
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:hb-c1",
                conversationId = chatB,
                body = "Horário B confirmado",
                deduplicationKey = "confirm:hb-c1|a:apt-hb1",
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        val validB = AtomicBoolean(true)
        val dismissedB = AtomicInteger(0)
        val procB = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { true },
            now = { baseTime + 1_000L },
            settings = settings,
            replyPacing = ReplyPacing {
                dao.cancelOutboxById("reply:hb-c1")
                validB.set(false)
            },
            snapshotCurrent = { validB.get() },
            notificationDismissed = {
                dismissedB.incrementAndGet()
                true
            },
        )
        assertNull(
            procB.process(
                batch(
                    event("hb-c1", "1", baseTime - 1L),
                    event("hb-n", "atendente", baseTime),
                    chatId = chatB,
                ),
            ),
        )
        assertEquals("sem confirmação PENDING restante, notificationDismissed() não deve rodar", 0, dismissedB.get())
        assertEquals("PENDING", dao.outboxMessage("reply:hb-n")?.state)
        assertEquals("CANCELLED", dao.outboxMessage("reply:hb-c1")?.state)
    }

    // ---------- 5a. Resets nextAttemptAt != 0L em lote novo ----------

    @Test(timeout = 30_000)
    fun `fresh batch resets non-zero nextAttemptAt at or below currentTime including negative before replyPacing step-back`() = runBlocking {
        // Caminho 1 (resetBackoffOnEmpty em lote sem novos eventos): nextAttemptAt <= currentTime e negativo -> 0L.
        seedShop(step = "COMPLETE", lastProcessedAt = baseTime)
        seedAppointment("apt-r1", 3_600_000L)
        seedAppointment("apt-r2", 7_200_000L)
        val dao = db.dao()
        dao.insertEvent(InboundEventEntity("r-c1", baseTime - 1L))
        dao.insertEvent(InboundEventEntity("r-c2", baseTime))
        dao.enqueue(
            OutboxEntity(
                id = "reply:r-c1",
                conversationId = chat,
                body = "Confirmação passado",
                deduplicationKey = "confirm:r-c1|a:apt-r1",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = baseTime - 500L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:r-c2",
                conversationId = chat,
                body = "Confirmação negativa",
                deduplicationKey = "confirm:r-c2|a:apt-r2",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = -1_000L,
            ),
        )
        val clock1 = AtomicLong(baseTime)
        val fake1 = FakeMessagingAdapter()
        val observedNext1 = mutableListOf<Long?>()
        val proc1 = OperationalMessageProcessor(
            db = db,
            adapter = fake1,
            enabled = { true },
            now = { clock1.get() },
            settings = settings,
            resetBackoffOnEmpty = true,
            replyPacing = ReplyPacing {
                observedNext1 += dao.outboxMessage("reply:r-c1")?.nextAttemptAt
                observedNext1 += dao.outboxMessage("reply:r-c2")?.nextAttemptAt
                clock1.set(baseTime - 800L)
            },
        )
        assertEquals(SendResult.Sent, proc1.process(batch(event("r-c1", "1", baseTime - 1L), event("r-c2", "1", baseTime))))
        assertEquals(listOf<Long?>(0L, 0L), observedNext1)
        assertNull(proc1.pendingBackoffRetryAt)
        assertEquals(2, fake1.sent.size)

        // Caminho 2 (aviso combinado com novo evento em HUMAN): confirmação <= currentTime e notice negativo -> 0L.
        val chat2 = "wa:" + "d".repeat(64)
        seedShop(chatId = chat2, clientId = "client-2", step = "HUMAN", lastProcessedAt = baseTime - 1_000L)
        seedAppointment("apt-rn1", 3_600_000L, clientId = "client-2")
        dao.insertEvent(InboundEventEntity("rn-c1", baseTime - 1_000L))
        dao.enqueue(
            OutboxEntity(
                id = "reply:rn-c1",
                conversationId = chat2,
                body = "Confirmação combinada",
                deduplicationKey = "confirm:rn-c1|a:apt-rn1",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = baseTime - 500L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:rn-n",
                conversationId = chat2,
                body = "Já avisei a equipe.",
                deduplicationKey = HumanWaiting.handoffKey(chat2, baseTime - 1_000L, "rn-n"),
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = -1_000L,
            ),
        )
        val clock2 = AtomicLong(baseTime)
        val fake2 = FakeMessagingAdapter()
        val observedNext2 = mutableListOf<Long?>()
        val proc2 = OperationalMessageProcessor(
            db = db,
            adapter = fake2,
            enabled = { true },
            now = { clock2.get() },
            settings = settings,
            replyPacing = ReplyPacing {
                observedNext2 += dao.outboxMessage("reply:rn-c1")?.nextAttemptAt
                observedNext2 += dao.outboxMessage("reply:rn-n")?.nextAttemptAt
                clock2.set(baseTime - 800L)
            },
        )
        assertEquals(
            SendResult.Sent,
            proc2.process(batch(event("rn-c1", "1", baseTime - 1_000L), event("rn-ping", "alo", baseTime), chatId = chat2)),
        )
        assertEquals(listOf<Long?>(0L, 0L), observedNext2)
        assertNull(proc2.pendingBackoffRetryAt)
        assertEquals(1, fake2.sent.size)
        assertEquals("Confirmação combinada\n\nJá avisei a equipe.", fake2.sent.single().second)

        // Caminho 3 (fluxo normal com confirmação e lastReply pendente em ASK_NAME): <= currentTime e negativo -> 0L.
        val chat3 = "wa:" + "e".repeat(64)
        seedShop(chatId = chat3, clientId = "client-3", step = "ASK_NAME", lastProcessedAt = baseTime - 1_000L, nameConfirmed = false)
        seedAppointment("apt-ra1", 3_600_000L, clientId = "client-3")
        dao.insertEvent(InboundEventEntity("ra-c1", baseTime - 1_000L))
        dao.enqueue(
            OutboxEntity(
                id = "reply:ra-c1",
                conversationId = chat3,
                body = "Confirmação ASK_NAME",
                deduplicationKey = "confirm:ra-c1|a:apt-ra1",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = baseTime - 500L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:ra-ask",
                conversationId = chat3,
                body = "Qual é o seu nome?",
                deduplicationKey = "reply:ra-ask",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = -1_000L,
            ),
        )
        val clock3 = AtomicLong(baseTime)
        val fake3 = FakeMessagingAdapter()
        val observedNext3 = mutableListOf<Long?>()
        val proc3 = OperationalMessageProcessor(
            db = db,
            adapter = fake3,
            enabled = { true },
            now = { clock3.get() },
            settings = settings,
            replyPacing = ReplyPacing {
                observedNext3 += dao.outboxMessage("reply:ra-c1")?.nextAttemptAt
                observedNext3 += dao.outboxMessage("reply:ra-ask")?.nextAttemptAt
                clock3.set(baseTime - 800L)
            },
        )
        assertEquals(
            SendResult.Sent,
            proc3.process(batch(event("ra-c1", "1", baseTime - 1_000L), event("ra-new", "oi", baseTime), chatId = chat3)),
        )
        assertEquals(listOf<Long?>(0L, 0L), observedNext3)
        assertNull(proc3.pendingBackoffRetryAt)
        assertEquals(2, fake3.sent.size)
    }

    // ---------- 5b. evaluateDispatchGateLocked e pós-dispatch == null com maxPartnerRetryAt ----------

    @Test(timeout = 30_000)
    fun `evaluateDispatchGateLocked and post-dispatch null return maxPartnerRetryAt for confirmationIds`() = runBlocking {
        seedShop(step = "HUMAN", lastProcessedAt = baseTime)
        seedAppointment("apt-p1", 3_600_000L)
        seedAppointment("apt-p2", 7_200_000L)
        val dao = db.dao()
        dao.insertEvent(InboundEventEntity("p-c1", baseTime - 2L))
        dao.insertEvent(InboundEventEntity("p-c2", baseTime - 1L))
        dao.insertEvent(InboundEventEntity("p-n", baseTime))
        val noticeKey = HumanWaiting.handoffKey(chat, baseTime - 1_000L, "p-n")
        val retry1 = baseTime + 4_000L
        val retry2 = baseTime + 9_000L
        dao.enqueue(
            OutboxEntity(
                id = "reply:p-n",
                conversationId = chat,
                body = "Já avisei a equipe.",
                deduplicationKey = noticeKey,
                state = "PENDING",
                attempts = 0,
                nextAttemptAt = 0L,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:p-c1",
                conversationId = chat,
                body = "Horário 1 confirmado",
                deduplicationKey = "confirm:p-c1|a:apt-p1",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = retry1,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = "reply:p-c2",
                conversationId = chat,
                body = "Horário 2 confirmado",
                deduplicationKey = "confirm:p-c2|a:apt-p2",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = retry2,
            ),
        )
        val combinedBatch = batch(
            event("p-c1", "1", baseTime - 2L),
            event("p-c2", "1", baseTime - 1L),
            event("p-n", "atendente", baseTime),
        )

        // Subcaso A: evaluateDispatchGateLocked detecta apenas parceiros em backoff e devolve o maior nextAttemptAt.
        val fakeA = FakeMessagingAdapter()
        val gateProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fakeA,
            enabled = { true },
            now = { baseTime },
            settings = settings,
            resetBackoffOnEmpty = false,
        )
        assertNull(gateProcessor.process(combinedBatch))
        assertEquals(retry2, gateProcessor.pendingBackoffRetryAt)
        assertTrue(fakeA.sent.isEmpty())
        assertEquals("PENDING", dao.outboxMessage("reply:p-n")?.state)
        assertEquals(noticeKey, dao.outboxMessage("reply:p-n")?.deduplicationKey)

        // Subcaso B: relógio recua dentro de deferGate (OutboxDispatcher.kt:80, antes de claimedAt em :85),
        // retornando null e exercitando OperationalMessageProcessor.kt:1670-1680.
        // Roda antes de A2 porque A2 cancela reply:p-c1/reply:p-c2 e grava aviso em settings.
        val clock = AtomicLong(baseTime + 10_000L)
        val postPacingB = AtomicBoolean(false)
        val enabledInTxAfterPacingB = AtomicInteger(0)
        val observedNowAfterPacingB = mutableListOf<Long>()
        val fakeB = FakeMessagingAdapter()
        val postDispatchProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fakeB,
            enabled = { true },
            now = { clock.get().also { if (postPacingB.get()) observedNowAfterPacingB += it } },
            settings = settings,
            replyPacing = ReplyPacing { postPacingB.set(true) },
            enabledInTransaction = {
                if (postPacingB.get() && enabledInTxAfterPacingB.incrementAndGet() == 2) {
                    clock.set(baseTime)
                }
                true
            },
            resetBackoffOnEmpty = false,
        )
        assertNull(postDispatchProcessor.process(combinedBatch))
        assertEquals(2, enabledInTxAfterPacingB.get())
        assertEquals(listOf(baseTime + 10_000L, baseTime, baseTime), observedNowAfterPacingB)
        assertEquals(0, claimExecutions.get())
        assertEquals(retry2, postDispatchProcessor.pendingBackoffRetryAt)
        assertTrue(fakeB.sent.isEmpty())
        assertEquals("PENDING", dao.outboxMessage("reply:p-n")?.state)
        assertEquals(0, dao.outboxMessage("reply:p-n")?.attempts)
        assertEquals(noticeKey, dao.outboxMessage("reply:p-n")?.deduplicationKey)

        // Subcaso A3: pós-pacing com parceiros em backoff, snapshotCurrent=false e notificationDismissed=false
        // consulta notificationDismissed(), não grava retryAt e mantém confirmações PENDING sem aviso.
        val clockA3 = AtomicLong(baseTime + 10_000L)
        val validA3 = AtomicBoolean(true)
        val dismissedA3 = AtomicInteger(0)
        val fakeA3 = FakeMessagingAdapter()
        val gatePostPacingUpdatedProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fakeA3,
            enabled = { true },
            now = { clockA3.get() },
            settings = settings,
            replyPacing = ReplyPacing {
                clockA3.set(baseTime)
                validA3.set(false)
            },
            snapshotCurrent = { validA3.get() },
            notificationDismissed = {
                dismissedA3.incrementAndGet()
                false
            },
            resetBackoffOnEmpty = false,
        )
        assertNull(gatePostPacingUpdatedProcessor.process(combinedBatch))
        assertNull(gatePostPacingUpdatedProcessor.pendingBackoffRetryAt)
        assertEquals(1, dismissedA3.get())
        assertTrue(fakeA3.sent.isEmpty())
        assertEquals("PENDING", dao.outboxMessage("reply:p-c1")?.state)
        assertEquals("PENDING", dao.outboxMessage("reply:p-c2")?.state)
        assertEquals("PENDING", dao.outboxMessage("reply:p-n")?.state)
        assertFalse(settings.isConfirmationWarningRecorded("reply:p-c1"))
        assertFalse(settings.isConfirmationWarningRecorded("reply:p-c2"))

        // Subcaso A2: pós-pacing com parceiros em backoff, snapshotCurrent=false e notificationDismissed=true
        // consulta notificationDismissed() antes do backoff, cancela confirmações e grava aviso em settings.
        val clockA2 = AtomicLong(baseTime + 10_000L)
        val validA2 = AtomicBoolean(true)
        val dismissedA2 = AtomicInteger(0)
        val fakeA2 = FakeMessagingAdapter()
        val gatePostPacingProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fakeA2,
            enabled = { true },
            now = { clockA2.get() },
            settings = settings,
            replyPacing = ReplyPacing {
                clockA2.set(baseTime)
                validA2.set(false)
            },
            snapshotCurrent = { validA2.get() },
            notificationDismissed = {
                dismissedA2.incrementAndGet()
                true
            },
            resetBackoffOnEmpty = false,
        )
        assertNull(gatePostPacingProcessor.process(combinedBatch))
        assertNull(gatePostPacingProcessor.pendingBackoffRetryAt)
        assertEquals(1, dismissedA2.get())
        assertTrue(fakeA2.sent.isEmpty())
        assertEquals("CANCELLED", dao.outboxMessage("reply:p-c1")?.state)
        assertEquals("CANCELLED", dao.outboxMessage("reply:p-c2")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:p-c1"))
        assertTrue(settings.isConfirmationWarningRecorded("reply:p-c2"))
        assertEquals("PENDING", dao.outboxMessage("reply:p-n")?.state)
    }

    @Test(timeout = 30_000)
    fun `isolated confirmation in backoff checks notificationDismissed before deferring on nextAttemptAt`() = runBlocking {
        seedShop(step = "COMPLETE", lastProcessedAt = baseTime)
        seedAppointment("apt-iso-1", 3_600_000L)
        val dao = db.dao()
        dao.insertEvent(InboundEventEntity("iso-c1", baseTime))
        val retryAt = baseTime + 9_000L
        dao.enqueue(
            OutboxEntity(
                id = "reply:iso-c1",
                conversationId = chat,
                body = "Horário isolado confirmado",
                deduplicationKey = "confirm:iso-c1|a:apt-iso-1",
                state = "PENDING",
                attempts = 1,
                nextAttemptAt = retryAt,
            ),
        )
        val clock = AtomicLong(baseTime + 10_000L)
        val valid = AtomicBoolean(true)
        val dismissed = AtomicInteger(0)
        val fake = FakeMessagingAdapter()
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock.get() },
            settings = settings,
            replyPacing = ReplyPacing {
                clock.set(baseTime)
                valid.set(false)
            },
            snapshotCurrent = { valid.get() },
            notificationDismissed = {
                dismissed.incrementAndGet()
                true
            },
            resetBackoffOnEmpty = false,
        )
        assertNull(processor.process(batch(event("iso-c1", "1", baseTime))))
        assertNull(processor.pendingBackoffRetryAt)
        assertEquals(1, dismissed.get())
        assertTrue(fake.sent.isEmpty())
        assertEquals("CANCELLED", dao.outboxMessage("reply:iso-c1")?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:iso-c1"))
    }

    @Test(timeout = 30_000)
    fun `pre-pacing dismissed check cancellation cancels newly created confirmation and records warning`() = runBlocking {
        seedShop(lastProcessedAt = baseTime - 1_000L)
        val dao = db.dao()
        dao.deleteConversation(chat)
        var t = baseTime
        val setupFake = FakeMessagingAdapter()
        val setupProcessor = OperationalMessageProcessor(
            db = db,
            adapter = setupFake,
            enabled = { !settings.paused },
            now = { t },
            settings = settings,
        )
        listOf("oi", "1", "1", "1", "1", "1").forEachIndexed { idx, body ->
            t += 1_000L
            assertEquals(
                SendResult.Sent,
                setupProcessor.process(batch(event("pre-cancel-prep-$idx", body, t))),
            )
        }
        assertEquals("REVIEW", dao.conversation(chat)?.step)

        t += 1_000L
        val snapshotValid = AtomicBoolean(true)
        val dismissedCalls = AtomicInteger(0)
        val preCancelFake = FakeMessagingAdapter()
        val expectedCancellation = CancellationException("cancelled during pre-pacing dismissed check")
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = preCancelFake,
            enabled = { !settings.paused },
            now = { t },
            onDispatch = { snapshotValid.set(false) },
            settings = settings,
            replyPacing = ReplyPacing.None,
            snapshotCurrent = { snapshotValid.get() },
            notificationDismissed = {
                dismissedCalls.incrementAndGet()
                settings.paused = true
                throw expectedCancellation
            },
        )
        val caught: CancellationException? = try {
            processor.process(batch(event("pre-cancel-c1", "1", t)))
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }
        assertTrue("CancellationException pré-pacing deve ser relançada", caught != null)
        assertEquals(expectedCancellation.message, caught?.message)
        assertEquals(1, dismissedCalls.get())
        assertTrue(preCancelFake.sent.isEmpty())
        val row = dao.outboxMessage("reply:pre-cancel-c1")
        assertTrue(
            "linha deve ser confirm: recém-criada: ${row?.deduplicationKey}",
            row?.deduplicationKey?.startsWith("confirm:pre-cancel-c1|a:") == true,
        )
        assertEquals("CANCELLED", row?.state)
        assertTrue(settings.isConfirmationWarningRecorded("reply:pre-cancel-c1"))
        assertEquals(1, settings.dismissedConfirmationWarnings.size)
    }
}
