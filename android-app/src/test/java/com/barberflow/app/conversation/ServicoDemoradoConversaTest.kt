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
import java.time.LocalTime
import java.time.ZoneId

/** O robô não pode negar o sábado para a progressiva quando uma das profissionais tem espaço. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ServicoDemoradoConversaTest {
    private lateinit var db: AppDatabase
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val saturday = LocalDate.of(2026, 9, 19)
    private val now = at(LocalTime.of(18, 0), LocalDate.of(2026, 9, 16))
    private var seq = 0

    private fun at(time: LocalTime, date: LocalDate = saturday): Long =
        date.atTime(time).atZone(zone).toInstant().toEpochMilli()

    private suspend fun send(text: String): ProcessResult =
        PersistentConversationCoordinator(db).process("demorado-${seq++}", "chat", "client", text, now)

    private suspend fun book(professionalId: String, end: LocalTime) = assertTrue(
        BookingStore(db).reserve(
            AppointmentEntity("cut-$professionalId", "other", professionalId, "cut-$professionalId", at(LocalTime.of(9, 0)), at(end), "CONFIRMED"),
        ),
    )

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).build()
        val dao = db.dao()
        dao.saveSettings(BotSettingsEntity(paused = false, timezone = zone.id))
        dao.saveClient(ClientEntity("client", "Maria", "", source = null, nameConfirmed = true))
        dao.saveClient(ClientEntity("other", "Carla", "", source = null, nameConfirmed = true))
        dao.saveService(ServiceEntity("prog", "Progressiva", 180, 25_000))
        for ((id, name) in listOf("pro-a" to "Ana", "pro-b" to "Bia")) {
            dao.saveProfessional(ProfessionalEntity(id, name))
            dao.saveProfessionalService(ProfessionalServiceEntity(id, "prog"))
            dao.saveWorkingHours(WorkingHoursEntity("sat-$id", id, 6, 9 * 60, 14 * 60))
        }
    }

    /** Serviços curtos só para ocupar a agenda; ficam inativos para o cardápio ter só a progressiva. */
    private suspend fun occupy(anaUntil: LocalTime, biaUntil: LocalTime) {
        for ((id, end) in listOf("pro-a" to anaUntil, "pro-b" to biaUntil)) {
            val minutes = end.toSecondOfDay() / 60 - 9 * 60
            val service = ServiceEntity("cut-$id", "Curto $id", minutes, 3_000)
            db.dao().saveService(service)
            db.dao().saveProfessionalService(ProfessionalServiceEntity(id, service.id))
            book(id, end)
            db.dao().saveService(service.copy(active = false))
        }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun askAnyProfessional(): ProcessResult {
        send("oi")
        send("1") // Agendar horário
        send("1") // Progressiva
        return send("3") // 1=Ana, 2=Bia, 3=Qualquer disponível
    }

    @Test
    fun `controle - sabado vazio marca a progressiva as nove`() = runBlocking {
        val days = askAnyProfessional()
        assertEquals(days.reply, Step.DATE, days.session.step)
        val times = send("1")
        assertTrue(times.reply, times.reply!!.contains("09:00"))
        send("1")
        val done = send("1")
        assertEquals(done.reply, Step.COMPLETE, done.session.step)
        assertEquals(at(LocalTime.of(9, 0)), db.dao().appointment(requireNotNull(done.bookingId))!!.startsAtEpochMs)
    }

    @Test
    fun `defeito - robo oferece o sabado e marca com quem tem espaco`() = runBlocking {
        // Ana só fica livre às 12:00 (não cabem 3 horas); Bia fica livre às 9:40.
        occupy(anaUntil = LocalTime.of(12, 0), biaUntil = LocalTime.of(9, 40))
        val days = askAnyProfessional()
        assertEquals("Bia está livre das 9:40 às 14:00:\n${days.reply}", Step.DATE, days.session.step)
        assertTrue(days.reply, days.reply!!.contains("19/09"))
        val times = send("1")
        assertTrue(times.reply, times.reply!!.contains("1️⃣ 09:40"))
        send("1")
        val done = send("1")
        assertEquals(done.reply, Step.COMPLETE, done.session.step)
        val booking = db.dao().appointment(requireNotNull(done.bookingId))!!
        assertEquals("pro-b", booking.professionalId)
        assertEquals(at(LocalTime.of(9, 40)), booking.startsAtEpochMs)
        assertEquals(at(LocalTime.of(12, 40)), booking.endsAtEpochMs)
    }
}
