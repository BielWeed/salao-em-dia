package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.RestoreCompletion
import com.barberflow.app.contatos.ContatoCelular
import com.barberflow.app.contatos.ContatosFonte
import com.barberflow.app.contatos.FonteDeContatos
import com.barberflow.app.contatos.LeituraContatos
import com.barberflow.app.contatos.NumeroContato
import com.barberflow.app.contatos.OrigemCliente
import com.barberflow.app.contatos.encodeOrigem
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.DataMaintenanceLock
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.io.ByteArrayInputStream
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/**
 * Testes de regressão do Lote 2 da 0.5.109 (`05109-processing-mutex-pacing`):
 * - `processorMutex` serializa chamadas concorrentes a `OperationalMessageProcessor.process()` mantendo
 *   a hierarquia `processorMutex -> DataMaintenanceLock.processingMutex -> Room withTransaction`;
 * - `DataMaintenanceLock.processingMutex` é liberado durante `fonte.ler()`, `replyPacing.beforeSend()` e
 *   `notificationDismissed()` (ex.: `stillGoneFromTray()`), permitindo que `returnToRobot`, `erase()` e
 *   `restore()` concluam sem bloquear;
 * - `maintenanceEpoch` bloqueia continuação zumbi pós-`erase()`/`restore()` e preserva G5
 *   (`markDatabaseUntouched()` não incrementa a época);
 * - cancelamento durante `beforeSend()` sob manutenção concluída ou ativa não toca no banco/diagnóstico;
 * - `notificationDismissed()` não roda quando não há confirmação elegível no despacho.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ProcessingMutexPacing05109Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val chat = "wa:" + "1".repeat(64)
    private val otherChat = "wa:" + "2".repeat(64)

    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var settings: MessagingSettings
    private lateinit var fake: FakeMessagingAdapter
    private var fonteAnterior: ContatosFonte? = null

    private fun event(id: String, body: String, time: Long = clock, own: Boolean = false) =
        OperationalEvent(id, body, time, own)

    private fun batch(
        vararg events: OperationalEvent,
        conversationId: String = chat,
        label: String = "Cliente",
    ) = OperationalBatch(conversationId, OperationalIdentitySource.SHORTCUT, label, events.toList())

    private suspend fun seedShop() {
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    private suspend fun linkClient(
        conversationId: String = chat,
        clientId: String = "client-1",
        name: String = "Cliente",
    ) {
        db.dao().saveClient(ClientEntity(clientId, name, "", nameConfirmed = true))
        bindings.observe(conversationId, name, clock - 1_000L)
        assertTrue(bindings.link(conversationId, clientId))
        assertTrue(bindings.resume(conversationId, 0L))
    }

    private suspend fun goToReview(prefix: String, conversationId: String = chat): Long {
        var t = clock
        val proc = OperationalMessageProcessor(
            db = db,
            adapter = FakeMessagingAdapter(),
            enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
            now = { t },
            settings = settings,
        )
        listOf("oi", "1", "1", "1", "1", "2").forEachIndexed { idx, body ->
            t += 1_000L
            assertEquals(
                SendResult.Sent,
                proc.process(batch(event("$prefix-prep-$idx", body, t), conversationId = conversationId)),
            )
        }
        assertEquals("REVIEW", db.dao().conversation(conversationId)?.step)
        return t
    }

    private fun processor(
        now: () -> Long,
        adapter: MessagingAdapter = fake,
        replyPacing: ReplyPacing = ReplyPacing.None,
        snapshotCurrent: suspend () -> Boolean = { true },
        notificationDismissed: suspend () -> Boolean = { false },
    ) = OperationalMessageProcessor(
        db = db,
        adapter = adapter,
        enabled = { settings.operationalEnabled && !settings.paused && settings.listenerConnected },
        now = now,
        settings = settings,
        replyPacing = replyPacing,
        snapshotCurrent = snapshotCurrent,
        notificationDismissed = notificationDismissed,
    )

    @Before
    fun setUp() = runBlocking {
        fonteAnterior = FonteDeContatos.atual
        FonteDeContatos.atual = null
        settings = MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
            diagnostic("Nenhum evento")
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        bindings = ConversationBindings(db)
        fake = FakeMessagingAdapter()
        seedShop()
    }

    @After
    fun tearDown() {
        FonteDeContatos.atual = fonteAnterior
        settings.setListenerConnected(false)
        settings.clearLocalData()
        db.close()
    }

    @Test(timeout = 30_000)
    fun `returnToRobot finishes during beforeSend without sending handoff notice`() = runBlocking {
        withTimeout(20_000) {
            linkClient()
            val enteredPacing = CompletableDeferred<Unit>()
            val finishPacing = CompletableDeferred<Unit>()
            var lockFreeDuringPacing = false
            val askAt = clock + 1_000L

            val processorJob = async(Dispatchers.IO) {
                processor(
                    now = { askAt },
                    replyPacing = ReplyPacing {
                        lockFreeDuringPacing = !DataMaintenanceLock.processingMutex.isLocked
                        enteredPacing.complete(Unit)
                        finishPacing.await()
                    },
                ).process(batch(event("handoff-1", "atendente", askAt)))
            }

            try {
                enteredPacing.await()
                assertTrue("processingMutex deve estar livre durante beforeSend()", lockFreeDuringPacing)
                assertEquals("HUMAN", db.dao().conversation(chat)?.step)
                assertEquals(HumanWaiting.CONFIRMATION, db.dao().outboxMessage("reply:handoff-1")?.body)

                val returnJob = async(Dispatchers.IO) {
                    bindings.returnToRobot(chat, requireWaitingForBarber = true, now = askAt + 100L)
                }
                assertEquals(ReturnToRobotResult.RETURNED, withTimeout(5_000) { returnJob.await() })
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:handoff-1")?.state)
                assertNull(db.dao().conversation(chat))
            } finally {
                finishPacing.complete(Unit)
            }

            assertNull(processorJob.await())
            assertTrue(
                "Aviso 'Já avisei a equipe...' não pode sair após returnToRobot: ${fake.sent}",
                fake.sent.isEmpty(),
            )
            assertFalse(requireNotNull(bindings.get(chat)).paused)
            assertNull(db.dao().conversation(chat))
        }
    }

    @Test(timeout = 30_000)
    fun `returnToRobot finishes during fonte ler without holding processingMutex`() = runBlocking {
        withTimeout(20_000) {
            val nome = "Maria Contato"
            val telefone = "(11) 99999-1234"
            val source = requireNotNull(encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = nome)))
            db.dao().saveClient(ClientEntity("c-maria", nome, telefone, source = source, nameConfirmed = true))
            // Conversa criada só pela fala da dona: elegível para reconhecimento e para returnToRobot.
            db.dao().saveMessagingBinding(
                MessagingBindingEntity(
                    conversationId = chat,
                    displayLabel = nome,
                    clientId = null,
                    paused = true,
                    lastSeenAt = clock - 1_000L,
                    automationSince = 0L,
                    lastProcessedAt = 0L,
                    blocked = false,
                    invalidStreak = 0,
                    pausedAt = clock - 1_000L,
                ),
            )
            val enteredRead = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            var lockFreeInRead = false
            var txFreeInRead = false
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos {
                    lockFreeInRead = !DataMaintenanceLock.processingMutex.isLocked
                    txFreeInRead = !db.inTransaction()
                    enteredRead.complete(Unit)
                    finishRead.await()
                    return LeituraContatos.Lidos(
                        listOf(
                            ContatoCelular(
                                contactId = 1L,
                                chave = "lookup-maria",
                                nome = nome,
                                numeros = listOf(NumeroContato(telefone, null, 2, null)),
                            ),
                        ),
                        truncado = false,
                    )
                }
            }

            val processorJob = async(Dispatchers.IO) {
                processor(now = { clock }).process(batch(event("fonte-1", "oi", clock), label = nome))
            }

            try {
                enteredRead.await()
                assertTrue("processingMutex deve estar livre durante fonte.ler()", lockFreeInRead)
                assertTrue("Transação Room não pode ficar aberta durante fonte.ler()", txFreeInRead)

                val returnJob = async(Dispatchers.IO) {
                    bindings.returnToRobot(chat, requireWaitingForBarber = false, now = clock + 10L)
                }
                assertEquals(ReturnToRobotResult.RETURNED, withTimeout(5_000) { returnJob.await() })
            } finally {
                finishRead.complete(Unit)
            }

            assertNull(processorJob.await())
            assertTrue("Evento anterior à nova geração devolvida não pode gerar resposta", fake.sent.isEmpty())
            val binding = requireNotNull(bindings.get(chat))
            assertEquals("c-maria", binding.clientId)
            assertFalse(binding.paused)
            assertEquals(clock + 10L, binding.automationSince)
        }
    }

    @Test(timeout = 30_000)
    fun `returnToRobot finishes during stillGoneFromTray and plain prompt skips notificationDismissed`() = runBlocking {
        withTimeout(20_000) {
            linkClient()
            val reviewAt = goToReview("dism-ret")
            val confirmAt = reviewAt + 1_000L
            var snapshotValid = true
            val enteredDismissed = CompletableDeferred<Unit>()
            val finishDismissed = CompletableDeferred<Unit>()
            var lockFreeInDismissed = false

            val processorJob = async(Dispatchers.IO) {
                processor(
                    now = { confirmAt },
                    replyPacing = ReplyPacing { snapshotValid = false },
                    snapshotCurrent = { snapshotValid },
                    notificationDismissed = {
                        lockFreeInDismissed = !DataMaintenanceLock.processingMutex.isLocked
                        enteredDismissed.complete(Unit)
                        finishDismissed.await()
                        true
                    },
                ).process(batch(event("dism-ret-confirm", "1", confirmAt)))
            }

            try {
                enteredDismissed.await()
                assertTrue("processingMutex deve estar livre durante stillGoneFromTray()", lockFreeInDismissed)

                val returnJob = async(Dispatchers.IO) {
                    bindings.returnToRobot(chat, requireWaitingForBarber = false, now = confirmAt + 100L)
                }
                assertEquals(ReturnToRobotResult.RETURNED, withTimeout(5_000) { returnJob.await() })
                assertEquals("CANCELLED", db.dao().outboxMessage("reply:dism-ret-confirm")?.state)
            } finally {
                finishDismissed.complete(Unit)
            }

            assertNull(processorJob.await())
            assertTrue(fake.sent.isEmpty())
            val binding = requireNotNull(bindings.get(chat))
            assertFalse(binding.paused)
            assertEquals(confirmAt + 100L, binding.automationSince)

            // Sem confirmação elegível no despacho, notificationDismissed() não deve ser chamado (evita sleep de 1 s).
            linkClient(otherChat, "client-plain", "Outro")
            val dismissedCalls = AtomicInteger(0)
            var plainSnapshotValid = true
            val plainAt = confirmAt + 2_000L
            val plainResult = processor(
                now = { plainAt },
                replyPacing = ReplyPacing { plainSnapshotValid = false },
                snapshotCurrent = { plainSnapshotValid },
                notificationDismissed = {
                    dismissedCalls.incrementAndGet()
                    true
                },
            ).process(batch(event("plain-no-dism", "oi", plainAt), conversationId = otherChat, label = "Outro"))
            assertNull(plainResult)
            assertEquals(0, dismissedCalls.get())
            assertTrue(fake.sent.isEmpty())
        }
    }

    @Test(timeout = 30_000)
    fun `zombie batch aborts after completed erase during fonte ler and during notificationDismissed`() = runBlocking {
        withTimeout(20_000) {
            // Parte 1: erase() conclui durante fonte.ler().
            val nome = "Ana Contato"
            val telefone = "(11) 98888-4321"
            val source = requireNotNull(encodeOrigem(OrigemCliente.Contatos(nomeNoWhatsApp = nome)))
            db.dao().saveClient(ClientEntity("c-ana", nome, telefone, source = source, nameConfirmed = true))
            val enteredRead = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            FonteDeContatos.atual = object : ContatosFonte {
                override suspend fun ler(): LeituraContatos {
                    enteredRead.complete(Unit)
                    finishRead.await()
                    return LeituraContatos.Lidos(
                        listOf(
                            ContatoCelular(
                                contactId = 2L,
                                chave = "lookup-ana",
                                nome = nome,
                                numeros = listOf(NumeroContato(telefone, null, 2, null)),
                            ),
                        ),
                        truncado = false,
                    )
                }
            }
            val epochBeforeRead = DataMaintenanceLock.currentMaintenanceEpoch
            val readJob = async(Dispatchers.IO) {
                processor(now = { clock }).process(batch(event("zombie-fonte", "oi", clock), label = nome))
            }
            try {
                enteredRead.await()
                LocalDataTransfer(db).erase()
                assertTrue(DataMaintenanceLock.currentMaintenanceEpoch > epochBeforeRead)
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            } finally {
                finishRead.complete(Unit)
            }
            assertNull(readJob.await())
            assertNull(db.dao().messagingBinding(chat))
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertTrue(fake.sent.isEmpty())
            assertEquals("Nenhum evento", settings.lastDiagnostic)

            // Parte 2: erase() conclui durante notificationDismissed().
            FonteDeContatos.atual = null
            seedShop()
            linkClient()
            val reviewAt = goToReview("zombie-dism")
            val confirmAt = reviewAt + 1_000L
            settings.diagnostic("Nenhum evento")
            var snapshotValid = true
            val enteredDismissed = CompletableDeferred<Unit>()
            val finishDismissed = CompletableDeferred<Unit>()
            val epochBeforeDism = DataMaintenanceLock.currentMaintenanceEpoch

            val dismJob = async(Dispatchers.IO) {
                processor(
                    now = { confirmAt },
                    replyPacing = ReplyPacing { snapshotValid = false },
                    snapshotCurrent = { snapshotValid },
                    notificationDismissed = {
                        enteredDismissed.complete(Unit)
                        finishDismissed.await()
                        true
                    },
                ).process(batch(event("zombie-dism-confirm", "1", confirmAt)))
            }
            try {
                enteredDismissed.await()
                LocalDataTransfer(db).erase()
                assertTrue(DataMaintenanceLock.currentMaintenanceEpoch > epochBeforeDism)
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            } finally {
                finishDismissed.complete(Unit)
            }
            assertNull(dismJob.await())
            assertTrue(fake.sent.isEmpty())
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals("Nenhum evento", settings.lastDiagnostic)
        }
    }

    @Test(timeout = 30_000)
    fun `zombie batch aborts after completed restore during beforeSend`() = runBlocking {
        withTimeout(20_000) {
            linkClient()
            val reviewAt = goToReview("zombie-restore")
            val backupBytes = LocalDataTransfer(db, context = context).exportJson().toByteArray(Charsets.UTF_8)
            val confirmAt = reviewAt + 1_000L
            settings.diagnostic("Nenhum evento")

            val enteredPacing = CompletableDeferred<Unit>()
            val finishPacing = CompletableDeferred<Unit>()
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch

            val processorJob = async(Dispatchers.IO) {
                processor(
                    now = { confirmAt },
                    replyPacing = ReplyPacing {
                        enteredPacing.complete(Unit)
                        finishPacing.await()
                    },
                ).process(batch(event("zombie-restore-confirm", "1", confirmAt)))
            }

            try {
                enteredPacing.await()
                assertEquals(1, db.dao().appointments().first().size)
                val transfer = LocalDataTransfer(db, context = context)
                val validated = transfer.validateBackupStream(ByteArrayInputStream(backupBytes))
                assertEquals(RestoreCompletion.COMPLETE, transfer.restoreValidated(validated))
                assertTrue(
                    "restoreValidated concluído precisa incrementar maintenanceEpoch",
                    DataMaintenanceLock.currentMaintenanceEpoch > epochBefore,
                )
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            } finally {
                finishPacing.complete(Unit)
            }

            assertNull(processorJob.await())
            assertTrue(fake.sent.isEmpty())
            assertTrue(db.dao().appointments().first().isEmpty())
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertEquals("Nenhum evento", settings.lastDiagnostic)
        }
    }

    @Test(timeout = 30_000)
    fun `G5 markDatabaseUntouched preserves maintenanceEpoch and rejects reentrant process under processingMutex`() = runBlocking {
        withTimeout(20_000) {
            linkClient()
            val reviewAt = goToReview("g5-untouched")
            val confirmAt = reviewAt + 1_000L
            val enteredPacing = CompletableDeferred<Unit>()
            val finishPacing = CompletableDeferred<Unit>()
            val epochBefore = DataMaintenanceLock.currentMaintenanceEpoch

            val processorJob = async(Dispatchers.IO) {
                processor(
                    now = { confirmAt },
                    replyPacing = ReplyPacing {
                        enteredPacing.complete(Unit)
                        finishPacing.await()
                    },
                ).process(batch(event("g5-confirm", "1", confirmAt)))
            }

            try {
                enteredPacing.await()
                DataMaintenanceLock.withMaintenance {
                    DataMaintenanceLock.markDatabaseUntouched()
                }
                assertEquals(
                    "markDatabaseUntouched() não pode incrementar maintenanceEpoch",
                    epochBefore,
                    DataMaintenanceLock.currentMaintenanceEpoch,
                )
                assertFalse(DataMaintenanceLock.isMaintenanceActive)
            } finally {
                finishPacing.complete(Unit)
            }

            assertEquals(SendResult.Sent, processorJob.await())
            assertEquals(1, fake.sent.size)
            assertEquals(1, db.dao().appointments().first().size)

            // Guarda de hierarquia de travas: process() dentro de withProcessingIfIdle falha rápido.
            assertFalse(DataMaintenanceLock.isHoldingProcessingLock(coroutineContext))
            val thrown = DataMaintenanceLock.withProcessingIfIdle {
                assertTrue(DataMaintenanceLock.isHoldingProcessingLock(currentCoroutineContext()))
                runCatching {
                    processor(now = { confirmAt + 1_000L })
                        .process(batch(event("reentrant-fail", "oi", confirmAt + 1_000L)))
                }.exceptionOrNull()
            }
            assertTrue(
                "process() sob processingMutex deve lançar IllegalStateException; veio: $thrown",
                thrown is IllegalStateException,
            )
        }
    }

    @Test(timeout = 30_000)
    fun `cancellation during beforeSend under completed and active maintenance skips DB cleanup and warnings`() = runBlocking {
        withTimeout(20_000) {
            // Parte 1: manutenção concluída antes do cancelamento durante beforeSend().
            linkClient()
            val reviewAt1 = goToReview("cancel-done")
            val confirmAt1 = reviewAt1 + 1_000L
            settings.diagnostic("Nenhum evento")
            val enteredPacing1 = CompletableDeferred<Unit>()
            val finishPacing1 = CompletableDeferred<Unit>()
            val epochBefore1 = DataMaintenanceLock.currentMaintenanceEpoch

            val job1 = async(Dispatchers.IO) {
                processor(
                    now = { confirmAt1 },
                    replyPacing = ReplyPacing {
                        enteredPacing1.complete(Unit)
                        finishPacing1.await()
                    },
                ).process(batch(event("cancel-done-confirm", "1", confirmAt1)))
            }
            enteredPacing1.await()
            LocalDataTransfer(db).erase()
            assertTrue(DataMaintenanceLock.currentMaintenanceEpoch > epochBefore1)
            job1.cancel()
            val err1 = runCatching { job1.await() }.exceptionOrNull()
            assertTrue("Cancelamento precisa propagar CancellationException; veio: $err1", err1 is CancellationException)
            assertTrue(fake.sent.isEmpty())
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)

            // Parte 2: manutenção ainda ativa no momento do cancelamento (não pode travar esperando releaseErase).
            seedShop()
            linkClient(otherChat, "client-active", "Outro")
            val reviewAt2 = goToReview("cancel-active", conversationId = otherChat)
            val confirmAt2 = reviewAt2 + 1_000L
            settings.diagnostic("Nenhum evento")
            val enteredPacing2 = CompletableDeferred<Unit>()
            val finishPacing2 = CompletableDeferred<Unit>()
            val insideErase = CountDownLatch(1)
            val releaseErase = CountDownLatch(1)

            val job2 = async(Dispatchers.IO) {
                processor(
                    now = { confirmAt2 },
                    replyPacing = ReplyPacing {
                        enteredPacing2.complete(Unit)
                        finishPacing2.await()
                    },
                ).process(batch(event("cancel-active-confirm", "1", confirmAt2), conversationId = otherChat, label = "Outro"))
            }
            var eraseJob: Deferred<RestoreCompletion>? = null
            try {
                enteredPacing2.await()
                eraseJob = async(Dispatchers.IO) {
                    LocalDataTransfer(db).erase(
                        beforeTransactionCommit = {
                            insideErase.countDown()
                            check(releaseErase.await(15, TimeUnit.SECONDS)) { "releaseErase timeout" }
                        },
                    )
                }
                assertTrue(insideErase.await(10, TimeUnit.SECONDS))
                assertTrue(DataMaintenanceLock.isMaintenanceActive)
                job2.cancel()
                withTimeout(5_000) { job2.join() }
                assertTrue(job2.isCancelled)
            } finally {
                finishPacing2.complete(Unit)
                releaseErase.countDown()
            }
            eraseJob?.await()
            assertTrue(fake.sent.isEmpty())
            assertTrue(db.dao().outboxMessages().isEmpty())
            assertTrue(settings.dismissedConfirmationWarnings.isEmpty())
            assertEquals("Nenhum evento", settings.lastDiagnostic)
            assertFalse(DataMaintenanceLock.isMaintenanceActive)
        }
    }

    @Test(timeout = 30_000)
    fun `two concurrent process calls are serialized by processorMutex even while processingMutex is free`() = runBlocking {
        withTimeout(20_000) {
            linkClient(chat, "client-a", "Cliente A")
            linkClient(otherChat, "client-b", "Cliente B")
            val enteredPacing1 = CompletableDeferred<Unit>()
            val finishPacing1 = CompletableDeferred<Unit>()
            val activePacing = AtomicInteger(0)
            val maxActivePacing = AtomicInteger(0)
            val job2EnteredPacing = AtomicBoolean(false)
            val job2SawJob1StillHolding = AtomicBoolean(false)

            val job1 = async(Dispatchers.IO) {
                processor(
                    now = { clock + 1_000L },
                    replyPacing = ReplyPacing {
                        val active = activePacing.incrementAndGet()
                        maxActivePacing.accumulateAndGet(active, ::maxOf)
                        try {
                            enteredPacing1.complete(Unit)
                            finishPacing1.await()
                        } finally {
                            activePacing.decrementAndGet()
                        }
                    },
                ).process(batch(event("ser-a", "oi", clock + 1_000L), conversationId = chat, label = "Cliente A"))
            }

            var job2: Deferred<SendResult?>? = null
            try {
                enteredPacing1.await()
                assertFalse(
                    "job1 deve soltar processingMutex durante beforeSend() enquanto segura processorMutex",
                    DataMaintenanceLock.processingMutex.isLocked,
                )
                job2 = async(Dispatchers.IO) {
                    processor(
                        now = { clock + 1_100L },
                        replyPacing = ReplyPacing {
                            val active = activePacing.incrementAndGet()
                            maxActivePacing.accumulateAndGet(active, ::maxOf)
                            job2EnteredPacing.set(true)
                            if (!finishPacing1.isCompleted) {
                                job2SawJob1StillHolding.set(true)
                            }
                            try {
                                // Segue direto para o envio.
                            } finally {
                                activePacing.decrementAndGet()
                            }
                        },
                    ).process(batch(event("ser-b", "oi", clock + 1_100L), conversationId = otherChat, label = "Cliente B"))
                }

                delay(150L)
                assertFalse("job2 não pode entrar em beforeSend() enquanto job1 segura processorMutex", job2EnteredPacing.get())
                assertFalse("job2 não pode concluir antes de job1 soltar processorMutex", job2.isCompleted)
                assertTrue(fake.sent.isEmpty())
            } finally {
                finishPacing1.complete(Unit)
            }

            assertEquals(SendResult.Sent, job1.await())
            val result2 = job2?.await() ?: run {
                fail("job2 não foi iniciada")
                null
            }
            assertEquals(SendResult.Sent, result2)
            assertTrue(job2EnteredPacing.get())
            assertFalse("job2 só pode rodar depois de job1 sair de beforeSend()", job2SawJob1StillHolding.get())
            assertEquals(1, maxActivePacing.get())
            assertEquals(2, fake.sent.size)
        }
    }
}
