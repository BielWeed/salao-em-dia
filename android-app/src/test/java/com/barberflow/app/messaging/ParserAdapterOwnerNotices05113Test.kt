package com.barberflow.app.messaging

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.BookingChange
import com.barberflow.app.conversation.BookingChangeKind
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Regressões cirúrgicas da frente 05113 (parser, adaptador e avisos ao dono):
 * - #1: janela juntada em OperationalAndroidAdapter exige blindFrom > 0 e blindUntil > blindFrom,
 *       blindWindowActive(...), respeita blindResumedAt para mensagens ainda não persistidas em PENDING,
 *       preserva retries legítimos em PENDING (ex.: 3 quedas seguidas) via persistedRetryEventKeys e lê a janela
 *       ativa numa única aquisição de BLIND_LOCK (activeBlindWindowSnapshot).
 * - #2: OperationalNotificationParser reconhece mensagem própria por URI de self em EXTRA_MESSAGING_PERSON
 *       (mesmo quando key está ausente na mensagem), recusa conflito explícito de key/uri com self, checa
 *       uri.length > MAX_IDENTITY antes do prefixo "name:" e só cai no fallback de nome quando a pessoa não traz
 *       key/uri válida própria.
 * - #4: OperationalNotificationParser agrupa eventos com mesmo eventKey preservando ordem e anexo real.
 * - #5: OwnerNoticeDelivery.deliver resolve o fuso com resolveStoreTimeZone (trim em America/Manaus ).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OperationalPendingIntentShadow::class])
class ParserAdapterOwnerNotices05113Test {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private lateinit var db: AppDatabase

    private val minute = 60_000L
    private val base = Instant.parse("2026-09-16T10:00:00Z").toEpochMilli()

    @Before
    fun setup() {
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        BarberRequestThrottle(app).clear()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
    }

    @After
    fun teardown() {
        manager.cancelAll()
        BarberRequestThrottle(app).clear()
        db.close()
    }

    private fun person(name: String, key: String? = null, uri: String? = null): Person =
        Person.Builder().setName(name).setKey(key).setUri(uri).build()

    private fun replySbn(
        messages: List<Notification.MessagingStyle.Message>,
        user: Person,
        shortcut: String? = "chat-1",
        at: Long = messages.lastOrNull()?.timestamp ?: 1_000L,
        extraMessagingPerson: Person? = user,
    ): StatusBarNotification {
        val pending = PendingIntent.getBroadcast(
            app,
            0,
            Intent("local.test.reply.05113"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        shadowOf(pending).setCreatorPackage("com.whatsapp.w4b")
        val action = Notification.Action.Builder(null, "Responder", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("reply").build())
            .build()
        val style = Notification.MessagingStyle(user).setGroupConversation(false)
        messages.forEach { style.addMessage(it) }
        val notification = Notification.Builder(app, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId(shortcut)
            .setStyle(style)
            .addAction(action)
            .build()
        if (extraMessagingPerson != null) {
            notification.extras.putParcelable(Notification.EXTRA_MESSAGING_PERSON, extraMessagingPerson)
        }
        return StatusBarNotification(
            "com.whatsapp.w4b",
            "com.whatsapp.w4b",
            1,
            null,
            0,
            0,
            0,
            notification,
            Process.myUserHandle(),
            at,
        )
    }

    private fun adapterFor(
        sbn: StatusBarNotification,
        expected: OperationalBatch,
        receivedAt: Map<String, Long>,
        nowMs: Long,
        blindFrom: Long,
        blindUntil: Long,
        blindResumedAt: Long = 0L,
        persistedRetryEventKeys: Set<String> = emptySet(),
        deliver: suspend (() -> SendResult) -> SendResult = { effect -> effect() },
    ): OperationalAndroidAdapter = OperationalAndroidAdapter(
        context = app,
        expected = expected,
        notificationKey = sbn.key,
        currentNotification = { sbn },
        profileSerial = { 7L },
        authorized = { true },
        deliver = deliver,
        now = { nowMs },
        maxEventAgeMs = { OperationalAndroidAdapter.MAX_EVENT_AGE_MS },
        eventReceivedAt = receivedAt,
        blindFrom = blindFrom,
        blindUntil = blindUntil,
        blindResumedAt = blindResumedAt,
        persistedRetryEventKeys = persistedRetryEventKeys,
    )

    // ---------- #1: janela juntada em OperationalAndroidAdapter ----------

    @Test
    fun `merged blind window respects blindResumedAt limit and rejects invalid blindFrom zero`() = runBlocking {
        val peer = person("Ana", key = "ana-key")
        val self = person("Você", key = "self-key")
        val blindFrom = base // 10:00
        val msg1Ts = base + 10 * minute // 10:10
        val blindResumedAt = base + 20 * minute // 10:20
        val msg1Rec = base + 21 * minute // 10:21
        val msg2Ts = base + 22 * minute // 10:22
        val msg2Rec = base + 28 * minute // 10:28
        val blindUntil = base + 30 * minute // 10:30
        val nowExpired = base + 70 * minute + 1_000L // 11:10:01
        val nowValid = base + 69 * minute + 59_000L // 11:09:59

        val sbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("msg1", msg1Ts, peer),
                Notification.MessagingStyle.Message("msg2", msg2Ts, peer),
            ),
            user = self,
            at = msg2Ts,
        )
        val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
        assertEquals(2, batch.events.size)
        val receivedAt = mapOf(
            batch.events[0].eventKey to msg1Rec,
            batch.events[1].eventKey to msg2Rec,
        )

        val expired = adapterFor(sbn, batch, receivedAt, nowExpired, blindFrom, blindUntil, blindResumedAt)
            .send(batch.identityHash, "Resposta")
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), expired)

