package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PersistentConversationVoltar05110Test {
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
        dao.saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveClient(ClientEntity("other", "Carla", ""))
        dao.saveService(ServiceEntity("manicure", "Manicure", 30, 4500L))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessional(ProfessionalEntity("bia", "Bia"))
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "manicure"))
        dao.saveProfessionalService(ProfessionalServiceEntity("bia", "manicure"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        // Ana só trabalha quarta 09:00..10:00: com now=09:00, o único horário livre em 7 dias é 09:30..10:00.
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 10 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("wh-bia-wed", "bia", 3, 9 * 60, 18 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(
        chat: String,
        text: String,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult = PersistentConversationCoordinator(db).process(
        eventId = "v05110-${seq++}",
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

    /** Exclui Ana (sem vaga), avança com Bia até Step.DATE e retorna o ProcessResult de DATE. */
    private suspend fun reachDateWithBiaAfterExcludingAna(
        chat: String,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult {
        if (preservePendingPrompt) {
            deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId) // 1=Ana, 2=Bia, 3=Carol, 4=Qualquer
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId) // Ana sem vaga -> excluída
        } else {
            send(chat, "oi")
            send(chat, "1")
            send(chat, "1")
            send(chat, "1")
        }
        val excludedSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana"), excludedSnap.excludedProfessionalIds)
        assertEquals(listOf("bia", "carol", "qualquer"), excludedSnap.items.map { it.id })

        val dateMenu = send(chat, "1", preservePendingPrompt = preservePendingPrompt) // Seleciona Bia -> Step.DATE
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("bia", dateMenu.session.professional)
        val dateSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("DATE", dateSnap.kind)
        assertEquals(listOf("ana"), dateSnap.excludedProfessionalIds)
        assertTrue(dateSnap.hasBack)
        if (preservePendingPrompt) deliver(dateMenu.outboxId)
        return dateMenu
    }

    /** Exclui Ana e Carol (férias), avança com Bia até Step.DATE e retorna o ProcessResult de DATE. */
    private suspend fun reachDateWithBiaAfterExcludingAnaAndCarol(
        chat: String,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult {
        if (preservePendingPrompt) {
            deliver(send(chat, "oi", preservePendingPrompt = true).outboxId)
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId)
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId) // 1=Ana, 2=Bia, 3=Carol, 4=Qualquer
            deliver(send(chat, "1", preservePendingPrompt = true).outboxId) // Exclui Ana -> 1=Bia, 2=Carol, 3=Qualquer
            deliver(send(chat, "2", preservePendingPrompt = true).outboxId) // Exclui Carol -> 1=Bia, 2=Qualquer
        } else {
            send(chat, "oi")
            send(chat, "1")
            send(chat, "1")
            send(chat, "1")
            send(chat, "2")
        }
        val excludedSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "carol"), excludedSnap.excludedProfessionalIds)
        assertEquals(listOf("bia", "qualquer"), excludedSnap.items.map { it.id })

        val dateMenu = send(chat, "1", preservePendingPrompt = preservePendingPrompt) // Seleciona Bia -> Step.DATE
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("bia", dateMenu.session.professional)
        val dateSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "carol"), dateSnap.excludedProfessionalIds)
        if (preservePendingPrompt) deliver(dateMenu.outboxId)
        return dateMenu
    }

    // --- 1. Negativo: voltar de DATE mantém Ana excluída quando Bia/Carol seguem ativas ---

    @Test fun `voltar and back option number keep Ana excluded when returning from DATE`() = runBlocking {
        occupyAnaOnlySlot()

        // Caminho A: texto "voltar".
        val chatText = "chat-voltar-neg-text"
        reachDateWithBiaAfterExcludingAna(chatText)
        val backText = send(chatText, "voltar")
        assertEquals(Step.PROFESSIONAL, backText.session.step)
        assertNull(backText.session.professional)
        assertFalse(backText.unrecognizedInput)
        val replyText = requireNotNull(backText.reply)
        assertFalse("Ana não pode reaparecer ao voltar:\n$replyText", replyText.contains("Ana"))
        assertTrue(replyText, replyText.contains("1️⃣ Bia"))
        assertTrue(replyText, replyText.contains("2️⃣ Carol"))
        assertTrue(replyText, replyText.contains("3️⃣ Qualquer disponível"))
        val snapText = requireNotNull(MenuSnapshot.read(db.menus().get(chatText)))
        assertEquals("PROFESSIONALS", snapText.kind)
        assertEquals(listOf("bia", "carol", "qualquer"), snapText.items.map { it.id })
        assertEquals(listOf("ana"), snapText.excludedProfessionalIds)
        assertEquals(backText.outboxId, snapText.rebuiltOutboxId)

        // Caminho B: variante menusOnly = true usando o número de "Voltar".
        val chatNum = "chat-voltar-neg-num"
        reachDateWithBiaAfterExcludingAna(chatNum)
        val backNumber = requireNotNull(MenuSnapshot.read(db.menus().get(chatNum))?.backOptionNumber())
        assertEquals(2, backNumber)
        val backByNum = send(chatNum, backNumber.toString())
        assertEquals(Step.PROFESSIONAL, backByNum.session.step)
        assertNull(backByNum.session.professional)
        assertFalse(backByNum.unrecognizedInput)
        val replyNum = requireNotNull(backByNum.reply)
        assertFalse("Ana não pode reaparecer pelo número de Voltar:\n$replyNum", replyNum.contains("Ana"))
        assertTrue(replyNum, replyNum.contains("1️⃣ Bia"))
        assertTrue(replyNum, replyNum.contains("2️⃣ Carol"))
        assertTrue(replyNum, replyNum.contains("3️⃣ Qualquer disponível"))
        val snapNum = requireNotNull(MenuSnapshot.read(db.menus().get(chatNum)))
        assertEquals(listOf("bia", "carol", "qualquer"), snapNum.items.map { it.id })
        assertEquals(listOf("ana"), snapNum.excludedProfessionalIds)
        assertEquals(backByNum.outboxId, snapNum.rebuiltOutboxId)
    }

    @Test fun `voltar and back option number keep Ana excluded even after Ana regains slot while Bia stays active`() = runBlocking {
        // Caminho A: texto "voltar".
        val busyText = occupyAnaOnlySlot()
        val chatText = "chat-voltar-neg-reopen-text"
        reachDateWithBiaAfterExcludingAna(chatText)
        assertTrue(BookingStore(db).cancel(busyText))

        val backText = send(chatText, "voltar")
        assertEquals(Step.PROFESSIONAL, backText.session.step)
        assertFalse(backText.reply!!, backText.reply!!.contains("Ana"))
        val snapText = requireNotNull(MenuSnapshot.read(db.menus().get(chatText)))
        assertEquals(listOf("bia", "carol", "qualquer"), snapText.items.map { it.id })
        assertEquals(listOf("ana"), snapText.excludedProfessionalIds)

        // Caminho B: número de "Voltar" com menusOnly = true.
        val busyNum = occupyAnaOnlySlot()
        val chatNum = "chat-voltar-neg-reopen-num"
        reachDateWithBiaAfterExcludingAna(chatNum)
        assertTrue(BookingStore(db).cancel(busyNum))
        val backNumber = requireNotNull(MenuSnapshot.read(db.menus().get(chatNum))?.backOptionNumber())

        val backByNum = send(chatNum, backNumber.toString())
        assertEquals(Step.PROFESSIONAL, backByNum.session.step)
        assertFalse(backByNum.reply!!, backByNum.reply!!.contains("Ana"))
        val snapNum = requireNotNull(MenuSnapshot.read(db.menus().get(chatNum)))
        assertEquals(listOf("bia", "carol", "qualquer"), snapNum.items.map { it.id })
        assertEquals(listOf("ana"), snapNum.excludedProfessionalIds)
    }

    // --- 2. Positivo: Bia desativada/desvinculada + Ana ganha vaga -> reabre seletivamente ---

    @Test fun `voltar from DATE selectively reopens Ana keeping blocked Carol excluded when Bia is deactivated`() = runBlocking {
        db.dao().saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-voltar-pos-deact"
        reachDateWithBiaAfterExcludingAnaAndCarol(chat, preservePendingPrompt = true)

        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, "voltar", preservePendingPrompt = true)
        assertEquals(Step.PROFESSIONAL, reopened.session.step)
        assertNull(reopened.session.professional)
        assertFalse(reopened.unrecognizedInput)
        val reply = requireNotNull(reopened.reply)
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        assertFalse(reply, reply.contains("Carol"))
        assertFalse(reply, reply.contains("Nenhum profissional disponível no momento."))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertEquals(listOf("carol"), snap.excludedProfessionalIds)
        assertNotNull(snap.rebuiltOutboxId)
        assertEquals(reopened.outboxId, snap.rebuiltOutboxId)

        // Rajada antes da entrega do menu reconstruído não seleciona Ana silenciosamente.
        val blockedBurst = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.PROFESSIONAL, blockedBurst.session.step)
        assertNull(blockedBurst.reply)
        assertEquals(reopened.outboxId, blockedBurst.outboxId)

        deliver(reopened.outboxId)
        val dateWithAna = send(chat, "1", preservePendingPrompt = true)
        assertEquals(Step.DATE, dateWithAna.session.step)
        assertEquals("ana", dateWithAna.session.professional)
    }

    @Test fun `back option number from DATE selectively reopens Ana keeping blocked Carol excluded when Bia is unlinked`() = runBlocking {
        db.dao().saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        val busyId = occupyAnaOnlySlot()
        val chat = "chat-voltar-pos-unlink-num"
        reachDateWithBiaAfterExcludingAnaAndCarol(chat)

        val backNumber = requireNotNull(MenuSnapshot.read(db.menus().get(chat))?.backOptionNumber())
        assertEquals(2, backNumber)
        replaceServicesForProfessional(db, "bia", emptyList())
        assertTrue(BookingStore(db).cancel(busyId))

        val reopened = send(chat, backNumber.toString())
        assertEquals(Step.PROFESSIONAL, reopened.session.step)
        assertNull(reopened.session.professional)
        assertFalse(reopened.unrecognizedInput)
        val reply = requireNotNull(reopened.reply)
        assertTrue(reply, reply.contains("1️⃣ Ana"))
        assertTrue(reply, reply.contains("2️⃣ Qualquer disponível"))
        assertFalse(reply, reply.contains("Bia"))
        assertFalse(reply, reply.contains("Carol"))

        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals("PROFESSIONALS", snap.kind)
        assertEquals(listOf("ana", "qualquer"), snap.items.map { it.id })
        assertEquals(listOf("carol"), snap.excludedProfessionalIds)
        assertNotNull(snap.rebuiltOutboxId)
        assertEquals(reopened.outboxId, snap.rebuiltOutboxId)
    }

    @Test fun `voltar and back option number return to START when Bia is removed and nobody has slots in 7 days`() = runBlocking {
        db.dao().saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        occupyAnaOnlySlot()

        // Caminho A: Bia desativada + texto "voltar".
        val chatDeact = "chat-voltar-nodays-deact"
        reachDateWithBiaAfterExcludingAnaAndCarol(chatDeact)
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = false))

        val resDeact = send(chatDeact, "voltar")
        assertEquals(Step.START, resDeact.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatDeact)?.kind)
        assertFalse(resDeact.unrecognizedInput)
        assertTrue(resDeact.reply!!, resDeact.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))
        assertFalse(resDeact.reply!!, resDeact.reply!!.contains("Nenhum profissional disponível no momento."))

        // Caminho B: Bia desvinculada + número de "Voltar".
        db.dao().saveProfessional(ProfessionalEntity("bia", "Bia", active = true))
        val chatUnlink = "chat-voltar-nodays-unlink"
        reachDateWithBiaAfterExcludingAnaAndCarol(chatUnlink)
        val backNumber = requireNotNull(MenuSnapshot.read(db.menus().get(chatUnlink))?.backOptionNumber())
        replaceServicesForProfessional(db, "bia", emptyList())

        val resUnlink = send(chatUnlink, backNumber.toString())
        assertEquals(Step.START, resUnlink.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get(chatUnlink)?.kind)
        assertFalse(resUnlink.unrecognizedInput)
        assertTrue(resUnlink.reply!!, resUnlink.reply!!.contains("Nenhum dia disponível nos próximos 7 dias."))
        assertFalse(resUnlink.reply!!, resUnlink.reply!!.contains("Nenhum profissional disponível no momento."))
    }
}
