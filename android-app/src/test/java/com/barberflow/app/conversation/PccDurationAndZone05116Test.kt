package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.ConversationBindings
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.OperationalBatch
import com.barberflow.app.messaging.OperationalEvent
import com.barberflow.app.messaging.OperationalIdentitySource
import com.barberflow.app.messaging.OperationalMessageProcessor
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class PccDurationAndZone05116Test {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val cutService = ServiceEntity("cut", "Corte", 30, 4000L)
    private val anaProf = ProfessionalEntity("ana", "Ana")
    private var seq = 0

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveService(cutService)
        dao.saveProfessional(anaProf)
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "cut"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(
        chat: String,
        text: String,
        operational: Boolean = true,
        preservePendingPrompt: Boolean = true,
    ): ProcessResult = PersistentConversationCoordinator(db, operational = operational).process(
        eventId = "r05116-${seq++}",
        conversationId = chat,
        clientId = "client",
        text = text,
        now = now,
        preservePendingPrompt = preservePendingPrompt,
    )

    private suspend fun deliver(outboxId: String?) {
        assertEquals(
            SendResult.Sent,
            OutboxDispatcher(db, FakeMessagingAdapter(), pauseGate = { false }).dispatch(requireNotNull(outboxId)),
        )
    }

    private suspend fun setInvalidTimezone() {
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "Marte/Olimpo"))
    }

    private fun expectedNoDays(): String =
        "Nenhum dia disponível nos próximos 7 dias.\n\n${MenuCopy.BOOKING_LIMIT_OPTIONS}${MenuCopy.menusFooter(true)}"

    private fun expectedZoneError(): String =
        "Não consegui consultar os horários agora. ${MenuCopy.helpHint(true)}${MenuCopy.menusFooter(true)}"

    private fun serviceChoice(service: ServiceEntity = cutService) = MenuChoice(
        service.id,
        service.name,
        JSONArray(listOf(service.id, service.name, service.durationMinutes, service.priceCents, service.active)).toString(),
        formatServiceDetail(service.priceCents, service.durationMinutes),
    )

    private fun profChoice(professional: ProfessionalEntity = anaProf) = MenuChoice(
        professional.id,
        professional.name,
        JSONArray(listOf(professional.id, professional.name, professional.active)).toString(),
    )

    private fun bookingChoice(apt: AppointmentEntity) = MenuChoice(
        apt.id,
        "Corte com Ana, quarta, 16/09/2026 às 10:00",
        JSONArray(
            listOf(
                apt.id,
                apt.clientId,
                apt.serviceId,
                apt.professionalId,
                apt.startsAtEpochMs,
                apt.endsAtEpochMs,
                apt.status,
            ),
        ).toString(),
    )

    private suspend fun seedTimeStep(
        chat: String,
        snapshotKind: String,
        rebuiltOutboxId: String? = "prev-rebuilt",
        outboxId: String? = "prev-outbox",
        rebuiltState: String = "SENT",
        outboxState: String = "SENT",
    ) {
        val dao = db.dao()
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = "client",
                step = Step.TIME.name,
                service = cutService.id,
                professional = anaProf.id,
                date = "2026-09-16",
                time = null,
                paused = false,
                updatedAt = now,
                bookingKey = "bk-$chat",
                mode = ConversationMode.BOOK.name,
            ),
        )
        val items = if (snapshotKind == "DATE") {
            listOf(MenuChoice("2026-09-16", "Hoje 16/09", "2026-09-16"))
        } else {
            listOf(MenuChoice("09:30", "09:30", "2026-09-16"))
        }
        val trackedIds = linkedMapOf<String, String>()
        if (rebuiltOutboxId != null) trackedIds[rebuiltOutboxId] = rebuiltState
        if (outboxId != null && outboxId !in trackedIds) trackedIds[outboxId] = outboxState
        for ((id, state) in trackedIds) {
            dao.enqueue(
                OutboxEntity(
                    id = id,
                    conversationId = chat,
                    body = "menu",
                    deduplicationKey = id,
                    state = state,
                    attempts = if (state == "SENT") 1 else 0,
                ),
            )
        }
        db.menus().save(
            MenuSnapshot(
                kind = snapshotKind,
                items = items,
                service = serviceChoice(),
                professional = profChoice(),
                hasBack = true,
                rebuiltOutboxId = rebuiltOutboxId,
                outboxId = outboxId,
            ).entity(chat, now),
        )
    }

    private suspend fun sendThroughProcessor(
        chat: String,
        text: String,
    ): Pair<SendResult?, FakeMessagingAdapter> {
        val fake = FakeMessagingAdapter()
        val clock = now + 1_000L
        val batch = OperationalBatch(
            identityHash = chat,
            identitySource = OperationalIdentitySource.SHORTCUT,
            displayLabel = "Maria",
            events = listOf(OperationalEvent("ev-05116-${seq++}", text, clock, own = false)),
        )
        val result = OperationalMessageProcessor(
            db = db,
            adapter = fake,
            enabled = { true },
            now = { clock },
        ).process(batch)
        return result to fake
    }

    private suspend fun prepareBinding(chat: String) {
        val bindings = ConversationBindings(db)
        bindings.observe(chat, "Maria", now)
        assertTrue(bindings.link(chat, "client"))
        assertTrue(bindings.resume(chat, 0L))
    }

    // --- Achado 1: RESCHEDULE com durationMs <= 0L não entra em loop DATE <-> TIME ---

    @Test(timeout = 30_000)
    fun `reschedule legacy zero-duration appointment goes straight to START without loop`() = runBlocking {
        val start = now + 60 * minute
        val apt = AppointmentEntity("legacy-zero", "client", "ana", "cut", start, start, "CONFIRMED")
        db.dao().insertAppointment(apt)
        val chat = "chat-legacy-zero-reschedule"

        val list = send(chat, "agendamentos")
        assertEquals(Step.SERVICE, list.session.step)
        val listReply = requireNotNull(list.reply)
        assertTrue(listReply, listReply.contains("1️⃣ Corte"))
        deliver(list.outboxId)

        val card = send(chat, "1")
        val cardReply = requireNotNull(card.reply)
        assertTrue(cardReply, cardReply.contains("1️⃣ *Reagendar*"))
        assertTrue(cardReply, cardReply.contains("2️⃣ *Cancelar*"))
        deliver(card.outboxId)

        val result = send(chat, "1")
        assertEquals(Step.START, result.session.step)
        assertEquals(expectedNoDays(), result.reply)
        assertFalse(result.unrecognizedInput)
        assertEquals("NO_AVAILABILITY", db.menus().get(chat)?.kind)

        val stored = requireNotNull(db.dao().appointment("legacy-zero"))
        assertEquals("CONFIRMED", stored.status)
        assertEquals(start, stored.startsAtEpochMs)
        assertEquals(start, stored.endsAtEpochMs)
    }

    @Test(timeout = 30_000)
    fun `reschedule legacy negative-duration appointment goes straight to START without loop`() = runBlocking {
        val start = now + 120 * minute
        val end = now + 90 * minute
        val apt = AppointmentEntity("legacy-neg", "client", "ana", "cut", start, end, "CONFIRMED")
        db.dao().insertAppointment(apt)
        val chat = "chat-legacy-neg-reschedule"

        val list = send(chat, "agendamentos")
        assertEquals(Step.SERVICE, list.session.step)
        deliver(list.outboxId)

        val card = send(chat, "1")
        val cardReply = requireNotNull(card.reply)
        assertTrue(cardReply, cardReply.contains("1️⃣ *Reagendar*"))
        deliver(card.outboxId)

        val result = send(chat, "1")
        assertEquals(Step.START, result.session.step)
        assertEquals(expectedNoDays(), result.reply)
        assertFalse(result.unrecognizedInput)
        assertEquals("NO_AVAILABILITY", db.menus().get(chat)?.kind)

        val stored = requireNotNull(db.dao().appointment("legacy-neg"))
        assertEquals("CONFIRMED", stored.status)
        assertEquals(start, stored.startsAtEpochMs)
        assertEquals(end, stored.endsAtEpochMs)
    }

    @Test(timeout = 30_000)
    fun `cancel control still cancels legacy zero-duration appointment`() = runBlocking {
        val start = now + 60 * minute
        val apt = AppointmentEntity("legacy-zero-cancel", "client", "ana", "cut", start, start, "CONFIRMED")
        db.dao().insertAppointment(apt)
        val chat = "chat-legacy-zero-cancel"

        val list = send(chat, "agendamentos")
        assertEquals(Step.SERVICE, list.session.step)
        deliver(list.outboxId)

        val card = send(chat, "1")
        val cardReply = requireNotNull(card.reply)
        assertTrue(cardReply, cardReply.contains("2️⃣ *Cancelar*"))
        deliver(card.outboxId)

        val review = send(chat, "2")
        assertEquals(Step.REVIEW, review.session.step)
        assertEquals(ConversationMode.CANCEL, review.session.mode)
        assertEquals("CONFIRMED", requireNotNull(db.dao().appointment("legacy-zero-cancel")).status)
        deliver(review.outboxId)

        val confirmed = send(chat, "1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("legacy-zero-cancel", confirmed.bookingId)
        assertEquals("CANCELLED", requireNotNull(db.dao().appointment("legacy-zero-cancel")).status)
    }

    @Test(timeout = 30_000)
    fun `stuck RESCHEDULE session in Step DATE with zero-duration target exits to START`() = runBlocking {
        val start = now + 60 * minute
        val apt = AppointmentEntity("legacy-zero-stuck", "client", "ana", "cut", start, start, "CONFIRMED")
        val dao = db.dao()
        dao.insertAppointment(apt)
        val chat = "chat-legacy-zero-stuck"
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = "client",
                step = Step.DATE.name,
                service = cutService.id,
                professional = anaProf.id,
                date = null,
                time = null,
                paused = false,
                updatedAt = now,
                bookingKey = "bk-stuck",
                mode = ConversationMode.RESCHEDULE.name,
                targetAppointmentId = apt.id,
            ),
        )
        dao.enqueue(OutboxEntity("prev-date", chat, "menu", "prev-date", state = "SENT", attempts = 1))
        db.menus().save(
            MenuSnapshot(
                kind = "DATE",
                items = listOf(MenuChoice("2026-09-16", "Hoje 16/09", "2026-09-16")),
                service = serviceChoice(),
                professional = profChoice(),
                target = bookingChoice(apt),
                hasBack = true,
                outboxId = "prev-date",
            ).entity(chat, now),
        )

        val result = send(chat, "1")
        assertEquals(Step.START, result.session.step)
        assertEquals(expectedNoDays(), result.reply)
        assertFalse(result.unrecognizedInput)
        assertEquals("NO_AVAILABILITY", db.menus().get(chat)?.kind)
    }

    // --- Achado 2: businessZone() == null em Step.TIME ---

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with DATE snapshot returns zone error without unrecognizedInput`() = runBlocking {
        val chat = "chat-tz-time-date-snap"
        seedTimeStep(chat, snapshotKind = "DATE")
        setInvalidTimezone()

        val result = send(chat, "abc")
        assertEquals(expectedZoneError(), result.reply)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.TIME, result.session.step)
        assertNotNull(result.outboxId)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", afterSnap.kind)
        assertEquals("prev-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME reached through flow keeps TIME snapshot intact`() = runBlocking {
        val chat = "chat-tz-time-flow"
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        deliver(send(chat, "oi").outboxId)
        deliver(send(chat, "1").outboxId)
        deliver(send(chat, "1").outboxId)
        deliver(send(chat, "1").outboxId)
        val timeMenu = send(chat, "1")
        assertEquals(Step.TIME, timeMenu.session.step)
        deliver(timeMenu.outboxId)

        val beforeSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", beforeSnap.kind)
        assertEquals(timeMenu.outboxId, beforeSnap.outboxId)

        setInvalidTimezone()
        val result = send(chat, "abc")
        assertEquals(expectedZoneError(), result.reply)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.TIME, result.session.step)
        assertNotNull(result.outboxId)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals(beforeSnap.rebuiltOutboxId, afterSnap.rebuiltOutboxId)
        assertEquals(beforeSnap.outboxId, afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with pendingPrompt and DATE snapshot does not swallow message`() = runBlocking {
        val chat = "chat-tz-pending-date-snap"
        seedTimeStep(chat, snapshotKind = "DATE")
        val pendingId = "pending-date-prompt"
        db.dao().enqueue(OutboxEntity(pendingId, chat, "Horários", pendingId, state = "PENDING", attempts = 0))
        setInvalidTimezone()

        val result = send(chat, "abc")
        assertEquals(expectedZoneError(), result.reply)
        assertNotNull(result.outboxId)
        assertNotEquals(pendingId, result.outboxId)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.TIME, result.session.step)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", afterSnap.kind)
        assertEquals("prev-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with pendingPrompt and TIME snapshot does not swallow message`() = runBlocking {
        val chat = "chat-tz-pending-time-snap"
        seedTimeStep(chat, snapshotKind = "TIME")
        val pendingId = "pending-time-prompt"
        db.dao().enqueue(OutboxEntity(pendingId, chat, "Horários", pendingId, state = "PENDING", attempts = 0))
        setInvalidTimezone()

        val result = send(chat, "abc")
        assertEquals(expectedZoneError(), result.reply)
        assertNotNull(result.outboxId)
        assertNotEquals(pendingId, result.outboxId)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.TIME, result.session.step)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals("prev-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with pending rebuiltOutboxId handles option 1 without swallowing`() = runBlocking {
        val chat = "chat-tz-pending-rebuilt"
        val pendingRebuilt = "pending-rebuilt-time"
        seedTimeStep(
            chat = chat,
            snapshotKind = "TIME",
            rebuiltOutboxId = pendingRebuilt,
            outboxId = pendingRebuilt,
            rebuiltState = "PENDING",
            outboxState = "PENDING",
        )
        setInvalidTimezone()

        val result = send(chat, "1")
        assertEquals(expectedZoneError(), result.reply)
        assertNotNull(result.outboxId)
        assertNotEquals(pendingRebuilt, result.outboxId)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.TIME, result.session.step)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingRebuilt)?.state)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals(pendingRebuilt, afterSnap.rebuiltOutboxId)
        assertEquals(pendingRebuilt, afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with DATE snapshot keeps invalidStreak zero via processor`() = runBlocking {
        val chat = "wa:" + "a".repeat(64)
        prepareBinding(chat)
        seedTimeStep(chat, snapshotKind = "DATE")
        setInvalidTimezone()

        val (result, fake) = sendThroughProcessor(chat, "abc")
        assertEquals(SendResult.Sent, result)
        assertEquals(listOf(chat to expectedZoneError()), fake.sent)
        val binding = requireNotNull(ConversationBindings(db).get(chat))
        assertEquals(0, binding.invalidStreak)
        assertFalse(binding.paused)
        assertEquals(Step.TIME.name, db.dao().conversation(chat)?.step)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", afterSnap.kind)
        assertEquals("prev-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with TIME snapshot keeps invalidStreak zero via processor`() = runBlocking {
        val chat = "wa:" + "b".repeat(64)
        prepareBinding(chat)
        seedTimeStep(chat, snapshotKind = "TIME")
        setInvalidTimezone()

        val (result, fake) = sendThroughProcessor(chat, "abc")
        assertEquals(SendResult.Sent, result)
        assertEquals(listOf(chat to expectedZoneError()), fake.sent)
        val binding = requireNotNull(ConversationBindings(db).get(chat))
        assertEquals(0, binding.invalidStreak)
        assertFalse(binding.paused)
        assertEquals(Step.TIME.name, db.dao().conversation(chat)?.step)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals("prev-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step TIME with pendingPrompt keeps invalidStreak zero via processor`() = runBlocking {
        val chat = "wa:" + "c".repeat(64)
        prepareBinding(chat)
        seedTimeStep(chat, snapshotKind = "TIME")
        val pendingId = "pending-proc-time"
        db.dao().enqueue(OutboxEntity(pendingId, chat, "Horários", pendingId, state = "PENDING", attempts = 0))
        setInvalidTimezone()

        val (result, fake) = sendThroughProcessor(chat, "abc")
        assertEquals(SendResult.Sent, result)
        assertEquals(listOf(chat to expectedZoneError()), fake.sent)
        assertEquals("CANCELLED", db.dao().outboxMessage(pendingId)?.state)
        val binding = requireNotNull(ConversationBindings(db).get(chat))
        assertEquals(0, binding.invalidStreak)
        assertFalse(binding.paused)
        assertEquals(Step.TIME.name, db.dao().conversation(chat)?.step)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals("prev-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    private suspend fun seedUndeliveredReviewStep(
        chat: String,
        time: String?,
        rebuiltOutboxId: String = "failed-rebuilt",
        outboxId: String = "prev-outbox",
    ) {
        val dao = db.dao()
        dao.saveConversation(
            ConversationSessionEntity(
                conversationId = chat,
                clientId = "client",
                step = Step.REVIEW.name,
                service = cutService.id,
                professional = anaProf.id,
                date = "2026-09-16",
                time = time,
                paused = false,
                updatedAt = now,
                bookingKey = "bk-$chat",
                mode = ConversationMode.BOOK.name,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = rebuiltOutboxId,
                conversationId = chat,
                body = "menu",
                deduplicationKey = rebuiltOutboxId,
                state = "FAILED",
                attempts = 1,
            ),
        )
        dao.enqueue(
            OutboxEntity(
                id = outboxId,
                conversationId = chat,
                body = "menu",
                deduplicationKey = outboxId,
                state = "SENT",
                attempts = 1,
            ),
        )
        db.menus().save(
            MenuSnapshot(
                kind = "TIME",
                items = listOf(MenuChoice("09:30", "09:30", "2026-09-16")),
                service = serviceChoice(),
                professional = profChoice(),
                hasBack = true,
                rebuiltOutboxId = rebuiltOutboxId,
                outboxId = outboxId,
            ).entity(chat, now),
        )
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step REVIEW with menuUndelivered and time preserves REVIEW and snapshot`() = runBlocking {
        val chat = "chat-tz-review-undel-time"
        seedUndeliveredReviewStep(chat, time = "09:30")
        setInvalidTimezone()

        val result = send(chat, "1")
        assertEquals(expectedZoneError(), result.reply)
        assertNotNull(result.outboxId)
        assertNotEquals("failed-rebuilt", result.outboxId)
        assertNotEquals("prev-outbox", result.outboxId)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.REVIEW, result.session.step)
        assertEquals("09:30", result.session.time)
        assertEquals(Step.REVIEW.name, db.dao().conversation(chat)?.step)
        assertEquals("09:30", db.dao().conversation(chat)?.time)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals("failed-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }

    @Test(timeout = 30_000)
    fun `invalid timezone in Step REVIEW with menuUndelivered and null time preserves REVIEW and snapshot`() = runBlocking {
        val chat = "chat-tz-review-undel-null-time"
        seedUndeliveredReviewStep(chat, time = null)
        setInvalidTimezone()

        val result = send(chat, "1")
        assertEquals(expectedZoneError(), result.reply)
        assertNotNull(result.outboxId)
        assertNotEquals("failed-rebuilt", result.outboxId)
        assertNotEquals("prev-outbox", result.outboxId)
        assertFalse(result.unrecognizedInput)
        assertEquals(Step.REVIEW, result.session.step)
        assertNull(result.session.time)
        assertEquals(Step.REVIEW.name, db.dao().conversation(chat)?.step)
        assertNull(db.dao().conversation(chat)?.time)

        val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", afterSnap.kind)
        assertEquals("failed-rebuilt", afterSnap.rebuiltOutboxId)
        assertEquals("prev-outbox", afterSnap.outboxId)
    }
}
