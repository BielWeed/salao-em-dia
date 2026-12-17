package com.barberflow.app.instalacao

import org.junit.Assert.*
import org.junit.Test

class NotificationAccessGuideTest {

    @Test
    fun `notificationAccessProblem covers all permission and connection combinations`() {
        assertEquals(NotificationAccessProblem.PERMISSION_MISSING, notificationAccessProblem(permission = false, connected = false))
        assertEquals(NotificationAccessProblem.PERMISSION_MISSING, notificationAccessProblem(permission = false, connected = true))
        assertEquals(NotificationAccessProblem.DISCONNECTED, notificationAccessProblem(permission = true, connected = false))
        assertEquals(NotificationAccessProblem.NONE, notificationAccessProblem(permission = true, connected = true))
    }

    @Test
    fun `permission missing includes restricted settings steps only from sdk 33`() {
        assertEquals("Como liberar as notificações", notificationAccessTitle(NotificationAccessProblem.PERMISSION_MISSING))

        val steps33 = notificationAccessSteps(NotificationAccessProblem.PERMISSION_MISSING, sdkInt = 33)
        assertEquals(4, steps33.size)
        assertTrue(steps33.any { it.contains("Permitir configurações restritas") })

        val steps32 = notificationAccessSteps(NotificationAccessProblem.PERMISSION_MISSING, sdkInt = 32)
        assertEquals(1, steps32.size)
        assertTrue(steps32.none { it.contains("restritas", ignoreCase = true) })
    }

    @Test
    fun `disconnected instructs toggling Salao em Dia off and on`() {
        assertEquals("Como religar o serviço", notificationAccessTitle(NotificationAccessProblem.DISCONNECTED))

        val steps = notificationAccessSteps(NotificationAccessProblem.DISCONNECTED, sdkInt = 34)
        assertEquals(3, steps.size)
        assertTrue(steps[1].startsWith("Desligue o Salão em Dia"))
    }

    @Test
    fun `none returns empty steps and empty title`() {
        assertEquals("", notificationAccessTitle(NotificationAccessProblem.NONE))
        assertTrue(notificationAccessSteps(NotificationAccessProblem.NONE, sdkInt = 33).isEmpty())
        assertTrue(notificationAccessSteps(NotificationAccessProblem.NONE, sdkInt = 32).isEmpty())
    }

    @Test
    fun `no step for any problem tells user to close and reopen the app`() {
        for (problem in NotificationAccessProblem.entries) {
            for (sdk in listOf(28, 32, 33, 35)) {
                val steps = notificationAccessSteps(problem, sdkInt = sdk)
                assertTrue(
                    "Nenhum passo de $problem (sdk $sdk) deve mencionar 'feche e abra'",
                    steps.none { it.contains("feche e abra", ignoreCase = true) },
                )
            }
        }
    }
}
