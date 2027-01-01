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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AnyProfessionalPrefersOwnGridTest {
    private lateinit var db: AppDatabase
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 9, 16) // quarta-feira (ISO dayOfWeek = 3)
    private val now = epochMs(LocalTime.of(9, 0))
    private var seq = 0

    private fun epochMs(time: LocalTime, date: LocalDate = today): Long =
        LocalDateTime.of(date, time).atZone(saoPaulo).toInstant().toEpochMilli()

    private suspend fun send(
        text: String,
        chat: String = "chat",
        clientId: String = "client",
        at: Long = now,
    ): ProcessResult = PersistentConversationCoordinator(db).process("any-${seq++}", chat, clientId, text, at)

    private suspend fun reachTimeMenu(
        chat: String,
        professionalOption: String,
        clientId: String = "client",
    ): ProcessResult {
        send("oi", chat, clientId)
        send("1", chat, clientId) // Agendar horário
        send("1", chat, clientId) // Corte (30 min)
        send(professionalOption, chat, clientId)
        return send("1", chat, clientId) // Hoje 16/09
    }

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = saoPaulo.id))
        dao.saveService(ServiceEntity("cut", "Corte", 30, 3500))
        dao.saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
        dao.saveClient(ClientEntity("other", "Carlos", "", source = null, nameConfirmed = true))
        dao.saveProfessional(ProfessionalEntity("pro-a", "André"))
        dao.saveProfessional(ProfessionalEntity("pro-b", "Bruno"))
        // Salão: profissional só atende o serviço vinculado.
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-a", "cut"))
        dao.saveProfessionalService(ProfessionalServiceEntity("pro-b", "cut"))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `time on only second barber grid books second barber instead of alphabetically first`() = runBlocking {
        // André: 09:00..12:00 -> grade própria 09:30, 10:00, 10:30, 11:00, 11:30.
        // Bruno: 09:15..12:15 -> grade própria 09:15, 09:45, 10:15, 10:45, 11:15, 11:45.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", 3, 9 * 60, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", 3, 9 * 60 + 15, 12 * 60 + 15))

        // Menu de profissionais: 1=André, 2=Bruno, 3=Qualquer disponível.
        // União de horários: 1=09:15, 2=09:30, 3=09:45 (apenas na grade de Bruno, embora legal em André).
        val times = reachTimeMenu("chat-b-grid", professionalOption = "3")
        assertEquals(Step.TIME, times.session.step)
        assertTrue("09:45 deve aparecer como opção 3:\n${times.reply}", times.reply!!.contains("3️⃣ 09:45"))

        val review = send("3", "chat-b-grid")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 09:45"))

        val confirmed = send("1", "chat-b-grid")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("pro-b", confirmed.session.professional)
        assertTrue(confirmed.reply!!.contains("Bruno"))

        val booking = requireNotNull(db.dao().appointment(requireNotNull(confirmed.bookingId)))
        assertEquals("pro-b", booking.professionalId)
        assertEquals(epochMs(LocalTime.of(9, 45)), booking.startsAtEpochMs)
        assertEquals(epochMs(LocalTime.of(10, 15)), booking.endsAtEpochMs)

        // A grade própria de André permanece intacta (09:30 e 10:00 não foram consumidos fora da grade).
        val andreTimes = reachTimeMenu("chat-check-andre", professionalOption = "1")
        assertEquals(Step.TIME, andreTimes.session.step)
        assertTrue("09:30 de André deve continuar livre:\n${andreTimes.reply}", andreTimes.reply!!.contains("1️⃣ 09:30"))
        assertTrue("10:00 de André deve continuar livre:\n${andreTimes.reply}", andreTimes.reply!!.contains("2️⃣ 10:00"))
    }

    @Test
    fun `next half hour of today goes to whoever has it on the grid`() = runBlocking {
        // 09:30 está na grade de Bruno. Para André (09:15, 09:45...) é só a próxima meia hora depois de agora (09:20).
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", 3, 9 * 60 + 15, 12 * 60 + 15))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", 3, 9 * 60, 12 * 60))
        val at = epochMs(LocalTime.of(9, 20))
        for (text in listOf("oi", "1", "1", "3", "1")) send(text, "half-hour", at = at)
        assertEquals("09:30", MenuSnapshot.read(db.menus().get("half-hour"))!!.items.first().id)
        send("1", "half-hour", at = at)
        assertEquals("pro-b", send("1", "half-hour", at = at).session.professional)
    }

    @Test
    fun `end of a booking goes to the barber who becomes free then`() = runBlocking {
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", 3, 9 * 60, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", 3, 9 * 60, 12 * 60))
        db.dao().insertAppointment(
            AppointmentEntity("busy-b", "other", "pro-b", "cut", epochMs(LocalTime.of(9, 0)), epochMs(LocalTime.of(9, 40)), "CONFIRMED"),
        )
        reachTimeMenu("end-of-booking", professionalOption = "3")
        assertEquals(listOf("09:30", "09:40", "10:00"), MenuSnapshot.read(db.menus().get("end-of-booking"))!!.items.take(3).map { it.id })
        send("2", "end-of-booking")
        assertEquals("pro-b", send("1", "end-of-booking").session.professional)
    }

    @Test
    fun `time on both barbers grids still books alphabetically first barber`() = runBlocking {
        // Ambos trabalham 09:00..12:00 -> 10:00 está na grade própria de André e de Bruno.
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", 3, 9 * 60, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", 3, 9 * 60, 12 * 60))

        val times = reachTimeMenu("chat-both-grids", professionalOption = "3")
        assertEquals(Step.TIME, times.session.step)
        assertTrue("10:00 deve aparecer como opção 2:\n${times.reply}", times.reply!!.contains("2️⃣ 10:00"))

        val review = send("2", "chat-both-grids")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 10:00"))

        val confirmed = send("1", "chat-both-grids")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("pro-a", confirmed.session.professional)
        assertTrue(confirmed.reply!!.contains("André"))

        val booking = requireNotNull(db.dao().appointment(requireNotNull(confirmed.bookingId)))
        assertEquals("pro-a", booking.professionalId)
        assertEquals(epochMs(LocalTime.of(10, 0)), booking.startsAtEpochMs)
        assertEquals(epochMs(LocalTime.of(10, 30)), booking.endsAtEpochMs)
    }

    @Test
    fun `fallback books other barber when preferred grid barber is taken before confirm`() = runBlocking {
        // André: 09:00..12:00; Bruno: 09:15..12:15 (09:45 está só na grade de Bruno, mas cabe no expediente de André).
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", 3, 9 * 60, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", 3, 9 * 60 + 15, 12 * 60 + 15))

        val times = reachTimeMenu("chat-fallback", professionalOption = "3")
        assertEquals(Step.TIME, times.session.step)
        assertTrue(times.reply!!.contains("3️⃣ 09:45"))

        val review = send("3", "chat-fallback")
        assertEquals(Step.REVIEW, review.session.step)
        assertTrue(review.reply!!.contains("*Hora:* 09:45"))

        // Entre o menu/revisão e o confirm, outro cliente ocupa Bruno às 09:45.
        assertTrue(
            BookingStore(db).reserve(
                AppointmentEntity(
                    id = "taken-bruno",
                    clientId = "other",
                    professionalId = "pro-b",
                    serviceId = "cut",
                    startsAtEpochMs = epochMs(LocalTime.of(9, 45)),
                    endsAtEpochMs = epochMs(LocalTime.of(10, 15)),
                    status = "CONFIRMED",
                ),
            ),
        )

        val confirmed = send("1", "chat-fallback")
        assertEquals(Step.COMPLETE, confirmed.session.step)
        assertEquals("pro-a", confirmed.session.professional)
        assertTrue(confirmed.reply!!.contains("André"))

        val booking = requireNotNull(db.dao().appointment(requireNotNull(confirmed.bookingId)))
        assertEquals("pro-a", booking.professionalId)
        assertEquals(epochMs(LocalTime.of(9, 45)), booking.startsAtEpochMs)
        assertEquals(epochMs(LocalTime.of(10, 15)), booking.endsAtEpochMs)
    }

    @Test
    fun `multiple barbers matching the grid still tie-break alphabetically before falling back`() = runBlocking {
        // Três barbeiros: André (09:00..12:00), Bruno (09:15..12:15), Carlos (09:15..12:15).
        // Menu de profissionais: 1=André, 2=Bruno, 3=Carlos, 4=Qualquer disponível.
        db.dao().saveProfessional(ProfessionalEntity("pro-c", "Carlos"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("pro-c", "cut"))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-a", "pro-a", 3, 9 * 60, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-b", "pro-b", 3, 9 * 60 + 15, 12 * 60 + 15))
        db.dao().saveWorkingHours(WorkingHoursEntity("wed-c", "pro-c", 3, 9 * 60 + 15, 12 * 60 + 15))

        // 1ª reserva às 09:45: Bruno e Carlos oferecem na grade; desempate alfabético escolhe Bruno.
        val times1 = reachTimeMenu("chat-tie-1", professionalOption = "4")
        assertEquals(Step.TIME, times1.session.step)
        assertTrue(times1.reply!!.contains("3️⃣ 09:45"))
        assertEquals(Step.REVIEW, send("3", "chat-tie-1").session.step)
        val confirmed1 = send("1", "chat-tie-1")
        assertEquals(Step.COMPLETE, confirmed1.session.step)
        assertEquals("pro-b", confirmed1.session.professional)
        assertEquals("pro-b", db.dao().appointment(requireNotNull(confirmed1.bookingId))!!.professionalId)

        // 2ª reserva às 09:45: Bruno ocupado, Carlos ainda tem na grade -> escolhe Carlos (não desperdiça André).
        val times2 = reachTimeMenu("chat-tie-2", professionalOption = "4", clientId = "other")
        assertEquals(Step.TIME, times2.session.step)
        assertTrue(times2.reply!!.contains("3️⃣ 09:45"))
        assertEquals(Step.REVIEW, send("3", "chat-tie-2", clientId = "other").session.step)
        val confirmed2 = send("1", "chat-tie-2", clientId = "other")
        assertEquals(Step.COMPLETE, confirmed2.session.step)
        assertEquals("pro-c", confirmed2.session.professional)
        assertEquals("pro-c", db.dao().appointment(requireNotNull(confirmed2.bookingId))!!.professionalId)
    }
}
