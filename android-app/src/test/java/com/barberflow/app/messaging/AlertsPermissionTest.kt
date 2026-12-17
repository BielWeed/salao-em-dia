package com.barberflow.app.messaging

import org.junit.Assert.assertEquals
import org.junit.Test

/** Quando o app ainda pode PERGUNTAR a permissão de avisos e quando só resta abrir a configuração do celular (spec A). */
class AlertsPermissionTest {
    private fun action(
        sdk: Int = 34,
        enabled: Boolean = false,
        granted: Boolean = false,
        requests: Int = 0,
        rationale: Boolean = false,
    ) = alertsActionFor(sdk, enabled, granted, requests, rationale)

    @Test fun `already enabled needs nothing`() {
        assertEquals(AlertsAction.NONE, action(enabled = true, granted = true))
    }

    @Test fun `Android 13 plus never asked can ask`() {
        assertEquals(AlertsAction.ASK, action(requests = 0))
    }

    @Test fun `Android 13 plus denied once can ask again because the system still shows the dialog`() {
        assertEquals(AlertsAction.ASK, action(requests = 1, rationale = true))
    }

    @Test fun `Android 13 plus asked and the system will not show the dialog again opens the settings`() {
        assertEquals(AlertsAction.OPEN_SETTINGS, action(requests = 1, rationale = false))
        assertEquals(AlertsAction.OPEN_SETTINGS, action(requests = 2, rationale = false))
    }

    @Test fun `permission granted but notifications blocked in the system opens the settings`() {
        assertEquals(AlertsAction.OPEN_SETTINGS, action(enabled = false, granted = true))
    }

    @Test fun `before Android 13 there is no dialog to ask - only the settings`() {
        assertEquals(AlertsAction.OPEN_SETTINGS, action(sdk = 30, granted = true))
        assertEquals(AlertsAction.OPEN_SETTINGS, action(sdk = 26, requests = 0))
    }
}
