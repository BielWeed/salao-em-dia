package com.barberflow.app.instalacao

import org.junit.Assert.assertEquals
import org.junit.Test

class FriendlyRobotDiagnosticTest {
    @Test
    fun `translates unsafe metadata notification message to plain language`() {
        assertEquals(
            "Chegou uma mensagem que o robô não conseguiu identificar com segurança, então ele não respondeu.",
            friendlyRobotDiagnostic("Notificação sem metadados seguros; nenhum agendamento processado."),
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
    fun `keeps other diagnostic messages unchanged`() {
        val queueFull = "Fila operacional momentaneamente cheia; novas mensagens serão reavaliadas."
        assertEquals(queueFull, friendlyRobotDiagnostic(queueFull))

        val hourlyLimit = "Muitas respostas em pouco tempo; robô pausado por segurança."
        assertEquals(hourlyLimit, friendlyRobotDiagnostic(hourlyLimit))

        val custom = "Outro aviso qualquer"
        assertEquals(custom, friendlyRobotDiagnostic(custom))
    }
}
