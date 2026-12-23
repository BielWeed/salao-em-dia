package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.AppStartup
import com.barberflow.app.MainActivity
import com.barberflow.app.activation.ActivationClockStore
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStorageException
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import java.time.Duration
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * O plano pago visto de fora do controller: a porta do robô, o vigia, o lembrete de 5 dias, o aviso `PLANO_VENCIDO`
 * e o `RobotStatus` que a tela lê. Controller real, código do gerador real (`issuePaid`), relógio e disco falsos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaidRobotTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalBackground = RobotWatchdog.background

    private lateinit var keys: TestKeys
    private lateinit var device: UUID
    private val clockStore = MemoryClockStore()
    private val store = MemoryActivationStore()
    private val t0 = Instant.parse("2026-03-18T15:00:00Z") // quarta, 18/03/2026 12:00 SP
    private var now = t0
    private lateinit var controller: ActivationController

    private fun alert(): Notification? = shadowOf(notifications).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun paidReminder(): Notification? = shadowOf(notifications).getNotification(PaidReminder.NOTIFICATION_ID)
    private fun trialReminder(): Notification? = shadowOf(notifications).getNotification(TrialReminder.NOTIFICATION_ID)
    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    @Before fun setUp() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        keys = TestKeys(temporary.newFolder("vault"))
        now = t0
        controller = ActivationController(store, keys.verifier, { device }, clockStore) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)

        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        MessagingSettings(context).apply { setListenerConnected(true); operationalEnabled = true; paused = false }
        robotLicenseProvider = ::readLicenseFromActivation
        RobotWatchdog.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        AppStartup.listenerRebinder = { }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.cancelAll()
    }

    @After fun restore() {
        ActivationRuntime.resetForTest()
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        RobotWatchdog.background = originalBackground
        MessagingSettings(context).setListenerConnected(false)
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
    }

    private fun activatePaid(months: Int = 1): Instant {
        val issued = keys.issuer(issuedAt = now).issuePaid(device, months, null)
        assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(issued.token) })
        return issued.expiresAt
    }

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms

    // ---- enum ----

    @Test fun `PLANO_VENCIDO was added at the end of RobotAlertKind`() {
        assertEquals(
            listOf("FALHAS", "DESCONECTADO", "PERMISSAO", "PAUSA_HORA", "ATIVACAO", "TESTE_VENCIDO", "PLANO_VENCIDO"),
            RobotAlertKind.values().map { it.name },
        )
        assertEquals(
            "Seu plano acabou; o atendimento automático parou. Toque aqui para continuar.",
            RobotAlerts.TEXT_PLANO_VENCIDO,
        )
    }

    // ---- a porta do robô ----

    @Test fun `the robot door follows the paid plan with the process alive`() {
        val expires = activatePaid(1)
        now = expires.minusSeconds(1)
        assertTrue(controller.view().automationAllowed)
        assertTrue(readLicenseFromActivation(context))

        now = expires
        assertFalse(controller.view().automationAllowed)
        assertFalse("o vigia e o serviço do robô enxergam o vencimento sem reiniciar", readLicenseFromActivation(context))
    }

    // ---- o vigia ----

    @Test fun `watchdog round with five days left posts the paid reminder once, with its own id`() {
        activatePaid(1) // vence sábado, 18/04/2026 às 23:59:59 SP
        now = Instant.parse("2026-04-14T15:00:00Z") // 12:00 de terça 14/04 SP (~4d 12h antes)
        RobotWatchdog.run(context)
        assertEquals(
            "Seu plano termina sábado, 18/04",
            requireNotNull(paidReminder()).extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
        )
        assertNull("o espaço do 7101 não é usado", alert())
        assertNull("o espaço do 7109 (teste) não é usado", trialReminder())
        assertEquals(1, alarms().size)

        notifications.cancelAll()
        RobotWatchdog.run(context)
        assertNull("já avisei: não repete", paidReminder())
    }

    @Test fun `watchdog round with six days left stays quiet`() {
        activatePaid(1)
        now = Instant.parse("2026-04-12T15:00:00Z") // 12:00 de 12/04 SP (> 5 dias)
        RobotWatchdog.run(context)
        assertNull(paidReminder())
        assertNull(trialReminder())
        assertNull(alert())
    }

    @Test fun `expired paid plan - the watchdog raises PLANO_VENCIDO, not ATIVACAO or TESTE_VENCIDO`() {
        val expires = activatePaid(1)
        RobotWatchdog.arm(context)
        now = expires.plusSeconds(1)

        RobotWatchdog.run(context)

        val raised = requireNotNull(alert())
        assertEquals(RobotAlerts.TITLE_STOPPED, raised.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, raised.text())
        assertTrue(raised.text().contains("Seu plano acabou"))
        assertFalse(raised.text().contains("teste grátis"))
        assertFalse(raised.text().contains("não está ativado"))
        assertTrue(
            "toque abre a tela Ativação",
            MainActivity.wantsOpenActivation(shadowOf(requireNotNull(raised.contentIntent)).savedIntent),
        )
        assertTrue("o vigia se desliga", alarms().isEmpty())

        RobotWatchdog.run(context)
        assertEquals("sem repetir o toque", 1, shadowOf(notifications).size())
    }

    @Test fun `wrong phone date past the expiry keeps the watchdog, which recovers by itself or confirms the expiry`() {
        var uptimeMs = 0L
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { uptimeMs }) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        val expires = activatePaid(1)

        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())
        assertEquals("a data pode estar errada: o vigia continua", 1, alarms().size)
        assertEquals("sem licença o modo robô ligado não sobe", 0, starts)
        assertNotNull("sem licença o vigia para o modo robô ligado", shadowOf(RuntimeEnvironment.getApplication()).nextStoppedService)

        now = t0.plus(Duration.ofHours(1))
        RobotWatchdog.run(context)
        assertNull("data corrigida: o aviso sai sem ninguém abrir o app", alert())
        assertTrue(readLicenseFromActivation(context))
        assertEquals(1, alarms().size)
        assertEquals("data corrigida: o vigia religa o modo robô ligado", 1, starts)
        KeepAlive.startHandled()

        // Rodada comum seguinte não chama KeepAlive.start de novo.
        now = t0.plus(Duration.ofHours(1)).plus(Duration.ofMinutes(10))
        RobotWatchdog.run(context)
        assertEquals("rodada comum não religa o modo robô ligado", 1, starts)

        // Celular guardado por dias: o plano venceu de verdade, e o vigia só se desliga depois de confirmar.
        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        repeat(24) {
            assertEquals(1, alarms().size)
            now = now.plus(Duration.ofMinutes(15))
            uptimeMs += Duration.ofMinutes(15).toMillis()
            RobotWatchdog.run(context)
        }
        assertTrue("vencimento confirmado: o vigia se desliga", alarms().isEmpty())
        assertEquals(1, starts)
        now = t0.plus(Duration.ofHours(2))
        assertFalse("atrasar o relógio não devolve dias", readLicenseFromActivation(context))
    }

    @Test fun `fixing a wrong phone date brings the robot back at once and any other clock change does nothing`() {
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        val expires = activatePaid(1)
        fun horaMudou() = RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))

        horaMudou()
        assertEquals("robô normal: a hora mudar não mexe em nada", 0, starts)
        assertTrue(alarms().isEmpty())

        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        assertNotNull(alert())
        horaMudou()
        assertNotNull("ainda com a data errada: o aviso fica", alert())
        assertEquals(0, starts)

        now = t0.plus(Duration.ofHours(1))
        horaMudou()
        assertNull("data corrigida: o aviso sai na hora", alert())
        assertEquals("e o modo robô ligado volta", 1, starts)
        assertEquals(1, alarms().size)
    }

    @Test fun `fixing a wrong phone date restarts keep-alive even without notification permission or after a reboot`() {
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        val expires = activatePaid(1)
        fun horaMudou() = RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))

        // 1) Avisos desligados no Android: nenhum aviso de licença fica gravado, mas corrigir a data religa o modo.
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        assertNull("sem permissão não há aviso na bandeja", alert())
        assertNull(RobotWatchState(context).activeAlertKind)
        assertEquals("o vigia continua armado enquanto a data está em dúvida", 1, alarms().size)
        assertEquals(0, starts)

        now = t0.plus(Duration.ofHours(1))
        horaMudou()
        assertEquals("data corrigida religa o modo robô ligado mesmo sem aviso ativo", 1, starts)
        KeepAlive.startHandled()

        now = now.plus(Duration.ofMinutes(10))
        RobotWatchdog.run(context)
        assertEquals("rodada comum seguinte não repete KeepAlive.start", 1, starts)

        // 2) Celular reiniciado com a data errada: a bandeja e o aviso nascem vazios, mas corrigir a data religa o modo.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        now = expires.plus(Duration.ofDays(3))
        RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals("no boot com data errada não sobe o modo robô ligado", 1, starts)
        assertNull(RobotWatchState(context).activeAlertKind)

        now = t0.plus(Duration.ofHours(2))
        horaMudou()
        assertEquals("data corrigida após reinício religa o modo robô ligado na hora", 2, starts)
        KeepAlive.startHandled()

        now = now.plus(Duration.ofMinutes(10))
        RobotWatchdog.run(context)
        assertEquals("rodada seguinte após reinício não repete KeepAlive.start", 2, starts)
    }

    @Test fun `fixing a wrong phone date keeps a paused robot paused and never repeats keep-alive starts`() {
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        val expires = activatePaid(1)
        fun horaMudou() = RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))

        // Aviso de plano vencido subiu, depois o robô ficou pausado: ao corrigir a data, o aviso some e KeepAlive não repete.
        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())
        MessagingSettings(context).paused = true

        now = t0.plus(Duration.ofHours(1))
        horaMudou()
        assertTrue("robô pausado continua pausado", MessagingSettings(context).paused)
        assertNull("aviso de plano vencido sai quando a licença volta a valer", alert())
        assertEquals("robô pausado não religa KeepAlive", 0, starts)

        repeat(3) {
            now = now.plus(Duration.ofMinutes(10))
            RobotWatchdog.run(context)
        }
        assertTrue(MessagingSettings(context).paused)
        assertEquals("rodadas seguintes com robô pausado nunca repetem KeepAlive.start", 0, starts)

        // Robô já pausado pelo dono antes da data errada: continua pausado ao corrigir a data.
        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        now = t0.plus(Duration.ofHours(2))
        horaMudou()
        repeat(2) {
            now = now.plus(Duration.ofMinutes(10))
            RobotWatchdog.run(context)
        }
        assertTrue(MessagingSettings(context).paused)
        assertEquals(0, starts)
    }

    @Test fun `fixing a wrong phone date clears PLANO_VENCIDO even while disconnected or in hourly pause, while a real expiry stays`() {
        var starts = 0
        KeepAlive.starter = { _, _ -> starts++ }
        controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        val expires = activatePaid(1)
        val listener = "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", listener)
        fun horaMudou() = RobotWatchdogReceiver().onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))

        // 1) Ouvinte desconectado: aviso PLANO_VENCIDO sai assim que a licença volta a valer.
        MessagingSettings(context).setListenerConnected(false)
        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())

        now = t0.plus(Duration.ofHours(1))
        horaMudou()
        assertNull("licença voltou a valer: aviso PLANO_VENCIDO sai mesmo com ouvinte desconectado", alert())
        assertEquals("KeepAlive religa uma vez com robô ligado", 1, starts)
        KeepAlive.startHandled()

        // 2) Pausa por limite da hora: aviso PLANO_VENCIDO sai ao corrigir a data e KeepAlive religa uma só vez.
        val settings = MessagingSettings(context)
        settings.setListenerConnected(true)
        settings.pauseForGlobalHourlyLimit()
        RobotAlerts(context).drain(settings)
        assertTrue(settings.pausedOnlyForHourlyLimit())

        now = expires.plus(Duration.ofDays(3))
        RobotWatchdog.run(context)
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())

        now = t0.plus(Duration.ofHours(2))
        horaMudou()
        assertNull("licença voltou a valer: aviso PLANO_VENCIDO sai mesmo na pausa por limite da hora", alert())
        assertEquals("na pausa da hora (que volta sozinha) KeepAlive religa uma vez", 2, starts)
        KeepAlive.startHandled()

        now = now.plus(Duration.ofMinutes(10))
        RobotWatchdog.run(context)
        assertEquals("rodada seguinte na pausa da hora não repete KeepAlive.start", 2, starts)

        // 3) Vencimento de verdade nunca some, nem diante de erro transitório de leitura (STORAGE).
        settings.setPausedByOwner(context, false)
        val realController = ActivationController(store, keys.verifier, { device }, clockStore) { now }
        runBlocking { realController.initialize() }
        ActivationRuntime.setForTest(realController)
        now = expires.plusSeconds(1)
        RobotWatchdog.run(context)
        assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())

        val unreadable = object : ActivationStore {
            override fun read(): String? = throw ActivationStorageException()
            override fun write(value: String) = throw ActivationStorageException()
            override fun clear() = throw ActivationStorageException()
        }
        val storageErrorController = ActivationController(unreadable, keys.verifier, { device }, clockStore) { now }
        runBlocking { storageErrorController.initialize() }
        ActivationRuntime.setForTest(storageErrorController)
        RobotWatchdog.run(context)
        assertEquals(
            "erro transitório de leitura nunca pode apagar aviso de vencimento de verdade",
            RobotAlerts.TEXT_PLANO_VENCIDO,
            requireNotNull(alert()).text(),
        )

        ActivationRuntime.setForTest(realController)
        RobotWatchdog.run(context)
        assertEquals(
            "aviso de vencimento de verdade permanece na bandeja",
            RobotAlerts.TEXT_PLANO_VENCIDO,
            requireNotNull(alert()).text(),
        )
    }

    @Test fun `readRobotStatus clears PLANO_VENCIDO once the license is valid again even while disconnected`(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
            controller.initialize()
            ActivationRuntime.setForTest(controller)
            val expires = activatePaid(1)
            MessagingSettings(context).setListenerConnected(false)

            now = expires.plus(Duration.ofDays(3))
            RobotWatchdog.run(context)
            assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())

            now = t0.plus(Duration.ofHours(1))
            val status = readRobotStatus(context, db)
            assertTrue(status.licensed)
            assertNull("abrir o app com a licença válida tira PLANO_VENCIDO mesmo com ouvinte desconectado", alert())
        } finally {
            db.close()
        }
    }

    @Test fun `the paid-ended alert survives clearIfRunning without license and clears on activation`() {
        val expires = activatePaid(1)
        now = expires.plusSeconds(1)
        RobotWatchdog.run(context)
        assertNotNull(alert())

        val settings = MessagingSettings(context).apply { setListenerConnected(true) }
        RobotAlerts(context).clearIfRunning(settings, licensed = false)
        assertNotNull("sem licença o aviso de plano vencido permanece", alert())

        RobotAlerts(context).clearActivationAlert()
        assertNull("depois de ativar o aviso sai da bandeja", alert())
    }

    @Test fun `the watchdog saves the clock file for paid plan and survives clock disk failure`() {
        val expires = activatePaid(1)
        now = expires.minus(Duration.ofDays(10))
        clockStore.value = null
        RobotWatchdog.run(context)
        assertEquals("a rodada do vigia grava o maior instante visto", now, clockStore.value)

        val broken = object : ActivationClockStore {
            override fun read(): Instant? = throw ActivationStorageException()
            override fun write(value: Instant) = throw ActivationStorageException()
        }
        val other = ActivationController(store, keys.verifier, { device }, broken) { now }
        runBlocking { other.initialize() }
        ActivationRuntime.setForTest(other)
        RobotWatchdog.run(context)
        assertEquals(1, alarms().size)
    }

    // ---- RobotStatus ----

    @Test fun `robot status carries paid fields and toggles paidEndingSoon only at five days or less`(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val expires = activatePaid(1)
            // Faltando 6 dias: ativo, sem paidEndingSoon e sem campos de teste.
            now = expires.minus(Duration.ofDays(6))
            readRobotStatus(context, db).also {
                assertTrue(it.licensed)
                assertEquals(expires, it.paidEndsAt)
                assertFalse("faltam 6 dias", it.paidEndingSoon)
                assertFalse(it.paidExpired)
                assertNull(it.trialEndsAt)
                assertFalse(it.trialExpired)
            }
            // Faltando 5 dias e 1 segundo: ainda fora da janela.
            now = expires.minus(Duration.ofDays(5)).minusSeconds(1)
            readRobotStatus(context, db).also {
                assertFalse("5d + 1s ainda não entra", it.paidEndingSoon)
            }
            // Faltando exatamente 5 dias: entra na janela.
            now = expires.minus(Duration.ofDays(5))
            readRobotStatus(context, db).also {
                assertTrue(it.licensed)
                assertTrue("faltando 5 dias entra na faixa", it.paidEndingSoon)
                assertFalse(it.paidExpired)
            }
            // Vencido: derruba licensed, marca paidExpired e mantém paidEndsAt (para "terminou em 18/04") e deviceCode.
            now = expires.plusSeconds(1)
            readRobotStatus(context, db).also {
                assertFalse(it.licensed)
                assertTrue(it.paidExpired)
                assertFalse(it.paidEndingSoon)
                assertEquals(expires, it.paidEndsAt)
                assertFalse(it.trialExpired)
                assertFalse(it.isActive)
                assertEquals(DeviceCode.format(device), it.deviceCode)
            }
        } finally {
            db.close()
        }
    }

    @Test fun `refused keep-alive after date fix keeps the mark for a later watchdog round without repeating alerts or failure writes`() {
        ShadowLog.clear()
        try {
            controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
            runBlocking { controller.initialize() }
            ActivationRuntime.setForTest(controller)
            val expires = activatePaid(1)

            now = expires.plus(Duration.ofDays(3))
            RobotWatchdog.run(context)
            assertEquals(RobotAlerts.TEXT_PLANO_VENCIDO, requireNotNull(alert()).text())
            assertTrue(RobotWatchState(context).keepAliveStoppedForLicense)

            now = t0.plus(Duration.ofHours(1))
            var attempts = 0
            KeepAlive.starter = { _, _ ->
                attempts++
                throw ForegroundServiceStartNotAllowedException("app em segundo plano")
            }
            ShadowLog.clear()
            RobotWatchdog.run(context)

            assertNull("data corrigida: aviso de plano vencido sai", alert())
            assertEquals("tenta ligar na rodada normal", 1, attempts)
            assertTrue("recusa em segundo plano não gasta a marca", RobotWatchState(context).keepAliveStoppedForLicense)
            assertEquals("mantém apenas o alarme normal do vigia", 1, alarms().size)
            assertEquals(1, ShadowLog.getLogsForTag("KeepAlive").size)
            val firstFailureAt = RobotWatchState(context).keepAliveFailureAt
            assertTrue(firstFailureAt > 0L)

            repeat(2) {
                now = now.plus(Duration.ofMinutes(10))
                RobotWatchdog.run(context)
            }
            assertEquals("só tenta novamente nas rodadas normais do vigia", 3, attempts)
            assertNull("recusa repetida não gera aviso ao dono", alert())
            assertEquals("não cria alarme extra", 1, alarms().size)
            assertTrue("marca segue preservada após recusas repetidas", RobotWatchState(context).keepAliveStoppedForLicense)
            assertEquals("falha igual não regrava o carimbo a cada rodada", firstFailureAt, RobotWatchState(context).keepAliveFailureAt)
            assertEquals("recusa igual não repete Log.w a cada rodada", 1, ShadowLog.getLogsForTag("KeepAlive").size)

            var accepted = 0
            KeepAlive.starter = { _, _ -> accepted++ }
            now = now.plus(Duration.ofMinutes(10))
            RobotWatchdog.run(context)
            assertEquals("quando o Android aceita, o modo robô ligado volta", 1, accepted)
            assertFalse("marca gasta somente quando o pedido foi aceito", RobotWatchState(context).keepAliveStoppedForLicense)
            assertNull("diagnóstico de falha limpo ao aceitar", RobotWatchState(context).keepAliveFailure)
            KeepAlive.startHandled()

            now = now.plus(Duration.ofMinutes(10))
            RobotWatchdog.run(context)
            assertEquals("depois de aceito não tenta ligar de novo", 1, accepted)
        } finally {
            ShadowLog.clear()
        }
    }

    @Test fun `keepAliveStoppedForLicense mark is preserved when coming only from active alert and spent when compiled off or paused`() {
        controller = ActivationController(store, keys.verifier, { device }, clockStore, uptime = { 0L }) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        activatePaid(1)

        // Marca veio apenas do aviso de licença recém-limpo: recusa preserva a marca para a próxima rodada.
        RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO)
        RobotWatchState(context).keepAliveStoppedForLicense = false
        var attempts = 0
        KeepAlive.starter = { _, _ ->
            attempts++
            throw ForegroundServiceStartNotAllowedException("app em segundo plano")
        }
        RobotWatchdog.run(context)
        assertNull("aviso limpo com licença válida", alert())
        assertEquals(1, attempts)
        assertTrue(
            "recusa preserva a marca mesmo quando ela veio só do aviso recém-limpo",
            RobotWatchState(context).keepAliveStoppedForLicense,
        )

        // Dono pausou o robô: não liga o modo e gasta a marca.
        MessagingSettings(context).paused = true
        var callsAfterPause = 0
        KeepAlive.starter = { _, _ -> callsAfterPause++ }
        RobotWatchdog.run(context)
        assertEquals("robô pausado pelo dono não tenta ligar", 0, callsAfterPause)
        assertFalse("pausa do dono gasta a marca", RobotWatchState(context).keepAliveStoppedForLicense)

        // Modo desligado por compilação: não tenta ligar e gasta a marca.
        MessagingSettings(context).paused = false
        RobotWatchState(context).keepAliveStoppedForLicense = true
        KeepAlive.enabled = { false }
        var callsWhenDisabled = 0
        KeepAlive.starter = { _, _ -> callsWhenDisabled++ }
        RobotWatchdog.run(context)
        assertEquals("desligado por compilação não tenta ligar", 0, callsWhenDisabled)
        assertFalse("modo desligado por compilação gasta a marca", RobotWatchState(context).keepAliveStoppedForLicense)
    }
}
