package com.barberflow.app.instalacao

import com.barberflow.app.diagnostics.DiagnosticOutboxCounts
import com.barberflow.app.messaging.RobotStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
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
            "Fuso horário salvo. Instantes dos agendamentos foram preservados.",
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
}
