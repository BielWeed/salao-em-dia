package com.barberflow.app.messaging

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import com.barberflow.app.MainActivity
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DEFAULT_STORE_ZONE
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.TimeZone

/**
 * Quando o aviso sai e quando NÃO sai: cada gatilho da spec A, pelo caminho real (MessagingSettings -> sinal gravado
 * junto com a pausa -> entregue fora da trava; e o serviço de notificações).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RobotAlertTriggersTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val prefs get() = context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE)
    private val zone = ZoneId.of("America/Sao_Paulo")
    private var clock = 1_700_000_000_000L
    private val minute = 60_000L
    private val originalListenerBackground = WhatsAppNotificationService.background

    private fun settings() = MessagingSettings(context, now = { clock })
    private fun alerts() = RobotAlerts(context, now = { clock }, zone = { zone })
    private fun posted(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun Notification.bigText() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    @Before fun reset() {
        WhatsAppNotificationService.background = { it.run() }
        prefs.edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        settings().apply { setListenerConnected(false); operationalEnabled = true; paused = false }
    }

    @After fun cleanup() {
        WhatsAppNotificationService.background = originalListenerBackground
        settings().setListenerConnected(false)
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        AppDatabase.resetForTest()
    }

    // ---------- gatilho 1: três falhas de verdade ----------

    @Test fun `third real failure pauses the robot and signals the alert, the first two do not`() {
        val settings = settings()
        repeat(2) { settings.recordOperationalResult(SendResult.Failed("A ação de resposta expirou")) }
        assertFalse(settings.paused)
        assertNull(settings.takeAlertSignal())

        settings.recordOperationalResult(SendResult.Failed("A ação de resposta expirou"))
        assertTrue(settings.paused)
        // Nada foi postado DENTRO da trava: o aviso só sai quando quem chamou entrega o sinal, já fora dela.
        assertNull(posted())
        assertEquals(AlertSignal.Failures, settings.takeAlertSignal())
        assertNull("o sinal é entregue uma vez só", settings.takeAlertSignal())
    }

    @Test fun `drain posts the failure alert with the approved text and the pause stays`() {
        val settings = settings()
        repeat(3) { settings.recordOperationalResult(SendResult.Unavailable("Sem ação de resposta")) }
        alerts().drain(settings)
        assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())
        assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
    }

    @Test fun `the signal is written together with the pause and survives a process restart`() {
        repeat(3) { settings().recordOperationalResult(SendResult.Failed("x")) }
        // "Processo novo": outra instância lê o que ficou no disco.
        assertEquals(AlertSignal.Failures, MessagingSettings(context, now = { clock }).takeAlertSignal())
    }

    @Test fun `transient races never signal and never alert`() {
        val settings = settings()
        repeat(10) { settings.recordOperationalResult(SendResult.Unavailable("Notificação substituída")) }
        repeat(10) { settings.recordOperationalResult(SendResult.Unavailable("Evento fora do prazo")) }
        assertFalse(settings.paused)
        assertNull(settings.takeAlertSignal())
    }

    @Test fun `already paused by failures another failed result does not signal again`() {
        val settings = settings()
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertEquals(AlertSignal.Failures, settings.takeAlertSignal())
        settings.recordOperationalResult(SendResult.Failed("y"))
        assertNull(settings.takeAlertSignal())
    }

    @Test fun `a failure signal that went stale because the owner already resumed is dropped`() {
        val settings = settings()
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        settings.setPausedByOwner(context, false)
        alerts().drain(settings)
        assertNull("a dona já ligou de novo: não avisa de uma parada que acabou", posted())
    }

    @Test fun `third failure during the hourly pause becomes a failure pause with a ringing alert that replaces the silent one`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(posted()).channelId)

        repeat(2) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertNull("duas falhas ainda não dão sinal novo", settings.takeAlertSignal())

        settings.recordOperationalResult(SendResult.Failed("x"))
        alerts().drain(settings)
        val replaced = requireNotNull(posted())
        assertEquals(RobotAlerts.TEXT_FALHAS, replaced.bigText())
        assertEquals("o robô parou de vez: toca", RobotAlerts.CHANNEL_PARADO, replaced.channelId)
        assertEquals("FALHAS", RobotWatchState(context).activeAlertKind)
    }

    @Test fun `a pause by failures already in force signals nothing new even if it started as an hourly pause`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertEquals(AlertSignal.Failures, settings.takeAlertSignal())
        settings.recordOperationalResult(SendResult.Failed("y"))
        assertNull(settings.takeAlertSignal())
    }

    // ---------- o sinal de "limpar" nunca apaga um aviso de OUTRO tipo (Gemini 1 e 2) ----------

    @Test fun `a clear left behind by the hourly release does not delete a permission alert raised after it`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        clock += 61 * minute
        assertFalse("ler `paused` solta a pausa vencida e deixa o sinal de limpar gravado", settings.paused)
        assertTrue(alerts().raise(RobotAlertKind.PERMISSAO))

        alerts().drain(settings)
        assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
        assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)
    }

    @Test fun `a clear left behind by the hourly release does not make the same disconnected alert ring twice`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        clock += 61 * minute
        assertFalse(settings.paused)
        assertTrue(alerts().raise(RobotAlertKind.DESCONECTADO))

        alerts().drain(settings)
        assertFalse("a mesma parada não toca de novo", alerts().raise(RobotAlertKind.DESCONECTADO))
        assertEquals(1, shadowOf(manager).size())
        assertNotNull(posted())
    }

    @Test fun `the hourly release still clears the hourly alert itself`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        clock += 61 * minute
        assertFalse(settings.paused)
        alerts().drain(settings)
        assertNull(posted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test fun `a late clear never wipes a failure alert that was posted after it was taken`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        clock += 61 * minute
        assertFalse(settings.paused)
        val lateClear = requireNotNull(settings.takeAlertSignal())
        assertEquals(AlertSignal.Clear, lateClear)

        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        alerts().drain(settings)
        assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())

        alerts().deliverSignal(settings, lateClear)
        assertEquals("o sinal atrasado não apaga o aviso novo", RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())
    }

    @Test fun `a failure signal taken before the owner resumed is not delivered afterwards`() {
        val settings = settings()
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        val taken = requireNotNull(settings.takeAlertSignal())
        settings.setPausedByOwner(context, false)

        alerts().deliverSignal(settings, taken)
        assertNull("a dona já religou: não toca", posted())
    }

    @Test fun `an hourly signal taken before the owner paused or resumed is not delivered afterwards`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        val taken = requireNotNull(settings.takeAlertSignal())
        settings.setPausedByOwner(context, false)

        alerts().deliverSignal(settings, taken)
        assertNull(posted())
    }

    @Test fun `a permission or disconnected alert is dropped when the owner paused in the meantime`() {
        val settings = settings()
        settings.paused = true
        assertFalse(alerts().raise(RobotAlertKind.PERMISSAO) { settings.alertStillApplies(RobotAlertKind.PERMISSAO) })
        assertFalse(alerts().raise(RobotAlertKind.DESCONECTADO) { settings.alertStillApplies(RobotAlertKind.DESCONECTADO) })
        assertNull(posted())
        settings.paused = false
        assertTrue(alerts().raise(RobotAlertKind.PERMISSAO) { settings.alertStillApplies(RobotAlertKind.PERMISSAO) })
    }

    // ---------- gatilho 5: limite de 300 por hora (pausa silenciosa) ----------

    @Test fun `pauseForGlobalHourlyLimit signals a silent alert that times out when the robot resumes`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)
        assertTrue(resumeAt > clock)
        assertNull(posted())

        alerts().drain(settings)
        val notification = requireNotNull(posted())
        assertEquals(RobotAlerts.CHANNEL_PAUSA, notification.channelId)
        assertEquals(resumeAt - clock, notification.timeoutAfter)
        assertEquals(RobotAlerts.pauseText(resumeAt, zone), notification.bigText())
    }

    @Test fun `the 301st claim becomes an hourly pause and signals the alert`() {
        val settings = settings()
        val base = clock
        repeat(MessagingSettings.MAX_HOURLY_REPLIES) { index ->
            clock = base + index
            assertEquals(OperationalQuotaResult.ALLOWED, settings.claimOperationalReplyOutcome("chat-${index / 10}", clock))
        }
        assertNull(settings.takeAlertSignal())
        clock = base + MessagingSettings.MAX_HOURLY_REPLIES
        assertEquals(OperationalQuotaResult.GLOBAL_HOURLY_LIMIT, settings.claimOperationalReplyOutcome("chat-extra", clock))
        val signal = settings.takeAlertSignal()
        assertTrue("sinal de pausa da hora, não $signal", signal is AlertSignal.HourlyPause)
        assertEquals(prefs.getLong("op_hourly_limit_resume_at", -1L), (signal as AlertSignal.HourlyPause).resumeAt)
    }

    @Test fun `an hourly limit that lands after the owner paused is not an hourly pause and never alerts`() {
        val settings = settings()
        val base = clock
        repeat(MessagingSettings.MAX_HOURLY_REPLIES) { index ->
            clock = base + index
            settings.claimOperationalReplyOutcome("chat-${index / 10}", clock)
        }
        settings.paused = true // a dona pausou antes da 301ª tentativa
        clock = base + MessagingSettings.MAX_HOURLY_REPLIES
        assertEquals(OperationalQuotaResult.GLOBAL_HOURLY_LIMIT, settings.claimOperationalReplyOutcome("chat-extra", clock))
        settings.pauseForGlobalHourlyLimit()
        assertNull(settings.takeAlertSignal())
        alerts().drain(settings)
        assertNull(posted())
        assertFalse(prefs.getBoolean("op_hourly_limit_paused", false))
    }

    @Test fun `when the hourly pause expires the release signals a clear without posting anything`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        assertNotNull(posted())

        clock += 61 * minute
        assertFalse("a pausa da hora termina sozinha", settings.paused)
        assertNotNull("a trava só sinaliza: quem cancela é quem entrega o sinal, fora dela", posted())
        assertEquals(AlertSignal.Clear, settings.takeAlertSignal())
    }

    @Test fun `the owner turning the robot back on during the hourly pause clears the alert`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        assertNotNull(posted())
        settings.setPausedByOwner(context, false)
        assertNull(posted())
    }

    @Test fun `drain clears the alert after the release signal`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        clock += 61 * minute
        assertFalse(settings.paused)
        alerts().drain(settings)
        assertNull(posted())
    }

    @Test fun `an hourly signal whose resume time already passed is dropped`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        clock += 2 * 60 * minute
        alerts().drain(settings)
        assertNull(posted())
    }

    @Test fun `an install paused before this version has no signal and a garbled signal is consumed and ignored`() {
        // Pausa da hora gravada por uma versão sem sinal: nada para entregar, e nada quebra.
        prefs.edit().putBoolean("paused", true).putBoolean("op_hourly_limit_paused", true)
            .putLong("op_hourly_limit_resume_at", clock + 30 * minute).commit()
        assertNull(settings().takeAlertSignal())
        alerts().drain(settings())
        assertNull(posted())

        prefs.edit().putString("op_alert_signal", "lixo:???").commit()
        assertNull(settings().takeAlertSignal())
        assertFalse("o valor estragado foi consumido", prefs.contains("op_alert_signal"))
        prefs.edit().putString("op_alert_signal", "hourly:naoenumero").commit()
        assertNull(settings().takeAlertSignal())
    }

    @Test fun `plain paused setter writes no signal so safety pauses never clear or raise by accident`() {
        val settings = settings()
        settings.paused = true
        settings.paused = false
        assertNull(settings.takeAlertSignal())
    }

    // ---------- serviço: gatilhos 1 (fatal, fila indisponível) e 3 (permissão revogada) ----------

    private fun sbn(id: Int, body: String, at: Long): StatusBarNotification {
        val self = Person.Builder().setName("Loja").setKey("self").build()
        val peer = Person.Builder().setName("Cliente $id").setKey("peer-$id").build()
        val style = Notification.MessagingStyle(self)
            .setGroupConversation(false)
            .addMessage(Notification.MessagingStyle.Message(body, at, peer))
        val value = Notification.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setShortcutId("chat-$id")
            .setStyle(style)
            .build()
        return StatusBarNotification("com.whatsapp.w4b", "com.whatsapp.w4b", id, null, 0, 0, 0, value, Process.myUserHandle(), at)
    }

    @Test(timeout = 30_000) fun `a fatal worker error pauses the robot and raises the failure alert`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.operationalAttemptHandler = { throw IllegalStateException("falha do disco") }
            val notification = sbn(1, "oi", System.currentTimeMillis())
            service.activeNotificationsProvider = { arrayOf(notification) }
            service.onListenerConnected()

            val deadline = System.currentTimeMillis() + 10_000L
            while (posted() == null) {
                check(System.currentTimeMillis() < deadline) { "o erro fatal não gerou o aviso" }
                Thread.sleep(10)
            }
            assertTrue(settings().paused)
            assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `a fatal worker error during the hourly pause raises the failure alert and replaces the silent one`() {
        // Relógio de verdade: o serviço lê a pausa da hora com o relógio do sistema.
        val real = MessagingSettings(context)
        real.pauseForGlobalHourlyLimit()
        RobotAlerts(context).drain(real)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(posted()).channelId)

        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.operationalAttemptHandler = { throw IllegalStateException("falha do disco") }
            service.activeNotificationsProvider = { arrayOf(sbn(1, "oi", System.currentTimeMillis())) }
            // O robô está em pausa da hora: o serviço ainda enfileira, e o erro fatal derruba o que sobrava.
            service.onListenerConnected()

            val deadline = System.currentTimeMillis() + 10_000L
            while (posted()?.channelId != RobotAlerts.CHANNEL_PARADO) {
                check(System.currentTimeMillis() < deadline) { "o erro fatal durante a pausa da hora ficou sem aviso" }
                Thread.sleep(10)
            }
            assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `queue unavailable pauses the robot and raises the failure alert`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.closeOperationalDispatcherForTest() // fila indisponível com serviço ainda vivo
            service.onNotificationPosted(sbn(2, "oi", System.currentTimeMillis()))
            service.awaitQueuePauseForTest()
            assertTrue(settings().paused)
            assertTrue("a parada fica marcada: o vigia refaz o aviso que se perder", settings().stoppedForSafety())
            assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `burst of notifications with queue unavailable keeps a single in-flight pause job and raises FALHAS once`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.closeOperationalDispatcherForTest()

            val real = settings()
            // Segura operationalLock enquanto as duas notificações chegam: o 1º job permanece em voo e a 2ª
            // notificação não pode lançar outro job nem sobrescrever pendingQueuePauseJob.
            real.underOperationalLock {
                service.onNotificationPosted(sbn(8, "oi 1", System.currentTimeMillis()))
                val firstJob = requireNotNull(service.currentQueuePauseJobForTest())
                service.onNotificationPosted(sbn(9, "oi 2", System.currentTimeMillis()))
                val secondJob = requireNotNull(service.currentQueuePauseJobForTest())
                assertSame("segunda notificação não pode sobrescrever o job em curso", firstJob, secondJob)
                assertFalse("o primeiro job ainda deve estar em voo", firstJob.isCompleted)
            }

            service.awaitQueuePauseForTest()
            assertTrue(real.paused)
            assertTrue(real.stoppedForSafety())
            assertEquals("Pausado: fila operacional indisponível.", real.lastDiagnostic)
            assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `queue unavailable while the owner already paused stays silent`() {
        settings().paused = true
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.closeOperationalDispatcherForTest()
            service.onNotificationPosted(sbn(3, "oi", System.currentTimeMillis()))
            service.awaitQueuePauseForTest()
            assertNull(posted())
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `late notification on destroyed service does not pause robot or raise failure alert`() {
        // Hermético: com a permissão de ouvinte liberada, o `onListenerDisconnected` do teardown só pede religar e nunca
        // levanta o aviso de permissão (sem isto o resultado dependia do que outro teste deixou no estado estático).
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        val service = controller.get()
        service.profileSerialProvider = { 7L }
        controller.destroy() // instância destruída recebendo notificação atrasada do Handler
        service.onNotificationPosted(sbn(4, "oi atrasado", System.currentTimeMillis()))
        assertFalse("notificação atrasada após onDestroy não pode pausar o robô", settings().paused)
        assertNull("notificação atrasada após onDestroy não pode levantar aviso FALHAS", posted())
        assertFalse("não pode registrar pausa", settings().lastDiagnostic.startsWith("Pausado"))
    }

    @Test fun `listener lost with the notification permission revoked raises the permission alert right away`() {
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            controller.get().onListenerDisconnected()
            assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
            assertEquals(RobotAlerts.CHANNEL_PARADO, requireNotNull(posted()).channelId)
        } finally {
            controller.destroy()
        }
    }

    @Test fun `a failure reading the access list is not a revoked permission - no alert and the rebind is still requested`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            var rebinds = 0
            service.rebindRequester = { rebinds++ }
            service.listenerAccessReader = { throw SecurityException("binder morreu") }
            service.onListenerDisconnected()
            assertNull("erro de leitura não é permissão tirada", posted())
            assertEquals("e o pedido de religar não some", 1, rebinds)
        } finally {
            controller.destroy()
        }
    }

    @Test fun `a revoked permission asks nothing of Android and raises the alert`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            var rebinds = 0
            service.rebindRequester = { rebinds++ }
            service.listenerAccessReader = { false }
            service.onListenerDisconnected()
            assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
            assertEquals(0, rebinds)
        } finally {
            controller.destroy()
        }
    }

    @Test fun `listener lost while the permission still exists only asks Android to rebind and never alerts`() {
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            var rebinds = 0
            service.rebindRequester = { rebinds++ }
            service.onListenerDisconnected()
            assertEquals(1, rebinds)
            assertNull("queda curta se resolve sozinha: o vigia decide depois", posted())
        } finally {
            controller.destroy()
        }
    }

    @Test fun `permission revoked never alerts when the owner paused, or when the robot was never configured`() {
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            settings().paused = true
            service.onListenerDisconnected()
            assertNull("a dona pausou", posted())

            settings().clearLocalData()
            service.onListenerDisconnected()
            assertNull("robô nunca configurado", posted())
        } finally {
            controller.destroy()
        }
    }

    // ---------- pausa da hora: queda e permissão perdida avisam, porque ela volta sozinha ----------

    @Test fun `permission revoked during the hourly pause raises the permission alert right away`() {
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            // Relógio real: o serviço lê a pausa pelo relógio do sistema, e com o relógio do teste ela já teria vencido.
            MessagingSettings(context).pauseForGlobalHourlyLimit()
            service.onListenerDisconnected()
            assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
            assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)
        } finally {
            controller.destroy()
        }
    }

    @Test fun `the disconnected and permission alerts still apply during the hourly pause but not during other pauses`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.alertStillApplies(RobotAlertKind.DESCONECTADO))
        assertTrue(settings.alertStillApplies(RobotAlertKind.PERMISSAO))
        settings.pauseForSafety()
        assertFalse(settings.alertStillApplies(RobotAlertKind.DESCONECTADO))
        assertFalse(settings.alertStillApplies(RobotAlertKind.PERMISSAO))
        settings.paused = true
        assertFalse(settings.alertStillApplies(RobotAlertKind.DESCONECTADO))
        assertFalse(settings.alertStillApplies(RobotAlertKind.PERMISSAO))
    }

    @Test fun `the listener coming back during the hourly pause clears a disconnected or permission alert but keeps the hourly notice`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        alerts().drain(settings)
        assertEquals("PAUSA_HORA", RobotWatchState(context).activeAlertKind)
        settings.setListenerConnected(true)
        alerts().clearIfRunning(settings)
        assertEquals("o aviso quieto da pausa não é de queda: fica", "PAUSA_HORA", RobotWatchState(context).activeAlertKind)

        settings.setListenerConnected(false)
        assertTrue(alerts().raise(RobotAlertKind.DESCONECTADO) { settings.alertStillApplies(RobotAlertKind.DESCONECTADO) })
        settings.setListenerConnected(true)
        alerts().clearIfRunning(settings)
        assertNull("o ouvinte voltou: o aviso de queda perdeu o sentido mesmo com a pausa da hora", posted())
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test fun `the listener coming back keeps the alert while the pause is not the hourly limit`() {
        val settings = settings()
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        alerts().drain(settings)
        assertEquals("FALHAS", RobotWatchState(context).activeAlertKind)
        settings.setListenerConnected(true)
        alerts().clearIfRunning(settings)
        assertEquals("parada por falhas continua parada", "FALHAS", RobotWatchState(context).activeAlertKind)
    }

    // ---------- limpar quando o robô volta ----------

    @Test fun `onListenerConnected clears the alert when the robot is on and keeps it when paused`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.activeNotificationsProvider = { emptyArray() }
            alerts().raise(RobotAlertKind.DESCONECTADO)

            settings().paused = true
            service.onListenerConnected()
            assertNotNull("pausado (por segurança ou pela dona): o aviso fica", posted())

            settings().paused = false
            service.onListenerConnected()
            assertNull("o robô voltou", posted())
        } finally {
            controller.destroy()
        }
    }

    // ---------- Lote C: fuso do salão no drain e fila indisponível (pausa da hora / falha de disco / já parado por falhas) ----------

    @Test fun `drain resolves zone only for HourlyPause and falls back to system default on zone error`() {
        val manaus = ZoneId.of("America/Rio_Branco")
        var zoneCalls = 0
        val countingAlerts = RobotAlerts(context, now = { clock }, zone = { zoneCalls++; manaus })
        val settings = settings()

        // Sem sinal: não consulta fuso.
        countingAlerts.drain(settings)
        assertEquals(0, zoneCalls)

        // Falhas: não consulta fuso.
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        countingAlerts.drain(settings)
        assertEquals(0, zoneCalls)
        assertEquals(RobotAlerts.TEXT_FALHAS, requireNotNull(posted()).bigText())

        // Limpar pausa da hora: não consulta fuso.
        settings.setPausedByOwner(context, false)
        settings.pauseForGlobalHourlyLimit()
        prefs.edit().putString("op_alert_signal", "clear").commit()
        countingAlerts.drain(settings)
        assertEquals(0, zoneCalls)

        // Pausa da hora: consulta fuso uma vez e formata com o fuso do salão.
        settings.setPausedByOwner(context, false)
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)
        countingAlerts.drain(settings)
        assertEquals(1, zoneCalls)
        val manausNotif = requireNotNull(posted())
        assertEquals(
            RobotAlerts.pauseTitle(resumeAt, manaus),
            manausNotif.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertEquals(RobotAlerts.pauseText(resumeAt, manaus), manausNotif.bigText())

        // Erro ao ler fuso: não lança e cai em DEFAULT_STORE_ZONE (não no fuso do aparelho).
        val prevTz = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            RobotAlerts(context).clear()
            settings.setPausedByOwner(context, false)
            settings.pauseForGlobalHourlyLimit()
            val resumeAtFallback = prefs.getLong("op_hourly_limit_resume_at", -1L)
            RobotAlerts(context, now = { clock }, zone = { throw IllegalStateException("banco falhou") }).drain(settings)
            val fallbackNotif = requireNotNull(posted())
            val actualTitle = fallbackNotif.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val actualText = fallbackNotif.bigText()
            assertEquals(RobotAlerts.pauseTitle(resumeAtFallback, DEFAULT_STORE_ZONE), actualTitle)
            assertNotEquals(RobotAlerts.pauseTitle(resumeAtFallback, ZoneId.systemDefault()), actualTitle)
            assertEquals(RobotAlerts.pauseText(resumeAtFallback, DEFAULT_STORE_ZONE), actualText)
            assertNotEquals(RobotAlerts.pauseText(resumeAtFallback, ZoneId.systemDefault()), actualText)
        } finally {
            TimeZone.setDefault(prevTz)
        }
    }

    @Test(timeout = 30_000) fun `queue unavailable during hourly pause upgrades to safety stop and replaces silent alert`() {
        val real = MessagingSettings(context)
        real.pauseForGlobalHourlyLimit()
        RobotAlerts(context).drain(real)
        assertEquals(RobotAlerts.CHANNEL_PAUSA, requireNotNull(posted()).channelId)

        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.closeOperationalDispatcherForTest()
            service.onNotificationPosted(sbn(5, "oi", System.currentTimeMillis()))
            service.awaitQueuePauseForTest()

            assertTrue(real.paused)
            assertFalse(real.pausedOnlyForHourlyLimit())
            assertTrue(real.stoppedForSafety())
            val replaced = requireNotNull(posted())
            assertEquals(RobotAlerts.CHANNEL_PARADO, replaced.channelId)
            assertEquals(RobotAlerts.TEXT_FALHAS, replaced.bigText())
        } finally {
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `queue unavailable when safety commit fails does not crash onNotificationPosted and stops listener`() {
        val broken = BrokenDisk(prefs)
        val real = MessagingSettings(context).apply { setListenerConnected(true) }
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.closeOperationalDispatcherForTest()
            broken.breakIt()

            service.onNotificationPosted(sbn(6, "oi", System.currentTimeMillis()))
            service.awaitQueuePauseForTest()

            assertFalse("falha ao persistir pausa precisa derrubar listenerConnected", real.listenerConnected)
            assertNull("não pode postar aviso quando a pausa falhou", posted())
        } finally {
            broken.heal()
            controller.destroy()
        }
    }

    @Test(timeout = 30_000) fun `queue unavailable while already paused by three failures keeps failure stop intact`() {
        val real = MessagingSettings(context)
        repeat(3) { real.recordOperationalResult(SendResult.Failed("x")) }
        real.takeAlertSignal()

        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            service.profileSerialProvider = { 7L }
            service.closeOperationalDispatcherForTest()
            service.onNotificationPosted(sbn(7, "oi", System.currentTimeMillis()))
            service.awaitQueuePauseForTest()

            assertEquals(3, prefs.getInt("op_failures", 0))
            assertTrue(prefs.getBoolean("op_failure_paused", false))
            assertTrue(real.stoppedForSafety())
            assertEquals(MessagingSettings.FAILURE_PAUSE_DIAGNOSTIC, real.lastDiagnostic)
            assertNull(posted())
        } finally {
            controller.destroy()
        }
    }

    @Test fun `takeNonHourlyAlertSignal leaves HourlyPause intact while consuming Clear, Failures and garbled values`() {
        val settings = settings()
        settings.pauseForGlobalHourlyLimit()
        val resumeAt = prefs.getLong("op_hourly_limit_resume_at", -1L)

        assertNull("HourlyPause não pode ser consumido fora do scope de IO", settings.takeNonHourlyAlertSignal())
        assertEquals(AlertSignal.HourlyPause(resumeAt), settings.peekAlertSignal())
        assertEquals(AlertSignal.HourlyPause(resumeAt), settings.takeAlertSignal())

        settings.setPausedByOwner(context, false)
        repeat(3) { settings.recordOperationalResult(SendResult.Failed("x")) }
        assertEquals(AlertSignal.Failures, settings.takeNonHourlyAlertSignal())
        assertNull(settings.peekAlertSignal())

        prefs.edit().putString("op_alert_signal", "clear").commit()
        assertEquals(AlertSignal.Clear, settings.takeNonHourlyAlertSignal())
        assertNull(settings.peekAlertSignal())

        prefs.edit().putString("op_alert_signal", "lixo").commit()
        assertNull(settings.takeNonHourlyAlertSignal())
        assertFalse(prefs.contains("op_alert_signal"))
    }

    @Test fun `onListenerDisconnected with revoked permission and expired hourly pause alerts without releasing the pause`() {
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            val pastResumeAt = System.currentTimeMillis() - 60_000L
            prefs.edit()
                .putBoolean("operational", true)
                .putBoolean("paused", true)
                .putBoolean("op_hourly_limit_paused", true)
                .putLong("op_hourly_limit_resume_at", pastResumeAt)
                .commit()
            RobotWatchState(context).recordAlive(pastResumeAt - 60_000L, force = true)
            service.listenerAccessReader = { false }

            service.onListenerDisconnected()

            assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
            assertEquals("PERMISSAO", RobotWatchState(context).activeAlertKind)
            assertTrue("pausa da hora vencida não deve ser liberada em onListenerDisconnected", prefs.getBoolean("paused", false))
            assertTrue(prefs.getBoolean("op_hourly_limit_paused", false))
        } finally {
            controller.destroy()
        }
    }

    @Test fun `handlePosted on unsupported Android with expired hourly pause does not release the pause`() {
        val originalSdk = robotSdkIntProvider
        val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controller.get()
            val pastResumeAt = System.currentTimeMillis() - 60_000L
            prefs.edit()
                .putBoolean("operational", true)
                .putBoolean("paused", true)
                .putBoolean("op_hourly_limit_paused", true)
                .putLong("op_hourly_limit_resume_at", pastResumeAt)
                .putString("diagnostic", MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC)
                .commit()
            RobotWatchState(context).recordAlive(pastResumeAt - 60_000L, force = true)
            robotSdkIntProvider = { 26 }

            service.onNotificationPosted(sbn(9, "oi", System.currentTimeMillis()))

            assertTrue("handlePosted não deve liberar pausa horária vencida", prefs.getBoolean("paused", false))
            assertTrue(prefs.getBoolean("op_hourly_limit_paused", false))
            assertEquals(MessagingSettings.HOURLY_LIMIT_DIAGNOSTIC, prefs.getString("diagnostic", null))

            prefs.edit().putBoolean("paused", false).putBoolean("op_hourly_limit_paused", false).commit()
            service.onNotificationPosted(sbn(10, "oi", System.currentTimeMillis()))
            assertEquals(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, prefs.getString("diagnostic", null))
        } finally {
            robotSdkIntProvider = originalSdk
            controller.destroy()
        }
    }

    @Test fun `onListenerDisconnected with revoked permission and onListenerConnected without license preserve every active license alert`() {
        val licenseKinds = listOf(
            RobotAlertKind.ATIVACAO to RobotAlerts.TEXT_ATIVACAO,
            RobotAlertKind.TESTE_VENCIDO to RobotAlerts.TEXT_TESTE_VENCIDO,
            RobotAlertKind.PLANO_VENCIDO to RobotAlerts.TEXT_PLANO_VENCIDO,
        )

        for ((licenseKind, expectedText) in licenseKinds) {
            manager.cancelAll()
            context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
            settings().apply { setListenerConnected(false); operationalEnabled = true; paused = false }
            val realAlerts = RobotAlerts(context, zone = { zone })
            assertTrue("$licenseKind deve ser postado", realAlerts.raise(licenseKind))
            assertTrue("$licenseKind deve tocar e gravar lastSoundAt", RobotWatchState(context).lastSoundAt > 0L)
            // Recua lastSoundAt além da guarda de 30 min: se PERMISSAO sobrescrevesse, tocaria e atualizaria o carimbo.
            val seededSoundAt = System.currentTimeMillis() - 40 * minute
            RobotWatchState(context).lastSoundAt = seededSoundAt
            val originalNotification = requireNotNull(posted())
            val originalPending = requireNotNull(originalNotification.contentIntent)
            val originalIntent = Intent(shadowOf(originalPending).savedIntent)
            val originalRequestCode = shadowOf(originalPending).requestCode
            assertEquals(expectedText, originalNotification.bigText())
            assertTrue(MainActivity.wantsOpenActivation(originalIntent))
            assertFalse(MainActivity.wantsOpenRoboGuia(originalIntent))

            val controller = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
            try {
                val service = controller.get()
                var rebinds = 0
                service.rebindRequester = { rebinds++ }
                service.listenerAccessReader = { false }
                service.activeNotificationsProvider = { emptyArray() }

                service.onListenerDisconnected()

                assertEquals(0, rebinds)
                val afterDisconnect = requireNotNull(posted())
                assertSame(originalNotification, afterDisconnect)
                assertEquals(expectedText, afterDisconnect.bigText())
                assertEquals(licenseKind.name, RobotWatchState(context).activeAlertKind)
                assertEquals(seededSoundAt, RobotWatchState(context).lastSoundAt)
                val afterDisconnectPending = requireNotNull(afterDisconnect.contentIntent)
                val afterDisconnectIntent = shadowOf(afterDisconnectPending).savedIntent
                assertEquals(originalIntent.dataString, afterDisconnectIntent.dataString)
                assertEquals(originalRequestCode, shadowOf(afterDisconnectPending).requestCode)
                assertTrue(MainActivity.wantsOpenActivation(afterDisconnectIntent))
                assertFalse(MainActivity.wantsOpenRoboGuia(afterDisconnectIntent))

                service.onListenerConnected()

                assertTrue(settings().listenerConnected)
                val afterConnect = requireNotNull(posted())
                assertSame(originalNotification, afterConnect)
                assertEquals(expectedText, afterConnect.bigText())
                assertEquals(licenseKind.name, RobotWatchState(context).activeAlertKind)
                assertEquals(seededSoundAt, RobotWatchState(context).lastSoundAt)
                val afterConnectPending = requireNotNull(afterConnect.contentIntent)
                val afterConnectIntent = shadowOf(afterConnectPending).savedIntent
                assertEquals(originalIntent.dataString, afterConnectIntent.dataString)
                assertEquals(originalRequestCode, shadowOf(afterConnectPending).requestCode)
                assertTrue(MainActivity.wantsOpenActivation(afterConnectIntent))
                assertFalse(MainActivity.wantsOpenRoboGuia(afterConnectIntent))
            } finally {
                controller.destroy()
            }
        }

        // Controle negativo: sem aviso de licença, onListenerDisconnected posta PERMISSAO e onListenerConnected limpa.
        manager.cancelAll()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        settings().apply { setListenerConnected(false); operationalEnabled = true; paused = false }
        val controlController = Robolectric.buildService(WhatsAppNotificationService::class.java).create()
        try {
            val service = controlController.get()
            service.listenerAccessReader = { false }
            service.activeNotificationsProvider = { emptyArray() }

            service.onListenerDisconnected()
            assertEquals(RobotAlerts.TEXT_PERMISSAO, requireNotNull(posted()).bigText())
            assertEquals(RobotAlertKind.PERMISSAO.name, RobotWatchState(context).activeAlertKind)

            service.onListenerConnected()
            assertNull("sem licença ativa, PERMISSAO sai na volta do ouvinte", posted())
            assertNull(RobotWatchState(context).activeAlertKind)
        } finally {
            controlController.destroy()
        }
    }
}
