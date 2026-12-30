package com.barberflow.app.messaging

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.conversation.MenuCopy
import com.barberflow.app.conversation.MenuSnapshot
import com.barberflow.app.conversation.OutboxDispatcher
import com.barberflow.app.conversation.PersistentConversationCoordinator
import com.barberflow.app.conversation.ProcessResult
import com.barberflow.app.conversation.Step
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.data.replaceServicesForProfessional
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
class PccZoneSnapshotFallback05113Test {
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
        eventId = "r05113-${seq++}",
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

    private suspend fun setTimezone(timezone: String) {
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = timezone))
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

    private suspend fun mutateBia(unlink: Boolean) {
        if (unlink) {
            replaceServicesForProfessional(db, "bia", emptyList())
        } else {
            db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        }
    }

    /** Leva até Step.PROFESSIONAL com Ana excluída e [bia, (carol,) qualquer] visíveis. */
    private suspend fun reachExcludedAnaMenu(
        chat: String,
        withCarol: Boolean,
        preservePendingPrompt: Boolean = false,
    ) {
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
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)
        val expectedItems = if (withCarol) listOf("bia", "carol", "qualquer") else listOf("bia", "qualquer")
        assertEquals(expectedItems, snap.items.map { it.id })
    }

    /** Entra em Step.DATE com businessZone() inválido durante dateMenu, deixando snapshot ACTIVE salvo. */
    private suspend fun reachDateStepWithActiveSnapshotAfterZoneFailure(
        chat: String,
        withCarol: Boolean,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult {
        reachExcludedAnaMenu(chat, withCarol = withCarol, preservePendingPrompt = preservePendingPrompt)
        setTimezone("Marte/Olimpo")
        val result = send(chat, "1", preservePendingPrompt = preservePendingPrompt)
        if (preservePendingPrompt) deliver(result.outboxId)
        assertEquals(Step.DATE, result.session.step)
        assertEquals("bia", result.session.professional)
        val reply = requireNotNull(result.reply)
        assertTrue(reply, reply.contains("Não consegui consultar os horários agora."))
        assertFalse(reply, reply.contains("fuso horário"))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("ACTIVE", snap.kind)
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)
        return result
    }

    /**
     * Leva até Step.DATE com snapshot DATE real (Ana excluída) e então avança apenas a linha da sessão
     * para Step.TIME (exatamente o estado gravado quando `timeMenu` sai cedo em `businessZone() == null`
     * sem substituir o snapshot `DATE` por `TIME`).
     *
     * Nota: dentro de uma única transação Room de `process()`, `Step.DATE` já retorna cedo em
     * `businessZone() == null` antes de chamar `timeMenu`; aqui reproduzimos diretamente o estado
     * divergente (`step = TIME`, `menu.kind = DATE`) para exercitar o ramo `timeSnapshot ?: menu`.
     */
    private suspend fun reachTimeStepWithDateSnapshot(
        chat: String,
        withCarol: Boolean,
        preservePendingPrompt: Boolean = false,
    ) {
        reachExcludedAnaMenu(chat, withCarol = withCarol, preservePendingPrompt = preservePendingPrompt)
        val dateMenu = send(chat, "1", preservePendingPrompt = preservePendingPrompt)
        if (preservePendingPrompt) deliver(dateMenu.outboxId)
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("DATE", db.menus().get(chat)?.kind)

        val savedSession = requireNotNull(db.dao().conversation(chat))
        db.dao().saveConversation(
            savedSession.copy(step = Step.TIME.name, date = "2026-09-16", time = null, updatedAt = now),
        )
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", snap.kind)
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)
    }

    private suspend fun assertKeepsAnaExcludedWithCarol(
        chat: String,
        result: ProcessResult,
        checkRebuiltOutbox: Boolean = false,
    ) {
        assertEquals(Step.PROFESSIONAL, result.session.step)
        assertNull(result.session.professional)
        assertNull(result.session.date)
        assertNull(result.session.time)
        assertFalse(result.unrecognizedInput)
        val reply = requireNotNull(result.reply)
        assertTrue(reply, reply.contains("Esse profissional não está mais disponível. Escolha outro:"))
        assertTrue(reply, reply.contains("1️⃣ Carol"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Ana"))
        assertFalse(reply, reply.contains("Bia"))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("carol", "qualquer"), snap.items.map { it.id })
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)
        if (checkRebuiltOutbox) {
            assertEquals(result.outboxId, snap.rebuiltOutboxId)
        }
    }

    private suspend fun assertNoDaysInNext7Days(chat: String, result: ProcessResult) {
        assertEquals(Step.START, result.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chat)?.kind)
        assertFalse(result.unrecognizedInput)
        val expectedReply =
            "Esse profissional não está mais disponível.\n\nNenhum dia disponível nos próximos 7 dias.\n\n" +
                "2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal"
        assertEquals(expectedReply, result.reply)
    }

    private suspend fun assertReopensAnaAndBooks(chat: String, result: ProcessResult) {
        assertEquals(Step.PROFESSIONAL, result.session.step)
        assertNull(result.session.professional)
        assertNull(result.session.date)
        assertNull(result.session.time)
        assertFalse(result.unrecognizedInput)
        val reply = requireNotNull(result.reply)
        assertTrue(reply, reply.contains("Esse profissional não está mais disponível. Escolha outro:"))
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertTrue(snap.excludedProfessionalIds.isEmpty())

        val dateMenu = send(chat, "1")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("ana", dateMenu.session.professional)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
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

    // --- 1. dateSnapshot ?: menu (Step.DATE com snapshot ACTIVE ou TIME após falha transitória de fuso) ---

    @Test fun `dateSnapshot fallback preserves excluded Ana with Carol when dateMenu failed on invalid zone`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-date-active-carol"
        reachDateStepWithActiveSnapshotAfterZoneFailure(chat, withCarol = true, preservePendingPrompt = true)

        setTimezone("America/Sao_Paulo")
        mutateBia(unlink = false)

        val rebuilt = send(chat, "1", preservePendingPrompt = true)
        assertKeepsAnaExcludedWithCarol(chat, rebuilt, checkRebuiltOutbox = true)
    }

    @Test fun `dateSnapshot fallback returns no days when Bia is deactivated after dateMenu zone failure without Carol`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-date-active-nodays"
        reachDateStepWithActiveSnapshotAfterZoneFailure(chat, withCarol = false)

        setTimezone("America/Sao_Paulo")
        mutateBia(unlink = false)

        val result = send(chat, "1")
        assertNoDaysInNext7Days(chat, result)
    }

    @Test fun `dateSnapshot fallback keeps conversation safe without offering Ana while zone stays invalid`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-date-active-still-invalid"
        reachDateStepWithActiveSnapshotAfterZoneFailure(chat, withCarol = false)

        mutateBia(unlink = false)

        val stillInvalid = send(chat, "1")
        assertEquals(Step.DATE, stillInvalid.session.step)
        val reply = requireNotNull(stillInvalid.reply)
        assertTrue(reply, reply.contains("Não consegui consultar os horários agora."))
        assertFalse(reply, reply.contains("Ana"))
        assertFalse(reply, reply.contains("Qualquer disponível"))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("ACTIVE", snap.kind)
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)

        // Quando o fuso se recupera, o snapshot ACTIVE preservado segue decidindo corretamente.
        setTimezone("America/Sao_Paulo")
        val recovered = send(chat, "1")
        assertNoDaysInNext7Days(chat, recovered)
    }

    @Test fun `dateSnapshot fallback preserves excluded Ana from TIME snapshot when voltar hits invalid zone`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-date-time-back-carol"
        reachExcludedAnaMenu(chat, withCarol = true)
        assertEquals(Step.DATE, send(chat, "1").session.step)
        val timeMenu = send(chat, "1")
        assertEquals(Step.TIME, timeMenu.session.step)
        assertEquals("TIME", db.menus().get(chat)?.kind)

        setTimezone("Marte/Olimpo")
        val failedBack = send(chat, "voltar")
        assertEquals(Step.DATE, failedBack.session.step)
        assertTrue(failedBack.reply!!.contains("Não consegui consultar os horários agora."))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("TIME", snap.kind)
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)

        setTimezone("America/Sao_Paulo")
        mutateBia(unlink = true)

        val rebuilt = send(chat, "1")
        assertKeepsAnaExcludedWithCarol(chat, rebuilt)
    }

    // --- 2. timeSnapshot ?: menu (Step.TIME com snapshot DATE após falha transitória de fuso) ---

    @Test fun `timeSnapshot fallback preserves excluded Ana with Carol when DATE snapshot remains in TIME`() = runBlocking {
        occupyAnaOnlySlot()
        addCarol()
        val chat = "chat-time-date-carol"
        reachTimeStepWithDateSnapshot(chat, withCarol = true, preservePendingPrompt = true)

        mutateBia(unlink = true)

        val rebuilt = send(chat, "1", preservePendingPrompt = true)
        assertKeepsAnaExcludedWithCarol(chat, rebuilt, checkRebuiltOutbox = true)
    }

    @Test fun `timeSnapshot fallback returns no days when Bia is unlinked with DATE snapshot in TIME without Carol`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-time-date-nodays"
        reachTimeStepWithDateSnapshot(chat, withCarol = false)

        mutateBia(unlink = true)

        val result = send(chat, "1")
        assertNoDaysInNext7Days(chat, result)
    }

    @Test fun `timeSnapshot fallback keeps conversation safe without offering Ana while zone stays invalid`() = runBlocking {
        occupyAnaOnlySlot()
        val chat = "chat-time-date-still-invalid"
        reachTimeStepWithDateSnapshot(chat, withCarol = false)

        setTimezone("Marte/Olimpo")
        mutateBia(unlink = true)

        val stillInvalid = send(chat, "1")
        assertEquals(Step.TIME, stillInvalid.session.step)
        val reply = requireNotNull(stillInvalid.reply)
        assertTrue(reply, reply.contains("Não consegui consultar os horários agora."))
        assertFalse(reply, reply.contains("Ana"))
        assertFalse(reply, reply.contains("Qualquer disponível"))
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", snap.kind)
        assertEquals(listOf("ana"), snap.excludedProfessionalIds)

        // Quando o fuso se recupera, o snapshot DATE preservado segue decidindo corretamente.
        setTimezone("America/Sao_Paulo")
        val recovered = send(chat, "1")
        assertNoDaysInNext7Days(chat, recovered)
    }

    @Test fun `timeSnapshot fallback reopens Ana when slot frees up with DATE snapshot in TIME`() = runBlocking {
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-time-date-reopen"
        reachTimeStepWithDateSnapshot(chat, withCarol = false)

        mutateBia(unlink = false)
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, "1")
        assertReopensAnaAndBooks(chat, reopened)
    }

    // --- 3. Contrato de fuso vazio vs inválido (alinhado com BookingStoreTest:512 e LoteDConversationTest:66) ---

    @Test fun `blank timezone still falls back to Sao Paulo while non-blank invalid zone stays refused`() = runBlocking {
        val aptStart = now + 60 * minute
        db.dao().insertAppointment(
            AppointmentEntity("apt-tz-05113", "client", "ana", "manicure", aptStart, aptStart + 30 * minute, "CONFIRMED"),
        )

        for ((idx, tz) in listOf("", "   ").withIndex()) {
            setTimezone(tz)
            val result = send("chat-tz-blank-$idx", "agendamentos")
            assertEquals(Step.SERVICE, result.session.step)
            val reply = requireNotNull(result.reply)
            assertTrue(reply, reply.contains("16/09/2026"))
            assertFalse(reply, reply.contains("Não consegui consultar os horários agora."))
            assertFalse(reply, reply.contains("fuso horário"))
        }

        setTimezone("Marte/Olimpo")
        val invalid = send("chat-tz-invalid-05113", "agendamentos")
        val expected = "Não consegui consultar os horários agora. ${MenuCopy.helpHint(true)}${MenuCopy.menusFooter(true)}"
        assertEquals(expected, invalid.reply)
        assertFalse(invalid.reply!!.contains("16/09/2026"))
        assertFalse(invalid.reply!!.contains("fuso horário"))
    }
}
