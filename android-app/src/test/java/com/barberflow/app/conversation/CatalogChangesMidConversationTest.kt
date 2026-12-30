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
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.FakeMessagingAdapter
import com.barberflow.app.messaging.SendResult
import kotlinx.coroutines.runBlocking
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

/**
 * Testes de regressão para alterações de cadastro no meio da conversa
 * (caça 24: C4, C3 e C2; caça H: H2, H3, H4, H5 e H6).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CatalogChangesMidConversationTest {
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
    ): ProcessResult = PersistentConversationCoordinator(db).process("cat-${seq++}", chat, clientId, text, at)

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = "America/Sao_Paulo"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        db.dao().saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
        db.dao().saveClient(ClientEntity("other", "Carlos", "", source = null, nameConfirmed = true))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `c4 - renaming professional or service during cancel succeeds across appointments action and confirm`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-cancel", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )

        val list = send("agendamentos", chat = "c4-cancel")
        assertTrue(list.reply!!.contains("1️⃣ Corte com Joao, quarta, 16/09/2026 às 10:00"))

        // Renomeia profissional entre APPOINTMENTS e escolha do item.
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        val action = send("1", chat = "c4-cancel")
        assertEquals("ACTION", db.menus().get("c4-cancel")?.kind)
        assertTrue(action.reply!!.contains("*Corte com João, quarta, 16/09/2026 às 10:00*"))
        assertTrue(action.reply.contains("2️⃣ *Cancelar*"))
        assertFalse(action.reply.contains("mudou ou não está disponível"))

        // Renomeia serviço entre ACTION e escolha de cancelar.
        db.dao().saveService(ServiceEntity("cut", "Corte Social", 30, 3500L, active = true))
        val review = send("2", chat = "c4-cancel")
        assertEquals(Step.REVIEW, review.session.step)
        assertEquals(ConversationMode.CANCEL, review.session.mode)
        assertTrue(review.reply!!.contains("Cancelar *Corte Social com João, quarta, 16/09/2026 às 10:00*?"))
        assertFalse(review.reply.contains("mudou ou não está disponível"))

        // Renomeia profissional novamente antes de confirmar o cancelamento.
        db.dao().saveProfessional(ProfessionalEntity("barber", "João Silva", active = true))
        val done = send("1", chat = "c4-cancel")
        assertEquals(Step.COMPLETE, done.session.step)
        assertEquals("CANCELLED", db.dao().appointment("bk-cancel")!!.status)
        assertTrue(done.reply!!.contains("Corte Social"))
        assertTrue(done.reply.contains("João Silva"))
        assertFalse(done.reply.contains("mudou ou não está disponível"))
    }

    @Test
    fun `c4 - renaming professional or service during reschedule succeeds across appointments action and confirm`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-resched", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )

        val list = send("agendamentos", chat = "c4-resched")
        assertTrue(list.reply!!.contains("1️⃣ Corte com Joao, quarta, 16/09/2026 às 11:00"))

        // Renomeia profissional antes de selecionar o agendamento em APPOINTMENTS.
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        val action = send("1", chat = "c4-resched")
        assertEquals("ACTION", db.menus().get("c4-resched")?.kind)
        assertTrue(action.reply!!.contains("*Corte com João, quarta, 16/09/2026 às 11:00*"))

        // Renomeia serviço antes de escolher Reagendar em ACTION.
        db.dao().saveService(ServiceEntity("cut", "Corte Social", 30, 3500L, active = true))
        val dates = send("1", chat = "c4-resched")
        assertEquals(Step.DATE, dates.session.step)
        assertTrue(dates.reply!!.contains("1️⃣ Hoje 16/09"))

        val times = send("1", chat = "c4-resched")
        assertEquals(Step.TIME, times.session.step)
        assertTrue(times.reply!!.contains("1️⃣ 09:30"))

        val review = send("1", chat = "c4-resched")
        assertEquals(Step.REVIEW, review.session.step)

        // Renomeia profissional antes da confirmação em confirmExisting.
        db.dao().saveProfessional(ProfessionalEntity("barber", "João Silva", active = true))
        val done = send("1", chat = "c4-resched")
        assertEquals(Step.COMPLETE, done.session.step)
        val moved = db.dao().appointment("bk-resched")!!
        assertEquals("CONFIRMED", moved.status)
        assertEquals(now + 30 * minute, moved.startsAtEpochMs)
        assertEquals(now + 60 * minute, moved.endsAtEpochMs)
        assertTrue(done.reply!!.contains("Corte Social"))
        assertTrue(done.reply.contains("João Silva"))
    }

    @Test
    fun `c4 - structural appointment change still fails and catalog rename in booking still rejects`() = runBlocking {
        val original = AppointmentEntity("bk-struct", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED")
        assertTrue(BookingStore(db).reserve(original))

        // Mudança real de horário em ACTION continua sendo recusada.
        send("agendamentos", chat = "c4-struct")
        assertEquals("ACTION", send("1", chat = "c4-struct").let { db.menus().get("c4-struct")?.kind })
        db.dao().updateAppointment(original.copy(startsAtEpochMs = now + 120 * minute, endsAtEpochMs = now + 150 * minute))
        val staleAtAction = send("2", chat = "c4-struct")
        assertEquals(Step.START, staleAtAction.session.step)
        assertTrue(staleAtAction.reply!!.contains("Esse agendamento mudou ou não está disponível."))

        // Menu de profissional em BOOK continua estrito ao renomear.
        send("oi", chat = "c4-book-prof")
        send("1", chat = "c4-book-prof")
        assertEquals(Step.PROFESSIONAL, send("1", chat = "c4-book-prof").session.step)
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        val renamedProf = send("1", chat = "c4-book-prof")
        assertEquals(Step.PROFESSIONAL, renamedProf.session.step)
        assertTrue(renamedProf.reply!!.contains("Esse profissional mudou ou não está disponível."))
    }

    @Test
    fun `c3 - any professional returns to start with unavailable professional warning when all professionals are paused`() = runBlocking {
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        // Caso A: pausa todos durante Step.DATE com "Qualquer disponível" (opção 3).
        send("oi", chat = "c3-date")
        send("1", chat = "c3-date")
        send("1", chat = "c3-date")
        assertEquals(Step.DATE, send("3", chat = "c3-date").session.step)

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        val dateResult = send("1", chat = "c3-date")
        assertEquals(Step.START, dateResult.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("c3-date")?.kind)
        val dateReply = requireNotNull(dateResult.reply)
        assertTrue("Deve avisar indisponibilidade do profissional:\n$dateReply", dateReply.contains("Esse profissional não está mais disponível."))
        assertTrue("Deve informar que não há profissional disponível:\n$dateReply", dateReply.contains("Nenhum profissional disponível no momento."))
        assertTrue(dateReply.contains("0️⃣ Menu principal"))
        assertFalse("Não pode mentir dizendo que o horário foi ocupado:\n$dateReply", dateReply.contains("ocupado", ignoreCase = true))
        assertFalse("Não pode responder Nenhum dia disponível:\n$dateReply", dateReply.contains("Nenhum dia disponível"))
        assertEquals("MAIN", send("ok", chat = "c3-date").let { db.menus().get("c3-date")?.kind })

        // Caso B: pausa todos durante Step.TIME com "Qualquer disponível".
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        listOf("oi", "1", "1", "3").forEach { send(it, chat = "c3-time") }
        assertEquals(Step.TIME, send("1", chat = "c3-time").session.step)

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        val timeResult = send("1", chat = "c3-time")
        assertEquals(Step.START, timeResult.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("c3-time")?.kind)
        val timeReply = requireNotNull(timeResult.reply)
        assertTrue("Deve avisar indisponibilidade do profissional:\n$timeReply", timeReply.contains("Esse profissional não está mais disponível."))
        assertTrue("Deve informar que não há profissional disponível:\n$timeReply", timeReply.contains("Nenhum profissional disponível no momento."))
        assertTrue(timeReply.contains("0️⃣ Menu principal"))
        assertFalse("Não pode mentir dizendo que o horário foi ocupado:\n$timeReply", timeReply.contains("ocupado", ignoreCase = true))
        assertFalse("Não pode responder Nenhum dia disponível:\n$timeReply", timeReply.contains("Nenhum dia disponível"))
        assertEquals("MAIN", send("ok", chat = "c3-time").let { db.menus().get("c3-time")?.kind })

        // Caso C: pausa todos durante Step.REVIEW com "Qualquer disponível".
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        listOf("oi", "1", "1", "3", "1").forEach { send(it, chat = "c3-review") }
        assertEquals(Step.REVIEW, send("1", chat = "c3-review").session.step)

        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = false))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        val reviewResult = send("1", chat = "c3-review")
        assertEquals(Step.START, reviewResult.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("c3-review")?.kind)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val reviewReply = requireNotNull(reviewResult.reply)
        assertTrue("Deve avisar indisponibilidade do profissional:\n$reviewReply", reviewReply.contains("O profissional mudou ou não está mais disponível."))
        assertTrue("Deve informar que não há profissional disponível:\n$reviewReply", reviewReply.contains("Nenhum profissional disponível no momento."))
        assertTrue(reviewReply.contains("0️⃣ Menu principal"))
        assertFalse("Não pode mentir dizendo que o horário foi ocupado:\n$reviewReply", reviewReply.contains("ocupado", ignoreCase = true))
        assertFalse("Não pode responder Nenhum dia disponível:\n$reviewReply", reviewReply.contains("Nenhum dia disponível"))
        assertFalse("Não pode pedir para escolher novamente sem profissionais:\n$reviewReply", reviewReply.contains("Escolha novamente antes de confirmar"))
        assertEquals("MAIN", send("ok", chat = "c3-review").let { db.menus().get("c3-review")?.kind })
    }

    @Test
    fun `c2 - reschedule stops immediately in date and time when service is deactivated`() = runBlocking {
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("bk-c2", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )

        // Subcaso A: serviço desativado enquanto cliente está em Step.DATE da remarcação.
        send("agendamentos", chat = "c2-resched-date")
        send("1", chat = "c2-resched-date")
        assertEquals(Step.DATE, send("1", chat = "c2-resched-date").session.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = false))
        val refusedAtDate = send("1", chat = "c2-resched-date")
        assertEquals(Step.START, refusedAtDate.session.step)
        assertNull(db.menus().get("c2-resched-date"))
        val dateReply = requireNotNull(refusedAtDate.reply)
        assertTrue(
            "Deve recusar remarcação por serviço indisponível em DATE:\n$dateReply",
            dateReply.contains("Não é possível remarcar este agendamento porque o serviço não está mais disponível."),
        )
        assertTrue(dateReply.contains("cancelar", ignoreCase = true))
        assertTrue(dateReply.contains("*3* para falar com o salão"))
        assertTrue(dateReply.contains("0️⃣ Menu principal"))
        assertEquals(now + 120 * minute, db.dao().appointment("bk-c2")!!.startsAtEpochMs)

        // Subcaso B: serviço desativado enquanto cliente está em Step.TIME da remarcação.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = true))
        send("agendamentos", chat = "c2-resched-time")
        send("1", chat = "c2-resched-time")
        send("1", chat = "c2-resched-time")
        assertEquals(Step.TIME, send("1", chat = "c2-resched-time").session.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = false))
        val refusedAtTime = send("1", chat = "c2-resched-time")
        assertEquals(Step.START, refusedAtTime.session.step)
        assertNull(db.menus().get("c2-resched-time"))
        val timeReply = requireNotNull(refusedAtTime.reply)
        assertTrue(
            "Deve recusar remarcação por serviço indisponível em TIME:\n$timeReply",
            timeReply.contains("Não é possível remarcar este agendamento porque o serviço não está mais disponível."),
        )
        assertFalse("Não pode dizer que o horário foi ocupado:\n$timeReply", timeReply.contains("ocupado", ignoreCase = true))
        assertEquals(now + 120 * minute, db.dao().appointment("bk-c2")!!.startsAtEpochMs)
    }

    @Test
    fun `c2 - booking stops with service changed notice in professional date and time without false occupied warning`() = runBlocking {
        // Segundo serviço ("Sobrancelha") ordenado após "Corte" para manter 1️⃣ Corte.
        db.dao().saveService(ServiceEntity("eyebrow", "Sobrancelha", 15, 2000L, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "eyebrow"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "eyebrow"))

        // Caso 1: duração alterada em Step.TIME quando o slot de 09:30 deixaria de caber (10:00 ocupado).
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("busy-1000", "other", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "c2-book-time") }
        val timeMenu = send("1", chat = "c2-book-time")
        assertEquals(Step.TIME, timeMenu.session.step)
        assertTrue(timeMenu.reply!!.contains("1️⃣ 09:30"))

        // Barbeiro aumenta Corte de 30 min para 60 min: 09:30..10:30 conflitaria com 10:00.
        db.dao().saveService(ServiceEntity("cut", "Corte", 60, 3500L, active = true))
        val atTime = send("1", chat = "c2-book-time")
        assertEquals(Step.SERVICE, atTime.session.step)
        assertEquals("SERVICES", db.menus().get("c2-book-time")?.kind)
        val timeReply = requireNotNull(atTime.reply)
        assertTrue(
            "Deve avisar que o serviço mudou com lista atualizada:\n$timeReply",
            timeReply.startsWith("Esse serviço mudou ou não está disponível. Confira a lista atualizada.\n\n"),
        )
        assertTrue("Lista atualizada deve mostrar a nova duração de 60 min:\n$timeReply", timeReply.contains("60 min"))
        assertFalse("Não pode mentir dizendo que o horário acabou de ser ocupado:\n$timeReply", timeReply.contains("ocupado", ignoreCase = true))

        // Caso 2: serviço alterado em Step.DATE.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = true))
        listOf("oi", "1", "1").forEach { send(it, chat = "c2-book-date") }
        assertEquals(Step.DATE, send("1", chat = "c2-book-date").session.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 4500L, active = true))
        val atDate = send("1", chat = "c2-book-date")
        assertEquals(Step.SERVICE, atDate.session.step)
        assertEquals("SERVICES", db.menus().get("c2-book-date")?.kind)
        val dateReply = requireNotNull(atDate.reply)
        assertTrue(dateReply.startsWith("Esse serviço mudou ou não está disponível. Confira a lista atualizada.\n\n"))
        assertTrue(dateReply.contains("R$ 45"))

        // Caso 3: serviço desativado em Step.PROFESSIONAL.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = true))
        send("oi", chat = "c2-book-prof")
        send("1", chat = "c2-book-prof")
        assertEquals(Step.PROFESSIONAL, send("1", chat = "c2-book-prof").session.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = false))
        val atProf = send("1", chat = "c2-book-prof")
        assertEquals(Step.SERVICE, atProf.session.step)
        assertEquals("SERVICES", db.menus().get("c2-book-prof")?.kind)
        val profReply = requireNotNull(atProf.reply)
        assertTrue(profReply.startsWith("Esse serviço mudou ou não está disponível. Confira a lista atualizada.\n\n"))
        assertTrue(profReply.contains("1️⃣ Sobrancelha"))
        assertFalse(profReply.contains("Corte"))
    }

    @Test
    fun `c2 - deactivating only service in confirm or time returns to start without contradictory retry prompt`() = runBlocking {
        // Caso A: único serviço desativado antes da confirmação em Step.REVIEW.
        listOf("oi", "1", "1", "1", "1").forEach { send(it, chat = "c2-only-confirm") }
        assertEquals(Step.REVIEW, send("1", chat = "c2-only-confirm").session.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = false))
        val confirmRefused = send("1", chat = "c2-only-confirm")
        assertEquals(Step.START, confirmRefused.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("c2-only-confirm")?.kind)
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val confirmReply = requireNotNull(confirmRefused.reply)
        assertEquals(
            "O serviço mudou ou não está mais disponível.\n\nNenhum serviço disponível no momento.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            confirmReply,
        )
        assertFalse("Não pode prefixar 'Confira novamente antes de confirmar.' sem serviços:\n$confirmReply", confirmReply.contains("Confira novamente antes de confirmar."))
        val reopenConfirm = send("ok", chat = "c2-only-confirm")
        assertEquals(Step.SERVICE, reopenConfirm.session.step)
        assertFalse(reopenConfirm.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("c2-only-confirm")?.kind)

        // Caso B: único serviço desativado durante Step.TIME também volta a START sem texto contraditório.
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = true))
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "c2-only-time") }
        assertEquals(Step.TIME, send("1", chat = "c2-only-time").session.step)

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3500L, active = false))
        val timeRefused = send("1", chat = "c2-only-time")
        assertEquals(Step.START, timeRefused.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("c2-only-time")?.kind)
        val timeReply = requireNotNull(timeRefused.reply)
        assertEquals(
            "Esse serviço mudou ou não está disponível.\n\nNenhum serviço disponível no momento.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            timeReply,
        )
        assertFalse(timeReply.contains("Confira a lista atualizada."))
        assertFalse(timeReply.contains("ocupado", ignoreCase = true))
        assertNotEquals(Step.REVIEW, timeRefused.session.step)
    }

    @Test
    fun `h2 - invalid input on service menu rebuilds list without deactivated or repriced service and remaps next number`() = runBlocking {
        // Ordem alfabética: 1️⃣ Barba, 2️⃣ Corte.
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))

        // Caso A: primeiro serviço desativado antes de entrada inválida -> remapeia 1️⃣ para Corte.
        send("oi", chat = "h2-deact")
        val initial = send("1", chat = "h2-deact")
        assertTrue(initial.reply!!.contains("1️⃣ Barba — R$ 25 · 20 min"))
        assertTrue(initial.reply!!.contains("2️⃣ Corte — R$ 35 · 30 min"))

        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = false))
        val retry = send("9", chat = "h2-deact")
        assertEquals(Step.SERVICE, retry.session.step)
        assertTrue(retry.unrecognizedInput)
        val retryReply = requireNotNull(retry.reply)
        assertFalse("Não pode reexibir serviço desativado:\n$retryReply", retryReply.contains("Barba"))
        assertTrue("Deve exibir Corte atualizado como opção 1:\n$retryReply", retryReply.contains("1️⃣ Corte — R$ 35 · 30 min"))
        assertTrue(retryReply.contains("0️⃣ Menu principal"))
        val savedMenu = requireNotNull(MenuSnapshot.read(db.menus().get("h2-deact")))
        assertEquals("SERVICES", savedMenu.kind)
        assertEquals(listOf("cut"), savedMenu.items.map { it.id })

        val picked = send("1", chat = "h2-deact")
        assertEquals(Step.PROFESSIONAL, picked.session.step)
        assertEquals("cut", picked.session.service)
        assertFalse(picked.reply!!.contains("mudou"))

        // Caso B: preço alterado antes de texto livre inválido -> atualiza preço e snapshot para o próximo "1".
        send("oi", chat = "h2-price")
        val beforePrice = send("1", chat = "h2-price")
        assertTrue(beforePrice.reply!!.contains("1️⃣ Corte — R$ 35 · 30 min"))

        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 5000L, active = true))
        val retryPrice = send("Corte", chat = "h2-price")
        assertEquals(Step.SERVICE, retryPrice.session.step)
        assertTrue(retryPrice.unrecognizedInput)
        val priceReply = requireNotNull(retryPrice.reply)
        assertTrue("Deve exibir o novo preço R$ 50:\n$priceReply", priceReply.contains("1️⃣ Corte — R$ 50 · 30 min"))
        assertFalse("Não pode reexibir preço antigo R$ 35:\n$priceReply", priceReply.contains("R$ 35"))

        val pickedRepriced = send("1", chat = "h2-price")
        assertEquals(Step.PROFESSIONAL, pickedRepriced.session.step)
        assertEquals("cut", pickedRepriced.session.service)

        // Caso C: todos os serviços desativados antes de entrada inválida -> limpa menu e volta a START.
        send("oi", chat = "h2-empty")
        assertTrue(send("1", chat = "h2-empty").reply!!.contains("1️⃣ Corte"))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 5000L, active = false))
        val emptyRetry = send("9", chat = "h2-empty")
        assertEquals(Step.START, emptyRetry.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("h2-empty")?.kind)
        assertTrue(emptyRetry.reply!!.contains("Nenhum serviço disponível no momento."))
        assertFalse(emptyRetry.reply!!.contains("Corte"))
    }

    @Test
    fun `h3 - invalid input on professional menu rebuilds list without paused professional and remaps next number`() = runBlocking {
        // Ordem alfabética: 1️⃣ Joao, 2️⃣ Pedro, 3️⃣ Qualquer disponível.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        send("oi", chat = "h3-prof")
        send("1", chat = "h3-prof")
        val initial = send("1", chat = "h3-prof")
        assertEquals(Step.PROFESSIONAL, initial.session.step)
        assertTrue(initial.reply!!.contains("1️⃣ Joao"))
        assertTrue(initial.reply!!.contains("2️⃣ Pedro"))

        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao", active = false))
        val retry = send("Joao", chat = "h3-prof")
        assertEquals(Step.PROFESSIONAL, retry.session.step)
        assertTrue(retry.unrecognizedInput)
        val retryReply = requireNotNull(retry.reply)
        assertFalse("Não pode reexibir profissional pausado:\n$retryReply", retryReply.contains("Joao"))
        assertTrue("Deve exibir Pedro como opção 1:\n$retryReply", retryReply.contains("1️⃣ Pedro"))
        assertTrue("Deve exibir Qualquer disponível como opção 2:\n$retryReply", retryReply.contains("2️⃣ Qualquer disponível"))
        assertTrue(retryReply.contains("0️⃣ Menu principal"))

        val savedMenu = requireNotNull(MenuSnapshot.read(db.menus().get("h3-prof")))
        assertEquals("PROFESSIONALS", savedMenu.kind)
        assertEquals(listOf("barber2", "qualquer"), savedMenu.items.map { it.id })
        assertEquals("cut", savedMenu.service?.id)

        // Próximo "1" seleciona Pedro (que o cliente acabou de ver na posição 1) e conclui o agendamento.
        val dateStep = send("1", chat = "h3-prof")
        assertEquals(Step.DATE, dateStep.session.step)
        assertEquals("barber2", dateStep.session.professional)
        assertEquals(Step.TIME, send("1", chat = "h3-prof").session.step)
        assertEquals(Step.REVIEW, send("1", chat = "h3-prof").session.step)
        val confirmed = send("1", chat = "h3-prof")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("barber2", db.dao().appointment(requireNotNull(confirmed.bookingId))?.professionalId)

        // Caso B: todos os profissionais pausados antes de entrada inválida -> limpa menu e volta a START.
        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao", active = true))
        send("oi", chat = "h3-empty")
        send("1", chat = "h3-empty")
        assertEquals(Step.PROFESSIONAL, send("1", chat = "h3-empty").session.step)
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = false))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao", active = false))
        val emptyRetry = send("9", chat = "h3-empty")
        assertEquals(Step.START, emptyRetry.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("h3-empty")?.kind)
        assertTrue(emptyRetry.reply!!.contains("Nenhum profissional disponível no momento."))
        assertFalse(emptyRetry.reply!!.contains("Pedro"))
    }

    @Test
    fun `h6 - invalid input on appointments menu rebuilds list when displayed booking is cancelled past or rescheduled and remaps next number`() = runBlocking {
        // Caso A: primeiro agendamento cancelado -> remapeia 1️⃣ para o segundo e atualiza MenuSnapshot.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h6-bk-1", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h6-bk-2", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )

        val initial = send("agendamentos", chat = "h6-two")
        assertTrue(initial.reply!!.contains("1️⃣ Corte com Joao, quarta, 16/09/2026 às 10:00"))
        assertTrue(initial.reply!!.contains("2️⃣ Corte com Joao, quarta, 16/09/2026 às 11:00"))

        assertTrue(BookingStore(db).cancel("h6-bk-1"))
        val retry = send("99", chat = "h6-two")
        assertEquals(Step.SERVICE, retry.session.step)
        assertTrue(retry.unrecognizedInput)
        val retryReply = requireNotNull(retry.reply)
        assertFalse("Não pode reexibir agendamento cancelado (10:00):\n$retryReply", retryReply.contains("10:00"))
        assertTrue("Deve exibir o horário restante (11:00) como opção 1:\n$retryReply", retryReply.contains("1️⃣ Corte com Joao, quarta, 16/09/2026 às 11:00"))
        assertTrue(retryReply.contains("0️⃣ Menu principal"))
        val savedMenu = requireNotNull(MenuSnapshot.read(db.menus().get("h6-two")))
        assertEquals("APPOINTMENTS", savedMenu.kind)
        assertEquals(listOf("h6-bk-2"), savedMenu.items.map { it.id })

        val action = send("1", chat = "h6-two")
        assertEquals("ACTION", db.menus().get("h6-two")?.kind)
        assertTrue(action.reply!!.contains("11:00"))
        val review = send("2", chat = "h6-two")
        assertEquals("h6-bk-2", review.session.targetAppointmentId)

        // Caso B: último agendamento cancelado -> limpa menu e informa que não há próximos horários.
        send("agendamentos", chat = "h6-empty")
        assertTrue(BookingStore(db).cancel("h6-bk-2"))
        val emptyRetry = send("sim", chat = "h6-empty")
        assertEquals(Step.START, emptyRetry.session.step)
        assertEquals("NO_APPOINTMENTS", db.menus().get("h6-empty")?.kind)
        assertTrue(emptyRetry.reply!!.contains("Você ainda não tem próximos horários marcados."))
        assertFalse(emptyRetry.reply!!.contains("11:00"))

        // Caso C: único agendamento passa do horário dentro do timeout -> não reexibe horário passado.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h6-past", "client", "barber", "cut", now + 10 * minute, now + 40 * minute, "CONFIRMED"),
            ),
        )
        assertTrue(send("agendamentos", chat = "h6-past", at = now).reply!!.contains("09:10"))
        val pastRetry = send("99", chat = "h6-past", at = now + 15 * minute)
        assertEquals(Step.START, pastRetry.session.step)
        assertEquals("NO_APPOINTMENTS", db.menus().get("h6-past")?.kind)
        assertTrue(pastRetry.reply!!.contains("Você ainda não tem próximos horários marcados."))
        assertFalse(pastRetry.reply!!.contains("09:10"))
        assertTrue(BookingStore(db).cancel("h6-past"))

        // Caso D: agendamento remarcado pelo dono -> entrada inválida atualiza horário exibido e snapshot.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h6-moved", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )
        assertTrue(send("agendamentos", chat = "h6-moved").reply!!.contains("10:00"))
        assertTrue(BookingStore(db).reschedule("h6-moved", now + 300 * minute, now + 330 * minute, "owner-h6-move"))
        val movedRetry = send("99", chat = "h6-moved")
        assertEquals(Step.SERVICE, movedRetry.session.step)
        assertTrue(movedRetry.unrecognizedInput)
        assertFalse(movedRetry.reply!!.contains("10:00"))
        assertTrue(movedRetry.reply!!.contains("1️⃣ Corte com Joao, quarta, 16/09/2026 às 14:00"))
        val movedAction = send("1", chat = "h6-moved")
        assertEquals("ACTION", db.menus().get("h6-moved")?.kind)
        assertTrue(movedAction.reply!!.contains("14:00"))
        assertFalse(movedAction.reply!!.contains("mudou ou não está disponível"))
    }

    @Test
    fun `h4 - renaming active professional during date or time confirms without discarding day and time`() = runBlocking {
        // Caso A: profissional renomeado durante Step.DATE.
        listOf("oi", "1", "1").forEach { send(it, chat = "h4-date") }
        assertEquals(Step.DATE, send("1", chat = "h4-date").session.step)

        db.dao().saveProfessional(ProfessionalEntity("barber", "João Silva", active = true))
        assertEquals(Step.TIME, send("1", chat = "h4-date").session.step)
        val reviewA = send("1", chat = "h4-date")
        assertEquals(Step.REVIEW, reviewA.session.step)
        assertTrue(reviewA.reply!!.contains("*Profissional:* João Silva"))
        assertTrue(reviewA.reply!!.contains("*Dia:* quarta, 16/09/2026"))
        assertTrue(reviewA.reply!!.contains("*Hora:* 09:30"))

        val confirmedA = send("1", chat = "h4-date")
        assertEquals(Step.COMPLETE, confirmedA.session.step)
        val bookedA = requireNotNull(db.dao().appointment(requireNotNull(confirmedA.bookingId)))
        assertEquals("barber", bookedA.professionalId)
        assertEquals(now + 30 * minute, bookedA.startsAtEpochMs)
        assertTrue(confirmedA.reply!!.contains("João Silva"))
        assertFalse(confirmedA.reply!!.contains("mudou ou não está mais disponível"))

        // Caso B: profissional renomeado durante Step.TIME.
        assertTrue(BookingStore(db).cancel(bookedA.id))
        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao", active = true))
        listOf("oi", "1", "1", "1").forEach { send(it, chat = "h4-time") }
        assertEquals(Step.TIME, send("1", chat = "h4-time").session.step)

        db.dao().saveProfessional(ProfessionalEntity("barber", "João Pedro", active = true))
        val reviewB = send("1", chat = "h4-time")
        assertEquals(Step.REVIEW, reviewB.session.step)
        assertTrue(reviewB.reply!!.contains("*Profissional:* João Pedro"))

        val confirmedB = send("1", chat = "h4-time")
        assertEquals(Step.COMPLETE, confirmedB.session.step)
        val bookedB = requireNotNull(db.dao().appointment(requireNotNull(confirmedB.bookingId)))
        assertEquals("barber", bookedB.professionalId)
        assertEquals(now + 30 * minute, bookedB.startsAtEpochMs)
        assertTrue(confirmedB.reply!!.contains("João Pedro"))
    }

    @Test
    fun `h5 - reschedule notices immediately in date or time when owner cancels reschedules or changes client`() = runBlocking {
        // Caso A: dono cancela o agendamento durante Step.DATE.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h5-cancel", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )
        send("agendamentos", chat = "h5-cancel")
        send("1", chat = "h5-cancel")
        assertEquals(Step.DATE, send("1", chat = "h5-cancel").session.step)

        assertTrue(BookingStore(db).cancel("h5-cancel"))
        val noticedCancel = send("1", chat = "h5-cancel")
        assertEquals(Step.START, noticedCancel.session.step)
        assertNull(db.menus().get("h5-cancel"))
        assertTrue(noticedCancel.reply!!.contains("Esse agendamento mudou ou não está disponível."))
        assertTrue(noticedCancel.reply!!.contains("0️⃣ Menu principal"))
        assertEquals("MAIN", send("ok", chat = "h5-cancel").let { db.menus().get("h5-cancel")?.kind })

        // Caso B: dono remarca o agendamento durante Step.TIME.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h5-resched", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )
        send("agendamentos", chat = "h5-resched")
        send("1", chat = "h5-resched")
        send("1", chat = "h5-resched")
        assertEquals(Step.TIME, send("1", chat = "h5-resched").session.step)

        assertTrue(BookingStore(db).reschedule("h5-resched", now + 300 * minute, now + 330 * minute, "owner-h5-resched"))
        val noticedResched = send("1", chat = "h5-resched")
        assertEquals(Step.START, noticedResched.session.step)
        assertNull(db.menus().get("h5-resched"))
        assertTrue(noticedResched.reply!!.contains("Esse agendamento mudou ou não está disponível."))
        assertTrue(noticedResched.reply!!.contains("0️⃣ Menu principal"))
        assertEquals(now + 300 * minute, db.dao().appointment("h5-resched")?.startsAtEpochMs)
        assertTrue(BookingStore(db).cancel("h5-resched"))

        // Caso C: dono transfere o agendamento para outro cliente durante Step.DATE.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("h5-swap", "client", "barber", "cut", now + 180 * minute, now + 210 * minute, "CONFIRMED"),
            ),
        )
        send("agendamentos", chat = "h5-swap")
        send("1", chat = "h5-swap")
        assertEquals(Step.DATE, send("1", chat = "h5-swap").session.step)

        assertTrue(BookingStore(db).changeClient("h5-swap", "other").changed)
        val noticedSwap = send("1", chat = "h5-swap")
        assertEquals(Step.START, noticedSwap.session.step)
        assertNull(db.menus().get("h5-swap"))
        assertTrue(noticedSwap.reply!!.contains("Esse agendamento mudou ou não está disponível."))
        assertTrue(noticedSwap.reply!!.contains("0️⃣ Menu principal"))
        assertEquals("other", db.dao().appointment("h5-swap")?.clientId)
        assertEquals("MAIN", send("ok", chat = "h5-swap").let { db.menus().get("h5-swap")?.kind })
    }

    @Test
    fun `h2 and h3 - adding a new service or professional keeps displayed numbering on invalid input until redrawn`() = runBlocking {
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = true))
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))

        // Novo serviço em ordem alfabética anterior não desloca a lista já exibida na tela.
        send("oi", chat = "add-svc")
        val initialSvc = send("1", chat = "add-svc")
        assertTrue(initialSvc.reply!!.contains("1️⃣ Barba — R$ 25 · 20 min"))
        assertTrue(initialSvc.reply.contains("2️⃣ Corte — R$ 35 · 30 min"))

        db.dao().saveService(ServiceEntity("acab", "Acabamento", 10, 1000L, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "acab")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "acab")) // Salão: profissional só atende o serviço vinculado
        val retrySvc = send("barba", chat = "add-svc")
        assertEquals(Step.SERVICE, retrySvc.session.step)
        assertTrue(retrySvc.unrecognizedInput)
        assertTrue(retrySvc.reply!!.contains("1️⃣ Barba — R$ 25 · 20 min"))
        assertTrue(retrySvc.reply.contains("2️⃣ Corte — R$ 35 · 30 min"))
        assertFalse("Serviço recém-adicionado não pode deslocar a lista em tela:\n${retrySvc.reply}", retrySvc.reply.contains("Acabamento"))
        assertEquals(listOf("beard", "cut"), MenuSnapshot.read(db.menus().get("add-svc"))!!.items.map { it.id })

        val pickedSvc = send("1", chat = "add-svc")
        assertEquals(Step.PROFESSIONAL, pickedSvc.session.step)
        assertEquals("beard", pickedSvc.session.service)

        // Quando o menu é redesenhado do zero, o serviço novo passa a aparecer.
        send("0", chat = "add-svc")
        val freshSvc = send("1", chat = "add-svc")
        assertTrue(freshSvc.reply!!.contains("1️⃣ Acabamento"))
        assertTrue(freshSvc.reply.contains("2️⃣ Barba"))
        assertTrue(freshSvc.reply.contains("3️⃣ Corte"))

        // Novo profissional em ordem alfabética anterior também preserva a numeração em tela.
        val initialProf = send("1", chat = "add-svc")
        assertEquals(Step.PROFESSIONAL, initialProf.session.step)
        assertTrue(initialProf.reply!!.contains("1️⃣ Joao"))
        assertTrue(initialProf.reply.contains("2️⃣ Pedro"))

        db.dao().saveProfessional(ProfessionalEntity("barber0", "Alberto", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber0", "acab")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed0", "barber0", 3, 9 * 60, 18 * 60))
        val retryProf = send("joao", chat = "add-svc")
        assertEquals(Step.PROFESSIONAL, retryProf.session.step)
        assertTrue(retryProf.unrecognizedInput)
        assertTrue(retryProf.reply!!.contains("1️⃣ Joao"))
        assertTrue(retryProf.reply.contains("2️⃣ Pedro"))
        assertFalse("Profissional recém-adicionado não pode deslocar a lista em tela:\n${retryProf.reply}", retryProf.reply.contains("Alberto"))
        assertEquals(listOf("barber", "barber2", "qualquer"), MenuSnapshot.read(db.menus().get("add-svc"))!!.items.map { it.id })

        val pickedProf = send("1", chat = "add-svc")
        assertEquals(Step.DATE, pickedProf.session.step)
        assertEquals("barber", pickedProf.session.professional)

        // Ao voltar e redesenhar o menu de profissionais do zero, o profissional novo aparece.
        val freshProf = send("voltar", chat = "add-svc")
        assertEquals(Step.PROFESSIONAL, freshProf.session.step)
        assertTrue(freshProf.reply!!.contains("1️⃣ Alberto"))
        assertTrue(freshProf.reply.contains("2️⃣ Joao"))
    }

    @Test
    fun `menu rebuild race - pending or failed rebuilt list blocks numbers across services professionals and appointments until sent`() = runBlocking {
        suspend fun sendOp(text: String, chat: String): ProcessResult =
            PersistentConversationCoordinator(db).process("op-${seq++}", chat, "client", text, now, preservePendingPrompt = true)

        suspend fun deliver(outboxId: String?) {
            assertEquals(
                SendResult.Sent,
                OutboxDispatcher(db, FakeMessagingAdapter(), pauseGate = { false }).dispatch(requireNotNull(outboxId)),
            )
        }

        // Caso A: serviço desativado -> enquanto a lista reconstruída estiver PENDING, "1" não remapeia para Corte.
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "beard")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "beard"))
        deliver(sendOp("oi", "race-svc").outboxId)
        deliver(sendOp("1", "race-svc").outboxId)
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = false))

        val rebuiltSvc = sendOp("barba", "race-svc")
        assertEquals(Step.SERVICE, rebuiltSvc.session.step)
        assertTrue(rebuiltSvc.reply!!.contains("1️⃣ Corte"))
        assertFalse(rebuiltSvc.reply.contains("Barba"))

        val blockedSvc = sendOp("1", "race-svc")
        assertEquals(Step.SERVICE, blockedSvc.session.step)
        assertNull(blockedSvc.session.service)
        assertNull(blockedSvc.reply)
        assertEquals(rebuiltSvc.outboxId, blockedSvc.outboxId)
        assertEquals("PENDING", db.dao().outboxMessage(rebuiltSvc.outboxId!!)?.state)

        deliver(rebuiltSvc.outboxId)
        val pickedSvc = sendOp("1", "race-svc")
        assertEquals(Step.PROFESSIONAL, pickedSvc.session.step)
        assertEquals("cut", pickedSvc.session.service)

        // Caso B: profissional pausado -> enquanto a lista reconstruída estiver PENDING, "1" não escolhe Pedro.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro", active = true))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed2", "barber2", 3, 9 * 60, 18 * 60))
        deliver(sendOp("oi", "race-prof").outboxId)
        deliver(sendOp("1", "race-prof").outboxId)
        deliver(sendOp("1", "race-prof").outboxId)
        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao", active = false))

        val rebuiltProf = sendOp("Joao", "race-prof")
        assertEquals(Step.PROFESSIONAL, rebuiltProf.session.step)
        assertTrue(rebuiltProf.reply!!.contains("1️⃣ Pedro"))
        assertFalse(rebuiltProf.reply.contains("Joao"))

        val blockedProf = sendOp("1", "race-prof")
        assertEquals(Step.PROFESSIONAL, blockedProf.session.step)
        assertNull(blockedProf.session.professional)
        assertNull(blockedProf.reply)
        assertEquals(rebuiltProf.outboxId, blockedProf.outboxId)

        deliver(rebuiltProf.outboxId)
        val pickedProf = sendOp("1", "race-prof")
        assertEquals(Step.DATE, pickedProf.session.step)
        assertEquals("barber2", pickedProf.session.professional)

        // Caso C: agendamento cancelado -> enquanto a lista reconstruída estiver PENDING, "1" não abre o segundo horário.
        db.dao().saveProfessional(ProfessionalEntity("barber", "Joao", active = true))
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("race-bk-1", "client", "barber", "cut", now + 60 * minute, now + 90 * minute, "CONFIRMED"),
            ),
        )
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("race-bk-2", "client", "barber", "cut", now + 120 * minute, now + 150 * minute, "CONFIRMED"),
            ),
        )
        deliver(sendOp("agendamentos", "race-appts").outboxId)
        assertTrue(BookingStore(db).cancel("race-bk-1"))

        val rebuiltAppts = sendOp("cancelar", "race-appts")
        assertEquals("APPOINTMENTS", db.menus().get("race-appts")?.kind)
        assertTrue(rebuiltAppts.reply!!.contains("1️⃣ Corte com Joao, quarta, 16/09/2026 às 11:00"))
        assertFalse(rebuiltAppts.reply.contains("10:00"))

        val blockedAppts = sendOp("1", "race-appts")
        assertEquals("APPOINTMENTS", db.menus().get("race-appts")?.kind)
        assertNull(blockedAppts.reply)
        assertEquals(rebuiltAppts.outboxId, blockedAppts.outboxId)

        deliver(rebuiltAppts.outboxId)
        val pickedAppts = sendOp("1", "race-appts")
        assertEquals("ACTION", db.menus().get("race-appts")?.kind)
        assertTrue(pickedAppts.reply!!.contains("11:00"))

        // Caso D: envio da lista reconstruída falha (FAILED) -> próximo "1" repete a lista atual em vez de aceitar o item.
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = true))
        deliver(sendOp("oi", "race-fail").outboxId)
        deliver(sendOp("1", "race-fail").outboxId)
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = false))

        val rebuiltFail = sendOp("barba", "race-fail")
        val rebuiltFailId = requireNotNull(rebuiltFail.outboxId)
        assertTrue(
            OutboxDispatcher(db, FakeMessagingAdapter(fail = true), pauseGate = { false })
                .dispatch(rebuiltFailId) is SendResult.Failed,
        )
        assertEquals("FAILED", db.dao().outboxMessage(rebuiltFailId)?.state)

        val repeated = sendOp("1", "race-fail")
        assertEquals(Step.SERVICE, repeated.session.step)
        assertNull(repeated.session.service)
        assertNotNull(repeated.reply)
        assertTrue(repeated.reply!!.contains("1️⃣ Corte"))
        assertEquals(repeated.outboxId, MenuSnapshot.read(db.menus().get("race-fail"))?.rebuiltOutboxId)

        val blockedAgain = sendOp("1", "race-fail")
        assertNull(blockedAgain.session.service)
        assertNull(blockedAgain.reply)
        assertEquals(repeated.outboxId, blockedAgain.outboxId)

        deliver(repeated.outboxId)
        val pickedAfterRetry = sendOp("1", "race-fail")
        assertEquals(Step.PROFESSIONAL, pickedAfterRetry.session.step)
        assertEquals("cut", pickedAfterRetry.session.service)

        // Caso E: dois "1" seguidos após desativação -> o aviso "Esse serviço mudou..." não remapeia o segundo "1".
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = true))
        deliver(sendOp("oi", "race-stale").outboxId)
        deliver(sendOp("1", "race-stale").outboxId)
        db.dao().saveService(ServiceEntity("beard", "Barba", 20, 2500L, active = false))

        val stale = sendOp("1", "race-stale")
        assertEquals(Step.SERVICE, stale.session.step)
        assertTrue(stale.reply!!.contains("Esse serviço mudou ou não está disponível. Confira a lista atualizada."))
        assertTrue(stale.reply.contains("1️⃣ Corte"))

        val secondTap = sendOp("1", "race-stale")
        assertEquals(Step.SERVICE, secondTap.session.step)
        assertNull(secondTap.session.service)
        assertNull(secondTap.reply)
        assertEquals(stale.outboxId, secondTap.outboxId)

        deliver(stale.outboxId)
        val pickedAfterStale = sendOp("1", "race-stale")
        assertEquals(Step.PROFESSIONAL, pickedAfterStale.session.step)
        assertEquals("cut", pickedAfterStale.session.service)
    }
}
