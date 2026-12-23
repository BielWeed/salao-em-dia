package com.barberflow.app.instalacao

import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.TimeBlockEntity
import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.scheduleBlockRange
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

class FuncionamentoPresentationTest {
    private val activeRobot = RobotStatus(
        licensed = true,
        notificationPermission = true,
        listenerConnected = true,
        operationalConsent = true,
        paused = false,
    )

    private val cleanOutbox = DiagnosticOutboxCounts(
        pending = 0L,
        sent = 0L,
        failed = 0L,
        uncertain = 0L,
        cancelled = 0L,
        unknown = 0L,
    )

    @Test
    fun `timezoneLabel maps all five Brazilian timezones and falls back to Outro`() {
        assertEquals("Horário de Brasília", timezoneLabel("America/Sao_Paulo"))
        assertEquals("Mato Grosso e Mato Grosso do Sul", timezoneLabel("America/Cuiaba"))
        assertEquals("Amazonas, Rondônia e Roraima", timezoneLabel("America/Manaus"))
        assertEquals("Acre", timezoneLabel("America/Rio_Branco"))
        assertEquals("Fernando de Noronha", timezoneLabel("America/Noronha"))
        assertEquals("Horário de Brasília", timezoneLabel("  America/Sao_Paulo  "))
        assertEquals("Outro: America/Fortaleza", timezoneLabel("America/Fortaleza"))
        assertEquals("Outro: UTC", timezoneLabel("UTC"))
    }

    @Test
    fun `timezoneOptionsFor returns five options for known zones and appends Outro for custom zone`() {
        val known = timezoneOptionsFor("America/Manaus")
        assertEquals(5, known.size)
        assertEquals(BRAZIL_TIMEZONE_OPTIONS, known)

        val custom = timezoneOptionsFor("America/Fortaleza")
        assertEquals(6, custom.size)
        assertEquals(TimezoneOption("America/Fortaleza", "Outro: America/Fortaleza"), custom.last())
    }

