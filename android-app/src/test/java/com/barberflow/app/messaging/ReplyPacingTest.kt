package com.barberflow.app.messaging

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.flow.first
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class ReplyPacingTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var settings: MessagingSettings
    private val chat = "wa:" + "9".repeat(64)
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private lateinit var fake: FakeMessagingAdapter

    private fun event(id: String, body: String = "oi", own: Boolean = false, time: Long = clock) =
        OperationalEvent(id, body, time, own)

    private fun batch(vararg events: OperationalEvent, conversationId: String = chat) =
        OperationalBatch(conversationId, OperationalIdentitySource.SHORTCUT, "Cliente", events.toList())

    @Before
    fun setUp() = runBlocking {
        settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        fake = FakeMessagingAdapter()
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

    @After
    fun tearDown() {
        settings.setListenerConnected(false)
        settings.clearLocalData()
        db.close()
    }

    @Test
    fun `default delay sampler stays within 2_5s to 6s uniformly across seeded draws`() = runBlocking {
        val seeded = Random(20261216L)
        val samples = LongArray(10_000) { ReplyPacing.nextDelayMs(seeded) }
        assertTrue(
            "Todos os valores sorteados devem ficar entre 2,5 s e 6 s",
            samples.all { it in ReplyPacing.MIN_DELAY_MS..ReplyPacing.MAX_DELAY_MS },
        )
        assertTrue("Distribuição deve alcançar perto do piso (2,5 s)", samples.min() <= 2_550L)
        assertTrue("Distribuição deve alcançar perto do teto (6 s)", samples.max() >= 5_950L)
        assertTrue("Distribuição deve variar de verdade entre envios", samples.distinct().size > 1_000)
        val average = samples.average()
        assertTrue("Média uniforme esperada perto de 4250 ms; veio $average", average in 4_150.0..4_350.0)

        val slept = mutableListOf<Long>()
        val pacing = ReplyPacing.random(random = Random(42L), sleeper = { ms -> slept += ms })
        repeat(20) { pacing.beforeSend() }
        assertEquals(20, slept.size)
        assertTrue(slept.all { it in 2_500L..6_000L })
    }

    @Test
    fun `pacing is called once per send outside database transaction and before outbox claim`() = runBlocking {
        var calls = 0
        var sawTransaction = true
        var stateDuringWait: String? = null
        var attemptsDuringWait = -1
        var sentCountDuringWait = -1

        val pacing = ReplyPacing {
            calls++
            sawTransaction = db.inTransaction()
            val row = db.dao().outboxMessage("reply:pace-1")
            stateDuringWait = row?.state
            attemptsDuringWait = row?.attempts ?: -1
            sentCountDuringWait = fake.sent.size
        }

        val processor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { clock },
            settings = settings,
            replyPacing = pacing,
        )

        assertEquals(SendResult.Sent, processor.process(batch(event("pace-1", "oi"))))
        assertEquals(1, calls)
        assertFalse("A espera precisa rodar fora de transação de banco", sawTransaction)
        assertEquals("PENDING", stateDuringWait)
        assertEquals(0, attemptsDuringWait)
        assertEquals(0, sentCountDuringWait)
        assertEquals(1, fake.sent.size)
        assertEquals("SENT", db.dao().outboxMessage("reply:pace-1")?.state)

        // Evento duplicado (sem envio) não deve chamar a espera.
        assertNull(processor.process(batch(event("pace-1", "oi"))))
        assertEquals(1, calls)
        assertEquals(1, fake.sent.size)
    }

    @Test
    fun `pacing runs once per batch when confirmation and follow up go in the same batch`() = runBlocking {
        var t = clock - 30_000L
        fun stepBatch(id: String, body: String): OperationalBatch {
            t += 1_000L
            return batch(event(id, body, time = t))
        }
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { t }).process(stepBatch("prep-$idx", body)),
            )
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var pacingCalls = 0
        val tConfirm = clock - 1_000L
        val tThanks = clock
        val combined = batch(
            event("confirm-multi", "1", time = tConfirm),
            event("thanks-multi", "obrigado", time = tThanks),
        )
        val repliesBefore = fake.sent.size
        val result = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { tThanks },
            settings = settings,
            replyPacing = ReplyPacing { pacingCalls++ },
        ).process(combined)

        assertEquals(SendResult.Sent, result)
        assertEquals(2, fake.sent.size - repliesBefore)
        assertEquals("Espera deve ser chamada apenas uma vez no lote (antes do primeiro envio)", 1, pacingCalls)
    }

    @Test
    fun `secondary item after first send is cancelled instead of left pending when notification changes`() = runBlocking {
        var t = clock - 30_000L
        fun stepBatch(id: String, body: String): OperationalBatch {
            t += 1_000L
            return batch(event(id, body, time = t))
        }
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { t }).process(stepBatch("prep-stale-$idx", body)),
            )
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var currentMatches = true
        var pacingCalls = 0
        val dispatched = mutableListOf<Pair<String, String>>()
        val mutatingAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                dispatched += conversationId to body
                // Simula a notificação mudando logo após o envio do 1º item do lote.
                currentMatches = false
                return SendResult.Sent
            }
        }

        val tConfirm = clock - 1_000L
        val tThanks = clock
        val combined = batch(
            event("confirm-after-change", "1", time = tConfirm),
            event("thanks-after-change", "obrigado", time = tThanks),
        )
        val result = OperationalMessageProcessor(
            db = db,
            adapter = mutatingAdapter,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { tThanks },
            settings = settings,
            replyPacing = ReplyPacing { pacingCalls++ },
            snapshotCurrent = { currentMatches },
        ).process(combined)

        assertEquals(SendResult.Sent, result)
        assertEquals("Não deve repetir a espera de cadência no 2º item", 1, pacingCalls)
        assertEquals(1, dispatched.size)
        assertTrue(dispatched.single().second.contains("Horário confirmado"))
        assertEquals("SENT", db.dao().outboxMessage("reply:confirm-after-change")?.state)
        assertEquals(
            "2º item que cai em DEFER após o 1º envio deve ser cancelado, nunca ficar PENDING",
            "CANCELLED",
            db.dao().outboxMessage("reply:thanks-after-change")?.state,
        )
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test
    fun `first dispatch gate still cancels secondary item on pause after first send without extra pacing`() = runBlocking {
        var t = clock - 30_000L
        fun stepBatch(id: String, body: String): OperationalBatch {
            t += 1_000L
            return batch(event(id, body, time = t))
        }
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
            assertEquals(
                SendResult.Sent,
                OperationalMessageProcessor(db, fake, { true }, now = { t }).process(stepBatch("prep-pause-$idx", body)),
            )
        }
        assertEquals("REVIEW", db.dao().conversation(chat)?.step)

        var pacingCalls = 0
        val dispatched = mutableListOf<Pair<String, String>>()
        val pauseAfterFirstAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult {
                dispatched += conversationId to body
                settings.paused = true
                return SendResult.Sent
            }
        }

        val tConfirm = clock - 1_000L
        val tThanks = clock
        val combined = batch(
            event("confirm-pause-mid", "1", time = tConfirm),
            event("thanks-pause-mid", "obrigado", time = tThanks),
        )
        val result = OperationalMessageProcessor(
            db = db,
            adapter = pauseAfterFirstAdapter,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { tThanks },
            settings = settings,
            replyPacing = ReplyPacing { pacingCalls++ },
        ).process(combined)

        assertEquals(SendResult.Sent, result)
        assertEquals(1, pacingCalls)
        assertEquals(1, dispatched.size)
        assertEquals("SENT", db.dao().outboxMessage("reply:confirm-pause-mid")?.state)
        assertEquals("CANCELLED", db.dao().outboxMessage("reply:thanks-pause-mid")?.state)
        assertTrue(db.dao().pendingOutboxForConversation(chat).isEmpty())
    }

    @Test
    fun `pausing robot during pacing prevents sending and never leaves uncertain outbox`() = runBlocking {
        var pacingCalls = 0
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                settings.paused = true
            },
        )

        assertNull(processor.process(batch(event("pause-during-wait", "oi"))))
        assertEquals(1, pacingCalls)
        assertTrue("Nada pode ser enviado se o robô foi pausado durante a espera", fake.sent.isEmpty())
        val row = requireNotNull(db.dao().outboxMessage("reply:pause-during-wait"))
        assertEquals("CANCELLED", row.state)
        assertEquals(0, row.attempts)
    }

    @Test
    fun `blocking conversation or operator taking over during pacing prevents sending`() = runBlocking {
        // 1) Bloqueio da conversa durante a espera.
        var blockPacingCalls = 0
        val blockProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                blockPacingCalls++
                assertTrue(bindings.block(chat))
            },
        )

        assertNull(blockProcessor.process(batch(event("block-during-wait", "oi"))))
        assertEquals(1, blockPacingCalls)
        assertTrue("Nada pode ser enviado se a conversa foi bloqueada durante a espera", fake.sent.isEmpty())
        assertTrue(bindings.get(chat)!!.blocked)
        val blockedRow = requireNotNull(db.dao().outboxMessage("reply:block-during-wait"))
        assertEquals("CANCELLED", blockedRow.state)
        assertEquals(0, blockedRow.attempts)

        // 2) Operador assumindo atendimento (HUMAN) durante a espera.
        val humanChat = "wa:" + "8".repeat(64)
        db.dao().saveClient(ClientEntity("client-human", "Outro Cliente", ""))
        bindings.observe(humanChat, "Outro Cliente", clock)
        assertTrue(bindings.link(humanChat, "client-human"))
        assertTrue(bindings.resume(humanChat, 0))

        var humanPacingCalls = 0
        val humanProcessor = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { clock },
            settings = settings,
            replyPacing = ReplyPacing {
                humanPacingCalls++
                val current = requireNotNull(db.dao().conversation(humanChat))
                db.dao().saveConversation(current.copy(step = "HUMAN", paused = true))
            },
        )

        assertNull(humanProcessor.process(batch(event("human-during-wait", "oi"), conversationId = humanChat)))
        assertEquals(1, humanPacingCalls)
        assertTrue("Nada pode ser enviado se o operador assumiu (HUMAN) durante a espera", fake.sent.isEmpty())
        val humanRow = requireNotNull(db.dao().outboxMessage("reply:human-during-wait"))
        assertEquals("CANCELLED", humanRow.state)
        assertEquals(0, humanRow.attempts)
    }

    @Test
    fun `valid booking confirmation near five minute limit is not dropped by pacing delay`() = runBlocking {
        val appContext = ApplicationProvider.getApplicationContext<Application>()
        val confirmTime = clock
        val pending = PendingIntent.getBroadcast(
            appContext,
            77,
            Intent("local.test.pacing.confirm"),
            PendingIntent.FLAG_UPDATE_CURRENT,
        )
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build())
            .build()
        val style = Notification.MessagingStyle(Person.Builder().setName("Loja").setKey("self").build())
            .setGroupConversation(false)
            .addMessage("1", confirmTime, Person.Builder().setName("Cliente").setKey("peer-pacing").build())
        val notification = Notification.Builder(appContext, "test")
            .setShortcutId("chat-pacing")
            .setStyle(style)
            .addAction(action)
            .build()
        val sbn = StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            1,
            null,
            0,
            0,
            0,
            notification,
            Process.myUserHandle(),
            confirmTime,
        )
        val confirmBatch = requireNotNull(OperationalNotificationParser.parse(sbn.packageName, 7L, sbn.notification))
        val realChat = confirmBatch.identityHash

        // Prepara a conversa vinculada até a etapa REVIEW antes da confirmação.
        bindings.observe(realChat, "Cliente", confirmTime - 60_000L)
        db.dao().saveClient(ClientEntity("client-confirm", "Cliente", ""))
        assertTrue(bindings.link(realChat, "client-confirm"))
        assertTrue(bindings.resume(realChat, 0))
        var prepTime = confirmTime - 30_000L
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
            prepTime += 1_000L
            val prep = OperationalBatch(
                realChat,
                OperationalIdentitySource.SHORTCUT,
                "Cliente",
                listOf(OperationalEvent("prep-confirm-$idx", body, prepTime, own = false)),
            )
            assertEquals(SendResult.Sent, OperationalMessageProcessor(db, fake, { true }, now = { prepTime }).process(prep))
        }
        assertEquals("REVIEW", db.dao().conversation(realChat)?.step)

        // Evento chegou aos 4 min 57 s (dentro da janela de 5 min) e o pacing espera 5 s (cruzando para 5 min 02 s).
        var currentTime = confirmTime + 297_000L
        var pacingElapsedMs = 0L
        var expectedBinding = bindings.get(realChat)
        val adapter = OperationalAndroidAdapter(
            context = appContext,
            expected = confirmBatch,
            notificationKey = sbn.key,
            currentNotification = { sbn },
            profileSerial = { 7L },
            authorized = { settings.operationalEnabled && !settings.paused },
            deliver = { effect ->
                deliverOperationalReply(
                    bindings = bindings,
                    settings = settings,
                    expected = expectedBinding,
                    conversationId = realChat,
                    now = { currentTime },
                    extraPermitted = { true },
                    effect = effect,
                )
            },
            now = { currentTime },
            maxEventAgeMs = { OperationalAndroidAdapter.MAX_EVENT_AGE_MS + pacingElapsedMs },
        )

        var pacingCalls = 0
        val processor = OperationalMessageProcessor(
            db = db,
            adapter = adapter,
            enabled = { settings.operationalEnabled && !settings.paused },
            now = { currentTime },
            onDispatch = { expectedBinding = it },
            settings = settings,
            replyPacing = ReplyPacing {
                pacingCalls++
                val waited = 5_000L
                currentTime += waited
                pacingElapsedMs += waited
            },
        )

        val result = processor.process(confirmBatch)
        assertEquals(SendResult.Sent, result)
        assertEquals(1, pacingCalls)
        assertEquals(1, db.dao().appointments().first().size)
        val dispatchedText = RemoteInput.getResultsFromIntent(shadowOf(appContext).broadcastIntents.last())
            ?.getCharSequence("reply")
            ?.toString()
        assertNotNull(dispatchedText)
        assertTrue("Confirmação válida não pode ser descartada pela espera: $dispatchedText", dispatchedText!!.contains("Horário confirmado"))
    }
}
