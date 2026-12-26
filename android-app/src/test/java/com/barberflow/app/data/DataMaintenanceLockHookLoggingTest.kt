package com.barberflow.app.data

import android.util.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DataMaintenanceLockHookLoggingTest {

    @Test
    fun `notifyMaintenanceReset logs warning without exception message and runs subsequent hooks`() {
        ShadowLog.clear()
        val calls = mutableListOf<String>()
        val failingHook: () -> Unit = {
            calls += "failing"
            throw IllegalStateException("segredo-cliente-123")
        }
        val nextHook: () -> Unit = {
            calls += "next"
        }
        DataMaintenanceLock.addMaintenanceHook(failingHook)
        DataMaintenanceLock.addMaintenanceHook(nextHook)
        try {
            DataMaintenanceLock.notifyMaintenanceReset()
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(failingHook)
            DataMaintenanceLock.removeMaintenanceHook(nextHook)
        }

        assertEquals(setOf("failing", "next"), calls.toSet())
        assertEquals(2, calls.size)
        val warnings = ShadowLog.getLogsForTag("BarberFlow").filter { it.type == Log.WARN }
        assertTrue(
            "Esperava aviso com nome da classe da exceção; logs=$warnings",
            warnings.any { it.msg == "maintenance reset hook failed: IllegalStateException" },
        )
        assertTrue(
            "Log não pode vazar a mensagem da exceção (PII)",
            warnings.none { it.msg.orEmpty().contains("segredo-cliente-123") },
        )
    }

    @Test
    fun `notifyMaintenanceReset handles multiple failing hooks and keeps notifying healthy hooks`() {
        ShadowLog.clear()
        var healthyRan = 0
        val badOne: () -> Unit = { throw IllegalArgumentException("nao-logar-1") }
        val badTwo: () -> Unit = { throw NullPointerException("nao-logar-2") }
        val healthy: () -> Unit = { healthyRan += 1 }
        DataMaintenanceLock.addMaintenanceHook(badOne)
        DataMaintenanceLock.addMaintenanceHook(badTwo)
        DataMaintenanceLock.addMaintenanceHook(healthy)
        try {
            DataMaintenanceLock.notifyMaintenanceReset()
        } finally {
            DataMaintenanceLock.removeMaintenanceHook(badOne)
            DataMaintenanceLock.removeMaintenanceHook(badTwo)
            DataMaintenanceLock.removeMaintenanceHook(healthy)
        }

        assertEquals(1, healthyRan)
        val messages = ShadowLog.getLogsForTag("BarberFlow")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue(messages.contains("maintenance reset hook failed: IllegalArgumentException"))
        assertTrue(messages.contains("maintenance reset hook failed: NullPointerException"))
        assertTrue(messages.none { it.contains("nao-logar") })
    }
}
