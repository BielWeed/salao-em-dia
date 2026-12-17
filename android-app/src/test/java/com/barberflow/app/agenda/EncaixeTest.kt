package com.barberflow.app.agenda

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class EncaixeTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val wednesday = LocalDate.of(2026, 12, 16)
    private val joao = "pro-joao"
    private val lucas = "pro-lucas"
    private val thirtyMin = 30 * 60_000L
    private val fortyFiveMin = 45 * 60_000L

    private fun epochMs(
        time: LocalTime,
        date: LocalDate = wednesday,
        targetZone: ZoneId = zone,
    ): Long = LocalDateTime.of(date, time).atZone(targetZone).toInstant().toEpochMilli()

    private fun hours(
        id: String,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        dayOfWeek: Int = wednesday.dayOfWeek.value,
        professionalId: String = joao,
    ) = WorkingHoursEntity(
        id = id,
        professionalId = professionalId,
        dayOfWeek = dayOfWeek,
        startMinute = startHour * 60 + startMinute,
        endMinute = endHour * 60 + endMinute,
    )

    private fun block(
        id: String,
        start: LocalTime,
        end: LocalTime,
        date: LocalDate = wednesday,
        professionalId: String = joao,
        targetZone: ZoneId = zone,
    ) = TimeBlockEntity(
        id = id,
        professionalId = professionalId,
        startsAtEpochMs = epochMs(start, date, targetZone),
        endsAtEpochMs = epochMs(end, date, targetZone),
        reason = "Folga",
    )

    private fun appointment(
        id: String,
        start: LocalTime,
        end: LocalTime,
        status: String = STATUS_CONFIRMED,
        date: LocalDate = wednesday,
        professionalId: String = joao,
        targetZone: ZoneId = zone,
    ) = AppointmentEntity(
        id = id,
        clientId = "cli-1",
        professionalId = professionalId,
        serviceId = "svc-1",
        startsAtEpochMs = epochMs(start, date, targetZone),
        endsAtEpochMs = epochMs(end, date, targetZone),
        status = status,
    )

    @Test
    fun `ok no meio do expediente inclusive fora da grade do robo`() {
        val window = listOf(hours("wed", 9, 0, 12, 0))
        val now = epochMs(LocalTime.of(8, 0))

        // 09:30 num serviço de 45 min (grade seria 09:00, 09:45, 10:30, 11:15) -> 09:30..10:15 cabe inteiro.
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Limites exatos da janela: 09:00..09:45 e 11:15..12:00.
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 0),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(11, 15),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `no passado recusa horario anterior ou igual a agora e aceita estritamente futuro`() {
        val window = listOf(hours("wed", 9, 0, 18, 0))
        val now = epochMs(LocalTime.of(10, 0))

        assertEquals(
            EncaixeResultado.NoPassado,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 30),
                durationMs = thirtyMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.NoPassado,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 0),
                durationMs = thirtyMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 0),
                durationMs = thirtyMin,
                nowEpochMs = now - 1L,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `fora do expediente recusa comecar antes, terminar depois do fim, intervalo e dia sem jornada`() {
        val twoShifts = listOf(
            hours("morning", 9, 0, 12, 0),
            hours("afternoon", 13, 30, 18, 0),
        )
        val now = epochMs(LocalTime.of(7, 0))

        // Começa antes da abertura (08:30..09:15).
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(8, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = twoShifts,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Começa dentro da manhã mas termina depois das 12:00 (11:30..12:15).
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(11, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = twoShifts,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Cai no intervalo de almoço (12:30..13:15).
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(12, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = twoShifts,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Termina depois do fechamento da tarde (17:30..18:15).
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(17, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = twoShifts,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Cabe inteiro no segundo turno (14:10..14:55).
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(14, 10),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = twoShifts,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Dia sem expediente cadastrado (só terça e quinta).
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 0),
                durationMs = thirtyMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = listOf(
                    hours("tue", 9, 0, 18, 0, dayOfWeek = 2),
                    hours("thu", 9, 0, 18, 0, dayOfWeek = 4),
                ),
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Duração inválida.
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 0),
                durationMs = 0L,
                nowEpochMs = now,
                zone = zone,
                workingHours = twoShifts,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `na folga recusa sobreposicao total ou parcial e aceita adjacente`() {
        val window = listOf(hours("wed", 9, 0, 18, 0))
        val now = epochMs(LocalTime.of(8, 0))
        val partialBlock = listOf(block("pausa", LocalTime.of(10, 0), LocalTime.of(10, 30)))

        // Cruza início do bloqueio (09:30..10:15).
        assertEquals(
            EncaixeResultado.NaFolga,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = partialBlock,
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Cruza fim do bloqueio (10:15..11:00).
        assertEquals(
            EncaixeResultado.NaFolga,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 15),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = partialBlock,
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Adjacente antes (09:15..10:00) e adjacente depois (10:30..11:15) são permitidos.
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 15),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = partialBlock,
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = partialBlock,
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        // Folga de dia inteiro.
        val fullDayOff = TimeBlockEntity(
            id = "day-off",
            professionalId = joao,
            startsAtEpochMs = wednesday.atStartOfDay(zone).toInstant().toEpochMilli(),
            endsAtEpochMs = wednesday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            reason = "Folga",
        )
        assertEquals(
            EncaixeResultado.NaFolga,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(14, 0),
                durationMs = thirtyMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = listOf(fullDayOff),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `conflito com agendamento confirmado recusa sobreposicao e aceita adjacente`() {
        val window = listOf(hours("wed", 9, 0, 18, 0))
        val now = epochMs(LocalTime.of(8, 0))
        val existing = listOf(appointment("a1", LocalTime.of(10, 0), LocalTime.of(10, 30)))

        // Cruza início (09:30..10:15), exato (10:00..10:45) e cruza fim (10:15..11:00).
        assertEquals(
            EncaixeResultado.Conflito,
            encaixeValido(wednesday, LocalTime.of(9, 30), fortyFiveMin, now, zone, window, emptyList(), existing, joao),
        )
        assertEquals(
            EncaixeResultado.Conflito,
            encaixeValido(wednesday, LocalTime.of(10, 0), fortyFiveMin, now, zone, window, emptyList(), existing, joao),
        )
        assertEquals(
            EncaixeResultado.Conflito,
            encaixeValido(wednesday, LocalTime.of(10, 15), fortyFiveMin, now, zone, window, emptyList(), existing, joao),
        )

        // Adjacentes antes (09:15..10:00) e depois (10:30..11:15) são livres.
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(wednesday, LocalTime.of(9, 15), fortyFiveMin, now, zone, window, emptyList(), existing, joao),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(wednesday, LocalTime.of(10, 30), fortyFiveMin, now, zone, window, emptyList(), existing, joao),
        )
    }

    @Test
    fun `agendamento cancelado nao conflita`() {
        val window = listOf(hours("wed", 9, 0, 12, 0))
        val now = epochMs(LocalTime.of(8, 0))
        val appointments = listOf(
            appointment("c1", LocalTime.of(9, 30), LocalTime.of(10, 15), status = "CANCELLED"),
            appointment("c2", LocalTime.of(10, 0), LocalTime.of(10, 30), status = "OTHER"),
        )

        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = appointments,
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `excludeAppointmentId ignora o proprio agendamento mas mantem conflito com outros`() {
        val window = listOf(hours("wed", 9, 0, 14, 0))
        val now = epochMs(LocalTime.of(8, 0))
        val self = appointment("self", LocalTime.of(9, 30), LocalTime.of(10, 15))
        val other = appointment("other", LocalTime.of(11, 0), LocalTime.of(11, 45))
        val all = listOf(self, other)

        // Sem excludeAppointmentId, 09:45..10:30 conflita com self (09:30..10:15).
        assertEquals(
            EncaixeResultado.Conflito,
            encaixeValido(wednesday, LocalTime.of(9, 45), fortyFiveMin, now, zone, window, emptyList(), all, joao),
        )
        // Com excludeAppointmentId = "self", 09:45..10:30 passa livre.
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 45),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = all,
                professionalId = joao,
                excludeAppointmentId = "self",
            ),
        )
        // Com excludeAppointmentId = "self", cruzar "other" (10:30..11:15) continua sendo conflito.
        assertEquals(
            EncaixeResultado.Conflito,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(10, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = window,
                blocks = emptyList(),
                appointments = all,
                professionalId = joao,
                excludeAppointmentId = "self",
            ),
        )
    }

    @Test
    fun `profissional diferente nao conflita nem interfere em expediente ou folga`() {
        val now = epochMs(LocalTime.of(8, 0))
        val workingHours = listOf(
            hours("joao-am", 9, 0, 12, 0, professionalId = joao),
            hours("lucas-pm", 14, 0, 18, 0, professionalId = lucas),
        )
        val lucasBlock = block("lucas-off", LocalTime.of(9, 0), LocalTime.of(12, 0), professionalId = lucas)
        val lucasBooking = appointment("lucas-a1", LocalTime.of(9, 30), LocalTime.of(10, 15), professionalId = lucas)

        // Agendamento e folga de Lucas às 09:30 não bloqueiam João.
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(9, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = workingHours,
                blocks = listOf(lucasBlock),
                appointments = listOf(lucasBooking),
                professionalId = joao,
            ),
        )
        // Expediente da tarde é só de Lucas; para João fica fora do expediente.
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(14, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = workingHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `respeita fuso horario na virada da meia-noite`() {
        // 2026-12-17T01:00:00Z == 2026-12-16 22:00 em America/Sao_Paulo, mas já é 2026-12-17 01:00 em UTC.
        val lateNow = Instant.parse("2026-12-17T01:00:00Z").toEpochMilli()
        val lateHours = listOf(hours("late", 22, 0, 23, 30))

        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(22, 15),
                durationMs = thirtyMin,
                nowEpochMs = lateNow,
                zone = zone,
                workingHours = lateHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.NoPassado,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(22, 15),
                durationMs = thirtyMin,
                nowEpochMs = lateNow,
                zone = ZoneId.of("UTC"),
                workingHours = lateHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `mensagens de erro e reconciliacao respeitam preferencia de encaixe`() {
        assertNull(encaixeMensagemErro(EncaixeResultado.Ok))
        val errors = listOf(
            EncaixeResultado.NoPassado,
            EncaixeResultado.ForaDoExpediente,
            EncaixeResultado.NaFolga,
            EncaixeResultado.Conflito,
        ).map { result ->
            val msg = encaixeMensagemErro(result)
            assertNotNull(msg)
            assertTrue(msg!!.isNotBlank())
            msg
        }
        assertEquals(4, errors.toSet().size)

        val service45 = ServiceEntity("s45", "Corte + barba", 45, 5500L, active = true)
        val service90 = ServiceEntity("s90", "Completo", 90, 9000L, active = true)
        val barber = ProfessionalEntity(joao, "João", active = true)
        val links = listOf(
            ProfessionalServiceEntity(joao, service45.id),
            ProfessionalServiceEntity(joao, service90.id),
        )
        val wh = listOf(hours("wed", 9, 0, 12, 0))
        val now = epochMs(LocalTime.of(8, 0))
        val slots45 = bookingFreeSlots(wednesday, service45, barber, now, zone, wh, emptyList(), emptyList(), links)

        // 09:30 está fora da grade de 45 min, mas é preservado com encaixe ligado e limpo com encaixe desligado.
        assertEquals(
            LocalTime.of(9, 30),
            reconcileSelectedBookingTime(
                currentSelected = LocalTime.of(9, 30),
                availableSlots = slots45,
                permitirEncaixe = true,
                date = wednesday,
                service = service45,
                professional = barber,
                nowEpochMs = now,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalServices = links,
            ),
        )
        assertNull(
            reconcileSelectedBookingTime(
                currentSelected = LocalTime.of(9, 30),
                availableSlots = slots45,
                permitirEncaixe = false,
                date = wednesday,
                service = service45,
                professional = barber,
                nowEpochMs = now,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalServices = links,
            ),
        )
        // Com serviço de 90 min, 11:00 não cabe até 12:00 -> deve limpar mesmo com encaixe ligado.
        val slots90 = bookingFreeSlots(wednesday, service90, barber, now, zone, wh, emptyList(), emptyList(), links)
        assertNull(
            reconcileSelectedBookingTime(
                currentSelected = LocalTime.of(11, 0),
                availableSlots = slots90,
                permitirEncaixe = true,
                date = wednesday,
                service = service90,
                professional = barber,
                nowEpochMs = now,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalServices = links,
            ),
        )
    }

    @Test
    fun `encaixe cruzando emenda de janelas contiguas e aceito mas intervalo real segue recusado`() {
        val now = epochMs(LocalTime.of(8, 0))
        val contiguous = listOf(
            hours("afternoon", 12, 0, 18, 0),
            hours("morning", 9, 0, 12, 0),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(11, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = contiguous,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )

        val withOneMinuteGap = listOf(
            hours("morning", 9, 0, 12, 0),
            hours("afternoon", 12, 1, 18, 0),
        )
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(11, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = withOneMinuteGap,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )

        val differentProfessionals = listOf(
            hours("joao-am", 9, 0, 12, 0, professionalId = joao),
            hours("lucas-pm", 12, 0, 18, 0, professionalId = lucas),
        )
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = wednesday,
                start = LocalTime.of(11, 30),
                durationMs = fortyFiveMin,
                nowEpochMs = now,
                zone = zone,
                workingHours = differentProfessionals,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }

    @Test
    fun `recusa horario inexistente ou ambiguo na transicao do horario de verao`() {
        val ny = ZoneId.of("America/New_York")

        // 2026-03-08 (domingo): em America/New_York, o relógio pula de 01:59 para 03:00 (02:00..02:59 não existem).
        val springForward = LocalDate.of(2026, 3, 8)
        val springHours = listOf(hours("ny-spring", 0, 0, 6, 0, dayOfWeek = springForward.dayOfWeek.value))
        val springNow = epochMs(LocalTime.of(0, 30), date = springForward, targetZone = ny)

        assertNull(unambiguousEpochMs(springForward, LocalTime.of(2, 30), ny))
        assertNull(unambiguousEpochMs(springForward, LocalTime.of(2, 0), ny))
        assertNotNull(unambiguousEpochMs(springForward, LocalTime.of(3, 0), ny))

        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = springForward,
                start = LocalTime.of(2, 30),
                durationMs = thirtyMin,
                nowEpochMs = springNow,
                zone = ny,
                workingHours = springHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = springForward,
                start = LocalTime.of(2, 0),
                durationMs = thirtyMin,
                nowEpochMs = springNow,
                zone = ny,
                workingHours = springHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = springForward,
                start = LocalTime.of(1, 30),
                durationMs = thirtyMin,
                nowEpochMs = springNow,
                zone = ny,
                workingHours = springHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = springForward,
                start = LocalTime.of(3, 0),
                durationMs = thirtyMin,
                nowEpochMs = springNow,
                zone = ny,
                workingHours = springHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )

        // 2026-11-01 (domingo): em America/New_York, 01:00..01:59 acontecem duas vezes (horário ambíguo).
        val fallBack = LocalDate.of(2026, 11, 1)
        val fallHours = listOf(hours("ny-fall", 0, 0, 6, 0, dayOfWeek = fallBack.dayOfWeek.value))
        val fallNow = epochMs(LocalTime.of(0, 15), date = fallBack, targetZone = ny)

        assertNull(unambiguousEpochMs(fallBack, LocalTime.of(1, 30), ny))
        assertEquals(
            EncaixeResultado.ForaDoExpediente,
            encaixeValido(
                date = fallBack,
                start = LocalTime.of(1, 30),
                durationMs = thirtyMin,
                nowEpochMs = fallNow,
                zone = ny,
                workingHours = fallHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
        assertEquals(
            EncaixeResultado.Ok,
            encaixeValido(
                date = fallBack,
                start = LocalTime.of(2, 0),
                durationMs = thirtyMin,
                nowEpochMs = fallNow,
                zone = ny,
                workingHours = fallHours,
                blocks = emptyList(),
                appointments = emptyList(),
                professionalId = joao,
            ),
        )
    }
}