    @Test
    fun `all active signals produce four green simple status lines`() {
        val lines = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox,
            batteryRestricted = false,
        )
        assertEquals(
            listOf(
                FuncionamentoStatusLine("robot", "Robô ligado", FuncionamentoStatusTone.OK),
                FuncionamentoStatusLine("whatsapp", "Recebendo mensagens do WhatsApp", FuncionamentoStatusTone.OK),
                FuncionamentoStatusLine("battery", "Bateria liberada", FuncionamentoStatusTone.OK),
                FuncionamentoStatusLine("pending_replies", "Nenhuma resposta esperando para sair", FuncionamentoStatusTone.OK),
            ),
            lines,
        )
    }

    @Test
    fun `paused robot and restricted battery show attention messages`() {
        val lines = buildFuncionamentoStatusLines(
            robot = activeRobot.copy(paused = true),
            outbox = cleanOutbox.copy(pending = 1L),
            batteryRestricted = true,
        )
        assertEquals(
            listOf(
                FuncionamentoStatusLine("robot", "Robô pausado", FuncionamentoStatusTone.ATTENTION),
                FuncionamentoStatusLine("whatsapp", "Recebendo mensagens do WhatsApp", FuncionamentoStatusTone.OK),
                FuncionamentoStatusLine("battery", "Bateria pode pausar o robô", FuncionamentoStatusTone.ATTENTION),
                FuncionamentoStatusLine("pending_replies", "1 resposta esperando para sair", FuncionamentoStatusTone.ATTENTION),
            ),
            lines,
        )
    }

    @Test
    fun `missing whatsapp prerequisites never claim robot is on or paused and point to Ligar o robo`() {
        val lines = buildFuncionamentoStatusLines(
            robot = activeRobot.copy(listenerConnected = false),
            outbox = cleanOutbox.copy(pending = 4L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("robot", "Robô desligado — falta configurar o WhatsApp", FuncionamentoStatusTone.ERROR),
            lines[0],
        )
        assertEquals(
            FuncionamentoStatusLine("whatsapp", "Não está recebendo — abra Ligar o robô", FuncionamentoStatusTone.ERROR),
            lines[1],
        )
        assertEquals(
            FuncionamentoStatusLine("pending_replies", "4 respostas esperando para sair", FuncionamentoStatusTone.ATTENTION),
            lines[3],
        )

        val pausedWithoutPrereqs = buildFuncionamentoStatusLines(
            robot = activeRobot.copy(paused = true, notificationPermission = false),
            outbox = cleanOutbox,
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("robot", "Robô desligado — falta configurar o WhatsApp", FuncionamentoStatusTone.ERROR),
            pausedWithoutPrereqs[0],
        )
        assertEquals(
            FuncionamentoStatusLine("whatsapp", "Não está recebendo — abra Ligar o robô", FuncionamentoStatusTone.ERROR),
            pausedWithoutPrereqs[1],
        )
    }

    @Test
    fun `unlicensed device shows Aparelho nao ativado and never shows green Recebendo mensagens`() {
        val unlicensedWithPermissions = buildFuncionamentoStatusLines(
            robot = activeRobot.copy(licensed = false, paused = false),
            outbox = cleanOutbox,
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("robot", "Aparelho não ativado", FuncionamentoStatusTone.ERROR),
            unlicensedWithPermissions[0],
        )
        assertEquals(
            FuncionamentoStatusLine("whatsapp", "Não está respondendo — ative o aparelho", FuncionamentoStatusTone.ERROR),
            unlicensedWithPermissions[1],
        )

        val unlicensedAndPaused = buildFuncionamentoStatusLines(
            robot = activeRobot.copy(licensed = false, paused = true),
            outbox = cleanOutbox,
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("robot", "Aparelho não ativado", FuncionamentoStatusTone.ERROR),
            unlicensedAndPaused[0],
        )
        assertEquals(
            FuncionamentoStatusLine("whatsapp", "Não está respondendo — ative o aparelho", FuncionamentoStatusTone.ERROR),
            unlicensedAndPaused[1],
        )

        val unlicensedWithoutPermissions = buildFuncionamentoStatusLines(
            robot = activeRobot.copy(licensed = false, paused = true, operationalConsent = false),
            outbox = cleanOutbox,
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("robot", "Aparelho não ativado", FuncionamentoStatusTone.ERROR),
            unlicensedWithoutPermissions[0],
        )
        assertEquals(
            FuncionamentoStatusLine("whatsapp", "Não está recebendo — abra Ligar o robô", FuncionamentoStatusTone.ERROR),
            unlicensedWithoutPermissions[1],
        )
    }

    @Test
    fun `loading and failed diagnostic states never claim everything is ok`() {
        val checking = buildFuncionamentoStatusLines(
            robot = null,
            outbox = null,
            batteryRestricted = null,
        )
        assertEquals(4, checking.size)
        assertTrue(checking.all { it.tone == FuncionamentoStatusTone.CHECKING })

        val failed = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = null,
            batteryRestricted = null,
            diagnosticFailed = true,
        )
        assertEquals(FuncionamentoStatusTone.ATTENTION, failed.first { it.id == "battery" }.tone)
        assertEquals(FuncionamentoStatusTone.ERROR, failed.first { it.id == "pending_replies" }.tone)
    }

    @Test
    fun `uncertain replies append an error line with singular and plural text`() {
        val one = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(uncertain = 1L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("uncertain_replies", "1 resposta precisa de conferência nas conversas", FuncionamentoStatusTone.ERROR),
            one.last(),
        )

        val many = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox.copy(uncertain = 3L),
            batteryRestricted = false,
        )
        assertEquals(
            FuncionamentoStatusLine("uncertain_replies", "3 respostas precisam de conferência nas conversas", FuncionamentoStatusTone.ERROR),
            many.last(),
        )
    }

    @Test
    fun `last reply timestamp is appended only when positive and formatted in the agenda timezone`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val epochMs = LocalDateTime.of(2026, 12, 16, 14, 32)
            .atZone(saoPaulo)
            .toInstant()
            .toEpochMilli()

        val withReply = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox,
            batteryRestricted = false,
            lastReplySentAtEpochMs = epochMs,
            zone = saoPaulo,
        )
        assertEquals(
            FuncionamentoStatusLine("last_reply", "Última resposta enviada às 14:32", FuncionamentoStatusTone.OK),
            withReply.last(),
        )

        val withoutReply = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox,
            batteryRestricted = false,
            lastReplySentAtEpochMs = 0L,
            zone = saoPaulo,
        )
        assertTrue(withoutReply.none { it.id == "last_reply" })
    }

    @Test
    fun `formatLastBackupLabel formats day month and time or returns null when absent`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val epochMs = LocalDateTime.of(2026, 12, 16, 14, 32)
            .atZone(saoPaulo)
            .toInstant()
            .toEpochMilli()

        assertEquals("Última cópia: 16/12 às 14:32", formatLastBackupLabel(epochMs, saoPaulo))
        assertNull(formatLastBackupLabel(null, saoPaulo))
        assertNull(formatLastBackupLabel(0L, saoPaulo))
    }

    @Test
    fun `missing WhatsApp Business shows install error instead of green Recebendo mensagens`() {
        for (paused in listOf(false, true)) {
            val lines = buildFuncionamentoStatusLines(
                robot = activeRobot.copy(paused = paused, whatsappBusinessInstalled = false),
                outbox = cleanOutbox,
                batteryRestricted = false,
            )
            assertEquals(
                FuncionamentoStatusLine("robot", "Robô desligado — falta o WhatsApp Business", FuncionamentoStatusTone.ERROR),
                lines[0],
            )
            assertEquals(
                FuncionamentoStatusLine("whatsapp", "Instale o WhatsApp Business para o robô responder", FuncionamentoStatusTone.ERROR),
                lines[1],
            )
        }
    }

    @Test
    fun `formatTimezoneSaveMessage formats zero, singular and plural adjusted all day blocks`() {
        assertEquals(
            "Fuso horário salvo.",
            formatTimezoneSaveMessage(0),
        )
        assertEquals(
            "Fuso horário salvo. 1 folga de dia inteiro foi ajustada para o novo fuso.",
            formatTimezoneSaveMessage(1),
        )
        assertEquals(
            "Fuso horário salvo. 3 folgas de dia inteiro foram ajustadas para o novo fuso.",
            formatTimezoneSaveMessage(3),
        )
    }

    @Test
    fun `unsupported android shows android 9 requirement error instead of active or receiving`() {
        for (paused in listOf(false, true)) {
            val lines = buildFuncionamentoStatusLines(
                robot = activeRobot.copy(paused = paused, androidSupported = false),
                outbox = cleanOutbox,
                batteryRestricted = false,
            )
            assertEquals(
                FuncionamentoStatusLine(
                    "robot",
                    "O robô precisa do Android 9 ou mais novo para responder. A agenda funciona normalmente.",
                    FuncionamentoStatusTone.ERROR,
                ),
                lines[0],
            )
            assertEquals(
                FuncionamentoStatusLine(
                    "whatsapp",
                    "Android 8 não permite resposta automática do robô",
                    FuncionamentoStatusTone.ERROR,
                ),
                lines[1],
            )
        }
    }

    @Test
    fun `dismissed confirmation warnings append an error line with singular and plural text`() {
        val one = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox,
            batteryRestricted = false,
            dismissedConfirmations = 1,
        )
        assertEquals(
            FuncionamentoStatusLine(
                "dismissed_confirmations",
                "1 confirmação gravada na agenda não foi enviada — confira no WhatsApp",
                FuncionamentoStatusTone.ERROR,
            ),
            one.last(),
        )

        val many = buildFuncionamentoStatusLines(
            robot = activeRobot,
            outbox = cleanOutbox,
            batteryRestricted = false,
            dismissedConfirmations = 2,
        )
        assertEquals(
            FuncionamentoStatusLine(
                "dismissed_confirmations",
                "2 confirmações gravadas na agenda não foram enviadas — confira no WhatsApp",
                FuncionamentoStatusTone.ERROR,
            ),
            many.last(),
        )
    }

    @Test
    fun `evaluateTimezoneChangeImpact counts only future confirmed appointments and formats singular and plural`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val rioBranco = ZoneId.of("America/Rio_Branco")
        fun at(day: Int, hour: Int, minute: Int = 0) =
            LocalDateTime.of(2031, 6, day, hour, minute).atZone(saoPaulo).toInstant().toEpochMilli()

        val now = at(10, 10, 0)
        val past = AppointmentEntity("a-past", "c1", "p1", "s1", at(10, 9, 0), at(10, 9, 30), "CONFIRMED")
        val exactNow = AppointmentEntity("a-now", "c1", "p1", "s1", now, at(10, 10, 30), "CONFIRMED")
        val cancelled = AppointmentEntity("a-canc", "c1", "p1", "s1", at(11, 14, 0), at(11, 14, 30), "CANCELLED")
        val futureOne = AppointmentEntity("a-f1", "c1", "p1", "s1", at(11, 15, 0), at(11, 15, 30), "CONFIRMED")
        val futureTwo = AppointmentEntity("a-f2", "c2", "p1", "s1", at(12, 16, 0), at(12, 16, 30), "CONFIRMED")
        val partialBlock = TimeBlockEntity("b-part", "p1", at(11, 17, 0), at(11, 18, 0), "Bloqueio manual")

        val single = evaluateTimezoneChangeImpact(
            oldZone = saoPaulo,
            newZone = rioBranco,
            appointments = listOf(past, exactNow, cancelled, futureOne),
            timeBlocks = listOf(partialBlock),
            nowEpochMs = now,
        )
        assertEquals(TimezoneChangeImpact(affectedAppointments = 1, affectedPartialBlocks = 1), single)
        assertTrue(single.requiresConfirmation)
        assertEquals(
            "1 horário já marcado vai aparecer com outra hora no app. Confira com o cliente.",
            timezoneChangeConfirmationMessage(single),
        )

        val plural = evaluateTimezoneChangeImpact(
            oldZone = saoPaulo,
            newZone = rioBranco,
            appointments = listOf(past, exactNow, cancelled, futureOne, futureTwo),
            timeBlocks = listOf(partialBlock),
            nowEpochMs = now,
        )
        assertEquals(TimezoneChangeImpact(affectedAppointments = 2, affectedPartialBlocks = 1), plural)
        assertEquals(
            "2 horários já marcados vão aparecer com outra hora no app. Confira com os clientes.",
            timezoneChangeConfirmationMessage(plural),
        )
    }

    @Test
    fun `evaluateTimezoneChangeImpact distinguishes future partial blocks from all-day and past blocks`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val noronha = ZoneId.of("America/Noronha")
        val day = LocalDate.of(2031, 8, 20)
        val now = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(saoPaulo).toInstant().toEpochMilli()

        val (singleAllDayStart, singleAllDayEnd) = scheduleBlockRange(day.plusDays(1), saoPaulo, allDay = true, start = 0, end = 0)
        val multiAllDayStart = day.plusDays(3).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
        val multiAllDayEnd = day.plusDays(6).atStartOfDay(saoPaulo).toInstant().toEpochMilli()
        val (pastPartialStart, pastPartialEnd) = scheduleBlockRange(day, saoPaulo, allDay = false, start = 8 * 60, end = 10 * 60)
        val (inProgressStart, inProgressEnd) = scheduleBlockRange(day, saoPaulo, allDay = false, start = 9 * 60, end = 12 * 60)
        val (morningPartialStart, morningPartialEnd) = scheduleBlockRange(day.plusDays(2), saoPaulo, allDay = false, start = 0, end = 12 * 60)
        val (afternoonPartialStart, afternoonPartialEnd) = scheduleBlockRange(day.plusDays(2), saoPaulo, allDay = false, start = 12 * 60, end = 24 * 60)

        val onlyAllDayAndPast = evaluateTimezoneChangeImpact(
            oldZone = saoPaulo,
            newZone = noronha,
            appointments = emptyList(),
            timeBlocks = listOf(
                TimeBlockEntity("b-all-1", "p1", singleAllDayStart, singleAllDayEnd, "Folga"),
                TimeBlockEntity("b-all-2", "p1", multiAllDayStart, multiAllDayEnd, "Férias"),
                TimeBlockEntity("b-past", "p1", pastPartialStart, pastPartialEnd, "Passado"),
            ),
            nowEpochMs = now,
        )
        assertFalse(onlyAllDayAndPast.requiresConfirmation)
        assertEquals(TimezoneChangeImpact(0, 0), onlyAllDayAndPast)

        val withPartials = evaluateTimezoneChangeImpact(
            oldZone = saoPaulo,
            newZone = noronha,
            appointments = emptyList(),
            timeBlocks = listOf(
                TimeBlockEntity("b-all-1", "p1", singleAllDayStart, singleAllDayEnd, "Folga"),
                TimeBlockEntity("b-now", "p1", inProgressStart, inProgressEnd, "Em andamento"),
                TimeBlockEntity("b-am", "p1", morningPartialStart, morningPartialEnd, "Manhã"),
                TimeBlockEntity("b-pm", "p1", afternoonPartialStart, afternoonPartialEnd, "Tarde"),
            ),
            nowEpochMs = now,
        )
        assertTrue(withPartials.requiresConfirmation)
        assertEquals(TimezoneChangeImpact(affectedAppointments = 0, affectedPartialBlocks = 3), withPartials)
        assertEquals(
            "Seus bloqueios de horário vão aparecer com outra hora no app.",
            timezoneChangeConfirmationMessage(withPartials),
        )
    }

    @Test
    fun `evaluateTimezoneChangeImpact skips confirmation when local time is unchanged across zones`() {
        val cuiaba = ZoneId.of("America/Cuiaba")
        val manaus = ZoneId.of("America/Manaus")
        val newYork = ZoneId.of("America/New_York")
        val now = LocalDateTime.of(2031, 1, 1, 8, 0).atZone(manaus).toInstant().toEpochMilli()

        val cuiabaStart = LocalDateTime.of(2031, 5, 10, 14, 0).atZone(cuiaba).toInstant().toEpochMilli()
        val cuiabaBlock = TimeBlockEntity("b1", "p1", cuiabaStart, cuiabaStart + 3_600_000L, "Parcial")
        val cuiabaAppt = AppointmentEntity("a1", "c1", "p1", "s1", cuiabaStart, cuiabaStart + 1_800_000L, "CONFIRMED")

        // Cuiabá e Manaus têm a mesma hora local (UTC-4): nada muda na tela, salva direto.
        assertFalse(
            evaluateTimezoneChangeImpact(
                oldZone = cuiaba,
                newZone = manaus,
                appointments = listOf(cuiabaAppt),
                timeBlocks = listOf(cuiabaBlock),
                nowEpochMs = now,
            ).requiresConfirmation,
        )

        // Mesmo fuso nunca exige confirmação.
        assertFalse(
            evaluateTimezoneChangeImpact(
                oldZone = cuiaba,
                newZone = cuiaba,
                appointments = listOf(cuiabaAppt),
                timeBlocks = listOf(cuiabaBlock),
                nowEpochMs = now,
            ).requiresConfirmation,
        )

        // Em fuso com horário de verão: julho (UTC-4) coincide com Manaus e não conta; janeiro (UTC-5) muda e conta.
        val winterNyStart = LocalDateTime.of(2031, 1, 15, 10, 0).atZone(newYork).toInstant().toEpochMilli()
        val summerNyStart = LocalDateTime.of(2031, 7, 15, 10, 0).atZone(newYork).toInstant().toEpochMilli()
        val dstImpact = evaluateTimezoneChangeImpact(
            oldZone = newYork,
            newZone = manaus,
            appointments = listOf(
                AppointmentEntity("a-jan", "c1", "p1", "s1", winterNyStart, winterNyStart + 1_800_000L, "CONFIRMED"),
                AppointmentEntity("a-jul", "c2", "p1", "s1", summerNyStart, summerNyStart + 1_800_000L, "CONFIRMED"),
            ),
            timeBlocks = emptyList(),
            nowEpochMs = now,
        )
        assertEquals(TimezoneChangeImpact(affectedAppointments = 1, affectedPartialBlocks = 0), dstImpact)
    }

    @Test
    fun `resolveBrazilTimezoneOptionId picks exact list option, falls back by UTC offset now, and returns null without match`() {
        val winter = Instant.parse("2026-01-15T12:00:00Z")
        val summer = Instant.parse("2026-07-15T12:00:00Z")

        // Os 5 fusos oferecidos na tela mantêm a escolha exata (Manaus não cai em Cuiabá).
        assertEquals("America/Sao_Paulo", resolveBrazilTimezoneOptionId(ZoneId.of("America/Sao_Paulo"), winter))
        assertEquals("America/Cuiaba", resolveBrazilTimezoneOptionId(ZoneId.of("America/Cuiaba"), winter))
        assertEquals("America/Manaus", resolveBrazilTimezoneOptionId(ZoneId.of("America/Manaus"), winter))
        assertEquals("America/Rio_Branco", resolveBrazilTimezoneOptionId(ZoneId.of("America/Rio_Branco"), winter))
        assertEquals("America/Noronha", resolveBrazilTimezoneOptionId(ZoneId.of("America/Noronha"), winter))

        // Fusos brasileiros fora das 5 opções escolhem a opção da lista com a mesma diferença de UTC agora.
        assertEquals("America/Cuiaba", resolveBrazilTimezoneOptionId(ZoneId.of("America/Campo_Grande"), winter))
        assertEquals("America/Manaus", resolveBrazilTimezoneOptionId(ZoneId.of("America/Porto_Velho"), winter))
        assertEquals("America/Manaus", resolveBrazilTimezoneOptionId(ZoneId.of("America/Boa_Vista"), winter))
        assertEquals("America/Sao_Paulo", resolveBrazilTimezoneOptionId(ZoneId.of("America/Recife"), winter))
        assertEquals("America/Sao_Paulo", resolveBrazilTimezoneOptionId(ZoneId.of("America/Fortaleza"), winter))
        assertEquals("America/Rio_Branco", resolveBrazilTimezoneOptionId(ZoneId.of("America/Eirunepe"), winter))
        assertEquals("America/Noronha", resolveBrazilTimezoneOptionId(ZoneId.of("Brazil/DeNoronha"), winter))

        // Fuso de fora do Brasil não grava nada, mesmo com a mesma diferença de UTC de um fuso daqui.
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("America/New_York"), winter))
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("America/New_York"), summer))
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("America/Argentina/Buenos_Aires"), winter))
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("UTC"), winter))
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("Europe/Lisbon"), winter))
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("Asia/Tokyo"), winter))
        assertNull(resolveBrazilTimezoneOptionId(ZoneId.of("America/Los_Angeles"), winter))
    }

    @Test
    fun `hasBrazilianTimezoneMismatch flags offset difference only for Brazilian device timezones`() {
        val winter = Instant.parse("2026-01-15T12:00:00Z")
        val summer = Instant.parse("2026-07-15T12:00:00Z")
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val manaus = ZoneId.of("America/Manaus")

        // Divergências dentro do Brasil devem avisar.
        assertTrue(hasBrazilianTimezoneMismatch(saoPaulo, manaus, winter))
        assertTrue(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Cuiaba"), winter))
        assertTrue(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Rio_Branco"), winter))
        assertTrue(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Noronha"), winter))
        assertTrue(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Porto_Velho"), winter))
        assertTrue(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Eirunepe"), winter))
        assertTrue(hasBrazilianTimezoneMismatch(manaus, saoPaulo, winter))

        // Mesmo offset de UTC agora (mesmo com IDs diferentes) não gera aviso.
        assertFalse(hasBrazilianTimezoneMismatch(manaus, ZoneId.of("America/Cuiaba"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(manaus, ZoneId.of("America/Campo_Grande"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(manaus, ZoneId.of("America/Porto_Velho"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Recife"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Bahia"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("Brazil/East"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(ZoneId.of("America/Rio_Branco"), ZoneId.of("America/Eirunepe"), winter))

        // Viagem para fora do Brasil nunca mostra o aviso, mesmo com diferença de UTC igual a outro fuso do Brasil.
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("UTC"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("Europe/Lisbon"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("Asia/Tokyo"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/New_York"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/New_York"), summer))
        assertFalse(hasBrazilianTimezoneMismatch(saoPaulo, ZoneId.of("America/Bogota"), winter))
        assertFalse(hasBrazilianTimezoneMismatch(manaus, ZoneId.of("America/Argentina/Buenos_Aires"), winter))
    }
}
