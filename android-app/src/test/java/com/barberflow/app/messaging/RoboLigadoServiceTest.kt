package com.barberflow.app.messaging

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * O modo "robô ligado" (spec B). O risco: um serviço em primeiro plano que não chama startForeground a tempo MATA O
 * PROCESSO INTEIRO, e com ele o robô. Por isso o teste que importa é o da ordem.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoboLigadoServiceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalLicense = robotLicenseProvider
    private val originalForeground = RoboLigadoService.foregroundStarter
    private val originalBackground = RoboLigadoService.background

    @Before fun configured() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        KeepAlive.enabled = { true }
        robotLicenseProvider = { true }
        RoboLigadoService.background = { it.run() }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        robotLicenseProvider = originalLicense
        RoboLigadoService.foregroundStarter = originalForeground
        RoboLigadoService.background = originalBackground
    }

    private fun service(): Service = Robolectric.buildService(RoboLigadoService::class.java).create().get()

    // ---------- o serviço ----------

    @Test fun `startForeground is called with the specialUse type and the service is sticky`() {
        val service = service()
        val result = service.onStartCommand(Intent(), 0, 1)
        assertEquals(Service.START_STICKY, result)
        assertEquals(RoboLigadoService.NOTIFICATION_ID, shadowOf(service).lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
        assertFalse("segue de pé: está configurado e com licença", shadowOf(service).isStoppedBySelf)
    }

    @Test fun `notification is silent, minimal importance, fixed text, and its id is not the alert id`() {
        val service = service()
        service.onStartCommand(Intent(), 0, 1)
        val notification: Notification = requireNotNull(shadowOf(service).lastForegroundNotification)
        assertEquals("robo_ligado", notification.channelId)
        assertEquals("Mantém o robô do WhatsApp pronto para responder.", RoboLigadoService.TEXT)
        assertEquals(RoboLigadoService.TEXT, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val channel = requireNotNull(manager.getNotificationChannel("robo_ligado"))
        assertEquals(NotificationManager.IMPORTANCE_MIN, channel.importance)
        assertNotEquals("o aviso do dono é outra notificação", RobotAlerts.NOTIFICATION_ID, RoboLigadoService.NOTIFICATION_ID)
    }

    @Test fun `startForeground is the FIRST thing, before any check of settings or license`() {
        val order = mutableListOf<String>()
        RoboLigadoService.foregroundStarter = { svc, id, notification, type ->
            order += "startForeground"
            androidx.core.app.ServiceCompat.startForeground(svc, id, notification, type)
        }
        robotLicenseProvider = { order += "licença"; true }
        service().onStartCommand(Intent(), 0, 1)
        assertEquals("startForeground", order.first())
        assertEquals(1, order.count { it == "startForeground" })
    }

    @Test fun `even when it is going to quit, startForeground is still called first`() {
        // O pior caso do prazo de 5 s: o app foi desconfigurado entre pedir o serviço e o serviço subir.
        MessagingSettings(context).clearLocalData()
        val order = mutableListOf<String>()
        RoboLigadoService.foregroundStarter = { svc, id, notification, type ->
            order += "startForeground"
            androidx.core.app.ServiceCompat.startForeground(svc, id, notification, type)
        }
        val service = service()
        service.onStartCommand(Intent(), 0, 1)
        assertEquals(listOf("startForeground"), order)
        assertTrue("depois de cumprir o prazo, para sozinho", shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
    }

    @Test fun `works without the POST_NOTIFICATIONS permission`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = service()
        val result = service.onStartCommand(Intent(), 0, 1)
        assertEquals(Service.START_STICKY, result)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test fun `a background start exception is swallowed, recorded for the next app open, and the service gives up`() {
        val failures = listOf(
            ForegroundServiceStartNotAllowedException("app em segundo plano"),
            SecurityException("sem permissão do tipo"),
            IllegalStateException("não pode agora"),
        )
        for (failure in failures) {
            RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw failure }
            val service = service()
            val result = service.onStartCommand(Intent(), 0, 1)
            assertEquals("${failure.javaClass.simpleName}: não tenta de novo sozinho", Service.START_NOT_STICKY, result)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertNotNull(RobotWatchState(context).keepAliveFailure)
            RobotWatchState(context).clearKeepAliveFailure()
        }
    }

    @Test fun `stops itself right after startForeground when the license is gone`() {
        robotLicenseProvider = { false }
        var entered = 0
        RoboLigadoService.foregroundStarter = { svc, id, notification, type ->
            entered++
            androidx.core.app.ServiceCompat.startForeground(svc, id, notification, type)
        }
        val service = service()
        service.onStartCommand(Intent(), 0, 1)
        assertEquals("entrou em primeiro plano antes de sair", 1, entered)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(shadowOf(service).isForegroundStopped)
    }

    @Test fun `keeps running while the robot is paused`() {
        MessagingSettings(context).paused = true
        val service = service()
        service.onStartCommand(Intent(), 0, 1)
        assertFalse("o modo roda mesmo pausado", shadowOf(service).isStoppedBySelf)
    }

    // ---------- KeepAlive: o único ponto de chamada ----------

    private fun recordStarts(): MutableList<Intent> {
        val starts = mutableListOf<Intent>()
        KeepAlive.starter = { _, intent -> starts += intent }
        return starts
    }

    @Test fun `start does nothing when the flag is off - the Play version`() {
        KeepAlive.enabled = { false }
        val starts = recordStarts()
        KeepAlive.start(context)
        assertTrue(starts.isEmpty())
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
    }

    @Test fun `start does nothing when the robot was never configured`() {
        MessagingSettings(context).clearLocalData()
        val starts = recordStarts()
        KeepAlive.start(context)
        assertTrue(starts.isEmpty())
    }

    @Test fun `start requests RoboLigadoService when configured`() {
        val starts = recordStarts()
        KeepAlive.start(context)
        assertEquals(1, starts.size)
        assertEquals(RoboLigadoService::class.java.name, starts.single().component!!.className)
    }

    @Test fun `the real starter starts the service as a foreground service`() {
        KeepAlive.start(context)
        val started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
        assertEquals(RoboLigadoService::class.java.name, started.component!!.className)
    }

    @Test fun `start swallows a background start exception and records a diagnostic for the next app open`() {
        for (failure in listOf<RuntimeException>(
            ForegroundServiceStartNotAllowedException("background"),
            IllegalStateException("not allowed"),
            SecurityException("denied"),
        )) {
            KeepAlive.starter = { _, _ -> throw failure }
            KeepAlive.start(context) // não pode lançar
            val state = RobotWatchState(context)
            assertNotNull(state.keepAliveFailure)
            assertTrue(state.keepAliveFailure!!.contains(failure.javaClass.simpleName))
            assertTrue(state.keepAliveFailureAt > 0L)
        }
        // A próxima abertura tenta de novo e, dando certo, apaga o diagnóstico.
        KeepAlive.starter = { _, _ -> }
        KeepAlive.start(context)
        assertNull(RobotWatchState(context).keepAliveFailure)
    }

    @Test fun `stop stops the service and respects the flag`() {
        KeepAlive.stop(context)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
        shadowOf(RuntimeEnvironment.getApplication()).clearStartedServices()

        KeepAlive.enabled = { false }
        KeepAlive.stop(context)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `reconcile starts when configured and licensed and stops when the license ends`() {
        val starts = recordStarts()
        KeepAlive.reconcile(context)
        assertEquals(1, starts.size)

        robotLicenseProvider = { false }
        KeepAlive.reconcile(context)
        assertEquals("sem licença não inicia de novo", 1, starts.size)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `robotShouldRun needs consent and an active license`() {
        assertTrue(robotShouldRun(context))
        robotLicenseProvider = { false }
        assertFalse(robotShouldRun(context))
        robotLicenseProvider = { true }
        MessagingSettings(context).clearLocalData()
        assertFalse(robotShouldRun(context))
    }
}
