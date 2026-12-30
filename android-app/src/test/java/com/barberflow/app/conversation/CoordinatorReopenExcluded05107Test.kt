package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.replaceServicesForProfessional
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.SendResult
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
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoordinatorReopenExcluded05107Test {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val dayMs = 24 * 60 * minute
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
        eventId = "r05107-${seq++}",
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

    /** Leva a conversa ao menu fallback em Step.PROFESSIONAL com Ana excluída e [bia, qualquer] visíveis. */
    private suspend fun reachExcludedAnaMenu(chat: String, preservePendingPrompt: Boolean = false): ProcessResult {
        if (preservePendingPrompt) {
            deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId) // Manicure -> 1=Ana, 2=Bia, 3=Qualquer
        } else {
            send(chat, "oi")
            send(chat, "1")
            send(chat, "1")
        }
        val fallback = send(chat, "1", preservePendingPrompt = preservePendingPrompt) // Escolhe Ana sem vaga -> excluída
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)
        assertEquals(listOf("bia", "qualquer"), snap.items.map { it.id })
        return fallback
    }

    private suspend fun completeBookingFromDateMenu(chat: String, preservePendingPrompt: Boolean = false) {
        val timeMenu = send(chat, "1", preservePendingPrompt = preservePendingPrompt)
        assertEquals(Step.TIME, timeMenu.session.step)
        assertTrue(timeMenu.reply!!.contains("1️⃣ 09:30"))
        if (preservePendingPrompt) deliver(timeMenu.outboxId)

        val review = send(chat, "1", preservePendingPrompt = preservePendingPrompt)
        assertEquals(Step.REVIEW, review.session.step)
        if (preservePendingPrompt) deliver(review.outboxId)

        val confirmed = send(chat, "1", preservePendingPrompt = preservePendingPrompt)
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val booking = requireNotNull(db.dao().appointment(requireNotNull(confirmed.bookingId)))
        assertEquals("ana", booking.professionalId)
        assertEquals("manicure", booking.serviceId)
        assertEquals(now + 30 * minute, booking.startsAtEpochMs)
    }

    // --- 1. Ana excluída sem vaga + Bia desativada/desvinculada + Ana ganha vaga por cancelamento ---

    @Test fun `reopens Ana when Bia is deactivated and client picks unavailable option 1`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-opt1-deact"
        reachExcludedAnaMenu(chat)

        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, "1")
        assertEquals(Step.PROFESSIONAL, reopened.session.step)
        assertNull(reopened.session.professional)
        assertFalse(reopened.unrecognizedInput)
        val reply = requireNotNull(reopened.reply)
        assertTrue(reply, reply.contains("Esse profissional mudou ou não está disponível."))
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())
        assertEquals(reopened.outboxId, snap.rebuiltOutboxId)

        val dateMenu = send(chat, "1")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("ana", dateMenu.session.professional)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
        completeBookingFromDateMenu(chat)
    }

    @Test fun `reopens Ana when Bia is unlinked from service and client picks unavailable option 1`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-opt1-unlink"
        reachExcludedAnaMenu(chat)

        replaceServicesForProfessional(db, "bia", emptyList())
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, "1")
        assertEquals(Step.PROFESSIONAL, reopened.session.step)
        assertFalse(reopened.unrecognizedInput)
        val reply = requireNotNull(reopened.reply)
        assertTrue(reply, reply.contains("Esse profissional mudou ou não está disponível."))
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())

        val dateMenu = send(chat, "1")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("ana", dateMenu.session.professional)
        completeBookingFromDateMenu(chat)
    }

    @Test fun `reopens Ana and advances to DATE when Bia is deactivated and client picks qualquer option`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-any-deact"
        reachExcludedAnaMenu(chat)

        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        assertTrue(BookingStore(db).cancel(busyId))

        // Opção 2 do menu [1=Bia, 2=Qualquer disponível] seleciona ANY_PROFESSIONAL_CHOICE ("qualquer").
        val dateMenu = send(chat, "2")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("qualquer", dateMenu.session.professional)
        assertFalse(dateMenu.unrecognizedInput)
        val reply = requireNotNull(dateMenu.reply)
        assertTrue(reply, reply.contains("1️⃣ Hoje 16/09"))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))
        assertFalse(reply, reply.contains("Esse profissional mudou"))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", snap.kind)
        assertTrue(snap.excludedProfessionalIds.isEmpty())

        completeBookingFromDateMenu(chat)
    }

    @Test fun `reopens Ana and advances to DATE when Bia is unlinked and client picks qualquer option`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-any-unlink"
        reachExcludedAnaMenu(chat)

        replaceServicesForProfessional(db, "bia", emptyList())
        assertTrue(BookingStore(db).cancel(busyId))

        val dateMenu = send(chat, "2")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("qualquer", dateMenu.session.professional)
        assertFalse(dateMenu.unrecognizedInput)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
        assertFalse(dateMenu.reply!!.contains("Nenhum profissional disponível no momento."))

        completeBookingFromDateMenu(chat)
    }

    @Test fun `reopens Ana on invalid text including literal qualquer and guards burst race until delivered`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-invalid"
        val fallback = reachExcludedAnaMenu(chat, preservePendingPrompt = true)
        deliver(fallback.outboxId)

        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        assertTrue(BookingStore(db).cancel(busyId))

        val retry = send(chat, "qualquer", preservePendingPrompt = true)
        assertEquals(Step.PROFESSIONAL, retry.session.step)
        assertTrue(retry.unrecognizedInput)
        val reply = requireNotNull(retry.reply)
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())
        assertEquals(retry.outboxId, snap.rebuiltOutboxId)

        // Enquanto a lista reconstruída ainda está PENDING, rajada "1" não remapeia silenciosamente para Ana.
        val blockedBurst = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.PROFESSIONAL, blockedBurst.session.step)
        assertNull(blockedBurst.reply)
        assertEquals(retry.outboxId, blockedBurst.outboxId)

        deliver(retry.outboxId)
        val dateMenu = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("ana", dateMenu.session.professional)
        deliver(dateMenu.outboxId)
        completeBookingFromDateMenu(chat, preservePendingPrompt = true)
    }

    @Test fun `reopens Ana on menuUndelivered when Bia is deactivated or unlinked and Ana regains slot`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-reopen-undelivered"
        val fallback = reachExcludedAnaMenu(chat, preservePendingPrompt = true)
        failDelivery(fallback.outboxId)

        replaceServicesForProfessional(db, "bia", emptyList())
        assertTrue(BookingStore(db).cancel(busyId))

        val resent = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.PROFESSIONAL, resent.session.step)
        assertNull(resent.session.professional)
        assertFalse(resent.unrecognizedInput)
        val reply = requireNotNull(resent.reply)
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())
        assertEquals(resent.outboxId, snap.rebuiltOutboxId)

        deliver(resent.outboxId)
        val dateMenu = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("ana", dateMenu.session.professional)
        deliver(dateMenu.outboxId)
        completeBookingFromDateMenu(chat, preservePendingPrompt = true)
    }

    // --- 2. Ana excluída sem vaga + Bia desativada/desvinculada + Ana segue sem vaga nos próximos 7 dias ---

    @Test fun `returns no days in next 7 days when Ana still has no free slots and Bia is deactivated across all paths`() = runBlocking {
        occupyAnaOnlySlot()

        // Caminho A: cliente responde "1" (Bia desativada).
        val chatOpt1 = "chat-nodays-opt1"
        reachExcludedAnaMenu(chatOpt1)
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resOpt1 = send(chatOpt1, "1")
        assertEquals(Step.START, resOpt1.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatOpt1)?.kind)
        assertFalse(resOpt1.unrecognizedInput)
        assertTrue(resOpt1.reply!!, resOpt1.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))
        assertFalse(resOpt1.reply!!, resOpt1.reply!!.contains("Nenhum profissional disponível no momento."))

        // Caminho B: cliente responde "2" (Qualquer disponível) com Bia desvinculada.
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = true))
        val chatAny = "chat-nodays-any"
        reachExcludedAnaMenu(chatAny)
        replaceServicesForProfessional(db, "bia", emptyList())
        val resAny = send(chatAny, "2")
        assertEquals(Step.START, resAny.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatAny)?.kind)
        assertFalse(resAny.unrecognizedInput)
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            resAny.reply,
        )

        // Caminho C: texto inválido ("abc") com Bia desativada.
        db.dao().saveProfessionalService(ProfessionalServiceEntity("bia", "manicure"))
        val chatInvalid = "chat-nodays-invalid"
        reachExcludedAnaMenu(chatInvalid)
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resInvalid = send(chatInvalid, "abc")
        assertEquals(Step.START, resInvalid.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatInvalid)?.kind)
        assertFalse(resInvalid.unrecognizedInput)
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            resInvalid.reply,
        )

        // Caminho D: menuUndelivered com Bia desativada.
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = true))
        val chatUndelivered = "chat-nodays-undelivered"
        val fallback = reachExcludedAnaMenu(chatUndelivered, preservePendingPrompt = true)
        failDelivery(fallback.outboxId)
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resUndelivered = send(chatUndelivered, "1", preservePendingPrompt = true)
        assertEquals(Step.START, resUndelivered.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatUndelivered)?.kind)
        assertFalse(resUndelivered.unrecognizedInput)
        assertEquals(
            "Nenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            resUndelivered.reply,
        )

        // Próxima mensagem após START reabre o menu principal limpo.
        val reopenedMain = send(chatUndelivered, "ok")
        assertEquals(Step.SERVICE, reopenedMain.session.step)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chatUndelivered))?.kind)
    }

    // --- 3. Ambas desativadas -> mantém "Nenhum profissional disponível no momento." ---

    @Test fun `returns no professional available when both Ana and Bia are deactivated across all paths`() = runBlocking {
        occupyAnaOnlySlot()

        // Caminho A: resposta "1" (Bia).
        val chatOpt1 = "chat-noprof-opt1"
        reachExcludedAnaMenu(chatOpt1)
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = false))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resOpt1 = send(chatOpt1, "1")
        assertEquals(Step.START, resOpt1.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatOpt1)?.kind)
        assertFalse(resOpt1.unrecognizedInput)
        assertTrue(resOpt1.reply!!, resOpt1.reply!!.contains("Nenhum profissional disponível no momento."))
        assertFalse(resOpt1.reply!!, resOpt1.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))

        // Caminho B: resposta "2" (Qualquer disponível).
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = true))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = true))
        val chatAny = "chat-noprof-any"
        reachExcludedAnaMenu(chatAny)
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = false))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resAny = send(chatAny, "2")
        assertEquals(Step.START, resAny.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatAny)?.kind)
        assertFalse(resAny.unrecognizedInput)
        assertTrue(resAny.reply!!, resAny.reply!!.contains("Nenhum profissional disponível no momento."))
        assertFalse(resAny.reply!!, resAny.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))

        // Caminho C: texto inválido ("abc").
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = true))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = true))
        val chatInvalid = "chat-noprof-invalid"
        reachExcludedAnaMenu(chatInvalid)
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = false))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resInvalid = send(chatInvalid, "abc")
        assertEquals(Step.START, resInvalid.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatInvalid)?.kind)
        assertFalse(resInvalid.unrecognizedInput)
        assertTrue(resInvalid.reply!!, resInvalid.reply!!.contains("Nenhum profissional disponível no momento."))
        assertFalse(resInvalid.reply!!, resInvalid.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))

        // Caminho D: menuUndelivered.
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = true))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = true))
        val chatUndelivered = "chat-noprof-undelivered"
        val fallback = reachExcludedAnaMenu(chatUndelivered, preservePendingPrompt = true)
        failDelivery(fallback.outboxId)
        db.dao().saveProfessional(ProfessionalEntity("ana", "Ana", active = false))
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        val resUndelivered = send(chatUndelivered, "1", preservePendingPrompt = true)
        assertEquals(Step.START, resUndelivered.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatUndelivered)?.kind)
        assertFalse(resUndelivered.unrecognizedInput)
        assertTrue(resUndelivered.reply!!, resUndelivered.reply!!.contains("Nenhum profissional disponível no momento."))
        assertFalse(resUndelivered.reply!!, resUndelivered.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))
    }

    // --- 4. Bordas: reabertura seletiva com múltiplas excluídas e paginação ---

    @Test fun `reopens only excluded professionals that regained free days keeping still-full ones excluded`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        dao.saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        val busyId = occupyAnaOnlySlot()

        val chat = "chat-selective-reopen"
        send(chat, "oi")
        send(chat, "1")
        send(chat, "1") // 1=Ana, 2=Bia, 3=Carol, 4=Qualquer
        assertEquals(Step.PROFESSIONAL, send(chat, "1").session.step) // Exclui Ana -> 1=Bia, 2=Carol, 3=Qualquer
        assertEquals(Step.PROFESSIONAL, send(chat, "2").session.step) // Exclui Carol -> 1=Bia, 2=Qualquer
        val beforeSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "carol"), beforeSnap.excludedProfessionalIds)
        assertEquals(listOf("bia", "qualquer"), beforeSnap.items.map { it.id })

        // Bia é desativada; apenas Ana ganha vaga por cancelamento, Carol continua sem vaga.
        dao.saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, "1")
        assertEquals(Step.PROFESSIONAL, reopened.session.step)
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertEquals(listOf("carol"), snap.excludedProfessionalIds)
        assertTrue(reopened.reply!!, reopened.reply!!.contains("1️⃣ Ana"))
        assertFalse("Carol segue sem vaga e deve permanecer excluída:\n${reopened.reply}", reopened.reply!!.contains("Carol"))
    }

    @Test fun `paginated Ver mais reopens Ana cleanly on page 0 when all remaining professionals are deactivated`() = runBlocking {
        val dao = db.dao()
        val busyId = occupyAnaOnlySlot()
        val extraIds = (1..10).map { "p%02d".format(Locale.ROOT, it) }
        for ((index, id) in extraIds.withIndex()) {
            dao.saveProfessional(ProfessionalEntity(id, "Prof %02d".format(Locale.ROOT, index + 1)))
            dao.saveProfessionalService(ProfessionalServiceEntity(id, "manicure"))
            dao.saveWorkingHours(WorkingHoursEntity("wh-$id-wed", id, 3, 9 * 60, 18 * 60))
        }

        val chat = "chat-paged-reopen"
        send(chat, "oi")
        send(chat, "1")
        send(chat, "1") // 1=Ana, 2=Bia, 3..=Prof 01..
        val fallback = send(chat, "1") // Exclui Ana -> página 0 com Bia + p01..p07 + 9 Ver mais + 10 Voltar
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        val page0Snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana"), page0Snap.excludedProfessionalIds)
        assertTrue(page0Snap.hasMore)
        assertEquals(9, page0Snap.moreOptionNumber())

        // Desativa Bia e todos os Prof 01..10 e libera vaga de Ana por cancelamento.
        dao.saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        for ((index, id) in extraIds.withIndex()) {
            dao.saveProfessional(ProfessionalEntity(id, "Prof %02d".format(Locale.ROOT, index + 1), active = false))
        }
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, "9")
        assertEquals(Step.PROFESSIONAL, reopened.session.step)
        assertFalse(reopened.unrecognizedInput)
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(0, snap.page)
        assertFalse(snap.hasMore)
        assertFalse(snap.hasPrevious)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())
        assertNotNull(snap.rebuiltOutboxId)
        assertTrue(reopened.reply!!, reopened.reply!!.contains("1️⃣ Ana"))
        assertFalse(reopened.reply!!, reopened.reply!!.contains("Nenhum profissional disponível no momento."))
    }
}
