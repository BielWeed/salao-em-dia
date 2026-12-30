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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BookingActionsConversationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var coordinator: PersistentConversationCoordinator
    private val now = Instant.parse("2026-09-16T12:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private var event = 0
    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, "booking-actions.db").build()
    private fun booking(id: String = "mine", client: String = "client", start: Long = now + 60 * minute) =
        AppointmentEntity(id, client, "barber", "cut", start, start + 30 * minute, "CONFIRMED")
    private suspend fun send(text: String) = coordinator.process("event${event++}", "chat", "client", text, now)
    @Before fun setUp() = runBlocking {
        context.deleteDatabase("booking-actions.db")
        db = open()
        coordinator = PersistentConversationCoordinator(db)
        db.dao().saveSettings(BotSettingsEntity(paused = false))
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        // Segunda pessoa, sem expediente: com uma só o robô não pergunta com quem agendar.
        db.dao().saveProfessional(ProfessionalEntity("barber2", "Pedro"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber2", "cut"))
        db.dao().saveClient(ClientEntity("client", "Maria", ""))
        db.dao().saveClient(ClientEntity("other", "Outra pessoa", ""))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed", "barber", 3, 9 * 60, 18 * 60))
        assertTrue(BookingStore(db).reserve(booking()))
    }
    @After fun tearDown() { db.close(); context.deleteDatabase("booking-actions.db") }

    @Test fun `appointments command lists only own future confirmed bookings`() = runBlocking {
        assertTrue(BookingStore(db).reserve(booking("foreign", "other", now + 120 * minute)))
        db.dao().insertAppointment(booking("past", start = now - 120 * minute))
        db.dao().insertAppointment(booking("cancelled", start = now + 240 * minute).copy(status = "CANCELLED"))
        val result = send("agendamentos")
        assertTrue(result.reply!!.contains("1️⃣ Corte"))
        assertFalse(result.reply.contains("mine"))
        assertFalse(result.reply.contains("foreign"))
        assertFalse(result.reply.contains("past"))
        assertFalse(result.reply.contains("cancelled"))
    }
    private suspend fun armCancelFirst(): ProcessResult {
        send("agendamentos")
        send("1")
        return send("2")
    }
    private suspend fun startRescheduleFirst(): ProcessResult {
        send("agendamentos")
        send("1")
        return send("1")
    }
    @Test fun `cancellation requires explicit review and confirmation remains idempotent`() = runBlocking {
        assertEquals(Step.REVIEW, armCancelFirst().session.step)
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
        val confirmed = coordinator.process("cancel-confirm", "chat", "client", "1", now)
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("mine", confirmed.bookingId)
        assertTrue(confirmed.reply!!.contains("cancelado", ignoreCase = true))
        assertEquals("CANCELLED", db.dao().appointment("mine")!!.status)
        assertTrue(coordinator.process("cancel-confirm", "chat", "client", "1", now).duplicate)
        send("1")
        assertEquals("CANCELLED", db.dao().appointment("mine")!!.status)
    }
    @Test fun `other client booking cannot be cancelled or rescheduled`() = runBlocking {
        assertTrue(BookingStore(db).reserve(booking("foreign", "other", now + 120 * minute)))
        assertNotEquals(Step.REVIEW, send("cancelar foreign").session.step)
        assertNotEquals(Step.DATE, send("reagendar foreign").session.step)
        send("1")
        assertEquals("CONFIRMED", db.dao().appointment("foreign")!!.status)
        assertEquals(now + 120 * minute, db.dao().appointment("foreign")!!.startsAtEpochMs)
    }
    @Test fun `ownership is checked again when cancellation is confirmed`() = runBlocking {
        armCancelFirst()
        db.dao().updateAppointment(db.dao().appointment("mine")!!.copy(clientId = "other"))
        assertNotEquals(Step.COMPLETE, send("1").session.step)
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
    }
    @Test fun `reschedule preserves original duration despite catalog change and restart`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "Corte", 15, 1990))
        assertEquals(Step.DATE, startRescheduleFirst().session.step)
        assertEquals(Step.TIME, send("1").session.step)
        // Mesmo após mudar o serviço para 15 min, a remarcação mantém a grade da duração original (30 min): opção 1 é 09:30 (now + 30 min) até 10:00.
        assertEquals(Step.REVIEW, send("1").session.step)
        val operation = db.dao().conversation("chat")!!.bookingKey
        db.close()
        db = open()
        coordinator = PersistentConversationCoordinator(db)
        val result = coordinator.process("reschedule-confirm", "chat", "client", "1", now)
        assertEquals(Step.COMPLETE, result.session.step)
        assertEquals("mine", result.bookingId)
        assertEquals(now + 30 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
        assertEquals(now + 60 * minute, db.dao().appointment("mine")!!.endsAtEpochMs)
        assertNotNull(db.dao().bookingOperation(operation))
        assertTrue(coordinator.process("reschedule-confirm", "chat", "client", "1", now).duplicate)
    }
    @Test fun `reschedule conflict keeps original booking and returns to time selection`() = runBlocking {
        // Sem occupied ainda: 1=09:30, 2=10:30, 3=11:00, 4=11:30, 5=12:00 (now + 180 min).
        startRescheduleFirst()
        send("1")
        send("5")
        assertTrue(BookingStore(db).reserve(booking("occupied", "other", now + 180 * minute)))
        val result = send("1")
        assertEquals(Step.TIME, result.session.step)
        assertEquals(now + 60 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
        assertFalse(result.reply!!.contains("confirmado", ignoreCase = true))
        // Agora sem 10:00 e sem 12:00: 1=09:30, 2=10:30, 3=11:00, 4=11:30, 5=12:30, 6=13:00 (now + 240 min).
        send("6")
        assertEquals(Step.COMPLETE, send("1").session.step)
        assertEquals(now + 240 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
    }
    @Test fun `unknown and incomplete action commands do not alter bookings`() = runBlocking {
        for (input in listOf("cancelar", "reagendar", "cancelar missing", "reagendar missing")) {
            assertNotEquals(Step.REVIEW, send(input).session.step)
        }
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
        assertEquals(now + 60 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
    }
    @Test fun `delayed reschedule event replay cannot revert a newer manual change`() = runBlocking {
        startRescheduleFirst()
        send("1")
        send("5")
        assertEquals(Step.COMPLETE, coordinator.process("confirmed", "chat", "client", "1", now).session.step)
        assertTrue(BookingStore(db).reschedule("mine", now + 240 * minute, now + 270 * minute, "manual-change"))
        assertTrue(coordinator.process("confirmed", "chat", "client", "1", now).duplicate)
        assertEquals(now + 240 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
    }
    @Test fun `back keeps reschedule target while menu abandons action`() = runBlocking {
        startRescheduleFirst()
        send("1")
        send("5")
        assertEquals(Step.TIME, send("voltar").session.step)
        assertEquals(Step.DATE, send("voltar").session.step)
        // Antes dos dias vem o cartão do agendamento: 1 = Reagendar.
        assertTrue(send("voltar").reply!!.contains("1️⃣ *Reagendar*"))
        assertEquals(Step.DATE, send("1").session.step)
        // Sem 10:00 (mine): 1=09:30, 2=10:30, 3=11:00, 4=11:30, 5=12:00, 6=12:30, 7=13:00 (now + 240 min).
        listOf("1", "7").forEach { send(it) }
        assertEquals(Step.COMPLETE, send("1").session.step)
        assertEquals(now + 240 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
        armCancelFirst()
        assertEquals(Step.SERVICE, send("menu").session.step)
        send("1")
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
    }
    @Test fun `returning from cancel review cannot leave previous cancellation armed`() = runBlocking {
        assertEquals(Step.REVIEW, armCancelFirst().session.step)
        assertEquals(Step.SERVICE, send("2").session.step)
        send("1")
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
    }
    @Test fun `failed outbox insertion rolls back cancellation and allows safe event retry`() = runBlocking {
        armCancelFirst()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_action_reply BEFORE INSERT ON outbox BEGIN SELECT RAISE(ABORT, 'test rollback'); END")
        try {
            coordinator.process("cancel-event", "chat", "client", "1", now)
            fail("Expected rollback")
        } catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
        assertEquals("REVIEW", db.dao().conversation("chat")!!.step)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_action_reply")
        assertEquals(Step.COMPLETE, coordinator.process("cancel-event", "chat", "client", "1", now).session.step)
    }
    @Test fun `reschedule conflict when no other days remain keeps original warning before empty date message`() = runBlocking {
        db.dao().deleteWorkingHours("wed")
        // Único outro horário livre nos próximos 7 dias além de mine (10:00..10:30): 09:30..10:00.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-narrow", "barber", 3, 9 * 60 + 30, 10 * 60 + 30))

        assertEquals(Step.DATE, startRescheduleFirst().session.step)
        assertEquals(Step.TIME, send("1").session.step)
        assertEquals(Step.REVIEW, send("1").session.step)

        assertTrue(BookingStore(db).reserve(booking("taken-last", "other", now + 30 * minute)))
        val refused = send("1")
        assertEquals(Step.START, refused.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat")?.kind)
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
        assertEquals(now + 60 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
        assertEquals(
            "O agendamento original foi mantido. Esse horário ficou indisponível.\n\nNenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            refused.reply,
        )

        val next = send("ok")
        assertEquals(Step.SERVICE, next.session.step)
        assertFalse(next.unrecognizedInput)
        assertEquals("MAIN", db.menus().get("chat")?.kind)
        assertTrue(next.reply!!.contains("1️⃣ *Agendar horário*"))
    }
    @Test fun `reschedule confirmation after chosen slot passed avoids informe and preserves original notice when no days remain`() = runBlocking {
        db.dao().updateAppointment(booking("mine", "client", now + 120 * minute)) // 11:00..11:30
        val offerAt = now + 10 * minute // 09:10
        val confirmAt = now + 35 * minute // 09:35 (dentro do timeout de 30 min; 09:30 já passou)

        suspend fun sendAt(chat: String, text: String, at: Long) =
            coordinator.process("resched-past-${event++}", chat, "client", text, at)

        // Caso A: ainda há outros horários depois das 09:35.
        listOf("agendamentos", "1", "1", "1").forEach { sendAt("chat-past-a", it, offerAt) }
        val reviewA = sendAt("chat-past-a", "1", offerAt)
        assertEquals(Step.REVIEW, reviewA.session.step)
        assertTrue(reviewA.reply!!.contains("*Hora:* 09:30"))

        val refusedA = sendAt("chat-past-a", "1", confirmAt)
        assertEquals(Step.TIME, refusedA.session.step)
        assertEquals(now + 120 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
        val replyA = requireNotNull(refusedA.reply)
        assertTrue("Deve avisar que o horário já passou e o original foi mantido:\n$replyA", replyA.contains("Esse horário já passou. O agendamento original foi mantido."))
        assertFalse("Não pode mandar 'Informe' no modo só-menus:\n$replyA", replyA.contains("Informe"))
        assertTrue("Deve oferecer o próximo horário livre:\n$replyA", replyA.contains("1️⃣ 10:00"))

        // Caso B: 09:30 era o único horário livre nos próximos 7 dias além de mine -> dateMenu vazio preserva o aviso.
        db.dao().deleteWorkingHours("wed")
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-only-0930", "barber", 3, 9 * 60 + 30, 10 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-mine-slot", "barber", 3, 11 * 60, 11 * 60 + 30))

        listOf("agendamentos", "1", "1", "1").forEach { sendAt("chat-past-b", it, offerAt) }
        val reviewB = sendAt("chat-past-b", "1", offerAt)
        assertEquals(Step.REVIEW, reviewB.session.step)
        assertTrue(reviewB.reply!!.contains("*Hora:* 09:30"))

        val refusedB = sendAt("chat-past-b", "1", confirmAt)
        assertEquals(Step.START, refusedB.session.step)
        assertEquals("NO_AVAILABILITY", db.menus().get("chat-past-b")?.kind)
        assertEquals("CONFIRMED", db.dao().appointment("mine")!!.status)
        assertEquals(now + 120 * minute, db.dao().appointment("mine")!!.startsAtEpochMs)
        assertEquals(
            "Esse horário já passou. O agendamento original foi mantido.\n\nNenhum dia disponível nos próximos 7 dias.\n\n2️⃣ *Consultar ou alterar agendamento*\n3️⃣ *Falar com atendente*\n0️⃣ Menu principal",
            refusedB.reply,
        )
        assertFalse(refusedB.reply!!.contains("Informe"))
    }
    @Test fun `reschedule confirmation to own current time explains it is already booked instead of unavailable`() = runBlocking {
        // mine foi reservado no setUp às 10:00 (now + 60 min) em America/Sao_Paulo.
        assertEquals(Step.DATE, startRescheduleFirst().session.step)
        assertEquals(Step.TIME, send("1").session.step)
        assertEquals(Step.REVIEW, send("1").session.step)

        // menusOnly está fixo em true em PersistentConversationCoordinator (recusa hora digitada em Step.TIME);
        // ajustamos a sessão em REVIEW para o próprio horário atual (10:00) para exercitar a guarda em confirmExisting.
        val armed = requireNotNull(db.dao().conversation("chat"))
        db.dao().saveConversation(armed.copy(time = "10:00"))

        val result = send("1")
        assertEquals(Step.TIME, result.session.step)
        assertNull(result.session.time)
        val reply = requireNotNull(result.reply)
        assertTrue("Deve avisar que já é o horário do agendamento:\n$reply", reply.contains("Esse já é o horário do seu agendamento."))
        assertFalse("Não pode dizer que o horário ficou indisponível:\n$reply", reply.contains("ficou indisponível"))
        val kept = requireNotNull(db.dao().appointment("mine"))
        assertEquals("CONFIRMED", kept.status)
        assertEquals(now + 60 * minute, kept.startsAtEpochMs)
        assertEquals(now + 90 * minute, kept.endsAtEpochMs)
    }

    @Test fun `appointments list truncates long service and professional names preserving date and time for both bookings`() = runBlocking {
        assertTrue(BookingStore(db).cancel("mine"))
        db.dao().saveService(ServiceEntity("combo", "Corte Degradê + Barba Navalhada + Sobrancelha", 60, 8500))
        db.dao().saveProfessional(ProfessionalEntity("pro-long", "João Carlos Silva Ferreira"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("pro-long", "combo")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-long", "pro-long", 3, 9 * 60, 18 * 60))
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("combo-1", "client", "pro-long", "combo", now + 60 * minute, now + 120 * minute, "CONFIRMED"),
            ),
        )
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity("combo-2", "client", "pro-long", "combo", now + 240 * minute, now + 300 * minute, "CONFIRMED"),
            ),
        )

        val list = send("agendamentos")
        val reply = requireNotNull(list.reply)
        val line1 = reply.lineSequence().first { it.startsWith("1️⃣ ") }
        val line2 = reply.lineSequence().first { it.startsWith("2️⃣ ") }
        assertNotEquals("Os dois horários do mesmo combo devem aparecer distintos:\n$reply", line1, line2)
        assertTrue("Linha 1 não pode ultrapassar $MAX_MENU_LINE_LENGTH chars (${line1.length}): $line1", line1.length <= MAX_MENU_LINE_LENGTH)
        assertTrue("Linha 2 não pode ultrapassar $MAX_MENU_LINE_LENGTH chars (${line2.length}): $line2", line2.length <= MAX_MENU_LINE_LENGTH)
        assertTrue("Linha 1 deve preservar data e hora: $line1", line1.endsWith("16/09/2026 às 10:00"))
        assertTrue("Linha 2 deve preservar data e hora: $line2", line2.endsWith("16/09/2026 às 13:00"))

        val retry = send("99")
        assertTrue(retry.unrecognizedInput)
        assertTrue(retry.reply!!.contains("16/09/2026 às 10:00"))
        assertTrue(retry.reply.contains("16/09/2026 às 13:00"))

        val action = send("2")
        assertEquals("ACTION", db.menus().get("chat")?.kind)
        assertTrue(action.reply!!.contains("16/09/2026 às 13:00"))

        val cancelReview = send("2")
        assertEquals(Step.REVIEW, cancelReview.session.step)
        assertEquals("combo-2", cancelReview.session.targetAppointmentId)
        assertTrue(cancelReview.reply!!.contains("16/09/2026 às 13:00"))
    }

    @Test fun `appointments list and action card sanitize service and professional names before truncating`() = runBlocking {
        db.dao().saveService(ServiceEntity("cut", "   ***\r\n   Corte   Premium   ", 30, 1990))
        db.dao().saveProfessional(ProfessionalEntity("barber", " * João\n  Silva * "))

        val listReply = requireNotNull(send("agendamentos").reply)
        val line1 = listReply.lineSequence().first { it.startsWith("1️⃣ ") }
        assertEquals("1️⃣ Corte Premium com João Silva, quarta, 16/09/2026 às 10:00", line1)
        assertTrue(line1.contains("Corte Premium com João Silva"))
        assertFalse(line1.contains("*"))
        assertFalse(line1.contains("\r") || line1.contains("\n"))
        assertFalse(line1.contains("  "))
        assertFalse(line1.contains("…"))

        val actionReply = requireNotNull(send("1").reply)
        val header = actionReply.lineSequence().first()
        assertEquals("*Corte Premium com João Silva, quarta, 16/09/2026 às 10:00*", header)
        assertFalse(header.removeSurrounding("*").contains("*"))
        assertFalse(header.contains("\r") || header.contains("\n"))
        assertFalse(header.contains("  "))
        assertFalse(header.contains("…"))
        assertEquals(
            "Corte Premium com João Silva, quarta, 16/09/2026 às 10:00",
            MenuSnapshot.read(db.menus().get("chat"))?.target?.label,
        )

        // Caso só ruído: limpa antes de truncar e cai no fallback "Serviço" sem propagar marcadores ou quebras.
        db.dao().saveService(ServiceEntity("cut", "***  \n ", 30, 1990))
        val noiseListReply = requireNotNull(
            coordinator.process("noise-list", "chat-noise", "client", "agendamentos", now).reply,
        )
        val noiseLine1 = noiseListReply.lineSequence().first { it.startsWith("1️⃣ ") }
        assertEquals("1️⃣ Serviço com João Silva, quarta, 16/09/2026 às 10:00", noiseLine1)
        assertFalse(noiseLine1.contains("*"))
        assertFalse(noiseLine1.contains("\r") || noiseLine1.contains("\n"))
        assertFalse(noiseLine1.contains("  "))
        assertFalse(noiseLine1.contains("…"))

        val noiseActionReply = requireNotNull(
            coordinator.process("noise-pick", "chat-noise", "client", "1", now).reply,
        )
        val noiseHeader = noiseActionReply.lineSequence().first()
        assertEquals("*Serviço com João Silva, quarta, 16/09/2026 às 10:00*", noiseHeader)
        assertFalse(noiseHeader.removeSurrounding("*").contains("*"))
        assertFalse(noiseHeader.contains("\r") || noiseHeader.contains("\n"))
        assertFalse(noiseHeader.contains("  "))
        assertFalse(noiseHeader.contains("…"))
        assertEquals(
            "Serviço com João Silva, quarta, 16/09/2026 às 10:00",
            MenuSnapshot.read(db.menus().get("chat-noise"))?.target?.label,
        )
    }
}
