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
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.HumanWaiting
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * O pedido do barbeiro pelo caminho de envio INTEIRO, sem montar contexto a mao (decisao do dono, 18/12/2026):
 * "atendente" do cliente -> `OperationalMessageProcessor` -> `OutboxDispatcher` (que poe `OutboxSend` no contexto da corrotina)
 * -> `OperationalAndroidAdapter` -> `deliverOperationalReply` -> `ConversationBindings.deliverIfCurrent` (que le `OutboxSend`
 * DENTRO de `db.withTransaction`) -> acao de resposta REAL da notificacao do WhatsApp (PendingIntent + RemoteInput).
 *
 * `BarberWaitingRepliesTest` passa por uma porta `gated` que ja chama `deliverOperationalReply`; ela nao prova que o
 * elemento de contexto sobrevive ate a camada final nem que a mensagem sai pela notificacao. Este teste prova.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [OperationalPendingIntentShadow::class])
class BarberRequestFullSendPathTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var bindings: ConversationBindings
    private lateinit var settings: MessagingSettings
    private val clock = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val you: Person = Person.Builder().setName("Você").build()
    private val client: Person = Person.Builder().setName("Cliente").setKey("peer").build()
    private var expected: ConversationBinding? = null

    /** Notificacao viva do WhatsApp Business: mensagens + acao de resposta (PendingIntent criado pelo proprio pacote). */
    private fun liveNotification(vararg messages: Notification.MessagingStyle.Message): StatusBarNotification {
        val pending = PendingIntent.getBroadcast(context, 0, Intent("local.test.reply"), PendingIntent.FLAG_UPDATE_CURRENT)
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY).addRemoteInput(RemoteInput.Builder("reply").build()).build()
        val style = Notification.MessagingStyle(you).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        val notification = Notification.Builder(context, "test").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat-pedido").setStyle(style).addAction(action).build()
        return StatusBarNotification(
            "com.whatsapp.w4b", "com.whatsapp.w4b", 1, null, 0, 0, 0, notification, Process.myUserHandle(), messages.last().timestamp,
        )
    }

    private fun repliesSent(): List<String> = shadowOf(context as android.app.Application).broadcastIntents
        .mapNotNull { RemoteInput.getResultsFromIntent(it)?.getCharSequence("reply")?.toString() }

    /** O adaptador de producao, montado como `WhatsAppNotificationService.processOperationalAttempt` o monta. */
    private fun adapterFor(
        live: StatusBarNotification,
        batch: OperationalBatch,
        extraPermitted: () -> Boolean = { true },
    ) = OperationalAndroidAdapter(
        context = context,
        expected = batch,
        notificationKey = live.key,
        currentNotification = { live },
        profileSerial = { 7 },
        authorized = { true },
        deliver = { effect ->
            deliverOperationalReply(
                bindings = bindings,
                settings = settings,
                expected = expected,
                conversationId = batch.identityHash,
                now = { clock },
                extraPermitted = extraPermitted,
                effect = effect,
            )
        },
        now = { clock },
    )

    @Before fun setup() = runBlocking {
        context.deleteDatabase("barber-full-send-path-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        settings = MessagingSettings(context).apply { operationalEnabled = true; paused = false; setListenerConnected(true) }
        db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-full-send-path-test.db").build()
        bindings = ConversationBindings(db)
        db.dao().saveSettings(BotSettingsEntity(paused = true))
        db.dao().saveClient(ClientEntity("client", "João Silva", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
    }

    @After fun teardown() {
        OperationalPendingIntentShadow.afterSend = null
        settings.setListenerConnected(false)
        db.close()
        context.deleteDatabase("barber-full-send-path-test.db")
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /**
     * 01/01/2027: o servico e encerrado com a entrega parada DENTRO da transacao, depois do ultimo acesso ao banco e antes de
     * `sendStarted`. O Room devolve o cancelamento na hora e a entrega segue sozinha; [permittedAfterStop] diz se ela ainda envia.
     * O despachante so pode decidir depois que ela termina: quem garante isso e o `withContext(sendContext)` em volta do adaptador.
     * Devolve o lote, ja com a entrega terminada.
     */
    private suspend fun stopServiceInsideDelivery(permittedAfterStop: Boolean): Pair<StatusBarNotification, OperationalBatch> {
        val live = liveNotification(Notification.MessagingStyle.Message("atendente", clock - 1_000L, client))
        val batch = requireNotNull(OperationalNotificationParser.parse(live.packageName, 7, live.notification))
        bindings.observe(batch.identityHash, "Cliente", clock - 60_000L)
        assertTrue(bindings.link(batch.identityHash, "client"))
        assertTrue(bindings.resume(batch.identityHash, 0))
        val insideDelivery = CountDownLatch(1)
        val callerGaveUp = CountDownLatch(1)
        val release = CountDownLatch(1)
        val real = adapterFor(live, batch, extraPermitted = {
            insideDelivery.countDown()
            release.await(10, TimeUnit.SECONDS) && permittedAfterStop
        })
        val adapter = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String): SendResult =
                try {
                    real.send(conversationId, body)
                } finally {
                    callerGaveUp.countDown()
                }
        }
        val service = CoroutineScope(Job() + Dispatchers.IO)
        val running = service.launch { processorFor(adapter).process(batch) }
        assertTrue("a entrega precisa chegar a transacao", insideDelivery.await(10, TimeUnit.SECONDS))
        service.cancel()
        assertTrue("o envio desiste com a entrega ainda presa", callerGaveUp.await(10, TimeUnit.SECONDS))
        assertTrue("nada saiu ainda", repliesSent().isEmpty())
        // Se o despachante nao esperasse a entrega, decidiria aqui, lendo "nao comecou", e a mensagem sairia de novo.
        Thread.sleep(300)
        release.countDown()
        running.join()
        // Sem esperar a devolucao, a entrega solta poderia terminar depois: esta transacao entra na fila do banco atras dela.
        db.runCommittedTransaction<Unit>({ false }, {}) { }
        return live to batch
    }

    private fun processorFor(adapter: MessagingAdapter) = OperationalMessageProcessor(
        db = db, adapter = adapter, enabled = { !settings.paused }, now = { clock }, onDispatch = { expected = it }, settings = settings,
    )

    private suspend fun noticeState(batch: OperationalBatch) =
        db.dao().outboxMessages().single { it.conversationId == batch.identityHash }.state

    @Test(timeout = 60_000)
    fun `service stopped inside the delivery that still goes out never sends the reply twice`() {
        runBlocking {
            val (live, batch) = stopServiceInsideDelivery(permittedAfterStop = true)
            assertEquals("a entrega solta saiu", listOf(HumanWaiting.CONFIRMATION), repliesSent())
            processorFor(adapterFor(live, batch)).process(batch)
            assertEquals("o cliente recebe uma vez so", listOf(HumanWaiting.CONFIRMATION), repliesSent())
            assertEquals("nunca volta para a fila", "UNCERTAIN", noticeState(batch))
        }
    }

    @Test(timeout = 60_000)
    fun `service stopped inside a delivery that fails after going out never sends the reply twice`() {
        runBlocking {
            OperationalPendingIntentShadow.afterSend = { throw IllegalStateException("depois de entregar") }
            val (live, batch) = stopServiceInsideDelivery(permittedAfterStop = true)
            OperationalPendingIntentShadow.afterSend = null
            processorFor(adapterFor(live, batch)).process(batch)
            assertEquals("o cliente recebe uma vez so", listOf(HumanWaiting.CONFIRMATION), repliesSent())
            assertEquals("a dona confere", "UNCERTAIN", noticeState(batch))
        }
    }

    @Test(timeout = 60_000)
    fun `service stopped inside a delivery that is refused gives the reply back to the queue`() {
        runBlocking {
            val (live, batch) = stopServiceInsideDelivery(permittedAfterStop = false)
            assertTrue(repliesSent().isEmpty())
            assertEquals("PENDING", noticeState(batch))
            assertEquals(SendResult.Sent, processorFor(adapterFor(live, batch)).process(batch))
            assertEquals(listOf(HumanWaiting.CONFIRMATION), repliesSent())
        }
    }

    @Test fun `atendente goes through the real dispatcher and adapter and the confirmation really leaves through the notification reply`() = runBlocking {
        val live = liveNotification(Notification.MessagingStyle.Message("atendente", clock - 1_000L, client))
        val batch = requireNotNull(OperationalNotificationParser.parse(live.packageName, 7, live.notification))
        bindings.observe(batch.identityHash, "Cliente", clock - 60_000L)
        assertTrue(bindings.link(batch.identityHash, "client"))
        assertTrue(bindings.resume(batch.identityHash, 0))

        val processor = OperationalMessageProcessor(
            db = db,
            adapter = adapterFor(live, batch),
            enabled = { !settings.paused },
            now = { clock },
            onDispatch = { expected = it },
            settings = settings,
        )
        val result = processor.process(batch)

        assertEquals("o aviso ao cliente saiu pela cadeia inteira", SendResult.Sent, result)
        assertEquals("HUMAN", db.dao().conversation(batch.identityHash)?.step)
        val outbox = db.dao().outboxMessages().single { it.conversationId == batch.identityHash }
        assertTrue("linha do aviso do pedido (handoff:)", HumanWaiting.isNotice(outbox.deduplicationKey))
        assertEquals("SENT", outbox.state)
        assertEquals(
            "a resposta que o WhatsApp recebeu pelo RemoteInput e exatamente a confirmacao aprovada",
            listOf(HumanWaiting.CONFIRMATION),
            repliesSent(),
        )
        assertEquals(HumanWaiting.CONFIRMATION, outbox.body)
    }

    @Test fun `the same chain stays closed in HUMAN when no outbox row is in flight, so only the context element opens it`() = runBlocking {
        val live = liveNotification(Notification.MessagingStyle.Message("atendente", clock - 1_000L, client))
        val batch = requireNotNull(OperationalNotificationParser.parse(live.packageName, 7, live.notification))
        bindings.observe(batch.identityHash, "Cliente", clock - 60_000L)
        assertTrue(bindings.link(batch.identityHash, "client"))
        assertTrue(bindings.resume(batch.identityHash, 0))
        val adapter = adapterFor(live, batch)
        OperationalMessageProcessor(
            db = db, adapter = adapter, enabled = { !settings.paused }, now = { clock },
            onDispatch = { expected = it }, settings = settings,
        ).process(batch)
        assertEquals("HUMAN", db.dao().conversation(batch.identityHash)?.step)
        val before = repliesSent()
        assertEquals(1, before.size)

        // Controle: mesmo adaptador, mesma notificacao, conversa em HUMAN, mas SEM linha da fila em voo (sem OutboxSend).
        val stray = adapter.send(batch.identityHash, "texto qualquer fora do despachante")

        assertTrue("sem OutboxSend a porta fica fechada: $stray", stray is SendResult.Unavailable)
        assertEquals("nada novo saiu pela notificacao", before, repliesSent())
    }
}
