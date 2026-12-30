package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ProfessionalServicesConversationTest {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var seq = 0

    private suspend fun send(text: String, chat: String = "chat", clientId: String = "client", at: Long = now) =
        PersistentConversationCoordinator(db).process("ps-${seq++}", chat, clientId, text, at)

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        dao.saveClient(ClientEntity("client", "Maria", ""))
        dao.saveClient(ClientEntity("other", "Carla", ""))

        // Ana faz apenas Manicure; Bia faz apenas Coloração; Pedicure não tem ninguém vinculado.
        dao.saveService(ServiceEntity("manicure", "Manicure", 30, 4500))
        dao.saveService(ServiceEntity("coloracao", "Coloração", 30, 15000))
        dao.saveService(ServiceEntity("pedicure", "Pedicure", 30, 5000))
        dao.saveProfessional(ProfessionalEntity("ana", "Ana"))
        dao.saveProfessional(ProfessionalEntity("bia", "Bia"))
        dao.saveProfessionalService(ProfessionalServiceEntity("ana", "manicure"))
        dao.saveProfessionalService(ProfessionalServiceEntity("bia", "coloracao"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-ana-wed", "ana", 3, 9 * 60, 18 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("wh-bia-wed", "bia", 3, 9 * 60, 18 * 60))
        dao.saveWorkingHours(WorkingHoursEntity("wh-bia-thu", "bia", 4, 9 * 60, 18 * 60))
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun `service without active professional is hidden and professional menu lists only eligible plus qualquer`() = runBlocking {
        send("oi")
        val servicesReply = send("1").reply!!
        assertTrue(servicesReply.contains("1️⃣ Coloração"))
        assertTrue(servicesReply.contains("2️⃣ Manicure"))
        assertFalse("Serviço sem profissional não pode aparecer no menu:\n$servicesReply", servicesReply.contains("Pedicure"))

        // Só Ana faz Manicure: o robô não pergunta com quem e já mostra os dias dela.
        val days = send("2")
        assertEquals(Step.DATE, days.session.step)
        assertEquals("ana", days.session.professional)
        assertFalse("Bia não faz Manicure e não pode aparecer:\n${days.reply}", days.reply!!.contains("Bia"))
        assertFalse(days.reply!!.contains("Qualquer disponível"))
    }

    @Test fun `single professional skips the question, back returns to services and booking keeps her`() = runBlocking {
        listOf("oi", "1").forEach { send(it) }
        assertEquals(Step.DATE, send("2").session.step) // Manicure, só Ana
        val back = send("voltar")
        assertEquals(Step.SERVICE, back.session.step)
        assertTrue(back.reply!!.contains("2️⃣ Manicure"))

        assertEquals(Step.DATE, send("2").session.step)
        assertEquals(Step.TIME, send("1").session.step)
        val review = send("1")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue("O nome aparece na conferência:\n${review.reply}", review.reply!!.contains("Ana"))
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("ana", db.dao().appointment(requireNotNull(confirmed.bookingId))!!.professionalId)
    }

    @Test fun `qualquer never offers days or books an ineligible professional`() = runBlocking {
        // Ocupa o horário 09:30 (now + 30 min) de Ana; Bia está livre quarta 09:30 e quinta, mas NÃO faz Manicure.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("ana-0930", "other", "ana", "manicure", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        send("oi")
        send("1")
        send("2") // Manicure
        val dateMenu = send("3") // Qualquer disponível (1=Ana, 2=Zeca, 3=Qualquer)
        assertEquals(Step.DATE, dateMenu.session.step)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
        assertFalse("Quinta só tem Bia (que não faz Manicure):\n${dateMenu.reply}", dateMenu.reply!!.contains("17/09"))

        // 09:30 está ocupado em Ana e não pode ser oferecido por conta de Bia.
        val timeMenu = send("1")
        assertEquals(Step.TIME, timeMenu.session.step)
        assertFalse("09:30 só tem Bia livre, não pode aparecer:\n${timeMenu.reply}", timeMenu.reply!!.contains("09:30"))
        assertTrue(timeMenu.reply!!.contains("1️⃣ 10:00"))

        // Agora ocupa 10:00 em Ana com menu aberto -> escolha 1 (10:00) deve ser recusada (nunca reservar Bia).
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("ana-1000", "other", "ana", "manicure", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )
        val retry = send("1")
        assertEquals(Step.TIME, retry.session.step)
        assertTrue(retry.reply!!.contains("acabou de ser ocupado"))
        assertTrue(db.dao().appointments().first().none { it.professionalId == "bia" })

        // Confirma o próximo livre (10:30) e verifica que ficou com Ana.
        assertEquals(Step.REVIEW, send("1").session.step)
        val confirmed = send("1")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("ana", db.dao().appointment(requireNotNull(confirmed.bookingId))!!.professionalId)
    }

    @Test fun `removing link while professional menu is open refuses stale choice and returns to start without empty menu`() = runBlocking {
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        send("oi")
        send("1")
        val menu = send("2") // Manicure -> 1=Ana, 2=Zeca, 3=Qualquer disponível
        assertEquals(Step.PROFESSIONAL, menu.session.step)

        // Remove os dois vínculos com Manicure enquanto o menu está aberto.
        replaceServicesForProfessional(db, "ana", emptyList())
        replaceServicesForProfessional(db, "barber2", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertNull(refused.session.professional)
        assertTrue(refused.reply!!.contains("Esse profissional mudou ou não está disponível."))
        assertTrue(refused.reply!!.contains("Nenhum profissional disponível"))
        assertFalse("Sem profissionais elegíveis não pode oferecer Qualquer disponível:\n${refused.reply}", refused.reply!!.contains("Qualquer disponível"))
    }

    @Test fun `removing link while choosing the day returns to start instead of empty days`() = runBlocking {
        // Entra até DATE para Manicure com Ana; o dono tira o vínculo antes de a cliente escolher o dia.
        listOf("oi", "1", "2").forEach { send(it) }
        replaceServicesForProfessional(db, "ana", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertFalse(refused.reply!!.contains("Nenhum dia disponível"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `any professional loses the only link while choosing the day returns to start instead of empty days`() = runBlocking {
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Zeca"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "manicure"))
        // Manicure -> 1=Ana, 2=Zeca, 3=Qualquer disponível. A cliente escolhe "Qualquer"; o salão tira os vínculos.
        listOf("oi", "1", "2", "3").forEach { send(it) }
        replaceServicesForProfessional(db, "ana", emptyList())
        replaceServicesForProfessional(db, "barber2", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertFalse("Não pode oferecer dias vazios:\n${refused.reply}", refused.reply!!.contains("Nenhum dia disponível"))
        assertFalse("Não pode dizer que o horário foi ocupado:\n${refused.reply}", refused.reply!!.contains("ocupado"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `removing link before review confirmation refuses and returns to start`() = runBlocking {
        // Entra até REVIEW para Manicure com Ana.
        listOf("oi", "1", "2", "1", "1").forEach { send(it) }
        replaceServicesForProfessional(db, "ana", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertTrue(refused.reply!!.contains("O profissional mudou ou não está mais disponível."))
        assertFalse("Sem ninguém para escolher, não pode pedir para escolher de novo:\n${refused.reply}", refused.reply!!.contains("Escolha novamente"))
        assertTrue(refused.reply!!.contains("Nenhum profissional disponível"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `rescheduling existing appointment through robot still works after removing service link`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("existing", "client", "ana", "manicure", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )
        // Ana deixa de fazer Manicure, mas o horário já marcado continua remarcável.
        replaceServicesForProfessional(db, "ana", emptyList())

        send("agendamentos")
        send("1")
        val dates = send("1") // Reagendar
        assertEquals(Step.DATE, dates.session.step)
        assertTrue(dates.reply!!.contains("1️⃣ Hoje 16/09"))
        val times = send("1")
        assertEquals(Step.TIME, times.session.step)
        assertEquals(Step.REVIEW, send("1").session.step)
        val done = send("1")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals(now + 30 * minute, db.dao().appointment("existing")!!.startsAtEpochMs)
    }

    @Test fun `service whose only linked active professional has no working hours is hidden and stale pick is refused`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "pedicure"))

        send("oi")
        val servicesReply = send("1").reply!!
        assertTrue(servicesReply.contains("1️⃣ Coloração"))
        assertTrue(servicesReply.contains("2️⃣ Manicure"))
        assertFalse("Serviço cuja única profissional não tem jornada deve ficar oculto:\n$servicesReply", servicesReply.contains("Pedicure"))

        // Quando Carol ganha jornada o serviço aparece; se perde antes da escolha, recusa com aviso.
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        send("oi", chat = "chat-stale-wh")
        val withPedicure = send("1", chat = "chat-stale-wh").reply!!
        assertTrue(withPedicure.contains("1️⃣ Coloração"))
        assertTrue(withPedicure.contains("2️⃣ Manicure"))
        assertTrue(withPedicure.contains("3️⃣ Pedicure"))

        dao.deleteWorkingHours("wh-carol-wed")
        val refused = send("3", chat = "chat-stale-wh")
        assertEquals(Step.SERVICE, refused.session.step)
        val refusedReply = refused.reply!!
        assertTrue(refusedReply.contains("Esse serviço mudou ou não está disponível."))
        assertTrue(refusedReply.contains("1️⃣ Coloração"))
        assertTrue(refusedReply.contains("2️⃣ Manicure"))
        assertFalse(refusedReply.contains("Pedicure"))
    }

    @Test fun `professional without free days is excluded from fallback menu and indices remap to remaining professionals`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        val dayMs = 24 * 60 * minute
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        send("oi", chat = "chat-excl")
        send("1", chat = "chat-excl")
        val pros = send("2", chat = "chat-excl") // Manicure: 1=Ana, 2=Carol, 3=Qualquer disponível
        assertEquals(Step.PROFESSIONAL, pros.session.step)
        assertTrue(pros.reply!!.contains("1️⃣ Ana"))
        assertTrue(pros.reply!!.contains("2️⃣ Carol"))

        val fallback = send("1", chat = "chat-excl")
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        val fallbackReply = fallback.reply!!
        assertTrue(fallbackReply.contains("*Ana* não tem horário livre nos próximos 7 dias. Escolha outro profissional:"))
        assertTrue(fallbackReply.contains("1️⃣ Carol"))
        assertTrue(fallbackReply.contains("2️⃣ Qualquer disponível"))
        assertEquals(
            listOf("carol", "qualquer"),
            MenuSnapshot.read(db.menus().get("chat-excl"))?.items?.map { it.id },
        )

        val dateMenu = send("1", chat = "chat-excl")
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("carol", dateMenu.session.professional)
        assertTrue(dateMenu.reply!!.contains("1️⃣ Hoje 16/09"))
    }

    @Test fun `undelivered fallback professional menu keeps excluded professional hidden on retry`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        val dayMs = 24 * 60 * minute
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        suspend fun sendOp(text: String, chat: String): ProcessResult =
            PersistentConversationCoordinator(db).process("op-${seq++}", chat, "client", text, now, preservePendingPrompt = true)

        suspend fun deliver(outboxId: String?) {
            assertEquals(
                SendResult.Sent,
                OutboxDispatcher(db, FakeMessagingAdapter(), pauseGate = { false }).dispatch(requireNotNull(outboxId)),
            )
        }

        val chat = "chat-excl-undelivered"
        deliver(sendOp("oi", chat).outboxId)
        deliver(sendOp("1", chat).outboxId)
        deliver(sendOp("2", chat).outboxId) // Manicure: 1=Ana, 2=Carol, 3=Qualquer

        val fallback = sendOp("1", chat)
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        val fallbackId = requireNotNull(fallback.outboxId)
        val savedFallback = MenuSnapshot.read(db.menus().get(chat))
        assertEquals(listOf("ana"), savedFallback?.excludedProfessionalIds)
        assertEquals(listOf("carol", "qualquer"), savedFallback?.items?.map { it.id })

        assertTrue(
            OutboxDispatcher(db, FakeMessagingAdapter(fail = true), pauseGate = { false })
                .dispatch(fallbackId) is SendResult.Failed,
        )
        assertEquals("FAILED", dao.outboxMessage(fallbackId)?.state)

        val retry = sendOp("1", chat)
        assertEquals(Step.PROFESSIONAL, retry.session.step)
        assertNull(retry.session.professional)
        val retrySnapshot = MenuSnapshot.read(db.menus().get(chat))
        assertEquals(listOf("ana"), retrySnapshot?.excludedProfessionalIds)
        assertEquals(listOf("carol", "qualquer"), retrySnapshot?.items?.map { it.id })
        assertTrue(retry.reply!!.contains("1️⃣ Carol"))
        assertFalse("Ana não pode reaparecer ao reenviar menu não entregue:\n${retry.reply}", retry.reply!!.contains("Ana"))

        deliver(retry.outboxId)
        val dateMenu = sendOp("1", chat)
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("carol", dateMenu.session.professional)
    }

    @Test fun `paginating fallback professional menu with 10 plus professionals keeps excluded professionals out and avoids duplicates`() = runBlocking {
        val dao = db.dao()
        val extraIds = (1..10).map { "p%02d".format(it) }
        for ((index, id) in extraIds.withIndex()) {
            val label = "Prof %02d".format(index + 1)
            dao.saveProfessional(ProfessionalEntity(id, label))
            dao.saveProfessionalService(ProfessionalServiceEntity(id, "manicure"))
            dao.saveWorkingHours(WorkingHoursEntity("wh-$id-wed", id, 3, 9 * 60, 18 * 60))
        }
        val dayMs = 24 * 60 * minute
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        val chat = "chat-excl-pages"
        send("oi", chat = chat)
        send("1", chat = chat)
        val initial = send("2", chat = chat) // Manicure: Ana + p01..p10 + qualquer (12 itens)
        assertEquals(Step.PROFESSIONAL, initial.session.step)
        assertEquals("ana", MenuSnapshot.read(db.menus().get(chat))?.items?.first()?.id)

        // Escolhe Ana (1) -> sobram p01..p10 + qualquer (11 itens; menusOnly=true reserva vaga de "Voltar":
        // página 0 com 8 itens + 9 Ver mais + 10 Voltar; página 1 com 3 itens + 4 Anteriores + 5 Voltar).
        val page0 = send("1", chat = chat)
        assertEquals(Step.PROFESSIONAL, page0.session.step)
        val page0Snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        val page0Ids = page0Snap.items.map { it.id }
        assertEquals(listOf("ana"), page0Snap.excludedProfessionalIds)
        assertEquals(listOf("p01", "p02", "p03", "p04", "p05", "p06", "p07", "p08"), page0Ids)
        assertTrue(page0Snap.hasMore)
        assertFalse(page0Snap.hasPrevious)
        assertTrue(page0Snap.hasBack)
        assertEquals(9, page0Snap.moreOptionNumber())

        // "Ver mais" (9) -> página 1 contém p09, p10 e qualquer, sem duplicar p08 nem trazer Ana de volta.
        val page1 = send("9", chat = chat)
        assertEquals(Step.PROFESSIONAL, page1.session.step)
        val page1Snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        val page1Ids = page1Snap.items.map { it.id }
        assertEquals(listOf("ana"), page1Snap.excludedProfessionalIds)
        assertEquals(listOf("p09", "p10", "qualquer"), page1Ids)
        assertFalse(page1Snap.hasMore)
        assertTrue(page1Snap.hasPrevious)
        assertTrue(page1Snap.hasBack)
        assertEquals(4, page1Snap.previousOptionNumber())
        assertTrue((page0Ids intersect page1Ids.toSet()).isEmpty())

        // "Anteriores" (4) -> volta para página 0 mantendo Ana excluída.
        val backToPage0 = send("4", chat = chat)
        assertEquals(Step.PROFESSIONAL, backToPage0.session.step)
        val backSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana"), backSnap.excludedProfessionalIds)
        assertEquals(page0Ids, backSnap.items.map { it.id })
        assertFalse("ana" in backSnap.items.map { it.id })

        // Acumulação: se p01 também ficar sem vaga, ambas (ana e p01) permanecem excluídas nas duas páginas
        // (10 itens restantes: p02..p09 + 9 Ver mais; depois p10 e qualquer).
        dao.saveTimeBlock(TimeBlockEntity("vac-p01", "p01", now - dayMs, now + 8 * dayMs, "Férias"))
        val afterSecondExcluded = send("1", chat = chat)
        assertEquals(Step.PROFESSIONAL, afterSecondExcluded.session.step)
        val secondSnap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "p01"), secondSnap.excludedProfessionalIds)
        assertEquals(
            listOf("p02", "p03", "p04", "p05", "p06", "p07", "p08", "p09"),
            secondSnap.items.map { it.id },
        )
        assertTrue(secondSnap.hasMore)
        assertEquals(9, secondSnap.moreOptionNumber())

        val secondPage1 = send("9", chat = chat)
        assertEquals(Step.PROFESSIONAL, secondPage1.session.step)
        val secondPage1Snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "p01"), secondPage1Snap.excludedProfessionalIds)
        assertEquals(listOf("p10", "qualquer"), secondPage1Snap.items.map { it.id })
        assertFalse(secondPage1Snap.hasMore)
        assertTrue(secondPage1Snap.hasPrevious)
        assertEquals(3, secondPage1Snap.previousOptionNumber())
    }

    @Test fun `excludedProfessionalIds survives DATE and TIME snapshots and accumulates when another professional loses all slots`() = runBlocking {
        val dao = db.dao()
        dao.saveProfessional(ProfessionalEntity("carol", "Carol"))
        dao.saveProfessionalService(ProfessionalServiceEntity("carol", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-carol-wed", "carol", 3, 9 * 60, 18 * 60))
        dao.saveProfessional(ProfessionalEntity("duda", "Duda"))
        dao.saveProfessionalService(ProfessionalServiceEntity("duda", "manicure"))
        dao.saveWorkingHours(WorkingHoursEntity("wh-duda-wed", "duda", 3, 9 * 60, 18 * 60))
        val dayMs = 24 * 60 * minute
        dao.saveTimeBlock(TimeBlockEntity("vac-ana", "ana", now - dayMs, now + 8 * dayMs, "Férias"))

        val chat = "chat-excl-date-time"
        send("oi", chat = chat)
        send("1", chat = chat)
        send("2", chat = chat) // Manicure: 1=Ana, 2=Carol, 3=Duda, 4=Qualquer
        val fallback = send("1", chat = chat) // Ana sem vaga -> excluída
        assertEquals(Step.PROFESSIONAL, fallback.session.step)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)

        val dateMenu = send("1", chat = chat) // Carol
        assertEquals(Step.DATE, dateMenu.session.step)
        assertEquals("carol", dateMenu.session.professional)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)

        val timeMenu = send("1", chat = chat) // Hoje
        assertEquals(Step.TIME, timeMenu.session.step)
        assertEquals(listOf("ana"), MenuSnapshot.read(db.menus().get(chat))?.excludedProfessionalIds)

        // Carol perde todas as vagas antes da escolha do horário -> TIME volta para dateMenu e acumula ana + carol.
        dao.saveTimeBlock(TimeBlockEntity("vac-carol", "carol", now - dayMs, now + 8 * dayMs, "Férias"))
        val afterCarolFull = send("1", chat = chat)
        assertEquals(Step.PROFESSIONAL, afterCarolFull.session.step)
        val snap = requireNotNull(MenuSnapshot.read(db.menus().get(chat)))
        assertEquals(listOf("ana", "carol"), snap.excludedProfessionalIds)
        assertEquals(listOf("duda", "qualquer"), snap.items.map { it.id })
    }
}