        val valid = adapterFor(sbn, batch, receivedAt, nowValid, blindFrom, blindUntil, blindResumedAt)
            .send(batch.identityHash, "Resposta")
        assertEquals(SendResult.Sent, valid)

        val invalidZeroFrom = adapterFor(sbn, batch, receivedAt, nowValid, blindFrom = 0L, blindUntil = blindUntil)
            .send(batch.identityHash, "Resposta")
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), invalidZeroFrom)

        val invalidEqualBounds = adapterFor(sbn, batch, receivedAt, nowValid, blindFrom = blindUntil, blindUntil = blindUntil)
            .send(batch.identityHash, "Resposta")
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), invalidEqualBounds)

        // Mensagem nascida entre a 1ª reconexão e a 2ª queda sozinha também não ganha prazo estendido.
        val sbnMsg2Only = replySbn(
            messages = listOf(Notification.MessagingStyle.Message("msg2", msg2Ts, peer)),
            user = self,
            at = msg2Ts,
        )
        val batchMsg2Only = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbnMsg2Only.notification))
        val msg2OnlyResult = adapterFor(
            sbn = sbnMsg2Only,
            expected = batchMsg2Only,
            receivedAt = mapOf(batchMsg2Only.events.single().eventKey to msg2Rec),
            nowMs = nowValid,
            blindFrom = blindFrom,
            blindUntil = blindUntil,
            blindResumedAt = blindResumedAt,
        ).send(batchMsg2Only.identityHash, "Resposta")
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), msg2OnlyResult)

        // Janela única (activeBlindResumeAt == blindUntil) não libera chegada anterior a blindUntil.
        val singleWindow = adapterFor(
            sbn = sbn,
            expected = batch,
            receivedAt = receivedAt,
            nowMs = blindUntil + 5 * minute,
            blindFrom = blindFrom,
            blindUntil = blindUntil,
            blindResumedAt = blindUntil,
        ).send(batch.identityHash, "Resposta")
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), singleWindow)
    }

    @Test
    fun `three consecutive blind outages preserve legitimate pending retry from second outage and read snapshot atomically`() = runBlocking {
        val peer = person("Ana", key = "ana-key")
        val self = person("Você", key = "self-key")
        val t0 = base // 10:00
        val u1 = base + 20 * minute // 10:20
        val u2 = base + 30 * minute // 10:30
        val msg2Ts = base + 24 * minute // 10:24 (nasceu na 2ª queda, entre u1 e u2)
        val msg2Rec = base + 31 * minute // 10:31 (vista após u2; 7 min > 5 min regular)
        val u3 = base + 40 * minute // 10:40

        var clock = t0
        val state = RobotWatchState(app, now = { clock })
        val settings = MessagingSettings(app, now = { clock }).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
            setListenerConnected(true)
        }
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true))
        dao.saveClient(ClientEntity(id = "c-ana", name = "Ana", phone = "", nameConfirmed = true))
        dao.saveService(ServiceEntity(id = "s1", name = "Corte", durationMinutes = 30, priceCents = 5_000L))
        dao.saveProfessional(ProfessionalEntity(id = "p1", name = "Marcos"))
        dao.saveWorkingHours(WorkingHoursEntity("wed", "p1", 3, 9 * 60, 18 * 60))

        val sbn = replySbn(
            messages = listOf(Notification.MessagingStyle.Message("oi", msg2Ts, peer)),
            user = self,
            shortcut = "chat-three-outages",
            at = msg2Ts,
        )
        val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
        val msg2 = batch.events.single()
        ConversationBindings(db).observe(batch.identityHash, "Ana", t0 - 60 * minute)

        // 1ª queda: 10:00..10:20
        state.recordAlive(t0, force = true)
        clock = u1
        assertTrue(state.onListenerConnectedHeartbeat(at = u1))
        assertEquals(BlindWindowSnapshot(from = t0, until = u1, resumedAt = u1), state.activeBlindWindowSnapshot(clock))

        // 2ª queda: 10:21..10:30 (junta com a 1ª; resumedAt permanece u1 = 10:20)
        state.recordAlive(u1 + minute, force = true)
        clock = u2
        assertTrue(state.onListenerConnectedHeartbeat(at = u2))
        assertEquals(BlindWindowSnapshot(from = t0, until = u2, resumedAt = u1), state.activeBlindWindowSnapshot(clock))

        // Varredura em 10:31 decide a resposta de msg2 (nascida na 2ª queda), mas o envio fica PENDING para retry.
        clock = msg2Rec
        val busy = object : MessagingAdapter {
            override suspend fun send(conversationId: String, body: String) =
                SendResult.Unavailable("Notificação indisponível")
        }
        val firstResult = OperationalMessageProcessor(
            db = db,
            adapter = busy,
            enabled = { true },
            now = { clock },
            settings = settings,
            blindWindow = { at -> state.activeBlindWindow(at) },
            blindResumeAt = { at -> state.activeBlindResumeAt(at) },
        ).process(batch, receivedAt = mapOf(msg2.eventKey to msg2Rec))
        assertEquals(SendResult.Unavailable("Notificação indisponível"), firstResult)
        val pendingRow = requireNotNull(dao.outboxMessage("reply:${msg2.eventKey}"))
        assertEquals("PENDING", pendingRow.state)
        assertEquals(1, pendingRow.attempts)

        // 3ª queda: 10:32..10:40 (junta novamente; blindUntil avança para u3 e resumedAt continua em u1 = 10:20).
        state.recordAlive(u2 + 2 * minute, force = true)
        clock = u3
        assertTrue(state.onListenerConnectedHeartbeat(at = u3))
        val snapshot = state.activeBlindWindowSnapshot(clock)
        assertEquals(BlindWindowSnapshot(from = t0, until = u3, resumedAt = u1), snapshot)
        assertTrue(snapshot.isActive)

        val effectiveReceivedAt = resolveOperationalReceivedAt(db, batch.events, mapOf(msg2.eventKey to msg2Rec))
        // Sem persistedRetryEventKeys, o adaptador continua barrando msg2 (não pode liberar mensagem não persistida).
        val blockedWithoutPersisted = adapterFor(
            sbn = sbn,
            expected = batch,
            receivedAt = effectiveReceivedAt,
            nowMs = clock,
            blindFrom = snapshot.from,
            blindUntil = snapshot.until,
            blindResumedAt = snapshot.resumedAt,
            persistedRetryEventKeys = emptySet(),
        ).send(batch.identityHash, "Resposta")
        assertEquals(SendResult.Unavailable("Evento fora do prazo"), blockedWithoutPersisted)

        // Com persistedRetryEventKeys carregado do outbox (como WNS.kt), o retry legítimo em PENDING sai uma vez.
        val persistedKeys = loadPendingBlindRetryEventKeys(db, batch.identityHash, batch.events)
        assertEquals(setOf(msg2.eventKey), persistedKeys)
        var sendCount = 0
        val realAdapter = adapterFor(
            sbn = sbn,
            expected = batch,
            receivedAt = effectiveReceivedAt,
            nowMs = clock,
            blindFrom = snapshot.from,
            blindUntil = snapshot.until,
            blindResumedAt = snapshot.resumedAt,
            persistedRetryEventKeys = persistedKeys,
            deliver = { effect ->
                sendCount++
                effect()
            },
        )
        val retryResult = OperationalMessageProcessor(
            db = db,
            adapter = realAdapter,
            enabled = { true },
            now = { clock },
            settings = settings,
            blindWindow = { at -> state.activeBlindWindow(at) },
            blindResumeAt = { at -> state.activeBlindResumeAt(at) },
        ).process(batch, receivedAt = effectiveReceivedAt)
        assertEquals(SendResult.Sent, retryResult)
        assertEquals(1, sendCount)
        assertEquals("SENT", dao.outboxMessage("reply:${msg2.eventKey}")?.state)
        assertTrue(loadPendingBlindRetryEventKeys(db, batch.identityHash, batch.events).isEmpty())

        // Reprocessar após SENT não reenvia.
        OperationalMessageProcessor(
            db = db,
            adapter = realAdapter,
            enabled = { true },
            now = { clock },
            settings = settings,
            blindWindow = { at -> state.activeBlindWindow(at) },
            blindResumeAt = { at -> state.activeBlindResumeAt(at) },
        ).process(batch, receivedAt = effectiveReceivedAt)
        assertEquals(1, sendCount)

        // Controle de filtros de loadPendingBlindRetryEventKeys: exclui exhausted (attempts=3), outra conversa, media e own.
        val okEvent = OperationalEvent("k-ok", "oi", msg2Ts, own = false, media = false)
        val exhaustedEvent = OperationalEvent("k-exhausted", "oi", msg2Ts, own = false, media = false)
        val otherChatEvent = OperationalEvent("k-other-chat", "oi", msg2Ts, own = false, media = false)
        val mediaEvent = OperationalEvent("k-media", "📷 Foto", msg2Ts, own = false, media = true)
        val ownEvent = OperationalEvent("k-own", "resposta", msg2Ts, own = true, media = false)
        dao.enqueue(OutboxEntity("reply:k-ok", batch.identityHash, "r", "d-ok", state = "PENDING", attempts = 2))
        dao.enqueue(OutboxEntity("reply:k-exhausted", batch.identityHash, "r", "d-ex", state = "PENDING", attempts = 3))
        dao.enqueue(OutboxEntity("reply:k-other-chat", "wa:" + "f".repeat(64), "r", "d-oc", state = "PENDING", attempts = 0))
        dao.enqueue(OutboxEntity("reply:k-media", batch.identityHash, "r", "d-md", state = "PENDING", attempts = 0))
        dao.enqueue(OutboxEntity("reply:k-own", batch.identityHash, "r", "d-ow", state = "PENDING", attempts = 0))
        assertEquals(
            setOf("k-ok"),
            loadPendingBlindRetryEventKeys(
                db,
                batch.identityHash,
                listOf(okEvent, exhaustedEvent, otherChatEvent, mediaEvent, ownEvent),
            ),
        )

        // Janela expirada limpa o estado em disco e devolve BlindWindowSnapshot.NONE na mesma aquisição de BLIND_LOCK.
        assertEquals(BlindWindowSnapshot.NONE, state.activeBlindWindowSnapshot(u3 + 60 * minute + 1L))
        assertEquals(0L, state.blindFrom)
        assertEquals(0L, state.blindUntil)
        assertEquals(0L, state.blindResumeAt)
    }

    // ---------- #2: self uri em EXTRA_MESSAGING_PERSON ----------

    @Test
    fun `parser recognizes own message matched by self uri when message omits key`() {
        val selfUri = "tel:+5511999999999"
        val self = person("Você", key = "self-key", uri = selfUri)
        val ana = person("Ana", key = "ana-key")
        val ownByUri = person("Você", key = null, uri = selfUri)
        val sbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("já te atendo", 2_000L, ownByUri),
            ),
            user = self,
            shortcut = "chat-self-uri",
            extraMessagingPerson = self,
        )

        val outcome = OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, sbn.notification)
        assertTrue("Esperava Parsed, veio $outcome", outcome is OperationalParseOutcome.Parsed)
        val batch = (outcome as OperationalParseOutcome.Parsed).batch
        assertEquals(2, batch.events.size)
        assertEquals(listOf("oi", "já te atendo"), batch.events.map { it.body })
        assertEquals(listOf(false, true), batch.events.map { it.own })
        assertEquals("Ana", batch.displayLabel)

        // Sem atalho da conversa, ainda identifica 1:1 pela chave da Ana e reconhece a própria fala por URI.
        val withoutShortcut = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("já te atendo", 2_000L, ownByUri),
            ),
            user = self,
            shortcut = null,
            extraMessagingPerson = self,
        )
        val parsedNoShortcut = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, withoutShortcut.notification))
        assertEquals(OperationalIdentitySource.PERSON_KEY, parsedNoShortcut.identitySource)
        assertEquals(listOf(false, true), parsedNoShortcut.events.map { it.own })

        // Cliente com mesmo nome de exibição "Você", mas com URI própria diferente de self, não vira fala própria.
        val selfKeyOnly = person("Você", key = "self-key")
        val impostor = person("Você", key = null, uri = "tel:+5511888888888")
        val ambiguous = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("pareço você", 2_000L, impostor),
            ),
            user = selfKeyOnly,
            shortcut = "chat-self-uri",
            extraMessagingPerson = selfKeyOnly,
        )
        val rejected = OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, ambiguous.notification)
        assertTrue("Esperava Rejected para URI distinta, veio $rejected", rejected is OperationalParseOutcome.Rejected)

        // Conflito explícito de key com self mesmo quando URI coincide não vira fala própria -> Rejected.
        val otherKeySameUri = person("Você", key = "other-key", uri = selfUri)
        val conflictKeySbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("não sou você", 2_000L, otherKeySameUri),
            ),
            user = self,
            shortcut = "chat-self-uri",
            extraMessagingPerson = self,
        )
        val conflictKeyOutcome = OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, conflictKeySbn.notification)
        assertTrue("Esperava Rejected para conflito de key com mesma URI, veio $conflictKeyOutcome", conflictKeyOutcome is OperationalParseOutcome.Rejected)

        // Conflito explícito de URI com self mesmo quando key coincide não vira fala própria -> Rejected.
        val sameKeyOtherUri = person("Você", key = "self-key", uri = "tel:+5511888888888")
        val conflictUriSbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("outra uri", 2_000L, sameKeyOtherUri),
            ),
            user = self,
            shortcut = "chat-self-uri",
            extraMessagingPerson = self,
        )
        val conflictUriOutcome = OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, conflictUriSbn.notification)
        assertTrue("Esperava Rejected para conflito de URI com mesma key, veio $conflictUriOutcome", conflictUriOutcome is OperationalParseOutcome.Rejected)

        // URI "name:" acima de MAX_IDENTITY (1024) é recusada antes de ignorar o prefixo legado, sem cair no fallback de nome.
        val oversizedNameUri = person("Você", key = null, uri = "name:" + "a".repeat(1024))
        val oversizedUriSbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("uri gigante", 2_000L, oversizedNameUri),
            ),
            user = self,
            shortcut = "chat-self-uri",
            extraMessagingPerson = self,
        )
        val oversizedUriOutcome = OperationalNotificationParser.parseOutcome("com.whatsapp.w4b", 7L, oversizedUriSbn.notification)
        assertTrue("Esperava Rejected para URI name: acima de MAX_IDENTITY, veio $oversizedUriOutcome", oversizedUriOutcome is OperationalParseOutcome.Rejected)

        // Quando self só tem key (sem uri válida), mensagem com mesma key e uri própria ainda é reconhecida como própria.
        val ownWithExtraUri = person("Você", key = "self-key", uri = selfUri)
        val selfWithoutUriSbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("oi", 1_000L, ana),
                Notification.MessagingStyle.Message("sou eu", 2_000L, ownWithExtraUri),
            ),
            user = selfKeyOnly,
            shortcut = "chat-self-uri",
            extraMessagingPerson = selfKeyOnly,
        )
        val selfWithoutUriBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, selfWithoutUriSbn.notification))
        assertEquals(listOf(false, true), selfWithoutUriBatch.events.map { it.own })
    }

    // ---------- #4: dedup de mídia preserva anexo real e ordem ----------

    @Test
    fun `parser deduplicates colliding eventKey keeping real media attachment and event order`() {
        val self = person("Você", key = "self-key")
        val ana = person("Ana", key = "ana-key")
        val echoWithoutAttachment = Notification.MessagingStyle.Message("📍 Rua das Flores", 1_000L, self)
        val withImageAttachment = Notification.MessagingStyle.Message("📍 Rua das Flores", 1_000L, self)
            .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/42"))
        val sbn = replySbn(
            messages = listOf(echoWithoutAttachment, withImageAttachment),
            user = self,
            shortcut = "chat-dedup",
        )

        val batch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, sbn.notification))
        assertEquals(1, batch.events.size)
        val event = batch.events.single()
        assertTrue(event.own)
        assertTrue(event.media)
        assertFalse(event.mediaFromBodyOnly)

        // Quando todos os duplicados são só texto marcador, mediaFromBodyOnly permanece true.
        val bodyOnlySbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("📍 Rua das Flores", 1_000L, self),
                Notification.MessagingStyle.Message("📍 Rua das Flores", 1_000L, self),
            ),
            user = self,
            shortcut = "chat-dedup-body-only",
        )
        val bodyOnlyBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, bodyOnlySbn.notification))
        assertEquals(1, bodyOnlyBatch.events.size)
        assertTrue(bodyOnlyBatch.events.single().media)
        assertTrue(bodyOnlyBatch.events.single().mediaFromBodyOnly)

        // Ordem de inserção preservada entre chaves distintas no mesmo timestamp.
        val orderedSbn = replySbn(
            messages = listOf(
                Notification.MessagingStyle.Message("📍 Rua das Flores", 1_000L, self),
                Notification.MessagingStyle.Message("ok", 1_000L, ana),
                Notification.MessagingStyle.Message("📍 Rua das Flores", 1_000L, self)
                    .setData("image/jpeg", Uri.parse("content://com.whatsapp.w4b/media/43")),
            ),
            user = self,
            shortcut = "chat-dedup-order",
        )
        val orderedBatch = requireNotNull(OperationalNotificationParser.parse("com.whatsapp.w4b", 7L, orderedSbn.notification))
        assertEquals(2, orderedBatch.events.size)
        assertEquals(listOf("📍 Rua das Flores", "ok"), orderedBatch.events.map { it.body })
        assertTrue(orderedBatch.events[0].media)
        assertFalse(orderedBatch.events[0].mediaFromBodyOnly)
        assertFalse(orderedBatch.events[1].media)
        assertFalse(orderedBatch.events[1].mediaFromBodyOnly)
    }

    // ---------- #5: OwnerNoticeDelivery resolve timezone com trim ----------

    @Test
    fun `owner notice delivery trims store timezone and formats booking time in Manaus offset`() = runBlocking {
        val chatId = "wa:" + "c".repeat(64)
        val nowAt = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
        val startsAt = Instant.parse("2026-09-16T18:00:00Z").toEpochMilli() // 14:00 em America/Manaus (-04:00), 15:00 em SP (-03:00)
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = true, timezone = "America/Manaus "))
        dao.saveClient(ClientEntity(id = "c1", name = "João Silva", phone = ""))
        dao.saveService(ServiceEntity(id = "s1", name = "Corte", durationMinutes = 30, priceCents = 5_000L))
        dao.saveProfessional(ProfessionalEntity(id = "p1", name = "Marcos"))
        dao.saveMessagingBinding(
            MessagingBindingEntity(
                conversationId = chatId,
                displayLabel = "João",
                clientId = "c1",
                paused = false,
                lastSeenAt = nowAt,
            ),
        )
        dao.insertAppointment(
            AppointmentEntity(
                id = "a1",
                clientId = "c1",
                professionalId = "p1",
                serviceId = "s1",
                startsAtEpochMs = startsAt,
                endsAtEpochMs = startsAt + 30 * minute,
                status = "CONFIRMED",
            ),
        )

        OwnerNoticeDelivery.deliver(
            app,
            db,
            OwnerNotice.BookingChanged(BookingChange(BookingChangeKind.BOOKED, "a1"), at = nowAt),
        )

        val notification = shadowOf(manager).getNotification("novo:a1", BookingAlerts.NOTIFICATION_ID)
        assertNotNull("Aviso de horário deve ter sido postado", notification)
        val bigText = notification!!.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue("Esperava horário em America/Manaus (14:00), veio: $bigText", bigText.contains("16/09 às 14:00"))
        assertFalse("Não pode cair em America/Sao_Paulo (15:00), veio: $bigText", bigText.contains("15:00"))
    }
}
