package com.barberflow.app.history

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.reminderClientIdFromRequestKey
import com.barberflow.app.data.scopedReminderRequestKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class HistoryPresentationTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val today = LocalDate.of(2026, 12, 16)

    private fun epochMs(date: LocalDate, time: LocalTime, targetZone: ZoneId = zone): Long =
        LocalDateTime.of(date, time).atZone(targetZone).toInstant().toEpochMilli()

    @Test
    fun `lead time chips map to expected minutes and pass validation`() {
        assertEquals(
            listOf(
                "15 min antes" to 15,
                "30 min antes" to 30,
                "1 hora antes" to 60,
                "1 dia antes" to 1_440,
            ),
            ReminderLeadOption.entries.map { it.label to it.minutes },
        )
        assertTrue(ReminderLeadOption.entries.all { isValidReminderLeadMinutes(it.minutes) })
    }

    @Test
    fun `lead minutes validation and due calculation enforce existing bounds`() {
        assertFalse(isValidReminderLeadMinutes(-1))
        assertFalse(isValidReminderLeadMinutes(0))
        assertTrue(isValidReminderLeadMinutes(1))
        assertTrue(isValidReminderLeadMinutes(10_080))
        assertFalse(isValidReminderLeadMinutes(10_081))

        val start = epochMs(today, LocalTime.of(15, 0))
        assertEquals(start - 15 * 60_000L, computeReminderDueEpochMs(start, 15))
        assertEquals(start - 1_440 * 60_000L, computeReminderDueEpochMs(start, 1_440))
        assertNull(computeReminderDueEpochMs(start, 0))
        assertNull(computeReminderDueEpochMs(start, 10_081))
        assertNull(computeReminderDueEpochMs(30_000L, 1))
    }

    @Test
    fun `reminderRequestKey is deterministic sha256 hex matching legacy format`() {
        val keyA = reminderRequestKey("apt-1", 1_700_000_000_000L)
        val keyB = reminderRequestKey("apt-1", 1_700_000_000_000L)
        val keyOtherDue = reminderRequestKey("apt-1", 1_700_000_060_000L)
        val keyOtherId = reminderRequestKey("apt-2", 1_700_000_000_000L)

        assertEquals(64, keyA.length)
        assertTrue(keyA.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(keyA, keyB)
        assertFalse(keyA == keyOtherDue)
        assertFalse(keyA == keyOtherId)
    }

    @Test
    fun `formatReminderRelativeTime formats upcoming durations cleanly`() {
        val now = epochMs(today, LocalTime.of(14, 0))

        assertEquals(RelativeReminderTime("em menos de 1 min", isOverdue = false), formatReminderRelativeTime(now + 30_000L, now))
        assertEquals(RelativeReminderTime("em 1 min", isOverdue = false), formatReminderRelativeTime(now + 60_000L, now))
        assertEquals(RelativeReminderTime("em 40 min", isOverdue = false), formatReminderRelativeTime(now + 40 * 60_000L, now))
        assertEquals(RelativeReminderTime("em 1 h", isOverdue = false), formatReminderRelativeTime(now + 60 * 60_000L, now))
        assertEquals(RelativeReminderTime("em 1 h 05", isOverdue = false), formatReminderRelativeTime(now + 65 * 60_000L, now))
        assertEquals(RelativeReminderTime("em 2 h 30", isOverdue = false), formatReminderRelativeTime(now + 150 * 60_000L, now))
        assertEquals(RelativeReminderTime("em 1 dia", isOverdue = false), formatReminderRelativeTime(now + 1_440 * 60_000L, now))
        assertEquals(RelativeReminderTime("em 1 dia e 2 h", isOverdue = false), formatReminderRelativeTime(now + (1_440 + 120) * 60_000L, now))
        assertEquals(RelativeReminderTime("em 3 dias", isOverdue = false), formatReminderRelativeTime(now + 3 * 1_440 * 60_000L, now))
    }

    @Test
    fun `formatReminderRelativeTime formats overdue durations and exact boundary as overdue`() {
        val now = epochMs(today, LocalTime.of(14, 0))

        assertEquals(RelativeReminderTime("vencido agora", isOverdue = true), formatReminderRelativeTime(now, now))
        assertEquals(RelativeReminderTime("vencido agora", isOverdue = true), formatReminderRelativeTime(now - 45_000L, now))
        assertEquals(RelativeReminderTime("vencido há 10 min", isOverdue = true), formatReminderRelativeTime(now - 10 * 60_000L, now))
        assertEquals(RelativeReminderTime("vencido há 1 h", isOverdue = true), formatReminderRelativeTime(now - 60 * 60_000L, now))
        assertEquals(RelativeReminderTime("vencido há 1 h 35", isOverdue = true), formatReminderRelativeTime(now - 95 * 60_000L, now))
        assertEquals(RelativeReminderTime("vencido há 1 dia", isOverdue = true), formatReminderRelativeTime(now - 1_440 * 60_000L, now))
        assertEquals(RelativeReminderTime("vencido há 2 dias", isOverdue = true), formatReminderRelativeTime(now - 2 * 1_440 * 60_000L, now))
    }

    @Test
    fun `parseCustomReminderLeadMinutes validates range 1 to 10080 and rejects invalid text`() {
        assertNull(parseCustomReminderLeadMinutes(""))
        assertNull(parseCustomReminderLeadMinutes("   "))
        assertNull(parseCustomReminderLeadMinutes("abc"))
        assertNull(parseCustomReminderLeadMinutes("0"))
        assertNull(parseCustomReminderLeadMinutes("-10"))
        assertNull(parseCustomReminderLeadMinutes("10081"))
        assertEquals(1, parseCustomReminderLeadMinutes("1"))
        assertEquals(45, parseCustomReminderLeadMinutes(" 45 "))
        assertEquals(10_080, parseCustomReminderLeadMinutes("10080"))
    }

    @Test
    fun `translateAuditKind translates known codes and keeps unknown text intact`() {
        assertEquals("Horário marcado", translateAuditKind("BOOKED"))
        assertEquals("Horário cancelado", translateAuditKind("CANCELLED"))
        assertEquals("Horário remarcado", translateAuditKind("RESCHEDULED"))
        assertEquals("Cliente trocado", translateAuditKind("CLIENT_CHANGED"))
        assertEquals("CUSTOM_AUDIT_EVENT", translateAuditKind("CUSTOM_AUDIT_EVENT"))
        assertEquals("CUSTOM_AUDIT_EVENT", translateAuditKind("  CUSTOM_AUDIT_EVENT  "))
        assertEquals("Operação local", translateAuditKind("   "))
    }

    @Test
    fun `formatHistoryDateTime and formatRelativeDay respect timezone`() {
        val now = epochMs(today, LocalTime.of(14, 32))
        assertEquals("16/12 14:32", formatHistoryDateTime(now, zone))
        assertEquals("16/12 17:32", formatHistoryDateTime(now, ZoneId.of("UTC")))

        assertEquals("Hoje", formatRelativeDay(epochMs(today, LocalTime.of(18, 0)), now, zone))
        assertEquals("Amanhã", formatRelativeDay(epochMs(today.plusDays(1), LocalTime.of(9, 0)), now, zone))
        assertEquals("Ontem", formatRelativeDay(epochMs(today.minusDays(1), LocalTime.of(20, 0)), now, zone))
        assertEquals("20/12", formatRelativeDay(epochMs(LocalDate.of(2026, 12, 20), LocalTime.of(10, 0)), now, zone))
    }

    @Test
    fun `buildHistoryScreenModel builds reminders future bookings and sorted history`() {
        val now = epochMs(today, LocalTime.of(14, 0))
        val client = ClientEntity("c1", "João Pedro", "34999990000")
        val pastBooking = AppointmentEntity("a-past", "c1", "p1", "s1", now - 3_600_000L, now - 1_800_000L, "CONFIRMED")
        val cancelledBooking = AppointmentEntity("a-cancel", "c1", "p1", "s1", now + 7_200_000L, now + 9_000_000L, "CANCELLED")
        val futureLater = AppointmentEntity("a-later", "missing-client", "p1", "s1", epochMs(today.plusDays(1), LocalTime.of(9, 30)), epochMs(today.plusDays(1), LocalTime.of(10, 0)), "CONFIRMED")
        val futureSoon = AppointmentEntity("a-soon", "c1", "p1", "s1", epochMs(today, LocalTime.of(15, 0)), epochMs(today, LocalTime.of(15, 30)), "CONFIRMED")

        val overdueReminder = ReminderEntity("r-overdue", "a-soon", now - 10 * 60_000L, "PENDING", "k1")
        val pendingReminder = ReminderEntity("r-pending", "a-soon", now + 40 * 60_000L, "PENDING", "k2")
        val doneReminder = ReminderEntity("r-done", "a-soon", now + 10 * 60_000L, "DONE", "k3")
        val orphanCancelled = ReminderEntity("r-orphan", "missing-apt", now + 20 * 60_000L, "CANCELLED", "k4")

        val olderAudit = AuditEventEntity("e1", "BOOKED", "a-soon", epochMs(today, LocalTime.of(10, 15)))
        val newerAudit = AuditEventEntity("e2", "RESCHEDULED", null, epochMs(today, LocalTime.of(14, 32)))

        val model = buildHistoryScreenModel(
            appointments = listOf(pastBooking, cancelledBooking, futureLater, futureSoon),
            reminders = listOf(overdueReminder, pendingReminder, doneReminder, orphanCancelled),
            audit = listOf(olderAudit, newerAudit),
            clients = listOf(client),
            nowEpochMs = now,
            zone = zone,
        )

        assertEquals(listOf("a-soon", "a-later"), model.futureBookings.map { it.appointmentId })
        assertEquals("Hoje 15:00 · João Pedro", model.futureBookings[0].summaryLabel)
        assertEquals("Amanhã 09:30 · Cliente", model.futureBookings[1].summaryLabel)
        assertFalse(model.hasMoreBookings)

        assertEquals(4, model.reminders.size)
        assertEquals(ReminderStatusKind.OVERDUE, model.reminders[0].statusKind)
        assertEquals("vencido há 10 min", model.reminders[0].statusLabel)
        assertEquals("13:50", model.reminders[0].timeLabel)
        assertEquals("João Pedro", model.reminders[0].clientName)
        assertEquals("Horário: Hoje às 15:00", model.reminders[0].appointmentLabel)
        assertTrue(model.reminders[0].canAct)

        assertEquals(ReminderStatusKind.PENDING, model.reminders[1].statusKind)
        assertEquals("em 40 min", model.reminders[1].statusLabel)
        assertTrue(model.reminders[1].canAct)

        assertEquals(ReminderStatusKind.DONE, model.reminders[2].statusKind)
        assertEquals("Feito", model.reminders[2].statusLabel)
        assertFalse(model.reminders[2].canAct)

        assertEquals(ReminderStatusKind.CANCELLED, model.reminders[3].statusKind)
        assertEquals("Agendamento indisponível", model.reminders[3].clientName)
        assertNull(model.reminders[3].appointmentLabel)
        assertFalse(model.reminders[3].canAct)

        assertEquals(listOf("e2", "e1"), model.events.map { it.id })
        assertEquals("Horário remarcado", model.events[0].title)
        assertNull(model.events[0].clientName)
        assertEquals("16/12 14:32", model.events[0].dateTimeLabel)
        assertEquals("Horário marcado", model.events[1].title)
        assertEquals("João Pedro", model.events[1].clientName)
        assertEquals("16/12 10:15", model.events[1].dateTimeLabel)
        assertFalse(model.hasMoreEvents)
    }

    @Test
    fun `buildHistoryScreenModel enforces 100 item cap and sets truncation flags`() {
        val now = epochMs(today, LocalTime.of(12, 0))
        val client = ClientEntity("c1", "Carlos", "")
        val bookings = (1..105).map { idx ->
            val start = now + idx * 3_600_000L
            AppointmentEntity("a-$idx", "c1", "p1", "s1", start, start + 1_800_000L, "CONFIRMED")
        }
        val reminders = (1..101).map { idx ->
            ReminderEntity("r-$idx", "a-1", now + idx * 60_000L, "PENDING", "key-$idx")
        }
        val audits = (1..101).map { idx ->
            AuditEventEntity("e-$idx", "BOOKED", "a-1", now - idx * 60_000L)
        }

        val model = buildHistoryScreenModel(
            appointments = bookings,
            reminders = reminders,
            audit = audits,
            clients = listOf(client),
            nowEpochMs = now,
            zone = zone,
        )

        assertEquals(105, model.futureBookings.size)
        assertEquals(100, model.visibleBookings.size)
        assertTrue(model.hasMoreBookings)
        assertEquals(100, model.reminders.size)
        assertTrue(model.hasMoreReminders)
        assertEquals(100, model.events.size)
        assertTrue(model.hasMoreEvents)
    }

    @Test
    fun `buildHistoryScreenModel sets hasMoreEvents only when audit exceeds 100 items`() {
        val now = epochMs(today, LocalTime.of(12, 0))
        val client = ClientEntity("c1", "Carlos", "")
        val exact100 = (1..100).map { idx ->
            AuditEventEntity("e-$idx", "BOOKED", null, now - idx * 60_000L)
        }
        val model100 = buildHistoryScreenModel(
            appointments = emptyList(),
            reminders = emptyList(),
            audit = exact100,
            clients = listOf(client),
            nowEpochMs = now,
            zone = zone,
        )
        assertEquals(100, model100.events.size)
        assertFalse(model100.hasMoreEvents)

        val with101 = exact100 + AuditEventEntity("e-101", "BOOKED", null, now - 101 * 60_000L)
        val model101 = buildHistoryScreenModel(
            appointments = emptyList(),
            reminders = emptyList(),
            audit = with101,
            clients = listOf(client),
            nowEpochMs = now,
            zone = zone,
        )
        assertEquals(100, model101.events.size)
        assertEquals((1..100).map { "e-$it" }, model101.events.map { it.id })
        assertTrue(model101.hasMoreEvents)
    }

    @Test
    fun `buildHistoryScreenModel keeps original client name on done and cancelled reminders after client change`() {
        val now = epochMs(today, LocalTime.of(13, 0))
        val maria = ClientEntity("c1", "Maria", "")
        val joao = ClientEntity("c2", "João", "")
        val start = epochMs(today, LocalTime.of(15, 0))
        val transferredBooking = AppointmentEntity("a1", "c2", "p1", "s1", start, start + 1_800_000L, "CONFIRMED")

        val due1 = epochMs(today, LocalTime.of(14, 0))
        val due2 = epochMs(today, LocalTime.of(14, 30))
        val due3 = epochMs(today, LocalTime.of(14, 45))
        val mariaDone = ReminderEntity(
            "r-maria-done",
            "a1",
            due1,
            "DONE",
            scopedReminderRequestKey(reminderRequestKey("a1", due1), "c1"),
        )
        val mariaCancelled = ReminderEntity(
            "r-maria-cancelled",
            "a1",
            due2,
            "CANCELLED",
            scopedReminderRequestKey(reminderRequestKey("a1", due2), "c1"),
        )
        val joaoPending = ReminderEntity(
            "r-joao-pending",
            "a1",
            due1,
            "PENDING",
            scopedReminderRequestKey(reminderRequestKey("a1", due1), "c2"),
        )
        val legacyDone = ReminderEntity(
            "r-legacy-done",
            "a1",
            due3,
            "DONE",
            reminderRequestKey("a1", due3),
        )

        val model = buildHistoryScreenModel(
            appointments = listOf(transferredBooking),
            reminders = listOf(joaoPending, mariaDone, mariaCancelled, legacyDone),
            audit = emptyList(),
            clients = listOf(maria, joao),
            nowEpochMs = now,
            zone = zone,
        )

        val byId = model.reminders.associateBy { it.id }
        assertEquals("João", byId["r-joao-pending"]?.clientName)
        assertEquals(ReminderStatusKind.PENDING, byId["r-joao-pending"]?.statusKind)
        assertEquals("Maria", byId["r-maria-done"]?.clientName)
        assertEquals(ReminderStatusKind.DONE, byId["r-maria-done"]?.statusKind)
        assertEquals("Maria", byId["r-maria-cancelled"]?.clientName)
        assertEquals(ReminderStatusKind.CANCELLED, byId["r-maria-cancelled"]?.statusKind)
        assertEquals("João", byId["r-legacy-done"]?.clientName)
    }

    @Test
    fun `buildHistoryScreenModel keeps original appointment time on done and cancelled reminders after reschedule`() {
        val now = epochMs(today, LocalTime.of(13, 0))
        val maria = ClientEntity("c1", "Maria", "")
        val originalStart = epochMs(today, LocalTime.of(15, 0))
        val rescheduledStart = epochMs(today, LocalTime.of(17, 0))
        val rescheduledBooking = AppointmentEntity("a1", "c1", "p1", "s1", rescheduledStart, rescheduledStart + 1_800_000L, "CONFIRMED")

        val doneOld = ReminderEntity(
            id = "r-done-old",
            appointmentId = "a1",
            dueAtEpochMs = epochMs(today, LocalTime.of(14, 0)),
            status = "DONE",
            requestKey = "k-done-old",
            appointmentStartsAtEpochMs = originalStart,
        )
        val cancelledOld = ReminderEntity(
            id = "r-cancel-old",
            appointmentId = "a1",
            dueAtEpochMs = epochMs(today, LocalTime.of(14, 30)),
            status = "CANCELLED",
            requestKey = "k-cancel-old",
            appointmentStartsAtEpochMs = originalStart,
        )
        val pendingNew = ReminderEntity(
            id = "r-pending-new",
            appointmentId = "a1",
            dueAtEpochMs = epochMs(today, LocalTime.of(16, 0)),
            status = "PENDING",
            requestKey = "k-pending-new",
            appointmentStartsAtEpochMs = rescheduledStart,
        )
        val legacyWithoutSnapshot = ReminderEntity(
            id = "r-legacy-zero",
            appointmentId = "a1",
            dueAtEpochMs = epochMs(today, LocalTime.of(14, 15)),
            status = "DONE",
            requestKey = "k-legacy-zero",
            appointmentStartsAtEpochMs = 0L,
        )

        val model = buildHistoryScreenModel(
            appointments = listOf(rescheduledBooking),
            reminders = listOf(pendingNew, doneOld, cancelledOld, legacyWithoutSnapshot),
            audit = emptyList(),
            clients = listOf(maria),
            nowEpochMs = now,
            zone = zone,
        )

        val byId = model.reminders.associateBy { it.id }
        assertEquals("Horário: Hoje às 15:00", byId["r-done-old"]?.appointmentLabel)
        assertEquals("Horário: Hoje às 15:00", byId["r-cancel-old"]?.appointmentLabel)
        assertEquals("Horário: Hoje às 17:00", byId["r-pending-new"]?.appointmentLabel)
        assertEquals("Horário: Hoje às 17:00", byId["r-legacy-zero"]?.appointmentLabel)
    }

    @Test
    fun `create reminder feedback says the time moved only when nothing was created because it moved`() {
        assertEquals("Lembrete criado. Ele aparece nesta tela." to false, reminderCreateFeedback("PENDING", appointmentMoved = false))
        // Um lembrete que já existe e foi devolvido nunca vira "mudou o horário", mesmo se o agendamento mudou depois.
        assertEquals(false, reminderCreateFeedback("PENDING", appointmentMoved = true).second)
        assertTrue(reminderCreateFeedback("DONE", appointmentMoved = true).first.startsWith("Já existe um lembrete encerrado"))
        val moved = reminderCreateFeedback(null, appointmentMoved = true)
        assertTrue(moved.second)
        assertEquals("O horário desse agendamento mudou agora há pouco. Confira o horário novo e crie o lembrete de novo.", moved.first)
        // Sem mudança de horário, o erro antigo (horário do lembrete no passado, agendamento cancelado) continua o mesmo.
        assertEquals(
            "Não deu para criar o lembrete. O horário do lembrete precisa estar no futuro." to true,
            reminderCreateFeedback(null, appointmentMoved = false),
        )
    }

    @Test(timeout = 30_000)
    fun `create reminder feedback reports unavailable before moved when nothing was created`() {
        val unavailableOnly = reminderCreateFeedback(
            status = null,
            appointmentMoved = false,
            appointmentUnavailable = true,
        )
        assertEquals(
            "Esse horário não está mais disponível. Escolha outro horário." to true,
            unavailableOnly,
        )

        val unavailableAndMoved = reminderCreateFeedback(
            status = null,
            appointmentMoved = true,
            appointmentUnavailable = true,
        )
        assertEquals(
            "Esse horário não está mais disponível. Escolha outro horário." to true,
            unavailableAndMoved,
        )

        assertEquals(
            "Lembrete criado. Ele aparece nesta tela." to false,
            reminderCreateFeedback(
                status = "PENDING",
                appointmentMoved = false,
                appointmentUnavailable = true,
            ),
        )
        assertEquals(
            "Já existe um lembrete encerrado para esse horário. Escolha outro tempo antes." to true,
            reminderCreateFeedback(
                status = "DONE",
                appointmentMoved = false,
                appointmentUnavailable = true,
            ),
        )
        assertEquals(
            "Já existe um lembrete encerrado para esse horário. Escolha outro tempo antes." to true,
            reminderCreateFeedback(
                status = "CANCELLED",
                appointmentMoved = false,
                appointmentUnavailable = true,
            ),
        )
        assertEquals(
            "O horário desse agendamento mudou agora há pouco. Confira o horário novo e crie o lembrete de novo." to true,
            reminderCreateFeedback(
                status = null,
                appointmentMoved = true,
                appointmentUnavailable = false,
            ),
        )
    }

    @Test
    fun `buildHistoryScreenModel keeps client name on reminders with sequence suffix and rejects malformed suffixes`() {
        val now = epochMs(today, LocalTime.of(13, 0))
        val id58 = "c58-" + "a".repeat(54)
        val maria = ClientEntity("c1", "Maria", "")
        val joao = ClientEntity("c2", "João", "")
        val clara = ClientEntity(id58, "Clara", "")
        val start = epochMs(today, LocalTime.of(15, 0))
        val due1 = epochMs(today, LocalTime.of(14, 0))
        val due2 = epochMs(today, LocalTime.of(14, 30))
        val booking = AppointmentEntity("a1", "c2", "p1", "s1", start, start + 1_800_000L, "CONFIRMED")

        val keySeq2 = scopedReminderRequestKey(reminderRequestKey("a1", due1), "c1", start, sequence = 2)
        val key58Seq3 = scopedReminderRequestKey(reminderRequestKey("a1", due2), id58, start, sequence = 3)
        assertTrue(keySeq2.endsWith(":2"))
        assertTrue(key58Seq3.endsWith(":3"))
        assertEquals("c1", reminderClientIdFromRequestKey(keySeq2))
        assertEquals(id58, reminderClientIdFromRequestKey(key58Seq3))

        val baseKey = scopedReminderRequestKey(reminderRequestKey("a1", due1), "c1", start)
        assertNull(reminderClientIdFromRequestKey("$baseKey:1"))
        assertNull(reminderClientIdFromRequestKey("$baseKey:02"))
        assertNull(reminderClientIdFromRequestKey("$baseKey:abc"))
        assertNull(reminderClientIdFromRequestKey("$baseKey:2:3"))
        assertNull(reminderClientIdFromRequestKey("$baseKey:"))

        val model = buildHistoryScreenModel(
            appointments = listOf(booking),
            reminders = listOf(
                ReminderEntity("r-seq2", "a1", due1, "CANCELLED", keySeq2, start),
                ReminderEntity("r-58-seq3", "a1", due2, "DONE", key58Seq3, start),
            ),
            audit = emptyList(),
            clients = listOf(maria, joao, clara),
            nowEpochMs = now,
            zone = zone,
        )

        val byId = model.reminders.associateBy { it.id }
        assertEquals("Maria", byId["r-seq2"]?.clientName)
        assertEquals("Clara", byId["r-58-seq3"]?.clientName)
    }

    @Test
    fun `formatRelativeDay formatHistoryDateTime and buildHistoryScreenModel include year only when it differs from now`() {
        val dec30 = epochMs(LocalDate.of(2026, 12, 30), LocalTime.of(10, 0))
        val dec31 = epochMs(LocalDate.of(2026, 12, 31), LocalTime.of(10, 0))
        val jan1Next = epochMs(LocalDate.of(2027, 1, 1), LocalTime.of(10, 0))
        val jan5Next = epochMs(LocalDate.of(2027, 1, 5), LocalTime.of(14, 0))
        val dec28Prev = epochMs(LocalDate.of(2025, 12, 28), LocalTime.of(16, 45))

        // Relativos de 1 dia continuam sem data mesmo cruzando a virada do ano.
        assertEquals("Amanhã", formatRelativeDay(jan1Next, dec31, zone))
        assertEquals("Ontem", formatRelativeDay(dec31, jan1Next, zone))
        assertEquals("05/01/2027", formatRelativeDay(jan5Next, dec30, zone))
        assertEquals("28/12/2025", formatRelativeDay(dec28Prev, dec30, zone))
        assertEquals("16/12", formatRelativeDay(epochMs(today, LocalTime.of(10, 0)), dec30, zone))

        assertEquals("28/12/2025 16:45", formatHistoryDateTime(dec28Prev, zone, dec30))
        assertEquals("05/01/2027 14:00", formatHistoryDateTime(jan5Next, zone, dec30))
        assertEquals("16/12 10:00", formatHistoryDateTime(epochMs(today, LocalTime.of(10, 0)), zone, dec30))

        // Fuso na virada: 01:30 UTC de 01/01/2027 ainda é 2026 em São Paulo.
        val edge = java.time.Instant.parse("2027-01-01T01:30:00Z").toEpochMilli()
        val jan10Utc = epochMs(LocalDate.of(2027, 1, 10), LocalTime.of(15, 0), ZoneId.of("UTC"))
        assertEquals("10/01/2027", formatRelativeDay(jan10Utc, edge, zone))
        assertEquals("10/01", formatRelativeDay(jan10Utc, edge, ZoneId.of("UTC")))
        assertEquals("10/01/2027 12:00", formatHistoryDateTime(jan10Utc, zone, edge))
        assertEquals("10/01 15:00", formatHistoryDateTime(jan10Utc, ZoneId.of("UTC"), edge))

        val client = ClientEntity("c-ano", "Luciana Costa", "")
        val bookingNextYear = AppointmentEntity("a-2027", "c-ano", "p1", "s1", jan5Next, jan5Next + 1_800_000L, "CONFIRMED")
        val reminderNextYear = ReminderEntity(
            id = "r-2027",
            appointmentId = "a-2027",
            dueAtEpochMs = epochMs(LocalDate.of(2027, 1, 4), LocalTime.of(14, 0)),
            status = "PENDING",
            requestKey = "k-2027",
            appointmentStartsAtEpochMs = jan5Next,
        )
        val auditPrevYear = AuditEventEntity("e-2025", "BOOKED", "a-2027", dec28Prev)
        val auditSameYear = AuditEventEntity("e-2026", "RESCHEDULED", "a-2027", epochMs(today, LocalTime.of(11, 20)))

        val model = buildHistoryScreenModel(
            appointments = listOf(bookingNextYear),
            reminders = listOf(reminderNextYear),
            audit = listOf(auditPrevYear, auditSameYear),
            clients = listOf(client),
            nowEpochMs = dec30,
            zone = zone,
        )

        val choice = model.futureBookings.single()
        assertEquals("05/01/2027", choice.dayLabel)
        assertEquals("05/01/2027 14:00 · Luciana Costa", choice.summaryLabel)

        val reminder = model.reminders.single()
        assertEquals("04/01/2027", reminder.dayLabel)
        assertEquals("Horário: 05/01/2027 às 14:00", reminder.appointmentLabel)

        val eventsById = model.events.associateBy { it.id }
        assertEquals("28/12/2025 16:45", eventsById["e-2025"]?.dateTimeLabel)
        assertEquals("16/12 11:20", eventsById["e-2026"]?.dateTimeLabel)
    }

    @Test
    fun `buildHistoryScreenModel keeps original client on audit events after client change and falls back for legacy null clientId`() {
        val now = epochMs(today, LocalTime.of(14, 0))
        val maria = ClientEntity("c1", "Maria", "")
        val joao = ClientEntity("c2", "João", "")
        val start = epochMs(today, LocalTime.of(16, 0))
        val movedAppointment = AppointmentEntity("a1", "c2", "p1", "s1", start, start + 1_800_000L, "CONFIRMED")

        val booked = AuditEventEntity("e-book", "BOOKED", "a1", now - 3_600_000L, clientId = "c1")
        val resched = AuditEventEntity("e-resched", "RESCHEDULED", "a1", now - 2_400_000L, clientId = "c1")
        val changed = AuditEventEntity("e-swap", "CLIENT_CHANGED", "a1", now - 1_200_000L, clientId = "c2")
        val legacy = AuditEventEntity("e-legacy", "BOOKED", "a1", now - 4_800_000L, clientId = null)
        val orphan = AuditEventEntity("e-orphan", "CANCELLED", null, now - 5_400_000L, clientId = null)

        val model = buildHistoryScreenModel(
            appointments = listOf(movedAppointment),
            reminders = emptyList(),
            audit = listOf(booked, resched, changed, legacy, orphan),
            clients = listOf(maria, joao),
            nowEpochMs = now,
            zone = zone,
        )

        val byId = model.events.associateBy { it.id }
        assertEquals("Maria", byId["e-book"]?.clientName)
        assertEquals("Maria", byId["e-resched"]?.clientName)
        assertEquals("Cliente trocado", byId["e-swap"]?.title)
        assertEquals("João", byId["e-swap"]?.clientName)
        assertEquals("João", byId["e-legacy"]?.clientName)
        assertNull(byId["e-orphan"]?.clientName)
    }

    @Test(timeout = 30_000)
    fun `buildHistoryScreenModel sanitizes bidi zwj filler and dirty composite emoji client names`() {
        val now = epochMs(today, LocalTime.of(14, 0))
        val hiddenClient = ClientEntity("c-hidden", "\u200E\u200D\u3164\u2800\uFE0F", "")
        val dirtyClient = ClientEntity("c-dirty", "\u200E\u00A0Ana\u0085\u200B \uD83D\uDC69\u200D\uD83D\uDCBB\u202E", "")

        val futureStartHidden = epochMs(today, LocalTime.of(15, 0))
        val futureStartDirty = epochMs(today, LocalTime.of(16, 0))
        val bookingHidden = AppointmentEntity("a-hidden", hiddenClient.id, "p1", "s1", futureStartHidden, futureStartHidden + 1_800_000L, "CONFIRMED")
        val bookingDirty = AppointmentEntity("a-dirty", dirtyClient.id, "p1", "s1", futureStartDirty, futureStartDirty + 1_800_000L, "CONFIRMED")

        val reminderHidden = ReminderEntity("r-hidden", bookingHidden.id, now + 30 * 60_000L, "PENDING", "k-hidden")
        val reminderDirty = ReminderEntity("r-dirty", bookingDirty.id, now + 60 * 60_000L, "PENDING", "k-dirty")

        val eventHidden = AuditEventEntity("e-hidden", "BOOKED", bookingHidden.id, now - 1_200_000L, clientId = hiddenClient.id)
        val eventDirty = AuditEventEntity("e-dirty", "BOOKED", bookingDirty.id, now - 600_000L, clientId = dirtyClient.id)

        val model = buildHistoryScreenModel(
            appointments = listOf(bookingHidden, bookingDirty),
            reminders = listOf(reminderHidden, reminderDirty),
            audit = listOf(eventHidden, eventDirty),
            clients = listOf(hiddenClient, dirtyClient),
            nowEpochMs = now,
            zone = zone,
        )

        val bookingsById = model.futureBookings.associateBy { it.appointmentId }
        assertEquals("Cliente", bookingsById["a-hidden"]?.clientName)
        assertEquals("Hoje 15:00 · Cliente", bookingsById["a-hidden"]?.summaryLabel)
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", bookingsById["a-dirty"]?.clientName)
        assertEquals("Hoje 16:00 · Ana \uD83D\uDC69\u200D\uD83D\uDCBB", bookingsById["a-dirty"]?.summaryLabel)

        val remindersById = model.reminders.associateBy { it.id }
        assertEquals("Cliente", remindersById["r-hidden"]?.clientName)
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", remindersById["r-dirty"]?.clientName)

        val eventsById = model.events.associateBy { it.id }
        assertEquals("Cliente", eventsById["e-hidden"]?.clientName)
        assertEquals("Ana \uD83D\uDC69\u200D\uD83D\uDCBB", eventsById["e-dirty"]?.clientName)
    }
}
