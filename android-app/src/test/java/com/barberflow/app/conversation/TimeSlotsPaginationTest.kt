package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Locale

/**
 * Paginação com emojis 1️⃣…🔟 (máximo 10 opções por tela), "Ver mais horários",
 * "Horários anteriores", agrupamento por período (Manhã/Tarde/Noite) e digitação direta (T29/T38).
 *
 * Convenções documentadas:
 * - Cada página exibe no máximo 10 opções numeradas (1️⃣…🔟), sem nunca cair para `*11.*`.
 * - `Voltar` é sempre a última opção antes do 0 e ocupa um dos 10 lugares.
 * - Página 1: até 9 horários sem navegação; se houver mais, mostra 8 horários + `9️⃣ Ver mais horários` + `🔟 Voltar`.
 * - Páginas seguintes: se restarem até 8 horários, mostra todos + `Horários anteriores` + `Voltar`; senão mostra
 *   7 horários + `8️⃣ Ver mais horários` + `9️⃣ Horários anteriores` + `🔟 Voltar`.
 * - Como `0` já é reservado para `0️⃣ Menu principal` no modo somente menus, as opções de navegação
 *   usam os próximos números livres depois dos horários.
 * - Em `menusOnly = true`, a regra testada em ConversationMenusModeTest de recusar texto livre na
 *   escolha de horário é preservada; no modo híbrido, formatos `HH:mm`, `H:mm`, `HHh` e `HHhMM`
 *   funcionam em qualquer página.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TimeSlotsPaginationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli() // quarta 09:00 America/Sao_Paulo
    private var event = 0

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "time-pagination.db").build()
    private suspend fun send(text: String, chat: String = "chat", at: Long = now) =
        PersistentConversationCoordinator(db).process("tp-${event++}", chat, "client", text, at)

    private suspend fun reachTimeMenu(chat: String = "chat", at: Long = now): ProcessResult {
        send("oi", chat, at)
        send("1", chat, at)
        send("1", chat, at)
        send("1", chat, at)
        return send("1", chat, at)
    }

    @Before fun setup() = runBlocking {
        context.deleteDatabase("time-pagination.db")
        db = open()
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        // 09:00..19:30 com serviço de 30 min e now=09:00 => exatamente 20 horários livres (09:30..19:00).
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 19 * 60 + 30))
    }

    @After fun cleanup() {
        db.close()
        context.deleteDatabase("time-pagination.db")
    }

    @Test fun `parseTypedTime accepts HH mm H mm HHh and HHhMM and rejects ambiguous inputs`() {
        assertEquals("15:00", parseTypedTime("15:00"))
        assertEquals("09:30", parseTypedTime("9:30"))
        assertEquals("15:00", parseTypedTime("15h"))
        assertEquals("15:00", parseTypedTime("15H"))
        assertEquals("09:00", parseTypedTime("9h"))
        assertEquals("15:30", parseTypedTime("15h30"))
        assertEquals("09:30", parseTypedTime("9H30"))
        assertEquals("15:30", parseTypedTime("  15h30  "))

        assertNull(parseTypedTime("15"))
        assertNull(parseTypedTime("1"))
        assertNull(parseTypedTime("13"))
        assertNull(parseTypedTime("3 da tarde"))
        assertNull(parseTypedTime("24:00"))
        assertNull(parseTypedTime("24h"))
        assertNull(parseTypedTime("15:60"))
        assertNull(parseTypedTime("15h60"))
        assertNull(parseTypedTime("15h5"))
        assertNull(parseTypedTime("15:5"))
        assertNull(parseTypedTime(""))
    }

    @Test fun `paginateTimeSlots splits 1 9 10 11 18 19 and 25 slots without ever exceeding 10 options`() {
        fun slots(count: Int): List<String> = (0 until count).map { i ->
            val totalMinutes = 8 * 60 + i * 30
            "%02d:%02d".format(Locale.ROOT, totalMinutes / 60, totalMinutes % 60)
        }

        assertEquals(emptyList<List<String>>(), paginateTimeSlots(emptyList()))
        assertEquals(listOf(1), paginateTimeSlots(slots(1)).map { it.size })
        assertEquals(listOf(9), paginateTimeSlots(slots(9)).map { it.size })
        assertEquals(listOf(10), paginateTimeSlots(slots(10)).map { it.size })
        assertEquals(listOf(9, 2), paginateTimeSlots(slots(11)).map { it.size })
        assertEquals(listOf(9, 9), paginateTimeSlots(slots(18)).map { it.size })
        assertEquals(listOf(9, 8, 2), paginateTimeSlots(slots(19)).map { it.size })
        assertEquals(listOf(9, 8, 8), paginateTimeSlots(slots(25)).map { it.size })
        // Com "Voltar" ocupando um lugar.
        assertEquals(listOf(1), paginateTimeSlots(slots(1), withBack = true).map { it.size })
        assertEquals(listOf(9), paginateTimeSlots(slots(9), withBack = true).map { it.size })
        assertEquals(listOf(8, 2), paginateTimeSlots(slots(10), withBack = true).map { it.size })
        assertEquals(listOf(8, 8), paginateTimeSlots(slots(16), withBack = true).map { it.size })
        assertEquals(listOf(8, 7, 2), paginateTimeSlots(slots(17), withBack = true).map { it.size })
        assertEquals(listOf(8, 7, 7, 3), paginateTimeSlots(slots(25), withBack = true).map { it.size })

        // Em todos os tamanhos, preserva a ordem completa, nunca passa de 10 opções e nunca emite "*11.*".
        for ((count, withBack) in listOf(1, 9, 10, 11, 16, 17, 18, 19, 25).flatMap { listOf(it to false, it to true) }) {
            val all = slots(count)
            val pages = paginateTimeSlots(all, withBack)
            assertEquals("count=$count", all, pages.flatten())
            pages.forEachIndexed { pageIndex, pageSlots ->
                val hasMore = pageIndex < pages.lastIndex
                val hasPrevious = pageIndex > 0
                val snapshot = MenuSnapshot(
                    kind = "TIME",
                    items = pageSlots.map { MenuChoice(it, it, "2026-09-16") },
                    page = pageIndex,
                    hasMore = hasMore,
                    hasPrevious = hasPrevious,
                    hasBack = withBack,
                )
                val totalOptions = pageSlots.size + (if (hasMore) 1 else 0) + (if (hasPrevious) 1 else 0) + (if (withBack) 1 else 0)
                assertEquals("Voltar é a última opção", if (withBack) totalOptions else null, snapshot.backOptionNumber())
                assertTrue("count=$count page=$pageIndex excedeu 10 opções: $totalOptions", totalOptions <= 10)
                val rendered = snapshot.timeLines()
                assertFalse("count=$count page=$pageIndex gerou *11.*:\n$rendered", rendered.contains("*11.*"))
                assertFalse(
                    "count=$count page=$pageIndex gerou numeração fora dos emojis:\n$rendered",
                    Regex("\\*\\d+\\.\\*").containsMatchIn(rendered),
                )
            }
        }
    }

    @Test fun `day with 20 free slots paginates 8 plus 7 plus 5 within 1 to 10 and books page 2 slot`() = runBlocking {
        val page1 = reachTimeMenu()
        val reply1 = page1.reply!!
        assertEquals(Step.TIME, page1.session.step)
        assertTrue(reply1.contains("*🌅 Manhã*\n1️⃣ 09:30\n2️⃣ 10:00\n3️⃣ 10:30\n4️⃣ 11:00\n5️⃣ 11:30"))
        assertTrue(reply1.contains("*☀️ Tarde*\n6️⃣ 12:00\n7️⃣ 12:30\n8️⃣ 13:00"))
        assertTrue(reply1.contains("9️⃣ Ver mais horários"))
        assertTrue(reply1.contains("🔟 Voltar\n0️⃣ Menu principal"))
        assertFalse(reply1.contains("Horários anteriores"))
        assertFalse(reply1.contains("*11.*"))
        assertFalse(reply1.contains("*🌙 Noite*"))
        assertFalse(reply1.contains("13:30"))
        assertFalse(reply1.contains("19:00"))

        val page2 = send("9")
        val reply2 = page2.reply!!
        assertEquals(Step.TIME, page2.session.step)
        assertFalse(page2.unrecognizedInput)
        assertTrue(reply2.contains("*☀️ Tarde*\n1️⃣ 13:30\n2️⃣ 14:00\n3️⃣ 14:30\n4️⃣ 15:00\n5️⃣ 15:30\n6️⃣ 16:00\n7️⃣ 16:30"))
        assertTrue(reply2.contains("8️⃣ Ver mais horários\n9️⃣ Horários anteriores"))
        assertFalse(reply2.contains("*11.*"))
        assertFalse(reply2.contains("*🌅 Manhã*"))
        assertFalse(reply2.contains("*🌙 Noite*"))
        assertFalse(reply2.contains("09:30"))
        assertFalse(reply2.contains("13:00"))
        assertFalse(reply2.contains("17:00"))

        val page3 = send("8")
        val reply3 = page3.reply!!
        assertEquals(Step.TIME, page3.session.step)
        assertFalse(page3.unrecognizedInput)
        assertTrue(reply3.contains("*☀️ Tarde*\n1️⃣ 17:00\n2️⃣ 17:30\n\n*🌙 Noite*\n3️⃣ 18:00\n4️⃣ 18:30\n5️⃣ 19:00"))
        assertTrue(reply3.contains("6️⃣ Horários anteriores"))
        assertFalse(reply3.contains("Ver mais horários"))
        assertFalse(reply3.contains("*11.*"))
        assertFalse(reply3.contains("*🌅 Manhã*"))

        // Volta da página 3 para a página 2 e escolhe 6 (16:00, não 12:00 da página 1).
        val backToPage2 = send("6")
        assertEquals(Step.TIME, backToPage2.session.step)
        assertTrue(backToPage2.reply!!.contains("1️⃣ 13:30"))
        assertTrue(backToPage2.reply.contains("6️⃣ 16:00"))

        val review = send("6")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 16:00"))
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals(now + 7 * 3_600_000L, db.dao().upcoming("client", now).single().startsAtEpochMs)
    }

    @Test fun `page snapshot persists across database restart and maps page 2 choice and previous navigation correctly`() = runBlocking {
        reachTimeMenu()
        val page2 = send("9")
        assertTrue(page2.reply!!.contains("1️⃣ 13:30"))
        val storedMenu = MenuSnapshot.read(db.menus().get("chat"))!!
        assertEquals(1, storedMenu.page)
        assertTrue(storedMenu.hasMore)
        assertTrue(storedMenu.hasPrevious)
        assertEquals(8, storedMenu.moreOptionNumber())
        assertEquals(9, storedMenu.previousOptionNumber())
        assertEquals(10, storedMenu.backOptionNumber())

        // Simula reinício do app antes da navegação para anteriores.
        db.close()
        db = open()

        val backToPage1 = send("9")
        assertEquals(Step.TIME, backToPage1.session.step)
        assertTrue(backToPage1.reply!!.contains("1️⃣ 09:30"))
        assertFalse(backToPage1.reply.contains("Horários anteriores"))

        // Avança de novo para a página 2, reinicia e escolhe o 1º item da página 2 (13:30).
        send("9")
        db.close()
        db = open()

        val review = send("1")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 13:30"))
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals(now + 4 * 3_600_000L + 1_800_000L, db.dao().upcoming("client", now).single().startsAtEpochMs)
    }

    @Test fun `legacy saved menu without hasPrevious still loads with hasPrevious false`() = runBlocking {
        val legacyNoMore = """{"items":[{"id":"15:30","label":"15:30","revision":"2026-09-16"},{"id":"16:00","label":"16:00","revision":"2026-09-16"}],"page":1,"hasMore":false}"""
        db.menus().save(ConversationMenuEntity("legacy-no-more", "TIME", legacyNoMore, now))
        val loadedNoMore = MenuSnapshot.read(db.menus().get("legacy-no-more"))!!
        assertEquals("TIME", loadedNoMore.kind)
        assertEquals(1, loadedNoMore.page)
        assertFalse(loadedNoMore.hasMore)
        assertFalse(loadedNoMore.hasPrevious)
        assertNull(loadedNoMore.moreOptionNumber())
        assertNull(loadedNoMore.previousOptionNumber())
        assertFalse(loadedNoMore.isPreviousChoice("3"))
        assertEquals("15:30", loadedNoMore.choice("1")?.id)
        assertEquals("16:00", loadedNoMore.choice("2")?.id)

        val legacyWithMore = """{"items":[{"id":"09:30","label":"09:30","revision":"2026-09-16"},{"id":"10:00","label":"10:00","revision":"2026-09-16"}],"page":0,"hasMore":true}"""
        db.menus().save(ConversationMenuEntity("legacy-with-more", "TIME", legacyWithMore, now))
        val loadedWithMore = MenuSnapshot.read(db.menus().get("legacy-with-more"))!!
        assertEquals(0, loadedWithMore.page)
        assertTrue(loadedWithMore.hasMore)
        assertFalse(loadedWithMore.hasPrevious)
        assertEquals(3, loadedWithMore.moreOptionNumber())
        assertNull(loadedWithMore.previousOptionNumber())
    }

    @Test fun `typed times are refused even when stored menusOnly is false and numeric selection still works`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = false))
        reachTimeMenu("chat-typed")
        for (typed in listOf("14:30", "15:00", "18h", "16h30")) {
            val refused = send(typed, "chat-typed")
            assertEquals("typed=$typed", Step.TIME, refused.session.step)
            assertTrue("typed=$typed", refused.unrecognizedInput)
            assertTrue("typed=$typed", refused.reply!!.contains("Responda com o *número* do horário."))
            assertTrue("typed=$typed", refused.reply.contains("0️⃣ Menu principal"))
        }
        assertTrue(db.dao().upcoming("client", now).isEmpty())

        // Navega para a página 2 e marca 15:00 (opção 4 da página 2) pelo número.
        val page2 = send("9", "chat-typed")
        assertEquals(Step.TIME, page2.session.step)
        val review15 = send("4", "chat-typed")
        assertEquals(Step.REVIEW, review15.session.step)
        assertTrue(review15.reply!!.contains("*Hora:* 15:00"))
        assertEquals(Step.COMPLETE, send("1", "chat-typed").session.step)
        assertEquals(now + 6 * 3_600_000L, db.dao().upcoming("client", now).single().startsAtEpochMs)
    }

    @Test fun `menusOnly mode paginates with emoji numbers keeps 0 for main menu and preserves free-text refusal`() = runBlocking {
        db.dao().saveConversationPreferences(ConversationPreferencesEntity(menusOnly = true))

        val page1 = reachTimeMenu("chat-menus")
        assertTrue(page1.reply!!.contains("9️⃣ Ver mais horários"))
        assertTrue(page1.reply.contains("🔟 Voltar\n0️⃣ Menu principal"))
        assertFalse(page1.reply.contains("Horários anteriores"))
        assertFalse(page1.reply.contains("*11.*"))

        // Regra existente de menusOnly (ConversationMenusModeTest): horário digitado em texto livre é recusado.
        val typedRefused = send("15h", "chat-menus")
        assertEquals(Step.TIME, typedRefused.session.step)
        assertTrue(typedRefused.unrecognizedInput)
        assertTrue(typedRefused.reply!!.contains("Responda com o *número* do horário."))

        val page2 = send("9", "chat-menus")
        assertEquals(Step.TIME, page2.session.step)
        assertFalse(page2.unrecognizedInput)
        assertTrue(page2.reply!!.contains("6️⃣ 16:00"))
        assertTrue(page2.reply.contains("8️⃣ Ver mais horários\n9️⃣ Horários anteriores"))
        assertTrue(page2.reply.contains("🔟 Voltar\n0️⃣ Menu principal"))
        assertFalse(page2.reply.contains("*11.*"))

        val review = send("6", "chat-menus")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 16:00"))
        val done = send("1", "chat-menus")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals(now + 7 * 3_600_000L, db.dao().upcoming("client", now).single().startsAtEpochMs)

        // Na página 2 em menusOnly, 0 continua voltando ao menu principal sem conflito.
        reachTimeMenu("chat-zero")
        send("9", "chat-zero")
        val backMain = send("0", "chat-zero")
        assertEquals(Step.SERVICE, backMain.session.step)
        assertTrue(backMain.reply!!.contains("1️⃣ *Agendar horário*"))
    }

    @Test fun `day with 5 free slots shows no ver mais or previous option`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        // 09:00..12:00 com now=09:00 => 5 horários: 09:30, 10:00, 10:30, 11:00, 11:30.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-short", "barber", 3, 9 * 60, 12 * 60))

        val reply = reachTimeMenu().reply!!
        assertTrue(reply.contains("*🌅 Manhã*\n1️⃣ 09:30\n2️⃣ 10:00\n3️⃣ 10:30\n4️⃣ 11:00\n5️⃣ 11:30"))
        assertFalse(reply.contains("Ver mais horários"))
        assertFalse(reply.contains("Horários anteriores"))
        assertFalse(reply.contains("*11.*"))
        assertFalse(reply.contains("*☀️ Tarde*"))
        assertFalse(reply.contains("*🌙 Noite*"))
    }

    @Test fun `grouping renders morning afternoon evening boundaries and omits empty groups`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-m", "barber", 3, 11 * 60 + 30, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a1", "barber", 3, 12 * 60, 12 * 60 + 30))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a2", "barber", 3, 17 * 60 + 30, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-e", "barber", 3, 18 * 60, 18 * 60 + 30))

        val allThree = reachTimeMenu("chat-all").reply!!
        assertTrue(
            "Esperava os 3 grupos com fronteiras exatas (11:30, 12:00, 17:30, 18:00):\n$allThree",
            allThree.contains("*🌅 Manhã*\n1️⃣ 11:30\n\n*☀️ Tarde*\n2️⃣ 12:00\n3️⃣ 17:30\n\n*🌙 Noite*\n4️⃣ 18:00"),
        )
        assertFalse(allThree.contains("Ver mais horários"))
        assertFalse(allThree.contains("Horários anteriores"))

        // Remove os horários da tarde: o grupo *☀️ Tarde* deve desaparecer.
        db.dao().deleteWorkingHours("wed-a1")
        db.dao().deleteWorkingHours("wed-a2")
        val noAfternoon = reachTimeMenu("chat-no-afternoon").reply!!
        assertTrue(noAfternoon.contains("*🌅 Manhã*\n1️⃣ 11:30\n\n*🌙 Noite*\n2️⃣ 18:00"))
        assertFalse(noAfternoon.contains("*☀️ Tarde*"))
    }

    @Test fun `day with 9 exact slots fills the ten options with back and 9 selects the ninth slot`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        // 09:00..14:00 com now=09:00 => exatamente 9 horários (09:30..13:30), e "Voltar" é a décima opção.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-10", "barber", 3, 9 * 60, 14 * 60))

        val reply = reachTimeMenu("chat-10").reply!!
        assertTrue(reply.contains("*🌅 Manhã*\n1️⃣ 09:30\n2️⃣ 10:00\n3️⃣ 10:30\n4️⃣ 11:00\n5️⃣ 11:30"))
        assertTrue(reply.contains("*☀️ Tarde*\n6️⃣ 12:00\n7️⃣ 12:30\n8️⃣ 13:00\n9️⃣ 13:30"))
        assertTrue(reply.contains("🔟 Voltar\n0️⃣ Menu principal"))
        assertFalse(reply.contains("Ver mais horários"))
        assertFalse(reply.contains("Horários anteriores"))
        assertFalse(reply.contains("*11.*"))

        val review = send("9", "chat-10")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 13:30"))
        val done = send("1", "chat-10")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals(now + 4 * 3_600_000L + 1_800_000L, db.dao().upcoming("client", now).single().startsAtEpochMs)
    }

    @Test fun `day with 23 slots navigates forward and backward across all 3 pages and books page 2 slot`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        // 08:00..20:00 com earlyNow=08:00 => exatamente 23 horários (08:30..19:30) => páginas 8 + 7 + 8.
        val earlyNow = Instant.parse("2026-09-16T11:00:00Z").toEpochMilli()
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-25", "barber", 3, 8 * 60, 20 * 60))

        val p1 = reachTimeMenu("chat-25", earlyNow).reply!!
        assertTrue(p1.contains("*🌅 Manhã*\n1️⃣ 08:30\n2️⃣ 09:00\n3️⃣ 09:30\n4️⃣ 10:00\n5️⃣ 10:30\n6️⃣ 11:00\n7️⃣ 11:30"))
        assertTrue(p1.contains("*☀️ Tarde*\n8️⃣ 12:00"))
        assertTrue(p1.contains("9️⃣ Ver mais horários"))
        assertFalse(p1.contains("Horários anteriores"))
        assertFalse(p1.contains("*11.*"))

        // pág1 -> 9️⃣ -> pág2
        val p2 = send("9", "chat-25", earlyNow).reply!!
        assertTrue(p2.contains("*☀️ Tarde*\n1️⃣ 12:30\n2️⃣ 13:00\n3️⃣ 13:30\n4️⃣ 14:00\n5️⃣ 14:30\n6️⃣ 15:00\n7️⃣ 15:30"))
        assertTrue(p2.contains("8️⃣ Ver mais horários\n9️⃣ Horários anteriores"))
        assertFalse(p2.contains("*🌅 Manhã*"))
        assertFalse(p2.contains("*🌙 Noite*"))
        assertFalse(p2.contains("*11.*"))

        // pág2 -> 9️⃣ Anteriores -> pág1
        val backToP1 = send("9", "chat-25", earlyNow).reply!!
        assertEquals(p1, backToP1)
        assertFalse(backToP1.contains("*11.*"))

        // pág1 -> 9️⃣ -> pág2
        val p2Again = send("9", "chat-25", earlyNow).reply!!
        assertEquals(p2, p2Again)

        // pág2 -> 8️⃣ -> pág3
        val p3 = send("8", "chat-25", earlyNow).reply!!
        assertTrue(p3.contains("*☀️ Tarde*\n1️⃣ 16:00\n2️⃣ 16:30\n3️⃣ 17:00\n4️⃣ 17:30"))
        assertTrue(p3.contains("*🌙 Noite*\n5️⃣ 18:00\n6️⃣ 18:30\n7️⃣ 19:00\n8️⃣ 19:30"))
        assertTrue(p3.contains("9️⃣ Horários anteriores"))
        assertFalse(p3.contains("Ver mais horários"))
        assertFalse(p3.contains("*🌅 Manhã*"))
        assertFalse(p3.contains("*11.*"))

        // pág3 -> 9️⃣ Anteriores -> pág2
        val backToP2 = send("9", "chat-25", earlyNow).reply!!
        assertEquals(p2, backToP2)

        // Na pág2, escolher 4 grava o horário certo (14:00).
        val review = send("4", "chat-25", earlyNow)
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 14:00"))
        val done = send("1", "chat-25", earlyNow)
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals(
            earlyNow + 6 * 3_600_000L,
            db.dao().upcoming("client", earlyNow).single().startsAtEpochMs,
        )
    }

    @Test fun `previous navigation falls back to page 1 when all earlier slots disappear`() = runBlocking {
        reachTimeMenu("chat-dynamic")
        val p2 = send("9", "chat-dynamic")
        assertTrue(p2.reply!!.contains("1️⃣ 13:30"))
        assertTrue(p2.reply.contains("9️⃣ Horários anteriores"))

        // Ocupa/bloqueia todos os horários antes das 13:30 ([09:00, 13:30)).
        db.dao().saveTimeBlock(TimeBlockEntity("blk-morning", "barber", now, now + 4 * 3_600_000L + 1_800_000L, "Compromisso"))

        // Ao pedir "Horários anteriores", cai na página 1 recalculada (13:30..17:00 + Ver mais), sem Horários anteriores.
        val back = send("9", "chat-dynamic")
        assertEquals(Step.TIME, back.session.step)
        assertFalse(back.unrecognizedInput)
        assertTrue(back.reply!!.contains("1️⃣ 13:30"))
        assertTrue(back.reply.contains("8️⃣ 17:00"))
        assertTrue(back.reply.contains("9️⃣ Ver mais horários"))
        assertFalse(back.reply.contains("Horários anteriores"))
        assertFalse(back.reply.contains("*11.*"))
    }

    @Test fun `ver mais horarios when later slots vanish warns no more times after period instead of occupied`() = runBlocking {
        for (style in ConversationStyles.presetIds) {
            db.dao().saveConversationPreferences(
                ConversationPreferencesEntity(
                    stylePresetId = style,
                    styleEmojis = ConversationStyles.usesDecorativeEmojis(style),
                    styleFormal = style == ConversationStyles.FORMAL,
                    styleConcise = style == ConversationStyles.ENXUTO,
                ),
            )
            db.dao().deleteTimeBlock("blk-after")
            val chat = "chat-no-more-$style"
            val p1 = reachTimeMenu(chat)
            assertEquals(Step.TIME, p1.session.step)
            assertTrue("[$style] Página 1 deve oferecer Ver mais horários:\n${p1.reply}", p1.reply!!.contains("9️⃣ Ver mais horários"))

            // Bloqueia todos os horários a partir das 13:30 ([13:30, 20:00)), mantendo 09:30..13:00.
            db.dao().saveTimeBlock(
                TimeBlockEntity("blk-after", "barber", now + 4 * 3_600_000L + 1_800_000L, now + 11 * 3_600_000L, "Compromisso"),
            )

            val more = send("9", chat)
            assertEquals("[$style] Deve permanecer em Step.TIME", Step.TIME, more.session.step)
            assertFalse("[$style] Ver mais não deve contar como entrada inválida", more.unrecognizedInput)
            val reply = requireNotNull(more.reply)
            assertTrue(
                "[$style] Deve avisar que não há mais horários depois desse período:\n$reply",
                reply.contains("Não há mais horários depois desse período. Escolha um dos horários abaixo:"),
            )
            assertFalse("[$style] Não pode dizer que um horário acabou de ser ocupado:\n$reply", reply.contains("acabou de ser ocupado"))
            assertTrue("[$style] Deve reexibir os horários disponíveis:\n$reply", reply.contains("1️⃣ 09:30") && reply.contains("8️⃣ 13:00"))
            assertFalse("[$style] Não deve mais oferecer Ver mais horários:\n$reply", reply.contains("Ver mais horários"))
            if (!ConversationStyles.usesDecorativeEmojis(style)) {
                assertFalse("[$style] Não deve conter emoji decorativo:\n$reply", reply.contains("⏰") || reply.contains("🌅") || reply.contains("☀️"))
            }
        }

        // Ainda consegue concluir escolhendo um dos horários reexibidos no último chat.
        val lastChat = "chat-no-more-${ConversationStyles.presetIds.last()}"
        val review = send("1", lastChat)
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 09:30"))
        assertEquals(Step.COMPLETE, send("1", lastChat).session.step)
    }

    @Test fun `emoji keycaps page through the time list and 10 goes back and refuse 00 1 hora and typed time`() = runBlocking {
        assertEquals(1, menuOptionNumber("1️⃣"))
        assertEquals(1, menuOptionNumber("1\u20E3"))
        assertEquals(9, menuOptionNumber(" 9️⃣ "))
        assertEquals(10, menuOptionNumber("🔟"))
        assertEquals(10, menuOptionNumber("  🔟  "))
        assertEquals(0, menuOptionNumber("0️⃣"))
        assertEquals(0, menuOptionNumber("0\u20E3"))
        assertNull(menuOptionNumber("1️⃣ hora"))
        assertNull(menuOptionNumber("1 hora"))
        assertNull(menuOptionNumber("10:00"))
        assertNull(menuOptionNumber("🔟 horas"))

        listOf("1.", "1)", "1!", "1,", " 1. ", "1 .", "1️⃣.", "opção 1", "Opcao 1", "OPÇÃO 1.", "número 1", "Numero 1", "01.").forEach {
            assertEquals(it, 1, menuOptionNumber(it))
        }
        assertEquals(10, menuOptionNumber("🔟."))
        assertEquals(12, menuOptionNumber("opção 12"))
        assertEquals(0, menuOptionNumber("0."))
        assertEquals(0, menuOptionNumber("opção 0"))
        listOf("1?", "1.5", "1,50", "1 2", "1. 2.", "1.2.", "opção", "opção um", "opção1x", "a opção 1", "não 1", "R$ 1", "00.", "-1.", ".", ")", "1h.", "10:00.").forEach {
            assertNull(it, menuOptionNumber(it))
        }

        val page1 = reachTimeMenu("chat-emoji-time")
        assertEquals(Step.TIME, page1.session.step)
        assertTrue(requireNotNull(page1.reply).contains("9️⃣ Ver mais horários"))
        val snapshot1 = requireNotNull(MenuSnapshot.read(db.menus().get("chat-emoji-time")))
        assertTrue(snapshot1.isMoreChoice("9️⃣"))
        assertTrue(snapshot1.isBackChoice("🔟"))
        assertFalse(snapshot1.isBackChoice("10:00"))
        assertFalse(snapshot1.isMoreChoice("00"))
        assertFalse(snapshot1.isMoreChoice("1️⃣ hora"))
        assertEquals("09:30", snapshot1.choice("1️⃣")?.id)
        assertNull(snapshot1.choice("00"))
        assertNull(snapshot1.choice("1️⃣ hora"))
        assertNull(snapshot1.choice("10:00"))

        val refusedDoubleZero = send("00", "chat-emoji-time")
        assertEquals(Step.TIME, refusedDoubleZero.session.step)
        assertTrue(refusedDoubleZero.unrecognizedInput)
        assertTrue(requireNotNull(refusedDoubleZero.reply).contains("1️⃣ 09:30"))

        val refusedWithText = send("1️⃣ hora", "chat-emoji-time")
        assertEquals(Step.TIME, refusedWithText.session.step)
        assertTrue(refusedWithText.unrecognizedInput)
        assertTrue(requireNotNull(refusedWithText.reply).contains("1️⃣ 09:30"))

        val refusedTypedTime = send("10:00", "chat-emoji-time")
        assertEquals(Step.TIME, refusedTypedTime.session.step)
        assertTrue(refusedTypedTime.unrecognizedInput)
        assertTrue(requireNotNull(refusedTypedTime.reply).contains("1️⃣ 09:30"))

        val page2 = send("9️⃣", "chat-emoji-time")
        val reply2 = requireNotNull(page2.reply)
        assertEquals(Step.TIME, page2.session.step)
        assertFalse(page2.unrecognizedInput)
        assertTrue(reply2.contains("1️⃣ 13:30"))
        assertTrue(reply2.contains("8️⃣ Ver mais horários\n9️⃣ Horários anteriores"))

        val backToPage1 = send("9️⃣", "chat-emoji-time")
        val replyBack = requireNotNull(backToPage1.reply)
        assertEquals(Step.TIME, backToPage1.session.step)
        assertFalse(backToPage1.unrecognizedInput)
        assertTrue(replyBack.contains("1️⃣ 09:30"))
        assertTrue(replyBack.contains("9️⃣ Ver mais horários"))

        val backToPage2 = send("9️⃣", "chat-emoji-time")
        assertEquals(Step.TIME, backToPage2.session.step)
        assertEquals("🔟 é Voltar em qualquer página", Step.DATE, send("🔟", "chat-emoji-time").session.step)
        send("1️⃣", "chat-emoji-time")
        send("9️⃣", "chat-emoji-time")
        val review = send("1️⃣", "chat-emoji-time")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(requireNotNull(review.reply).contains("*Hora:* 13:30"))
    }
}
