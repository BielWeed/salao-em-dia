package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationProblem
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.update.ManifestReading
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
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
 * Bordas do vigia que a suíte principal ([RobotWatchdogTest]) não cobria: aviso que sobrou gravado depois de reiniciar o
 * celular, aviso falso que ficou preso quando o ouvinte já tinha voltado, e relógio que andou para trás.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotWatchdogBordasTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalElapsedClock = RobotWatchdog.elapsedClock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner
    private val originalBootCount = StoppedWithoutWarning.bootCountProvider
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private fun alert(): Notification? = shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    @Before fun configuredAndDisconnected() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        MessagingSettings(context).apply { setListenerConnected(false); operationalEnabled = true; paused = false }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = { }
        grantListener(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        RobotWatchdog.elapsedClock = originalElapsedClock
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        RobotWatchdogReceiver.resetTickInFlightForTest()
        StoppedWithoutWarning.bootCountProvider = originalBootCount
        KeepAlive.resetPendingForTest()
        RobotWatchdog.cancel(context)
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        AppDatabase.resetForTest()
    }

    // ---------- celular reiniciado: a bandeja nasce vazia, o "já avisei" não pode sobreviver ----------

    @Test fun `after a reboot the stop alert that was on the tray before it is raised again when the listener never came back`() {
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        assertNotNull(alert())
        notifications.cancelAll() // o Android esvazia a bandeja ao reiniciar; o que o app gravou continua no disco

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdog.run(context) // ~10 min depois, o ouvinte continua desconectado

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_DESCONECTADO, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test fun `a package update forgets the recorded stop alert, because Android clears the app tray on update`() {
        // NotificationManagerService cancela as notificações do pacote em PACKAGE_ADDED/REMOVED mesmo com EXTRA_REPLACING
        // (REASON_PACKAGE_CHANGED): a atualização esvazia a bandeja, e o que o app gravou continua no disco.
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        notifications.cancelAll()

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertNull(RobotWatchState(context).activeAlertKind)
        RobotWatchdog.run(context) // o ouvinte continua desconectado depois da atualização
        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_DESCONECTADO, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test fun `a new version at app start forgets the recorded stop alert even without the replaced broadcast`() {
        StoppedWithoutWarning.bootCountProvider = { 7 }
        StoppedWithoutWarning.onAppCreate(context, 12)
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PERMISSAO))
        notifications.cancelAll() // a atualização esvaziou a bandeja

        StoppedWithoutWarning.onAppCreate(context, 12) // mesma versão, mesmo boot: nada muda
        assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)

        StoppedWithoutWarning.onAppCreate(context, 13) // versão nova (o aviso de atualização pode nunca chegar)
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test fun `a plan expired alert wiped by an update can be raised again, instead of looking already shown`() {
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
        notifications.cancelAll() // a atualização esvaziou a bandeja

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertTrue("sem isto o vigia recebia false e se desligava sem a dona saber", RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
        assertNotNull(alert())
    }

    // ---------- parada por falhas: o aviso não pode se perder para sempre ----------

    private fun pauseByThreeFailuresAndDeliver(): MessagingSettings {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        RobotAlerts(context).drain(settings)
        return settings
    }

    @Test fun `after a reboot the failure alert that was on the tray is raised again while the robot is still paused by failures`() {
        pauseByThreeFailuresAndDeliver()
        assertNotNull(alert())
        notifications.cancelAll() // o Android esvazia a bandeja ao reiniciar

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdog.run(context) // o ouvinte voltou conectado, o robô segue pausado pelas 3 falhas

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_FALHAS, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test fun `a failure alert that could not be delivered at the third failure is raised by the watchdog once the phone allows it`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val settings = pauseByThreeFailuresAndDeliver()
        assertNull("sem permissão não saiu aviso", alert())
        assertNull("o sinal já foi consumido", settings.takeAlertSignal())

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RobotWatchdog.run(context)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_FALHAS, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test fun `the watchdog never raises the failure alert again while it is already active, and never for a pause the owner made`() {
        val settings = pauseByThreeFailuresAndDeliver()
        val first = requireNotNull(alert())

        RobotWatchdog.run(context)
        RobotWatchdog.run(context)
        assertEquals("o mesmo aviso ativo não é repostado", 1, shadowOf(notifications).size())
        assertEquals(first.`when`, requireNotNull(alert()).`when`)

        notifications.cancelAll()
        settings.setPausedByOwner(context, false) // a dona religou (zera as falhas) e depois pausou: não há parada por falhas
        settings.setPausedByOwner(context, true)
        RobotWatchdog.run(context)
        assertNull("pausa da dona não é queda por falhas", alert())
    }

    @Test fun `after a reboot the alert of a fatal safety stop is raised again while the robot is still stopped`() {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        assertTrue(settings.pauseForSafety())
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.FALHAS) { settings.alertStillApplies(RobotAlertKind.FALHAS) })
        notifications.cancelAll() // o Android esvazia a bandeja ao reiniciar

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdog.run(context)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_FALHAS, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test fun `a fatal safety stop whose alert never went out is raised by the watchdog`() {
        // O processo morreu entre gravar a pausa e postar o aviso, ou as notificações estavam bloqueadas na hora.
        MessagingSettings(context).apply { setListenerConnected(true); pauseForSafety() }
        assertNull(alert())

        RobotWatchdog.run(context)

        assertNotNull(alert())
    }

    @Test fun `a fatal error on a robot the owner had paused stays silent, and so does a pause the owner made after a safety stop`() {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        settings.setPausedByOwner(context, true)
        assertFalse(settings.pauseForSafety())
        RobotWatchdog.run(context)
        assertNull("a dona já tinha pausado", alert())

        settings.setPausedByOwner(context, false)
        assertTrue(settings.pauseForSafety())
        settings.setPausedByOwner(context, false)
        settings.setPausedByOwner(context, true)
        RobotWatchdog.run(context)
        assertNull("religou e pausou: a parada de segurança acabou", alert())
    }

    @Test fun `a second fatal error keeps the safety stop marked, and turning the robot off erases it`() {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        settings.pauseForSafety()
        assertFalse("já estava parado", settings.pauseForSafety())
        RobotWatchdog.run(context)
        assertNotNull(alert())

        notifications.cancelAll()
        RobotAlerts(context).forgetAfterReboot()
        settings.operationalEnabled = false
        settings.operationalEnabled = true // religado do zero: pausado porque a dona ainda não ligou
        RobotWatchdog.run(context)
        assertNull(alert())
    }

    @Test fun `a failed restore gives the safety stop back`() {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        settings.pauseForSafety()
        val undo = settings.pauseForMaintenance()
        undo()

        RobotWatchdog.run(context)

        assertNotNull("a restauração falhou: o robô segue parado por segurança", alert())
    }

    @Test fun `a boot count that changed since the last start forgets the recorded stop alert even without a boot broadcast`() {
        StoppedWithoutWarning.bootCountProvider = { 7 }
        StoppedWithoutWarning.onAppCreate(context, 12)
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PERMISSAO))
        assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)

        StoppedWithoutWarning.onAppCreate(context, 12) // mesmo boot: nada muda
        assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)

        StoppedWithoutWarning.bootCountProvider = { 8 } // celular reiniciado e o aviso de boot nunca chegou (MIUI, Samsung)
        StoppedWithoutWarning.onAppCreate(context, 12)
        assertNull(RobotWatchState(context).activeAlertKind)
        assertEquals(0L, RobotWatchState(context).activeAlertResumeAt)
    }

    // ---------- ouvinte que voltou: aviso de queda velho não fica preso ----------

    @Test fun `a run that finds the listener connected takes away a stop alert nobody cleared`() {
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        MessagingSettings(context).setListenerConnected(true) // voltou sem passar por onListenerConnected (corrida)

        RobotWatchdog.run(context)

        assertNull("o robô responde: o aviso de queda não pode ficar na bandeja", alert())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test fun `a run that finds the listener connected leaves an alert alone while the robot is paused`() {
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        MessagingSettings(context).apply { setListenerConnected(true); paused = true }

        RobotWatchdog.run(context)

        assertNotNull("pausado pela dona ou por segurança: o aviso continua valendo", alert())
    }

    // ---------- o ouvinte já voltou: o aviso de queda ou de permissão perdeu o sentido ----------

    @Test fun `disconnected and permission alerts are dropped once the listener is already connected`() {
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)

        assertFalse(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO) { settings.alertStillApplies(RobotAlertKind.DESCONECTADO) })
        assertFalse(RobotAlerts(context).raise(RobotAlertKind.PERMISSAO) { settings.alertStillApplies(RobotAlertKind.PERMISSAO) })
        assertNull(alert())

        settings.setListenerConnected(false)
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO) { settings.alertStillApplies(RobotAlertKind.DESCONECTADO) })
        assertNotNull(alert())
    }

    @Test fun `a safety stop alert still applies with the listener connected, because the robot is paused`() {
        val settings = MessagingSettings(context)
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        settings.setListenerConnected(true)
        assertTrue(settings.alertStillApplies(RobotAlertKind.FALHAS))
    }

    // ---------- relógio que anda para trás ----------

    @Test fun `ensureArmed re-arms when the clock moved backwards and the recorded tick time is far in the future`() {
        RobotWatchdog.arm(context)
        RobotWatchState(context).nextTickAt = System.currentTimeMillis() + 3 * 3_600_000L
        RobotWatchdog.ensureArmed(context)
        assertEquals("continua um alarme só", 1, alarms().size)
        assertTrue(
            "o horário gravado volta a ser o de agora + 10 min",
            RobotWatchState(context).nextTickAt - System.currentTimeMillis() <= RobotWatchdog.INTERVAL_MS,
        )
    }

    @Test fun `ensureArmed does not push a healthy alarm that is simply due in ten minutes`() {
        RobotWatchdog.arm(context)
        val first = alarms().single().triggerAtTime
        RobotWatchdog.ensureArmed(context)
        assertEquals(first, alarms().single().triggerAtTime)
    }

    // ---------- desligar manualmente logo após 3 falhas ----------

    @Test fun `manual pause right after three failures clears failure markers and prevents watchdog from raising FALHAS`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = pauseByThreeFailuresAndDeliver()
        assertTrue(settings.stoppedForSafety())
        assertEquals(3, prefs.getInt("op_failures", 0))
        assertTrue(prefs.getBoolean("op_failure_paused", false))

        settings.setPausedByOwner(context, true)

        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))
        assertFalse(settings.stoppedForSafety())
        settings.diagnostic("Pausado pela dona.")
        assertEquals("Pausado pela dona.", settings.lastDiagnostic)

        RobotWatchdog.run(context)
        assertNull("após a dona desligar manualmente, o vigia não ressuscita FALHAS", alert())
    }

    @Test fun `plain paused setter after three failures clears failure markers so watchdog stays quiet`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertTrue(settings.stoppedForSafety())

        settings.paused = true

        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))
        assertFalse(settings.stoppedForSafety())
        RobotWatchdog.run(context)
        assertNull(alert())
    }

    @Test fun `pauseForSafety after three failures preserves failure markers and stoppedForSafety`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertTrue(settings.stoppedForSafety())

        assertFalse("já estava parado pelas 3 falhas", settings.pauseForSafety())

        assertEquals(3, prefs.getInt("op_failures", 0))
        assertTrue(prefs.getBoolean("op_failure_paused", false))
        assertTrue(settings.stoppedForSafety())
        RobotWatchdog.run(context)
        assertNotNull("erro fatal após 3 falhas não apaga o aviso de parada por segurança", alert())
    }

    // ---------- pausa da hora: sobrevive a reinício/falha de entrega sem sobrescrever alerta maior ----------

    @Test fun `after a reboot the hourly pause alert is raised again while the hourly pause is still active`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)
        RobotAlerts(context).drain(settings)
        assertNotNull(alert())
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        notifications.cancelAll() // o Android esvazia a bandeja ao reiniciar; o estado em disco permanece

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdog.run(context)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.CHANNEL_PAUSA, raised.channelId)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        assertEquals(resumeAt, RobotWatchState(context).activeAlertResumeAt)
        assertTrue(raised.timeoutAfter > 0L)
    }

    @Test fun `an hourly pause alert that could not be delivered is raised by the watchdog once the phone allows it`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)
        RobotAlerts(context).drain(settings)
        assertNull("sem permissão não saiu aviso", alert())
        assertNull("o sinal já foi consumido", settings.takeAlertSignal())

        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RobotWatchdog.run(context)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.CHANNEL_PAUSA, raised.channelId)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        assertEquals(resumeAt, RobotWatchState(context).activeAlertResumeAt)
    }

    @Test fun `the watchdog never reposts an active or dismissed hourly pause alert for the same resumeAt`() {
        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        settings.pauseForGlobalHourlyLimit()
        RobotAlerts(context).drain(settings)
        val first = requireNotNull(alert())

        RobotWatchdog.run(context)
        RobotWatchdog.run(context)
        assertEquals("o mesmo aviso ativo não é repostado", 1, shadowOf(notifications).size())
        assertEquals(first.`when`, requireNotNull(alert()).`when`)

        // Simula a dona dispensando da bandeja: activeAlertKind/activeAlertResumeAt seguem gravados no disco.
        notifications.cancel(RobotAlerts.NOTIFICATION_ID)
        RobotWatchdog.run(context)
        assertNull("dispensado pela dona: não reposta para o mesmo resumeAt", alert())
    }

    @Test fun `during an hourly pause the watchdog never lets PAUSA_HORA overwrite DESCONECTADO or PERMISSAO, and restores PAUSA_HORA once the listener returns`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context)
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)

        RobotWatchdog.run(context)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        RobotWatchdog.run(context)
        assertEquals(RobotAlertKind.DESCONECTADO.name, RobotWatchState(context).activeAlertKind)

        // countsAsRound = false impede re-postar DESCONECTADO: se PAUSA_HORA sobrescrevesse, o alerta cairia para PAUSA_HORA.
        RobotWatchdog.run(context, countsAsRound = false)
        assertEquals(RobotAlertKind.DESCONECTADO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(alert()).channelId)

        settings.setListenerConnected(true)
        RobotWatchdog.run(context)
        assertEquals(RobotAlertKind.PAUSA_HORA.name, RobotWatchState(context).activeAlertKind)
        assertEquals(resumeAt, RobotWatchState(context).activeAlertResumeAt)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(alert()).channelId)

        settings.setListenerConnected(false)
        grantListener(false)
        RobotWatchdog.run(context)
        assertEquals(RobotAlertKind.PERMISSAO.name, RobotWatchState(context).activeAlertKind)
        RobotWatchdog.run(context)
        assertEquals(RobotAlertKind.PERMISSAO.name, RobotWatchState(context).activeAlertKind)
        assertEquals(
            RobotAlerts.TEXT_PERMISSAO,
            requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
        )
        // DESCONECTADO tocou há menos de 30 min (guarda de som): PERMISSAO substitui o texto no canal silencioso.
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(alert()).channelId)
    }

    @Test fun `hourlyLimitResumeAt releases expired pause and returns null for failure stops including legacy diagnostic`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context)
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)
        assertEquals(resumeAt, requireNotNull(settings.hourlyLimitResumeAt()))

        prefs.edit().putLong("op_hourly_limit_resume_at", System.currentTimeMillis() - 60_000L).commit()
        assertNull(settings.hourlyLimitResumeAt())
        assertFalse(settings.pausedAsStored)

        // Relógio recuado muito para o futuro: também libera e não devolve pausa de 24 h.
        settings.pauseForGlobalHourlyLimit()
        prefs.edit().putLong("op_hourly_limit_resume_at", System.currentTimeMillis() + 24 * 3_600_000L).commit()
        assertNull(settings.hourlyLimitResumeAt())
        assertFalse(settings.pausedAsStored)

        // Instalação 0.5.x sem op_hourly_limit_paused (só diagnóstico) combinada com op_failure_paused.
        val futureResume = System.currentTimeMillis() + 30 * 60_000L
        prefs.edit().clear()
            .putBoolean("operational", true)
            .putBoolean("paused", true)
            .putString("diagnostic", MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC)
            .putLong("op_hourly_limit_resume_at", futureResume)
            .putBoolean("op_failure_paused", true)
            .commit()
        assertNull(settings.hourlyLimitResumeAt())

        prefs.edit().remove("op_failure_paused").commit()
        assertEquals(futureResume, requireNotNull(settings.hourlyLimitResumeAt()))

        prefs.edit().remove("op_hourly_limit_resume_at").commit()
        assertNull(settings.hourlyLimitResumeAt())
    }

    // ---------- troca de modo: limpa marcas de falha e sinal sem zerar falhas em voo no no-op ----------

    @Test fun `testRepliesEnabled true and operationalEnabled false clear failure markers and pending signal while repeated operationalEnabled true preserves in-flight failures`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = pauseByThreeFailuresAndDeliver()
        prefs.edit().putString("op_alert_signal", "failures").commit()

        settings.testRepliesEnabled = true
        RobotAlerts(context).clear()
        assertFalse(settings.operationalEnabled)
        assertTrue(settings.testRepliesEnabled)
        assertTrue(settings.paused)
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))
        assertFalse(settings.hasAlertSignalStored)
        assertFalse(settings.stoppedForSafety())
        assertNull(alert())
        assertNull(RobotWatchState(context).activeAlertKind)
        RobotWatchdog.run(context)
        assertNull(alert())

        settings.operationalEnabled = true
        settings.paused = false
        pauseByThreeFailuresAndDeliver()
        prefs.edit().putString("op_alert_signal", "failures").commit()

        settings.operationalEnabled = false
        assertFalse(settings.operationalEnabled)
        assertTrue(settings.paused)
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))
        assertFalse(settings.hasAlertSignalStored)
        assertFalse(settings.stoppedForSafety())
        RobotWatchdog.run(context)
        assertNull(alert())
        assertNull(RobotWatchState(context).activeAlertKind)

        // operationalEnabled = true quando já está true não pode zerar falhas em andamento.
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        repeat(2) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertEquals(2, prefs.getInt("op_failures", 0))
        settings.operationalEnabled = true
        assertEquals(2, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))

        // Terceira falha sobre a contagem preservada mantém parada por segurança mesmo com novo operationalEnabled = true.
        settings.recordOperationalResult(SendResult.Failed("x"))
        assertEquals(3, prefs.getInt("op_failures", 0))
        assertTrue(prefs.getBoolean("op_failure_paused", false))
        settings.operationalEnabled = true
        assertEquals(3, prefs.getInt("op_failures", 0))
        assertTrue(prefs.getBoolean("op_failure_paused", false))
        assertTrue(settings.stoppedForSafety())

        // Transição false -> true limpa resíduos antigos de falha e sinal.
        prefs.edit()
            .putBoolean("operational", false)
            .putBoolean("op_failure_paused", true)
            .putInt("op_failures", 3)
            .putString("op_alert_signal", "failures")
            .commit()
        settings.operationalEnabled = true
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))
        assertFalse(settings.hasAlertSignalStored)
        assertFalse(settings.stoppedForSafety())

        // testRepliesEnabled = true com operational já false não pausa modo de teste, mas limpa resíduos operacionais.
        prefs.edit()
            .putBoolean("operational", false)
            .putBoolean("paused", false)
            .putBoolean("op_failure_paused", true)
            .putInt("op_failures", 3)
            .putString("op_alert_signal", "failures")
            .commit()
        settings.testRepliesEnabled = true
        assertFalse(settings.paused)
        assertEquals(0, prefs.getInt("op_failures", 0))
        assertFalse(prefs.getBoolean("op_failure_paused", false))
        assertFalse(settings.hasAlertSignalStored)
    }

    // ---------- Lote 0.5.86-D: boot INVALID, coalescing de ACTION_TICK e orçamento de tempo ----------

    @Test fun `onBootOrUpdate cancels alarm on INVALID license unless stopped for unconfirmed clock`() {
        val keysDir = File(context.cacheDir, "wd-boot-invalid-${System.nanoTime()}").apply { mkdirs() }
        val state = RobotWatchState(context)
        try {
            // 1) Licença inválida confirmada: cancela qualquer alarme (incluindo o armado no início do boot).
            ActivationRuntime.resetForTest()
            robotLicenseProvider = { false }
            RobotWatchdog.arm(context)
            assertEquals(1, alarms().size)

            RobotWatchdog.onBootOrUpdate(context)

            assertTrue("licença inválida confirmada cancela o alarme no boot", alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)

            // 2) Vencimento por data do celular ainda não confirmada: mantém o vigia armado.
            val t0 = Instant.parse("2026-03-18T15:00:00Z")
            var fakeNow = t0
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore(), uptime = { 0L }) { fakeNow }
            runBlocking { controller.initialize() }
            ActivationRuntime.setForTest(controller)
            robotLicenseProvider = ::readLicenseFromActivation
            val issued = keys.issuer(issuedAt = t0).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
            fakeNow = issued.expiresAt.plus(Duration.ofDays(3))
            assertTrue(controller.expiredByUnconfirmedClock())

            RobotWatchdog.cancel(context)
            RobotWatchdog.onBootOrUpdate(context)

            assertEquals("vencimento por relógio não confirmado mantém o vigia armado", 1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
            keysDir.deleteRecursively()
        }
    }

    @Test fun `receiver coalesces concurrent ACTION_TICK broadcasts without queueing a second run`() {
        val queued = mutableListOf<Runnable>()
        RobotWatchdog.background = { task -> queued += task }
        RobotWatchdog.arm(context)
        val firstPlanned = RobotWatchState(context).nextTickAt
        assertTrue(firstPlanned > 0L)

        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals(1, queued.size)
        assertEquals(0L, RobotWatchState(context).nextTickAt)

        // Simula o próximo alarme já rearmado enquanto o 1º tick ainda está em voo.
        val nextAlarmAt = firstPlanned + RobotWatchdog.INTERVAL_MS
        RobotWatchState(context).nextTickAt = nextAlarmAt

        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("segundo ACTION_TICK não pode entrar na fila com rodada em voo", 1, queued.size)
        assertEquals("ACTION_TICK coalescido não pode zerar o carimbo do próximo alarme", nextAlarmAt, RobotWatchState(context).nextTickAt)

        queued.removeAt(0).run()
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("após o finally liberar tickInFlight, o próximo tick volta a ser aceito", 1, queued.size)
        queued.removeAt(0).run()
    }

    @Test fun `receiver releases tickInFlight even when background dispatch or execution throws`() {
        var rebinds = 0
        AppStartup.listenerRebinder = { rebinds++ }

        // 1) Falha síncrona ao despachar no executor de fundo.
        RobotWatchdog.background = { throw RejectedExecutionException("executor saturado") }
        val dispatchFailure = runCatching { RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK)) }.exceptionOrNull()
        assertTrue(dispatchFailure is RejectedExecutionException)

        RobotWatchdog.background = { it.run() }
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("tick seguinte deve executar apos falha de despacho", 1, rebinds)

        // 2) Erro não capturado por run() dentro da thread de fundo.
        RobotWatchdog.licenseRoundRunner = { throw AssertionError("erro inesperado no worker") }
        val workerFailure = runCatching { RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK)) }.exceptionOrNull()
        assertTrue(workerFailure is AssertionError)

        RobotWatchdog.licenseRoundRunner = { null }
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("tick seguinte deve executar apos erro no worker", 3, rebinds)
    }

    @Test fun `watchdog run skips UpdateBackgroundCheck when remaining receiver budget is at or below 3000ms`() {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        val config = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        val nowMs = 1_800_000_000_000L
        val fetches = AtomicInteger(0)
        var elapsedNow = 10_000L
        val updatePrefs = context.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
        try {
            UpdateRuntime.configProvider = { config }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.installedVersionCodeProvider = { BuildConfig.VERSION_CODE }
            UpdateBackgroundCheck.manifestReader = { _, _, _ ->
                fetches.incrementAndGet()
                ManifestReading(null, nowMs)
            }
            RobotWatchdog.elapsedClock = { elapsedNow }

            // Exatamente 4500ms gastos (restam 3000ms para o teto de 7500ms): pula a checagem de atualização.
            updatePrefs.edit().clear().commit()
            RobotWatchdog.licenseRoundRunner = { elapsedNow += 4_500L; null }
            RobotWatchdog.run(context)
            assertEquals("com 4500ms gastos, deve pular UpdateBackgroundCheck", 0, fetches.get())

            // 4499ms gastos (restam 3001ms): ainda roda UpdateBackgroundCheck.
            updatePrefs.edit().clear().commit()
            elapsedNow = 20_000L
            RobotWatchdog.licenseRoundRunner = { elapsedNow += 4_499L; null }
            RobotWatchdog.run(context)
            assertEquals("com 4499ms gastos, ainda deve rodar UpdateBackgroundCheck", 1, fetches.get())

            // 6000ms gastos (restam 1500ms): pula novamente.
            updatePrefs.edit().clear().commit()
            elapsedNow = 30_000L
            RobotWatchdog.licenseRoundRunner = { elapsedNow += 6_000L; null }
            RobotWatchdog.run(context)
            assertEquals("com 6000ms gastos, deve pular UpdateBackgroundCheck", 1, fetches.get())
        } finally {
            UpdateRuntime.resetForTest()
            UpdateBackgroundCheck.resetForTest()
            updatePrefs.edit().clear().commit()
            RobotWatchdog.cancel(context)
        }
    }

    // ---------- Lote 0.5.95: alerta de licença confirmadamente inválida no boot/atualização ----------

    @Test fun `onBootOrUpdate raises TESTE_VENCIDO PLANO_VENCIDO and ATIVACAO on confirmed INVALID for boot and update`() {
        val state = RobotWatchState(context)
        val cases = listOf(
            Triple(
                RobotAlertKind.TESTE_VENCIDO,
                RobotAlerts.TEXT_TESTE_VENCIDO,
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.TRIAL_EXPIRED,
                ),
            ),
            Triple(
                RobotAlertKind.PLANO_VENCIDO,
                RobotAlerts.TEXT_PLANO_VENCIDO,
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                ),
            ),
            Triple(
                RobotAlertKind.ATIVACAO,
                RobotAlerts.TEXT_ATIVACAO,
                null,
            ),
        )
        try {
            ActivationRuntime.resetForTest()
            robotLicenseProvider = { false }
            for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
                for ((expectedKind, expectedText, view) in cases) {
                    notifications.cancelAll()
                    context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
                    RobotAlerts.resetBootAlertClearedForTest()
                    RobotWatchdog.arm(context)
                    assertEquals(1, alarms().size)
                    RobotWatchdog.licenseRoundRunner = { view }

                    RobotWatchdogReceiver().onReceive(context, Intent(action))

                    val label = "$action/${expectedKind.name}"
                    assertEquals(label, expectedKind.name, state.activeAlertKind)
                    assertEquals(
                        label,
                        expectedText,
                        requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
                    )
                    assertTrue(label, alarms().isEmpty())
                    assertTrue(label, state.keepAliveStoppedForLicense)
                    assertFalse(label, state.keepAliveStoppedForUnconfirmedClock)
                    assertFalse(label, state.keepAliveStartRefused)
                }
            }
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test fun `onBootOrUpdate re-alerts on confirmed INVALID when keepAliveStoppedForLicense was already true and in Play mode`() {
        val state = RobotWatchState(context)
        try {
            ActivationRuntime.resetForTest()
            KeepAlive.enabled = { false }
            robotLicenseProvider = { false }
            RobotWatchdog.licenseRoundRunner = {
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                )
            }
            for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
                notifications.cancelAll()
                context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
                assertTrue(RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
                notifications.cancelAll() // reinício/atualização esvazia a bandeja
                RobotAlerts.resetBootAlertClearedForTest()
                state.setKeepAliveLicenseState(
                    stoppedForLicense = true,
                    stoppedForUnconfirmedClock = false,
                    startRefused = false,
                )
                RobotWatchdog.arm(context)

                RobotWatchdogReceiver().onReceive(context, Intent(action))

                assertEquals(action, RobotAlertKind.PLANO_VENCIDO.name, state.activeAlertKind)
                assertEquals(
                    action,
                    RobotAlerts.TEXT_PLANO_VENCIDO,
                    requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
                )
                assertTrue(action, alarms().isEmpty())
                assertTrue(action, state.keepAliveStoppedForLicense)
                assertFalse(action, state.keepAliveStoppedForUnconfirmedClock)
            }
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test fun `onBootOrUpdate skips licenseRound and alert when paused or POST_NOTIFICATIONS denied but alerts during hourly pause`() {
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        var roundCalls = 0
        try {
            ActivationRuntime.resetForTest()
            robotLicenseProvider = { false }
            RobotWatchdog.licenseRoundRunner = {
                roundCalls++
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                )
            }

            // 1) Pausado pela dona: não chama licenseRoundRunner e não alerta.
            settings.paused = true
            roundCalls = 0
            RobotWatchdog.arm(context)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals("pausado pela dona não chama licenseRound", 0, roundCalls)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertTrue(alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)

            // 2) Parado por segurança: também não chama licenseRoundRunner e não alerta.
            settings.setPausedByOwner(context, false)
            assertTrue(settings.pauseForSafety())
            RobotAlerts.resetBootAlertClearedForTest()
            roundCalls = 0
            RobotWatchdog.arm(context)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals("parado por segurança não chama licenseRound", 0, roundCalls)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertTrue(alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)

            // 3) POST_NOTIFICATIONS negado: não chama licenseRoundRunner e não alerta.
            settings.setPausedByOwner(context, false)
            shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            RobotAlerts.resetBootAlertClearedForTest()
            roundCalls = 0
            RobotWatchdog.arm(context)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals("sem POST_NOTIFICATIONS não chama licenseRound", 0, roundCalls)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertTrue(alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)

            // 4) Pausa horária com permissão: chama licenseRoundRunner e alerta.
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            settings.pauseForGlobalHourlyLimit()
            RobotAlerts.resetBootAlertClearedForTest()
            roundCalls = 0
            RobotWatchdog.arm(context)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals("pausa horária ainda chama licenseRound", 1, roundCalls)
            assertEquals(RobotAlertKind.PLANO_VENCIDO.name, state.activeAlertKind)
            assertEquals(
                RobotAlerts.TEXT_PLANO_VENCIDO,
                requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            assertTrue(alarms().isEmpty())
            assertTrue(state.keepAliveStoppedForLicense)
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test fun `onBootOrUpdate keeps alarm armed and skips alert and licenseRound when INVALID is unconfirmedClock`() {
        val keysDir = File(context.cacheDir, "wd-boot-unconfirmed-${System.nanoTime()}").apply { mkdirs() }
        val state = RobotWatchState(context)
        var roundCalls = 0
        try {
            val t0 = Instant.parse("2026-03-18T15:00:00Z")
            var fakeNow = t0
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore(), uptime = { 0L }) { fakeNow }
            runBlocking { controller.initialize() }
            ActivationRuntime.setForTest(controller)
            robotLicenseProvider = ::readLicenseFromActivation
            RobotWatchdog.licenseRoundRunner = { roundCalls++; null }
            val issued = keys.issuer(issuedAt = t0).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
            fakeNow = issued.expiresAt.plus(Duration.ofDays(3))
            assertTrue(controller.expiredByUnconfirmedClock())

            RobotWatchdog.cancel(context)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

            assertEquals("data não confirmada não roda licenseRound no boot", 0, roundCalls)
            assertNull("data não confirmada não levanta alerta no boot", alert())
            assertNull(state.activeAlertKind)
            assertEquals("data não confirmada mantém alarme armado", 1, alarms().size)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(state.keepAliveStoppedForUnconfirmedClock)
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
            keysDir.deleteRecursively()
        }
    }

    @Test fun `onBootOrUpdate keeps alarm armed and skips alert and cancel when license becomes VALID during licenseRound or stillInvalid`() {
        val state = RobotWatchState(context)
        try {
            ActivationRuntime.resetForTest()
            var roundCalls = 0
            RobotWatchdog.licenseRoundRunner = {
                roundCalls++
                ActivationView(
                    initialized = true,
                    deviceCode = "ABCD-EFGH",
                    activated = false,
                    problem = ActivationProblem.PAID_EXPIRED,
                )
            }

            // 1) Volta a VALID durante licenseRound.
            var reads = 0
            robotLicenseProvider = { ++reads >= 2 }
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals(1, roundCalls)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertEquals(1, alarms().size)
            assertFalse(state.keepAliveStoppedForLicense)

            // 2) Volta a VALID durante stillInvalid dentro de raiseLicenseAlert.
            RobotAlerts.resetBootAlertClearedForTest()
            state.clearKeepAliveFlags(clearPermanentFailure = true)
            roundCalls = 0
            reads = 0
            robotLicenseProvider = { ++reads >= 3 }
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals(1, roundCalls)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertEquals(1, alarms().size)
            assertFalse(state.keepAliveStoppedForLicense)
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
        }
    }
}
