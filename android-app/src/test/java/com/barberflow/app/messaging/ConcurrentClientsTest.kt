package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.conversation.MessageTemplates
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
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
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * T42 — Várias pessoas chamando o robô ao mesmo tempo.
 *
 * Limitação de concorrência em Robolectric + Room em memória:
 * 1) `OperationalMessageProcessor.processing` é um `Mutex` estático de processo que serializa todas as
 *    chamadas a `process()` na JVM;
 * 2) mesmo sem esse `Mutex`, o `Room.inMemoryDatabaseBuilder` no Robolectric executa `db.withTransaction`
 *    através do `TransactionExecutor` em série sobre uma única conexão SQLite em memória, portanto não
 *    exercita contenção real de arquivo/WAL nem múltiplas conexões SQLite de um aparelho físico.
 * Ainda assim, os testes disparam corrotinas concorrentes em `Dispatchers.IO` com barreira de largada e
 * intercalam mensagens entre clientes em etapas diferentes (A1, B1, C1, A2, B2...) como na vida real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConcurrentClientsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val wednesday = LocalDate.of(2026, 9, 16) // Quarta-feira (ISO dayOfWeek = 3)
    private val thursday = wednesday.plusDays(1)      // Quinta-feira (ISO dayOfWeek = 4)
    private val friday = wednesday.plusDays(2)        // Sexta-feira  (ISO dayOfWeek = 5)
    private val saturday = wednesday.plusDays(3)      // Sábado       (ISO dayOfWeek = 6)
    private val baseClock = wednesday.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
    private val clockCounter = AtomicLong(baseClock)

    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var adapter: RecordingMessagingAdapter

    private class RecordingMessagingAdapter : MessagingAdapter {
        private val records = CopyOnWriteArrayList<Pair<String, String>>()
        override suspend fun send(conversationId: String, body: String): SendResult {
            records.add(conversationId to body)
            return SendResult.Sent
        }
        fun record(conversationId: String, body: String) {
            records.add(conversationId to body)
        }
        fun snapshot(): List<Pair<String, String>> = records.toList()
        fun repliesFor(conversationId: String): List<String> =
            records.filter { it.first == conversationId }.map { it.second }
    }

    private fun nextTimestamp(): Long = clockCounter.addAndGet(100L)

    private fun chatId(scenarioTag: Int, index: Int): String =
        "wa:" + String.format(Locale.ROOT, "%02x%062x", scenarioTag and 0xff, index)

    private fun singleBatch(
        conversationId: String,
        label: String,
        eventKey: String,
        body: String,
        timestamp: Long,
        own: Boolean = false,
    ) = OperationalBatch(
        identityHash = conversationId,
        identitySource = OperationalIdentitySource.SHORTCUT,
        displayLabel = label,
        events = listOf(OperationalEvent(eventKey, body, timestamp, own)),
    )

    private fun epochMs(date: LocalDate, time: String): Long =
        date.atTime(LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()

    private fun displayDate(date: LocalDate): String =
        com.barberflow.app.conversation.dateWithWeekday(date)

    private fun optionNumberForLabel(reply: String, target: String): String {
        val prefixes = listOf("1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣", "7️⃣", "8️⃣", "9️⃣", "🔟")
        for (line in reply.lineSequence()) {
            val trimmed = line.trim()
            prefixes.forEachIndexed { idx, prefix ->
                if (trimmed == "$prefix $target") return (idx + 1).toString()
            }
        }
        error("Opção '$target' não encontrada na resposta:\n$reply")
    }

    private fun assertNoOverlappingAppointments(appointments: List<AppointmentEntity>) {
        val confirmed = appointments.filter { it.status == "CONFIRMED" }
        for (i in confirmed.indices) {
            for (j in i + 1 until confirmed.size) {
                val a = confirmed[i]
                val b = confirmed[j]
                if (a.professionalId == b.professionalId) {
                    val overlaps = a.startsAtEpochMs < b.endsAtEpochMs && a.endsAtEpochMs > b.startsAtEpochMs
                    assertFalse("Agendamentos sobrepostos para ${a.professionalId}: $a e $b", overlaps)
                }
            }
        }
    }

    private suspend fun registerLinkedClient(
        chat: String,
        clientId: String,
        name: String,
        observeAt: Long = baseClock,
    ) {
        db.dao().saveClient(ClientEntity(id = clientId, name = name, phone = "", source = null, nameConfirmed = true))
        bindings.observe(chat, name, observeAt)
        assertTrue(bindings.link(chat, clientId))
        assertTrue(bindings.resume(chat, 0))
    }

    private suspend fun sendSingle(
        chat: String,
        label: String,
        eventKey: String,
        body: String,
        timestamp: Long = nextTimestamp(),
        targetAdapter: MessagingAdapter = adapter,
        enabled: suspend () -> Boolean = { true },
        onDispatch: (ConversationBinding) -> Unit = {},
        settings: MessagingSettings? = null,
    ): SendResult? = OperationalMessageProcessor(
        db = db,
        adapter = targetAdapter,
        enabled = enabled,
        now = { timestamp },
        onDispatch = onDispatch,
        settings = settings,
    ).process(singleBatch(chat, label, eventKey, body, timestamp))

    private suspend fun sendThroughOperationalPipeline(
        settings: MessagingSettings,
        chat: String,
        label: String,
        eventKey: String,
        body: String,
        timestamp: Long = nextTimestamp(),
        passSettingsToProcessor: Boolean = true,
        onSent: (String) -> Unit = {},
    ): SendResult? {
        var expectedBinding: ConversationBinding? = null
        val allowed: suspend () -> Boolean = {
            settings.operationalEnabled && !settings.paused && settings.listenerConnected
        }
        val gatedAdapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, replyBody: String): SendResult =
                deliverOperationalReply(
                    bindings = bindings,
                    settings = settings,
                    expected = expectedBinding,
                    conversationId = conversationId,
                    now = { timestamp },
                    extraPermitted = { true },
                    effect = {
                        onSent(replyBody)
                        adapter.record(conversationId, replyBody)
                        SendResult.Sent
                    },
                )
        }
        val result = sendSingle(
            chat = chat,
            label = label,
            eventKey = eventKey,
            body = body,
            timestamp = timestamp,
            targetAdapter = gatedAdapter,
            enabled = allowed,
            onDispatch = { expectedBinding = it },
            settings = if (passSettingsToProcessor) settings else null,
        )
        if (result != null) settings.recordOperationalResult(result)
        return result
    }

    @Before
    fun setUp() = runBlocking {
        clockCounter.set(baseClock)
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        adapter = RecordingMessagingAdapter()
        // Pausa do simulador não bloqueia modo operacional; mantém o fuso America/Sao_Paulo.
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After
    fun tearDown() {
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        db.close()
    }

    @Test(timeout = 60_000)
    fun `ten clients confirming the same slot simultaneously produce one booking and nine occupied warnings with refreshed slots`() =
        runBlocking {
            withTimeout(30_000) {
                val chats = (0 until 10).map { i -> chatId(1, i) }
                val clientIds = (0 until 10).map { i -> "c1-client-$i" }
                for (i in 0 until 10) {
                    registerLinkedClient(chats[i], clientIds[i], "Cliente $i")
                }

                // Todos os 10 chegam à revisão do mesmo horário (quarta 16/09 às 10:00, opção 2) de forma intercalada.
                val stepsToReview = listOf("oi", "1", "1", "1", "1", "2")
                stepsToReview.forEachIndexed { stepIdx, body ->
                    for (i in 0 until 10) {
                        assertEquals(
                            SendResult.Sent,
                            sendSingle(chats[i], "Cliente $i", "c1-prep-$i-$stepIdx", body),
                        )
                    }
                }
                for (chat in chats) {
                    val session = requireNotNull(db.dao().conversation(chat))
                    assertEquals("REVIEW", session.step)
                    assertEquals("10:00", session.time)
                    assertEquals("barber", session.professional)
                }
                assertTrue(db.dao().appointments().first().isEmpty())

                val sentBeforeConfirm = adapter.snapshot().size
                val startGate = CompletableDeferred<Unit>()
                val confirmResults = coroutineScope {
                    val jobs = chats.mapIndexed { i, chat ->
                        async(Dispatchers.IO) {
                            startGate.await()
                            sendSingle(chat, "Cliente $i", "c1-confirm-$i", "1")
                        }
                    }
                    startGate.complete(Unit)
                    jobs.awaitAll()
                }

                assertTrue("Todas as 10 confirmações devem gerar envio", confirmResults.all { it == SendResult.Sent })

                val targetStart = epochMs(wednesday, "10:00")
                val appointments = db.dao().appointments().first()
                assertEquals("Exatamente 1 agendamento deve ser criado", 1, appointments.size)
                val winner = appointments.single()
                assertEquals("CONFIRMED", winner.status)
                assertEquals("barber", winner.professionalId)
                assertEquals(targetStart, winner.startsAtEpochMs)
                assertEquals(targetStart + 30 * 60_000L, winner.endsAtEpochMs)
                assertEquals(1, db.dao().overlapCount("barber", targetStart, targetStart + 30 * 60_000L))
                assertNoOverlappingAppointments(appointments)

                val confirmReplies = adapter.snapshot().drop(sentBeforeConfirm)
                assertEquals(10, confirmReplies.size)
                assertEquals(chats.toSet(), confirmReplies.map { it.first }.toSet())

                val replyByChat = confirmReplies.toMap()
                val winnerChat = chats[clientIds.indexOf(winner.clientId)]
                val winnerReply = replyByChat.getValue(winnerChat)
                assertEquals("COMPLETE", db.dao().conversation(winnerChat)?.step)
                assertTrue("Ganhador deve receber confirmação: $winnerReply", winnerReply.contains("Horário confirmado"))
                assertTrue("Ganhador deve ver 10:00 confirmado: $winnerReply", winnerReply.contains("10:00"))

                val occupiedWarning = MessageTemplates.defaultBody("occupied_time_confirm")
                val loserChats = chats.filter { it != winnerChat }
                assertEquals(9, loserChats.size)
                for (loserChat in loserChats) {
                    val reply = replyByChat.getValue(loserChat)
                    assertEquals("TIME", db.dao().conversation(loserChat)?.step)
                    assertTrue("Perdedor deve receber aviso de horário ocupado: $reply", reply.contains(occupiedWarning))
                    assertTrue("Perdedor deve receber lista nova com 09:30: $reply", reply.contains("1️⃣ 09:30"))
                    assertTrue("Perdedor deve receber lista nova com 10:30: $reply", reply.contains("2️⃣ 10:30"))
                    assertFalse("Lista nova não pode mais oferecer 10:00: $reply", reply.contains("10:00"))
                    assertFalse("Perdedor não pode receber confirmação: $reply", reply.contains("Horário confirmado"))
                }
            }
        }

    @Test(timeout = 60_000)
    fun `twenty interleaved clients booking different slots finish with twenty matched bookings and zero cross talk`() =
        runBlocking {
            withTimeout(30_000) {
                // 3 dias com <= 10 horários por dia (9 + 10 + 10 = 29 slots), mantendo cada dia em página única.
                db.dao().deleteWorkingHours("wed")
                db.dao().saveWorkingHours(WorkingHoursEntity("wed-short", "barber", 3, 9 * 60, 14 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("thu-short", "barber", 4, 9 * 60, 14 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("fri-short", "barber", 5, 9 * 60, 14 * 60))

                data class ClientPlan(
                    val index: Int,
                    val chat: String,
                    val clientId: String,
                    val name: String,
                    val dayOption: String,
                    val date: LocalDate,
                    val targetTime: String,
                    val expectedStartMs: Long,
                    var step: Int = 0,
                    var chosenTimeOption: String? = null,
                )

                val targets = listOf(
                    Triple("1", wednesday, "09:30"),
                    Triple("1", wednesday, "10:00"),
                    Triple("1", wednesday, "10:30"),
                    Triple("1", wednesday, "11:00"),
                    Triple("1", wednesday, "11:30"),
                    Triple("1", wednesday, "12:00"),
                    Triple("1", wednesday, "12:30"),
                    Triple("2", thursday, "09:00"),
                    Triple("2", thursday, "09:30"),
                    Triple("2", thursday, "10:00"),
                    Triple("2", thursday, "10:30"),
                    Triple("2", thursday, "11:00"),
                    Triple("2", thursday, "11:30"),
                    Triple("2", thursday, "12:00"),
                    Triple("3", friday, "09:00"),
                    Triple("3", friday, "09:30"),
                    Triple("3", friday, "10:00"),
                    Triple("3", friday, "10:30"),
                    Triple("3", friday, "11:00"),
                    Triple("3", friday, "11:30"),
                )

                val plans = targets.mapIndexed { i, (dayOption, date, time) ->
                    ClientPlan(
                        index = i,
                        chat = chatId(2, i),
                        clientId = "c2-client-$i",
                        name = "Cliente %02d".format(Locale.ROOT, i),
                        dayOption = dayOption,
                        date = date,
                        targetTime = time,
                        expectedStartMs = epochMs(date, time),
                    )
                }
                for (plan in plans) {
                    registerLinkedClient(plan.chat, plan.clientId, plan.name)
                }

                // Ondas escalonadas: na mesma onda existem clientes em início, escolha de dia/hora, revisão e confirmação em paralelo.
                var wave = 0
                while (plans.any { it.step < 7 }) {
                    val activeInWave = plans.filter { it.step < 7 && wave >= (it.index % 5) }
                    val gate = CompletableDeferred<Unit>()
                    coroutineScope {
                        val jobs = activeInWave.map { plan ->
                            async(Dispatchers.IO) {
                                gate.await()
                                val body = when (plan.step) {
                                    0 -> "oi"
                                    1 -> "1"
                                    2 -> "1"
                                    3 -> "1"
                                    4 -> plan.dayOption
                                    5 -> requireNotNull(plan.chosenTimeOption)
                                    6 -> "1"
                                    else -> error("Passo inesperado: ${plan.step}")
                                }
                                val result = sendSingle(plan.chat, plan.name, "c2-${plan.index}-s${plan.step}", body)
                                assertEquals("Cliente ${plan.index} passo ${plan.step}", SendResult.Sent, result)
                                if (plan.step == 4) {
                                    val timeReply = adapter.repliesFor(plan.chat).last()
                                    plan.chosenTimeOption = optionNumberForLabel(timeReply, plan.targetTime)
                                }
                                plan.step += 1
                            }
                        }
                        gate.complete(Unit)
                        jobs.awaitAll()
                    }
                    wave += 1
                }

                val appointments = db.dao().appointments().first()
                assertEquals(20, appointments.size)
                assertTrue(appointments.all { it.status == "CONFIRMED" })
                assertEquals(20, appointments.map { it.clientId }.toSet().size)
                assertEquals(20, appointments.map { it.startsAtEpochMs }.toSet().size)
                assertNoOverlappingAppointments(appointments)

                val appointmentByClient = appointments.associateBy { it.clientId }
                assertEquals(20 * 7, adapter.snapshot().size)
                for (plan in plans) {
                    val booking = requireNotNull(appointmentByClient[plan.clientId])
                    assertEquals("Horário errado para ${plan.clientId}", plan.expectedStartMs, booking.startsAtEpochMs)
                    assertEquals(plan.expectedStartMs + 30 * 60_000L, booking.endsAtEpochMs)
                    val session = requireNotNull(db.dao().conversation(plan.chat))
                    assertEquals("COMPLETE", session.step)
                    assertEquals(plan.clientId, session.clientId)

                    val replies = adapter.repliesFor(plan.chat)
                    assertEquals("Cada conversa deve receber 7 respostas", 7, replies.size)
                    val dateLabel = displayDate(plan.date)
                    val reviewReply = replies[5]
                    assertTrue("Revisão errada em ${plan.chat}: $reviewReply", reviewReply.contains("*Dia:* $dateLabel"))
                    assertTrue("Hora errada na revisão em ${plan.chat}: $reviewReply", reviewReply.contains("*Hora:* ${plan.targetTime}"))
                    val confirmReply = replies[6]
                    assertTrue("Confirmação ausente em ${plan.chat}: $confirmReply", confirmReply.contains("Horário confirmado"))
                    assertTrue("Data errada na confirmação em ${plan.chat}: $confirmReply", confirmReply.contains("*Dia:* $dateLabel"))
                    assertTrue("Hora errada na confirmação em ${plan.chat}: $confirmReply", confirmReply.contains("*Hora:* ${plan.targetTime}"))
                }
            }
        }

    @Test(timeout = 60_000)
    fun `duplicate notification with same event id arriving concurrently is processed once with a single reply`() =
        runBlocking {
            withTimeout(30_000) {
                val chat = chatId(3, 0)
                registerLinkedClient(chat, "c3-client", "Cliente Duplicado")

                // Parte A: duplicação simultânea na abertura da conversa.
                val startTimestamp = nextTimestamp()
                val startGate = CompletableDeferred<Unit>()
                val startResults = coroutineScope {
                    val jobs = (0 until 2).map {
                        async(Dispatchers.IO) {
                            startGate.await()
                            sendSingle(chat, "Cliente Duplicado", "c3-dup-start", "oi", timestamp = startTimestamp)
                        }
                    }
                    startGate.complete(Unit)
                    jobs.awaitAll()
                }
                assertEquals(1, startResults.count { it == SendResult.Sent })
                assertEquals(1, startResults.count { it == null })
                assertEquals(1, adapter.repliesFor(chat).size)
                assertEquals("SERVICE", db.dao().conversation(chat)?.step)
                val startOutbox = requireNotNull(db.dao().outboxMessage("reply:c3-dup-start"))
                assertEquals("SENT", startOutbox.state)
                assertEquals(1, startOutbox.attempts)

                // Avança até a revisão de 10:00.
                listOf("1", "1", "1", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chat, "Cliente Duplicado", "c3-step-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chat)?.step)
                val repliesBeforeConfirm = adapter.repliesFor(chat).size

                // Parte B: duplicação simultânea na confirmação do agendamento.
                val confirmTimestamp = nextTimestamp()
                val confirmGate = CompletableDeferred<Unit>()
                val confirmResults = coroutineScope {
                    val jobs = (0 until 2).map {
                        async(Dispatchers.IO) {
                            confirmGate.await()
                            sendSingle(chat, "Cliente Duplicado", "c3-dup-confirm", "1", timestamp = confirmTimestamp)
                        }
                    }
                    confirmGate.complete(Unit)
                    jobs.awaitAll()
                }
                assertEquals(1, confirmResults.count { it == SendResult.Sent })
                assertEquals(1, confirmResults.count { it == null })
                assertEquals(repliesBeforeConfirm + 1, adapter.repliesFor(chat).size)
                assertTrue(adapter.repliesFor(chat).last().contains("Horário confirmado"))
                val confirmOutbox = requireNotNull(db.dao().outboxMessage("reply:c3-dup-confirm"))
                assertEquals("SENT", confirmOutbox.state)
                assertEquals(1, confirmOutbox.attempts)
                assertEquals(1, db.dao().appointments().first().size)
                assertEquals("COMPLETE", db.dao().conversation(chat)?.step)
            }
        }

    @Test(timeout = 60_000)
    fun `two rapid messages one and two from the same person keep conversation coherent without skipping steps or double booking`() =
        runBlocking {
            withTimeout(30_000) {
                // Parte A: "1" e "2" chegam juntas no mesmo batch na etapa REVIEW (como o WhatsApp empilha notificações).
                val chatA = chatId(4, 0)
                registerLinkedClient(chatA, "c4-client-a", "Cliente A")
                listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatA, "Cliente A", "c4-a-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chatA)?.step)

                val tA1 = nextTimestamp()
                val tA2 = tA1 + 1L
                val combinedBatch = OperationalBatch(
                    identityHash = chatA,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente A",
                    events = listOf(
                        OperationalEvent("c4-a-rapid-1", "1", tA1, own = false),
                        OperationalEvent("c4-a-rapid-2", "2", tA2, own = false),
                    ),
                )
                val batchResult = OperationalMessageProcessor(db, adapter, { true }, now = { tA2 }).process(combinedBatch)
                assertEquals(SendResult.Sent, batchResult)
                assertEquals("COMPLETE", db.dao().conversation(chatA)?.step)
                val bookingsA = db.dao().appointments().first().filter { it.clientId == "c4-client-a" }
                assertEquals("Mesmo com '1' e '2' juntos, só pode haver 1 agendamento", 1, bookingsA.size)
                // Confirmation reply is protected and must never be cancelled by a follow-up message in the same batch.
                assertEquals("SENT", db.dao().outboxMessage("reply:c4-a-rapid-1")?.state)
                assertTrue(
                    "Cliente A deve receber a confirmação do agendamento: ${adapter.repliesFor(chatA)}",
                    adapter.repliesFor(chatA).any { it.contains("Horário confirmado") },
                )
                assertEquals("SENT", db.dao().outboxMessage("reply:c4-a-rapid-2")?.state)

                // Parte B: "1" e "2" chegam em dois batches concorrentes quase juntos na etapa TIME (1=09:30, 2=10:30).
                val chatB = chatId(4, 1)
                registerLinkedClient(chatB, "c4-client-b", "Cliente B")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatB, "Cliente B", "c4-b-$idx", body))
                }
                assertEquals("TIME", db.dao().conversation(chatB)?.step)

                val tB1 = nextTimestamp()
                val tB2 = tB1 + 1L
                val gateB = CompletableDeferred<Unit>()
                coroutineScope {
                    val j1 = async(Dispatchers.IO) {
                        gateB.await()
                        sendSingle(chatB, "Cliente B", "c4-b-rapid-1", "1", timestamp = tB1)
                    }
                    val j2 = async(Dispatchers.IO) {
                        gateB.await()
                        sendSingle(chatB, "Cliente B", "c4-b-rapid-2", "2", timestamp = tB2)
                    }
                    gateB.complete(Unit)
                    awaitAll(j1, j2)
                }
                val sessionB = requireNotNull(db.dao().conversation(chatB))
                val bookingsB = db.dao().appointments().first().filter { it.clientId == "c4-client-b" }
                assertTrue("Não pode pular direto de TIME para agendamento confirmado", bookingsB.isEmpty())
                // Ordem 1->2: escolheu 1 (REVIEW) e corrigiu com 2 (volta a TIME). Ordem 2->1: escolheu 2 (REVIEW 10:30) e 1 ficou atrás do watermark.
                assertTrue(
                    "Estado incoerente para Cliente B: $sessionB",
                    (sessionB.step == "TIME" && sessionB.time == null) ||
                        (sessionB.step == "REVIEW" && sessionB.time == "10:30"),
                )

                // Parte C: "1" e "2" em dois batches concorrentes quase juntos na etapa REVIEW (para 09:30).
                val chatC = chatId(4, 2)
                registerLinkedClient(chatC, "c4-client-c", "Cliente C")
                listOf("oi", "1", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatC, "Cliente C", "c4-c-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chatC)?.step)

                val tC1 = nextTimestamp()
                val tC2 = tC1 + 1L
                val gateC = CompletableDeferred<Unit>()
                coroutineScope {
                    val j1 = async(Dispatchers.IO) {
                        gateC.await()
                        sendSingle(chatC, "Cliente C", "c4-c-rapid-1", "1", timestamp = tC1)
                    }
                    val j2 = async(Dispatchers.IO) {
                        gateC.await()
                        sendSingle(chatC, "Cliente C", "c4-c-rapid-2", "2", timestamp = tC2)
                    }
                    gateC.complete(Unit)
                    awaitAll(j1, j2)
                }
                val sessionC = requireNotNull(db.dao().conversation(chatC))
                val bookingsC = db.dao().appointments().first().filter { it.clientId == "c4-client-c" }
                assertTrue("Nunca pode criar 2 agendamentos para o mesmo cliente", bookingsC.size <= 1)
                assertTrue(
                    "Sessão e banco de Cliente C devem ficar coerentes: session=$sessionC bookings=${bookingsC.size}",
                    (sessionC.step == "COMPLETE" && bookingsC.size == 1) ||
                        (sessionC.step == "TIME" && bookingsC.isEmpty()),
                )
                assertNoOverlappingAppointments(db.dao().appointments().first())
            }
        }

    @Test(timeout = 60_000)
    fun `deterministic one then two at time step clears time on return to time and two then one stays on review`() =
        runBlocking {
            withTimeout(30_000) {
                // Ocupa 10:00 como na Parte A para reproduzir exatamente 1=09:30 e 2=10:30 na etapa TIME.
                db.dao().saveClient(ClientEntity("t50-blocker", "Cliente Bloqueio", ""))
                val blockerStart = epochMs(wednesday, "10:00")
                assertTrue(
                    BookingStore(db).reserve(
                        AppointmentEntity(
                            id = "t50-blocker-1000",
                            clientId = "t50-blocker",
                            professionalId = "barber",
                            serviceId = "cut",
                            startsAtEpochMs = blockerStart,
                            endsAtEpochMs = blockerStart + 30 * 60_000L,
                            status = "CONFIRMED",
                        ),
                    ),
                )

                // Intercalação 1 -> 2 (determinística, sem corrida de threads):
                // "1" (t1) avança TIME -> REVIEW (09:30); "2" (t2 = t1 + 1) corrige na REVIEW e volta a TIME com time == null.
                val chat12 = chatId(16, 0)
                registerLinkedClient(chat12, "t50-client-12", "Cliente 12")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chat12, "Cliente 12", "t50-12-prep-$idx", body))
                }
                assertEquals("TIME", db.dao().conversation(chat12)?.step)

                val t1 = nextTimestamp()
                val t2 = t1 + 1L
                assertEquals(SendResult.Sent, sendSingle(chat12, "Cliente 12", "t50-12-msg-1", "1", timestamp = t1))
                val afterOne = requireNotNull(db.dao().conversation(chat12))
                assertEquals("REVIEW", afterOne.step)
                assertEquals("09:30", afterOne.time)

                assertEquals(SendResult.Sent, sendSingle(chat12, "Cliente 12", "t50-12-msg-2", "2", timestamp = t2))
                val afterTwo = requireNotNull(db.dao().conversation(chat12))
                assertEquals("TIME", afterTwo.step)
                assertNull("Ao voltar de REVIEW para TIME, o horário escolhido deve ser limpo: $afterTwo", afterTwo.time)
                assertEquals("2026-09-16", afterTwo.date)
                assertEquals("cut", afterTwo.service)
                assertEquals("barber", afterTwo.professional)
                assertTrue(
                    "Não pode criar agendamento ao corrigir na revisão",
                    db.dao().appointments().first().none { it.clientId == "t50-client-12" },
                )
                assertEquals("TIME", db.menus().get(chat12)?.kind)
                val reopenedTimeReply = adapter.repliesFor(chat12).last()
                assertTrue("Deve reexibir 09:30: $reopenedTimeReply", reopenedTimeReply.contains("1️⃣ 09:30"))
                assertTrue("Deve reexibir 10:30: $reopenedTimeReply", reopenedTimeReply.contains("2️⃣ 10:30"))

                // Intercalação 2 -> 1 (determinística):
                // "2" (t4) avança TIME -> REVIEW (10:30) e move o watermark; "1" (t3 = t4 - 1) fica atrás do watermark.
                val chat21 = chatId(16, 1)
                registerLinkedClient(chat21, "t50-client-21", "Cliente 21")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chat21, "Cliente 21", "t50-21-prep-$idx", body))
                }
                assertEquals("TIME", db.dao().conversation(chat21)?.step)

                val t3 = nextTimestamp()
                val t4 = t3 + 1L
                assertEquals(SendResult.Sent, sendSingle(chat21, "Cliente 21", "t50-21-msg-2", "2", timestamp = t4))
                assertNull(sendSingle(chat21, "Cliente 21", "t50-21-msg-1", "1", timestamp = t3))
                val afterDelayedOne = requireNotNull(db.dao().conversation(chat21))
                assertEquals("REVIEW", afterDelayedOne.step)
                assertEquals("10:30", afterDelayedOne.time)
                assertTrue(db.dao().appointments().first().none { it.clientId == "t50-client-21" })

                // A partir de TIME limpo em chat12, escolher "2" (10:30) e confirmar "1" reserva 10:30, nunca o 09:30 descartado.
                assertEquals(SendResult.Sent, sendSingle(chat12, "Cliente 12", "t50-12-reselect", "2"))
                assertEquals(SendResult.Sent, sendSingle(chat12, "Cliente 12", "t50-12-confirm", "1"))
                val booked12 = db.dao().appointments().first().single { it.clientId == "t50-client-12" }
                assertEquals(epochMs(wednesday, "10:30"), booked12.startsAtEpochMs)
            }
        }

    @Test(timeout = 60_000)
    fun `ten new phone numbers arriving simultaneously each receive name prompt with no duplicate clients or swapped names`() =
        runBlocking {
            withTimeout(30_000) {
                val chats = (0 until 10).map { i -> chatId(5, i) }
                val expectedNames = listOf(
                    "Ana Paula",
                    "Bruno Costa",
                    "Carlos Eduardo",
                    "Daniela Souza",
                    "Eduardo Lima",
                    "Fernanda Alves",
                    "Gabriel Rocha",
                    "Helena Martins",
                    "Igor Ferreira",
                    "Juliana Dias",
                )

                // Onda 1: 10 números desconhecidos mandam "Oi" ao mesmo tempo.
                val firstWaveGate = CompletableDeferred<Unit>()
                val firstWaveResults = coroutineScope {
                    val jobs = chats.mapIndexed { i, chat ->
                        async(Dispatchers.IO) {
                            firstWaveGate.await()
                            sendSingle(chat, "Contato Novo $i", "c5-hi-$i", "Oi")
                        }
                    }
                    firstWaveGate.complete(Unit)
                    jobs.awaitAll()
                }
                assertTrue(firstWaveResults.all { it == SendResult.Sent })
                assertEquals(10, adapter.snapshot().size)

                val initialClientIds = mutableListOf<String>()
                for (i in 0 until 10) {
                    val chat = chats[i]
                    val replies = adapter.repliesFor(chat)
                    assertEquals(1, replies.size)
                    assertTrue("Deve pedir o nome para $chat: ${replies.single()}", replies.single().contains("qual é o seu *nome*?"))
                    val binding = requireNotNull(bindings.get(chat))
                    assertFalse(binding.paused)
                    assertFalse(binding.blocked)
                    val clientId = requireNotNull(binding.clientId)
                    initialClientIds += clientId
                    val client = requireNotNull(db.dao().client(clientId))
                    assertEquals("whatsapp", client.source)
                    assertFalse(client.nameConfirmed)
                    val session = requireNotNull(db.dao().conversation(chat))
                    assertEquals("ASK_NAME", session.step)
                    assertEquals(clientId, session.clientId)
                }
                assertEquals("Nenhum cliente pode ser compartilhado entre conversas", 10, initialClientIds.toSet().size)
                assertEquals("Nenhum cliente duplicado pode ser criado", 10, db.dao().clients().first().size)

                // Onda 2: todos os 10 respondem seus nomes ao mesmo tempo.
                val secondWaveGate = CompletableDeferred<Unit>()
                val secondWaveResults = coroutineScope {
                    val jobs = chats.mapIndexed { i, chat ->
                        async(Dispatchers.IO) {
                            secondWaveGate.await()
                            sendSingle(chat, "Contato Novo $i", "c5-name-$i", expectedNames[i])
                        }
                    }
                    secondWaveGate.complete(Unit)
                    jobs.awaitAll()
                }
                assertTrue(secondWaveResults.all { it == SendResult.Sent })
                assertEquals("Responder o nome não pode criar clientes duplicados", 10, db.dao().clients().first().size)

                for (i in 0 until 10) {
                    val chat = chats[i]
                    val expectedName = expectedNames[i]
                    val binding = requireNotNull(bindings.get(chat))
                    assertEquals("Vínculo deve manter o mesmo cliente provisório", initialClientIds[i], binding.clientId)
                    val client = requireNotNull(db.dao().client(requireNotNull(binding.clientId)))
                    assertEquals(expectedName, client.name)
                    assertTrue(client.nameConfirmed)
                    assertEquals("SERVICE", db.dao().conversation(chat)?.step)

                    val replies = adapter.repliesFor(chat)
                    assertEquals(2, replies.size)
                    val greetingReply = replies[1]
                    assertTrue("Conversa $chat deve cumprimentar com o próprio nome: $greetingReply", greetingReply.contains("Prazer, *$expectedName*!"))
                    assertTrue("Conversa $chat deve receber o menu principal: $greetingReply", greetingReply.contains("1️⃣ *Agendar horário*"))
                    for (j in 0 until 10) {
                        if (j != i) {
                            assertFalse(
                                "Nome de outra conversa (${expectedNames[j]}) vazou para $chat: $greetingReply",
                                greetingReply.contains(expectedNames[j]),
                            )
                        }
                    }
                }
            }
        }

    @Test(timeout = 60_000)
    fun `thirty interleaved clients complete bookings in one hour while out of office bots pause only themselves`() =
        runBlocking {
            withTimeout(30_000) {
                // 4 days with <= 10 slots per day (9 + 10 + 10 + 10 = 39 slots, single page per day).
                db.dao().deleteWorkingHours("wed")
                db.dao().saveWorkingHours(WorkingHoursEntity("wed-cap", "barber", 3, 9 * 60, 14 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("thu-cap", "barber", 4, 9 * 60, 14 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("fri-cap", "barber", 5, 9 * 60, 14 * 60))
                db.dao().saveWorkingHours(WorkingHoursEntity("sat-cap", "barber", 6, 9 * 60, 14 * 60))

                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                }
                val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

                data class BusyClientPlan(
                    val index: Int,
                    val chat: String,
                    val name: String,
                    val dayOption: String,
                    val date: LocalDate,
                    val targetTime: String,
                    val expectedStartMs: Long,
                    var step: Int = 0,
                    var chosenTimeOption: String? = null,
                )

                val names = listOf(
                    "Ana Paula", "Bruno Costa", "Carlos Eduardo", "Daniela Souza", "Eduardo Lima",
                    "Fernanda Alves", "Gabriel Rocha", "Helena Martins", "Igor Ferreira", "Juliana Dias",
                    "Kleber Nunes", "Larissa Melo", "Marcelo Gomes", "Natalia Ribeiro", "Otavio Campos",
                    "Patricia Ramos", "Rafael Teixeira", "Sabrina Correia", "Thiago Moura", "Vanessa Duarte",
                    "Wagner Freitas", "Yasmin Cardoso", "Andre Monteiro", "Beatriz Castro", "Caio Rezende",
                    "Debora Lopes", "Felipe Barros", "Giovana Pires", "Henrique Braga", "Isabela Cunha",
                )
                val targets = listOf(
                    Triple("1", wednesday, "09:30"), Triple("1", wednesday, "10:00"),
                    Triple("1", wednesday, "10:30"), Triple("1", wednesday, "11:00"),
                    Triple("1", wednesday, "11:30"), Triple("1", wednesday, "12:00"),
                    Triple("1", wednesday, "12:30"), Triple("1", wednesday, "13:00"),
                    Triple("2", thursday, "09:00"), Triple("2", thursday, "09:30"),
                    Triple("2", thursday, "10:00"), Triple("2", thursday, "10:30"),
                    Triple("2", thursday, "11:00"), Triple("2", thursday, "11:30"),
                    Triple("2", thursday, "12:00"), Triple("2", thursday, "12:30"),
                    Triple("3", friday, "09:00"), Triple("3", friday, "09:30"),
                    Triple("3", friday, "10:00"), Triple("3", friday, "10:30"),
                    Triple("3", friday, "11:00"), Triple("3", friday, "11:30"),
                    Triple("3", friday, "12:00"),
                    Triple("4", saturday, "09:00"), Triple("4", saturday, "09:30"),
                    Triple("4", saturday, "10:00"), Triple("4", saturday, "10:30"),
                    Triple("4", saturday, "11:00"), Triple("4", saturday, "11:30"),
                    Triple("4", saturday, "12:00"),
                )
                assertEquals(30, names.size)
                assertEquals(30, targets.size)

                val plans = targets.mapIndexed { i, (dayOption, date, time) ->
                    BusyClientPlan(
                        index = i,
                        chat = chatId(6, i),
                        name = names[i],
                        dayOption = dayOption,
                        date = date,
                        targetTime = time,
                        expectedStartMs = epochMs(date, time),
                    )
                }

                // Two external auto-reply bots: one floods within 1 minute (12/min), the other replies steadily (45/h).
                val fastBotChat = chatId(6, 100)
                val slowBotChat = chatId(6, 101)
                registerLinkedClient(fastBotChat, "c6-fast-bot", "Robô Ausência Rápido")
                registerLinkedClient(slowBotChat, "c6-slow-bot", "Robô Ausência Lento")
                val botScript = listOf("menu", "1", "0")

                var wave = 0
                while (plans.any { it.step < 8 }) {
                    val activeInWave = plans.filter { it.step < 8 && wave >= (it.index % 5) }
                    val gate = CompletableDeferred<Unit>()
                    coroutineScope {
                        val jobs = activeInWave.map { plan ->
                            async(Dispatchers.IO) {
                                gate.await()
                                val body = when (plan.step) {
                                    0 -> "Oi"
                                    1 -> plan.name
                                    2 -> "1"
                                    3 -> "1"
                                    4 -> "1"
                                    5 -> plan.dayOption
                                    6 -> requireNotNull(plan.chosenTimeOption)
                                    7 -> "1"
                                    else -> error("Passo inesperado: ${plan.step}")
                                }
                                val result = sendThroughOperationalPipeline(
                                    settings = settings,
                                    chat = plan.chat,
                                    label = "Novo ${plan.index}",
                                    eventKey = "c6-client-${plan.index}-s${plan.step}",
                                    body = body,
                                )
                                assertEquals("Cliente ${plan.index} passo ${plan.step}", SendResult.Sent, result)
                                if (plan.step == 5) {
                                    val timeReply = adapter.repliesFor(plan.chat).last()
                                    plan.chosenTimeOption = optionNumberForLabel(timeReply, plan.targetTime)
                                }
                                plan.step += 1
                            }
                        }
                        gate.complete(Unit)
                        jobs.awaitAll()
                    }

                    // Mid-rush: fast out-of-office bot floods > 12 messages in 1 minute and pauses ONLY itself.
                    if (wave == 2) {
                        repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { idx ->
                            val res = sendThroughOperationalPipeline(
                                settings = settings,
                                chat = fastBotChat,
                                label = "Robô Ausência Rápido",
                                eventKey = "c6-fast-bot-$idx",
                                body = botScript[idx % botScript.size],
                            )
                            assertEquals("Fast bot reply $idx should succeed before limit", SendResult.Sent, res)
                        }
                        repeat(4) { extra ->
                            val blocked = sendThroughOperationalPipeline(
                                settings = settings,
                                chat = fastBotChat,
                                label = "Robô Ausência Rápido",
                                eventKey = "c6-fast-bot-over-$extra",
                                body = "menu",
                            )
                            assertNull("Fast bot over 12/min must be paused without dispatching", blocked)
                        }
                        val fastBinding = requireNotNull(bindings.get(fastBotChat))
                        assertTrue("Fast auto-reply bot conversation must be paused", fastBinding.paused)
                        assertEquals(
                            ConversationDisplayState.NEEDS_YOU,
                            conversationDisplayState(fastBinding, db.dao().conversation(fastBotChat), now = fastBinding.pausedAt),
                        )
                        assertEquals(
                            MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON,
                            settings.conversationPauseReason(fastBotChat),
                        )
                        assertFalse("Fast bot must never pause the robot globally", settings.paused)
                        assertEquals(0, prefs.getInt("op_failures", 0))
                    }

                    // Later in the rush: slower out-of-office bot sends 10/min until the 45/h limit and pauses ONLY itself.
                    if (wave == 5) {
                        for (seq in 0 until MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES) {
                            if (seq > 0 && seq % 10 == 0) clockCounter.addAndGet(60_000L)
                            val res = sendThroughOperationalPipeline(
                                settings = settings,
                                chat = slowBotChat,
                                label = "Robô Ausência Lento",
                                eventKey = "c6-slow-bot-$seq",
                                body = botScript[seq % botScript.size],
                            )
                            assertEquals("Slow bot reply $seq should succeed before 45/h limit", SendResult.Sent, res)
                        }
                        val overHourly = sendThroughOperationalPipeline(
                            settings = settings,
                            chat = slowBotChat,
                            label = "Robô Ausência Lento",
                            eventKey = "c6-slow-bot-over",
                            body = "menu",
                        )
                        assertNull("Slow bot over 45/h must be paused without dispatching", overHourly)
                        val slowBinding = requireNotNull(bindings.get(slowBotChat))
                        assertTrue("Slow auto-reply bot conversation must be paused", slowBinding.paused)
                        assertEquals(
                            ConversationDisplayState.NEEDS_YOU,
                            conversationDisplayState(slowBinding, db.dao().conversation(slowBotChat), now = slowBinding.pausedAt),
                        )
                        assertEquals(
                            MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON,
                            settings.conversationPauseReason(slowBotChat),
                        )
                        assertFalse("Slow bot must never pause the robot globally", settings.paused)
                        assertEquals(0, prefs.getInt("op_failures", 0))
                    }

                    wave += 1
                }

                assertFalse("Robot must stay active for the entire busy hour", settings.paused)
                assertEquals(0, prefs.getInt("op_failures", 0))

                val appointments = db.dao().appointments().first()
                assertEquals("Todos os 30 clientes devem concluir o agendamento", 30, appointments.size)
                assertTrue(appointments.all { it.status == "CONFIRMED" })
                assertEquals(30, appointments.map { it.clientId }.toSet().size)
                assertEquals(30, appointments.map { it.startsAtEpochMs }.toSet().size)
                assertNoOverlappingAppointments(appointments)

                for (plan in plans) {
                    val binding = requireNotNull(bindings.get(plan.chat))
                    assertFalse("Cliente legítimo ${plan.index} não pode ser pausado", binding.paused)
                    val session = requireNotNull(db.dao().conversation(plan.chat))
                    assertEquals("COMPLETE", session.step)
                    val replies = adapter.repliesFor(plan.chat)
                    assertEquals("Cliente novo deve receber 8 respostas", 8, replies.size)
                    val confirmReply = replies.last()
                    assertTrue("Confirmação ausente para ${plan.name}: $confirmReply", confirmReply.contains("Horário confirmado"))
                    assertTrue(confirmReply.contains("*Dia:* ${displayDate(plan.date)}"))
                    assertTrue(confirmReply.contains("*Hora:* ${plan.targetTime}"))
                }
                assertEquals(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES, adapter.repliesFor(fastBotChat).size)
                assertEquals(MessagingSettings.MAX_CONVERSATION_HOURLY_REPLIES, adapter.repliesFor(slowBotChat).size)
            }
        }

    @Test(timeout = 60_000)
    fun `quota is checked before processing so hitting global or per conversation cap never books silently`() =
        runBlocking {
            withTimeout(30_000) {
                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                }

                // Part A: global 300/h cap reached right before client sends "1" to confirm at REVIEW.
                val globalVictimChat = chatId(8, 0)
                registerLinkedClient(globalVictimChat, "t44-item2-global", "Cliente Global")
                listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(
                        SendResult.Sent,
                        sendThroughOperationalPipeline(settings, globalVictimChat, "Cliente Global", "t44-i2-g-$idx", body),
                    )
                }
                assertEquals("REVIEW", db.dao().conversation(globalVictimChat)?.step)
                assertTrue(db.dao().appointments().first().isEmpty())

                val fillerRemaining = MessagingSettings.MAX_HOURLY_REPLIES - 6
                repeat(fillerRemaining) { idx ->
                    val fillerChat = chatId(8, 10 + (idx / 10))
                    assertTrue(
                        "Filler claim $idx should succeed",
                        settings.claimOperationalReply(fillerChat, nextTimestamp()),
                    )
                }
                assertFalse("Robot should still be unpaused before the 301st attempt", settings.paused)

                val blockedGlobal = sendThroughOperationalPipeline(
                    settings = settings,
                    chat = globalVictimChat,
                    label = "Cliente Global",
                    eventKey = "t44-item2-global-confirm",
                    body = "1",
                )
                assertNull("301st reply must be rejected before coordinator commits", blockedGlobal)
                assertTrue("Global cap must pause automation", settings.paused)
                assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, settings.lastDiagnostic)
                assertTrue("No silent CONFIRMED appointment may be created", db.dao().appointments().first().isEmpty())
                assertEquals("REVIEW", db.dao().conversation(globalVictimChat)?.step)
                assertNull(db.dao().outboxMessage("reply:t44-item2-global-confirm"))

                // Part B: per-conversation 45/h cap reached right before client sends "1" to confirm at REVIEW.
                settings.clearLocalData()
                settings.operationalEnabled = true
                settings.paused = false
                settings.setListenerConnected(true)

                val convVictimChat = chatId(8, 1)
                registerLinkedClient(convVictimChat, "t44-item2-conv", "Cliente Conversa")
                listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(
                        SendResult.Sent,
                        sendThroughOperationalPipeline(settings, convVictimChat, "Cliente Conversa", "t44-i2-c-$idx", body),
                    )
                }
                assertEquals("REVIEW", db.dao().conversation(convVictimChat)?.step)
                val gen = requireNotNull(bindings.get(convVictimChat)).automationSince
                // Add 39 more claims across minutes (6 + 10 + 10 + 10 + 9 = 45/h, under 12/min).
                for (countInMin in listOf(10, 10, 10, 9)) {
                    clockCounter.addAndGet(60_000L)
                    repeat(countInMin) {
                        assertEquals(
                            OperationalQuotaResult.ALLOWED,
                            settings.claimOperationalReplyOutcome(convVictimChat, nextTimestamp(), gen),
                        )
                    }
                }
                assertFalse(settings.paused)
                assertFalse(bindings.get(convVictimChat)!!.paused)

                val blockedConv = sendThroughOperationalPipeline(
                    settings = settings,
                    chat = convVictimChat,
                    label = "Cliente Conversa",
                    eventKey = "t44-item2-conv-confirm",
                    body = "1",
                )
                assertNull("46th reply in same conversation must be blocked before processing", blockedConv)
                assertTrue("No silent booking may be created when per-conversation cap hits", db.dao().appointments().first().isEmpty())
                assertEquals("REVIEW", db.dao().conversation(convVictimChat)?.step)
                assertNull(db.dao().outboxMessage("reply:t44-item2-conv-confirm"))
                val pausedBinding = requireNotNull(bindings.get(convVictimChat))
                assertTrue(pausedBinding.paused)
                assertEquals(
                    ConversationDisplayState.NEEDS_YOU,
                    conversationDisplayState(pausedBinding, db.dao().conversation(convVictimChat), now = pausedBinding.pausedAt),
                )
                assertEquals(
                    MessagingSettings.CONVERSATION_HOURLY_PAUSE_REASON,
                    settings.conversationPauseReason(convVictimChat),
                )
                assertFalse("Per-conversation cap must never pause the whole robot", settings.paused)
            }
        }

    @Test(timeout = 60_000)
    fun `slow retrying conversation never blocks other clients in operational event dispatcher`() =
        runBlocking {
            withTimeout(30_000) {
                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                }
                val slowChat = chatId(9, 0)
                val fastChats = (1..38).map { chatId(9, it) }
                registerLinkedClient(slowChat, "t44-slow", "Cliente Lento", observeAt = 1L)
                fastChats.forEachIndexed { idx, chat ->
                    registerLinkedClient(chat, "t44-fast-$idx", "Cliente Rápido $idx", observeAt = 1L)
                }

                val slowSendAttempts = AtomicInteger(0)
                val fastCompleted = AtomicInteger(0)
                val fastCompletedWhenSlowRetried = AtomicInteger(-1)
                val allFastDone = CompletableDeferred<Unit>()
                val slowDone = CompletableDeferred<SendResult?>()
                val dispatcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val dispatcher = OperationalEventDispatcher(
                    scope = dispatcherScope,
                    now = System::currentTimeMillis,
                    processAttempt = { work ->
                        val batch = work.batch
                        if (batch.identityHash == slowChat && work.attempt >= 1) {
                            fastCompletedWhenSlowRetried.compareAndSet(-1, fastCompleted.get())
                        }
                        var expectedBinding = bindings.get(batch.identityHash)
                        val allowed: suspend () -> Boolean = {
                            settings.operationalEnabled && !settings.paused && settings.listenerConnected
                        }
                        val workAdapter = object : MessagingAdapter {
                            override suspend fun send(conversationId: String, body: String): SendResult {
                                if (conversationId == slowChat && slowSendAttempts.incrementAndGet() == 1) {
                                    return SendResult.Unavailable("Notificação indisponível")
                                }
                                return deliverOperationalReply(
                                    bindings = bindings,
                                    settings = settings,
                                    expected = expectedBinding,
                                    conversationId = conversationId,
                                    now = System::currentTimeMillis,
                                    extraPermitted = { true },
                                    effect = {
                                        adapter.record(conversationId, body)
                                        SendResult.Sent
                                    },
                                )
                            }
                        }
                        val processor = OperationalMessageProcessor(
                            db = db,
                            adapter = workAdapter,
                            enabled = allowed,
                            now = System::currentTimeMillis,
                            onDispatch = { expectedBinding = it },
                            settings = settings,
                        )
                        val result = processor.process(batch)
                        if (result != null) settings.recordOperationalResult(result)
                        if (batch.identityHash == slowChat && result == SendResult.Sent) {
                            slowDone.complete(result)
                        } else if (batch.identityHash != slowChat && result == SendResult.Sent) {
                            if (fastCompleted.incrementAndGet() == fastChats.size) {
                                allFastDone.complete(Unit)
                            }
                        }
                        if (result is SendResult.Unavailable &&
                            !MessagingSettings.isQuotaUnavailable(result) &&
                            work.attempt < OperationalEventDispatcher.MAX_RETRIES
                        ) {
                            val ids = batch.events.asSequence().filter { !it.own }.map { "reply:${it.eventKey}" }.toSet()
                            val pending = db.dao().pendingOutboxForConversation(batch.identityHash)
                                .firstOrNull { it.id in ids && it.attempts < 3 }
                            pending?.let { RetryDirective(it.nextAttemptAt) }
                        } else {
                            null
                        }
                    },
                )
                try {
                    val eventTime = System.currentTimeMillis() - 50L
                    assertTrue(
                        dispatcher.enqueue(
                            singleBatch(slowChat, "Cliente Lento", "t44-i3-slow", "oi", eventTime),
                            "key-slow",
                        ),
                    )
                    // Enqueue 38 fast chats (> old 32-slot queue limit) immediately behind the slow chat.
                    fastChats.forEachIndexed { idx, chat ->
                        assertTrue(
                            "Queue must accept chat $idx beyond old 32-slot limit",
                            dispatcher.enqueue(
                                singleBatch(chat, "Cliente Rápido $idx", "t44-i3-fast-$idx", "oi", eventTime),
                                "key-fast-$idx",
                            ),
                        )
                    }

                    withTimeout(15_000) { allFastDone.await() }
                    val slowResult = withTimeout(15_000) { slowDone.await() }

                    assertEquals(SendResult.Sent, slowResult)
                    assertEquals(2, slowSendAttempts.get())
                    assertTrue(
                        "Other clients must be served while slow chat waits on 1s retry backoff (completed before retry=${fastCompletedWhenSlowRetried.get()})",
                        fastCompletedWhenSlowRetried.get() >= 5,
                    )
                    assertEquals(fastChats.size, fastCompleted.get())
                    assertFalse("Retry backoff and burst > 32 must never pause robot globally", settings.paused)
                    assertEquals(1, adapter.repliesFor(slowChat).size)
                    fastChats.forEach { chat ->
                        assertEquals(1, adapter.repliesFor(chat).size)
                    }
                } finally {
                    dispatcher.stopAndJoin()
                    dispatcherScope.cancel()
                }
            }
        }

    @Test(timeout = 60_000)
    fun `per conversation minute limit pauses only that conversation never increments device failures or pauses robot`() =
        runBlocking {
            withTimeout(30_000) {
                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                }
                val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)

                // Part A: pre-check path pauses only the flooding conversation; other clients keep working.
                val spamChat = chatId(10, 0)
                val normalChat = chatId(10, 1)
                registerLinkedClient(spamChat, "t44-spam", "Contato Spam")
                registerLinkedClient(normalChat, "t44-normal", "Cliente Normal")
                val validCycle = listOf("menu", "1", "0")

                repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) { idx ->
                    assertEquals(
                        SendResult.Sent,
                        sendThroughOperationalPipeline(
                            settings,
                            spamChat,
                            "Contato Spam",
                            "t44-i4-spam-$idx",
                            validCycle[idx % validCycle.size],
                        ),
                    )
                }
                repeat(4) { extra ->
                    assertNull(
                        sendThroughOperationalPipeline(
                            settings,
                            spamChat,
                            "Contato Spam",
                            "t44-i4-spam-over-$extra",
                            "menu",
                        ),
                    )
                }
                val spamBinding = requireNotNull(bindings.get(spamChat))
                assertTrue(spamBinding.paused)
                assertEquals(
                    ConversationDisplayState.NEEDS_YOU,
                    conversationDisplayState(spamBinding, db.dao().conversation(spamChat), now = spamBinding.pausedAt),
                )
                assertEquals(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON, settings.conversationPauseReason(spamChat))
                assertFalse("Per-minute limit on one chat must never pause robot globally", settings.paused)
                assertEquals(0, prefs.getInt("op_failures", 0))

                // Other client continues normally.
                assertEquals(
                    SendResult.Sent,
                    sendThroughOperationalPipeline(settings, normalChat, "Cliente Normal", "t44-i4-normal-hi", "oi"),
                )

                // Operator resumes spamChat -> generation advances and chat can be served again.
                val resumeAt = nextTimestamp()
                assertTrue(bindings.resume(spamChat, resumeAt))
                assertEquals(
                    SendResult.Sent,
                    sendThroughOperationalPipeline(settings, spamChat, "Contato Spam", "t44-i4-spam-resumed", "oi"),
                )
                assertNull(settings.conversationPauseReason(spamChat))

                // Part B: defense-in-depth delivery-time rate limit (without pre-check) still never counts op_failures or retries.
                val directChat = chatId(10, 2)
                registerLinkedClient(directChat, "t44-direct", "Contato Direto")
                val directGen = requireNotNull(bindings.get(directChat)).automationSince
                repeat(MessagingSettings.MAX_CONVERSATION_MINUTE_REPLIES) {
                    assertEquals(
                        OperationalQuotaResult.ALLOWED,
                        settings.claimOperationalReplyOutcome(directChat, nextTimestamp(), directGen),
                    )
                }
                val directResult = sendThroughOperationalPipeline(
                    settings = settings,
                    chat = directChat,
                    label = "Contato Direto",
                    eventKey = "t44-i4-direct-13",
                    body = "oi",
                    passSettingsToProcessor = false,
                )
                assertEquals(SendResult.Unavailable(MessagingSettings.CONVERSATION_MINUTE_PAUSE_REASON), directResult)
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:t44-i4-direct-13")?.state)
                assertTrue(requireNotNull(bindings.get(directChat)).paused)
                assertFalse(settings.paused)
                assertEquals(0, prefs.getInt("op_failures", 0))
            }
        }

    @Test(timeout = 60_000)
    fun `two messages with identical timestamp are both processed without losing the second or replaying duplicates`() =
        runBlocking {
            withTimeout(30_000) {
                val chat = chatId(11, 0)
                registerLinkedClient(chat, "t44-same-ts", "Cliente Mesmo Segundo")

                val sameTs = nextTimestamp()
                val ev1 = OperationalEvent("t44-ts-1", "oi", sameTs, own = false)
                val ev2 = OperationalEvent("t44-ts-2", "1", sameTs, own = false)
                val ev3 = OperationalEvent("t44-ts-3", "1", sameTs, own = false)

                fun proc() = OperationalMessageProcessor(db, adapter, { true }, now = { sameTs })
                fun batchOf(vararg events: OperationalEvent) = OperationalBatch(
                    identityHash = chat,
                    identitySource = OperationalIdentitySource.SHORTCUT,
                    displayLabel = "Cliente Mesmo Segundo",
                    events = events.toList(),
                )

                // Batch 1: "oi" at T sets lastProcessedAt = T.
                assertEquals(SendResult.Sent, proc().process(batchOf(ev1)))
                assertEquals(sameTs, bindings.get(chat)!!.lastProcessedAt)
                assertEquals(1, adapter.repliesFor(chat).size)

                // Batch 2: "1" arrives with exact same timestamp T (WhatsApp truncated to seconds) alongside "oi".
                assertEquals(SendResult.Sent, proc().process(batchOf(ev1, ev2)))
                assertEquals("Second message at same timestamp must be processed without replaying first", 2, adapter.repliesFor(chat).size)
                assertTrue("Expected services menu: ${adapter.repliesFor(chat).last()}", adapter.repliesFor(chat).last().contains("Corte"))

                // Batch 3: third message "1" at the exact same timestamp T advances to PROFESSIONAL.
                assertEquals(SendResult.Sent, proc().process(batchOf(ev1, ev2, ev3)))
                assertEquals(3, adapter.repliesFor(chat).size)
                assertEquals("PROFESSIONAL", db.dao().conversation(chat)?.step)

                // Exact replay of Batch 3 must NOT reprocess any already-seen eventKey.
                assertNull(proc().process(batchOf(ev1, ev2, ev3)))
                assertEquals(3, adapter.repliesFor(chat).size)

                // Strictly older event (T - 1 < lastProcessedAt) remains excluded.
                assertNull(proc().process(batchOf(OperationalEvent("t44-ts-older", "menu", sameTs - 1L, own = false))))
                assertEquals(3, adapter.repliesFor(chat).size)

                // Event at exact automationSince boundary after resume remains excluded.
                val resumeTs = sameTs + 100L
                assertTrue(bindings.resume(chat, resumeTs))
                assertNull(
                    OperationalMessageProcessor(db, adapter, { true }, now = { resumeTs + 10L })
                        .process(batchOf(OperationalEvent("t44-ts-boundary", "oi", resumeTs, own = false))),
                )
                assertEquals(3, adapter.repliesFor(chat).size)
            }
        }

    @Test(timeout = 60_000)
    fun `booking cancellation and reschedule confirmations are never cancelled by follow up messages`() =
        runBlocking {
            withTimeout(30_000) {
                // Part A: Booking confirmation + "obrigado" in the same batch -> confirmation sent first.
                val chatBook = chatId(12, 0)
                registerLinkedClient(chatBook, "t44-c6-book", "Cliente Confirmacao")
                listOf("oi", "1", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatBook, "Cliente Confirmacao", "t44-c6-b-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chatBook)?.step)
                val bookRepliesBefore = adapter.repliesFor(chatBook).size
                val tb1 = nextTimestamp()
                val tb2 = tb1 + 1L
                val bookBatch = OperationalBatch(
                    chatBook,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente Confirmacao",
                    listOf(
                        OperationalEvent("t44-c6-book-confirm", "1", tb1, own = false),
                        OperationalEvent("t44-c6-book-thanks", "obrigado", tb2, own = false),
                    ),
                )
                assertEquals(SendResult.Sent, OperationalMessageProcessor(db, adapter, { true }, now = { tb2 }).process(bookBatch))
                val bookAppointment = db.dao().appointments().first().single { it.clientId == "t44-c6-book" && it.status == "CONFIRMED" }
                val bookConfirmRow = requireNotNull(db.dao().outboxMessage("reply:t44-c6-book-confirm"))
                assertEquals("SENT", bookConfirmRow.state)
                assertEquals("confirm:t44-c6-book-confirm|a:${bookAppointment.id}", bookConfirmRow.deduplicationKey)
                val bookThanksRow = requireNotNull(db.dao().outboxMessage("reply:t44-c6-book-thanks"))
                assertEquals("SENT", bookThanksRow.state)
                assertEquals("reply:t44-c6-book-thanks", bookThanksRow.deduplicationKey)
                val bookNewReplies = adapter.repliesFor(chatBook).drop(bookRepliesBefore)
                assertEquals(2, bookNewReplies.size)
                assertTrue("Confirmação deve ser enviada primeiro: $bookNewReplies", bookNewReplies.first().contains("Horário confirmado"))
                assertEquals(1, db.dao().appointments().first().count { it.clientId == "t44-c6-book" && it.status == "CONFIRMED" })

                // Part B: Booking confirmation temporarily Unavailable in Batch 1, then "ok" arrives in Batch 2 within 5 min with event still in batch.
                val chatRetry = chatId(12, 1)
                registerLinkedClient(chatRetry, "t44-c6-retry", "Cliente Retry")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatRetry, "Cliente Retry", "t44-c6-r-$idx", body))
                }
                val slot1000 = optionNumberForLabel(adapter.repliesFor(chatRetry).last(), "10:00")
                assertEquals(SendResult.Sent, sendSingle(chatRetry, "Cliente Retry", "t44-c6-r-slot", slot1000))
                assertEquals("REVIEW", db.dao().conversation(chatRetry)?.step)
                val retryRepliesBefore = adapter.repliesFor(chatRetry).size
                val tr1 = nextTimestamp()
                val unavailableAdapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação indisponível")
                }
                val firstConfirmAttempt = OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { tr1 }).process(
                    singleBatch(chatRetry, "Cliente Retry", "t44-c6-retry-confirm", "1", tr1),
                )
                assertTrue(firstConfirmAttempt is SendResult.Unavailable)
                val retryBooking = db.dao().appointments().first().single { it.clientId == "t44-c6-retry" && it.status == "CONFIRMED" }
                val pendingRetryRow = requireNotNull(db.dao().outboxMessage("reply:t44-c6-retry-confirm"))
                assertEquals("PENDING", pendingRetryRow.state)
                assertEquals("confirm:t44-c6-retry-confirm|a:${retryBooking.id}", pendingRetryRow.deduplicationKey)

                val tr2 = tr1 + 200L
                val followUpBatch = OperationalBatch(
                    chatRetry,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente Retry",
                    listOf(
                        OperationalEvent("t44-c6-retry-confirm", "1", tr1, own = false),
                        OperationalEvent("t44-c6-retry-ok", "ok", tr2, own = false),
                    ),
                )
                assertEquals(SendResult.Sent, OperationalMessageProcessor(db, adapter, { true }, now = { tr2 }).process(followUpBatch))
                assertEquals("SENT", db.dao().outboxMessage("reply:t44-c6-retry-confirm")?.state)
                val retryNewReplies = adapter.repliesFor(chatRetry).drop(retryRepliesBefore)
                assertEquals(2, retryNewReplies.size)
                assertTrue("Confirmação pendente deve sobreviver e sair primeiro: $retryNewReplies", retryNewReplies.first().contains("Horário confirmado"))

                // Part C: Cancellation confirmation + "ok" in the same batch -> confirmation sent first.
                val chatCancel = chatId(12, 2)
                registerLinkedClient(chatCancel, "t44-c6-cancel", "Cliente Cancelar")
                val cancelStart = epochMs(wednesday, "11:00")
                assertTrue(
                    BookingStore(db).reserve(
                        AppointmentEntity("t44-c6-cancel-bk", "t44-c6-cancel", "barber", "cut", cancelStart, cancelStart + 30 * 60_000L, "CONFIRMED"),
                    ),
                )
                listOf("oi", "2", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatCancel, "Cliente Cancelar", "t44-c6-c-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chatCancel)?.step)
                val cancelRepliesBefore = adapter.repliesFor(chatCancel).size
                val tc1 = nextTimestamp()
                val tc2 = tc1 + 1L
                val cancelBatch = OperationalBatch(
                    chatCancel,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente Cancelar",
                    listOf(
                        OperationalEvent("t44-c6-cancel-confirm", "1", tc1, own = false),
                        OperationalEvent("t44-c6-cancel-ok", "ok", tc2, own = false),
                    ),
                )
                assertEquals(SendResult.Sent, OperationalMessageProcessor(db, adapter, { true }, now = { tc2 }).process(cancelBatch))
                assertEquals("CANCELLED", db.dao().appointment("t44-c6-cancel-bk")?.status)
                val cancelConfirmRow = requireNotNull(db.dao().outboxMessage("reply:t44-c6-cancel-confirm"))
                assertEquals("SENT", cancelConfirmRow.state)
                assertEquals("confirm:t44-c6-cancel-confirm|a:t44-c6-cancel-bk", cancelConfirmRow.deduplicationKey)
                val cancelNewReplies = adapter.repliesFor(chatCancel).drop(cancelRepliesBefore)
                assertEquals(2, cancelNewReplies.size)
                assertTrue("Confirmação de cancelamento deve sair primeiro: $cancelNewReplies", cancelNewReplies.first().contains("cancelado", ignoreCase = true))

                // Part D: Reschedule confirmation + "valeu" in the same batch -> confirmation sent first.
                val chatResched = chatId(12, 3)
                registerLinkedClient(chatResched, "t44-c6-resched", "Cliente Remarcar")
                val oldStart = epochMs(wednesday, "11:30")
                assertTrue(
                    BookingStore(db).reserve(
                        AppointmentEntity("t44-c6-resched-bk", "t44-c6-resched", "barber", "cut", oldStart, oldStart + 30 * 60_000L, "CONFIRMED"),
                    ),
                )
                listOf("oi", "2", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatResched, "Cliente Remarcar", "t44-c6-rs-$idx", body))
                }
                val slot1200 = optionNumberForLabel(adapter.repliesFor(chatResched).last(), "12:00")
                assertEquals(SendResult.Sent, sendSingle(chatResched, "Cliente Remarcar", "t44-c6-rs-slot", slot1200))
                assertEquals("REVIEW", db.dao().conversation(chatResched)?.step)
                val reschedRepliesBefore = adapter.repliesFor(chatResched).size
                val trs1 = nextTimestamp()
                val trs2 = trs1 + 1L
                val reschedBatch = OperationalBatch(
                    chatResched,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente Remarcar",
                    listOf(
                        OperationalEvent("t44-c6-resched-confirm", "1", trs1, own = false),
                        OperationalEvent("t44-c6-resched-valeu", "valeu", trs2, own = false),
                    ),
                )
                assertEquals(SendResult.Sent, OperationalMessageProcessor(db, adapter, { true }, now = { trs2 }).process(reschedBatch))
                assertEquals(epochMs(wednesday, "12:00"), db.dao().appointment("t44-c6-resched-bk")?.startsAtEpochMs)
                val reschedConfirmRow = requireNotNull(db.dao().outboxMessage("reply:t44-c6-resched-confirm"))
                assertEquals("SENT", reschedConfirmRow.state)
                assertEquals("confirm:t44-c6-resched-confirm|a:t44-c6-resched-bk", reschedConfirmRow.deduplicationKey)
                val reschedNewReplies = adapter.repliesFor(chatResched).drop(reschedRepliesBefore)
                assertEquals(2, reschedNewReplies.size)
                assertTrue("Confirmação de remarcação deve sair primeiro: $reschedNewReplies", reschedNewReplies.first().contains("reagendado", ignoreCase = true))

                // Part E: On a real phone where WhatsApp dismisses/updates the notification right after confirmation is sent,
                // the secondary follow-up message gets cancelled cleanly without retries or device failure count.
                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                }
                val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
                val chatClose = chatId(12, 4)
                registerLinkedClient(chatClose, "t44-c6-close", "Cliente Notificacao")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatClose, "Cliente Notificacao", "t44-c6-cl-$idx", body))
                }
                val slot1300 = optionNumberForLabel(adapter.repliesFor(chatClose).last(), "13:00")
                assertEquals(SendResult.Sent, sendSingle(chatClose, "Cliente Notificacao", "t44-c6-cl-slot", slot1300))
                assertEquals("REVIEW", db.dao().conversation(chatClose)?.step)
                val calls = AtomicInteger(0)
                val singleShotAdapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String): SendResult =
                        if (calls.incrementAndGet() == 1) {
                            adapter.record(conversationId, body)
                            SendResult.Sent
                        } else {
                            SendResult.Unavailable("Notificação atualizada")
                        }
                }
                val tcl1 = nextTimestamp()
                val tcl2 = tcl1 + 1L
                val closeBatch = OperationalBatch(
                    chatClose,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente Notificacao",
                    listOf(
                        OperationalEvent("t44-c6-close-confirm", "1", tcl1, own = false),
                        OperationalEvent("t44-c6-close-extra", "2", tcl2, own = false),
                    ),
                )
                val closeResult = OperationalMessageProcessor(
                    db = db,
                    adapter = singleShotAdapter,
                    enabled = { !settings.paused },
                    now = { tcl2 },
                    settings = settings,
                ).process(closeBatch)
                if (closeResult != null) settings.recordOperationalResult(closeResult)
                assertEquals(SendResult.Sent, closeResult)
                val closeBooking = db.dao().appointments().first().single { it.clientId == "t44-c6-close" && it.status == "CONFIRMED" }
                val closeConfirmRow = requireNotNull(db.dao().outboxMessage("reply:t44-c6-close-confirm"))
                assertEquals("SENT", closeConfirmRow.state)
                assertEquals("confirm:t44-c6-close-confirm|a:${closeBooking.id}", closeConfirmRow.deduplicationKey)
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:t44-c6-close-extra")?.state)
                assertTrue(adapter.repliesFor(chatClose).any { it.contains("Horário confirmado") })
                assertEquals(0, prefs.getInt("op_failures", 0))
                assertFalse(settings.paused)
            }
        }

    @Test(timeout = 60_000)
    fun `pending confirmation outside current batch or older than five minutes is cancelled and never sent after barber cancels`() =
        runBlocking {
            withTimeout(30_000) {
                val unavailableAdapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação sumiu")
                }

                // Part A (B1): Confirmation stayed PENDING, barber cancelled booking, days later a new batch with only "oi" arrives.
                val chatLater = chatId(13, 0)
                registerLinkedClient(chatLater, "t45-b1-client-a", "Cliente B1 A")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatLater, "Cliente B1 A", "t45-b1-a-$idx", body))
                }
                val slot1000 = optionNumberForLabel(adapter.repliesFor(chatLater).last(), "10:00")
                assertEquals(SendResult.Sent, sendSingle(chatLater, "Cliente B1 A", "t45-b1-a-slot", slot1000))
                assertEquals("REVIEW", db.dao().conversation(chatLater)?.step)

                val t1 = nextTimestamp()
                val failedAttempt = OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { t1 }).process(
                    singleBatch(chatLater, "Cliente B1 A", "t45-b1-a-confirm", "1", t1),
                )
                assertTrue(failedAttempt is SendResult.Unavailable)
                val bookingA = db.dao().appointments().first().single { it.clientId == "t45-b1-client-a" }
                val pendingConfirm = requireNotNull(db.dao().outboxMessage("reply:t45-b1-a-confirm"))
                assertEquals("PENDING", pendingConfirm.state)
                assertEquals("confirm:t45-b1-a-confirm|a:${bookingA.id}", pendingConfirm.deduplicationKey)

                assertTrue(BookingStore(db).cancel(bookingA.id))
                assertEquals("CANCELLED", db.dao().appointment(bookingA.id)?.status)

                val repliesBeforeHi = adapter.repliesFor(chatLater).size
                val tDaysLater = t1 + 2 * 86_400_000L
                val laterResult = OperationalMessageProcessor(db, adapter, { true }, now = { tDaysLater }).process(
                    singleBatch(chatLater, "Cliente B1 A", "t45-b1-a-hi", "oi", tDaysLater),
                )
                assertEquals(SendResult.Sent, laterResult)
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:t45-b1-a-confirm")?.state)
                assertEquals("SENT", db.dao().outboxMessage("reply:t45-b1-a-hi")?.state)
                assertTrue(db.dao().pendingConfirmations(chatLater).isEmpty())
                val sentAfterCancel = adapter.repliesFor(chatLater).drop(repliesBeforeHi)
                assertEquals("Apenas a resposta ao 'oi' deve ser enviada: $sentAfterCancel", 1, sentAfterCancel.size)
                assertFalse("Confirmação antiga nunca pode ser enviada: $sentAfterCancel", sentAfterCancel.single().contains("Horário confirmado"))
                assertTrue("Cliente deve receber o menu normal: $sentAfterCancel", sentAfterCancel.single().contains("1️⃣ *Agendar horário*"))

                // Part B (B1): Even if the old confirmation event is still present in the notification payload, after > 5 min it is cut out and cancelled.
                val chatStale = chatId(13, 1)
                registerLinkedClient(chatStale, "t45-b1-client-b", "Cliente B1 B")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatStale, "Cliente B1 B", "t45-b1-b-$idx", body))
                }
                val slot1030 = optionNumberForLabel(adapter.repliesFor(chatStale).last(), "10:30")
                assertEquals(SendResult.Sent, sendSingle(chatStale, "Cliente B1 B", "t45-b1-b-slot", slot1030))
                assertEquals("REVIEW", db.dao().conversation(chatStale)?.step)

                val t3 = nextTimestamp()
                assertTrue(
                    OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { t3 }).process(
                        singleBatch(chatStale, "Cliente B1 B", "t45-b1-b-confirm", "1", t3),
                    ) is SendResult.Unavailable,
                )
                assertEquals("PENDING", db.dao().outboxMessage("reply:t45-b1-b-confirm")?.state)

                val bookingB = db.dao().appointments().first().single { it.clientId == "t45-b1-client-b" }
                assertTrue(BookingStore(db).cancel(bookingB.id))

                val repliesBeforeStale = adapter.repliesFor(chatStale).size
                val tAfter5Min = t3 + 300_001L
                val staleBatch = OperationalBatch(
                    chatStale,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente B1 B",
                    listOf(
                        OperationalEvent("t45-b1-b-confirm", "1", t3, own = false),
                        OperationalEvent("t45-b1-b-hi", "oi", tAfter5Min, own = false),
                    ),
                )
                assertEquals(SendResult.Sent, OperationalMessageProcessor(db, adapter, { true }, now = { tAfter5Min }).process(staleBatch))
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:t45-b1-b-confirm")?.state)
                assertEquals("SENT", db.dao().outboxMessage("reply:t45-b1-b-hi")?.state)
                assertTrue(db.dao().pendingConfirmations(chatStale).isEmpty())
                val staleReplies = adapter.repliesFor(chatStale).drop(repliesBeforeStale)
                assertEquals("Confirmação fora da janela de 5 min não pode sair: $staleReplies", 1, staleReplies.size)
                assertFalse("Confirmação expirada nunca pode ser enviada: $staleReplies", staleReplies.single().contains("Horário confirmado"))
            }
        }

    @Test(timeout = 60_000)
    fun `operator relink and resume cancel pending confirmation outbox`() =
        runBlocking {
            withTimeout(30_000) {
                val unavailableAdapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação indisponível")
                }

                // Part A: resume cancels pending confirmation.
                val chatResume = chatId(14, 0)
                registerLinkedClient(chatResume, "t45-resume-client", "Cliente Resume")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatResume, "Cliente Resume", "t45-res-$idx", body))
                }
                val slot1000 = optionNumberForLabel(adapter.repliesFor(chatResume).last(), "10:00")
                assertEquals(SendResult.Sent, sendSingle(chatResume, "Cliente Resume", "t45-res-slot", slot1000))
                val tResumeConfirm = nextTimestamp()
                assertTrue(
                    OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { tResumeConfirm }).process(
                        singleBatch(chatResume, "Cliente Resume", "t45-res-confirm", "1", tResumeConfirm),
                    ) is SendResult.Unavailable,
                )
                assertEquals("PENDING", db.dao().outboxMessage("reply:t45-res-confirm")?.state)
                assertEquals(1, db.dao().pendingConfirmations(chatResume).size)

                val resumeAt = tResumeConfirm + 1_000L
                assertTrue(bindings.resume(chatResume, resumeAt))
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:t45-res-confirm")?.state)
                assertTrue(db.dao().pendingConfirmations(chatResume).isEmpty())

                val repliesBeforePostResume = adapter.repliesFor(chatResume).size
                val tPostResume = resumeAt + 1_000L
                assertEquals(
                    SendResult.Sent,
                    OperationalMessageProcessor(db, adapter, { true }, now = { tPostResume }).process(
                        singleBatch(chatResume, "Cliente Resume", "t45-res-hi", "oi", tPostResume),
                    ),
                )
                val postResumeReplies = adapter.repliesFor(chatResume).drop(repliesBeforePostResume)
                assertEquals(1, postResumeReplies.size)
                assertFalse(postResumeReplies.single().contains("Horário confirmado"))

                // Part B: relink cancels pending confirmation and isolates new client.
                val chatRelink = chatId(14, 1)
                registerLinkedClient(chatRelink, "t45-relink-client-a", "Cliente Antigo")
                db.dao().saveClient(ClientEntity("t45-relink-client-b", "Cliente Novo", ""))
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chatRelink, "Cliente Antigo", "t45-rel-$idx", body))
                }
                val slot1030 = optionNumberForLabel(adapter.repliesFor(chatRelink).last(), "10:30")
                assertEquals(SendResult.Sent, sendSingle(chatRelink, "Cliente Antigo", "t45-rel-slot", slot1030))
                val tRelinkConfirm = nextTimestamp()
                assertTrue(
                    OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { tRelinkConfirm }).process(
                        singleBatch(chatRelink, "Cliente Antigo", "t45-rel-confirm", "1", tRelinkConfirm),
                    ) is SendResult.Unavailable,
                )
                assertEquals("PENDING", db.dao().outboxMessage("reply:t45-rel-confirm")?.state)
                assertEquals(1, db.dao().pendingConfirmations(chatRelink).size)

                val relinkAt = tRelinkConfirm + 1_000L
                assertTrue(bindings.relink(chatRelink, "t45-relink-client-b", relinkAt))
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:t45-rel-confirm")?.state)
                assertTrue(db.dao().pendingConfirmations(chatRelink).isEmpty())

                val repliesBeforePostRelink = adapter.repliesFor(chatRelink).size
                val tPostRelink = relinkAt + 1_000L
                assertEquals(
                    SendResult.Sent,
                    OperationalMessageProcessor(db, adapter, { true }, now = { tPostRelink }).process(
                        singleBatch(chatRelink, "Cliente Novo", "t45-rel-hi", "oi", tPostRelink),
                    ),
                )
                val postRelinkReplies = adapter.repliesFor(chatRelink).drop(repliesBeforePostRelink)
                assertEquals(1, postRelinkReplies.size)
                assertFalse(postRelinkReplies.single().contains("Horário confirmado"))
                assertTrue(postRelinkReplies.single().contains("1️⃣ *Agendar horário*"))
            }
        }

    @Test(timeout = 60_000)
    fun `no static state leaks between independent databases reusing same conversation id and event e1`() =
        runBlocking {
            withTimeout(30_000) {
                val sharedChat = chatId(15, 0)
                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                }
                val unavailableAdapter = object : MessagingAdapter {
                    override suspend fun send(conversationId: String, body: String) = SendResult.Unavailable("Notificação indisponível")
                }

                // Database 1 leaves a pending confirmation with eventKey = "e1" for sharedChat.
                registerLinkedClient(sharedChat, "t45-iso-c1", "Cliente Isolado 1")
                listOf("oi", "1", "1", "1", "1").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(sharedChat, "Cliente Isolado 1", "t45-iso-prep-$idx", body))
                }
                val slot1000 = optionNumberForLabel(adapter.repliesFor(sharedChat).last(), "10:00")
                assertEquals(SendResult.Sent, sendSingle(sharedChat, "Cliente Isolado 1", "t45-iso-slot", slot1000))
                val t1 = nextTimestamp()
                assertTrue(
                    OperationalMessageProcessor(db, unavailableAdapter, { true }, now = { t1 }, settings = settings).process(
                        singleBatch(sharedChat, "Cliente Isolado 1", "e1", "1", t1),
                    ) is SendResult.Unavailable,
                )
                val isoBooking = db.dao().appointments().first().single { it.clientId == "t45-iso-c1" }
                assertEquals("PENDING", db.dao().outboxMessage("reply:e1")?.state)
                assertEquals("confirm:e1|a:${isoBooking.id}", db.dao().outboxMessage("reply:e1")?.deduplicationKey)

                // Database 2 reuses the exact same conversationId and eventKey = "e1" (without clearing settings or process state).
                val db2 = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
                try {
                    val bindings2 = ConversationBindings(db2)
                    val adapter2 = RecordingMessagingAdapter()
                    db2.dao().saveSettings(BotSettingsEntity(paused = true))
                    db2.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
                    db2.dao().saveProfessional(ProfessionalEntity("barber", "João"))
                    db2.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
                    db2.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
                    db2.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
                    db2.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
                    db2.dao().saveClient(ClientEntity("t45-iso-c2", "Cliente Isolado 2", ""))
                    bindings2.observe(sharedChat, "Cliente Isolado 2", baseClock)
                    assertTrue(bindings2.link(sharedChat, "t45-iso-c2"))
                    assertTrue(bindings2.resume(sharedChat, 0))

                    val t2a = t1 + 1_000L
                    val t2b = t2a + 1L
                    val batch2 = OperationalBatch(
                        sharedChat,
                        OperationalIdentitySource.SHORTCUT,
                        "Cliente Isolado 2",
                        listOf(
                            OperationalEvent("e1", "oi", t2a, own = false),
                            OperationalEvent("e2", "1", t2b, own = false),
                        ),
                    )
                    assertEquals(
                        SendResult.Sent,
                        OperationalMessageProcessor(db2, adapter2, { true }, now = { t2b }, settings = settings).process(batch2),
                    )
                    // "e1" in db2 is a normal greeting superseded by "e2"; no leaked state may treat "reply:e1" as protected.
                    assertEquals("CANCELLED", db2.dao().outboxMessage("reply:e1")?.state)
                    assertEquals("reply:e1", db2.dao().outboxMessage("reply:e1")?.deduplicationKey)
                    assertEquals("SENT", db2.dao().outboxMessage("reply:e2")?.state)
                    assertEquals(1, adapter2.repliesFor(sharedChat).size)
                    assertTrue(db2.dao().pendingConfirmations(sharedChat).isEmpty())
                } finally {
                    db2.close()
                }
            }
        }

    @Test(timeout = 60_000)
    fun `repeated test with identical conversation id and event e1 stays isolated`() =
        runBlocking {
            withTimeout(30_000) {
                val sharedChat = chatId(15, 0)
                registerLinkedClient(sharedChat, "t45-iso-repeat", "Cliente Repetido")
                val t1 = nextTimestamp()
                val t2 = t1 + 1L
                val batch = OperationalBatch(
                    sharedChat,
                    OperationalIdentitySource.SHORTCUT,
                    "Cliente Repetido",
                    listOf(
                        OperationalEvent("e1", "oi", t1, own = false),
                        OperationalEvent("e2", "1", t2, own = false),
                    ),
                )
                assertEquals(SendResult.Sent, OperationalMessageProcessor(db, adapter, { true }, now = { t2 }).process(batch))
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:e1")?.state)
                assertEquals("SENT", db.dao().outboxMessage("reply:e2")?.state)
                assertEquals(1, adapter.repliesFor(sharedChat).size)
            }
        }

    @Test(timeout = 60_000)
    fun `active data maintenance during reply pacing blocks confirmation send without diagnostic and clears outbox`() =
        runBlocking {
            withTimeout(30_000) {
                // Parte 1: manutenção inicia E conclui durante beforeSend() (bloqueio por maintenanceEpoch).
                val settings = MessagingSettings(context).apply {
                    clearLocalData()
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                    diagnostic("Nenhum evento")
                }
                val chat1 = chatId(17, 0)
                registerLinkedClient(chat1, "r1-client-epoch", "Cliente Manutencao Epoch")
                listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chat1, "Cliente Manutencao Epoch", "r1e-prep-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chat1)?.step)

                val fake1 = FakeMessagingAdapter()
                val enteredPacing1 = CompletableDeferred<Unit>()
                val finishPacing1 = CompletableDeferred<Unit>()
                val confirmTs1 = nextTimestamp()
                val confirmBatch1 = singleBatch(chat1, "Cliente Manutencao Epoch", "r1e-confirm", "1", confirmTs1)
                val epochBefore1 = DataMaintenanceLock.currentMaintenanceEpoch

                val processorJob1 = async(Dispatchers.IO) {
                    OperationalMessageProcessor(
                        db = db,
                        adapter = fake1,
                        enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
                        now = { confirmTs1 },
                        settings = settings,
                        replyPacing = ReplyPacing {
                            enteredPacing1.complete(Unit)
                            finishPacing1.await()
                        },
                    ).process(confirmBatch1)
                }

                try {
                    enteredPacing1.await()
                    // processingMutex está livre durante beforeSend(): erase() conclui imediatamente antes do fim do pacing.
                    LocalDataTransfer(db).erase()
                    assertTrue(
                        "Manutenção concluída precisa incrementar maintenanceEpoch",
                        DataMaintenanceLock.currentMaintenanceEpoch > epochBefore1,
                    )
                    assertFalse(DataMaintenanceLock.isMaintenanceActive)
                } finally {
                    finishPacing1.complete(Unit)
                }

                val result1 = processorJob1.await()
                assertNull("Mudança de maintenanceEpoch durante o pacing deve abortar sem enviar", result1)
                assertTrue("Fake adapter não pode receber envio após erase concluído: ${fake1.sent}", fake1.sent.isEmpty())
                assertEquals("Nenhum evento", settings.lastDiagnostic)
                assertTrue("Outbox deve permanecer vazio após erase", db.dao().outboxMessages().isEmpty())
                assertTrue("Agendamentos devem permanecer vazios após erase", db.dao().appointments().first().isEmpty())
                assertFalse(DataMaintenanceLock.isMaintenanceActive)

                // Parte 2: manutenção ainda ativa ao fim de beforeSend() (beforeTransactionCommit mantém a trava).
                settings.apply {
                    operationalEnabled = true
                    paused = false
                    setListenerConnected(true)
                    diagnostic("Nenhum evento")
                }
                db.dao().saveSettings(BotSettingsEntity(paused = true))
                db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
                db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
                db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
                db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))

                val chat2 = chatId(17, 1)
                registerLinkedClient(chat2, "r1-client-active", "Cliente Manutencao Ativa")
                listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
                    assertEquals(SendResult.Sent, sendSingle(chat2, "Cliente Manutencao Ativa", "r1a-prep-$idx", body))
                }
                assertEquals("REVIEW", db.dao().conversation(chat2)?.step)

                val fake2 = FakeMessagingAdapter()
                val enteredPacing2 = CompletableDeferred<Unit>()
                val finishPacing2 = CompletableDeferred<Unit>()
                val insideErase2 = CountDownLatch(1)
                val releaseErase2 = CountDownLatch(1)
                val confirmTs2 = nextTimestamp()
                val confirmBatch2 = singleBatch(chat2, "Cliente Manutencao Ativa", "r1a-confirm", "1", confirmTs2)

                val processorJob2 = async(Dispatchers.IO) {
                    OperationalMessageProcessor(
                        db = db,
                        adapter = fake2,
                        enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
                        now = { confirmTs2 },
                        settings = settings,
                        replyPacing = ReplyPacing {
                            enteredPacing2.complete(Unit)
                            finishPacing2.await()
                        },
                    ).process(confirmBatch2)
                }

                var maintenanceJob2: kotlinx.coroutines.Deferred<com.barberflow.app.RestoreCompletion>? = null
                val result2 = try {
                    enteredPacing2.await()
                    maintenanceJob2 = async(Dispatchers.IO) {
                        LocalDataTransfer(db).erase(
                            beforeTransactionCommit = {
                                insideErase2.countDown()
                                check(releaseErase2.await(15, TimeUnit.SECONDS)) { "releaseErase2 timeout" }
                            },
                        )
                    }
                    assertTrue(
                        "Manutenção deve entrar em beforeTransactionCommit enquanto pacing está suspenso",
                        insideErase2.await(10, TimeUnit.SECONDS),
                    )
                    assertTrue(DataMaintenanceLock.isMaintenanceActive)
                    finishPacing2.complete(Unit)
                    // Deve retornar null sem esperar releaseErase2, pois withProcessingIfIdle descarta sob manutenção ativa.
                    withTimeout(10_000) { processorJob2.await() }
                } finally {
                    finishPacing2.complete(Unit)
                    releaseErase2.countDown()
                }
                maintenanceJob2?.await()

                assertNull("Com manutenção ainda ativa ao fim do pacing deve abortar sem enviar", result2)
                assertTrue("Fake adapter não pode receber envio com manutenção ativa: ${fake2.sent}", fake2.sent.isEmpty())
                assertEquals("Nenhum evento", settings.lastDiagnostic)
                assertTrue("Manutenção deve apagar o outbox em seguida", db.dao().outboxMessages().isEmpty())
                assertTrue("Manutenção deve apagar os agendamentos em seguida", db.dao().appointments().first().isEmpty())
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            }
        }
}
