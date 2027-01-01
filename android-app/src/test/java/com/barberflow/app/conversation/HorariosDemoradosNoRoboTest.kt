package com.barberflow.app.conversation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.agenda.bookingFreeSlots
import com.barberflow.app.agenda.rescheduleFreeSlots
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.BotSettingsEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.domain.ServiceQualification
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** O robô e a tela do dono precisam oferecer a mesma lista, também para serviço demorado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HorariosDemoradosNoRoboTest {
    private lateinit var db: AppDatabase
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 9, 16)
    private val long = ServiceEntity("long", "Progressiva", 240, 25_000)
    private val barber = ProfessionalEntity("barber", "João")
    private val client = ClientEntity("client", "Maria", "", source = null, nameConfirmed = true)
    private val hours = WorkingHoursEntity("wed", "barber", 3, 8 * 60, 18 * 60)
    private var seq = 0

    private fun at(text: String, date: LocalDate = today) = LocalDateTime.of(date, LocalTime.parse(text)).atZone(zone).toInstant().toEpochMilli()
    private fun booking(id: String, who: String, from: String, until: String) = AppointmentEntity(id, who, "barber", "long", at(from), at(until), "CONFIRMED")
    private suspend fun send(text: String, now: Long) = PersistentConversationCoordinator(db).process("hd-${seq++}", "chat", "client", text, now)
    private suspend fun offered() = MenuSnapshot.read(db.menus().get("chat"))!!.also { assertEquals("TIME", it.kind) }.items.map { it.id }

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        db.dao().saveSettings(BotSettingsEntity(paused = false, timezone = zone.id))
        db.dao().saveService(long)
        db.dao().saveProfessional(barber)
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "long")) // Salão: profissional só atende o serviço vinculado
        db.dao().saveWorkingHours(hours)
        db.dao().saveClient(client)
        db.dao().saveClient(ClientEntity("other", "Carlos", "", source = null, nameConfirmed = true))
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `robo oferece e marca o horario que abre no fim da marcacao igual a tela do dono`() = runBlocking {
        val now = at("07:00")
        val booked = booking("other-1", "other", "11:00", "12:30")
        db.dao().insertAppointment(booked)
        send("oi", now)
        send("1", now)
        val days = send("1", now)
        assertEquals(days.reply, Step.DATE, days.session.step)
        assertTrue("o dia sumia com 5h30 livres:\n${days.reply}", days.reply!!.contains("Hoje 16/09"))
        send("1", now)
        assertEquals(listOf("12:30"), offered())
        val links = listOf(ServiceQualification("barber", "long"))
        assertEquals(offered(), bookingFreeSlots(today, long, barber, now, zone, listOf(hours), emptyList(), listOf(booked), links).map { it.toString() })
        send("1", now)
        val done = send("1", now)
        assertEquals(done.reply, Step.COMPLETE, done.session.step)
        val saved = db.dao().appointment(done.bookingId!!)!!
        assertEquals(at("12:30"), saved.startsAtEpochMs)
        assertFalse("a gravação recusa cruzar", BookingStore(db).reserve(booking("cross", "other", "14:00", "18:00")))
    }

    @Test
    fun `hoje no meio do dia o robo oferece 12 e 30 e aceita a escolha alguns minutos depois`() = runBlocking {
        send("oi", at("12:05"))
        send("1", at("12:05"))
        assertTrue(send("1", at("12:05")).reply!!.contains("Hoje 16/09"))
        send("1", at("12:06"))
        assertEquals(listOf("12:30"), offered())
        send("1", at("12:21"))
        val done = send("1", at("12:24"))
        assertEquals(done.reply, Step.COMPLETE, done.session.step)
    }

    @Test
    fun `remarcar oferece a mesma lista no robo e na tela do dono`() = runBlocking {
        val now = at("07:00")
        val mine = booking("mine", "client", "14:00", "18:00")
        val other = booking("other-1", "other", "08:00", "08:50")
        val off = TimeBlockEntity("off", "barber", at("08:50"), at("09:10"), "Folga")
        assertTrue(BookingStore(db).reserve(mine))
        db.dao().insertAppointment(other)
        db.dao().saveTimeBlock(off)
        send("agendamentos", now)
        send("1", now)
        val days = send("1", now)
        assertEquals(days.reply, Step.DATE, days.session.step)
        send("1", now)
        assertEquals(listOf("09:10", "12:00"), offered())
        assertEquals(
            offered(),
            rescheduleFreeSlots(mine, today, now, zone, listOf(hours), listOf(off), listOf(mine, other), listOf(long), listOf(barber), listOf(client))
                .map { it.toString() },
        )
    }
}
