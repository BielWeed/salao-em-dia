package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Os "extras" do robô (aviso na bandeja, modo "robô ligado", vigia) acompanham a vida do robô:
 * apagar os dados locais ou restaurar uma cópia os desliga na hora (Gemini 10) e abrir/voltar ao app
 * os religa (Gemini 11).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotExtrasLifecycleTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java)).scheduledAlarms
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalLicense = robotLicenseProvider
    private val starts = mutableListOf<Intent>()

    private fun alert(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)

    @Before fun configured() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        KeepAlive.enabled = { true }
        starts.clear()
        KeepAlive.starter = { _, intent -> starts += intent }
        robotLicenseProvider = { true }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        robotLicenseProvider = originalLicense
    }

    @Test fun `erasing or restoring leaves no stop alert, no keep-alive service and no watchdog behind`() {
        RobotWatchdog.arm(context)
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.FALHAS))
        assertEquals(1, alarms.size)

        stopRobotExtras(context)

        assertNull("o aviso de parada sumiu", alert())
        assertNull(RobotWatchState(context).activeAlertKind)
        assertTrue("o vigia foi cancelado", alarms.isEmpty())
        assertNotNull("o modo robô ligado foi parado", shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `it is safe to call with nothing running and with the flag off`() {
        stopRobotExtras(context)
        KeepAlive.enabled = { false }
        stopRobotExtras(context)
        assertNull(alert())
    }

    @Test fun `opening or returning to the app re-arms the watchdog and asks for the keep-alive again`() {
        assertTrue(alarms.isEmpty())
        reconcileRobotExtras(context)
        assertEquals("o vigia foi armado", 1, alarms.size)
        assertEquals("o modo robô ligado foi pedido de novo", 1, starts.size)
    }

    @Test fun `returning to the app with an alarm already scheduled does not push it back, and a dead license stops the service`() {
        reconcileRobotExtras(context)
        val first = alarms.single().triggerAtTime
        reconcileRobotExtras(context)
        assertEquals(first, alarms.single().triggerAtTime)

        KeepAlive.resetPendingForTest() // o serviço subiu e entrou em primeiro plano
        robotLicenseProvider = { false }
        reconcileRobotExtras(context)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `it does nothing for a robot that was never configured`() {
        MessagingSettings(context).clearLocalData()
        reconcileRobotExtras(context)
        assertTrue(alarms.isEmpty())
        assertTrue(starts.isEmpty())
        assertFalse(RobotAlerts(context).hasActiveAlert())
    }
}
