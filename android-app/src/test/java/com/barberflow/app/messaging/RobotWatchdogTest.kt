package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStorageException
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.CorruptedActivationStorageException
import com.barberflow.app.activation.FileActivationStore
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import com.barberflow.app.licensing.LicenseVerifier
import java.io.File
import java.time.Instant
import java.util.UUID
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

/** O vigia (spec C): funciona com ou sem o modo "robô ligado", só religa o que está desconectado e avisa na segunda vez. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotWatchdogTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background
    private val originalClock = RobotWatchdog.clock
    private var rebinds = 0
    private val starts = mutableListOf<Intent>()
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private fun alert(): Notification? = shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")
    private fun alarms() = shadowOf(alarmManager).scheduledAlarms

    @Before fun configuredAndDisconnected() {
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        MessagingSettings(context).apply { setListenerConnected(false); operationalEnabled = true; paused = false }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, intent -> starts += intent }
        rebinds = 0
        AppStartup.listenerRebinder = { rebinds++ }
        grantListener(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        RobotWatchdog.clock = originalClock
        RobotWatchdogReceiver.resetTickInFlightForTest()
        RoboLigadoService.setRunningForTest(false)
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        AppDatabase.resetForTest()
    }

    // ---------- o alarme ----------

    @Test fun `arm schedules one inexact allow-while-idle alarm about ten minutes out to an explicit immutable receiver`() {
        RobotWatchdog.arm(context)
        val all = alarms()
        assertEquals(1, all.size)
        val alarm = all.single()
        assertTrue("setAndAllowWhileIdle", alarm.allowWhileIdle)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
        val delay = alarm.triggerAtTime - SystemClock.elapsedRealtime()
        assertTrue("cerca de 10 min, não $delay", delay in 9 * 60_000L..11 * 60_000L)

        val shadow = shadowOf(alarm.operation)
        assertTrue(shadow.isBroadcastIntent)
        assertEquals(RobotWatchdogReceiver::class.java.name, shadow.savedIntent.component!!.className)
        assertEquals(RobotWatchdog.ACTION_TICK, shadow.savedIntent.action)
        assertTrue("FLAG_IMMUTABLE", shadow.flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `arming twice never leaves two alarms`() {
        RobotWatchdog.arm(context)
        RobotWatchdog.arm(context)
        assertEquals(1, alarms().size)
    }

    @Test fun `ensureArmed arms when nothing is scheduled and leaves a healthy alarm alone`() {
        RobotWatchdog.ensureArmed(context)
        assertEquals(1, alarms().size)
        val first = alarms().single().triggerAtTime
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(1))
        RobotWatchdog.ensureArmed(context)
        assertEquals("abrir o app não empurra o vigia para depois", first, alarms().single().triggerAtTime)
    }

    @Test fun `ensureArmed re-arms when the recorded tick time has long passed`() {
        RobotWatchdog.arm(context)
        RobotWatchState(context).nextTickAt = System.currentTimeMillis() - 60 * 60_000L
        alarms().toList().forEach { alarmManager.cancel(it.operation!!) }
        RobotWatchdog.ensureArmed(context)
        assertEquals(1, alarms().size)
    }

    /**
     * "Forçar parada" até o Android 14: o sistema apaga o alarme e deixa vivo o PendingIntent (medido no simulador, 15 de 15).
     * Tira o alarme pelo AlarmManager: `scheduledAlarms.clear()` mexe só numa cópia da lista.
     */
    private fun forceStopKeepingPendingIntent() {
        fun pending() = PendingIntent.getBroadcast(
            context,
            7103,
            Intent(context, RobotWatchdogReceiver::class.java).setAction(RobotWatchdog.ACTION_TICK),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.cancel(requireNotNull(pending()))
        assertTrue("o alarme sumiu", alarms().isEmpty())
        assertNotNull("o PendingIntent continua existindo", pending())
    }

    @Test fun `ensureArmed brings back the alarm a force stop erased, at the time it already had`() {
        RobotWatchdog.arm(context)
        val planned = alarms().single().triggerAtTime
        val stamp = RobotWatchState(context).nextTickAt
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(2))
        forceStopKeepingPendingIntent()

        RobotWatchdog.ensureArmed(context)

        assertEquals("o vigia voltou", 1, alarms().size)
        assertEquals("na hora que já estava marcada, sem empurrar", planned, alarms().single().triggerAtTime)
        assertEquals("o carimbo não muda", stamp, RobotWatchState(context).nextTickAt)
    }

    @Test fun `ensureArmed brings back an alarm erased after its time, one minute from now`() {
        RobotWatchdog.arm(context)
        forceStopKeepingPendingIntent()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(13))

        RobotWatchdog.ensureArmed(context)

        assertEquals(1, alarms().size)
        // Não na hora: o ouvinte pode estar se religando neste instante, e a rodada contaria uma queda que não houve.
        assertEquals(60_000L, alarms().single().triggerAtTime - SystemClock.elapsedRealtime())
    }

    @Test fun `a wall clock corrected forward does not bring the round earlier`() {
        RobotWatchdog.arm(context)
        val planned = alarms().single().triggerAtTime
        // O celular acertou o relógio 9 min para a frente: pela hora de parede faltaria 1 min, mas só passou um instante.
        RobotWatchState(context).nextTickAt = System.currentTimeMillis() + 60_000L

        RobotWatchdog.ensureArmed(context)

        assertEquals(planned, alarms().single().triggerAtTime)
    }

    @Test fun `opening the app after a force stop brings the alarm back`() {
        RobotWatchdog.arm(context)
        forceStopKeepingPendingIntent()

        reconcileRobotExtras(context)

        assertEquals(1, alarms().size)
    }

    @Test fun `ensureArmed does nothing for a robot that is not configured`() {
        MessagingSettings(context).clearLocalData()
        RobotWatchdog.ensureArmed(context)
        assertTrue(alarms().isEmpty())
    }

    @Test fun `cancel removes the alarm`() {
        RobotWatchdog.arm(context)
        RobotWatchdog.cancel(context)
        assertTrue(alarms().isEmpty())
    }

    // ---------- a rodada ----------

    @Test fun `a run re-arms the next one while the robot is configured and licensed`() {
        RobotWatchdog.run(context)
        assertEquals(1, alarms().size)
    }

    @Test fun `run arms the next alarm before reading the license and keeps it if the license check throws`() {
        val nowMs = 1_700_000_000_000L
        RobotWatchdog.clock = { nowMs }
        RobotWatchdog.arm(context)
        alarms().toList().forEach { alarmManager.cancel(it.operation!!) }
        var alarmsDuringLicenseCheck = -1
        robotLicenseProvider = {
            alarmsDuringLicenseCheck = alarms().size
            throw IllegalStateException("leitura de licença falhou")
        }

        RobotWatchdog.run(context)

        assertEquals("o próximo alarme já deve estar armado antes de ler a licença", 1, alarmsDuringLicenseCheck)
        assertEquals("mesmo se a leitura de licença falhar, o vigia continua armado", 1, alarms().size)
        assertTrue("nextTickAt foi renovado para o próximo alarme", RobotWatchState(context).nextTickAt > nowMs)
    }

    @Test fun `a fired tick clears nextTickAt right away so ensureArmed re-arms even with the old PendingIntent still alive`() {
        val nowMs = 1_700_000_000_000L
        RobotWatchdog.clock = { nowMs }
        // No Android o PendingIntent continua existindo depois que o alarme dispara (FLAG_NO_CREATE não prova alarme
        // armado). Aqui o PendingIntent fica vivo de propósito (alarme ainda listado), como no aparelho.
        RobotWatchdog.arm(context)
        val first = alarms().single().triggerAtTime
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(1))

        // Simula o executor de fundo travado: o tick chega, mas a rodada não roda.
        RobotWatchdog.background = { }
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("início do tick zera nextTickAt", 0L, RobotWatchState(context).nextTickAt)

        RobotWatchdog.ensureArmed(context)

        assertTrue("ensureArmed percebe nextTickAt zerado e rearma", alarms().single().triggerAtTime > first)
        assertTrue(RobotWatchState(context).nextTickAt > nowMs)
    }

    @Test fun `connected listener is never touched by a run, however many`() {
        MessagingSettings(context).setListenerConnected(true)
        repeat(5) { RobotWatchdog.run(context) }
        assertEquals("recover NUNCA com o ouvinte conectado", 0, rebinds)
        assertNull(alert())
    }

    @Test fun `a connected robot with battery optimization on gets the battery reminder, never while paused`() {
        context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        fun reminder() = shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID)
        MessagingSettings(context).setListenerConnected(true)
        MessagingSettings(context).paused = true
        RobotWatchdog.run(context)
        assertNull("pausado pela dona: sem lembrete", reminder())
        MessagingSettings(context).paused = false
        RobotWatchdog.run(context)
        assertNotNull("bateria com otimização: lembra", reminder())
        shadowOf(context.getSystemService(android.os.PowerManager::class.java)).setIgnoringBatteryOptimizations(context.packageName, true)
        RobotWatchdog.run(context)
        assertNull("bateria liberada: o lembrete sai da bandeja", reminder())
    }

    @Test fun `disconnected with permission - first run recovers and stays quiet, second run still down raises DESCONECTADO`() {
        RobotWatchdog.run(context)
        assertEquals(1, rebinds)
        assertNull("uma queda de poucos minutos não avisa", alert())

        RobotWatchdog.run(context)
        assertEquals("tenta religar de novo", 2, rebinds)
        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_DESCONECTADO, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals(RobotAlerts.CHANNEL_PARADO, raised.channelId)
    }

    @Test fun `watchdog tries to recover before raising DESCONECTADO and stays quiet if recovery reconnects`() {
        RobotWatchState(context).disconnectedStrikes = 1
        var hadAlertDuringRecover = false
        AppStartup.listenerRebinder = {
            rebinds++
            hadAlertDuringRecover = alert() != null
            MessagingSettings(context).setListenerConnected(true)
        }

        RobotWatchdog.run(context)

        assertEquals("tentou religar", 1, rebinds)
        assertFalse("não pode levantar aviso antes de tentar religar", hadAlertDuringRecover)
        assertNull("se o recover reconectou o ouvinte, não levanta aviso DESCONECTADO", alert())
        assertEquals(0, RobotWatchState(context).disconnectedStrikes)
    }

    @Test fun `watchdog calls recover before raising DESCONECTADO even when recovery does not reconnect`() {
        RobotWatchState(context).disconnectedStrikes = 1
        var hadAlertDuringRecover = false
        AppStartup.listenerRebinder = {
            rebinds++
            hadAlertDuringRecover = alert() != null
        }

        RobotWatchdog.run(context)

        assertEquals(1, rebinds)
        assertFalse("recover tem de rodar antes de postar o aviso DESCONECTADO", hadAlertDuringRecover)
        assertEquals(
            RobotAlerts.TEXT_DESCONECTADO,
            requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
        )
    }

    @Test fun `third and fourth runs still down do not ring again`() {
        repeat(2) { RobotWatchdog.run(context) }
        val shadow = shadowOf(notifications)
        assertEquals(1, shadow.size())
        repeat(3) { RobotWatchdog.run(context) }
        assertEquals("um toque por parada", 1, shadow.size())
    }

    @Test fun `a disconnect that came back within the interval never alerts`() {
        RobotWatchdog.run(context) // caiu, tentou religar
        MessagingSettings(context).setListenerConnected(true) // voltou
        RobotWatchdog.run(context)
        MessagingSettings(context).setListenerConnected(false) // caiu de novo, outra queda
        RobotWatchdog.run(context)
        assertNull("a queda nova começa a contar do zero", alert())
        assertEquals(1, RobotWatchState(context).disconnectedStrikes)
    }

    @Test fun `without the notification permission it never tries to recover, and raises the permission alert once`() {
        grantListener(false)
        RobotWatchdog.run(context)
        assertEquals(0, rebinds)
        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_PERMISSAO, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals(RobotAlerts.CHANNEL_PARADO, raised.channelId)

        repeat(3) { RobotWatchdog.run(context) }
        assertEquals("um toque por parada", 1, shadowOf(notifications).size())
        assertEquals(0, rebinds)
    }

    @Test fun `the permission alert from the watchdog never fires for a paused robot or one that is not configured`() {
        grantListener(false)
        MessagingSettings(context).paused = true // configurando ou pausado pela dona: o robô liga com a permissão em mãos
        repeat(3) { RobotWatchdog.run(context) }
        assertNull(alert())

        MessagingSettings(context).clearLocalData()
        repeat(3) { RobotWatchdog.run(context) }
        assertNull(alert())
    }

    @Test fun `the permission alert from the watchdog is dropped when the owner pauses right before it posts`() {
        grantListener(false)
        val settings = MessagingSettings(context)
        // Mesma regra de entrega que o vigia usa: a condição é conferida de novo na hora de postar.
        settings.paused = true
        assertFalse(RobotAlerts(context).raise(RobotAlertKind.PERMISSAO) { settings.alertStillApplies(RobotAlertKind.PERMISSAO) })
        assertNull(alert())
    }

    @Test fun `a robot paused by the owner is still recovered but never alerts`() {
        MessagingSettings(context).paused = true
        repeat(3) { RobotWatchdog.run(context) }
        assertEquals(3, rebinds)
        assertNull(alert())
    }

    @Test fun `the watchdog, boot and package replaced never unpause a robot paused by the owner or for safety`() {
        val pauses: List<Pair<String, () -> Unit>> = listOf(
            "pausa da dona" to { MessagingSettings(context).paused = true },
            "pausa de segurança" to { MessagingSettings(context).pauseForSafety() },
        )
        for ((label, pause) in pauses) {
            MessagingSettings(context).paused = false
            pause()
            assertTrue("$label: começa pausado", MessagingSettings(context).paused)
            repeat(3) { RobotWatchdog.run(context) }
            assertTrue("$label: o vigia não tira a pausa", MessagingSettings(context).paused)
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            RobotWatchdog.run(context)
            assertTrue("$label: religar o celular ou atualizar o app não tira a pausa", MessagingSettings(context).paused)
        }
    }

    @Test fun `a robot never configured does nothing, is not re-armed and the keep-alive is stopped`() {
        MessagingSettings(context).clearLocalData()
        RobotWatchdog.arm(context) // alarme antigo
        repeat(3) { RobotWatchdog.run(context) }
        assertEquals(0, rebinds)
        assertNull(alert())
        assertTrue("sem robô configurado o vigia se desliga", alarms().isEmpty())
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `when the license ends the watchdog stops itself and the keep-alive`() {
        robotLicenseProvider = { false }
        RobotWatchdog.run(context)
        assertEquals(0, rebinds)
        assertTrue(alarms().isEmpty())
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `when license is lost with robot enabled watchdog posts one activation alert opening Activation before cancelling`() {
        RobotWatchdog.arm(context)
        assertEquals(1, alarms().size)
        robotLicenseProvider = { false }

        RobotWatchdog.run(context)

        assertEquals(0, rebinds)
        assertTrue("o vigia se desliga depois de avisar", alarms().isEmpty())
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.CHANNEL_PARADO, raised.channelId)
        assertEquals(RobotAlerts.TITLE_STOPPED, raised.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            "O Salão em Dia não está ativado neste aparelho; o robô parou. Toque para ativar.",
            raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
        )
        val pending = requireNotNull(raised.contentIntent)
        val shadowPending = shadowOf(pending)
        assertTrue(shadowPending.isActivityIntent)
        assertEquals(MainActivity::class.java.name, shadowPending.savedIntent.component!!.className)
        assertTrue("toque deve abrir Ativação", MainActivity.wantsOpenActivation(shadowPending.savedIntent))
        assertTrue("FLAG_IMMUTABLE", shadowPending.flags and PendingIntent.FLAG_IMMUTABLE != 0)

        // Uma segunda rodada sem licença não reposta o mesmo aviso.
        RobotWatchdog.run(context)
        assertEquals("um toque só por perda de ativação", 1, shadowOf(notifications).size())

        // Sem licença, clearIfRunning não pode apagar o aviso de ativação mesmo com o ouvinte conectado.
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        RobotAlerts(context).clearIfRunning(settings, licensed = false)
        assertNotNull("aviso de ativação continua até ativar", alert())

        // Ao ativar o aparelho, clearActivationAlert remove o aviso (sem tocar em outros tipos de aviso).
        RobotAlerts(context).clearActivationAlert()
        assertNull("aviso de ativação limpo após ativar", alert())

        RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO)
        assertNotNull(alert())
        RobotAlerts(context).clearActivationAlert()
        assertNotNull("clearActivationAlert não apaga aviso de outro tipo", alert())
        RobotAlerts(context).clear()

        // Sem robô configurado, não pode postar aviso de ativação.
        settings.clearLocalData()
        RobotWatchdog.run(context)
        assertNull("robô nunca ligado não posta aviso de ativação", alert())
    }

    @Test fun `no license with paused robot turns watchdog off without alarm`() {
        MessagingSettings(context).paused = true
        RobotWatchdog.arm(context)
        assertEquals(1, alarms().size)
        robotLicenseProvider = { false }

        RobotWatchdog.run(context)

        assertEquals(0, rebinds)
        assertNull("robô pausado sem licença não levanta alarme de ativação", alert())
        assertTrue("o vigia continua se desligando sem licença", alarms().isEmpty())
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
    }

    @Test fun `no license during the hourly-limit pause still alarms, since that pause ends by itself`() {
        val settings = MessagingSettings(context)
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.paused)
        RobotWatchdog.arm(context)
        robotLicenseProvider = { false }

        RobotWatchdog.run(context)

        assertNotNull("pausa da hora volta sozinha: sem licença o robô ficaria calado sem aviso", alert())
        assertTrue("o vigia continua se desligando sem licença", alarms().isEmpty())
    }

    @Test fun `a run delivers a pending alert signal that nobody drained`() {
        val settings = MessagingSettings(context)
        MessagingSettings(context).setListenerConnected(true)
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        RobotWatchdog.run(context)
        assertNotNull(alert())
    }

    // ---------- pausa da hora: ela volta sozinha, então queda e permissão perdida precisam avisar ----------

    @Test fun `during the hourly-limit pause a listener that stays down raises DESCONECTADO on the second run`() {
        MessagingSettings(context).pauseForGlobalHourlyLimit()
        assertTrue(MessagingSettings(context).paused)

        RobotWatchdog.run(context)
        assertEquals("a 1ª rodada só religa", 1, rebinds)
        assertEquals("só o aviso quieto da pausa", "PAUSA_HORA", RobotWatchState(context).activeAlertKind)

        RobotWatchdog.run(context)
        assertEquals(2, rebinds)
        assertEquals("DESCONECTADO", RobotWatchState(context).activeAlertKind)
        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_DESCONECTADO, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals(RobotAlerts.CHANNEL_PARADO, raised.channelId)
    }

    @Test fun `during the hourly-limit pause a revoked notification permission raises PERMISSAO and never tries to recover`() {
        grantListener(false)
        MessagingSettings(context).pauseForGlobalHourlyLimit()

        RobotWatchdog.run(context)

        assertEquals(0, rebinds)
        assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)
        assertEquals(
            RobotAlerts.TEXT_PERMISSAO,
            requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
        )
    }

    @Test fun `a safety pause that is not the hourly limit keeps DESCONECTADO and PERMISSAO quiet`() {
        MessagingSettings(context).pauseForSafety()
        repeat(3) { RobotWatchdog.run(context) }
        assertEquals("só religa, em silêncio", 3, rebinds)
        assertEquals("o aviso é o da parada, não o de queda", "FALHAS", RobotWatchState(context).activeAlertKind)

        grantListener(false)
        repeat(2) { RobotWatchdog.run(context) }
        assertEquals("FALHAS", RobotWatchState(context).activeAlertKind)
        assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    // ---------- o receptor ----------

    @Test fun `boot with the listener still down asks Android to rebind right away, not only on the next tick`() {
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("achado 3 da caça C: o boot já chama recover", 1, rebinds)
        assertEquals(1, RobotWatchState(context).disconnectedStrikes)
    }

    @Test fun `the alarm broadcast runs the tick even without goAsync support`() {
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals("sem ouvinte conectado e com permissão: tentou religar", 1, rebinds)
        assertEquals(1, alarms().size)
    }

    @Test fun `a late alarm is measured in the robot diary even though the receiver clears the tick time first`() {
        context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).edit().clear().commit()
        RobotWatchState(context).nextTickAt = System.currentTimeMillis() - 20 * 60_000L
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        val late = RobotDiary(context).events().single { it.type == RobotDiary.VIGIA_ATRASOU }
        assertTrue("atraso de ~20 min medido, veio ${late.value}", late.value in 19 * 60_000L..21 * 60_000L)
    }

    @Test fun `boot and package replaced arm the watchdog and start the keep-alive when the robot is configured`() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            alarms().toList().forEach { alarmManager.cancel(it.operation!!) }
            starts.clear()
            RobotWatchdogReceiver().onReceive(context, Intent(action))
            assertEquals("$action arma o vigia", 1, alarms().size)
            assertEquals("$action liga o modo", 1, starts.size)
        }
    }

    @Test fun `after a boot the first tick already alerts when the listener never came back and permission exists`() {
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull("o boot em si não avisa", alert())
        assertEquals("o boot já tenta religar o ouvinte desconectado", 1, rebinds)
        RobotWatchdog.run(context) // ~10 min depois, ainda desconectado
        assertNotNull(alert())
        assertEquals("tenta religar de novo na primeira rodada antes de avisar", 2, rebinds)
    }

    @Test fun `boot and package replaced recover a disconnected listener with permission right away`() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            rebinds = 0
            MessagingSettings(context).setListenerConnected(false)
            grantListener(true)
            RobotWatchdogReceiver().onReceive(context, Intent(action))
            assertEquals("$action deve tentar religar ouvinte desconectado com permissão", 1, rebinds)
        }

        // Ouvinte já conectado: nunca toca nele no boot ou atualização.
        rebinds = 0
        MessagingSettings(context).setListenerConnected(true)
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals("ouvinte conectado não sofre rebind no boot/atualização", 0, rebinds)

        // Sem permissão: nunca tenta religar no boot ou atualização.
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals("sem permissão não tenta religar no boot/atualização", 0, rebinds)
    }

    @Test fun `after a boot with the listener back the first tick stays quiet`() {
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals("a atualização já tenta religar enquanto está desconectado", 1, rebinds)
        MessagingSettings(context).setListenerConnected(true)
        RobotWatchdog.run(context)
        assertNull(alert())
        assertEquals("com o ouvinte de volta, a primeira rodada não toca nele", 1, rebinds)
        assertEquals(0, RobotWatchState(context).disconnectedStrikes)
    }

    @Test fun `after a boot without the notification permission nothing is counted`() {
        grantListener(false)
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(0, RobotWatchState(context).disconnectedStrikes)
        RobotWatchdog.run(context)
        assertEquals("robô ligado e sem permissão: é o aviso de permissão, não o de desconexão", RobotAlerts.TEXT_PERMISSAO,
            requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals(0, RobotWatchState(context).disconnectedStrikes)
    }

    @Test fun `after a boot with the listener already connected nothing is counted against it`() {
        MessagingSettings(context).setListenerConnected(true)
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("o Android já religou o ouvinte antes do aviso de boot chegar", 0, RobotWatchState(context).disconnectedStrikes)
        assertEquals(1, alarms().size)
        MessagingSettings(context).setListenerConnected(false) // uma queda curta junto da primeira rodada
        RobotWatchdog.run(context)
        assertNull("sem a tolerância de duas rodadas seria um falso alarme", alert())
    }

    @Test fun `boot and package replaced do nothing for a robot that is not configured`() {
        MessagingSettings(context).clearLocalData()
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            RobotWatchdogReceiver().onReceive(context, Intent(action))
        }
        assertTrue(alarms().isEmpty())
        assertTrue(starts.isEmpty())
    }

    @Test fun `boot without the keep-alive flag still arms the watchdog`() {
        KeepAlive.enabled = { false }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, alarms().size)
        assertTrue(starts.isEmpty())
    }

    @Test fun `unknown broadcast actions are ignored`() {
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_USER_PRESENT))
        RobotWatchdogReceiver().onReceive(context, Intent())
        assertTrue(alarms().isEmpty())
        assertEquals(0, rebinds)
    }

    @Test fun `the receiver is declared in the manifest for boot and for package replaced`() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val found = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue("$action sem receptor no manifest", found.any { it.activityInfo.name == RobotWatchdogReceiver::class.java.name })
        }
    }

    // ---------- lembrete de bateria não fica preso na bandeja quando o robô para de valer ----------

    private fun batteryReminder(): Notification? = shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID)

    private fun postBatteryReminder() {
        BatteryReminder(context).check(false)
        assertNotNull("o lembrete subiu", batteryReminder())
    }

    @Test fun `turning the robot off removes the battery reminder from the tray`() {
        postBatteryReminder()
        MessagingSettings(context).operationalEnabled = false

        RobotWatchdog.run(context)

        assertNull("robô desligado: o lembrete de bateria perdeu o sentido", batteryReminder())
    }

    @Test fun `losing the license removes the battery reminder from the tray`() {
        postBatteryReminder()
        robotLicenseProvider = { false }

        RobotWatchdog.run(context)

        assertNull("sem licença o robô não roda: o lembrete de bateria perdeu o sentido", batteryReminder())
    }

    @Test fun `erasing the data removes the battery reminder from the tray`() {
        postBatteryReminder()

        stopRobotExtras(context)

        assertNull("dados apagados: o lembrete de bateria perdeu o sentido", batteryReminder())
    }

    @Test fun `watchdog removes the battery reminder when battery is unrestricted even while paused or disconnected`() {
        val powerManager = context.getSystemService(android.os.PowerManager::class.java)
        val reminderPrefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)

        // 1) Robô pausado (ex.: pausa de segurança) com bateria liberada: lembrete sai da bandeja.
        reminderPrefs.edit().clear().commit()
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
        postBatteryReminder()
        MessagingSettings(context).apply { setListenerConnected(true); paused = true }
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)

        RobotWatchdog.run(context)

        assertNull("bateria liberada com robô pausado deve tirar o lembrete", batteryReminder())

        // 2) Ouvinte desconectado com bateria liberada: lembrete sai da bandeja.
        reminderPrefs.edit().clear().commit()
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
        postBatteryReminder()
        MessagingSettings(context).apply { setListenerConnected(false); paused = false }
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)

        RobotWatchdog.run(context)

        assertNull("bateria liberada com ouvinte desconectado deve tirar o lembrete", batteryReminder())

        // 3) Sem permissão de ouvinte e com bateria liberada: lembrete sai da bandeja.
        reminderPrefs.edit().clear().commit()
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
        postBatteryReminder()
        grantListener(false)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)

        RobotWatchdog.run(context)

        assertNull("bateria liberada mesmo sem permissão de ouvinte deve tirar o lembrete", batteryReminder())

        // 4) Continua valendo: robô pausado com bateria restrita nunca gera aviso novo.
        reminderPrefs.edit().clear().commit()
        grantListener(true)
        MessagingSettings(context).apply { setListenerConnected(true); paused = true }
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)

        RobotWatchdog.run(context)

        assertNull("robô pausado com bateria restrita continua sem aviso novo", batteryReminder())
    }

    // ---------- corrida da licença voltando durante a rodada do vigia ----------

    @Test fun `if the license comes back during licenseRound the watchdog stays alive, posts no activation alert and runs the normal check`() {
        RobotWatchdog.arm(context)
        var licenseReads = 0
        // 1ª leitura vê sem licença; depois de licenseRound a licença já foi ativada.
        robotLicenseProvider = { ++licenseReads >= 2 }

        RobotWatchdog.run(context)

        assertNull("licença voltou antes de avisar: não pode postar aviso de não ativado", alert())
        assertEquals("o vigia continua armado", 1, alarms().size)
        assertNull("não pode parar o KeepAlive quando a licença voltou", shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
        assertEquals("deve seguir a rodada normal e tentar religar o ouvinte", 1, rebinds)
    }

    @Test fun `if the license comes back right before raising the activation alert the stillValid check drops it and keeps the robot running`() {
        RobotWatchdog.arm(context)
        var licenseReads = 0
        // 1ª e 2ª leituras veem sem licença; 3ª (dentro do stillValid do raise) já vê a licença ativa.
        robotLicenseProvider = { ++licenseReads >= 3 }

        RobotWatchdog.run(context)

        assertNull("stillValid deve impedir o aviso quando a licença volta antes de postar", alert())
        assertEquals("o vigia continua armado", 1, alarms().size)
        assertNull("não pode parar o KeepAlive quando a licença voltou", shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)
        assertEquals("deve seguir a rodada normal", 1, rebinds)
    }

    @Test fun `watchdog does not treat a custom license provider as confirmed license without real activation`() {
        val keysDir = File(context.cacheDir, "wd-keys-${System.nanoTime()}").apply { mkdirs() }
        try {
            val fixedNow = Instant.parse("2026-03-18T15:00:00Z")
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { fixedNow }
            runBlocking { controller.initialize() }
            ActivationRuntime.setForTest(controller)

            MessagingSettings(context).setListenerConnected(true)
            robotLicenseProvider = { true }
            RobotAlerts(context).raise(RobotAlertKind.ATIVACAO)
            RobotWatchState(context).keepAliveStoppedForLicense = true
            starts.clear()

            RobotWatchdog.run(context)

            assertNotNull("sem ativação real válida o provedor customizado não limpa o aviso", alert())
            assertEquals("ATIVACAO", RobotWatchState(context).activeAlertKind)
            assertTrue("sem ativação real válida não gasta keepAliveStoppedForLicense", RobotWatchState(context).keepAliveStoppedForLicense)
            assertTrue("sem ativação real válida não religa o modo robô ligado", starts.isEmpty())

            // Com ativação real válida pelo caminho de produção, o aviso sai e o modo volta.
            val issued = keys.issuer(issuedAt = fixedNow).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
            robotLicenseProvider = ::readLicenseFromActivation

            RobotWatchdog.run(context)

            assertNull("ativação real válida limpa o aviso", alert())
            assertFalse("ativação real válida gasta a marca ao religar", RobotWatchState(context).keepAliveStoppedForLicense)
            assertEquals("ativação real válida religa o modo robô ligado", 1, starts.size)
        } finally {
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `boot and update record keepAliveStartRefused on start refusal, clear it on accept and clear both when Play disables keep-alive`() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            for (marcaAntes in listOf(true, false)) {
                RobotWatchState(context).keepAliveStoppedForLicense = marcaAntes
                RobotWatchState(context).keepAliveStartRefused = false
                KeepAlive.starter = { _, _ -> throw ForegroundServiceStartNotAllowedException("segundo plano") }

                RobotWatchdogReceiver().onReceive(context, Intent(action))

                assertTrue(
                    "$action recusado pelo Android tem de ligar keepAliveStartRefused (marca antes: $marcaAntes)",
                    RobotWatchState(context).keepAliveStartRefused,
                )
                assertFalse(
                    "$action recusado com licença válida não pode usar keepAliveStoppedForLicense (marca antes: $marcaAntes)",
                    RobotWatchState(context).keepAliveStoppedForLicense,
                )
            }
        }

        starts.clear()
        KeepAlive.starter = { _, intent -> starts += intent }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, starts.size)
        assertFalse("aceite no boot apaga keepAliveStartRefused", RobotWatchState(context).keepAliveStartRefused)
        assertFalse("aceite no boot mantém keepAliveStoppedForLicense apagada", RobotWatchState(context).keepAliveStoppedForLicense)

        starts.clear()
        KeepAlive.enabled = { false }
        RobotWatchState(context).keepAliveStoppedForLicense = true
        RobotWatchState(context).keepAliveStartRefused = true
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue("versão Play não chama starter", starts.isEmpty())
        assertFalse("versão Play limpa keepAliveStoppedForLicense no boot", RobotWatchState(context).keepAliveStoppedForLicense)
        assertFalse("versão Play limpa keepAliveStartRefused no boot", RobotWatchState(context).keepAliveStartRefused)
    }

    @Test fun `boot with refused keep-alive and clock change a minute later retries keep-alive without alerting disconnection, then the ten-minute tick alerts`() {
        var nowMs = 1_700_000_000_000L
        RobotWatchdog.clock = { nowMs }
        var refusedAttempts = 0
        KeepAlive.starter = { _, _ ->
            refusedAttempts++
            throw ForegroundServiceStartNotAllowedException("segundo plano")
        }

        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("boot já tenta religar o ouvinte desconectado", 1, rebinds)
        assertEquals(1, RobotWatchState(context).disconnectedStrikes)
        assertEquals(1, refusedAttempts)
        assertNull(alert())
        assertTrue(RobotWatchState(context).keepAliveStartRefused)
        assertFalse(RobotWatchState(context).keepAliveStoppedForLicense)

        // 1 minuto depois: hora muda enquanto o Android ainda recusa — tenta KeepAlive, mantém a marca e não avisa queda.
        nowMs += 60_000L
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
        assertEquals("mudança de hora tenta religar o modo robô ligado", 2, refusedAttempts)
        assertTrue("recusa repetida mantém keepAliveStartRefused", RobotWatchState(context).keepAliveStartRefused)
        assertNull("mudança de hora após recusa não pode avisar desconexão", alert())
        assertEquals("mudança de hora não mexe em disconnectedStrikes", 1, RobotWatchState(context).disconnectedStrikes)
        assertEquals("mudança de hora não roda recover", 1, rebinds)

        // Outro acerto de hora 1 minuto depois: agora o Android aceita — apaga a recusa e segue sem contar rodada.
        nowMs += 60_000L
        starts.clear()
        KeepAlive.starter = { _, intent -> starts += intent }
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
        assertEquals("mudança de hora religa o modo robô ligado", 1, starts.size)
        assertFalse("início aceito apaga keepAliveStartRefused", RobotWatchState(context).keepAliveStartRefused)
        assertNull("ainda sem aviso de desconexão antes da rodada real", alert())
        assertEquals(1, RobotWatchState(context).disconnectedStrikes)
        assertEquals(1, rebinds)
        KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        RoboLigadoService.setRunningForTest(true)

        // 10 minutos depois: a segunda rodada real do vigia conta e avisa desconexão como hoje.
        nowMs += RobotWatchdog.INTERVAL_MS
        RobotWatchdog.run(context)
        assertEquals("rodada real tenta religar o ouvinte antes de avisar", 2, rebinds)
        assertEquals("com a recusa já apagada, não chama KeepAlive.start de novo", 1, starts.size)
        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TEXT_DESCONECTADO, raised.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
    }

    @Test fun `clock change and watchdog runs with keepAliveStartRefused honor license, pause, disabled robot and disabled keep-alive`() {
        val state = RobotWatchState(context)
        val settings = MessagingSettings(context)
        fun horaMudou() = RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))

        // 1) Mudança de hora sem licença: roda o fluxo padrão de licença expirada sem contar rodada.
        state.disconnectedStrikes = 1
        state.keepAliveStartRefused = true
        robotLicenseProvider = { false }
        starts.clear()
        horaMudou()
        assertTrue("sem licença não tenta ligar na mudança de hora", starts.isEmpty())
        assertEquals("não mexe em disconnectedStrikes", 1, state.disconnectedStrikes)
        assertTrue("fluxo de licença expirada marca keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
        assertFalse("fluxo de licença expirada limpa keepAliveStartRefused", state.keepAliveStartRefused)
        assertTrue("fluxo de licença expirada cancela o alarme", alarms().isEmpty())
        assertEquals(RobotAlertKind.ATIVACAO.name, state.activeAlertKind)
        assertNotNull(alert())

        // 2) Mudança de hora na pausa por limite da hora (volta sozinha): mesma regra de run(), tenta ligar.
        state.keepAliveStoppedForLicense = false
        state.keepAliveStartRefused = true
        RobotAlerts(context).clear()
        robotLicenseProvider = { true }
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.pausedOnlyForHourlyLimit())
        starts.clear()
        horaMudou()
        assertEquals("pausa da hora tenta religar na mudança de hora", 1, starts.size)
        assertFalse("início aceito apaga keepAliveStartRefused", state.keepAliveStartRefused)
        assertEquals("não mexe em disconnectedStrikes", 1, state.disconnectedStrikes)
        KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        RoboLigadoService.setRunningForTest(true)

        // 3) Mudança de hora com robô pausado pelo dono: apaga a recusa e não tenta.
        settings.paused = true
        state.keepAliveStartRefused = true
        starts.clear()
        horaMudou()
        assertTrue("pausado pelo dono não tenta ligar", starts.isEmpty())
        assertFalse("pausado pelo dono apaga keepAliveStartRefused", state.keepAliveStartRefused)

        // 4) Mudança de hora com modo "robô ligado" desativado: apaga a recusa e não tenta.
        settings.paused = false
        KeepAlive.enabled = { false }
        state.keepAliveStartRefused = true
        starts.clear()
        horaMudou()
        assertTrue("modo desativado não tenta ligar", starts.isEmpty())
        assertFalse("modo desativado apaga keepAliveStartRefused", state.keepAliveStartRefused)

        // 5) Mudança de hora com robô desligado de propósito: apaga a recusa e não tenta.
        KeepAlive.enabled = { true }
        settings.operationalEnabled = false
        state.keepAliveStartRefused = true
        starts.clear()
        horaMudou()
        assertTrue("robô desligado não tenta ligar", starts.isEmpty())
        assertFalse("robô desligado apaga keepAliveStartRefused", state.keepAliveStartRefused)

        // 6) Rodadas normais do vigia continuam tentando enquanto recusado e param ao aceitar.
        settings.operationalEnabled = true
        settings.paused = false
        settings.setListenerConnected(true)
        state.keepAliveStartRefused = true
        var refused = 0
        KeepAlive.starter = { _, _ ->
            refused++
            throw ForegroundServiceStartNotAllowedException("segundo plano")
        }
        repeat(2) { RobotWatchdog.run(context) }
        assertEquals("rodadas normais continuam tentando enquanto recusado", 2, refused)
        assertTrue(state.keepAliveStartRefused)
        assertFalse(state.keepAliveStoppedForLicense)

        starts.clear()
        KeepAlive.starter = { _, intent -> starts += intent }
        RobotWatchdog.run(context)
        assertEquals(1, starts.size)
        assertFalse("aceite na rodada normal apaga keepAliveStartRefused", state.keepAliveStartRefused)
        RobotWatchdog.run(context)
        assertEquals("depois de aceito não tenta de novo", 1, starts.size)
        KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        RoboLigadoService.setRunningForTest(true)

        // 7) Rodada normal com robô pausado pelo dono, desligado ou modo desativado apaga a recusa sem tentar.
        settings.paused = true
        state.keepAliveStartRefused = true
        starts.clear()
        RobotWatchdog.run(context)
        assertTrue(starts.isEmpty())
        assertFalse("rodada com robô pausado apaga keepAliveStartRefused", state.keepAliveStartRefused)

        state.keepAliveStartRefused = true
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue("boot com robô pausado pelo dono segue a regra de run() e não sobe KeepAlive", starts.isEmpty())
        assertFalse("boot com robô pausado apaga keepAliveStartRefused", state.keepAliveStartRefused)
        starts.clear()

        settings.paused = false
        KeepAlive.enabled = { false }
        state.keepAliveStartRefused = true
        RobotWatchdog.run(context)
        assertTrue(starts.isEmpty())
        assertFalse("rodada com modo desativado apaga keepAliveStartRefused", state.keepAliveStartRefused)

        KeepAlive.enabled = { true }
        settings.operationalEnabled = false
        state.keepAliveStartRefused = true
        RobotWatchdog.run(context)
        assertTrue(starts.isEmpty())
        assertFalse("rodada com robô desligado apaga keepAliveStartRefused", state.keepAliveStartRefused)
    }

    @Test fun `boot or update with transient license read failure keeps keepAliveStoppedForLicense so clock change still recovers`() {
        val keysDir = File(context.cacheDir, "wd-boot-unreadable-${System.nanoTime()}").apply { mkdirs() }
        val unreadableStore = object : ActivationStore {
            override fun read(): String? = throw ActivationStorageException()
            override fun write(value: String) = throw ActivationStorageException()
            override fun clear() = throw ActivationStorageException()
        }
        val emptyStore = object : ActivationStore {
            override fun read(): String? = null
            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        try {
            val state = RobotWatchState(context)
            MessagingSettings(context).setListenerConnected(true)

            // 1) STORAGE e NO_DEVICE_ID pelo caminho real de produção: não apagam keepAliveStoppedForLicense nem ligam o serviço.
            robotLicenseProvider = ::readLicenseFromActivation
            for (controller in listOf(
                ActivationController(unreadableStore, LicenseVerifier(emptyMap())) { UUID.randomUUID() },
                ActivationController(emptyStore, LicenseVerifier(emptyMap())) { null },
            )) {
                ActivationRuntime.setForTest(controller)
                state.keepAliveStoppedForLicense = true
                state.keepAliveStartRefused = true
                starts.clear()

                RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

                assertTrue("boot com licença ilegível tem de manter keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
                assertFalse("parado por licença não liga keepAliveStartRefused", state.keepAliveStartRefused)
                assertTrue("boot com licença ilegível não pode religar serviço parado por licença", starts.isEmpty())
            }

            // 2) Exceção transitória no provedor customizado também preserva keepAliveStoppedForLicense.
            robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
            state.keepAliveStoppedForLicense = true
            state.keepAliveStartRefused = false
            starts.clear()
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertTrue("atualização com exceção na leitura tem de manter keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
            assertTrue("atualização com exceção não pode religar serviço parado por licença", starts.isEmpty())

            // 3) Quando o armazenamento e a hora voltam a valer, ACTION_TIME_CHANGED ainda enxerga a marca e religa.
            val fixedNow = Instant.parse("2026-03-18T15:00:00Z")
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val validController = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { fixedNow }
            runBlocking {
                validController.initialize()
                val issued = keys.issuer(issuedAt = fixedNow).issuePaid(device, 1, null)
                assertEquals(ActivationResult.ACTIVATED, validController.activate(issued.token))
            }
            ActivationRuntime.setForTest(validController)
            robotLicenseProvider = ::readLicenseFromActivation
            starts.clear()

            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))

            assertEquals("mudança de hora tem de religar o modo robô ligado depois que a licença volta", 1, starts.size)
            assertFalse("licença confirmada gasta keepAliveStoppedForLicense", state.keepAliveStoppedForLicense)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
            RoboLigadoService.setRunningForTest(true)

            // 4) Controle: se não estava parado por licença, erro passageiro no boot continua tentando ligar o serviço.
            ActivationRuntime.setForTest(ActivationController(unreadableStore, LicenseVerifier(emptyMap())) { UUID.randomUUID() })
            state.keepAliveStoppedForLicense = false
            starts.clear()
            RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals("sem parada por licença, erro passageiro no boot não abandona o serviço", 1, starts.size)
            assertFalse(state.keepAliveStoppedForLicense)
        } finally {
            KeepAlive.resetPendingForTest()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `fixing the clock after a license stop turns the robot on without counting a disconnected round`() {
        val keysDir = File(context.cacheDir, "wd-clock-round-${System.nanoTime()}").apply { mkdirs() }
        try {
            val fixedNow = Instant.parse("2026-03-18T15:00:00Z")
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { fixedNow }
            runBlocking {
                controller.initialize()
                val issued = keys.issuer(issuedAt = fixedNow).issuePaid(device, 1, null)
                assertEquals(ActivationResult.ACTIVATED, controller.activate(issued.token))
            }
            ActivationRuntime.setForTest(controller)
            val state = RobotWatchState(context)
            state.keepAliveStoppedForLicense = true
            state.disconnectedStrikes = 1

            RobotWatchdog.onClockChanged(context)

            assertEquals("a volta da licença tem de religar o modo robô ligado", 1, starts.size)
            assertEquals("continua tentando religar o ouvinte", 1, rebinds)
            assertEquals("acertar a hora não prova dez minutos de queda", 1, state.disconnectedStrikes)
            assertNull("acertar a hora não pode adiantar o aviso de desconectado", alert())

            RobotWatchdog.run(context)
            assertNotNull("a rodada seguinte do alarme continua avisando", alert())
        } finally {
            KeepAlive.resetPendingForTest()
            ActivationRuntime.resetForTest()
            keysDir.deleteRecursively()
        }
    }

    @Test fun `run invokes licenseRound only once when license recovers during the first call`() {
        val originalRunner = RobotWatchdog.licenseRoundRunner
        var licenseRoundCalls = 0
        var licenseReads = 0
        RobotWatchdog.licenseRoundRunner = { ctx ->
            licenseRoundCalls++
            originalRunner(ctx)
        }
        try {
            RobotWatchdog.arm(context)
            // 1ª leitura vê sem licença (entra no primeiro licenseRound); 2ª já vê licença ativa.
            robotLicenseProvider = { ++licenseReads >= 2 }

            RobotWatchdog.run(context)

            assertEquals("licenseRound deve ser reutilizado sem segunda chamada", 1, licenseRoundCalls)
            assertNull("licença voltou antes de avisar: sem alerta de ativação", alert())
            assertEquals("rodada normal continua executando", 1, rebinds)
            assertEquals("vigia segue armado", 1, alarms().size)
        } finally {
            RobotWatchdog.licenseRoundRunner = originalRunner
        }
    }

    @Test fun `run invokes licenseRound again when the first call returns null and license recovers`() {
        val originalRunner = RobotWatchdog.licenseRoundRunner
        var licenseRoundCalls = 0
        var licenseReads = 0
        RobotWatchdog.licenseRoundRunner = { ctx ->
            licenseRoundCalls++
            if (licenseRoundCalls == 1) null else originalRunner(ctx)
        }
        try {
            RobotWatchdog.arm(context)
            robotLicenseProvider = { ++licenseReads >= 2 }

            RobotWatchdog.run(context)

            assertEquals("primeiro retorno nulo não impede a chamada final após recuperação", 2, licenseRoundCalls)
            assertNull(alert())
            assertEquals(1, rebinds)
        } finally {
            RobotWatchdog.licenseRoundRunner = originalRunner
        }
    }

    @Test fun `onClockChanged releases expired or rolled-back hourly pause and clears PAUSA_HORA without counting a round`() {
        val keysDir = File(context.cacheDir, "wd-clock-hourly-${System.nanoTime()}").apply { mkdirs() }
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        val originalRunner = RobotWatchdog.licenseRoundRunner
        var licenseRoundCalls = 0
        RobotWatchdog.licenseRoundRunner = { ctx ->
            licenseRoundCalls++
            originalRunner(ctx)
        }
        try {
            val fixedNow = Instant.now()
            val keys = TestKeys(keysDir)
            val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { fixedNow }
            runBlocking {
                controller.initialize()
                val issued = keys.issuer(issuedAt = fixedNow).issuePaid(device, 1, null)
                assertEquals(ActivationResult.ACTIVATED, controller.activate(issued.token))
            }
            ActivationRuntime.setForTest(controller)
            robotLicenseProvider = ::readLicenseFromActivation

            // A) Pausa horária vencida: libera, remove PAUSA_HORA, não conta rodada e garante KeepAlive.
            settings.pauseForGlobalHourlyLimit()
            RobotAlerts(context).drain(settings)
            assertEquals(RobotAlertKind.PAUSA_HORA.name, state.activeAlertKind)
            prefs.edit().putLong("op_hourly_limit_resume_at", System.currentTimeMillis() - 60_000L).commit()
            state.disconnectedStrikes = 1
            starts.clear()
            RobotWatchdog.onClockChanged(context)
            assertFalse("pausa da hora vencida deve ser liberada", settings.pausedAsStored)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertEquals("mudança de hora não conta rodada de queda", 1, state.disconnectedStrikes)
            assertEquals(1, starts.size)
            KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
            RoboLigadoService.setRunningForTest(true)

            // B) Recuo do relógio (resumeAt > agora + 1h + folga): libera e remove PAUSA_HORA sem contar rodada.
            prefs.edit().clear().commit()
            settings.apply { operationalEnabled = true; paused = false; setListenerConnected(false) }
            settings.pauseForGlobalHourlyLimit()
            RobotAlerts(context).drain(settings)
            assertEquals(RobotAlertKind.PAUSA_HORA.name, state.activeAlertKind)
            prefs.edit().putLong("op_hourly_limit_resume_at", System.currentTimeMillis() + 24 * 3_600_000L).commit()
            state.disconnectedStrikes = 1
            RobotWatchdog.onClockChanged(context)
            assertFalse("recuo do relógio deve liberar pausa da hora", settings.pausedAsStored)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertEquals(1, state.disconnectedStrikes)

            // C) Pausa horária ainda vigente e sem recusa anterior: não libera e não desperdiça rodada de licença.
            prefs.edit().clear().commit()
            settings.apply { operationalEnabled = true; paused = false; setListenerConnected(false) }
            settings.pauseForGlobalHourlyLimit()
            RobotAlerts(context).drain(settings)
            state.keepAliveStartRefused = false
            licenseRoundCalls = 0
            RobotWatchdog.onClockChanged(context)
            assertTrue("pausa ainda vigente permanece pausada", settings.pausedAsStored)
            assertEquals(RobotAlertKind.PAUSA_HORA.name, state.activeAlertKind)
            assertEquals("sem expiração nem recusa não roda licenseRound", 0, licenseRoundCalls)

            // D) Pausa horária vencida com licença perdida: libera, avisa ATIVACAO e cancela o vigia.
            prefs.edit().putLong("op_hourly_limit_resume_at", System.currentTimeMillis() - 60_000L).commit()
            robotLicenseProvider = { false }
            RobotWatchdog.onClockChanged(context)
            assertFalse(settings.pausedAsStored)
            assertEquals(RobotAlertKind.ATIVACAO.name, state.activeAlertKind)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(alarms().isEmpty())

            // E) SIGNAL_CLEAR pendente com PAUSA_HORA já liberada por outra thread: drena sem rodar licenseRound.
            prefs.edit().clear().commit()
            settings.apply { operationalEnabled = true; paused = false; setListenerConnected(false) }
            state.keepAliveStoppedForLicense = false
            robotLicenseProvider = { true }
            RobotAlerts(context).clear()
            assertTrue(RobotAlerts(context).raise(RobotAlertKind.PAUSA_HORA, resumeAt = System.currentTimeMillis() + 30 * 60_000L))
            prefs.edit().putString("op_alert_signal", "clear").commit()
            licenseRoundCalls = 0
            RobotWatchdog.onClockChanged(context)
            assertNull(alert())
            assertNull(state.activeAlertKind)
            assertFalse(settings.hasAlertSignalStored)
            assertEquals(0, licenseRoundCalls)
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.licenseRoundRunner = originalRunner
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
            keysDir.deleteRecursively()
        }
    }

    @Test fun `Play variant runRobotChecks releases expired hourly pause before drain so SIGNAL_CLEAR is not left orphaned`() {
        val prefs = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        val powerManager = context.getSystemService(android.os.PowerManager::class.java)
        try {
            KeepAlive.enabled = { false }
            robotLicenseProvider = { true }
            settings.setListenerConnected(true)
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
            settings.pauseForGlobalHourlyLimit()
            RobotAlerts(context).drain(settings)
            assertEquals(RobotAlertKind.PAUSA_HORA.name, state.activeAlertKind)
            prefs.edit().putLong("op_hourly_limit_resume_at", System.currentTimeMillis() - 60_000L).commit()

            RobotWatchdog.run(context)

            assertFalse("pausa vencida deve ser liberada na variante Play", settings.pausedAsStored)
            assertNull("PAUSA_HORA deve sair na mesma rodada", alert())
            assertNull(state.activeAlertKind)
            assertFalse("SIGNAL_CLEAR não pode ficar órfão no disco", settings.hasAlertSignalStored)
        } finally {
            shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, false)
            RobotWatchdog.cancel(context)
        }
    }

    @Test fun `ensureArmed does not re-arm when keepAliveStoppedForLicense unless stopped for unconfirmed clock`() {
        val keysDir = File(context.cacheDir, "wd-ensure-armed-lic-${System.nanoTime()}").apply { mkdirs() }
        val state = RobotWatchState(context)
        try {
            // 1) Cold start (ActivationRuntime sem initialize): ensureArmed lê só as flags gravadas em disco.
            ActivationRuntime.resetForTest()
            state.keepAliveStoppedForLicense = true
            state.keepAliveStoppedForUnconfirmedClock = false
            RobotWatchdog.ensureArmed(context)
            assertTrue("licença vencida de verdade não pode re-armar o vigia", alarms().isEmpty())

            state.keepAliveStoppedForUnconfirmedClock = true
            RobotWatchdog.ensureArmed(context)
            assertEquals("vencimento por relógio não confirmado continua re-armando em cold start", 1, alarms().size)

            // 2) Controle: sem keepAliveStoppedForLicense, ensureArmed arma normalmente.
            RobotWatchdog.cancel(context)
            state.keepAliveStoppedForLicense = false
            state.keepAliveStoppedForUnconfirmedClock = false
            RobotWatchdog.ensureArmed(context)
            assertEquals(1, alarms().size)

            // 3) RobotWatchdog.run grava keepAliveStoppedForUnconfirmedClock corretamente (dúvida vs confirmado vs volta).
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
            fakeNow = issued.expiresAt.plus(java.time.Duration.ofDays(3))
            assertTrue("data adiantada sem uptime confirmado", controller.expiredByUnconfirmedClock())

            RobotWatchdog.cancel(context)
            RobotWatchdog.run(context)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue("run() grava keepAliveStoppedForUnconfirmedClock quando data ainda não foi confirmada", state.keepAliveStoppedForUnconfirmedClock)

            // Mesmo em cold start após run(), ensureArmed segue re-armando.
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
            RobotWatchdog.ensureArmed(context)
            assertEquals(1, alarms().size)

            // Data corrigida: run() limpa ambas as marcas.
            ActivationRuntime.setForTest(controller)
            fakeNow = t0.plus(java.time.Duration.ofHours(1))
            RobotWatchdog.run(context)
            assertFalse(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)
        } finally {
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
            keysDir.deleteRecursively()
        }
    }

    @Test fun `corrupted activation file stops robot and raises ATIVACAO while transient IO stays UNREADABLE`() {
        val tempDir = File(context.cacheDir, "wd-corrupted-${System.nanoTime()}").apply { mkdirs() }
        val transientStore = object : ActivationStore {
            override fun read(): String? = throw ActivationStorageException()
            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        val corruptedStore = object : ActivationStore {
            override fun read(): String? = throw CorruptedActivationStorageException()
            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        try {
            val state = RobotWatchState(context)
            val appShadow = shadowOf(RuntimeEnvironment.getApplication())
            MessagingSettings(context).setListenerConnected(true)
            robotLicenseProvider = ::readLicenseFromActivation

            // 1) Falha transitória de I/O continua UNREADABLE (não para nem avisa ATIVACAO).
            ActivationRuntime.setForTest(ActivationController(transientStore, LicenseVerifier(emptyMap())) { UUID.randomUUID() })
            assertEquals(RobotLicenseRead.UNREADABLE, readRobotLicenseStatus(context))
            assertTrue(readLicenseFromActivation(context))

            // 2) Corrupção permanente (via exceção e via FileActivationStore real vazio / UTF-8 inválido) vira INVALID.
            val emptyFile = File(tempDir, "empty-activation.v1").apply { writeBytes(ByteArray(0)) }
            val badUtf8File = File(tempDir, "bad-utf8-activation.v1").apply { writeBytes(byteArrayOf(0xC3.toByte(), 0x28)) }
            for ((name, store) in listOf(
                "exceção corrompida" to corruptedStore,
                "arquivo vazio" to FileActivationStore(emptyFile),
                "UTF-8 inválido" to FileActivationStore(badUtf8File),
            )) {
                ActivationRuntime.setForTest(ActivationController(store, LicenseVerifier(emptyMap())) { UUID.randomUUID() })
                assertEquals(name, RobotLicenseRead.INVALID, readRobotLicenseStatus(context))
                assertFalse(name, readLicenseFromActivation(context))
            }

            // 3) Com corrupção permanente, RobotWatchdog.run para o serviço, cancela o vigia e avisa ATIVACAO.
            ActivationRuntime.setForTest(ActivationController(corruptedStore, LicenseVerifier(emptyMap())) { UUID.randomUUID() })
            RobotWatchdog.arm(context)
            RobotWatchdog.run(context)
            assertEquals(RobotAlertKind.ATIVACAO.name, state.activeAlertKind)
            assertEquals(
                RobotAlerts.TEXT_ATIVACAO,
                requireNotNull(alert()).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString(),
            )
            assertTrue(state.keepAliveStoppedForLicense)
            assertFalse(state.keepAliveStoppedForUnconfirmedClock)
            assertTrue(alarms().isEmpty())
            assertNotNull("vigia para o modo robô ligado em corrupção", appShadow.nextStoppedService)

            // 4) KeepAlive.reconcile também trata corrupção como INVALID (marca parado por licença e para serviço).
            state.keepAliveStoppedForLicense = false
            starts.clear()
            KeepAlive.reconcile(context)
            assertTrue(state.keepAliveStoppedForLicense)
            assertTrue(starts.isEmpty())
            assertNotNull("reconcile para o modo robô ligado em corrupção", appShadow.nextStoppedService)
        } finally {
            KeepAlive.resetPendingForTest()
            ActivationRuntime.resetForTest()
            RobotWatchdog.cancel(context)
            tempDir.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `watchdog run stops keep-alive when paused manually or by safety while keeping alarm armed`() {
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        try {
            // 1) Pausa manual pela dona: vigia para o serviço em primeiro plano, zera recusa e mantém alarme armado.
            settings.paused = true
            state.keepAliveStartRefused = true
            starts.clear()
            while (appShadow.nextStoppedService != null) Unit

            RobotWatchdog.run(context)

            assertTrue("pausado manualmente não inicia serviço", starts.isEmpty())
            assertEquals(
                "vigia deve parar o RoboLigadoService quando pausado manualmente",
                RoboLigadoService::class.java.name,
                appShadow.nextStoppedService?.component?.className,
            )
            assertFalse("pausado manualmente limpa keepAliveStartRefused", state.keepAliveStartRefused)
            assertEquals("alarme do vigia permanece armado na pausa manual", 1, alarms().size)

            // 2) Pausa de segurança (ex.: 3 falhas consecutivas em segundo plano): também para o serviço e mantém alarme armado.
            settings.paused = false
            settings.pauseForSafety()
            state.keepAliveStartRefused = true
            starts.clear()
            while (appShadow.nextStoppedService != null) Unit

            RobotWatchdog.run(context)

            assertTrue("pausa de segurança não inicia serviço", starts.isEmpty())
            assertEquals(
                "vigia deve parar o RoboLigadoService quando pausado por segurança",
                RoboLigadoService::class.java.name,
                appShadow.nextStoppedService?.component?.className,
            )
            assertFalse("pausa de segurança limpa keepAliveStartRefused", state.keepAliveStartRefused)
            assertEquals("alarme do vigia permanece armado na pausa de segurança", 1, alarms().size)
        } finally {
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test(timeout = 30_000)
    fun `watchdog run keeps keep-alive running when paused only for global hourly limit`() {
        val settings = MessagingSettings(context)
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        try {
            settings.pauseForGlobalHourlyLimit()
            assertTrue("pausa deve ser exclusiva do limite global por hora", settings.pausedOnlyForHourlyLimit())
            RoboLigadoService.setRunningForTest(true)
            while (appShadow.nextStoppedService != null) Unit

            RobotWatchdog.run(context)

            assertNull(
                "pausa apenas do limite global por hora volta sozinha e não pode parar o KeepAlive",
                appShadow.nextStoppedService,
            )
            assertEquals("alarme do vigia permanece armado durante a pausa da hora", 1, alarms().size)
        } finally {
            RoboLigadoService.setRunningForTest(false)
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }
}
