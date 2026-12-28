package com.barberflow.app.instalacao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class FriendlyRobotDiagnosticTest {
    @Test
    fun `translates unsafe metadata notification message to plain language`() {
        assertEquals(
            "Chegou uma mensagem que o robô não conseguiu identificar com segurança, então ele não respondeu.",
            friendlyRobotDiagnostic("Notificação sem metadados seguros; nenhum agendamento processado."),
        )
    }

    @Test
    fun `translates operational send and failure diagnostics to plain language`() {
        assertEquals(
            "O robô respondeu à última mensagem.",
            friendlyRobotDiagnostic("Resposta encaminhada à ação Android; entrega não confirmada."),
        )
        assertEquals(
            "O robô tentou responder e não conseguiu. Confira a conversa no WhatsApp.",
            friendlyRobotDiagnostic("Resposta não concluída; confira a conversa. Nenhum reenvio incerto será feito."),
        )
        assertEquals(
            "O robô parou depois de três tentativas sem sucesso. Confira as notificações e as conversas.",
            friendlyRobotDiagnostic("Automação pausada após três falhas. Confira notificações e conversas."),
        )
    }

    @Test
    fun `translates default Nenhum evento and blank text to friendly empty notice`() {
        assertEquals("Nenhum aviso até agora.", friendlyRobotDiagnostic("Nenhum evento"))
        assertEquals("Nenhum aviso até agora.", friendlyRobotDiagnostic("  Nenhum evento  "))
        assertEquals("Nenhum aviso até agora.", friendlyRobotDiagnostic(""))
        assertEquals("Nenhum aviso até agora.", friendlyRobotDiagnostic("   "))
    }

    @Test
    fun `translates technical queue and notification service diagnostics to plain language`() {
        val pausedQueueExpected =
            "O robô parou por uma falha interna ao ler as mensagens. Confira as conversas no WhatsApp e ligue o robô de novo."
        assertEquals(
            pausedQueueExpected,
            friendlyRobotDiagnostic("Pausado: fila operacional indisponível."),
        )
        assertEquals(
            pausedQueueExpected,
            friendlyRobotDiagnostic("Pausado: fila de eventos indisponível ou cheia."),
        )
        assertEquals(
            "Muitas mensagens ao mesmo tempo; o robô vai avaliar as novas em instantes.",
            friendlyRobotDiagnostic("Fila operacional momentaneamente cheia; novas mensagens serão reavaliadas."),
        )
        assertEquals(
            "O Android não entregou as notificações agora. Confira se o acesso às notificações continua ligado.",
            friendlyRobotDiagnostic("Notificações do Android indisponíveis no momento."),
        )
        assertEquals(
            "Chegou uma notificação fora do padrão do WhatsApp e o robô ignorou por segurança.",
            friendlyRobotDiagnostic("Notificação inválida; conteúdo ignorado."),
        )
    }

    @Test
    fun `keeps other diagnostic messages unchanged`() {
        val hourlyLimit = "Muitas respostas em pouco tempo; robô pausado por segurança."
        assertEquals(hourlyLimit, friendlyRobotDiagnostic(hourlyLimit))

        val custom = "Outro aviso qualquer"
        assertEquals(custom, friendlyRobotDiagnostic(custom))
    }

    @Test
    fun `formatRobotDiagnosticTime formats today yesterday older dates and respects timezone`() {
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val utc = ZoneId.of("UTC")
        fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: ZoneId = saoPaulo): Long =
            LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

        val now = epoch(2026, 12, 16, 15, 0)

        assertNull(formatRobotDiagnosticTime(nowEpochMs = now, atEpochMs = 0L, zone = saoPaulo))
        assertNull(formatRobotDiagnosticTime(nowEpochMs = now, atEpochMs = -1_000L, zone = saoPaulo))

        assertEquals(
            "09:05",
            formatRobotDiagnosticTime(nowEpochMs = now, atEpochMs = epoch(2026, 12, 16, 9, 5), zone = saoPaulo),
        )
        assertEquals(
            "Ontem às 23:40",
            formatRobotDiagnosticTime(nowEpochMs = now, atEpochMs = epoch(2026, 12, 15, 23, 40), zone = saoPaulo),
        )
        assertEquals(
            "14/12 às 08:15",
            formatRobotDiagnosticTime(nowEpochMs = now, atEpochMs = epoch(2026, 12, 14, 8, 15), zone = saoPaulo),
        )

        // Virada de ano: 31/12 é "Ontem" quando hoje é 01/01.
        assertEquals(
            "Ontem às 23:55",
            formatRobotDiagnosticTime(
                nowEpochMs = epoch(2027, 1, 1, 0, 10),
                atEpochMs = epoch(2026, 12, 31, 23, 55),
                zone = saoPaulo,
            ),
        )

        // Mesmo instante UTC cai em dias diferentes conforme o ZoneId.
        val crossDayAt = Instant.parse("2026-12-16T01:30:00Z").toEpochMilli()
        val crossDayNow = Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()
        assertEquals(
            "01:30",
            formatRobotDiagnosticTime(nowEpochMs = crossDayNow, atEpochMs = crossDayAt, zone = utc),
        )
        assertEquals(
            "Ontem às 22:30",
            formatRobotDiagnosticTime(nowEpochMs = crossDayNow, atEpochMs = crossDayAt, zone = saoPaulo),
        )
    }
}
