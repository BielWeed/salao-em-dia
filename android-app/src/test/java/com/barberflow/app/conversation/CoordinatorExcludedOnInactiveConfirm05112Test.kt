package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.replaceServicesForProfessional
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.runBlocking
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
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoordinatorExcludedOnInactiveConfirm05112Test {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var seq = 0

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveClient(ClientEntity("other", "Carla", ""))
        dao.saveService(ServiceEntity("manicure", "Manicure", 30, 4500L))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessional(ProfessionalEntity("bia", "Bia"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "manicure"))
        dao.saveProfessionalService(ProfessionalServiceEntity("bia", "manicure"))
        // Ana só trabalha quarta 09:00..10:00: com now=09:00, o único horário livre em 7 dias é 09:30..10:00.
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 10 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("wh-bia-wed", "bia", 3, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(
        chat: String,
        text: String,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult = PersistentConversationCoordinator(db).process(
        eventId = "r05112-${seq++}",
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

    private suspend fun failDelivery(outboxId: String?) {
        assertTrue(
            OutboxDispatcher(db, FakeMessagingAdapter(fail = true), pauseGate = { false })
                .dispatch(requireNotNull(outboxId)) is SendResult.Failed,
        )
    }

    private suspend fun addCarol() {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
    }

    /** Ocupa a única vaga de Ana em 7 dias (quarta 09:30..10:00) e devolve o ID para cancelamento real. */
    private suspend fun occupyAnaOnlySlot(): String {
        val bookingId = "ana-busy-${seq++}"
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity(
                    id = bookingId,
                    clientId = "other",
                    professionalId = "ana",
                    serviceId = "manicure",
                    startsAtEpochMs = now + 30 * minute,
                    endsAtEpochMs = now + 60 * minute,
                    status = "CONFIRMED",
                ),
            ),
        )
        return bookingId
    }

    /** Exclui Ana (sem vaga) e escolhe Bia até alcançar Step.DATE, Step.TIME ou Step.REVIEW. */
    private suspend fun reachBiaStep(
        chat: String,
        targetStep: Step,
        withCarol: Boolean,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult {
        suspend fun stepSend(text: String): ProcessResult {
            val result = send(chat, text, preservePendingPrompt = preservePendingPrompt)
            if (preservePendingPrompt) deliver(result.outboxId)
            return result
        }
        stepSend("oi")
        stepSend("1")
        stepSend("1") // 1=Ana, 2=Bia (, 3=Carol), último=Qualquer
        val fallback = stepSend("1") // Exclui Ana -> 1=Bia (, 2=Carol), último=Qualquer
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        val fallbackSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana"), fallbackSnap.excludedProfessionalIds)
        val expectedItems = if (withCarol) listOf("bia", "carol", "qualquer") else listOf("bia", "qualquer")
        assertEquals(expectedItems, fallbackSnap.items.map { it.id })

        val dateMenu = stepSend("1") // Escolhe Bia -> Step.DATE
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("bia", dateMenu.session.professional)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)
        if (targetStep == Step.DATE) return dateMenu

        val timeMenu = stepSend("1") // 1=Hoje 16/09 -> Step.TIME
        assertEquals(Step.TIME, timeMenu.session.step)
        assertEquals("bia", timeMenu.session.professional)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)
        if (targetStep == Step.TIME) return timeMenu

        val review = send(chat, "1", preservePendingPrompt = preservePendingPrompt) // 1=09:30 -> Step.REVIEW
        assertEquals(Step.REVIEW, review.session.step)
        assertEquals("bia", review.session.professional)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)
        return review
    }

    private suspend fun mutateBia(unlink: Boolean) {
        if (unlink) {
            replaceServicesForProfessional(db, "bia", emptyList())
        } else {
            db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        }
    }

    private suspend fun completeBookingFromDateMenu(chat: String) {
        val timeMenu = send(chat, "1")
        assertEquals(Step.TIME, timeMenu.session.step)
        assertTrue(timeMenu.reply!!.contains("1️⃣ 09:30"))
        val review = send(chat, "1")
        assertEquals(Step.REVIEW, review.session.step)
        val confirmed = send(chat, "1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val booking = requireNotNull(db.dao().appointment(requireNotNull(confirmed.bookingId)))
        assertEquals("ana", booking.professionalId)
        assertEquals("manicure", booking.serviceId)
        assertEquals(now + 30 * minute, booking.startsAtEpochMs)
    }

    private suspend fun assertKeepsAnaExcludedWithCarol(
        chat: String,
        result: ProcessResult,
        expectedNotice: String,
    ) {
        assertEquals(Step.PROFESSIONAL, result.session.step)
        assertNull(result.session.professional)
        assertNull(result.session.date)
        assertNull(result.session.time)
        assertFalse(result.unrecognizedInput)
        val reply = requireNotNull(result.reply)
        assertTrue(reply, reply.contains(expectedNotice))
        assertTrue(reply, reply.contains("1️⃣ Carol"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Ana"))
        assertFalse(reply, reply.contains("Bia"))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("carol", "qualquer"), snap.items.map { it.id })
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)
        assertEquals(result.outboxId, snap.rebuiltOutboxId)
    }

    private suspend fun assertNoDaysInNext7Days(
        chat: String,
        result: ProcessResult,
        expectedNotice: String,
    ) {
        assertEquals(Step.START, result.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chat)?.kind)
        assertFalse(result.unrecognizedInput)
        val expectedReply =
            "$expectedNotice\n\nNenhum dia disponível nos próximos 7 dias.\n\n" +
                "2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal"
        assertEquals(expectedReply, result.reply)
    }

    private suspend fun assertReopensAna(
        chat: String,
        result: ProcessResult,
        expectedNotice: String,
    ) {
        assertEquals(Step.PROFESSIONAL, result.session.step)
        assertNull(result.session.professional)
        assertNull(result.session.date)
        assertNull(result.session.time)
        assertFalse(result.unrecognizedInput)
        val reply = requireNotNull(result.reply)
        assertTrue(reply, reply.contains(expectedNotice))
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        assertFalse(reply, reply.contains("Nenhum dia disponível nos próximos 7 dias."))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())
        assertEquals(result.outboxId, snap.rebuiltOutboxId)

        val dateMenu = send(chat, "1")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("ana", dateMenu.session.professional)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
        completeBookingFromDateMenu(chat)
    }

    // --- 1. Com Carol elegível: mantém Ana oculta e excludedProfessionalIds == ["ana"] ---

    @Test fun `keeps Ana excluded with Carol when Bia becomes inactive in DATE`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-keep-date-deact"
        reachBiaStep(chat, Step.DATE, withCarol = true)
        mutateBia(unlink = false)

        val rebuilt = send(chat, "1")
        assertKeepsAnaExcludedWithCarol(chat, rebuilt, "Esse profissional não está mais disponível. Escolha outro:")
    }

    @Test fun `keeps Ana excluded with Carol when Bia is unlinked in TIME`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-keep-time-unlink"
        reachBiaStep(chat, Step.TIME, withCarol = true)
        mutateBia(unlink = true)

        val rebuilt = send(chat, "1")
        assertKeepsAnaExcludedWithCarol(chat, rebuilt, "Esse profissional não está mais disponível. Escolha outro:")
    }

    @Test fun `keeps Ana excluded with Carol when Bia becomes inactive in REVIEW confirm`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-keep-confirm-deact"
        reachBiaStep(chat, Step.REVIEW, withCarol = true)
        mutateBia(unlink = false)

        val rebuilt = send(chat, "1")
        assertKeepsAnaExcludedWithCarol(
            chat,
            rebuilt,
            "O profissional mudou ou não está mais disponível. Escolha novamente antes de confirmar.",
        )
    }

    @Test fun `keeps Ana excluded with Carol when Bia is unlinked in REVIEW confirm`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-keep-confirm-unlink"
        reachBiaStep(chat, Step.REVIEW, withCarol = true)
        mutateBia(unlink = true)

        val rebuilt = send(chat, "1")
        assertKeepsAnaExcludedWithCarol(
            chat,
            rebuilt,
            "O profissional mudou ou não está mais disponível. Escolha novamente antes de confirmar.",
        )
    }

    @Test fun `keeps Ana excluded with Carol when Bia becomes inactive on REVIEW correct`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-keep-review-correct"
        reachBiaStep(chat, Step.REVIEW, withCarol = true)
        mutateBia(unlink = false)

        val rebuilt = send(chat, "2")
        assertKeepsAnaExcludedWithCarol(
            chat,
            rebuilt,
            "Esse profissional não está mais disponível. Escolha outro:",
        )
    }

    @Test fun `keeps Ana excluded with Carol when Bia is unlinked on REVIEW undelivered`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-keep-review-undelivered"
        val review = reachBiaStep(chat, Step.REVIEW, withCarol = true, preservePendingPrompt = true)
        failDelivery(review.outboxId)
        mutateBia(unlink = true)

        val rebuilt = send(chat, "1", preservePendingPrompt = true)
        assertKeepsAnaExcludedWithCarol(
            chat,
            rebuilt,
            "Esse profissional não está mais disponível. Escolha outro:",
        )
    }

    // --- 2. Sem Carol e Ana ainda sem vaga: retorna Step.START com "Nenhum dia disponível nos próximos 7 dias." ---

    @Test fun `returns no days in next 7 days when Bia becomes inactive in DATE without Carol`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-nodays-date"
        reachBiaStep(chat, Step.DATE, withCarol = false)
        mutateBia(unlink = false)

        val result = send(chat, "1")
        assertNoDaysInNext7Days(chat, result, "Esse profissional não está mais disponível.")
    }

    @Test fun `returns no days in next 7 days when Bia is unlinked in TIME without Carol`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-nodays-time"
        reachBiaStep(chat, Step.TIME, withCarol = false)
        mutateBia(unlink = true)

        val result = send(chat, "1")
        assertNoDaysInNext7Days(chat, result, "Esse profissional não está mais disponível.")
    }

    @Test fun `returns no days in next 7 days when Bia becomes inactive in REVIEW confirm without Carol`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-nodays-confirm-deact"
        reachBiaStep(chat, Step.REVIEW, withCarol = false)
        mutateBia(unlink = false)

        val result = send(chat, "1")
        assertNoDaysInNext7Days(chat, result, "O profissional mudou ou não está mais disponível.")
    }

    @Test fun `returns no days in next 7 days when Bia is unlinked in REVIEW confirm without Carol`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-nodays-confirm-unlink"
        reachBiaStep(chat, Step.REVIEW, withCarol = false)
        mutateBia(unlink = true)

        val result = send(chat, "1")
        assertNoDaysInNext7Days(chat, result, "O profissional mudou ou não está mais disponível.")
    }

    // --- 3. Sem Carol e Ana ganhando vaga por cancelamento: reabre Ana limpando excludedProfessionalIds ---

    @Test fun `reopens Ana and clears excludedProfessionalIds when Bia becomes inactive in DATE`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-date"
        reachBiaStep(chat, Step.DATE, withCarol = false)
        mutateBia(unlink = false)
        assertTrue(BookingStore(db).cancel(busyId))

        val result = send(chat, "1")
        assertReopensAna(chat, result, "Esse profissional não está mais disponível. Escolha outro:")
    }

    @Test fun `reopens Ana and clears excludedProfessionalIds when Bia is unlinked in TIME`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-time"
        reachBiaStep(chat, Step.TIME, withCarol = false)
        mutateBia(unlink = true)
        assertTrue(BookingStore(db).cancel(busyId))

        val result = send(chat, "1")
        assertReopensAna(chat, result, "Esse profissional não está mais disponível. Escolha outro:")
    }

    @Test fun `reopens Ana and clears excludedProfessionalIds when Bia becomes inactive in REVIEW confirm`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-confirm-deact"
        reachBiaStep(chat, Step.REVIEW, withCarol = false)
        mutateBia(unlink = false)
        assertTrue(BookingStore(db).cancel(busyId))

        val result = send(chat, "1")
        assertReopensAna(
            chat,
            result,
            "O profissional mudou ou não está mais disponível. Escolha novamente antes de confirmar.",
        )
    }

    @Test fun `reopens Ana and clears excludedProfessionalIds when Bia is unlinked in REVIEW confirm`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-confirm-unlink"
        reachBiaStep(chat, Step.REVIEW, withCarol = false)
        mutateBia(unlink = true)
        assertTrue(BookingStore(db).cancel(busyId))

        val result = send(chat, "1")
        assertReopensAna(
            chat,
            result,
            "O profissional mudou ou não está mais disponível. Escolha novamente antes de confirmar.",
        )
    }

    @Test fun `TimezoneUnavailable preserves Step DATE TIME and REVIEW without unavailable_professional_warning or menuRebuilt`() = runBlocking {
        val dao = db.dao()
        val service = ServiceEntity("corte-tz", "Corte TZ", 30, 4500L, active = true)
        val p1 = ProfessionalEntity("p1", "Paula", active = true)
        val p2 = ProfessionalEntity("p2", "Pedro", active = false)
        dao.saveService(service)
        dao.saveProfessional(p1)
        dao.saveProfessional(p2)
        dao.saveProfessionalService(ProfessionalServiceEntity("p1", "corte-tz"))
        dao.saveProfessionalService(ProfessionalServiceEntity("p2", "corte-tz"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-p1-wed", "p1", 3, 9 * 60, 18 * 60))
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "Invalid/Zone"))

        val serviceChoice = MenuChoice(
            service.id,
            service.name,
            org.json.JSONArray(listOf(service.id, service.name, service.durationMinutes, service.priceCents, service.active)).toString(),
            formatServiceDetail(service.priceCents, service.durationMinutes),
        )
        val p2Choice = MenuChoice(
            p2.id,
            p2.name,
            org.json.JSONArray(listOf(p2.id, p2.name, p2.active)).toString(),
        )
        val unavailableWarning = "Esse profissional não está mais disponível. Escolha outro:"

        data class TzCase(val step: Step, val menuKind: String, val items: List<MenuChoice>, val date: String?, val time: String?)
        val cases = listOf(
            TzCase(Step.DATE, "DATE", listOf(MenuChoice("2026-09-16", "Hoje 16/09", "2026-09-16")), date = null, time = null),
            TzCase(Step.TIME, "TIME", listOf(MenuChoice("09:30", "09:30", "2026-09-16")), date = "2026-09-16", time = null),
            TzCase(Step.REVIEW, "TIME", listOf(MenuChoice("09:30", "09:30", "2026-09-16")), date = "2026-09-16", time = "09:30"),
        )

        for (case in cases) {
            val chat = "chat-tz-unavail-${case.step.name.lowercase()}"
            dao.saveConversation(
                ConversationSessionEntity(
                    conversationId = chat,
                    clientId = "client",
                    step = case.step.name,
                    service = service.id,
                    professional = p2.id,
                    date = case.date,
                    time = case.time,
                    paused = false,
                    updatedAt = now,
                    bookingKey = "bk-${case.step.name.lowercase()}",
                    mode = ConversationMode.BOOK.name,
                ),
            )
            db.menus().save(
                MenuSnapshot(
                    kind = case.menuKind,
                    items = case.items,
                    service = serviceChoice,
                    professional = p2Choice,
                    rebuiltOutboxId = "prev-rebuilt",
                    outboxId = "prev-outbox",
                    excludedProfessionalIds = listOf("p1"),
                ).entity(chat, now),
            )

            val result = send(chat, "1")
            val reply = requireNotNull(result.reply)
            assertTrue("${case.step}: esperava erro de fuso; veio: $reply", reply.contains("Não consegui consultar os horários agora."))
            assertFalse("${case.step}: não deve prefixar unavailable_professional_warning; veio: $reply", reply.contains(unavailableWarning))
            assertFalse("${case.step}: não deve prefixar aviso de profissional alterado; veio: $reply", reply.contains("O profissional mudou"))
            assertEquals("${case.step}: deve preservar passo", case.step, result.session.step)
            assertEquals("${case.step}: deve preservar profissional", p2.id, result.session.professional)

            val afterSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
            assertEquals("${case.step}: menuRebuilt deve ser false", "prev-rebuilt", afterSnap.rebuiltOutboxId)
            assertEquals("${case.step}: outboxId não pode ser sobrescrito", "prev-outbox", afterSnap.outboxId)
            assertEquals("${case.step}: excludedProfessionalIds deve permanecer intacto", listOf("p1"), afterSnap.excludedProfessionalIds)
        }
    }
}
