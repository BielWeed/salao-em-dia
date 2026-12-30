package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.freeSlots
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationPreferencesEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Testes de regressão (TDD) para os 9 defeitos da Correção C na conversa e agendamento do robô.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ConversationBugFixesTest {
    private lateinit var db: AppDatabase
    // Quarta-feira 2026-09-16 às 09:00 America/Sao_Paulo (ISO dayOfWeek = 3).
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var seq = 0

    private suspend fun send(
        text: String,
        chat: String = "chat",
        clientId: String = "client",
        at: Long = now,
    ): ProcessResult = PersistentConversationCoordinator(db).process("fix-${seq++}", chat, clientId, text, at)

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        db.dao().saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
        db.dao().saveClient(ClientEntity("other", "Carlos", "", source = null, nameConfirmed = true))
        db.dao().saveClient(ClientEntity("wa-client", "Marcos", "", source = "whatsapp", nameConfirmed = true))
    }

    @After
    fun tearDown() {
        db.close()
    }

    // Pedido do dono 16/12: depois do último horário do dia, o menu de dias não oferece "Hoje".
    @Test
    fun `date menu hides today once no slot is left and hides fully booked days`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("thu", "barber", 4, 9 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("fri", "barber", 5, 9 * 60, 10 * 60))
        // Sexta 18/09 lotada: único horário possível (09:00-10:00, serviço de 30 min) todo ocupado.
        val fridayNine = Instant.parse("2026-09-18T12:00:00Z").toEpochMilli()
        db.dao().insertAppointment(AppointmentEntity("fri-1", "other", "barber", "cut", fridayNine, fridayNine + 60 * minute, "CONFIRMED"))
        // Quarta 18:40 em São Paulo: expediente de hoje já acabou.
        val evening = Instant.parse("2026-09-16T21:40:00Z").toEpochMilli()
        val dateMenu = listOf("oi", "1", "1", "1").map { send(it, chat = "late", at = evening) }.last()
        assertEquals(Step.DATE, dateMenu.session.step)
        val reply = dateMenu.reply!!
        assertFalse("Hoje não pode aparecer sem horário livre: $reply", reply.contains("Hoje"))
        assertTrue(reply, reply.contains("Amanhã 17/09"))
        assertFalse("Dia lotado não pode aparecer: $reply", reply.contains("18/09"))

        // Controle: de manhã, com horário livre, "Hoje" continua no menu.
        val morning = listOf("oi", "1", "1", "1").map { send(it, chat = "early") }.last()
        assertTrue(morning.reply!!, morning.reply!!.contains("Hoje 16/09"))
    }

    // Defeito 1: "0" depois de concluir gera bookingKey novo e permite concluir o 2º agendamento.
    @Test
    fun `defect 1 - zero after completing booking generates fresh booking key and books second appointment`() = runBlocking {
        val first = listOf("oi", "1", "1", "1", "1", "1", "1")
            .map { send(it, chat = "wa-chat", clientId = "wa-client") }
            .last()
        assertEquals(Step.COMPLETE, first.session.step)
        val firstBookingId = requireNotNull(first.bookingId)
        assertEquals(1, db.dao().upcoming("wa-client", now).size)

        val mainAfterZero = send("0", chat = "wa-chat", clientId = "wa-client")
        assertEquals(Step.SERVICE, mainAfterZero.session.step)
        assertTrue(mainAfterZero.reply!!.contains("1️⃣ *Agendar horário*"))
        val renewedKey = db.dao().conversation("wa-chat")!!.bookingKey
        assertNotEquals("Enviar '0' após COMPLETE deve gerar novo bookingKey", firstBookingId, renewedKey)

        val second = listOf("1", "1", "1", "1", "1", "1")
            .map { send(it, chat = "wa-chat", clientId = "wa-client") }
            .last()
        assertEquals(Step.COMPLETE, second.session.step)
        assertNotEquals(firstBookingId, second.bookingId)
        assertEquals(2, db.dao().upcoming("wa-client", now).size)

        // Com 2 agendamentos futuros, enviar "0" e tentar um 3º respeita o limite de 2 agendamentos.
        // O aviso do limite sai já no "1" (Agendar), antes de o cliente escolher serviço, profissional, dia e hora.
        val third = listOf("0", "1")
            .map { send(it, chat = "wa-chat", clientId = "wa-client") }
            .last()
        assertEquals(Step.SERVICE, third.session.step)
        assertEquals("MAIN", db.menus().get("wa-chat")?.kind)
        assertEquals(
            "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.\n\n" +
                "2️⃣ *Consultar ou alterar agendamento*\n" +
                "3️⃣ *Falar com atendente*\n" +
                "0️⃣ Menu principal",
            third.reply,
        )
        assertEquals(2, db.dao().upcoming("wa-client", now).size)
    }

    // Defeito 2: Remarcar com serviço ou profissional desativado não entra em DATE/TIME e orienta cancelar ou falar com atendente.
    @Test
    fun `defect 2 - reschedule with inactive service or professional refuses before date and guides cancel or attendant`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-svc", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )

        // Subcaso A: serviço desativado.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = false))
        send("agendamentos", chat = "chat-svc")
        send("1", chat = "chat-svc")
        val refusedService = send("1", chat = "chat-svc")
        assertNotEquals(Step.DATE, refusedService.session.step)
        assertNotEquals(Step.TIME, refusedService.session.step)
        assertEquals(Step.START, refusedService.session.step)
        assertNull(db.menus().get("chat-svc"))
        assertTrue(refusedService.reply!!.contains("cancelar", ignoreCase = true))
        assertTrue(refusedService.reply!!.contains("*3* para falar com o salão"))
        assertTrue(refusedService.reply!!.contains("0️⃣ Menu principal"))

        // Próximo "0" volta limpo ao menu principal.
        val backMain = send("0", chat = "chat-svc")
        assertTrue(backMain.reply!!.contains("1️⃣ *Agendar horário*"))

        // Subcaso B: serviço ativo, profissional desativado.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990, active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        send("agendamentos", chat = "chat-prof")
        send("1", chat = "chat-prof")
        val refusedProf = send("1", chat = "chat-prof")
        assertNotEquals(Step.DATE, refusedProf.session.step)
        assertNotEquals(Step.TIME, refusedProf.session.step)
        assertEquals(Step.START, refusedProf.session.step)
        assertNull(db.menus().get("chat-prof"))
        assertTrue(refusedProf.reply!!.contains("cancelar", ignoreCase = true))
        assertTrue(refusedProf.reply!!.contains("*3* para falar com o salão"))
        assertTrue(refusedProf.reply!!.contains("0️⃣ Menu principal"))

        // Cancelar esse mesmo agendamento continua funcionando normalmente.
        send("agendamentos", chat = "chat-prof")
        send("1", chat = "chat-prof")
        val cancelReview = send("2", chat = "chat-prof")
        assertEquals(Step.REVIEW, cancelReview.session.step)
        val cancelled = send("1", chat = "chat-prof")
        assertEquals(Step.COMPLETE, cancelled.session.step)
        assertEquals("CANCELLED", db.dao().appointment("bk-svc")!!.status)
    }

    // Defeito 3: Remarcar após alterar duração do serviço usa a duração original em timeMenu e slotFreeFor.
    @Test
    fun `defect 3 - reschedule timeMenu and slotFreeFor use original appointment duration after service change`() = runBlocking {
        // Agenda um corte de 60 min (11:00..12:00) e depois reduz o catálogo para 30 min.
        db.dao().saveService(ServiceEntity("cut", "Corte", 60, 1990))
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("mine60", "client", "barber", "cut", now + 120 * minute, now + 180 * minute, "CONFIRMED"),
            ),
        )
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))

        send("agendamentos")
        send("1")
        assertEquals(Step.DATE, send("1").session.step)
        val times = send("1")
        assertEquals(Step.TIME, times.session.step)
        // Com duração original de 60 min (09:00..18:00, now=09:00, 11:00 ocupado): 1=10:00, 2=12:00 (não 09:30 / 10:30).
        assertTrue("Grade deve usar passo de 60 min com 10:00:\n${times.reply}", times.reply!!.contains("1️⃣ 10:00"))
        assertTrue("Grade deve pular 11:00 e oferecer 12:00:\n${times.reply}", times.reply!!.contains("2️⃣ 12:00"))
        assertFalse("Grade de remarcação não pode usar nova duração de 30 min (09:30):\n${times.reply}", times.reply!!.contains("09:30"))
        assertFalse("Grade de remarcação não pode usar nova duração de 30 min (10:30):\n${times.reply}", times.reply!!.contains("10:30"))

        // Ocupa 10:30..11:00 (conflita com [10:00, 11:00) de 60 min, mas não conflitaria com [10:00, 10:30) de 30 min).
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("mid", "other", "barber", "cut", now + 90 * minute, now + 120 * minute, "CONFIRMED"),
            ),
        )
        val blockedPick = send("1")
        assertEquals(Step.TIME, blockedPick.session.step)
        assertTrue(blockedPick.reply!!.contains("acabou de ser ocupado"))
        assertFalse(blockedPick.reply!!.contains("10:00"))
        assertTrue(blockedPick.reply!!.contains("1️⃣ 12:00"))

        // Escolher 12:00 conclui mantendo 60 min (12:00..13:00).
        assertEquals(Step.REVIEW, send("1").session.step)
        val done = send("1")
        assertEquals(Step.COMPLETE, done.session.step)
        val moved = db.dao().appointment("mine60")!!
        assertEquals(now + 180 * minute, moved.startsAtEpochMs)
        assertEquals(now + 240 * minute, moved.endsAtEpochMs)
    }

    // Defeito 4: slotFreeFor exige profissional ativo e janela completa em workingHoursFor (inclusive com "qualquer").
    @Test
    fun `defect 4 - slotFreeFor rejects slot when only other barber is off duty or selected barber became inactive`() = runBlocking {
        // Pedro está ativo, mas só trabalha na quinta (dia 4) — está de folga na quarta (dia 3).
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("thu2", "barber2", 4, 9 * 60, 18 * 60))

        // Lista de profissionais: 1=João, 2=Pedro, 3=Qualquer disponível.
        send("oi", chat = "any-chat")
        send("1", chat = "any-chat")
        send("1", chat = "any-chat")
        send("3", chat = "any-chat") // Qualquer disponível
        val timeMenu = send("1", chat = "any-chat") // Hoje 16/09 (quarta)
        assertEquals(Step.TIME, timeMenu.session.step)
        assertTrue(timeMenu.reply!!.contains("1️⃣ 09:30"))

        // Ocupa 09:30..10:00 de João; Pedro está de folga quarta, logo 09:30 não tem ninguém elegível.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("busy-joao", "other", "barber", "cut", now + 30 * minute, now + 60 * minute, "CONFIRMED"),
            ),
        )
        val pickedAny = send("1", chat = "any-chat")
        assertEquals("Não deve avançar para REVIEW quando o único outro profissional está de folga", Step.TIME, pickedAny.session.step)
        assertTrue(pickedAny.reply!!.contains("acabou de ser ocupado"))
        assertFalse(pickedAny.reply!!.contains("1️⃣ 09:30"))
        assertTrue(pickedAny.reply!!.contains("1️⃣ 10:00"))

        // Profissional específico desativado após abrir o menu de horários também é recusado em slotFreeFor.
        send("oi", chat = "spec-chat")
        send("1", chat = "spec-chat")
        send("1", chat = "spec-chat")
        send("1", chat = "spec-chat") // João
        assertEquals(Step.TIME, send("1", chat = "spec-chat").session.step)
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        val pickedInactive = send("1", chat = "spec-chat")
        assertNotEquals("Profissional inativo não pode ser aceito por slotFreeFor", Step.REVIEW, pickedInactive.session.step)
    }

    // Defeito 5: Hora ambígua no fim do horário de verão (America/New_York em 2026-11-01) é filtrada em freeSlots e availableSlots.
    @Test
    fun `defect 5 - ambiguous DST fallback hours in America New York on 2026-11-01 are excluded from freeSlots and time menu`() = runBlocking {
        val ny = ZoneId.of("America/New_York")
        val dstEndDate = LocalDate.of(2026, 11, 1) // Domingo (ISO dayOfWeek = 7)
        val dstNow = LocalDateTime.of(dstEndDate, LocalTime.of(0, 0)).atZone(ny).toInstant().toEpochMilli()
        val nyHours = listOf(WorkingHoursEntity("ny-sun", "barber", 7, 0, 4 * 60))

        // Confirma que 01:00 e 01:30 são realmente ambíguos em America/New_York nessa data.
        assertEquals(2, ny.rules.getValidOffsets(LocalDateTime.of(dstEndDate, LocalTime.of(1, 0))).size)
        assertEquals(2, ny.rules.getValidOffsets(LocalDateTime.of(dstEndDate, LocalTime.of(1, 30))).size)

        val computed = freeSlots(
            date = dstEndDate,
            durationMs = 30 * minute,
            nowEpochMs = dstNow,
            zone = ny,
            workingHours = nyHours,
            blocks = emptyList(),
            appointments = emptyList(),
            professionalId = "barber",
        )
        assertEquals(
            listOf(
                LocalTime.of(0, 30),
                LocalTime.of(2, 0),
                LocalTime.of(2, 30),
                LocalTime.of(3, 0),
                LocalTime.of(3, 30),
            ),
            computed,
        )

        // Fluxo completo pelo coordenador não oferece 01:00/01:30 e conclui 02:00 sem erro.
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = ny.id))
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(nyHours.single())

        send("oi", chat = "ny-chat", at = dstNow)
        send("1", chat = "ny-chat", at = dstNow)
        send("1", chat = "ny-chat", at = dstNow)
        send("1", chat = "ny-chat", at = dstNow)
        val times = send("1", chat = "ny-chat", at = dstNow)
        assertEquals(Step.TIME, times.session.step)
        assertTrue(times.reply!!.contains("1️⃣ 00:30"))
        assertTrue(times.reply!!.contains("2️⃣ 02:00"))
        assertFalse("Hora ambígua 01:00 não pode aparecer no menu:\n${times.reply}", times.reply!!.contains("01:00"))
        assertFalse("Hora ambígua 01:30 não pode aparecer no menu:\n${times.reply}", times.reply!!.contains("01:30"))

        val review = send("2", chat = "ny-chat", at = dstNow)
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 02:00"))
        val confirmed = send("1", chat = "ny-chat", at = dstNow)
        assertEquals(Step.COMPLETE, confirmed.session.step)
        val expectedStart = LocalDateTime.of(dstEndDate, LocalTime.of(2, 0)).atZone(ny).toInstant().toEpochMilli()
        assertEquals(expectedStart, db.dao().appointment(requireNotNull(confirmed.bookingId))!!.startsAtEpochMs)
    }

    // Defeito 6: Digitar "cancelar"/"reagendar" em APPOINTMENTS ou ACTION pede o número da etapa atual, sem vazar para serviços.
    @Test
    fun `defect 6 - typing cancelar or reagendar in appointments or action menus stays in current menu`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("mine", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )

        send("agendamentos")
        assertEquals("APPOINTMENTS", db.menus().get("chat")?.kind)
        for (typed in listOf("cancelar", "reagendar", "cancelar 1", "reagendar mine")) {
            val result = send(typed)
            assertEquals("Menu APPOINTMENTS deve permanecer ativo para '$typed'", "APPOINTMENTS", db.menus().get("chat")?.kind)
            assertTrue("Entrada '$typed' deve marcar unrecognizedInput", result.unrecognizedInput)
            assertTrue("Deve pedir número da lista para '$typed':\n${result.reply}", result.reply!!.contains("Escolha um *número* da lista:"))
            assertTrue(result.reply!!.contains("1️⃣ Corte com João"))
            assertTrue(result.reply!!.contains("0️⃣ Menu principal"))
            assertFalse("Não pode vazar para a lista de serviços para '$typed':\n${result.reply}", result.reply!!.contains("Escolha um serviço"))
        }

        // Seleciona o agendamento e entra em ACTION.
        val actionMenu = send("1")
        assertEquals("ACTION", db.menus().get("chat")?.kind)
        assertTrue(actionMenu.reply!!.contains("1️⃣ *Reagendar*"))

        for (typed in listOf("cancelar 1", "reagendar mine")) {
            val result = send(typed)
            assertEquals("Menu ACTION deve permanecer ativo para '$typed'", "ACTION", db.menus().get("chat")?.kind)
            assertTrue("Entrada '$typed' deve marcar unrecognizedInput", result.unrecognizedInput)
            assertTrue(
                "Deve pedir número da ação para '$typed':\n${result.reply}",
                result.reply!!.contains("Responda *1* para reagendar, *2* para cancelar, *3* para voltar ou *0* para o menu principal."),
            )
            assertFalse("Não pode vazar para a lista de serviços para '$typed':\n${result.reply}", result.reply!!.contains("Escolha um serviço"))
        }

        // Escolher "2" ainda abre a confirmação de cancelamento normalmente.
        val review = send("2")
        assertEquals(Step.REVIEW, review.session.step)
        assertEquals(ConversationMode.CANCEL, review.session.mode)
    }

    // Defeito 7: "voltar" em RESCHEDULE + DATE nunca manda texto cru; volta ao cartão do agendamento e dali aos dias numerados.
    @Test
    fun `defect 7 - voltar at reschedule date step returns to the appointment card`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("mine", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )

        send("agendamentos")
        send("1")
        assertEquals(Step.DATE, send("1").session.step)

        val card = send("voltar")
        assertTrue("Deve mostrar o cartão:\n${card.reply}", card.reply!!.contains("1️⃣ *Reagendar*\n2️⃣ *Cancelar*"))
        assertFalse(card.reply!!.contains("Informe a nova data"))
        assertEquals("ACTION", db.menus().get("chat")?.kind)

        val back = send("1")
        assertEquals(Step.DATE, back.session.step)
        assertEquals(ConversationMode.RESCHEDULE, back.session.mode)
        assertEquals("mine", back.session.targetAppointmentId)
        assertEquals("DATE", db.menus().get("chat")?.kind)
        assertTrue("Deve reexibir dias numerados:\n${back.reply}", back.reply!!.contains("1️⃣ Hoje 16/09"))
        assertTrue(back.reply!!.contains("Responda com o *número* do dia."))
        assertTrue(back.reply!!.contains("0️⃣ Menu principal"))
        assertFalse("Não pode enviar texto cru sem menu:\n${back.reply}", back.reply!!.contains("Informe a nova data"))

        // Continua remarcando normalmente pelo número.
        assertEquals(Step.TIME, send("1").session.step)
        assertEquals(Step.REVIEW, send("1").session.step)
        assertEquals(Step.COMPLETE, send("1").session.step)
    }

    // Defeito 8: Após recusa por limite de 2 agendamentos, MAIN permanece ativo e texto inválido reexibe MAIN_LINES;
    // em confirmExisting (horário já começado, defect 8b), próxima mensagem reabre o menu principal limpo.
    @Test
    fun `defect 8 - after booking limit or started appointment refusal next message reopens main menu cleanly`() = runBlocking {
        // Subcaso A: recusa pelo limite de 2 agendamentos.
        repeat(2) {
            val booked = listOf("menu", "1", "1", "1", "1", "1", "1")
                .map { send(it, chat = "limit-chat", clientId = "wa-client") }
                .last()
            assertEquals(Step.COMPLETE, booked.session.step)
        }
        val limited = listOf("menu", "1")
            .map { send(it, chat = "limit-chat", clientId = "wa-client") }
            .last()
        assertEquals(Step.SERVICE, limited.session.step)
        assertEquals("MAIN", db.menus().get("limit-chat")?.kind)
        assertEquals(
            "Você já tem 2 horários marcados com a gente. Para marcar mais, fale direto com o salão.\n\n" +
                "2️⃣ *Consultar ou alterar agendamento*\n" +
                "3️⃣ *Falar com atendente*\n" +
                "0️⃣ Menu principal",
            limited.reply,
        )

        // Com o menu MAIN mantido ativo após a recusa, texto inválido ("ok") reexibe MAIN sem perder o estado.
        val nextAfterLimit = send("ok", chat = "limit-chat", clientId = "wa-client")
        assertEquals(Step.SERVICE, nextAfterLimit.session.step)
        assertTrue(nextAfterLimit.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("limit-chat")?.kind)
        assertTrue(nextAfterLimit.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(nextAfterLimit.reply!!.contains("Escolha um serviço"))

        // Logo após a recusa, "2", "menu", "0" e "3" funcionam diretamente.
        assertEquals(Step.SERVICE, send("1", chat = "limit-chat", clientId = "wa-client").session.step)
        val appts = send("2", chat = "limit-chat", clientId = "wa-client")
        assertEquals("APPOINTMENTS", db.menus().get("limit-chat")?.kind)
        assertTrue(appts.reply!!.contains("1️⃣ Corte com João"))

        send("0", chat = "limit-chat", clientId = "wa-client")
        assertEquals(Step.SERVICE, send("1", chat = "limit-chat", clientId = "wa-client").session.step)
        val mainByWord = send("menu", chat = "limit-chat", clientId = "wa-client")
        assertEquals(Step.SERVICE, mainByWord.session.step)
        assertTrue(mainByWord.reply!!.contains("1️⃣ *Agendar horário*"))

        assertEquals(Step.SERVICE, send("1", chat = "limit-chat", clientId = "wa-client").session.step)
        val mainByZero = send("0", chat = "limit-chat", clientId = "wa-client")
        assertEquals(Step.SERVICE, mainByZero.session.step)
        assertTrue(mainByZero.reply!!.contains("1️⃣ *Agendar horário*"))

        assertEquals(Step.SERVICE, send("1", chat = "limit-chat", clientId = "wa-client").session.step)
        assertEquals(Step.HUMAN, send("3", chat = "limit-chat", clientId = "wa-client").session.step)

    }

    @Test
    fun `defect 8b - after started appointment refusal next message reopens main menu cleanly`() = runBlocking {
        // Subcaso B: confirmExisting com horário já começado.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("soon", "client", "barber", "cut", now + 10 * minute, now + 40 * minute, "CONFIRMED"),
            ),
        )
        send("agendamentos", chat = "started-chat", at = now)
        send("1", chat = "started-chat", at = now)
        assertEquals(Step.REVIEW, send("2", chat = "started-chat", at = now).session.step)

        // 15 minutos depois (dentro do timeout de 30 min, mas após o início às 09:10).
        val startedRefusal = send("1", chat = "started-chat", at = now + 15 * minute)
        assertEquals(Step.START, startedRefusal.session.step)
        assertNull(db.menus().get("started-chat"))
        assertTrue(startedRefusal.reply!!.contains("Agendamento não encontrado ou indisponível."))

        val nextAfterStarted = send("ok", chat = "started-chat", at = now + 16 * minute)
        assertEquals(Step.SERVICE, nextAfterStarted.session.step)
        assertFalse(nextAfterStarted.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("started-chat")?.kind)
        assertTrue(nextAfterStarted.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(nextAfterStarted.reply!!.contains("Escolha um serviço"))
    }

    // Defeito 9: Resposta inválida na revisão (BOOK, RESCHEDULE e CANCEL) repete as opções numeradas usando o estilo ativo.
    @Test
    fun `defect 9 - invalid input at review repeats numbered options for booking reschedule and cancel`() = runBlocking {
        // Subcaso A: BOOK em estilo PADRAO.
        listOf("oi", "1", "1", "1", "1", "1").forEach { send(it, chat = "rev-book") }
        val invalidBook = send("talvez", chat = "rev-book")
        assertEquals(Step.REVIEW, invalidBook.session.step)
        assertTrue(invalidBook.unrecognizedInput)
        assertTrue(invalidBook.reply!!.contains(MessageTemplates.defaultBody("invalid")))
        assertTrue(invalidBook.reply!!.contains("1️⃣ *Confirmar*"))
        assertTrue(invalidBook.reply!!.contains("2️⃣ *Corrigir*"))
        assertTrue(invalidBook.reply!!.contains("0️⃣ Menu principal"))
        assertFalse(invalidBook.reply!!.contains("digite *voltar* ou *atendente*"))
        assertEquals(Step.COMPLETE, send("1", chat = "rev-book").session.step)

        // Subcaso B: RESCHEDULE em estilo PADRAO.
        send("agendamentos", chat = "rev-resched")
        send("1", chat = "rev-resched")
        send("1", chat = "rev-resched")
        send("1", chat = "rev-resched")
        assertEquals(Step.REVIEW, send("1", chat = "rev-resched").session.step)
        val invalidResched = send("99", chat = "rev-resched")
        assertEquals(Step.REVIEW, invalidResched.session.step)
        assertEquals(ConversationMode.RESCHEDULE, invalidResched.session.mode)
        assertTrue(invalidResched.unrecognizedInput)
        assertTrue(invalidResched.reply!!.contains("1️⃣ *Confirmar*"))
        assertTrue(invalidResched.reply!!.contains("2️⃣ *Corrigir*"))
        assertTrue(invalidResched.reply!!.contains("0️⃣ Menu principal"))
        assertFalse(invalidResched.reply!!.contains("digite *voltar* ou *atendente*"))

        // Subcaso C: CANCEL em estilo FORMAL.
        db.dao().saveConversationPreferences(
            ConversationPreferencesEntity(stylePresetId = ConversationStyles.FORMAL, styleEmojis = false, styleFormal = true),
        )
        send("agendamentos", chat = "rev-cancel")
        send("1", chat = "rev-cancel")
        assertEquals(Step.REVIEW, send("2", chat = "rev-cancel").session.step)
        val invalidCancel = send("xyz", chat = "rev-cancel")
        assertEquals(Step.REVIEW, invalidCancel.session.step)
        assertEquals(ConversationMode.CANCEL, invalidCancel.session.mode)
        assertTrue(invalidCancel.unrecognizedInput)
        val formalInvalid = ConversationStyles.body("invalid", ConversationStyles.FORMAL, emojis = false, formal = true, concise = false)
        assertTrue(invalidCancel.reply!!.contains(formalInvalid))
        assertTrue(invalidCancel.reply!!.contains("1️⃣ *Confirmar cancelamento*"))
        assertTrue(invalidCancel.reply!!.contains("2️⃣ *Voltar ao menu*"))
        assertFalse(invalidCancel.reply!!.contains("2️⃣ *Corrigir*"))
        assertFalse(invalidCancel.reply!!.contains("digite *voltar* ou *atendente*"))
        assertEquals(Step.COMPLETE, send("1", chat = "rev-cancel").session.step)
    }

    @Test
    fun `empty appointments menu resets to start so next message reopens main menu without false error`() = runBlocking {
        send("oi", chat = "empty-appts")
        val empty = send("2", chat = "empty-appts")
        assertEquals(Step.START, empty.session.step)
        assertEquals("NO_APPOINTMENTS", db.menus().get("empty-appts")?.kind)
        assertTrue(empty.reply!!.contains("Você ainda não tem próximos horários marcados."))

        val next = send("ok", chat = "empty-appts")
        assertEquals(Step.SERVICE, next.session.step)
        assertFalse(next.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("empty-appts")?.kind)
        assertTrue(next.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(next.reply!!.contains("Escolha um serviço"))
    }

    @Test
    fun `stale appointment returns to start with zero footer without unavailable duplication`() = runBlocking {
        val original = AppointmentEntity("stale-bk", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED")
        assertTrue(BookingStore(db).reserve(original))

        send("agendamentos", chat = "stale-chat")
        send("1", chat = "stale-chat")
        assertEquals(Step.REVIEW, send("2", chat = "stale-chat").session.step)

        db.dao().updateAppointment(original.copy(startsAtEpochMs = now + 120 * minute, endsAtEpochMs = now + 150 * minute))

        val stale = send("1", chat = "stale-chat")
        assertEquals(Step.START, stale.session.step)
        assertNull(db.menus().get("stale-chat"))
        assertTrue(stale.reply!!.contains("Esse agendamento mudou ou não está disponível."))
        assertTrue(stale.reply!!.contains("0️⃣ Menu principal"))
        assertFalse(stale.reply!!.contains("Vamos escolher outro?"))

        val next = send("ok", chat = "stale-chat")
        assertEquals(Step.SERVICE, next.session.step)
        assertFalse(next.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("stale-chat")?.kind)
        assertTrue(next.reply!!.contains("1️⃣ *Agendar horário*"))
        assertFalse(next.reply!!.contains("Escolha um serviço"))
    }
}
