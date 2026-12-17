package com.barberflow.app.agenda

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.BookingStore
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import kotlinx.coroutines.flow.first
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

/**
 * A tela só oferece "Outro horário" (encaixe) se [encaixeValido] disser Ok, e quem grava de verdade é
 * `BookingStore.reserve`. Se as duas regras divergirem, ou a tela promete um horário que o banco recusa, ou a tela
 * esconde um horário que o banco aceitaria. Aqui as duas leem o MESMO banco Room, para a MESMA lista de horários
 * candidatos, e têm de concordar em todos.
 *
 * Fora desta comparação, de propósito: "no passado". É regra só da tela (o `BookingStore` não olha o relógio),
 * por isso o "agora" abaixo fica anos antes de todos os candidatos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EncaixeParityTest {
    private lateinit var db: AppDatabase
    private lateinit var store: BookingStore

    private val zone = ZoneId.of("America/Sao_Paulo")
    private val workday = LocalDate.of(2031, 2, 5) // quarta-feira
    private val restDay = LocalDate.of(2031, 2, 9) // domingo, sem expediente cadastrado
    private val durationMs = 30 * 60_000L
    private val longAgo = LocalDateTime.of(2020, 1, 1, 0, 0).atZone(zone).toInstant().toEpochMilli()

    private fun epochMs(date: LocalDate, time: LocalTime) =
        LocalDateTime.of(date, time).atZone(zone).toInstant().toEpochMilli()

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        store = BookingStore(db)
        db.dao().saveService(ServiceEntity("cut", "Corte", 30, 3_500L))
        db.dao().saveProfessional(ProfessionalEntity("barber", "João"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber", "cut"))
        db.dao().saveClient(ClientEntity("client", "Maria", "11900000001"))
        val dow = workday.dayOfWeek.value
        db.dao().saveWorkingHours(WorkingHoursEntity("w-morning", "barber", dow, 9 * 60, 12 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("w-afternoon", "barber", dow, 13 * 60, 18 * 60))
        // folga 15:00–16:00
        db.dao().saveTimeBlock(
            TimeBlockEntity("folga", "barber", epochMs(workday, LocalTime.of(15, 0)), epochMs(workday, LocalTime.of(16, 0)), "Folga"),
        )
        // agendamento confirmado 10:00–10:30 e um cancelado 11:00–11:30 (cancelado não ocupa o horário)
        db.dao().insertAppointment(
            AppointmentEntity("busy", "client", "barber", "cut", epochMs(workday, LocalTime.of(10, 0)), epochMs(workday, LocalTime.of(10, 30)), "CONFIRMED"),
        )
        db.dao().insertAppointment(
            AppointmentEntity("gone", "client", "barber", "cut", epochMs(workday, LocalTime.of(11, 0)), epochMs(workday, LocalTime.of(11, 30)), "CANCELLED"),
        )
    }

    @After fun tearDown() { db.close() }

    /** O que a tela decide, lendo o banco como ela lê (listas inteiras de expediente, folgas e agendamentos). */
    private suspend fun screenVerdict(date: LocalDate, start: LocalTime): EncaixeResultado = encaixeValido(
        date = date,
        start = start,
        durationMs = durationMs,
        nowEpochMs = longAgo,
        zone = zone,
        workingHours = db.dao().workingHours().first(),
        blocks = db.dao().timeBlocks().first(),
        appointments = db.dao().appointments().first(),
        professionalId = "barber",
    )

    @Test fun `encaixeValido accepts exactly what BookingStore reserve accepts, on every candidate`() = runBlocking {
        val verdictsSeen = mutableSetOf<EncaixeResultado>()
        var accepted = 0
        var rejected = 0

        val candidates = buildList {
            // o dia de trabalho inteiro e as bordas, de 5 em 5 minutos (inclui dentro/fora do expediente, almoço, folga,
            // colado e sobreposto ao agendamento, e o horário do agendamento cancelado)
            var minute = 6 * 60
            while (minute <= 20 * 60) { add(workday to LocalTime.of(minute / 60, minute % 60)); minute += 5 }
            // dia sem expediente nenhum
            add(restDay to LocalTime.of(9, 0)); add(restDay to LocalTime.of(10, 30))
        }

        for ((date, time) in candidates) {
            val verdict = screenVerdict(date, time)
            val start = epochMs(date, time)
            val id = "probe-$date-$time"
            val stored = store.reserve(AppointmentEntity(id, "client", "barber", "cut", start, start + durationMs, "CONFIRMED"))
            assertEquals(
                "$date $time: a tela diz $verdict e o BookingStore ${if (stored) "aceitou" else "recusou"}",
                verdict == EncaixeResultado.Ok,
                stored,
            )
            verdictsSeen += verdict
            if (stored) {
                accepted++
                // devolve o horário: o próximo candidato tem de ser julgado sobre o mesmo banco de partida
                assertTrue(store.cancel(id))
            } else {
                rejected++
            }
        }

        // a comparação só vale se os quatro motivos de recusa e o "ok" realmente apareceram
        assertTrue("faltou algum motivo no varrido: $verdictsSeen", verdictsSeen.containsAll(
            listOf(EncaixeResultado.Ok, EncaixeResultado.ForaDoExpediente, EncaixeResultado.NaFolga, EncaixeResultado.Conflito),
        ))
        assertTrue("nenhum horário aceito: o teste não provaria nada", accepted > 0)
        assertTrue("nenhum horário recusado: o teste não provaria nada", rejected > 0)
    }

    @Test fun `the named edge cases agree with the store`() = runBlocking {
        val expected = listOf(
            LocalTime.of(9, 0) to EncaixeResultado.Ok, // primeira hora do expediente
            LocalTime.of(8, 55) to EncaixeResultado.ForaDoExpediente, // 5 min antes de abrir
            LocalTime.of(9, 30) to EncaixeResultado.Ok, // colado ANTES do agendamento das 10:00 (termina às 10:00)
            LocalTime.of(9, 35) to EncaixeResultado.Conflito, // invade o agendamento das 10:00
            LocalTime.of(10, 15) to EncaixeResultado.Conflito, // sobreposto ao agendamento
            LocalTime.of(10, 30) to EncaixeResultado.Ok, // colado DEPOIS do agendamento
            LocalTime.of(11, 0) to EncaixeResultado.Ok, // o horário do agendamento CANCELADO está livre
            LocalTime.of(11, 30) to EncaixeResultado.Ok, // último que fecha às 12:00
            LocalTime.of(11, 45) to EncaixeResultado.ForaDoExpediente, // cruza o fim da janela da manhã
            LocalTime.of(12, 15) to EncaixeResultado.ForaDoExpediente, // almoço (sem expediente)
            LocalTime.of(14, 30) to EncaixeResultado.Ok, // colado ANTES da folga das 15:00
            LocalTime.of(14, 45) to EncaixeResultado.NaFolga, // invade a folga
            LocalTime.of(16, 0) to EncaixeResultado.Ok, // colado DEPOIS da folga
            LocalTime.of(17, 30) to EncaixeResultado.Ok, // termina às 18:00 em ponto
            LocalTime.of(17, 45) to EncaixeResultado.ForaDoExpediente, // passa das 18:00
        )
        for ((time, verdictExpected) in expected) {
            assertEquals("tela em $time", verdictExpected, screenVerdict(workday, time))
            val start = epochMs(workday, time)
            val id = "named-$time"
            val stored = store.reserve(AppointmentEntity(id, "client", "barber", "cut", start, start + durationMs, "CONFIRMED"))
            assertEquals("banco em $time", verdictExpected == EncaixeResultado.Ok, stored)
            if (stored) assertTrue(store.cancel(id))
        }
        assertEquals(EncaixeResultado.ForaDoExpediente, screenVerdict(restDay, LocalTime.of(9, 0)))
    }

    @Test fun `contiguous working hour windows agree between encaixeValido and BookingStore reserve`() = runBlocking {
        val dow = workday.dayOfWeek.value
        val fortyFiveMin = 45 * 60_000L
        db.dao().saveService(ServiceEntity("combo", "Escova + hidratação", 45, 5_500L))
        db.dao().saveProfessional(ProfessionalEntity("barber-seam", "Carla"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("barber-seam", "combo"))
        db.dao().saveWorkingHours(WorkingHoursEntity("seam-pm", "barber-seam", dow, 12 * 60, 18 * 60))
        db.dao().saveWorkingHours(WorkingHoursEntity("seam-am", "barber-seam", dow, 9 * 60, 12 * 60))

        val crossTime = LocalTime.of(11, 30)
        val verdict = encaixeValido(
            date = workday,
            start = crossTime,
            durationMs = fortyFiveMin,
            nowEpochMs = longAgo,
            zone = zone,
            workingHours = db.dao().workingHours().first(),
            blocks = db.dao().timeBlocks().first(),
            appointments = db.dao().appointments().first(),
            professionalId = "barber-seam",
        )
        val start = epochMs(workday, crossTime)
        val stored = store.reserve(
            AppointmentEntity("seam-appt", "client", "barber-seam", "combo", start, start + fortyFiveMin, "CONFIRMED"),
        )
        assertEquals(EncaixeResultado.Ok, verdict)
        assertTrue(stored)
    }
}
