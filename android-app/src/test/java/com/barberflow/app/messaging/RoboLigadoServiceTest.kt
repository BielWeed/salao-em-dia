package com.barberflow.app.messaging

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.MissingForegroundServiceTypeException
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStorageException
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.licensing.LicenseVerifier
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.shadows.ShadowLog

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
    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalStopper = RoboLigadoService.stopper
    private val originalClock = KeepAlive.clock

    @Before fun configured() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        KeepAlive.enabled = { true }
        robotLicenseProvider = { true }
        RoboLigadoService.background = { it.run() }
        WhatsAppNotificationService.background = { it.run() }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        robotLicenseProvider = originalLicense
        RoboLigadoService.foregroundStarter = originalForeground
        RoboLigadoService.background = originalBackground
        WhatsAppNotificationService.background = originalListenerBackground
        RoboLigadoService.stopper = originalStopper
        KeepAlive.clock = originalClock
        KeepAlive.resetPendingForTest()
        RoboLigadoService.setRunningForTest(false)
        RobotWatchdog.cancel(context)
        ActivationRuntime.resetForTest()
        AppDatabase.resetForTest()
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
        assertFalse("robo_ligado deve continuar sem vibrar", channel.shouldVibrate())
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

    // ---------- parar sem derrubar um início mais novo (Opus 3 / Gemini 5) ----------

    @Test fun `the self-stop after the license check uses the startId of the start that asked for the check`() {
        robotLicenseProvider = { false }
        val seen = mutableListOf<Int>()
        RoboLigadoService.stopper = { _, startId -> seen += startId; true }
        val service = service()
        service.onStartCommand(Intent(), 0, 7)
        assertEquals("stopSelfResult(startId), nunca stopSelf() cego", listOf(7), seen)
        assertTrue("parou mesmo: tira o primeiro plano", shadowOf(service).isForegroundStopped)
    }

    @Test fun `when a newer start already arrived the old check neither stops the service nor drops its foreground`() {
        robotLicenseProvider = { false }
        RoboLigadoService.stopper = { _, _ -> false } // o Android diz: há um início mais novo na fila
        val service = service()
        service.onStartCommand(Intent(), 0, 1)
        assertFalse("o início novo não pode ser derrubado", shadowOf(service).isStoppedBySelf)
        assertFalse("nem perder o primeiro plano que ele acabou de pedir", shadowOf(service).isForegroundStopped)
    }

    @Test fun `a refused startForeground also gives up through the startId`() {
        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("não pode agora") }
        val seen = mutableListOf<Int>()
        RoboLigadoService.stopper = { _, startId -> seen += startId; true }
        val result = service().onStartCommand(Intent(), 0, 3)
        assertEquals(Service.START_NOT_STICKY, result)
        assertEquals(listOf(3), seen)
    }

    @Test fun `with the default stopper the service really stops itself when the license is gone`() {
        robotLicenseProvider = { false }
        val service = service()
        service.onStartCommand(Intent(), 0, 5)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    // ---------- parar enquanto um início está pendente (Gemini 5-A) ----------

    @Test fun `stop does not call stopService while a start is still waiting for startForeground, and the service stops itself later`() {
        val starts = recordStarts()
        KeepAlive.start(context)
        assertTrue(KeepAlive.isStartPending())

        robotLicenseProvider = { false } // a licença acabou entre pedir e o serviço subir
        KeepAlive.stop(context)
        assertNull("stopService antes do startForeground derruba o processo no Android 10 e 11", shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)

        val service = service()
        service.onStartCommand(starts.single(), 0, 1)
        assertFalse("o serviço entrou em primeiro plano: não há mais início pendente", KeepAlive.isStartPending())
        assertTrue("e ele mesmo se desliga porque a licença acabou", shadowOf(service).isStoppedBySelf)
    }

    @Test fun `stop works again once the service entered foreground`() {
        val starts = recordStarts()
        KeepAlive.start(context)
        service().onStartCommand(starts.single(), 0, 1)
        KeepAlive.stop(context)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `a start that was refused leaves nothing pending, and a pending mark does not live forever`() {
        KeepAlive.starter = { _, _ -> throw IllegalStateException("recusado") }
        KeepAlive.start(context)
        assertFalse(KeepAlive.isStartPending())
        KeepAlive.stop(context)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
        shadowOf(RuntimeEnvironment.getApplication()).clearStartedServices()

        var now = 1_000_000L
        KeepAlive.clock = { now }
        recordStarts()
        KeepAlive.start(context)
        assertTrue(KeepAlive.isStartPending())
        now += 60_000L // o serviço nunca subiu (processo morto no meio): a marca vence
        assertFalse(KeepAlive.isStartPending())
        KeepAlive.stop(context)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    // ---------- licença ilegível não é licença acabada (Gemini 4) ----------

    private class UnreadableStore : ActivationStore {
        override fun read(): String? = throw ActivationStorageException()
        override fun write(value: String) = throw ActivationStorageException()
        override fun clear() = throw ActivationStorageException()
    }

    private class EmptyStore : ActivationStore {
        override fun read(): String? = null
        override fun write(value: String) = Unit
        override fun clear() = Unit
    }

    @Test fun `a storage read failure counts as unreadable, so the watchdog is not shut down`() {
        ActivationRuntime.setForTest(ActivationController(UnreadableStore(), LicenseVerifier(emptyMap())) { UUID.randomUUID() })
        assertTrue("falha de leitura transitória não pode desligar o vigia", readLicenseFromActivation(context))
    }

    @Test fun `a device without an identifier counts as unreadable too`() {
        ActivationRuntime.setForTest(ActivationController(EmptyStore(), LicenseVerifier(emptyMap())) { null })
        assertTrue(readLicenseFromActivation(context))
    }

    @Test fun `a license that was read and is not there or not valid still shuts things down`() {
        ActivationRuntime.setForTest(ActivationController(EmptyStore(), LicenseVerifier(emptyMap())) { UUID.randomUUID() })
        assertFalse("nunca ativado: sem licença", readLicenseFromActivation(context))
    }

    @Test fun `the watchdog survives a storage read failure instead of cancelling itself`() {
        ActivationRuntime.setForTest(ActivationController(UnreadableStore(), LicenseVerifier(emptyMap())) { UUID.randomUUID() })
        robotLicenseProvider = ::readLicenseFromActivation
        val alarmsBefore = shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.size
        RobotWatchdog.run(context)
        assertEquals("rearmou: o vigia continua vivo", alarmsBefore + 1, shadowOf(context.getSystemService(android.app.AlarmManager::class.java)).scheduledAlarms.size)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `stops without marking license when paused manually or by safety, and keeps running during hourly pause`() {
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)

        // 1) Pausa manual com START_STICKY (intent == null): para sem marcar parada por licença.
        settings.paused = true
        val manual = service()
        manual.onStartCommand(null, 0, 1)
        assertTrue("pausado pela dona para sozinho", shadowOf(manual).isStoppedBySelf)
        assertTrue(shadowOf(manual).isForegroundStopped)
        assertFalse(RoboLigadoService.isRunning)
        assertFalse("pausa manual não marca parada por licença", state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStoppedForUnconfirmedClock)

        // 2) Pausa de segurança com START_STICKY (intent == null): para sem marcar parada por licença.
        settings.paused = false
        settings.pauseForSafety()
        val safety = service()
        safety.onStartCommand(null, 0, 2)
        assertTrue("pausa de segurança para sozinho", shadowOf(safety).isStoppedBySelf)
        assertTrue(shadowOf(safety).isForegroundStopped)
        assertFalse(RoboLigadoService.isRunning)
        assertFalse("pausa de segurança não marca parada por licença", state.keepAliveStoppedForLicense)
        assertFalse(state.keepAliveStoppedForUnconfirmedClock)

        // 3) Pausa da hora (volta sozinha) com licença válida: segue rodando mesmo em START_STICKY.
        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.pausedOnlyForHourlyLimit())
        val hourly = service()
        hourly.onStartCommand(null, 0, 3)
        assertFalse("pausa da hora segue rodando", shadowOf(hourly).isStoppedBySelf)
        assertFalse(shadowOf(hourly).isForegroundStopped)
        assertTrue(RoboLigadoService.isRunning)

        // 4) Pausa da hora com licença inválida: para e marca parada por licença.
        robotLicenseProvider = { false }
        val hourlyNoLicense = service()
        hourlyNoLicense.onStartCommand(null, 0, 4)
        assertTrue(shadowOf(hourlyNoLicense).isStoppedBySelf)
        assertTrue(shadowOf(hourlyNoLicense).isForegroundStopped)
        assertTrue("licença inválida em pausa da hora marca keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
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
        // A próxima tentativa aceita não apaga keepAliveFailure antes de enterForeground() realmente dar certo.
        val starts = recordStarts()
        KeepAlive.start(context)
        assertNotNull("aceite de startForegroundService não apaga keepAliveFailure antes de enterForeground()", RobotWatchState(context).keepAliveFailure)
        service().onStartCommand(starts.single(), 0, 1)
        assertNull(RobotWatchState(context).keepAliveFailure)
    }

    @Test fun `KeepAlive and RoboLigadoService record only exception simpleName without raw message and fallback for anonymous exception`() {
        val state = RobotWatchState(context)
        val secretMsg = "segredo-cliente-joao-11999998888"

        KeepAlive.starter = { _, _ -> throw IllegalStateException(secretMsg) }
        assertFalse(KeepAlive.start(context))
        assertEquals("IllegalStateException", state.keepAliveFailure)
        assertFalse(state.keepAliveFailure!!.contains(secretMsg))

        val anonymous = object : RuntimeException(secretMsg) {}
        KeepAlive.starter = { _, _ -> throw anonymous }
        assertFalse(KeepAlive.start(context))
        assertEquals("Exception", state.keepAliveFailure)
        assertFalse(state.keepAliveFailure!!.contains(secretMsg))

        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw SecurityException(secretMsg) }
        assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(), 0, 1))
        assertEquals("SecurityException", state.keepAliveFailure)
        assertFalse(state.keepAliveFailure!!.contains(secretMsg))

        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw object : RuntimeException(secretMsg) {} }
        assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(), 0, 2))
        assertEquals("Exception", state.keepAliveFailure)
        assertFalse(state.keepAliveFailure!!.contains(secretMsg))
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
        KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L)) // o serviço subiu e entrou em primeiro plano (com início pendente, parar fica por conta dele)

        robotLicenseProvider = { false }
        KeepAlive.reconcile(context)
        assertEquals("sem licença não inicia de novo", 1, starts.size)
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `robotShouldRun needs consent, active or hourly pause state, and an active license`() {
        val settings = MessagingSettings(context)
        assertTrue(robotShouldRun(context))
        settings.paused = true
        assertFalse("pausado manualmente não deve rodar", robotShouldRun(context))
        settings.paused = false
        settings.pauseForSafety()
        assertFalse("pausado por segurança não deve rodar", robotShouldRun(context))
        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertTrue("pausa da hora deve seguir rodando", robotShouldRun(context))
        robotLicenseProvider = { false }
        assertFalse("pausa da hora sem licença não deve rodar", robotShouldRun(context))
        robotLicenseProvider = { true }
        settings.clearLocalData()
        assertFalse(robotShouldRun(context))
    }

    @Test fun `start returns whether Android accepted the foreground service and avoids repeating identical failure records`() {
        ShadowLog.clear()
        try {
            KeepAlive.enabled = { false }
            assertFalse(KeepAlive.start(context))
            KeepAlive.enabled = { true }

            MessagingSettings(context).operationalEnabled = false
            assertFalse(KeepAlive.start(context))
            MessagingSettings(context).operationalEnabled = true
            MessagingSettings(context).paused = false // religar deixa o robô pausado

            KeepAlive.starter = { _, _ -> throw ForegroundServiceStartNotAllowedException("app em segundo plano") }
            assertFalse(KeepAlive.start(context))
            val state = RobotWatchState(context)
            assertTrue(state.keepAliveFailure!!.contains("ForegroundServiceStartNotAllowedException"))
            val firstAt = state.keepAliveFailureAt
            assertTrue(firstAt > 0L)
            assertEquals(1, ShadowLog.getLogsForTag("KeepAlive").size)

            val prefs = context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE)
            val genAfterFirst = sharedPrefsMemoryGeneration(prefs)
            repeat(2) {
                assertFalse(KeepAlive.start(context))
                assertEquals("recusa igual não reescreve preferências", genAfterFirst, sharedPrefsMemoryGeneration(prefs))
                assertEquals(firstAt, state.keepAliveFailureAt)
                assertEquals("recusa igual não repete Log.w", 1, ShadowLog.getLogsForTag("KeepAlive").size)
            }

            // Recusa diferente atualiza o motivo e registra uma vez no log.
            KeepAlive.starter = { _, _ -> throw SecurityException("denied") }
            assertFalse(KeepAlive.start(context))
            assertTrue(state.keepAliveFailure!!.contains("SecurityException"))
            assertEquals(2, ShadowLog.getLogsForTag("KeepAlive").size)

            // Reconcile com licença válida e início recusado limpa keepAliveStoppedForLicense e liga keepAliveStartRefused.
            state.keepAliveStoppedForLicense = true
            KeepAlive.reconcile(context)
            assertFalse("reconcile com licença válida limpa keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
            assertTrue("reconcile com início recusado liga keepAliveStartRefused", state.keepAliveStartRefused)

            val okStarts = recordStarts()
            assertTrue(KeepAlive.start(context))
            assertNotNull("start() aceito não apaga keepAliveFailure antes de enterForeground()", state.keepAliveFailure)
            assertFalse("início aceito apaga keepAliveStartRefused", state.keepAliveStartRefused)
            service().onStartCommand(okStarts.single(), 0, 1)
            assertNull(state.keepAliveFailure)
            assertEquals(0L, state.keepAliveFailureAt)
            val genAfterClear = sharedPrefsMemoryGeneration(prefs)
            KeepAlive.recordForegroundSuccess(context)
            assertEquals("limpeza já vazia não toca no disco", genAfterClear, sharedPrefsMemoryGeneration(prefs))

            state.keepAliveStoppedForLicense = true
            KeepAlive.reconcile(context)
            assertFalse("reconcile com início aceito gasta keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
        } finally {
            ShadowLog.clear()
        }
    }

    @Test fun `accepted start clears keepAliveStartRefused from any path and keeps keepAliveStoppedForLicense set by the service on expired license`() {
        val state = RobotWatchState(context)

        // 1) Início aceito diretamente por KeepAlive.start (ex.: abrir o app ou ligar o robô) apaga a recusa.
        state.keepAliveStartRefused = true
        val directStarts = recordStarts()
        assertTrue(KeepAlive.start(context))
        assertFalse("início aceito por qualquer caminho apaga keepAliveStartRefused", state.keepAliveStartRefused)
        KeepAlive.startHandled(directStarts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))

        // 2) Corrida com RoboLigadoService.kt:52 em KeepAlive.start: o serviço nasce, vê licença vencida e liga a marca de licença.
        state.keepAliveStartRefused = true
        state.keepAliveStoppedForLicense = false
        robotLicenseProvider = { false }
        var startedService: Service? = null
        KeepAlive.starter = { _, intent ->
            startedService = service().also { it.onStartCommand(intent, 0, 1) }
        }
        assertTrue("o Android aceitou o início do serviço", KeepAlive.start(context))
        assertTrue("o serviço se desligou ao ver a licença vencida", shadowOf(requireNotNull(startedService)).isStoppedBySelf)
        assertFalse("início aceito apaga keepAliveStartRefused", state.keepAliveStartRefused)
        assertTrue(
            "aceite de KeepAlive.start não pode apagar keepAliveStoppedForLicense ligada por RoboLigadoService",
            state.keepAliveStoppedForLicense,
        )

        // 3) Mesma corrida durante KeepAlive.reconcile (licença vence entre reconcile e o serviço subir).
        state.keepAliveStoppedForLicense = true
        state.keepAliveStartRefused = true
        var licenseReads = 0
        robotLicenseProvider = { ++licenseReads == 1 }
        KeepAlive.reconcile(context)
        assertFalse("início aceito em reconcile apaga keepAliveStartRefused", state.keepAliveStartRefused)
        assertTrue(
            "reconcile não pode apagar keepAliveStoppedForLicense ligada pelo serviço na corrida",
            state.keepAliveStoppedForLicense,
        )

        // 4) Mesma corrida durante RobotWatchdog.onBootOrUpdate.
        state.keepAliveStoppedForLicense = true
        state.keepAliveStartRefused = true
        licenseReads = 0
        robotLicenseProvider = { ++licenseReads == 1 }
        RobotWatchdog.onBootOrUpdate(context)
        assertFalse("início aceito no boot apaga keepAliveStartRefused", state.keepAliveStartRefused)
        assertTrue(
            "onBootOrUpdate não pode apagar keepAliveStoppedForLicense ligada pelo serviço na corrida",
            state.keepAliveStoppedForLicense,
        )
        RobotWatchdog.cancel(context)
    }

    @Test fun `accepted start followed by enterForeground failure restores keepAliveStartRefused so watchdog and clock change retry`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.paused = false

        // 1) Início assíncrono aceito: KeepAlive.start limpa a recusa; quando enterForeground falha depois, ela volta.
        state.keepAliveStartRefused = false
        KeepAlive.starter = { _, _ -> }
        assertTrue(KeepAlive.start(context))
        assertFalse(state.keepAliveStartRefused)

        RoboLigadoService.foregroundStarter = { _, _, _, _ ->
            throw ForegroundServiceStartNotAllowedException("recusa tardia no startForeground")
        }
        val asyncService = service()
        assertEquals(Service.START_NOT_STICKY, asyncService.onStartCommand(Intent(), 0, 1))
        assertTrue(shadowOf(asyncService).isStoppedBySelf)
        assertTrue(
            "falha em enterForeground precisa religar keepAliveStartRefused para novas tentativas",
            state.keepAliveStartRefused,
        )
        assertTrue(state.keepAliveFailure!!.contains("ForegroundServiceStartNotAllowedException"))

        // Mudança de hora volta a tentar KeepAlive.start; aceitando e entrando em primeiro plano, limpa a recusa.
        RoboLigadoService.foregroundStarter = { svc, id, notification, type ->
            androidx.core.app.ServiceCompat.startForeground(svc, id, notification, type)
        }
        val retries = recordStarts()
        RobotWatchdog.onClockChanged(context)
        assertEquals("mudança de hora precisa tentar religar após falha em enterForeground", 1, retries.size)
        assertFalse("início aceito sem falha apaga keepAliveStartRefused", state.keepAliveStartRefused)
        KeepAlive.startHandled(retries.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))

        // 2) Corrida / chamada síncrona: enterForeground falha durante starter; KeepAlive.start não pode apagar a marca nem o erro.
        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("recusa síncrona") }
        KeepAlive.starter = { _, intent ->
            service().onStartCommand(intent, 0, 2)
        }
        assertTrue(KeepAlive.start(context))
        assertTrue(
            "KeepAlive.start não pode apagar keepAliveStartRefused gravada por enterForeground no mesmo pedido",
            state.keepAliveStartRefused,
        )
        assertTrue(state.keepAliveFailure!!.contains("IllegalStateException"))

        // 3) Se um início mais novo já está na fila (stopper == false), o antigo não religa keepAliveStartRefused.
        state.keepAliveStartRefused = false
        RoboLigadoService.stopper = { _, _ -> false }
        assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(), 0, 3))
        assertFalse("início substituído por outro mais novo não pode ligar keepAliveStartRefused", state.keepAliveStartRefused)

        // Tipo inválido: o Android ainda não deu o startForeground por cumprido e encerra o processo; repetir seria um laço.
        RoboLigadoService.stopper = { svc, id -> svc.stopSelfResult(id) }
        val permanent = listOf(
            IllegalArgumentException("tipo inválido"),
            SecurityException("permissão negada"),
            MissingForegroundServiceTypeException("tipo ausente"),
        )
        for (error in permanent) {
            val name = error.javaClass.simpleName
            RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw error }
            assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(), 0, 3))
            assertFalse("$name encerra o processo e não pode ser repetida pelo vigia", state.keepAliveStartRefused)
            assertTrue(state.keepAliveFailure!!.contains(name))
        }
        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("segundo plano") }

        // 4) Com robô pausado pelo dono não religa; na pausa da hora (que volta sozinha) religa.
        settings.paused = true
        state.keepAliveStartRefused = true
        assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(), 0, 4))
        assertFalse("pausado pelo dono limpa e não liga keepAliveStartRefused", state.keepAliveStartRefused)

        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.pausedOnlyForHourlyLimit())
        assertEquals(Service.START_NOT_STICKY, service().onStartCommand(Intent(), 0, 5))
        assertTrue("pausa da hora liga keepAliveStartRefused", state.keepAliveStartRefused)
    }

    @Test fun `KeepAlive start sets keepAliveStartRefused on refusal when active or hourly paused and clears it when paused by owner`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        settings.operationalEnabled = true
        settings.paused = false
        KeepAlive.starter = { _, _ -> throw ForegroundServiceStartNotAllowedException("segundo plano") }

        state.keepAliveStartRefused = false
        assertFalse(KeepAlive.start(context))
        assertTrue("recusa em KeepAlive.start precisa ligar keepAliveStartRefused", state.keepAliveStartRefused)

        settings.pauseForGlobalHourlyLimit()
        state.keepAliveStartRefused = false
        assertFalse(KeepAlive.start(context))
        assertTrue("recusa na pausa da hora precisa ligar keepAliveStartRefused", state.keepAliveStartRefused)

        settings.paused = true
        state.keepAliveStartRefused = true
        assertFalse(KeepAlive.start(context))
        assertFalse("recusa com robô pausado pelo dono não pode manter keepAliveStartRefused", state.keepAliveStartRefused)
    }

    @Test fun `reconcile with transient license read failure keeps keepAliveStoppedForLicense and does not restart service`() {
        val state = RobotWatchState(context)
        robotLicenseProvider = ::readLicenseFromActivation

        val unreadableControllers = listOf(
            "STORAGE" to ActivationController(UnreadableStore(), LicenseVerifier(emptyMap())) { UUID.randomUUID() },
            "NO_DEVICE_ID" to ActivationController(EmptyStore(), LicenseVerifier(emptyMap())) { null },
        )
        for ((label, controller) in unreadableControllers) {
            ActivationRuntime.setForTest(controller)
            state.keepAliveStoppedForLicense = true
            state.keepAliveStartRefused = false
            val starts = recordStarts()

            KeepAlive.reconcile(context)

            assertTrue("reconcile com erro passageiro ($label) não pode apagar keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
            assertTrue("reconcile com erro passageiro ($label) não pode religar serviço parado por licença", starts.isEmpty())
            assertFalse(state.keepAliveStartRefused)
        }

        // Controle: sem parada anterior por licença, erro passageiro continua tentando manter o serviço rodando.
        ActivationRuntime.setForTest(ActivationController(UnreadableStore(), LicenseVerifier(emptyMap())) { UUID.randomUUID() })
        state.keepAliveStoppedForLicense = false
        val startsWhenRunning = recordStarts()
        KeepAlive.reconcile(context)
        assertEquals("sem parada por licença, erro passageiro mantém o serviço", 1, startsWhenRunning.size)
        assertFalse(state.keepAliveStoppedForLicense)
    }

    @Test fun `recordForegroundRefusal avoids operationalLock and hourly pause commit on main thread`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val pastResumeAt = System.currentTimeMillis() - 60_000L
        prefs.edit()
            .putBoolean("operational", true)
            .putBoolean("paused", true)
            .putBoolean("op_hourly_limit_paused", true)
            .putLong("op_hourly_limit_resume_at", pastResumeAt)
            .commit()
        RobotWatchState(context).recordAlive(pastResumeAt - 60_000L, force = true)

        val commitCalls = AtomicInteger(0)
        val spyContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun apply() {
                                editor.apply()
                            }
                            override fun commit(): Boolean {
                                commitCalls.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }

        val state = RobotWatchState(context)
        state.keepAliveStartRefused = false
        KeepAlive.recordForegroundRefusal(spyContext, "ForegroundServiceStartNotAllowedException: bg", markRefused = true)

        assertEquals("recusa não pode acionar commit() de liberação horária", 0, commitCalls.get())
        assertTrue("pausa da hora continua elegível para nova tentativa", state.keepAliveStartRefused)
        assertTrue("pausa vencida não é liberada dentro de recordForegroundRefusal", prefs.getBoolean("paused", false))
        assertTrue(prefs.getBoolean("op_hourly_limit_paused", false))

        // Pausa manual da dona: limpa keepAliveStartRefused sem commit().
        prefs.edit().putBoolean("op_hourly_limit_paused", false).commit()
        state.keepAliveStartRefused = true
        KeepAlive.recordForegroundRefusal(spyContext, "ForegroundServiceStartNotAllowedException: bg2", markRefused = true)
        assertEquals(0, commitCalls.get())
        assertFalse(state.keepAliveStartRefused)

        // Robô ativo: liga keepAliveStartRefused sem commit().
        prefs.edit().putBoolean("paused", false).commit()
        state.keepAliveStartRefused = false
        KeepAlive.recordForegroundRefusal(spyContext, "ForegroundServiceStartNotAllowedException: bg3", markRefused = true)
        assertEquals(0, commitCalls.get())
        assertTrue(state.keepAliveStartRefused)

        // Instalação pré-0.5.2 (sem op_hourly_limit_paused, só texto do diagnóstico): mantém retry sem commit().
        prefs.edit()
            .putBoolean("paused", true)
            .remove("op_hourly_limit_paused")
            .putString("diagnostic", MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC)
            .commit()
        state.keepAliveStartRefused = false
        KeepAlive.recordForegroundRefusal(spyContext, "ForegroundServiceStartNotAllowedException: bg4", markRefused = true)
        assertEquals(0, commitCalls.get())
        assertTrue(state.keepAliveStartRefused)
    }

    @Test fun `KeepAlive start refusal avoids operationalLock and hourly pause commit on main thread`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val pastResumeAt = System.currentTimeMillis() - 60_000L
        prefs.edit()
            .putBoolean("operational", true)
            .putBoolean("paused", true)
            .putBoolean("op_hourly_limit_paused", true)
            .putLong("op_hourly_limit_resume_at", pastResumeAt)
            .commit()
        RobotWatchState(context).recordAlive(pastResumeAt - 60_000L, force = true)

        val commitCalls = AtomicInteger(0)
        val spyContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun apply() {
                                editor.apply()
                            }
                            override fun commit(): Boolean {
                                commitCalls.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }

        val state = RobotWatchState(context)
        KeepAlive.starter = { _, _ -> throw ForegroundServiceStartNotAllowedException("segundo plano") }

        state.keepAliveStartRefused = false
        assertFalse(KeepAlive.start(spyContext))
        assertEquals("falha de start() não pode acionar commit() de liberação horária", 0, commitCalls.get())
        assertTrue("pausa da hora continua elegível para nova tentativa", state.keepAliveStartRefused)
        assertTrue("pausa vencida não é liberada em KeepAlive.start", prefs.getBoolean("paused", false))
        assertTrue(prefs.getBoolean("op_hourly_limit_paused", false))

        // Pausa manual da dona: limpa keepAliveStartRefused sem commit().
        prefs.edit().putBoolean("op_hourly_limit_paused", false).commit()
        state.keepAliveStartRefused = true
        assertFalse(KeepAlive.start(spyContext))
        assertEquals(0, commitCalls.get())
        assertFalse(state.keepAliveStartRefused)

        // Robô ativo: liga keepAliveStartRefused sem commit().
        prefs.edit().putBoolean("paused", false).commit()
        state.keepAliveStartRefused = false
        assertFalse(KeepAlive.start(spyContext))
        assertEquals(0, commitCalls.get())
        assertTrue(state.keepAliveStartRefused)
    }

    @Test fun `reconcile stops service when paused by owner or safety and starts only on active or hourly pause`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        try {
            // 1) Pausa manual + licença VALID: limpa recusa, para o serviço e não inicia.
            settings.paused = true
            state.keepAliveStartRefused = true
            state.keepAliveStoppedForLicense = true
            robotLicenseProvider = { true }
            appShadow.clearStartedServices()
            var starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue("pausado pela dona não inicia serviço", starts.isEmpty())
            assertNotNull("pausado pela dona para serviço", appShadow.nextStoppedService)
            assertFalse(state.keepAliveStartRefused)
            assertFalse("licença válida limpa keepAliveStoppedForLicense mesmo pausado", state.keepAliveStoppedForLicense)

            // 2) Pausa de segurança + licença VALID: para e não inicia.
            settings.paused = false
            settings.pauseForSafety()
            state.keepAliveStartRefused = true
            appShadow.clearStartedServices()
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue("pausa de segurança não inicia serviço", starts.isEmpty())
            assertNotNull("pausa de segurança para serviço", appShadow.nextStoppedService)
            assertFalse(state.keepAliveStartRefused)

            // 3) Pausa manual + licença UNREADABLE: preserva keepAliveStoppedForLicense, limpa recusa e para.
            settings.paused = true
            state.keepAliveStartRefused = true
            state.keepAliveStoppedForLicense = true
            robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
            appShadow.clearStartedServices()
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue("pausado com licença ilegível não inicia serviço", starts.isEmpty())
            assertNotNull("pausado com licença ilegível para serviço", appShadow.nextStoppedService)
            assertFalse(state.keepAliveStartRefused)
            assertTrue("licença ilegível preserva keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)

            // 4) Pausa manual + licença INVALID: marca keepAliveStoppedForLicense, limpa recusa e para.
            state.keepAliveStartRefused = true
            state.keepAliveStoppedForLicense = false
            robotLicenseProvider = { false }
            appShadow.clearStartedServices()
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue(starts.isEmpty())
            assertNotNull(appShadow.nextStoppedService)
            assertFalse(state.keepAliveStartRefused)
            assertTrue(state.keepAliveStoppedForLicense)

            // 5) Pausa da hora (volta sozinha) + licença VALID e UNREADABLE (sem parada por licença): inicia normalmente.
            settings.paused = false
            settings.pauseForGlobalHourlyLimit()
            assertTrue(settings.pausedOnlyForHourlyLimit())
            state.keepAliveStoppedForLicense = false
            robotLicenseProvider = { true }
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertEquals("pausa da hora inicia serviço com licença VALID", 1, starts.size)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))

            robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
            KeepAlive.reconcile(context)
            assertEquals("pausa da hora inicia serviço com licença UNREADABLE", 2, starts.size)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        } finally {
            KeepAlive.resetPendingForTest()
            manager.cancelAll()
        }
    }

    @Test fun `reconcile respects keepAlivePermanentFailure and clears activation alert only on VALID license`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        try {
            // 1) VALID + keepAlivePermanentFailure: não inicia, mas limpa aviso de ativação e marcas.
            state.keepAlivePermanentFailure = true
            state.keepAliveStoppedForLicense = true
            state.keepAliveStartRefused = true
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.ATIVACAO))
            robotLicenseProvider = { true }
            var starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue("falha permanente impede KeepAlive.start em VALID", starts.isEmpty())
            assertFalse(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStartRefused)
            assertNull("licença VALID limpa aviso de ativação", shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
            assertNull(state.activeAlertKind)

            // 2) UNREADABLE + keepAlivePermanentFailure: não inicia e preserva keepAliveStoppedForLicense e aviso.
            state.keepAlivePermanentFailure = true
            state.keepAliveStoppedForLicense = true
            state.keepAliveStartRefused = true
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.TESTE_VENCIDO))
            robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue("falha permanente impede KeepAlive.start em UNREADABLE", starts.isEmpty())
            assertFalse(state.keepAliveStartRefused)
            assertTrue(state.keepAliveStoppedForLicense)
            assertEquals(RobotAlertKind.TESTE_VENCIDO.name, state.activeAlertKind)

            // 3) VALID + pausado com PLANO_VENCIDO: limpa aviso de ativação e para o serviço sem iniciar.
            state.keepAlivePermanentFailure = false
            settings.paused = true
            RobotAlerts(context).clear()
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
            robotLicenseProvider = { true }
            appShadow.clearStartedServices()
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertTrue(starts.isEmpty())
            assertNotNull(appShadow.nextStoppedService)
            assertNull(state.activeAlertKind)

            // 4) VALID com DESCONECTADO: não apaga aviso que não é de ativação.
            settings.paused = false
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
            starts = recordStarts()
            KeepAlive.reconcile(context)
            assertEquals(1, starts.size)
            assertEquals(RobotAlertKind.DESCONECTADO.name, state.activeAlertKind)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        } finally {
            KeepAlive.resetPendingForTest()
            manager.cancelAll()
        }
    }

    @Test fun `WhatsAppNotificationService robotIsBack guards KeepAlive start`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        val starts = recordStarts()
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.activeNotificationsProvider = { emptyArray() }

            // 1) Pausado pela dona: não inicia.
            settings.paused = true
            service.onListenerConnected()
            assertTrue("robotIsBack não liga KeepAlive com robô pausado", starts.isEmpty())

            // 2) keepAliveStoppedForLicense: não inicia.
            settings.paused = false
            state.keepAliveStoppedForLicense = true
            service.onListenerConnected()
            assertTrue("robotIsBack não liga KeepAlive parado por licença", starts.isEmpty())

            // 3) keepAlivePermanentFailure: não inicia.
            state.keepAliveStoppedForLicense = false
            state.keepAlivePermanentFailure = true
            service.onListenerConnected()
            assertTrue("robotIsBack não liga KeepAlive com falha permanente", starts.isEmpty())

            // 4) operationalEnabled = false: não inicia.
            state.keepAlivePermanentFailure = false
            settings.operationalEnabled = false
            service.onListenerConnected()
            assertTrue("robotIsBack não liga KeepAlive desligado", starts.isEmpty())

            // 5) Pausa da hora (ainda vigente): inicia.
            settings.operationalEnabled = true
            settings.paused = false
            settings.pauseForGlobalHourlyLimit()
            service.onListenerConnected()
            assertEquals("robotIsBack liga KeepAlive na pausa da hora", 1, starts.size)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))

            // 6) Ativo sem bloqueios: inicia.
            settings.paused = false
            service.onListenerConnected()
            assertEquals("robotIsBack liga KeepAlive quando ativo", 2, starts.size)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        } finally {
            controller.destroy()
            MessagingSettings(context).setListenerConnected(false)
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            manager.cancelAll()
        }
    }

    @Test fun `reconcile in Play variant reconciles license state and activation alert without touching the service`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        val alarmManager = context.getSystemService(android.app.AlarmManager::class.java)
        fun alarms() = shadowOf(alarmManager).scheduledAlarms
        try {
            KeepAlive.enabled = { false }
            settings.operationalEnabled = true
            settings.paused = false
            RobotWatchdog.cancel(context)
            appShadow.clearStartedServices()
            val starts = recordStarts()

            // 1) Ativação na Play após perda de licença: limpa marcas e alerta, arma alarme e não toca no serviço.
            state.keepAliveStoppedForLicense = true
            state.keepAliveStoppedForUnconfirmedClock = true
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.ATIVACAO))
            robotLicenseProvider = { true }
            reconcileRobotExtras(context)
            assertFalse("Play VALID limpa keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
            assertFalse("Play VALID limpa keepAliveStoppedForUnconfirmedClock", state.keepAliveStoppedForUnconfirmedClock)
            assertNull("Play VALID limpa alerta de ativação", shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID))
            assertNull(state.activeAlertKind)
            assertEquals("Play VALID permite ensureArmed armar o vigia", 1, alarms().size)
            assertTrue("Play nunca inicia serviço", starts.isEmpty())
            assertNull(appShadow.nextStartedService)
            assertNull(appShadow.nextStoppedService)

            // 2) UNREADABLE na Play: preserva marcas e alerta de ativação sem tocar no serviço.
            state.keepAliveStoppedForLicense = true
            state.keepAliveStoppedForUnconfirmedClock = true
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.TESTE_VENCIDO))
            robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
            KeepAlive.reconcile(context)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
            assertEquals(RobotAlertKind.TESTE_VENCIDO.name, state.activeAlertKind)
            assertTrue(starts.isEmpty())
            assertNull(appShadow.nextStartedService)
            assertNull(appShadow.nextStoppedService)

            // 3) INVALID na Play: marca keepAliveStoppedForLicense e keepAliveStoppedForUnconfirmedClock sem tocar no serviço.
            state.keepAliveStoppedForLicense = false
            state.keepAliveStoppedForUnconfirmedClock = false
            robotLicenseProvider = { false }
            KeepAlive.reconcile(context)
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)
            assertTrue(starts.isEmpty())
            assertNull(appShadow.nextStartedService)
            assertNull(appShadow.nextStoppedService)

            // 4) !operationalEnabled na Play: limpa apenas recusas/falha permanente e retorna sem tocar no serviço.
            settings.operationalEnabled = false
            state.keepAliveStartRefused = true
            state.keepAlivePermanentFailure = true
            state.keepAliveStoppedForLicense = true
            state.keepAliveStoppedForUnconfirmedClock = true
            robotLicenseProvider = { true }
            KeepAlive.reconcile(context)
            assertFalse(state.keepAliveStartRefused)
            assertFalse(state.keepAlivePermanentFailure)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
            assertTrue(starts.isEmpty())
            assertNull(appShadow.nextStartedService)
            assertNull(appShadow.nextStoppedService)
        } finally {
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            manager.cancelAll()
        }
    }
}
