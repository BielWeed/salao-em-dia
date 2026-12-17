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

/**
 * Testes de regressão para alterações de cadastro no meio da conversa (caça 24: C4, C3 e C2).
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
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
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
        assertTrue(list.reply!!.contains("1️⃣ Corte com Joao, 16/09/2026 às 10:00"))

        // Renomeia profissional entre APPOINTMENTS e escolha do item.
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        val action = send("1", chat = "c4-cancel")
        assertEquals("ACTION", db.menus().get("c4-cancel")?.kind)
        assertTrue(action.reply!!.contains("*Corte com João, 16/09/2026 às 10:00*"))
        assertTrue(action.reply.contains("2️⃣ *Cancelar*"))
        assertFalse(action.reply.contains("mudou ou não está disponível"))

        // Renomeia serviço entre ACTION e escolha de cancelar.
        db.dao().saveService(ServiceEntity("cut", "Corte Social", 30, 3500L, active = true))
        val review = send("2", chat = "c4-cancel")
        assertEquals(Step.REVIEW, review.session.step)
        assertEquals(ConversationMode.CANCEL, review.session.mode)
        assertTrue(review.reply!!.contains("Cancelar *Corte Social com João, 16/09/2026 às 10:00*?"))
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
        assertTrue(list.reply!!.contains("1️⃣ Corte com Joao, 16/09/2026 às 11:00"))

        // Renomeia profissional antes de selecionar o agendamento em APPOINTMENTS.
        db.dao().saveProfessional(ProfessionalEntity("barber", "João", active = true))
        val action = send("1", chat = "c4-resched")
        assertEquals("ACTION", db.menus().get("c4-resched")?.kind)
        assertTrue(action.reply!!.contains("*Corte com João, 16/09/2026 às 11:00*"))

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
        assertNull(db.menus().get("c3-date"))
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
        assertNull(db.menus().get("c3-time"))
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
        assertNull(db.menus().get("c3-review"))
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
        assertTrue(dateReply.contains("*atendente*"))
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
        assertNull(db.menus().get("c2-only-confirm"))
        assertTrue(db.dao().upcoming("client", now).isEmpty())
        val confirmReply = requireNotNull(confirmRefused.reply)
        assertEquals(
            "O serviço mudou ou não está mais disponível.\n\nNenhum serviço disponível no momento. Digite *atendente* para pedir ajuda.\n0️⃣ Menu principal",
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
        assertNull(db.menus().get("c2-only-time"))
        val timeReply = requireNotNull(timeRefused.reply)
        assertEquals(
            "Esse serviço mudou ou não está disponível.\n\nNenhum serviço disponível no momento. Digite *atendente* para pedir ajuda.\n0️⃣ Menu principal",
            timeReply,
        )
        assertFalse(timeReply.contains("Confira a lista atualizada."))
        assertFalse(timeReply.contains("ocupado", ignoreCase = true))
        assertNotEquals(Step.REVIEW, timeRefused.session.step)
    }
}
