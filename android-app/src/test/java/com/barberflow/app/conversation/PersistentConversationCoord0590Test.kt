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
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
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
class PersistentConversationCoord0590Test {
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli() // quarta 09:00 America/Sao_Paulo
    private val minute = 60_000L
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
    }

    @After fun tearDown() {
        db.close()
    }

    private suspend fun send(
        chat: String,
        text: String,
        at: Long = now,
        preservePendingPrompt: Boolean = false,
    ): ProcessResult = PersistentConversationCoordinator(db).process(
        eventId = "c0590-${seq++}",
        conversationId = chat,
        clientId = "client",
        text = text,
        now = at,
        preservePendingPrompt = preservePendingPrompt,
    )

    private suspend fun seedServicesAndOneProfessional(count: Int) {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("prof-01", "Prof 01", active = true))
        dao.saveWorkingHours(WorkingHoursEntity("wh-prof-01", "prof-01", 3, 9 * 60, 18 * 60))
        for (i in 1..count) {
            val code = "%02d".format(Locale.ROOT, i)
            dao.saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000L, active = true))
            dao.saveProfessionalService(ProfessionalServiceEntity("prof-01", "svc-$code"))
        }
    }

    private suspend fun seedOneServiceAndProfessionals(count: Int) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("svc-01", "Serviço 01", 30, 3000L, active = true))
        for (i in 1..count) {
            val code = "%02d".format(Locale.ROOT, i)
            dao.saveProfessional(ProfessionalEntity("prof-$code", "Prof $code", active = true))
            dao.saveProfessionalService(ProfessionalServiceEntity("prof-$code", "svc-01"))
            dao.saveWorkingHours(WorkingHoursEntity("wh-prof-$code", "prof-$code", 3, 9 * 60, 18 * 60))
        }
    }

    private suspend fun seedAppointments(count: Int, stepMinutes: Long = 60L) {
        val dao = db.dao()
        dao.saveService(ServiceEntity("svc-01", "Serviço 01", 30, 3000L, active = true))
        dao.saveProfessional(ProfessionalEntity("prof-01", "Prof 01", active = true))
        dao.saveProfessionalService(ProfessionalServiceEntity("prof-01", "svc-01"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-prof-01", "prof-01", 3, 9 * 60, 18 * 60))
        for (i in 1..count) {
            val code = "%02d".format(Locale.ROOT, i)
            val start = now + i * stepMinutes * minute
            dao.insertAppointment(
                AppointmentEntity("bk-$code", "client", "prof-01", "svc-01", start, start + 30 * minute, "CONFIRMED"),
            )
        }
    }

    private suspend fun assertMainMenu(chat: String, result: ProcessResult) {
        assertEquals(Step.SERVICE, result.session.step)
        assertFalse(result.unrecognizedInput)
        assertEquals("MAIN", MenuSnapshot.read(db.menus().get(chat))?.kind)
        val reply = requireNotNull(result.reply)
        assertTrue(reply.contains("1️⃣ *Agendar horário*"))
        assertTrue(reply.contains("2️⃣ *Consultar ou alterar agendamento*"))
        assertTrue(reply.contains("3️⃣ *Falar com atendente*"))
        assertFalse(reply.contains("Qual serviço"))
        assertFalse(reply.contains("Não entendi"))
    }

    @Test fun `resume with greeting intent or number shows main menu without unrecognizedInput and keeps shortcuts`() = runBlocking {
        seedServicesAndOneProfessional(1)
        val coordinator = PersistentConversationCoordinator(db)
        val resumeAt = now + 5 * minute

        for ((index, phrase) in listOf("Bom dia", "Olá, quero cancelar", "1").withIndex()) {
            val chat = "chat-resume-$index"
            assertEquals(Step.HUMAN, send(chat, "atendente").session.step)
            assertTrue(coordinator.resume(chat, resumeAt))
            assertEquals("SERVICE", db.dao().conversation(chat)?.step)
            assertNull(db.menus().get(chat))

            val firstAfterResume = send(chat, phrase, at = resumeAt)
            assertMainMenu(chat, firstAfterResume)

            // Após receber o Menu Principal, "1" abre a lista de serviços normalmente.
            val services = send(chat, "1", at = resumeAt)
            assertEquals(Step.SERVICE, services.session.step)
            assertEquals("SERVICES", MenuSnapshot.read(db.menus().get(chat))?.kind)
        }

        // Atalhos globais continuam valendo imediatamente após resume() com menu == null.
        assertFalse(coordinator.resume("chat-resume-human", resumeAt))
        send("chat-resume-human", "atendente")
        assertTrue(coordinator.resume("chat-resume-human", resumeAt))
        assertEquals(Step.HUMAN, send("chat-resume-human", "atendente", at = resumeAt).session.step)

        send("chat-resume-appts", "atendente")
        assertTrue(coordinator.resume("chat-resume-appts", resumeAt))
        val appts = send("chat-resume-appts", "consultar", at = resumeAt)
        assertTrue(appts.reply!!.contains("próximos horários"))

        send("chat-resume-agend", "atendente")
        assertTrue(coordinator.resume("chat-resume-agend", resumeAt))
        assertTrue(send("chat-resume-agend", "agendamentos", at = resumeAt).reply!!.contains("próximos horários"))

        // Mesmo com outbox PENDING preexistente e menu ausente/corrompido, "Bom dia" não fica engolido.
        val chatCorrupt = "chat-resume-corrupt"
        send(chatCorrupt, "atendente")
        assertTrue(coordinator.resume(chatCorrupt, resumeAt))
        db.menus().save(ConversationMenuEntity(chatCorrupt, "MAIN", "{bad-json", resumeAt))
        db.dao().enqueue(OutboxEntity("stale-pending", chatCorrupt, "Antigo", "stale-pending"))
        val recovered = send(chatCorrupt, "Bom dia", at = resumeAt, preservePendingPrompt = true)
        assertMainMenu(chatCorrupt, recovered)
    }

    @Test fun `SERVICES anchored pagination after disabling first item shows service 10 and Anteriores returns remaining`() = runBlocking {
        seedServicesAndOneProfessional(12)
        val chat = "chat-svc-rm-first"
        send(chat, "oi")
        val p0 = send(chat, "1")
        assertEquals((1..9).map { "svc-%02d".format(Locale.ROOT, it) }, MenuSnapshot.read(db.menus().get(chat))!!.items.map { it.id })
        assertTrue(p0.reply!!.contains("🔟 Ver mais"))

        db.dao().saveService(ServiceEntity("svc-01", "Serviço 01", 30, 3000L, active = false))

        val p1 = send(chat, "10")
        assertFalse(p1.unrecognizedInput)
        val snap1 = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("svc-10", "svc-11", "svc-12"), snap1.items.map { it.id })
        assertTrue(snap1.hasPrevious)
        assertFalse(snap1.hasMore)
        assertTrue(p1.reply!!.contains("1️⃣ Serviço 10"))
        assertFalse(p1.reply.contains("*11.*"))

        val back = send(chat, "4")
        assertFalse(back.unrecognizedInput)
        val snapBack = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals((2..9).map { "svc-%02d".format(Locale.ROOT, it) }, snapBack.items.map { it.id })
        assertFalse(snapBack.hasPrevious)
        assertTrue(snapBack.hasMore)
    }

    @Test fun `SERVICES anchored pagination handles disabling and renaming last item of page 0 without skipping`() = runBlocking {
        seedServicesAndOneProfessional(12)
        val chatRmLast = "chat-svc-rm-last"
        send(chatRmLast, "oi")
        send(chatRmLast, "1")
        db.dao().saveService(ServiceEntity("svc-09", "Serviço 09", 30, 3000L, active = false))
        db.dao().saveService(ServiceEntity("svc-08b", "Serviço 08b", 30, 3000L, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("prof-01", "svc-08b"))

        val afterRmLast = send(chatRmLast, "10")
        assertFalse(afterRmLast.unrecognizedInput)
        val snapRm = requireNotNull(MenuSnapshot.read(db.menus().get(chatRmLast)))
        assertEquals(listOf("svc-08b", "svc-10", "svc-11", "svc-12"), snapRm.items.map { it.id })
        assertTrue(snapRm.hasPrevious)
        assertFalse(snapRm.hasMore)

        // Renomear o último item da página 0 para o fim da ordem alfabética não pula svc-10..svc-12.
        db.dao().saveService(ServiceEntity("svc-08b", "Serviço 08b", 30, 3000L, active = false))
        db.dao().saveService(ServiceEntity("svc-09", "Serviço 09", 30, 3000L, active = true))
        val chatRename = "chat-svc-rename-last"
        send(chatRename, "oi")
        send(chatRename, "1")
        db.dao().saveService(ServiceEntity("svc-09", "Zebra", 30, 3000L, active = true))

        val afterRename = send(chatRename, "10")
        assertFalse(afterRename.unrecognizedInput)
        val snapRen = requireNotNull(MenuSnapshot.read(db.menus().get(chatRename)))
        assertEquals(listOf("svc-10", "svc-11", "svc-12", "svc-09"), snapRen.items.map { it.id })
        assertTrue(snapRen.hasPrevious)
        assertFalse(snapRen.hasMore)
    }

    @Test fun `SERVICES anchored pagination avoids duplicates after insertion and keeps shifted item on Anteriores`() = runBlocking {
        seedServicesAndOneProfessional(12)
        val chat = "chat-svc-insert"
        send(chat, "oi")
        send(chat, "1")

        // Insere um novo serviço antes do fim da página 0.
        db.dao().saveService(ServiceEntity("svc-00", "Serviço 00", 30, 3000L, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("prof-01", "svc-00"))

        val p1 = send(chat, "10")
        assertFalse(p1.unrecognizedInput)
        val snap1 = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("svc-10", "svc-11", "svc-12"), snap1.items.map { it.id })
        assertTrue(snap1.hasPrevious)
        assertFalse(snap1.hasMore)
        assertFalse(p1.reply!!.contains("Serviço 09"))

        // Anteriores com 10 itens antes de svc-10 mostra os últimos 8 (svc-02..svc-09) sem pular svc-09.
        val mid = send(chat, "4")
        assertFalse(mid.unrecognizedInput)
        val snapMid = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals((2..9).map { "svc-%02d".format(Locale.ROOT, it) }, snapMid.items.map { it.id })
        assertTrue(snapMid.hasMore)
        assertTrue(snapMid.hasPrevious)
        assertEquals(9, snapMid.moreOptionNumber())
        assertEquals(10, snapMid.previousOptionNumber())
        assertFalse(mid.reply!!.contains("*11.*"))

        // Entrada inválida na janela intermediária mantém os mesmos itens e números.
        val invalid = send(chat, "99")
        assertTrue(invalid.unrecognizedInput)
        assertEquals(
            (2..9).map { "svc-%02d".format(Locale.ROOT, it) },
            MenuSnapshot.read(db.menus().get(chat))!!.items.map { it.id },
        )

        // Mais um "Anteriores" exibe svc-00 e svc-01.
        val first = send(chat, "10")
        assertFalse(first.unrecognizedInput)
        val snapFirst = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("svc-00", "svc-01"), snapFirst.items.map { it.id })
        assertFalse(snapFirst.hasPrevious)
        assertTrue(snapFirst.hasMore)
    }

    @Test fun `SERVICES anchored pagination falls back safely when items vanish after or before anchor`() = runBlocking {
        seedServicesAndOneProfessional(12)

        // Tudo após a âncora some antes de "Ver mais" -> volta para última página válida (página 0).
        val chatAfterGone = "chat-svc-after-gone"
        send(chatAfterGone, "oi")
        send(chatAfterGone, "1")
        for (i in 10..12) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000L, active = false))
        }
        val fallbackLast = send(chatAfterGone, "10")
        assertFalse(fallbackLast.unrecognizedInput)
        val snapLast = requireNotNull(MenuSnapshot.read(db.menus().get(chatAfterGone)))
        assertEquals((1..9).map { "svc-%02d".format(Locale.ROOT, it) }, snapLast.items.map { it.id })
        assertFalse(snapLast.hasMore)
        assertFalse(snapLast.hasPrevious)
        assertEquals(0, snapLast.page)

        // Reativa 10..12 e desativa 01..09 antes de "Ver mais" -> não exibe botão morto "Anteriores".
        for (i in 10..12) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000L, active = true))
        }
        val chatBeforeGoneMore = "chat-svc-before-gone-more"
        send(chatBeforeGoneMore, "oi")
        send(chatBeforeGoneMore, "1")
        for (i in 1..9) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000L, active = false))
        }
        val forwardNoPrev = send(chatBeforeGoneMore, "10")
        assertFalse(forwardNoPrev.unrecognizedInput)
        val snapNoPrev = requireNotNull(MenuSnapshot.read(db.menus().get(chatBeforeGoneMore)))
        assertEquals(listOf("svc-10", "svc-11", "svc-12"), snapNoPrev.items.map { it.id })
        assertFalse(snapNoPrev.hasPrevious)
        assertFalse(snapNoPrev.hasMore)
        assertEquals(0, snapNoPrev.page)

        // Reativa 01..09, avança para p1 e desativa 01..09 antes de "Anteriores" -> volta para p0.
        for (i in 1..9) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000L, active = true))
        }
        val chatBeforeGonePrev = "chat-svc-before-gone-prev"
        send(chatBeforeGonePrev, "oi")
        send(chatBeforeGonePrev, "1")
        send(chatBeforeGonePrev, "10")
        for (i in 1..9) {
            val code = "%02d".format(Locale.ROOT, i)
            db.dao().saveService(ServiceEntity("svc-$code", "Serviço $code", 30, 3000L, active = false))
        }
        val backFallback = send(chatBeforeGonePrev, "4")
        assertFalse(backFallback.unrecognizedInput)
        val snapPrevFallback = requireNotNull(MenuSnapshot.read(db.menus().get(chatBeforeGonePrev)))
        assertEquals(listOf("svc-10", "svc-11", "svc-12"), snapPrevFallback.items.map { it.id })
        assertFalse(snapPrevFallback.hasPrevious)
        assertFalse(snapPrevFallback.hasMore)
        assertEquals(0, snapPrevFallback.page)
    }

    @Test fun `PROFESSIONALS anchored pagination handles removal insertion Zuleika before ANY and Anteriores`() = runBlocking {
        seedOneServiceAndProfessionals(10) // 10 profissionais + Qualquer disponível = 11 itens (withBack = true)

        // Remoção do primeiro profissional antes de "Ver mais".
        val chatRmFirst = "chat-prof-rm-first"
        send(chatRmFirst, "oi"); send(chatRmFirst, "1"); send(chatRmFirst, "1")
        db.dao().saveProfessional(ProfessionalEntity("prof-01", "Prof 01", active = false))
        val afterRmFirst = send(chatRmFirst, "9")
        assertFalse(afterRmFirst.unrecognizedInput)
        assertEquals(
            listOf("prof-09", "prof-10", "qualquer"),
            MenuSnapshot.read(db.menus().get(chatRmFirst))!!.items.map { it.id },
        )

        // Restaura prof-01 e remove o último item exibido na página 0 (prof-08).
        db.dao().saveProfessional(ProfessionalEntity("prof-01", "Prof 01", active = true))
        val chatRmLast = "chat-prof-rm-last"
        send(chatRmLast, "oi"); send(chatRmLast, "1"); send(chatRmLast, "1")
        db.dao().saveProfessional(ProfessionalEntity("prof-08", "Prof 08", active = false))
        val afterRmLast = send(chatRmLast, "9")
        assertFalse(afterRmLast.unrecognizedInput)
        assertEquals(
            listOf("prof-09", "prof-10", "qualquer"),
            MenuSnapshot.read(db.menus().get(chatRmLast))!!.items.map { it.id },
        )

        // Restaura prof-08, insere prof-00 antes da p0 e Zuleika (alfabeticamente depois de "Qualquer").
        db.dao().saveProfessional(ProfessionalEntity("prof-08", "Prof 08", active = true))
        val chatIns = "chat-prof-insert"
        send(chatIns, "oi"); send(chatIns, "1"); send(chatIns, "1")
        for ((id, name) in listOf("prof-00" to "Prof 00", "prof-z" to "Zuleika")) {
            db.dao().saveProfessional(ProfessionalEntity(id, name, active = true))
            db.dao().saveProfessionalService(ProfessionalServiceEntity(id, "svc-01"))
            db.dao().saveWorkingHours(WorkingHoursEntity("wh-$id", id, 3, 9 * 60, 18 * 60))
        }

        val p1 = send(chatIns, "9")
        assertFalse(p1.unrecognizedInput)
        val snap1 = requireNotNull(MenuSnapshot.read(db.menus().get(chatIns)))
        assertEquals(listOf("prof-09", "prof-10", "prof-z", "qualquer"), snap1.items.map { it.id })
        assertTrue(snap1.hasPrevious)
        assertFalse(snap1.hasMore)
        assertTrue(snap1.hasBack)
        assertFalse(p1.reply!!.contains("Prof 08"))

        // Anteriores com 9 itens antes de prof-09 (capacityFirst com Voltar = 8) mostra últimos 7 (prof-02..prof-08).
        val mid = send(chatIns, "5")
        assertFalse(mid.unrecognizedInput)
        val snapMid = requireNotNull(MenuSnapshot.read(db.menus().get(chatIns)))
        assertEquals((2..8).map { "prof-%02d".format(Locale.ROOT, it) }, snapMid.items.map { it.id })
        assertTrue(snapMid.hasMore)
        assertTrue(snapMid.hasPrevious)
        assertTrue(snapMid.hasBack)
        assertEquals(8, snapMid.moreOptionNumber())
        assertEquals(9, snapMid.previousOptionNumber())
        assertEquals(10, snapMid.backOptionNumber())
        assertFalse(mid.reply!!.contains("*11.*"))

        val first = send(chatIns, "9")
        assertFalse(first.unrecognizedInput)
        val snapFirst = requireNotNull(MenuSnapshot.read(db.menus().get(chatIns)))
        assertEquals(listOf("prof-00", "prof-01"), snapFirst.items.map { it.id })
        assertFalse(snapFirst.hasPrevious)
        assertTrue(snapFirst.hasMore)
        assertTrue(snapFirst.hasBack)
    }

    @Test fun `PROFESSIONALS Anteriores anchored solely on ANY returns earlier professionals cleanly`() = runBlocking {
        seedOneServiceAndProfessionals(10)
        val chat = "chat-prof-any-anchor"
        send(chat, "oi"); send(chat, "1"); send(chat, "1")
        send(chat, "9") // p1 = [prof-09, prof-10, qualquer]

        db.dao().saveProfessional(ProfessionalEntity("prof-09", "Prof 09", active = false))
        db.dao().saveProfessional(ProfessionalEntity("prof-10", "Prof 10", active = false))

        val back = send(chat, "4")
        assertFalse(back.unrecognizedInput)
        val snapBack = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals((1..8).map { "prof-%02d".format(Locale.ROOT, it) }, snapBack.items.map { it.id })
        assertFalse(snapBack.hasPrevious)
        assertTrue(snapBack.hasMore)
        assertTrue(snapBack.hasBack)

        val onlyAny = send(chat, "9")
        assertFalse(onlyAny.unrecognizedInput)
        val snapAny = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("qualquer"), snapAny.items.map { it.id })
        assertTrue(snapAny.hasPrevious)
        assertFalse(snapAny.hasMore)
        assertTrue(snapAny.hasBack)
    }

    @Test fun `APPOINTMENTS anchored pagination after cancelling bk-01 shows bk-10 and insertion keeps bk-09 on Anteriores`() = runBlocking {
        seedAppointments(12)

        // Caso A: cancela bk-01 antes de "Ver mais" -> bk-10 aparece.
        val chatCancel = "chat-appt-cancel"
        send(chatCancel, "oi")
        val p0 = send(chatCancel, "2")
        assertEquals((1..9).map { "bk-%02d".format(Locale.ROOT, it) }, MenuSnapshot.read(db.menus().get(chatCancel))!!.items.map { it.id })
        assertTrue(p0.reply!!.contains("🔟 Ver mais"))
        assertTrue(BookingStore(db).cancel("bk-01"))

        val p1 = send(chatCancel, "10")
        assertFalse(p1.unrecognizedInput)
        val snap1 = requireNotNull(MenuSnapshot.read(db.menus().get(chatCancel)))
        assertEquals(listOf("bk-10", "bk-11", "bk-12"), snap1.items.map { it.id })
        assertTrue(snap1.hasPrevious)
        assertFalse(snap1.hasMore)

        // Insere bk-00 (mais cedo que bk-02) -> remainingBefore tem 9 itens (<= 9), volta tudo em p0.
        db.dao().insertAppointment(
            AppointmentEntity("bk-00", "client", "prof-01", "svc-01", now + 15 * minute, now + 45 * minute, "CONFIRMED"),
        )
        val back9 = send(chatCancel, "4")
        assertFalse(back9.unrecognizedInput)
        val snapBack9 = requireNotNull(MenuSnapshot.read(db.menus().get(chatCancel)))
        assertEquals(listOf("bk-00") + (2..9).map { "bk-%02d".format(Locale.ROOT, it) }, snapBack9.items.map { it.id })
        assertFalse(snapBack9.hasPrevious)
        assertTrue(snapBack9.hasMore)
    }

    @Test fun `APPOINTMENTS insertion before page 1 keeps bk-09 on Anteriores`() = runBlocking {
        seedAppointments(12)
        val chatShift = "chat-appt-shift"
        send(chatShift, "oi")
        send(chatShift, "2")
        send(chatShift, "10") // p1 = [bk-10, bk-11, bk-12]
        db.dao().insertAppointment(
            AppointmentEntity("bk-00", "client", "prof-01", "svc-01", now + 15 * minute, now + 45 * minute, "CONFIRMED"),
        )

        val mid = send(chatShift, "4")
        assertFalse(mid.unrecognizedInput)
        val snapMid = requireNotNull(MenuSnapshot.read(db.menus().get(chatShift)))
        assertEquals((2..9).map { "bk-%02d".format(Locale.ROOT, it) }, snapMid.items.map { it.id })
        assertTrue(snapMid.hasMore)
        assertTrue(snapMid.hasPrevious)
        assertFalse(mid.reply!!.contains("*11.*"))

        val first = send(chatShift, "10")
        assertFalse(first.unrecognizedInput)
        val snapFirst = requireNotNull(MenuSnapshot.read(db.menus().get(chatShift)))
        assertEquals(listOf("bk-00", "bk-01"), snapFirst.items.map { it.id })
        assertFalse(snapFirst.hasPrevious)
        assertTrue(snapFirst.hasMore)
    }

    @Test fun `APPOINTMENTS anchored pagination handles cancelling or rescheduling last item and legacy snapshot JSON`() = runBlocking {
        seedAppointments(12)
        db.dao().saveWorkingHours(WorkingHoursEntity("wh-prof-01-thu", "prof-01", 4, 9 * 60, 18 * 60))

        // Caso A: cancela bk-09 (último da p0) antes de "Ver mais".
        val chatRmLast = "chat-appt-rm-last"
        send(chatRmLast, "oi")
        send(chatRmLast, "2")
        assertTrue(BookingStore(db).cancel("bk-09"))
        val p1 = send(chatRmLast, "10")
        assertFalse(p1.unrecognizedInput)
        assertEquals(listOf("bk-10", "bk-11", "bk-12"), MenuSnapshot.read(db.menus().get(chatRmLast))!!.items.map { it.id })

        // Caso B: snapshot legado sem startsAtEpochMs na revision resolve âncora por id (bk-08; bk-09 já cancelado acima).
        val chatLegacy = "chat-appt-legacy"
        val legacyJson = """{"items":[{"id":"bk-01","label":"Antigo 1","revision":"old"},{"id":"bk-08","label":"Antigo 8","revision":"old"}],"page":0,"hasMore":true}"""
        db.dao().saveConversation(
            ConversationSessionEntity(chatLegacy, "client", "SERVICE", null, null, null, null, false, now, "bk-leg"),
        )
        db.menus().save(ConversationMenuEntity(chatLegacy, "APPOINTMENTS", legacyJson, now))
        val legacyNext = send(chatLegacy, "3")
        assertFalse(legacyNext.unrecognizedInput)
        assertEquals(listOf("bk-10", "bk-11", "bk-12"), MenuSnapshot.read(db.menus().get(chatLegacy))!!.items.map { it.id })

        // Caso C: reagenda bk-10 (último da p0 após cancelamento de bk-09) para quinta 09:00 -> âncora recua para bk-08 e não pula bk-11..bk-12.
        val chatResched = "chat-appt-resched"
        send(chatResched, "oi")
        send(chatResched, "2") // p0 = [bk-01..bk-08, bk-10]
        assertTrue(
            BookingStore(db).reschedule(
                "bk-10",
                now + 24 * 60 * minute,
                now + 24 * 60 * minute + 30 * minute,
                "op-resched-10",
            ),
        )
        val afterResched = send(chatResched, "10")
        assertFalse(afterResched.unrecognizedInput)
        assertEquals(listOf("bk-11", "bk-12", "bk-10"), MenuSnapshot.read(db.menus().get(chatResched))!!.items.map { it.id })

        // Caso D: snapshot legado totalmente órfão (ids removidos e sem revision JSON válida) cai em fallback por page.
        val chatOrphan = "chat-appt-orphan"
        val orphanJson = """{"items":[{"id":"sumido","label":"Sumido","revision":"old"}],"page":0,"hasMore":true}"""
        db.dao().saveConversation(
            ConversationSessionEntity(chatOrphan, "client", "SERVICE", null, null, null, null, false, now, "bk-orp"),
        )
        db.menus().save(ConversationMenuEntity(chatOrphan, "APPOINTMENTS", orphanJson, now))
        val orphanNext = send(chatOrphan, "2")
        assertFalse(orphanNext.unrecognizedInput)
        assertNotNull(MenuSnapshot.read(db.menus().get(chatOrphan)))
    }

    @Test fun `APPOINTMENTS anchored pagination with 21 bookings shows bk-10 and promoted bk-21 after cancelling bk-01`() = runBlocking {
        seedAppointments(21, stepMinutes = 30L)
        val chat = "chat-appt-21"
        send(chat, "oi")
        send(chat, "2") // p0 = bk-01..bk-09

        assertTrue(BookingStore(db).cancel("bk-01"))
        val p1 = send(chat, "10")
        assertFalse(p1.unrecognizedInput)
        val snap1 = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals((10..17).map { "bk-%02d".format(Locale.ROOT, it) }, snap1.items.map { it.id })
        assertTrue(snap1.hasMore)
        assertTrue(snap1.hasPrevious)

        val p2 = send(chat, "9")
        assertFalse(p2.unrecognizedInput)
        val snap2 = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals((18..21).map { "bk-%02d".format(Locale.ROOT, it) }, snap2.items.map { it.id })
        assertFalse(snap2.hasMore)
        assertTrue(snap2.hasPrevious)
    }
}
