package com.barberflow.app.agenda

import androidx.compose.material3.ExperimentalMaterial3Api
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.data.WorkingHoursEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class AgendaLogicTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val wednesday = LocalDate.of(2026, 12, 16)

    private val rafael = ProfessionalEntity("pro-rafael", "Rafael", active = true)
    private val bruno = ProfessionalEntity("pro-bruno", "Bruno", active = true)
    private val inactiveBarber = ProfessionalEntity("pro-old", "Antigo", active = false)

    private val beard = ServiceEntity("svc-beard", "Barba", 20, 2500L, active = true)
    private val cut = ServiceEntity("svc-cut", "Corte", 30, 3500L, active = true)
    private val combo = ServiceEntity("svc-combo", "Corte + barba", 45, 5500L, active = true)
    private val inactiveShort = ServiceEntity("svc-old", "Express", 10, 1500L, active = false)

    private val joao = ClientEntity("cli-joao", "João Pedro", "(34) 99123-4567")
    private val marcos = ClientEntity("cli-marcos", "Marcos Silva", "(34) 99633-1290")
    private val andre = ClientEntity("cli-andre", "André Souza", "")

    private fun epochMs(
        date: LocalDate,
        time: LocalTime,
        targetZone: ZoneId = zone,
    ): Long = LocalDateTime.of(date, time).atZone(targetZone).toInstant().toEpochMilli()

    private fun appointment(
        id: String,
        date: LocalDate = wednesday,
        start: LocalTime,
        durationMinutes: Long = 30L,
        clientId: String = joao.id,
        professionalId: String = rafael.id,
        serviceId: String = cut.id,
        status: String = STATUS_CONFIRMED,
        targetZone: ZoneId = zone,
    ): AppointmentEntity {
        val startMs = epochMs(date, start, targetZone)
        return AppointmentEntity(
            id = id,
            clientId = clientId,
            professionalId = professionalId,
            serviceId = serviceId,
            startsAtEpochMs = startMs,
            endsAtEpochMs = startMs + durationMinutes * 60_000L,
            status = status,
        )
    }

    private fun hours(
        id: String,
        dayOfWeek: Int = wednesday.dayOfWeek.value,
        startHour: Int = 9,
        startMinute: Int = 0,
        endHour: Int = 12,
        endMinute: Int = 0,
        professionalId: String = rafael.id,
    ) = WorkingHoursEntity(
        id = id,
        professionalId = professionalId,
        dayOfWeek = dayOfWeek,
        startMinute = startHour * 60 + startMinute,
        endMinute = endHour * 60 + endMinute,
    )

    @Test
    fun `agenda day strip starts on Monday marks selected today past and confirmed dots respecting filter`() {
        val monday = LocalDate.of(2026, 12, 14)
        val tuesday = LocalDate.of(2026, 12, 15)
        val thursday = LocalDate.of(2026, 12, 17)
        val appointments = listOf(
            appointment("a-mon", date = monday, start = LocalTime.of(10, 0), professionalId = rafael.id),
            appointment("a-tue-cancel", date = tuesday, start = LocalTime.of(10, 0), professionalId = rafael.id, status = "CANCELLED"),
            appointment("a-thu-bruno", date = thursday, start = LocalTime.of(11, 0), professionalId = bruno.id),
        )

        val allStrip = buildAgendaDayStrip(
            selectedDate = wednesday,
            today = wednesday,
            appointments = appointments,
            zone = zone,
            professionalFilterId = null,
            daysCount = 7,
        )
        assertEquals(7, allStrip.size)
        assertEquals(monday, allStrip.first().date)
        assertEquals(listOf("S", "T", "Q", "Q", "S", "S", "D"), allStrip.map { it.weekdayInitial })
        assertTrue(allStrip[0].isPast)
        assertTrue(allStrip[0].hasAppointments)
        assertFalse(allStrip[1].hasAppointments) // cancelado não acende ponto
        assertTrue(allStrip[2].isSelected)
        assertTrue(allStrip[2].isToday)
        assertFalse(allStrip[2].isPast)
        assertTrue(allStrip[3].hasAppointments)

        val rafaelStrip = buildAgendaDayStrip(
            selectedDate = wednesday,
            today = wednesday,
            appointments = appointments,
            zone = zone,
            professionalFilterId = rafael.id,
            daysCount = 7,
        )
        assertTrue(rafaelStrip[0].hasAppointments)
        assertFalse(rafaelStrip[3].hasAppointments) // quinta é só do Bruno

        assertTrue(buildAgendaDayStrip(wednesday, wednesday, emptyList(), zone, daysCount = 0).isEmpty())
    }

    @Test
    fun `booking day strip labels Hoje Amanha same month and includes distant date without duplicates`() {
        val distant = LocalDate.of(2031, 2, 3)
        val withDistant = buildBookingDayStrip(selectedDate = distant, today = wednesday, daysCount = 5)
        assertEquals(6, withDistant.size)
        assertEquals("Hoje", withDistant[0].label)
        assertEquals("Amanhã", withDistant[1].label)
        assertEquals("Sex, 18", withDistant[2].label)
        assertEquals("03/02/2031", withDistant.last().label)
        assertTrue(withDistant.last().isSelected)
        assertEquals(1, withDistant.count { it.isSelected })

        val nextMonth = LocalDate.of(2027, 1, 2)
        assertEquals("02/01/2027", formatBookingDayChipLabel(nextMonth, wednesday))

        val sameYearOtherMonth = LocalDate.of(2026, 11, 20)
        assertEquals("Sex, 20 nov", formatBookingDayChipLabel(sameYearOtherMonth, wednesday))

        val withinWindow = buildBookingDayStrip(selectedDate = wednesday.plusDays(1), today = wednesday, daysCount = 5)
        assertEquals(5, withinWindow.size)
        assertTrue(withinWindow[1].isSelected)
    }

    @Test
    fun `focused professional resolves single active barber or explicit filter when two or more exist`() {
        assertNull(resolveFocusedProfessionalId(emptyList(), null))
        assertNull(resolveEffectiveProfessionalFilter(emptyList(), rafael.id))

        // Único profissional ativo: sem filtro visível, mas "Todos" foca nele automaticamente para horários livres.
        assertNull(resolveEffectiveProfessionalFilter(listOf(rafael), rafael.id))
        assertEquals(rafael.id, resolveFocusedProfessionalId(listOf(rafael), null))
        assertEquals(rafael.id, resolveFocusedProfessionalId(listOf(rafael), ""))

        // Dois ativos: "Todos" não tem foco; chip específico tem foco; ID inativo/inválido volta para null.
        val twoActive = listOf(rafael, bruno)
        assertNull(resolveFocusedProfessionalId(twoActive, null))
        assertNull(resolveFocusedProfessionalId(twoActive, ""))
        assertEquals(bruno.id, resolveFocusedProfessionalId(twoActive, bruno.id))
        assertNull(resolveFocusedProfessionalId(twoActive, inactiveBarber.id))

        // Com "Todos" e 1 ativo, a timeline traz os livres dele; com 2 ativos, "Todos" não traz livres.
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val wh = listOf(hours("wh-r", startHour = 9, endHour = 11, professionalId = rafael.id))
        val singleTimeline = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = resolveFocusedProfessionalId(listOf(rafael), ""),
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = emptyList(),
        )
        assertEquals(1, singleTimeline.count { it is AgendaTimelineRow.FreeSlot })

        val allTwoActiveTimeline = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = resolveFocusedProfessionalId(twoActive, ""),
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = emptyList(),
        )
        assertTrue(allTwoActiveTimeline.isEmpty())
    }

    @Test
    fun `shortest active service duration ignores inactive services`() {
        assertEquals(20 * 60_000L, shortestActiveServiceDurationMs(listOf(cut, beard, combo, inactiveShort)))
        assertNull(shortestActiveServiceDurationMs(listOf(inactiveShort)))
        assertNull(shortestActiveServiceDurationMs(emptyList()))
    }

    @Test
    fun `shortest active service duration for professional uses only linked active services`() {
        val allServices = listOf(cut, beard, combo, inactiveShort)
        val links = listOf(
            ProfessionalServiceEntity(rafael.id, cut.id),
            ProfessionalServiceEntity(rafael.id, combo.id),
            ProfessionalServiceEntity(rafael.id, inactiveShort.id),
            ProfessionalServiceEntity(bruno.id, beard.id),
        )
        assertEquals(30 * 60_000L, shortestActiveServiceDurationMs(allServices, rafael.id, links))
        assertEquals(20 * 60_000L, shortestActiveServiceDurationMs(allServices, bruno.id, links))
        assertNull(shortestActiveServiceDurationMs(allServices, rafael.id, emptyList()))
        assertNull(shortestActiveServiceDurationMs(allServices, rafael.id, listOf(ProfessionalServiceEntity(rafael.id, inactiveShort.id))))
    }

    @Test
    fun `active service durations for professional uses only linked active services`() {
        val allServices = listOf(cut, beard, combo, inactiveShort)
        val links = listOf(
            ProfessionalServiceEntity(rafael.id, cut.id),
            ProfessionalServiceEntity(rafael.id, combo.id),
            ProfessionalServiceEntity(rafael.id, inactiveShort.id),
            ProfessionalServiceEntity(bruno.id, beard.id),
        )
        assertEquals(listOf(30 * 60_000L, 45 * 60_000L), activeServiceDurationsMs(allServices, rafael.id, links))
        assertEquals(listOf(20 * 60_000L), activeServiceDurationsMs(allServices, bruno.id, links))
        assertTrue(activeServiceDurationsMs(allServices, rafael.id, emptyList()).isEmpty())
    }

    @Test
    fun `filter agenda appointments separates day and week keeps cancelled marks past next up and fallbacks`() {
        val nowMs = epochMs(wednesday, LocalTime.of(9, 10))
        val monday = LocalDate.of(2026, 12, 14)
        val nextWeekMonday = LocalDate.of(2026, 12, 21)
        val entries = listOf(
            appointment("mon", date = monday, start = LocalTime.of(10, 0), professionalId = bruno.id),
            appointment("past", date = wednesday, start = LocalTime.of(8, 30), durationMinutes = 30, professionalId = bruno.id),
            appointment("next", date = wednesday, start = LocalTime.of(9, 30), durationMinutes = 45, serviceId = combo.id, professionalId = rafael.id),
            appointment("cancelled", date = wednesday, start = LocalTime.of(10, 0), status = "CANCELLED", professionalId = rafael.id),
            appointment("later", date = wednesday, start = LocalTime.of(10, 30), clientId = "missing-cli", serviceId = "missing-svc", professionalId = "missing-pro"),
            appointment("next-week", date = nextWeekMonday, start = LocalTime.of(9, 0)),
        )

        val dayItems = filterAgendaAppointments(
            appointments = entries,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, bruno),
            services = listOf(cut, combo),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        )
        assertEquals(listOf("past", "next", "cancelled", "later"), dayItems.map { it.id })
        assertTrue(dayItems[0].isPast)
        assertFalse(dayItems[0].isNextUp)
        assertTrue(dayItems[1].isNextUp)
        assertEquals(45, dayItems[1].durationMinutes)
        assertEquals("Corte + barba", dayItems[1].serviceName)
        assertTrue(dayItems[2].isCancelled)
        assertFalse(dayItems[2].isPast)
        assertFalse(dayItems[2].isNextUp)
        assertEquals("Cliente", dayItems[3].clientName)
        assertEquals("Serviço", dayItems[3].serviceName)
        assertEquals("Profissional", dayItems[3].professionalName)

        val weekItems = filterAgendaAppointments(
            appointments = entries,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, bruno),
            services = listOf(cut, combo),
            selectedDate = wednesday,
            mode = AgendaViewMode.WEEK,
            zone = zone,
            nowEpochMs = nowMs,
        )
        assertEquals(listOf("mon", "past", "next", "cancelled", "later"), weekItems.map { it.id })

        val onlyRafaelDay = filterAgendaAppointments(
            appointments = entries,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, bruno),
            services = listOf(cut, combo),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
            professionalFilterId = rafael.id,
        )
        assertEquals(listOf("next", "cancelled"), onlyRafaelDay.map { it.id })
    }

    @Test
    fun `filter agenda respects timezone rollover across midnight`() {
        // 2026-12-16 23:30 em São Paulo == 2026-12-17 02:30 em UTC.
        val lateSp = appointment("late", date = wednesday, start = LocalTime.of(23, 30), targetZone = zone)
        val nowMs = Instant.parse("2026-12-17T01:00:00Z").toEpochMilli()

        val spDay = filterAgendaAppointments(
            appointments = listOf(lateSp),
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        )
        assertEquals(listOf("late"), spDay.map { it.id })
        assertEquals(LocalTime.of(23, 30), spDay.first().startsAt)

        val utcDay = filterAgendaAppointments(
            appointments = listOf(lateSp),
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = ZoneId.of("UTC"),
            nowEpochMs = nowMs,
        )
        assertTrue(utcDay.isEmpty())
    }

    @Test
    fun `day timeline interleaves bookings and free slots only when a single barber is focused`() {
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val booked0930 = appointment("b-0930", start = LocalTime.of(9, 30), durationMinutes = 30)
        val cancelled1000 = appointment("c-1000", start = LocalTime.of(10, 0), durationMinutes = 30, status = "CANCELLED")
        val allAppointments = listOf(booked0930, cancelled1000)
        val dayItems = filterAgendaAppointments(
            appointments = allAppointments,
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        )
        val wh = listOf(hours("wh", startHour = 9, endHour = 11))

        val focusedTimeline = buildDayTimeline(
            dayAppointments = dayItems,
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = allAppointments,
        )
        // 09:00..09:30 livre, 09:30 booked, 10:00 cancelled, 10:00..11:00 livre (10:00 + 10:30 agrupados)
        assertEquals(4, focusedTimeline.size)
        assertEquals(
            AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 0), LocalTime.of(9, 30), rafael.id),
            focusedTimeline[0],
        )
        assertTrue(focusedTimeline[1] is AgendaTimelineRow.Booked)
        assertEquals("c-1000", (focusedTimeline[2] as AgendaTimelineRow.Booked).item.id)
        assertEquals(
            AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(10, 0), LocalTime.of(11, 0), rafael.id),
            focusedTimeline[3],
        )

        val unfocusedTimeline = buildDayTimeline(
            dayAppointments = dayItems,
            date = wednesday,
            focusedProfessionalId = null,
            activeServiceDurationsMs = listOf(30 * 60_000L),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = allAppointments,
        )
        assertTrue(unfocusedTimeline.all { it is AgendaTimelineRow.Booked })
    }

    @Test
    fun `booking free slots rejects inactive service or barber and reconcile clears prefilled time that no longer fits`() {
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))
        val conflictAt1000 = appointment("busy", start = LocalTime.of(10, 0), durationMinutes = 30)
        val links = listOf(
            ProfessionalServiceEntity(rafael.id, cut.id),
            ProfessionalServiceEntity(rafael.id, combo.id),
            ProfessionalServiceEntity(rafael.id, inactiveShort.id),
            ProfessionalServiceEntity(inactiveBarber.id, cut.id),
        )

        assertTrue(bookingFreeSlots(wednesday, inactiveShort, rafael, nowMs, zone, wh, emptyList(), emptyList(), links).isEmpty())
        assertTrue(bookingFreeSlots(wednesday, cut, inactiveBarber, nowMs, zone, wh, emptyList(), emptyList(), links).isEmpty())
        assertTrue(bookingFreeSlots(wednesday, beard, rafael, nowMs, zone, wh, emptyList(), emptyList(), links).isEmpty())
        assertTrue(bookingFreeSlots(wednesday, cut, rafael, nowMs, zone, wh, emptyList(), emptyList(), emptyList()).isEmpty())

        val slotsCut = bookingFreeSlots(wednesday, cut, rafael, nowMs, zone, wh, emptyList(), listOf(conflictAt1000), links)
        assertTrue(LocalTime.of(9, 30) in slotsCut)
        // A função viva (a que as telas usam), com o encaixe desligado: só vale o que está na grade livre.
        fun reconcile(selected: LocalTime, slots: List<LocalTime>, service: ServiceEntity) = reconcileSelectedBookingTime(
            currentSelected = selected,
            availableSlots = slots,
            permitirEncaixe = false,
            date = wednesday,
            service = service,
            professional = rafael,
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            appointments = listOf(conflictAt1000),
            professionalServices = links,
        )
        assertEquals(LocalTime.of(9, 30), reconcile(LocalTime.of(9, 30), slotsCut, cut))
        // Mesmo com encaixe ligado, par profissional-serviço sem vínculo é recusado.
        assertNull(
            reconcileSelectedBookingTime(
                currentSelected = LocalTime.of(9, 30),
                availableSlots = slotsCut,
                permitirEncaixe = true,
                date = wednesday,
                service = beard,
                professional = rafael,
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                appointments = listOf(conflictAt1000),
                professionalServices = links,
            ),
        )

        // Trocando para serviço de 45 min: 09:30 não cabe mais (bate no agendamento das 10:00) -> deve limpar.
        val slotsCombo = bookingFreeSlots(wednesday, combo, rafael, nowMs, zone, wh, emptyList(), listOf(conflictAt1000), links)
        assertNull(reconcile(LocalTime.of(9, 30), slotsCombo, combo))
        assertEquals(LocalTime.of(9, 0), reconcile(LocalTime.of(9, 0), slotsCombo, combo))
    }

    @Test
    fun `reschedule free slots uses original duration excludes self and original start and keeps other conflicts`() {
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        // Agendamento original de 45 min às 09:45, mesmo que o serviço no catálogo hoje tenha 30 min.
        val editedCutService = cut.copy(durationMinutes = 30)
        val selfAppt = appointment("self", start = LocalTime.of(9, 45), durationMinutes = 45, serviceId = editedCutService.id)
        val otherAppt = appointment("other", start = LocalTime.of(11, 15), durationMinutes = 45)
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))
        val blockAt1030 = TimeBlockEntity(
            id = "blk",
            professionalId = rafael.id,
            startsAtEpochMs = epochMs(wednesday, LocalTime.of(10, 30)),
            endsAtEpochMs = epochMs(wednesday, LocalTime.of(11, 0)),
            reason = "Pausa",
        )

        val slots = rescheduleFreeSlots(
            appointment = selfAppt,
            targetDate = wednesday,
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = listOf(blockAt1030),
            appointments = listOf(selfAppt, otherAppt),
            services = listOf(editedCutService),
            professionals = listOf(rafael),
            clients = listOf(joao),
        )
        // Janela 09:00..12:00 com passo de 45 min -> 09:00, 09:45 (excluído por ser o atual), 10:30 (bloqueado), 11:15 (outro)
        assertEquals(listOf(LocalTime.of(9, 0)), slots)

        // Sem bloqueio, 10:30 também fica disponível (e 09:45 continua excluído).
        val slotsWithoutBlock = rescheduleFreeSlots(
            appointment = selfAppt,
            targetDate = wednesday,
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            appointments = listOf(selfAppt, otherAppt),
            services = listOf(editedCutService),
            professionals = listOf(rafael),
            clients = listOf(joao),
        )
        assertEquals(listOf(LocalTime.of(9, 0), LocalTime.of(10, 30)), slotsWithoutBlock)

        // Sobreposição parcial com o próprio agendamento (09:15..10:00) deve ficar livre ao excluí-lo:
        // tanto 09:00..09:45 quanto 09:45..10:30 sobrepunham 09:15..10:00 e agora ficam livres.
        val overlappingSelf = appointment("self-overlap", start = LocalTime.of(9, 15), durationMinutes = 45, serviceId = editedCutService.id)
        val overlapSlots = rescheduleFreeSlots(
            appointment = overlappingSelf,
            targetDate = wednesday,
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            appointments = listOf(overlappingSelf, otherAppt),
            services = listOf(editedCutService),
            professionals = listOf(rafael),
            clients = listOf(joao),
        )
        assertEquals(listOf(LocalTime.of(9, 0), LocalTime.of(9, 45), LocalTime.of(10, 30)), overlapSlots)

        // Serviço ou profissional inativo ou agendamento cancelado recusam remarcação.
        assertFalse(canRescheduleAppointment(selfAppt.copy(status = "CANCELLED"), listOf(editedCutService), listOf(rafael), listOf(joao)))
        assertFalse(canRescheduleAppointment(selfAppt, listOf(editedCutService.copy(active = false)), listOf(rafael), listOf(joao)))
        assertFalse(canRescheduleAppointment(selfAppt, listOf(editedCutService), listOf(rafael.copy(active = false)), listOf(joao)))
        assertTrue(
            rescheduleFreeSlots(
                appointment = selfAppt,
                targetDate = wednesday,
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                appointments = listOf(selfAppt),
                services = listOf(editedCutService.copy(active = false)),
                professionals = listOf(rafael),
                clients = listOf(joao),
            ).isEmpty(),
        )
    }

    @Test
    fun `filter clients matches accent insensitive names and digit only phone queries`() {
        val clients = listOf(joao, marcos, andre)
        assertEquals(clients, filterClients(clients, "   "))
        assertEquals(listOf(joao), filterClients(clients, "joao"))
        assertEquals(listOf(andre), filterClients(clients, "ANDRE"))
        assertEquals(listOf(joao), filterClients(clients, "991234567"))
        assertEquals(listOf(marcos), filterClients(clients, "99633-1290"))
        assertTrue(filterClients(clients, "inexistente").isEmpty())
    }

    @Test
    fun `formatting and parsing helpers match Brazilian Portuguese design copy`() {
        assertEquals("R$ 35", formatPriceBrl(3500L))
        assertEquals("R$ 35,50", formatPriceBrl(3550L))
        assertEquals("R$ 0,05", formatPriceBrl(5L))
        assertEquals("JP", clientInitials("João Pedro"))
        assertEquals("JP", clientInitials("  João   \t  Pedro  "))
        assertEquals("M", clientInitials("Maria"))
        assertEquals("C", clientInitials("   "))

        assertEquals("Hoje, 16 de dez", formatFriendlyDate(wednesday, wednesday))
        assertEquals("Amanhã, 17 de dez", formatFriendlyDate(wednesday.plusDays(1), wednesday))
        assertEquals(
            "Hoje, 16 de dez · 11:00 às 11:45 · R$ 55",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.of(11, 0), 45, 5500L, zone),
        )
        assertEquals("Semana de 14 a 20 de dez", formatWeekRangeLabel(wednesday))
        assertEquals("Semana de 28 dez a 3 jan", formatWeekRangeLabel(LocalDate.of(2026, 12, 30)))

        assertEquals(AgendaViewMode.DAY, parseAgendaViewMode(null))
        assertEquals(AgendaViewMode.DAY, parseAgendaViewMode("invalid"))
        assertEquals(AgendaViewMode.WEEK, parseAgendaViewMode("WEEK"))
        assertEquals(wednesday, parseIsoDateOrDefault("invalida", wednesday))
        assertEquals(LocalDate.of(2031, 2, 3), parseIsoDateOrDefault("2031-02-03", wednesday))
        assertEquals(LocalTime.of(14, 45), parseIsoTimeOrNull("14:45"))
        assertNull(parseIsoTimeOrNull("25:99"))
    }

    @Test
    fun `weekRange returns Monday to Sunday and matches label day strip and week filter`() {
        val monday = LocalDate.of(2026, 12, 14)
        val sunday = LocalDate.of(2026, 12, 20)

        // Quarta 16/12/2026 -> 14/12 a 20/12
        assertEquals(monday to sunday, weekRange(wednesday))
        // Domingo 20/12/2026 -> 14/12 a 20/12
        assertEquals(monday to sunday, weekRange(sunday))
        // Segunda 14/12/2026 -> 14/12 a 20/12
        assertEquals(monday to sunday, weekRange(monday))

        // Virada de mês e ano
        val dec28 = LocalDate.of(2026, 12, 28)
        val jan03 = LocalDate.of(2027, 1, 3)
        assertEquals(dec28 to jan03, weekRange(LocalDate.of(2026, 12, 30)))
        assertEquals(dec28 to jan03, weekRange(jan03))

        // Mesmo intervalo no texto, na faixa padrão (7 dias) e na lista da semana
        assertEquals("Semana de 14 a 20 de dez", formatWeekRangeLabel(wednesday))
        assertEquals("Semana de 14 a 20 de dez", formatWeekRangeLabel(sunday))

        val defaultStrip = buildAgendaDayStrip(
            selectedDate = wednesday,
            today = wednesday,
            appointments = emptyList(),
            zone = zone,
        )
        assertEquals(7, defaultStrip.size)
        assertEquals(monday, defaultStrip.first().date)
        assertEquals(sunday, defaultStrip.last().date)

        val entries = listOf(
            appointment("prev-sun", date = LocalDate.of(2026, 12, 13), start = LocalTime.of(10, 0)),
            appointment("mon", date = monday, start = LocalTime.of(10, 0)),
            appointment("wed", date = wednesday, start = LocalTime.of(10, 0)),
            appointment("sun", date = sunday, start = LocalTime.of(10, 0)),
            appointment("next-mon", date = LocalDate.of(2026, 12, 21), start = LocalTime.of(10, 0)),
        )
        val weekItems = filterAgendaAppointments(
            appointments = entries,
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.WEEK,
            zone = zone,
            nowEpochMs = epochMs(wednesday, LocalTime.of(8, 0)),
        )
        assertEquals(listOf("mon", "wed", "sun"), weekItems.map { it.id })

        // Paginação semanal do pager
        val page = weekPageForDate(wednesday)
        assertEquals(page, weekPageForDate(sunday))
        assertEquals(monday, weekMondayForPage(page))
        assertEquals(monday.minusWeeks(1), weekMondayForPage(page - 1))
        assertEquals(monday.plusWeeks(1), weekMondayForPage(page + 1))
    }

    @Test
    fun `freeGaps handles off-grid encaixe, time block in the middle, and cancelled appointment`() {
        val twentyMin = 20 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))

        // Encaixe fora da grade (09:30–09:50 com serviço de 20 min): livre real é 09:00–09:30 e 09:50–12:00.
        val encaixe = appointment("enc", start = LocalTime.of(9, 30), durationMinutes = 20, serviceId = beard.id)
        assertEquals(
            listOf(
                FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(9, 30)),
                FreeSlotRange(LocalTime.of(9, 50), LocalTime.of(12, 0)),
            ),
            freeGaps(wednesday, rafael.id, zone, nowMs, wh, emptyList(), listOf(encaixe), twentyMin),
        )

        // Folga no meio do expediente divide o livre real; folga de dia inteiro zera os livres.
        val fullDayHours = listOf(hours("wh-day", startHour = 9, endHour = 18))
        val lunchBlock = TimeBlockEntity(
            id = "blk-lunch",
            professionalId = rafael.id,
            startsAtEpochMs = epochMs(wednesday, LocalTime.of(12, 0)),
            endsAtEpochMs = epochMs(wednesday, LocalTime.of(13, 30)),
            reason = "Folga",
        )
        assertEquals(
            listOf(
                FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(12, 0)),
                FreeSlotRange(LocalTime.of(13, 30), LocalTime.of(18, 0)),
            ),
            freeGaps(wednesday, rafael.id, zone, nowMs, fullDayHours, listOf(lunchBlock), emptyList(), twentyMin),
        )
        val fullDayOff = TimeBlockEntity(
            id = "blk-all",
            professionalId = rafael.id,
            startsAtEpochMs = wednesday.atStartOfDay(zone).toInstant().toEpochMilli(),
            endsAtEpochMs = wednesday.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
            reason = "Folga o dia inteiro",
        )
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowMs, fullDayHours, listOf(fullDayOff), emptyList(), twentyMin).isEmpty())

        // Agendamento cancelado não ocupa o horário.
        val cancelled = appointment("canc", start = LocalTime.of(9, 30), durationMinutes = 30, status = "CANCELLED")
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(12, 0))),
            freeGaps(wednesday, rafael.id, zone, nowMs, wh, emptyList(), listOf(cancelled), twentyMin),
        )
    }

    @Test
    fun `freeGaps cuts today at now, discards gaps shorter than shortest service, and isolates professionals`() {
        val twentyMin = 20 * 60_000L
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))
        val bookedAt1030 = appointment("a-1030", start = LocalTime.of(10, 30), durationMinutes = 30)

        // Minuto cheio já começou: alinha o corte para o próximo minuto inteiro (09:40:00 -> 09:41), como FreeSlots.kt.
        assertEquals(
            listOf(
                FreeSlotRange(LocalTime.of(9, 41), LocalTime.of(10, 30)),
                FreeSlotRange(LocalTime.of(11, 0), LocalTime.of(12, 0)),
            ),
            freeGaps(wednesday, rafael.id, zone, epochMs(wednesday, LocalTime.of(9, 40)), wh, emptyList(), listOf(bookedAt1030), twentyMin),
        )
        // Com segundos > 0, arredonda o corte para o próximo minuto inteiro (09:40:30 -> 09:41).
        assertEquals(
            listOf(
                FreeSlotRange(LocalTime.of(9, 41), LocalTime.of(10, 30)),
                FreeSlotRange(LocalTime.of(11, 0), LocalTime.of(12, 0)),
            ),
            freeGaps(wednesday, rafael.id, zone, epochMs(wednesday, LocalTime.of(9, 40)) + 30_000L, wh, emptyList(), listOf(bookedAt1030), twentyMin),
        )
        // Quando sobram menos de 20 min antes do próximo agendamento (10:15..10:30 = 15 min), esse buraco some.
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(11, 0), LocalTime.of(12, 0))),
            freeGaps(wednesday, rafael.id, zone, epochMs(wednesday, LocalTime.of(10, 15)), wh, emptyList(), listOf(bookedAt1030), twentyMin),
        )
        // Dia passado não gera buracos livres.
        assertTrue(
            freeGaps(
                wednesday.minusDays(1),
                rafael.id,
                zone,
                epochMs(wednesday, LocalTime.of(8, 0)),
                listOf(hours("wh-tue", dayOfWeek = wednesday.minusDays(1).dayOfWeek.value, startHour = 9, endHour = 12)),
                emptyList(),
                emptyList(),
                twentyMin,
            ).isEmpty(),
        )

        // Buraco menor que o serviço mais curto (15 min entre 09:30 e 09:45) some; exatamente 20 min (09:30..09:50) fica.
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val firstBooking = appointment("a1", start = LocalTime.of(9, 0), durationMinutes = 30)
        val tooCloseBooking = appointment("a2", start = LocalTime.of(9, 45), durationMinutes = 30)
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(10, 15), LocalTime.of(12, 0))),
            freeGaps(wednesday, rafael.id, zone, nowMs, wh, emptyList(), listOf(firstBooking, tooCloseBooking), twentyMin),
        )
        val exactFitBooking = appointment("a3", start = LocalTime.of(9, 50), durationMinutes = 30)
        assertEquals(
            listOf(
                FreeSlotRange(LocalTime.of(9, 30), LocalTime.of(9, 50)),
                FreeSlotRange(LocalTime.of(10, 20), LocalTime.of(12, 0)),
            ),
            freeGaps(wednesday, rafael.id, zone, nowMs, wh, emptyList(), listOf(firstBooking, exactFitBooking), twentyMin),
        )

        // Outro profissional não interfere em expediente, folgas nem agendamentos.
        val brunoHours = hours("wh-bruno", startHour = 14, endHour = 18, professionalId = bruno.id)
        val brunoBlock = TimeBlockEntity(
            id = "blk-bruno",
            professionalId = bruno.id,
            startsAtEpochMs = epochMs(wednesday, LocalTime.of(9, 0)),
            endsAtEpochMs = epochMs(wednesday, LocalTime.of(12, 0)),
            reason = "Folga Bruno",
        )
        val brunoBooking = appointment("a-bruno", start = LocalTime.of(9, 30), durationMinutes = 60, professionalId = bruno.id)
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(12, 0))),
            freeGaps(wednesday, rafael.id, zone, nowMs, wh + brunoHours, listOf(brunoBlock), listOf(brunoBooking), twentyMin),
        )

        // Guardas, dois turnos fora de ordem e virada da meia-noite.
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowMs, emptyList(), emptyList(), emptyList(), twentyMin).isEmpty())
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowMs, wh, emptyList(), emptyList(), 0L).isEmpty())
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowMs, wh, emptyList(), emptyList(), -twentyMin).isEmpty())
        val twoShifts = listOf(
            hours("pm", startHour = 14, endHour = 16),
            hours("am", startHour = 9, endHour = 11),
        )
        assertEquals(
            listOf(
                FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(11, 0)),
                FreeSlotRange(LocalTime.of(14, 0), LocalTime.of(16, 0)),
            ),
            freeGaps(wednesday, rafael.id, zone, nowMs, twoShifts, emptyList(), emptyList(), twentyMin),
        )
        val lateShift = listOf(hours("late", startHour = 23, endHour = 24))
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(23, 0), LocalTime.MIDNIGHT)),
            freeGaps(wednesday, rafael.id, zone, nowMs, lateShift, emptyList(), emptyList(), twentyMin),
        )
    }

    @Test
    fun `day timeline picks first grid slot inside gap or falls back to gap start when none fits`() {
        val twentyMin = 20 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))
        // Encaixe 09:30–09:50 e agendamento 10:15–10:45:
        // - Buraco 09:00–09:30: grade de 20 min tem 09:00 -> bookingTime = 09:00
        // - Buraco 09:50–10:15 (25 min): a grade de 20 min (09:40 e 10:00) cruza os limites; abre no fim do encaixe -> bookingTime = 09:50
        // - Buraco 10:45–12:00: abre no fim do agendamento -> bookingTime = 10:45
        val encaixe = appointment("a-enc", start = LocalTime.of(9, 30), durationMinutes = 20, serviceId = beard.id)
        val nextBooking = appointment("a-1015", start = LocalTime.of(10, 15), durationMinutes = 30, serviceId = cut.id)
        val allAppointments = listOf(encaixe, nextBooking)
        val dayItems = filterAgendaAppointments(
            appointments = allAppointments,
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(beard, cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        )

        val timeline = buildDayTimeline(
            dayAppointments = dayItems,
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(twentyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = allAppointments,
        )
        val freeRows = timeline.filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 0), LocalTime.of(9, 30), rafael.id, LocalTime.of(9, 0)),
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 50), LocalTime.of(10, 15), rafael.id, LocalTime.of(9, 50)),
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(10, 45), LocalTime.of(12, 0), rafael.id, LocalTime.of(10, 45)),
            ),
            freeRows,
        )
    }

    @Test
    fun `freeGaps merges contiguous working hour windows into one gap and preserves seam-crossing gaps`() {
        val thirtyMin = 30 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val contiguous = listOf(
            hours("pm", startHour = 12, endHour = 18),
            hours("am", startHour = 9, endHour = 12),
        )

        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(9, 0), LocalTime.of(18, 0))),
            freeGaps(wednesday, rafael.id, zone, nowMs, contiguous, emptyList(), emptyList(), thirtyMin),
        )

        val beforeSeam = appointment("a-am", start = LocalTime.of(9, 0), durationMinutes = 160)
        val afterSeam = appointment("a-pm", start = LocalTime.of(12, 20), durationMinutes = 340)
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(11, 40), LocalTime.of(12, 20))),
            freeGaps(wednesday, rafael.id, zone, nowMs, contiguous, emptyList(), listOf(beforeSeam, afterSeam), thirtyMin),
        )
    }

    @Test
    fun `buildDayTimeline omits off-grid gaps when permitirEncaixe is false and keeps them when true`() {
        val thirtyMin = 30 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val wh = listOf(hours("wh", startHour = 9, endHour = 13))
        // Buraco 09:47..10:18: 30 min só cabe às 09:47 ou 09:48; o horário oferecido, 09:50, já não cabe.
        val blocks = listOf(
            TimeBlockEntity(
                id = "b1",
                professionalId = rafael.id,
                startsAtEpochMs = epochMs(wednesday, LocalTime.of(9, 15)),
                endsAtEpochMs = epochMs(wednesday, LocalTime.of(9, 47)),
                reason = "Pausa 1",
            ),
            TimeBlockEntity(
                id = "b2",
                professionalId = rafael.id,
                startsAtEpochMs = epochMs(wednesday, LocalTime.of(10, 18)),
                endsAtEpochMs = epochMs(wednesday, LocalTime.of(12, 0)),
                reason = "Pausa 2",
            ),
        )

        val withEncaixeOff = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = blocks,
            allAppointments = emptyList(),
            permitirEncaixe = false,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(12, 0), LocalTime.of(13, 0), rafael.id, LocalTime.of(12, 0)),
            ),
            withEncaixeOff,
        )

        val withEncaixeOn = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = blocks,
            allAppointments = emptyList(),
            permitirEncaixe = true,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 47), LocalTime.of(10, 18), rafael.id, LocalTime.of(9, 47)),
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(12, 0), LocalTime.of(13, 0), rafael.id, LocalTime.of(12, 0)),
            ),
            withEncaixeOn,
        )
    }

    @Test
    fun `filterClients does not match phone digits when query contains letters`() {
        val joao2 = ClientEntity("cli-joao2", "João 2", "")
        val maria = ClientEntity("cli-maria", "Maria", "(34) 99200-0000")
        val carlos9 = ClientEntity("cli-carlos9", "Carlos 9", "")
        val pedro = ClientEntity("cli-pedro", "Pedro", "(34) 98888-1111")
        val clients = listOf(joao2, maria, carlos9, pedro)

        assertEquals(listOf(joao2), filterClients(clients, "João 2"))
        assertEquals(listOf(carlos9), filterClients(clients, "Carlos 9"))
        assertEquals(listOf(maria), filterClients(clients, "99200"))
        assertEquals(listOf(maria), filterClients(clients, "(34) 99200-0000"))
    }

    @Test
    fun `formatPriceBrl formats thousands with dot in pt-BR and omits zero cents`() {
        assertEquals("R$ 0", formatPriceBrl(0L))
        assertEquals("R$ 35", formatPriceBrl(3_500L))
        assertEquals("R$ 35,50", formatPriceBrl(3_550L))
        assertEquals("R$ 0,05", formatPriceBrl(5L))
        assertEquals("R$ 999", formatPriceBrl(99_900L))
        assertEquals("R$ 1.000", formatPriceBrl(100_000L))
        assertEquals("R$ 1.250", formatPriceBrl(125_000L))
        assertEquals("R$ 1.250,75", formatPriceBrl(125_075L))
        assertEquals("R$ 1.000.000", formatPriceBrl(100_000_000L))
        assertEquals("-R$ 1.250", formatPriceBrl(-125_000L))
        assertEquals("-R$ 1.250,50", formatPriceBrl(-125_050L))
        assertEquals(
            "Hoje, 16 de dez · 11:00 às 11:45 · R$ 1.250",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.of(11, 0), 45, 125_000L, zone),
        )
    }

    @Test
    fun `filterClients matches phones with or without Brazilian DDI 55 in both directions`() {
        val comDdi = ClientEntity("cli-ddi", "André DDI", "+5534998112020")
        val fixo = ClientEntity("cli-fixo", "Carlos Fixo", "(34) 3212-4567")
        val ddd55 = ClientEntity("cli-rs", "Lucas RS", "(55) 99123-4567")
        val clients = listOf(joao, marcos, comDdi, fixo, ddd55)

        // Salvo sem DDI "(34) 99123-4567" achado por "+55 34 99123-4567" e "+5534991234567"
        assertEquals(listOf(joao), filterClients(clients, "+55 34 99123-4567"))
        assertEquals(listOf(joao), filterClients(clients, "+5534991234567"))
        assertEquals(listOf(joao), filterClients(clients, "5534991234567"))
        assertEquals(listOf(fixo), filterClients(clients, "+55 34 3212-4567"))
        assertEquals(listOf(ddd55), filterClients(clients, "+55 55 99123-4567"))

        // Continua achando o inverso (salvo com +55 achado sem DDI)
        assertEquals(listOf(comDdi), filterClients(clients, "(34) 99811-2020"))
        assertEquals(listOf(comDdi), filterClients(clients, "34998112020"))
        assertEquals(listOf(comDdi), filterClients(clients, "+55 34 99811-2020"))
    }

    @Test
    fun `filterClients preserves explicit plus prefix for partial +55 and foreign phone queries`() {
        val maria = ClientEntity("cli-maria", "Maria", "(34) 99123-4567")
        val rafaelClient = ClientEntity("cli-rafael", "Rafael", "(11) 91202-5500")
        val john = ClientEntity("cli-john", "John", "+1 202 555 0143")

        assertEquals(listOf(maria), filterClients(listOf(maria, rafaelClient, john), "+55 34 991"))
        assertEquals(listOf(maria), filterClients(listOf(maria, rafaelClient, john), "+55 034 991"))
        assertTrue(filterClients(listOf(maria, rafaelClient), "+1 202").isEmpty())
        assertEquals(listOf(john), filterClients(listOf(maria, rafaelClient, john), "+1 202"))
    }

    @Test
    fun `formatRescheduleSuccessMessage warns only when a pending reminder was cancelled`() {
        assertEquals(
            "Agendamento atualizado.",
            formatRescheduleSuccessMessage(cancelledPendingReminder = false),
        )
        assertEquals(
            "Agendamento atualizado. O lembrete que estava marcado foi cancelado; crie outro se quiser.",
            formatRescheduleSuccessMessage(cancelledPendingReminder = true),
        )
    }

    @Test
    fun `initialBookingDate clamps past dates to today and preserves today or future dates`() {
        assertEquals(wednesday, initialBookingDate(null, wednesday))
        assertEquals(wednesday, initialBookingDate("", wednesday))
        assertEquals(wednesday, initialBookingDate("invalida", wednesday))
        assertEquals(wednesday, initialBookingDate(wednesday.minusDays(1).toString(), wednesday))
        assertEquals(wednesday, initialBookingDate(wednesday.minusYears(1).toString(), wednesday))
        assertEquals(wednesday, initialBookingDate(wednesday.toString(), wednesday))
        val tomorrow = wednesday.plusDays(1)
        assertEquals(tomorrow, initialBookingDate(tomorrow.toString(), wednesday))
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun `minDateSelectableDates blocks past dates and past years while null allows history`() {
        val yesterdayMs = wednesday.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val todayMs = wednesday.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val tomorrowMs = wednesday.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        val restricted = minDateSelectableDates(wednesday)
        assertFalse(restricted.isSelectableDate(yesterdayMs))
        assertTrue(restricted.isSelectableDate(todayMs))
        assertTrue(restricted.isSelectableDate(tomorrowMs))
        assertFalse(restricted.isSelectableYear(wednesday.year - 1))
        assertTrue(restricted.isSelectableYear(wednesday.year))
        assertTrue(restricted.isSelectableYear(wednesday.year + 1))

        val unrestricted = minDateSelectableDates(null)
        assertTrue(unrestricted.isSelectableDate(yesterdayMs))
        assertTrue(unrestricted.isSelectableDate(todayMs))
        assertTrue(unrestricted.isSelectableYear(wednesday.year - 1))
    }

    @Test
    fun `buildDayTimeline omits free slots when day includes appointments of another paused professional`() {
        val thursday = wednesday.plusDays(1)
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val thirtyMin = 30 * 60_000L
        val wh = listOf(
            hours("wh-wed", dayOfWeek = wednesday.dayOfWeek.value, startHour = 9, endHour = 12, professionalId = rafael.id),
            hours("wh-thu", dayOfWeek = thursday.dayOfWeek.value, startHour = 9, endHour = 12, professionalId = rafael.id),
        )
        val rafaelWed = appointment("r-wed", date = wednesday, start = LocalTime.of(9, 0), professionalId = rafael.id)
        val pausedWed = appointment("p-wed", date = wednesday, start = LocalTime.of(10, 0), clientId = marcos.id, professionalId = inactiveBarber.id)
        val allAppointments = listOf(rafaelWed, pausedWed)

        val onlyOneActive = listOf(rafael)
        val filterId = resolveEffectiveProfessionalFilter(onlyOneActive, "")
        val focusedId = resolveFocusedProfessionalId(onlyOneActive, "")
        assertNull(filterId)
        assertEquals(rafael.id, focusedId)

        // Na quarta há horário do barbeiro pausado: a lista mostra ambos, sem intercalar "Livre até" do ativo.
        val wedItems = filterAgendaAppointments(
            appointments = allAppointments,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, inactiveBarber),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
            professionalFilterId = filterId,
        )
        assertEquals(listOf("r-wed", "p-wed"), wedItems.map { it.id })
        val wedTimeline = buildDayTimeline(
            dayAppointments = wedItems,
            date = wednesday,
            focusedProfessionalId = focusedId,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = allAppointments,
        )
        assertEquals(2, wedTimeline.size)
        assertTrue("Não pode intercalar FreeSlot com agendamento de outro profissional", wedTimeline.all { it is AgendaTimelineRow.Booked })

        // Na quinta o pausado não tem horários: as faixas livres do único ativo continuam aparecendo normalmente.
        val thuItems = filterAgendaAppointments(
            appointments = allAppointments,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, inactiveBarber),
            services = listOf(cut),
            selectedDate = thursday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
            professionalFilterId = filterId,
        )
        assertTrue(thuItems.isEmpty())
        val thuTimeline = buildDayTimeline(
            dayAppointments = thuItems,
            date = thursday,
            focusedProfessionalId = focusedId,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = allAppointments,
        )
        assertEquals(
            listOf(AgendaTimelineRow.FreeSlot(thursday, LocalTime.of(9, 0), LocalTime.of(12, 0), rafael.id)),
            thuTimeline,
        )

        // Com 2 ativos e filtro explícito no Rafael, horários do Bruno em allAppointments não escondem os livres do Rafael.
        val twoActiveAppointments = listOf(
            rafaelWed,
            appointment("b-wed", date = wednesday, start = LocalTime.of(10, 0), clientId = marcos.id, professionalId = bruno.id),
        )
        val filteredRafaelItems = filterAgendaAppointments(
            appointments = twoActiveAppointments,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, bruno),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
            professionalFilterId = rafael.id,
        )
        val filteredRafaelTimeline = buildDayTimeline(
            dayAppointments = filteredRafaelItems,
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = twoActiveAppointments,
        )
        assertEquals(
            listOf(AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 30), LocalTime.of(12, 0), rafael.id)),
            filteredRafaelTimeline.filterIsInstance<AgendaTimelineRow.FreeSlot>(),
        )
    }

    @Test
    fun `clientInitials skips emojis and punctuation by code point and falls back to C`() {
        assertEquals("J", clientInitials("💈 João"))
        assertEquals("JS", clientInitials("João 💈 Silva"))
        assertEquals("C", clientInitials("💈"))
        assertEquals("J", clientInitials("💈João"))
        assertEquals("JS", clientInitials("💈João 🔥Silva"))
        assertEquals("AM", clientInitials("✂️ Ana Maria"))
        assertEquals("C", clientInitials("💈🔥"))
        assertEquals("C", clientInitials("---"))
        assertEquals("51", clientInitials("+55 11"))
        assertEquals("𐐏S", clientInitials("𐐷 Silva"))
    }

    @Test
    fun `RemarcarSheet dismiss guard blocks closing while busy and allows when idle`() {
        var dismissCount = 0
        assertFalse(canDismissRemarcarSheet(busy = true))
        assertFalse(dispatchRemarcarSheetDismiss(busy = true) { dismissCount += 1 })
        assertEquals(0, dismissCount)

        assertTrue(canDismissRemarcarSheet(busy = false))
        assertTrue(dispatchRemarcarSheetDismiss(busy = false) { dismissCount += 1 })
        assertEquals(1, dismissCount)
    }

    @Test
    fun `booking day strip never injects a past date and falls back selection to today`() {
        val yesterday = wednesday.minusDays(1)
        val strip = buildBookingDayStrip(selectedDate = yesterday, today = wednesday, daysCount = 5)
        assertEquals(5, strip.size)
        assertEquals(wednesday, strip.first().date)
        assertTrue(strip.none { it.date.isBefore(wednesday) })
        assertEquals("Hoje", strip.first().label)
        assertTrue(strip.first().isSelected)
        assertEquals(1, strip.count { it.isSelected })
    }

    @Test
    fun `filterAgendaAppointments uses snapshotted appointment price and falls back to service price when zero`() {
        val repricedCut = cut.copy(priceCents = 5_000L)
        val entries = listOf(
            appointment("snapshotted", start = LocalTime.of(9, 0), serviceId = cut.id).copy(priceCents = 3_500L),
            appointment("zero-fallback", start = LocalTime.of(10, 0), serviceId = cut.id).copy(priceCents = 0L),
            appointment("removed-priced", start = LocalTime.of(11, 0), serviceId = "missing").copy(priceCents = 4_000L),
            appointment("removed-zero", start = LocalTime.of(12, 0), serviceId = "missing").copy(priceCents = 0L),
        )

        val items = filterAgendaAppointments(
            appointments = entries,
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(repricedCut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = epochMs(wednesday, LocalTime.of(8, 0)),
        ).associateBy { it.id }

        assertEquals(3_500L, items["snapshotted"]?.priceCents)
        assertEquals(5_000L, items["zero-fallback"]?.priceCents)
        assertEquals(4_000L, items["removed-priced"]?.priceCents)
        assertNull(items["removed-zero"]?.priceCents)
    }

    @Test
    fun `buildDayTimeline keeps free slots of sole active barber when paused professional only has cancelled appointments`() {
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val thirtyMin = 30 * 60_000L
        val wh = listOf(hours("wh-wed", dayOfWeek = wednesday.dayOfWeek.value, startHour = 9, endHour = 12, professionalId = rafael.id))
        val onlyOneActive = listOf(rafael)
        val filterId = resolveEffectiveProfessionalFilter(onlyOneActive, "")
        val focusedId = resolveFocusedProfessionalId(onlyOneActive, "")
        assertNull(filterId)
        assertEquals(rafael.id, focusedId)

        // 1) Barbeiro desativado só tem horário CANCELADO no dia + ativo tem horário às 09:00: faixas livres do ativo continuam visíveis.
        val rafaelWed = appointment("r-wed", date = wednesday, start = LocalTime.of(9, 0), professionalId = rafael.id)
        val pausedCancelled = appointment(
            id = "p-canc",
            date = wednesday,
            start = LocalTime.of(10, 0),
            clientId = marcos.id,
            professionalId = inactiveBarber.id,
            status = "CANCELLED",
        )
        val withOnlyPausedCancelled = listOf(rafaelWed, pausedCancelled)
        val dayItems = filterAgendaAppointments(
            appointments = withOnlyPausedCancelled,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, inactiveBarber),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
            professionalFilterId = filterId,
        )
        assertEquals(listOf("r-wed", "p-canc"), dayItems.map { it.id })
        assertTrue(dayItems[1].isCancelled)

        val timeline = buildDayTimeline(
            dayAppointments = dayItems,
            date = wednesday,
            focusedProfessionalId = focusedId,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = withOnlyPausedCancelled,
        )
        assertEquals(
            listOf(AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 30), LocalTime.of(12, 0), rafael.id)),
            timeline.filterIsInstance<AgendaTimelineRow.FreeSlot>(),
        )
        assertEquals(
            listOf("r-wed", "p-canc"),
            timeline.filterIsInstance<AgendaTimelineRow.Booked>().map { it.item.id },
        )

        // 2) Mesmo quando o único registro do dia é o cancelado do desativado (e mesmo sem professionalId no item), o dia inteiro livre aparece.
        val onlyCancelledItems = dayItems.filter { it.id == "p-canc" }.map { it.copy(professionalId = "") }
        val fullDayFreeTimeline = buildDayTimeline(
            dayAppointments = onlyCancelledItems,
            date = wednesday,
            focusedProfessionalId = focusedId,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = listOf(pausedCancelled),
        )
        assertEquals(
            listOf(AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 0), LocalTime.of(12, 0), rafael.id)),
            fullDayFreeTimeline.filterIsInstance<AgendaTimelineRow.FreeSlot>(),
        )

        // 3) Se o desativado também tiver um horário CONFIRMADO no mesmo dia, as faixas livres continuam ocultas.
        val pausedConfirmed = appointment(
            id = "p-conf",
            date = wednesday,
            start = LocalTime.of(11, 0),
            clientId = marcos.id,
            professionalId = inactiveBarber.id,
            status = STATUS_CONFIRMED,
        )
        val withPausedConfirmed = listOf(rafaelWed, pausedCancelled, pausedConfirmed)
        val mixedItems = filterAgendaAppointments(
            appointments = withPausedConfirmed,
            clients = listOf(joao, marcos),
            professionals = listOf(rafael, inactiveBarber),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
            professionalFilterId = filterId,
        )
        val mixedTimeline = buildDayTimeline(
            dayAppointments = mixedItems,
            date = wednesday,
            focusedProfessionalId = focusedId,
            activeServiceDurationsMs = listOf(thirtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = emptyList(),
            allAppointments = withPausedConfirmed,
        )
        assertTrue(mixedTimeline.filterIsInstance<AgendaTimelineRow.FreeSlot>().isEmpty())
    }

    @Test
    fun `activeServiceDurationsMs returns distinct sorted active durations ignoring inactive services`() {
        val beard30 = ServiceEntity("svc-b30", "Barba", 30, 2_500L, active = true)
        val cut40 = ServiceEntity("svc-c40", "Corte", 40, 4_000L, active = true)
        val extra30 = ServiceEntity("svc-e30", "Pezinho", 30, 1_500L, active = true)
        val inactive25 = ServiceEntity("svc-in25", "Antigo", 25, 2_000L, active = false)

        assertEquals(
            listOf(30 * 60_000L, 40 * 60_000L),
            activeServiceDurationsMs(listOf(cut40, beard30, extra30, inactive25)),
        )
        assertTrue(activeServiceDurationsMs(listOf(inactive25)).isEmpty())
        assertTrue(activeServiceDurationsMs(emptyList()).isEmpty())
    }

    @Test
    fun `buildDayTimeline with encaixe off tests every active service and not only the shortest`() {
        // Hoje às 09:31, sem ocupação antes: 09:40 só existe na grade do serviço de 40 min (o de 30 tem 10:00).
        fun freeRows(busyFrom: LocalTime, vararg minutes: Long) = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = minutes.map { it * 60_000L },
            nowEpochMs = epochMs(wednesday, LocalTime.of(9, 31)),
            zone = zone,
            workingHours = listOf(hours("wh", startHour = 9, endHour = 12)),
            blocks = listOf(TimeBlockEntity("b", rafael.id, epochMs(wednesday, busyFrom), epochMs(wednesday, LocalTime.of(12, 0)), "Ocupado")),
            allAppointments = emptyList(),
            permitirEncaixe = false,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        fun row(until: LocalTime) = listOf(AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 32), until, rafael.id, LocalTime.of(9, 40)))

        assertTrue(freeRows(LocalTime.of(10, 20), 30).isEmpty())
        assertEquals(row(LocalTime.of(10, 20)), freeRows(LocalTime.of(10, 20), 30, 40))
        // Os dois cabem: vale o mais cedo entre os serviços, não o do mais curto.
        assertEquals(row(LocalTime.of(10, 45)), freeRows(LocalTime.of(10, 45), 30, 40))
    }

    @Test
    fun `buildDayTimeline with encaixe off shows gap fitting any active service grid and picks earliest grid bookingTime`() {
        val thirtyMin = 30 * 60_000L
        val fortyMin = 40 * 60_000L
        val fortyFiveMin = 45 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))

        // Barba 30 min e Corte 40 min; ocupado 09:00..09:40 e 10:20..12:00.
        // 09:40..10:20 abre no fim de uma ocupação: serve para os dois.
        val busyBlocks = listOf(
            TimeBlockEntity("b-am", rafael.id, epochMs(wednesday, LocalTime.of(9, 0)), epochMs(wednesday, LocalTime.of(9, 40)), "Ocupado 1"),
            TimeBlockEntity("b-pm", rafael.id, epochMs(wednesday, LocalTime.of(10, 20)), epochMs(wednesday, LocalTime.of(12, 0)), "Ocupado 2"),
        )
        val encaixeOffWithCut40 = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin, fortyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = busyBlocks,
            allAppointments = emptyList(),
            permitirEncaixe = false,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 40), LocalTime.of(10, 20), rafael.id, LocalTime.of(9, 40)),
            ),
            encaixeOffWithCut40,
        )

        // Sem o serviço de 40 min ativo (só 30 min e 45 min), o de 30 ainda começa às 09:40, fora da grade dele (09:30, 10:00).
        val encaixeOffWithoutCut40 = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin, fortyFiveMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = busyBlocks,
            allAppointments = emptyList(),
            permitirEncaixe = false,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(encaixeOffWithCut40, encaixeOffWithoutCut40)

        // No intervalo 09:35..10:30, o primeiro horário é o fim da ocupação (09:35), antes das grades de 30 (10:00) e de 40 (09:40).
        val overlappingGridBlocks = listOf(
            TimeBlockEntity("g-1", rafael.id, epochMs(wednesday, LocalTime.of(9, 0)), epochMs(wednesday, LocalTime.of(9, 35)), "Ocupado 1"),
            TimeBlockEntity("g-2", rafael.id, epochMs(wednesday, LocalTime.of(10, 30)), epochMs(wednesday, LocalTime.of(12, 0)), "Ocupado 2"),
        )
        val encaixeOffEarliest = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin, fortyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = overlappingGridBlocks,
            allAppointments = emptyList(),
            permitirEncaixe = false,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 35), LocalTime.of(10, 30), rafael.id, LocalTime.of(9, 35)),
            ),
            encaixeOffEarliest,
        )

        val encaixeOnUnchanged = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(thirtyMin, fortyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = wh,
            blocks = overlappingGridBlocks,
            allAppointments = emptyList(),
            permitirEncaixe = true,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 35), LocalTime.of(10, 30), rafael.id, LocalTime.of(9, 35)),
            ),
            encaixeOnUnchanged,
        )

        // No intervalo 09:47..10:18, nem a grade nem o fim arredondado (09:50) cabem: some sem encaixe e fica com encaixe.
        val noGridBlocks = listOf(
            TimeBlockEntity("n-1", rafael.id, epochMs(wednesday, LocalTime.of(9, 0)), epochMs(wednesday, LocalTime.of(9, 47)), "Ocupado 1"),
            TimeBlockEntity("n-2", rafael.id, epochMs(wednesday, LocalTime.of(10, 18)), epochMs(wednesday, LocalTime.of(12, 0)), "Ocupado 2"),
        )
        assertTrue(
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(thirtyMin, fortyMin),
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = wh,
                blocks = noGridBlocks,
                allAppointments = emptyList(),
                permitirEncaixe = false,
            ).filterIsInstance<AgendaTimelineRow.FreeSlot>().isEmpty(),
        )
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 47), LocalTime.of(10, 18), rafael.id, LocalTime.of(9, 47)),
            ),
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(thirtyMin, fortyMin),
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = wh,
                blocks = noGridBlocks,
                allAppointments = emptyList(),
                permitirEncaixe = true,
            ).filterIsInstance<AgendaTimelineRow.FreeSlot>(),
        )
    }

    @Test
    fun `buildDayTimeline aligns cutoffMs to next full minute when nowEpochMs hits exact minute`() {
        val thirtyMin = 30 * 60_000L
        val wh = listOf(hours("wh", startHour = 9, endHour = 12))
        val exact0900 = epochMs(wednesday, LocalTime.of(9, 0))
        val expected = listOf(
            AgendaTimelineRow.FreeSlot(wednesday, LocalTime.of(9, 1), LocalTime.of(12, 0), rafael.id, LocalTime.of(9, 30)),
        )
        assertEquals(
            expected,
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(thirtyMin),
                nowEpochMs = exact0900,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                allAppointments = emptyList(),
                permitirEncaixe = true,
            ).filterIsInstance<AgendaTimelineRow.FreeSlot>(),
        )
        assertEquals(
            expected,
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(thirtyMin),
                nowEpochMs = exact0900,
                zone = zone,
                workingHours = wh,
                blocks = emptyList(),
                allAppointments = emptyList(),
                permitirEncaixe = false,
            ).filterIsInstance<AgendaTimelineRow.FreeSlot>(),
        )

        // Às 09:30:00.000 em expediente 09:00..10:00 (30 min), sobram 29 min (09:31..10:00): nenhum slot deve aparecer.
        val whShort = listOf(hours("wh-short", startHour = 9, endHour = 10))
        val exact0930 = epochMs(wednesday, LocalTime.of(9, 30))
        assertTrue(
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(thirtyMin),
                nowEpochMs = exact0930,
                zone = zone,
                workingHours = whShort,
                blocks = emptyList(),
                allAppointments = emptyList(),
                permitirEncaixe = true,
            ).filterIsInstance<AgendaTimelineRow.FreeSlot>().isEmpty(),
        )
    }

    @Test
    fun `freeGaps marks interval ending at next day midnight as 24_00 and keeps same-day midnight as 00_00`() {
        val twentyMin = 20 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(22, 0))
        val lateShift = listOf(hours("late", startHour = 23, endHour = 24))
        val gaps = freeGaps(wednesday, rafael.id, zone, nowMs, lateShift, emptyList(), emptyList(), twentyMin)

        assertEquals(1, gaps.size)
        val gap = gaps.single()
        assertEquals(LocalTime.of(23, 0), gap.start)
        assertEquals(LocalTime.MIDNIGHT, gap.end)
        assertTrue(gap.endsAtNextDayMidnight)
        assertEquals("24:00", formatEndTimeLabel(gap.end, gap.endsAtNextDayMidnight))
        assertEquals("00:00", formatEndTimeLabel(LocalTime.MIDNIGHT, endsAtNextDayMidnight = false))
        assertTrue(isNextDayMidnight(wednesday, epochMs(wednesday.plusDays(1), LocalTime.MIDNIGHT), zone))
        assertFalse(isNextDayMidnight(wednesday, epochMs(wednesday, LocalTime.MIDNIGHT), zone))
        assertFalse(isNextDayMidnight(wednesday, epochMs(wednesday.plusDays(1), LocalTime.of(0, 30)), zone))
    }

    @Test
    fun `buildDayTimeline flags free slot ending at next day midnight as 24_00`() {
        val twentyMin = 20 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(22, 0))
        val lateShift = listOf(hours("late", startHour = 23, endHour = 24))
        val lateSlots = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(twentyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = lateShift,
            blocks = emptyList(),
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(1, lateSlots.size)
        val lateSlot = lateSlots.single()
        assertEquals(LocalTime.of(23, 0), lateSlot.time)
        assertEquals(LocalTime.MIDNIGHT, lateSlot.endTime)
        assertTrue(lateSlot.endsAtNextDayMidnight)
        assertEquals("24:00", formatEndTimeLabel(lateSlot.endTime, lateSlot.endsAtNextDayMidnight))

        val daytimeSlots = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(twentyMin),
            nowEpochMs = epochMs(wednesday, LocalTime.of(8, 0)),
            zone = zone,
            workingHours = listOf(hours("day", startHour = 9, endHour = 12)),
            blocks = emptyList(),
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()

        assertEquals(1, daytimeSlots.size)
        assertFalse(daytimeSlots.single().endsAtNextDayMidnight)
        assertEquals("12:00", formatEndTimeLabel(daytimeSlots.single().endTime, daytimeSlots.single().endsAtNextDayMidnight))
    }

    @Test
    fun `formatBookingSummaryLine formats exact end at next day midnight as 24_00`() {
        assertEquals(
            "Hoje, 16 de dez · 23:00 às 24:00 · R$ 55",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.of(23, 0), 60, 5500L, zone),
        )
        assertEquals(
            "Hoje, 16 de dez · 23:00 às 00:30 · R$ 55",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.of(23, 0), 90, 5500L, zone),
        )
        assertEquals(
            "Hoje, 16 de dez · 00:00 às 00:00 · R$ 55",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.MIDNIGHT, 0, 5500L, zone),
        )
        assertEquals(
            "Hoje, 16 de dez · 00:00 às 24:00 · R$ 55",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.MIDNIGHT, 1440, 5500L, zone),
        )
    }

    @Test
    fun `formatBookingSummaryLine computes end time in zone across DST transitions and midnight`() {
        val nyZone = ZoneId.of("America/New_York")
        val springForward = LocalDate.of(2026, 3, 8)
        assertEquals(
            "Hoje, 8 de mar · 01:30 às 03:30 · R$ 55",
            formatBookingSummaryLine(springForward, springForward, LocalTime.of(1, 30), 60, 5500L, nyZone),
        )

        val fallBack = LocalDate.of(2026, 11, 1)
        assertEquals(
            "Hoje, 1 de nov · 00:30 às 01:00 · R$ 55",
            formatBookingSummaryLine(fallBack, fallBack, LocalTime.of(0, 30), 90, 5500L, nyZone),
        )

        val lisbonZone = ZoneId.of("Europe/Lisbon")
        val lisbonSpringForward = LocalDate.of(2026, 3, 29)
        assertEquals(
            "Hoje, 29 de mar · 00:30 às 02:30 · R$ 55",
            formatBookingSummaryLine(lisbonSpringForward, lisbonSpringForward, LocalTime.of(0, 30), 60, 5500L, lisbonZone),
        )

        assertEquals(
            "Hoje, 16 de dez · 23:30 às 24:00 · R$ 55",
            formatBookingSummaryLine(wednesday, wednesday, LocalTime.of(23, 30), 30, 5500L, zone),
        )
    }

    @Test
    fun `clientInitials normalizes NFD letters and splits on Unicode spaces`() {
        assertEquals("É", clientInitials("e\u0301rico"))
        assertEquals("ÉÁ", clientInitials("e\u0301rico\u00A0a\u0301lvarez"))
        assertEquals("AS", clientInitials("Ana\u00A0Silva"))
        assertEquals("AS", clientInitials("Ana\u202FSilva"))
        assertEquals("AS", clientInitials("Ana\u2007Silva"))
        assertEquals("É", clientInitials("✂️ e\u0301rico"))
        assertEquals("C", clientInitials("\u00A0\u202F\u2007"))
        assertEquals("C", clientInitials("\u0301"))
    }

    @Test
    fun `filterAgendaAppointments clamps extreme durations without Int overflow`() {
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val extreme = appointment("a-extreme", start = LocalTime.of(9, 0), durationMinutes = Int.MAX_VALUE.toLong() + 10L)
        val zero = appointment("a-zero", start = LocalTime.of(10, 0), durationMinutes = 0L)
        val negative = appointment("a-neg", start = LocalTime.of(11, 0), durationMinutes = -30L)
        val normal = appointment("a-ok", start = LocalTime.of(12, 0), durationMinutes = 45L)

        val items = filterAgendaAppointments(
            appointments = listOf(extreme, zero, negative, normal),
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        ).associateBy { it.id }

        assertEquals(Int.MAX_VALUE, items.getValue("a-extreme").durationMinutes)
        assertEquals(1, items.getValue("a-zero").durationMinutes)
        assertEquals(1, items.getValue("a-neg").durationMinutes)
        assertEquals(45, items.getValue("a-ok").durationMinutes)
    }

    @Test
    fun `freeGaps and buildDayTimeline support continuous overnight shifts`() {
        val thursday = wednesday.plusDays(1)
        val sixtyMin = 60 * 60_000L
        val fortyFiveMin = 45 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(20, 0))

        // 23:30-24:00 + 00:00-00:30 com serviço de 60 min -> lacuna única 23:30-00:30.
        val splitHour = listOf(
            hours("wed-late", dayOfWeek = wednesday.dayOfWeek.value, startHour = 23, startMinute = 30, endHour = 24),
            hours("thu-early", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, endHour = 0, endMinute = 30),
        )
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(23, 30), LocalTime.of(0, 30), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, rafael.id, zone, nowMs, splitHour, emptyList(), emptyList(), sixtyMin),
        )
        for (permitirEncaixe in listOf(true, false)) {
            val rows = buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(sixtyMin),
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = splitHour,
                blocks = emptyList(),
                allAppointments = emptyList(),
                permitirEncaixe = permitirEncaixe,
            ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
            assertEquals(
                listOf(
                    AgendaTimelineRow.FreeSlot(
                        date = wednesday,
                        time = LocalTime.of(23, 30),
                        endTime = LocalTime.of(0, 30),
                        professionalId = rafael.id,
                        bookingTime = LocalTime.of(23, 30),
                        endsAtNextDayMidnight = false,
                    ),
                ),
                rows,
            )
            assertEquals("00:30", formatEndTimeLabel(rows.single().endTime, rows.single().endsAtNextDayMidnight))
        }

        // 22:00-24:00 + 00:00-02:00 com 22:00-23:30 ocupado (45 min) -> FreeSlot(D, 23:30, 02:00).
        val nightShift = listOf(
            hours("wed-night", dayOfWeek = wednesday.dayOfWeek.value, startHour = 22, endHour = 24),
            hours("thu-night", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, endHour = 2),
        )
        val busyNight = appointment("a-2200", date = wednesday, start = LocalTime.of(22, 0), durationMinutes = 90L)
        val dayItems = filterAgendaAppointments(
            appointments = listOf(busyNight),
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        )
        val nightTimeline = buildDayTimeline(
            dayAppointments = dayItems,
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(fortyFiveMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = nightShift,
            blocks = emptyList(),
            allAppointments = listOf(busyNight),
        )
        val nightFree = nightTimeline.filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(
                    date = wednesday,
                    time = LocalTime.of(23, 30),
                    endTime = LocalTime.of(2, 0),
                    professionalId = rafael.id,
                    bookingTime = LocalTime.of(23, 30),
                    endsAtNextDayMidnight = false,
                ),
            ),
            nightFree,
        )
        assertEquals(epochMs(wednesday, LocalTime.of(23, 30)), nightFree.single().sortEpochMs)
        assertEquals("02:00", formatEndTimeLabel(nightFree.single().endTime, nightFree.single().endsAtNextDayMidnight))

        // Lacuna após meia-noite (23:30-24:00 + 00:15-01:00) não funde.
        val gappedShift = listOf(
            hours("wed-late", dayOfWeek = wednesday.dayOfWeek.value, startHour = 23, startMinute = 30, endHour = 24),
            hours("thu-gap", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, startMinute = 15, endHour = 1),
        )
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowMs, gappedShift, emptyList(), emptyList(), sixtyMin).isEmpty())

        // Expediente de outro profissional em D+1 não estende o dia de Rafael.
        val otherProNextDay = listOf(
            hours("wed-rafael", dayOfWeek = wednesday.dayOfWeek.value, startHour = 23, startMinute = 30, endHour = 24),
            hours("thu-bruno", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, endHour = 0, endMinute = 30, professionalId = bruno.id),
        )
        assertTrue(
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(sixtyMin),
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = otherProNextDay,
                blocks = emptyList(),
                allAppointments = emptyList(),
            ).isEmpty(),
        )
    }

    @Test
    fun `overnight gaps keep D+1 booked outside timeline while blocking midnight tail and never emitting D+1 starts`() {
        val thursday = wednesday.plusDays(1)
        val fortyFiveMin = 45 * 60_000L
        val sixtyMin = 60 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(20, 0))
        val nightShift = listOf(
            hours("wed-night", dayOfWeek = wednesday.dayOfWeek.value, startHour = 22, endHour = 24),
            hours("thu-night", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, endHour = 2),
        )

        // Agendamento CONFIRMED em D+1 00:00-00:30 fica fora de Booked de D, mas fecha a lacuna em 24:00 sem cauda em D+1.
        val dPlusOneConfirmed = appointment("a-thu-0000", date = thursday, start = LocalTime.of(0, 0), durationMinutes = 30L)
        val dayItems = filterAgendaAppointments(
            appointments = listOf(dPlusOneConfirmed),
            clients = listOf(joao),
            professionals = listOf(rafael),
            services = listOf(cut),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = nowMs,
        )
        assertTrue(dayItems.isEmpty())
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(22, 0), LocalTime.MIDNIGHT, endsAtNextDayMidnight = true)),
            freeGaps(wednesday, rafael.id, zone, nowMs, nightShift, emptyList(), listOf(dPlusOneConfirmed), fortyFiveMin),
        )
        val timeline = buildDayTimeline(
            dayAppointments = dayItems,
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(fortyFiveMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = nightShift,
            blocks = emptyList(),
            allAppointments = listOf(dPlusOneConfirmed),
        )
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(
                    date = wednesday,
                    time = LocalTime.of(22, 0),
                    endTime = LocalTime.MIDNIGHT,
                    professionalId = rafael.id,
                    bookingTime = LocalTime.of(22, 0),
                    endsAtNextDayMidnight = true,
                ),
            ),
            timeline,
        )
        val slot = timeline.single() as AgendaTimelineRow.FreeSlot
        assertEquals("24:00", formatEndTimeLabel(slot.endTime, slot.endsAtNextDayMidnight))

        // CANCELLED em D+1 não bloqueia; bloqueio em D+1 00:00-00:30 fecha em 24:00 sem cauda.
        val dPlusOneCancelled = appointment("a-thu-cancel", date = thursday, start = LocalTime.of(0, 0), durationMinutes = 30L, status = "CANCELLED")
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(22, 0), LocalTime.of(2, 0), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, rafael.id, zone, nowMs, nightShift, emptyList(), listOf(dPlusOneCancelled), fortyFiveMin),
        )
        val dPlusOneHeadBlock = TimeBlockEntity(
            id = "blk-thu-0000",
            professionalId = rafael.id,
            startsAtEpochMs = epochMs(thursday, LocalTime.of(0, 0)),
            endsAtEpochMs = epochMs(thursday, LocalTime.of(0, 30)),
            reason = "Manutenção",
        )
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(22, 0), LocalTime.MIDNIGHT, endsAtNextDayMidnight = true)),
            freeGaps(wednesday, rafael.id, zone, nowMs, nightShift, listOf(dPlusOneHeadBlock), emptyList(), fortyFiveMin),
        )

        // Bloqueio em D+1 00:15-00:45 corta em 00:15 sem emitir cauda 00:45-02:00.
        val dPlusOneMidBlock = TimeBlockEntity(
            id = "blk-thu-0015",
            professionalId = rafael.id,
            startsAtEpochMs = epochMs(thursday, LocalTime.of(0, 15)),
            endsAtEpochMs = epochMs(thursday, LocalTime.of(0, 45)),
            reason = "Pausa",
        )
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(22, 0), LocalTime.of(0, 15), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, rafael.id, zone, nowMs, nightShift, listOf(dPlusOneMidBlock), emptyList(), fortyFiveMin),
        )

        // now em D+1 00:15 ou agendamento cruzando até D+1 00:30 / 00:00 não emite lacuna começando em D+1.
        val nowInNextDay = epochMs(thursday, LocalTime.of(0, 15))
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowInNextDay, nightShift, emptyList(), emptyList(), fortyFiveMin).isEmpty())
        assertTrue(
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(fortyFiveMin),
                nowEpochMs = nowInNextDay,
                zone = zone,
                workingHours = nightShift,
                blocks = emptyList(),
                allAppointments = emptyList(),
            ).isEmpty(),
        )
        val crossTo0030 = appointment("a-cross-0030", date = wednesday, start = LocalTime.of(22, 0), durationMinutes = 150L)
        assertTrue(freeGaps(wednesday, rafael.id, zone, nowMs, nightShift, emptyList(), listOf(crossTo0030), fortyFiveMin).isEmpty())
        assertTrue(
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(fortyFiveMin),
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = nightShift,
                blocks = emptyList(),
                allAppointments = listOf(crossTo0030),
            ).isEmpty(),
        )
        val endsAtMidnight = appointment("a-end-0000", date = wednesday, start = LocalTime.of(23, 0), durationMinutes = 60L)
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(22, 0), LocalTime.of(23, 0), endsAtNextDayMidnight = false)),
            freeGaps(wednesday, rafael.id, zone, nowMs, nightShift, emptyList(), listOf(endsAtMidnight), fortyFiveMin),
        )

        // Com permitirEncaixe = false e serviço de 60 min, D+1 00:00-00:30 ocupado remove a sobra de 30 min em D.
        val splitHour = listOf(
            hours("wed-late", dayOfWeek = wednesday.dayOfWeek.value, startHour = 23, startMinute = 30, endHour = 24),
            hours("thu-early", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, endHour = 0, endMinute = 30),
        )
        assertTrue(
            buildDayTimeline(
                dayAppointments = emptyList(),
                date = wednesday,
                focusedProfessionalId = rafael.id,
                activeServiceDurationsMs = listOf(sixtyMin),
                nowEpochMs = nowMs,
                zone = zone,
                workingHours = splitHour,
                blocks = emptyList(),
                allAppointments = listOf(dPlusOneConfirmed),
                permitirEncaixe = false,
            ).isEmpty(),
        )
    }

    @Test
    fun `24x7 overnight timeline never formats gap end as 00_00 and preserves 02_00 when D+1 ends early`() {
        val thursday = wednesday.plusDays(1)
        val sixtyMin = 60 * 60_000L
        val fiftyMin = 50 * 60_000L
        val nowMs = epochMs(wednesday, LocalTime.of(8, 0))
        val hours24x7 = (1..7).map { dow ->
            hours("h-$dow", dayOfWeek = dow, startHour = 0, endHour = 24)
        }

        // 24/7: D+1 termina em D+2 00:00 -> exibe "24:00" (nunca "00:00").
        val gaps24x7 = freeGaps(wednesday, rafael.id, zone, nowMs, hours24x7, emptyList(), emptyList(), sixtyMin)
        assertEquals(
            listOf(FreeSlotRange(LocalTime.of(8, 1), LocalTime.MIDNIGHT, endsAtNextDayMidnight = true)),
            gaps24x7,
        )
        assertEquals("24:00", formatEndTimeLabel(gaps24x7.single().end, gaps24x7.single().endsAtNextDayMidnight))

        val timeline24x7 = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(sixtyMin),
            nowEpochMs = nowMs,
            zone = zone,
            workingHours = hours24x7,
            blocks = emptyList(),
            allAppointments = emptyList(),
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(
                    date = wednesday,
                    time = LocalTime.of(8, 1),
                    endTime = LocalTime.MIDNIGHT,
                    professionalId = rafael.id,
                    bookingTime = LocalTime.of(8, 30),
                    endsAtNextDayMidnight = true,
                ),
            ),
            timeline24x7,
        )
        assertEquals("24:00", formatEndTimeLabel(timeline24x7.single().endTime, timeline24x7.single().endsAtNextDayMidnight))

        // 24/7 com D 00:00-23:20 ocupado e permitirEncaixe = false (50 min):
        // grade 23:20 cruza meia-noite até 00:10 e ainda aparece com rótulo "24:00".
        val dayAlmostFull = appointment("a-almost-full", date = wednesday, start = LocalTime.of(0, 0), durationMinutes = 1400L)
        val late24x7 = buildDayTimeline(
            dayAppointments = emptyList(),
            date = wednesday,
            focusedProfessionalId = rafael.id,
            activeServiceDurationsMs = listOf(fiftyMin),
            nowEpochMs = epochMs(wednesday, LocalTime.of(0, 0)),
            zone = zone,
            workingHours = hours24x7,
            blocks = emptyList(),
            allAppointments = listOf(dayAlmostFull),
            permitirEncaixe = false,
        ).filterIsInstance<AgendaTimelineRow.FreeSlot>()
        assertEquals(
            listOf(
                AgendaTimelineRow.FreeSlot(
                    date = wednesday,
                    time = LocalTime.of(23, 20),
                    endTime = LocalTime.MIDNIGHT,
                    professionalId = rafael.id,
                    bookingTime = LocalTime.of(23, 20),
                    endsAtNextDayMidnight = true,
                ),
            ),
            late24x7,
        )
        assertEquals("24:00", formatEndTimeLabel(late24x7.single().endTime, late24x7.single().endsAtNextDayMidnight))

        // D 00:00-24:00 + D+1 00:00-02:00 preserva "02:00".
        val endsAt0200 = listOf(
            hours("wed-full", dayOfWeek = wednesday.dayOfWeek.value, startHour = 0, endHour = 24),
            hours("thu-early", dayOfWeek = thursday.dayOfWeek.value, startHour = 0, endHour = 2),
        )
        val gap0200 = freeGaps(wednesday, rafael.id, zone, nowMs, endsAt0200, emptyList(), emptyList(), sixtyMin).single()
        assertEquals(LocalTime.of(2, 0), gap0200.end)
        assertFalse(gap0200.endsAtNextDayMidnight)
        assertEquals("02:00", formatEndTimeLabel(gap0200.end, gap0200.endsAtNextDayMidnight))

        // 24/7 com bloqueio em D+1 00:30-01:00 preserva "00:30".
        val blk0030 = TimeBlockEntity(
            id = "blk-0030",
            professionalId = rafael.id,
            startsAtEpochMs = epochMs(thursday, LocalTime.of(0, 30)),
            endsAtEpochMs = epochMs(thursday, LocalTime.of(1, 0)),
            reason = "Limpeza",
        )
        val gap0030 = freeGaps(wednesday, rafael.id, zone, nowMs, hours24x7, listOf(blk0030), emptyList(), sixtyMin).single()
        assertEquals(LocalTime.of(0, 30), gap0030.end)
        assertFalse(gap0030.endsAtNextDayMidnight)
        assertEquals("00:30", formatEndTimeLabel(gap0030.end, gap0030.endsAtNextDayMidnight))

        // DST em D+2 (America/Havana 2026-03-06 -> 07 -> 08): 24/7 também exibe "24:00".
        val havana = ZoneId.of("America/Havana")
        val havDay = LocalDate.of(2026, 3, 6)
        val havGap = freeGaps(havDay, rafael.id, havana, epochMs(havDay, LocalTime.of(8, 0), havana), hours24x7, emptyList(), emptyList(), sixtyMin).single()
        assertEquals(LocalTime.MIDNIGHT, havGap.end)
        assertTrue(havGap.endsAtNextDayMidnight)
        assertEquals("24:00", formatEndTimeLabel(havGap.end, havGap.endsAtNextDayMidnight))
    }

    @Test(timeout = 30_000)
    fun `safeDisplayName rejects null bidi invisibles controls unicode spaces zwj fillers and preserves dirty composite emoji`() {
        assertEquals("Cliente", safeDisplayName(null, DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("   ", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u200E\u200B\u202E\u2066\uFEFF\u00AD\u061C", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u0000\u0007\u001F\u007F\u0080\u009F", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u00A0\u2007\u202F\u0085", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u200D", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u3164", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u2800", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\uFE0F", DEFAULT_CLIENT_NAME))
        assertEquals("Cliente", safeDisplayName("\u200E\u200D\u3164\u2800\uFE0F\u00A0", DEFAULT_CLIENT_NAME))

        assertEquals(
            "Ana \uD83D\uDC69\u200D\uD83D\uDCBB Silva",
            safeDisplayName("\u200E\u00A0Ana\u0085\u200B  \uD83D\uDC69\u200D\uD83D\uDCBB\u202E Silva\u0007\uFEFF", DEFAULT_CLIENT_NAME),
        )
        assertEquals(
            "\uD83D\uDC69\u200D\uD83D\uDCBB",
            safeDisplayName("\u200E\uD83D\uDC69\u200D\uD83D\uDCBB\u200B", DEFAULT_CLIENT_NAME),
        )
        assertEquals("Corte wa:vip", safeDisplayName("\u200ECorte  wa:vip\u200B", DEFAULT_SERVICE_NAME))
    }

    @Test(timeout = 30_000)
    fun `filterAgendaAppointments sanitizes bidi zwj filler and dirty composite emoji names`() {
        val hiddenClient = ClientEntity("cli-hidden", "\u200E\u200D\u3164\u2800\uFE0F", "")
        val dirtyClient = ClientEntity("cli-dirty", "\u200E\u00A0Ana\u0085\u200B \uD83D\uDC69\u200D\uD83D\uDCBB\u202E", "")
        val hiddenPro = ProfessionalEntity("pro-hidden", "\u200D\u3164\u2800")
        val dirtyPro = ProfessionalEntity("pro-dirty", "\u200F  Rafael\u0007 \uD83D\uDC69\u200D\uD83D\uDCBB\u2066", active = true)
        val hiddenSvc = ServiceEntity("svc-hidden", "\u200B\u200D\u3164", 30, 3500L)
        val dirtySvc = ServiceEntity("svc-dirty", "\u200ECorte\u00A0 \uD83D\uDC69\u200D\uD83D\uDCBB\uFEFF", 30, 3500L)

        val entries = listOf(
            appointment("a-hidden", start = LocalTime.of(9, 0), clientId = hiddenClient.id, professionalId = hiddenPro.id, serviceId = hiddenSvc.id),
            appointment("a-dirty", start = LocalTime.of(10, 0), clientId = dirtyClient.id, professionalId = dirtyPro.id, serviceId = dirtySvc.id),
        )
        val items = filterAgendaAppointments(
            appointments = entries,
            clients = listOf(hiddenClient, dirtyClient),
            professionals = listOf(hiddenPro, dirtyPro),
            services = listOf(hiddenSvc, dirtySvc),
            selectedDate = wednesday,
            mode = AgendaViewMode.DAY,
            zone = zone,
            nowEpochMs = epochMs(wednesday, LocalTime.of(8, 0)),
        )

        assertEquals(2, items.size)
        assertEquals(DEFAULT_CLIENT_NAME, items[0].clientName)
        assertEquals(DEFAULT_PROFESSIONAL_NAME, items[0].professionalName)
        assertEquals(DEFAULT_SERVICE_NAME, items[0].serviceName)

        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", items[1].clientName)
        assertEquals("Rafael \uD83D\uDC69\u200D\uD83D\uDCBB", items[1].professionalName)
        assertEquals("Corte \uD83D\uDC69\u200D\uD83D\uDCBB", items[1].serviceName)
    }

    @Test
    fun `confirmedDatesInWeek and precomputed buildAgendaWeekStrip match direct overload including DST and blank filter`() {
        val havana = ZoneId.of("America/Havana")
        val weekStart = LocalDate.of(2026, 10, 26)
        // America/Havana faz fall-back cruzando a meia-noite em 2026-11-01 (domingo -> 2ª ocorrência às 00:00Z+offset).
        val dstDay = LocalDate.of(2026, 11, 1)
        val lateSundayMs = LocalDateTime.of(dstDay, LocalTime.of(23, 30)).atZone(havana).toInstant().toEpochMilli()
        val entries = listOf(
            appointment("before-week", date = weekStart.minusDays(1), start = LocalTime.of(23, 30), targetZone = havana),
            appointment("mon-confirmed", date = weekStart, start = LocalTime.of(9, 0), professionalId = rafael.id, targetZone = havana),
            appointment("tue-cancelled", date = weekStart.plusDays(1), start = LocalTime.of(10, 0), status = "CANCELLED", professionalId = rafael.id, targetZone = havana),
            appointment("wed-bruno", date = weekStart.plusDays(2), start = LocalTime.of(11, 0), professionalId = bruno.id, targetZone = havana),
            AppointmentEntity("sun-dst-late", joao.id, rafael.id, cut.id, lateSundayMs, lateSundayMs + 30 * 60_000L, STATUS_CONFIRMED),
            appointment("next-mon", date = weekStart.plusDays(7), start = LocalTime.of(0, 15), targetZone = havana),
        )

        assertTrue(confirmedDatesInWeek(weekStart, entries, havana, daysCount = 0).isEmpty())
        assertTrue(confirmedDatesInWeek(weekStart, entries, havana, daysCount = -2).isEmpty())
        assertTrue(buildAgendaWeekStrip(weekStart, dstDay, dstDay, setOf(dstDay), daysCount = 0).isEmpty())

        val nullFilterDates = confirmedDatesInWeek(weekStart, entries, havana, professionalFilterId = null)
        val blankFilterDates = confirmedDatesInWeek(weekStart, entries, havana, professionalFilterId = "   ")
        assertEquals(setOf(weekStart, weekStart.plusDays(2), dstDay), nullFilterDates)
        assertEquals(nullFilterDates, blankFilterDates)

        val directStrip = buildAgendaWeekStrip(weekStart, weekStart.plusDays(2), dstDay, entries, havana, professionalFilterId = "   ")
        val precomputedStrip = buildAgendaWeekStrip(weekStart, weekStart.plusDays(2), dstDay, blankFilterDates)
        assertEquals(directStrip, precomputedStrip)

        val brunoDates = confirmedDatesInWeek(weekStart, entries, havana, professionalFilterId = bruno.id)
        assertEquals(setOf(weekStart.plusDays(2)), brunoDates)
        assertEquals(
            buildAgendaWeekStrip(weekStart, dstDay, dstDay, entries, havana, professionalFilterId = bruno.id),
            buildAgendaWeekStrip(weekStart, dstDay, dstDay, brunoDates),
        )
    }
}
