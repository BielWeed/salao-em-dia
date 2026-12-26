package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.*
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

        // Escolhe Manicure (opção 2) -> apenas Ana + Qualquer disponível (nunca Bia).
        val prosReply = send("2").reply!!
        assertTrue(prosReply.contains("1️⃣ Ana"))
        assertTrue(prosReply.contains("2️⃣ Qualquer disponível"))
        assertFalse("Bia não faz Manicure e não pode aparecer:\n$prosReply", prosReply.contains("Bia"))
    }

    @Test fun `qualquer never offers days or books an ineligible professional`() = runBlocking {
        // Ocupa o horário 09:30 (now + 30 min) de Ana; Bia está livre quarta 09:30 e quinta, mas NÃO faz Manicure.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("ana-0930", "other", "ana", "manicure", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        send("oi")
        send("1")
        send("2") // Manicure
        val dateMenu = send("2") // Qualquer disponível (1=Ana, 2=Qualquer)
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
        send("oi")
        send("1")
        val menu = send("2") // Manicure -> 1=Ana, 2=Qualquer disponível
        assertEquals(Step.PROFESSIONAL, menu.session.step)

        // Remove vínculo de Ana com Manicure enquanto o menu está aberto.
        replaceServicesForProfessional(db, "ana", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertNull(refused.session.professional)
        assertTrue(refused.reply!!.contains("Esse profissional mudou ou não está disponível."))
        assertTrue(refused.reply!!.contains("Nenhum profissional disponível"))
        assertFalse("Sem profissionais elegíveis não pode oferecer Qualquer disponível:\n${refused.reply}", refused.reply!!.contains("Qualquer disponível"))
    }

    @Test fun `removing link while choosing the day returns to start instead of empty days`() = runBlocking {
        // Entra até DATE para Manicure com Ana; o dono tira o vínculo antes de a cliente escolher o dia.
        listOf("oi", "1", "2", "1").forEach { send(it) }
        replaceServicesForProfessional(db, "ana", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertFalse(refused.reply!!.contains("Nenhum dia disponível"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `any professional loses the only link while choosing the day returns to start instead of empty days`() = runBlocking {
        // Manicure -> 1=Ana, 2=Qualquer disponível. A cliente escolhe "Qualquer"; o dono tira o único vínculo.
        listOf("oi", "1", "2", "2").forEach { send(it) }
        replaceServicesForProfessional(db, "ana", emptyList())

        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertFalse("Não pode oferecer dias vazios:\n${refused.reply}", refused.reply!!.contains("Nenhum dia disponível"))
        assertFalse("Não pode dizer que o horário foi ocupado:\n${refused.reply}", refused.reply!!.contains("ocupado"))
        assertTrue(db.dao().appointments().first().isEmpty())
    }

    @Test fun `removing link before review confirmation refuses and returns to start`() = runBlocking {
        // Entra até REVIEW para Manicure com Ana.
        listOf("oi", "1", "2", "1", "1", "1").forEach { send(it) }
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
}
