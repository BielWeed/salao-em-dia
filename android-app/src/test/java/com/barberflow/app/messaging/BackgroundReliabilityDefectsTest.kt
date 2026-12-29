package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.licensing.DeviceCode
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/**
 * Testes das 7 correções de confiabilidade em segundo plano do lote 0.5.74-B:
 * 1) BlindWindowNotice com commit(), entrega em thread de fundo sob WakeLock curto e retryPending() no vigia e AppEntry;
 * 2) RoboLigadoService.isRunning + reinício pelo vigia quando o serviço morreu com licença confirmada;
 * 3) Tokens únicos em KeepAlive contra corrida de START_STICKY (intent == null) e limite de mapa;
 * 4) RobotWatchdog.arm() recusa armar quando !operationalEnabled;
 * 5) BOOT_COMPLETED tardio não apaga activeAlertKind de aviso vivo levantado neste boot/processo;
 * 6) TrialReminder e PaidReminder conferem KEY_NOTIFIED_LICENSE antes de zone() e consultam zone() uma única vez;
 * 7) RobotWatchdog.onBootOrUpdate() aplica shouldStartKeepAlive(settings).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackgroundReliabilityDefectsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val listener = "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")

    private val originalBlindBackground = BlindWindowNotice.background
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalKeepAliveClock = KeepAlive.clock
    private val originalServiceForeground = RoboLigadoService.foregroundStarter
    private val originalServiceBackground = RoboLigadoService.background
    private val originalServiceStopper = RoboLigadoService.stopper
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalLicense = robotLicenseProvider
    private val originalRebinder = AppStartup.listenerRebinder
    private val originalBootCount = StoppedWithoutWarning.bootCountProvider

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun alert(): Notification? = shadowOf(manager).getNotification(RobotAlerts.NOTIFICATION_ID)
    private fun blindNotice(): Notification? = shadowOf(manager).getNotification(BlindWindowNotice.NOTIFICATION_ID)
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    @Before
    fun setUp() {
        listOf(
            "messaging_safety",
            "robot_watch",
            BlindWindowNotice.PREFS_FILE,
            TrialReminder.PREFS_FILE,
            PaidReminder.PREFS_FILE,
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        BlindWindowNotice(context).clear()
        KeepAlive.resetPendingForTest()
        RoboLigadoService.setRunningForTest(false)
        RobotAlerts.resetBootAlertClearedForTest()
        BlindWindowNotice.background = { it.run() }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        RoboLigadoService.background = { it.run() }
        RobotWatchdog.background = { it.run() }
        robotLicenseProvider = { true }
        AppStartup.listenerRebinder = { }
        MessagingSettings(context).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
        }
        grantListener(true)
        manager.cancelAll()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        BlindWindowNotice(context).clear()
        BlindWindowNotice.background = originalBlindBackground
        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        KeepAlive.clock = originalKeepAliveClock
        RoboLigadoService.foregroundStarter = originalServiceForeground
        RoboLigadoService.background = originalServiceBackground
        RoboLigadoService.stopper = originalServiceStopper
        RoboLigadoService.setRunningForTest(false)
        RobotWatchdog.background = originalWatchdogBackground
        RobotWatchdog.clock = originalWatchdogClock
        RobotWatchdog.cancel(context)
        robotLicenseProvider = originalLicense
        AppStartup.listenerRebinder = originalRebinder
        StoppedWithoutWarning.bootCountProvider = originalBootCount
        ActivationRuntime.resetForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        AppDatabase.resetForTest()
    }

    // ---------- Bug 1: BlindWindowNotice commit(), WakeLock em thread de fundo e retryPending ----------

    private class CommitSpyPreferences(
        private val delegate: SharedPreferences,
        private val commitResult: Boolean,
        private val commitCalls: AtomicInteger,
        private val applyCalls: AtomicInteger,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor = CommitSpyEditor(
            delegate.edit(),
            commitResult,
            commitCalls,
            applyCalls,
        )
    }

    private class CommitSpyEditor(
        private val delegate: SharedPreferences.Editor,
        private val commitResult: Boolean,
        private val commitCalls: AtomicInteger,
        private val applyCalls: AtomicInteger,
    ) : SharedPreferences.Editor by delegate {
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { delegate.putLong(key, value) }
        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { delegate.putString(key, value) }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { delegate.putBoolean(key, value) }
        override fun clear(): SharedPreferences.Editor = apply { delegate.clear() }
        override fun remove(key: String?): SharedPreferences.Editor = apply { delegate.remove(key) }
        override fun apply() {
            applyCalls.incrementAndGet()
            delegate.apply()
        }

        override fun commit(): Boolean {
            commitCalls.incrementAndGet()
            return if (commitResult) delegate.commit() else false
        }
    }

    private fun wrappedPrefsContext(
        commitResult: Boolean,
        commitCalls: AtomicInteger,
        applyCalls: AtomicInteger,
    ): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            CommitSpyPreferences(context.getSharedPreferences(name, mode), commitResult, commitCalls, applyCalls)
    }

    @Test(timeout = 30_000)
    fun `bug 1 - saveEntries uses commit and returns false without scheduling when commit fails`() {
        val commits = AtomicInteger(0)
        val applies = AtomicInteger(0)
        val failingContext = wrappedPrefsContext(commitResult = false, commits, applies)
        val posted = AtomicInteger(0)
        val windowFrom = 1_800_000_000_000L

        val result = BlindWindowNotice(failingContext, now = { windowFrom }) { _, _ -> posted.incrementAndGet() }
            .record(windowFrom, "wa:" + "a".repeat(64), "Ana")

        assertFalse("falha no commit não deve agendar nem mentir sucesso", result)
        assertEquals("saveEntries deve usar commit()", 1, commits.get())
        assertEquals("saveEntries não deve usar apply()", 0, applies.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertEquals(0, posted.get())

        val okCommits = AtomicInteger(0)
        val okApplies = AtomicInteger(0)
        val okContext = wrappedPrefsContext(commitResult = true, okCommits, okApplies)
        assertTrue(
            BlindWindowNotice(okContext, now = { windowFrom })
                .record(windowFrom, "wa:" + "a".repeat(64), "Ana"),
        )
        assertEquals("gravação com sucesso usa commit()", 1, okCommits.get())
        assertEquals(0, okApplies.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertNotNull("notificação da janela anterior está na bandeja", blindNotice())

        // Falha no commit() de uma nova janela não pode cancelar a notificação da janela anterior.
        val failNextCommits = AtomicInteger(0)
        val failNextApplies = AtomicInteger(0)
        val failNextContext = wrappedPrefsContext(commitResult = false, failNextCommits, failNextApplies)
        assertFalse(
            BlindWindowNotice(failNextContext, now = { windowFrom + 60_000L })
                .record(windowFrom + 60_000L, "wa:" + "b".repeat(64), "Bia"),
        )
        assertEquals(1, failNextCommits.get())
        assertNotNull("commit falho na janela nova preserva a notificação da janela anterior", blindNotice())
    }

    @Test(timeout = 30_000)
    fun `bug 1 - delayed post runs on background executor under a short WakeLock released on success, delivery error and dispatch error`() {
        val windowFrom = 1_800_000_000_000L

        // 1) Executor padrão: entrega fora da thread principal e libera o WakeLock.
        BlindWindowNotice.background = originalBlindBackground
        val latch = CountDownLatch(1)
        val deliveredThread = AtomicReference<Thread?>()
        val heldDuringDelivery = AtomicBoolean(false)
        val lockDuringDelivery = AtomicReference<PowerManager.WakeLock?>()

        assertTrue(
            BlindWindowNotice(context, now = { windowFrom }) { _, _ ->
                deliveredThread.set(Thread.currentThread())
                val lock = ShadowPowerManager.getLatestWakeLock()
                lockDuringDelivery.set(lock)
                heldDuringDelivery.set(lock?.isHeld == true)
                latch.countDown()
            }.record(windowFrom, "wa:" + "1".repeat(64), "Ana"),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertTrue("entrega em thread de fundo terminou", latch.await(5, TimeUnit.SECONDS))
        assertNotEquals("entrega não pode rodar na thread principal", Looper.getMainLooper().thread, deliveredThread.get())
        assertTrue("WakeLock deve estar ativo durante a entrega", heldDuringDelivery.get())
        val deadline = System.currentTimeMillis() + 2_000L
        while (lockDuringDelivery.get()?.isHeld == true && System.currentTimeMillis() < deadline) {
            Thread.sleep(5L)
        }
        assertFalse("WakeLock deve ser liberado no finally após entrega", requireNotNull(lockDuringDelivery.get()).isHeld)

        // 2) Falha na entrega também libera o WakeLock.
        val lockBeforeError = ShadowPowerManager.getLatestWakeLock()
        BlindWindowNotice.background = { it.run() }
        val errorLock = AtomicReference<PowerManager.WakeLock?>()
        assertTrue(
            BlindWindowNotice(context, now = { windowFrom }) { _, _ ->
                errorLock.set(ShadowPowerManager.getLatestWakeLock())
                throw SecurityException("falha simulada")
            }.record(windowFrom + 1_000L, "wa:" + "2".repeat(64), "Bia"),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertNotNull(errorLock.get())
        assertNotSame(lockBeforeError, errorLock.get())
        assertFalse("WakeLock deve ser liberado mesmo quando deliver lança", errorLock.get()!!.isHeld)

        // 3) Falha ao despachar no executor também libera o WakeLock e permite nova tentativa.
        val lockBeforeReject = ShadowPowerManager.getLatestWakeLock()
        BlindWindowNotice.background = { throw IllegalStateException("executor recusou") }
        val postedAfterRejection = AtomicInteger(0)
        assertTrue(
            BlindWindowNotice(context, now = { windowFrom + 2_000L }) { _, _ -> postedAfterRejection.incrementAndGet() }
                .record(windowFrom + 2_000L, "wa:" + "3".repeat(64), "Carla"),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        val rejectedLock = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertNotSame(lockBeforeReject, rejectedLock)
        assertFalse("WakeLock deve ser liberado quando background lança", rejectedLock.isHeld)

        BlindWindowNotice.background = { it.run() }
        assertTrue(
            "rejeição do executor deve limpar scheduledPost para retryPending funcionar",
            BlindWindowNotice(context, now = { windowFrom + 2_000L }) { _, _ -> postedAfterRejection.incrementAndGet() }
                .retryPending(),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertEquals(1, postedAfterRejection.get())
    }

    @Test(timeout = 30_000)
    fun `bug 1 - watchdog retries pending blind notice when operational and skips when disabled, and AppEntry calls retryPending on IO`() {
        val windowFrom = 1_800_000_000_000L
        RobotWatchdog.clock = { windowFrom + 5_000L }

        // Simula pendência deixada no disco após morte do processo no atraso de 1 s.
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)
        val entries = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "wa:" + "4".repeat(64)).put("name", "Diego"))
            .toString()
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", windowFrom)
                .putString("entries", entries)
                .putBoolean("post_pending", true)
                .commit(),
        )

        // Com robô desligado, o vigia não dispara o aviso.
        MessagingSettings(context).operationalEnabled = false
        RobotWatchdog.run(context)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertNull(blindNotice())

        // Com robô ligado (mesmo pausado/desconectado), o vigia reagenda e entrega o aviso pendente.
        MessagingSettings(context).apply {
            operationalEnabled = true
            paused = true
            setListenerConnected(false)
        }
        RobotWatchdog.run(context)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        val delivered = requireNotNull(blindNotice())
        assertEquals("1 cliente ficou sem resposta", delivered.title())

        // Conferência estrutural de AppEntry: retryPending() dentro de Dispatchers.IO e protegido por operationalEnabled.
        val appEntry = listOf(
            File("src/main/java/com/barberflow/app/AppEntry.kt"),
            File("android-app/src/main/java/com/barberflow/app/AppEntry.kt"),
        ).first { it.isFile }.readText()
        assertEquals(
            "AppEntry deve chamar BlindWindowNotice(appContext).retryPending() no início e no ON_RESUME",
            2,
            Regex("""BlindWindowNotice\(appContext\)\.retryPending\(\)""").findAll(appEntry).count(),
        )
        assertTrue(appEntry.contains("withContext(Dispatchers.IO)"))
        assertTrue(appEntry.contains("scope.launch(Dispatchers.IO)"))
    }

    // ---------- Bug 2: RoboLigadoService.isRunning + reinício pelo vigia ----------

    private fun service(): Service = Robolectric.buildService(RoboLigadoService::class.java).create().get()

    @Test(timeout = 30_000)
    fun `bug 2 - RoboLigadoService isRunning tracks foreground entry, failure, self-stop and onDestroy`() {
        assertFalse(RoboLigadoService.isRunning)
        val controller = Robolectric.buildService(RoboLigadoService::class.java).create()
        val svc = controller.get()

        svc.onStartCommand(Intent(), 0, 1)
        assertTrue("isRunning liga após enterForeground com sucesso", RoboLigadoService.isRunning)

        // Falha sem ser o início mais recente não pode apagar isRunning.
        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("recusado") }
        RoboLigadoService.stopper = { _, _ -> false }
        svc.onStartCommand(Intent(), 0, 2)
        assertTrue("início antigo que perdeu corrida não apaga isRunning", RoboLigadoService.isRunning)

        // Falha sendo o início mais recente desliga isRunning.
        RoboLigadoService.stopper = { _, _ -> true }
        svc.onStartCommand(Intent(), 0, 3)
        assertFalse("falha no início mais recente desliga isRunning", RoboLigadoService.isRunning)

        // Volta a ficar ativo e sai por perda de licença.
        RoboLigadoService.foregroundStarter = originalServiceForeground
        svc.onStartCommand(Intent(), 0, 4)
        assertTrue(RoboLigadoService.isRunning)

        robotLicenseProvider = { false }
        RoboLigadoService.stopper = { _, _ -> false }
        svc.onStartCommand(Intent(), 0, 5)
        assertTrue("stopSelfResult(false) não desliga isRunning", RoboLigadoService.isRunning)

        RoboLigadoService.stopper = { _, _ -> true }
        svc.onStartCommand(Intent(), 0, 6)
        assertFalse("ao sair do foreground por falta de licença desliga isRunning", RoboLigadoService.isRunning)

        // onDestroy também desliga isRunning.
        robotLicenseProvider = { true }
        svc.onStartCommand(Intent(), 0, 7)
        assertTrue(RoboLigadoService.isRunning)
        controller.destroy()
        assertFalse("onDestroy desliga isRunning", RoboLigadoService.isRunning)

        // Instância antiga sendo destruída ou saindo após nova instância assumir nunca apaga activeInstance da nova.
        val controller1 = Robolectric.buildService(RoboLigadoService::class.java).create()
        val controller2 = Robolectric.buildService(RoboLigadoService::class.java).create()
        val svc1 = controller1.get()
        val svc2 = controller2.get()
        var delayedStop: Runnable? = null
        RoboLigadoService.background = { task -> delayedStop = task }
        robotLicenseProvider = { false }
        svc1.onStartCommand(Intent(), 0, 8)
        assertTrue(RoboLigadoService.isRunning)

        // svc2 assume o serviço ativo.
        RoboLigadoService.background = { it.run() }
        robotLicenseProvider = { true }
        svc2.onStartCommand(Intent(), 0, 9)
        assertTrue(RoboLigadoService.isRunning)

        // Worker atrasado de svc1 e destroy() de svc1 não podem derrubar isRunning de svc2.
        robotLicenseProvider = { false }
        RoboLigadoService.stopper = { _, _ -> true }
        delayedStop?.run()
        assertTrue("stop tardio de instância antiga não pode apagar isRunning da nova", RoboLigadoService.isRunning)
        controller1.destroy()
        assertTrue("onDestroy de instância antiga não pode apagar isRunning da nova", RoboLigadoService.isRunning)
        controller2.destroy()
        assertFalse("onDestroy da instância ativa desliga isRunning", RoboLigadoService.isRunning)
    }

    @Test(timeout = 30_000)
    fun `bug 2 - permanent foreground failure stops watchdog restart loop until package update, disable, clear or real success`() {
        val keysDir = temporary.newFolder("wd-perm-fgs")
        val fixedNow = Instant.parse("2026-03-18T15:00:00Z")
        val keys = TestKeys(keysDir)
        val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activation = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { fixedNow }
        runBlocking {
            activation.initialize()
            val issued = keys.issuer(issuedAt = fixedNow).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, activation.activate(issued.token))
        }
        ActivationRuntime.setForTest(activation)
        robotLicenseProvider = ::readLicenseFromActivation
        MessagingSettings(context).setListenerConnected(true)

        val state = RobotWatchState(context)
        val starts = mutableListOf<Intent>()
        KeepAlive.starter = { _, intent -> starts += intent }

        // Falha permanente (canRetry = false): grava keepAlivePermanentFailure e limpa keepAliveStartRefused.
        RoboLigadoService.foregroundStarter = { _, _, _, _ -> throw SecurityException("tipo negado") }
        val svc = service()
        assertEquals(Service.START_NOT_STICKY, svc.onStartCommand(Intent(), 0, 1))
        assertTrue("falha permanente deve persistir keepAlivePermanentFailure", state.keepAlivePermanentFailure)
        assertFalse("falha permanente não marca keepAliveStartRefused", state.keepAliveStartRefused)
        assertNotNull(state.keepAliveFailure)

        // Mesmo que um start() direto seja aceito sem enterForeground() concluir, a falha não é apagada.
        assertTrue(KeepAlive.start(context))
        assertNotNull("start() aceito não apaga keepAliveFailure antes de enterForeground()", state.keepAliveFailure)
        assertTrue("start() aceito não apaga keepAlivePermanentFailure antes de enterForeground()", state.keepAlivePermanentFailure)
        KeepAlive.startHandled(starts.last().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        starts.clear()

        // Rodada do vigia após falha permanente não pode reiniciar em loop (nem mesmo se stoppedForLicense estiver true).
        RobotWatchdog.run(context)
        assertTrue("vigia não pode reiniciar serviço após falha permanente (canRetry = false)", starts.isEmpty())
        state.keepAliveStoppedForLicense = true
        RobotWatchdog.run(context)
        assertTrue("nem retorno de licença deve entrar em loop após falha permanente", starts.isEmpty())

        // BOOT_COMPLETED sem troca de pacote mantém a proteção; MY_PACKAGE_REPLACED limpa e permite tentar de novo.
        RobotWatchdog.onBootOrUpdate(context, packageReplaced = false)
        assertTrue("boot sem atualização não pode reiniciar após falha permanente", starts.isEmpty())
        assertTrue(state.keepAlivePermanentFailure)

        RobotWatchdog.onBootOrUpdate(context, packageReplaced = true)
        assertFalse("MY_PACKAGE_REPLACED limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)
        assertEquals("atualização volta a permitir tentativa de iniciar KeepAlive", 1, starts.size)

        // enterForeground() com sucesso também limpa keepAlivePermanentFailure e keepAliveFailure.
        state.keepAlivePermanentFailure = true
        state.recordKeepAliveFailure("SecurityException: anterior")
        RoboLigadoService.foregroundStarter = originalServiceForeground
        svc.onStartCommand(starts.single(), 0, 2)
        assertFalse("enterForeground() bem-sucedido limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)
        assertNull("enterForeground() bem-sucedido limpa keepAliveFailure", state.keepAliveFailure)

        // stopRobotExtras() e !KeepAlive.enabled() também limpam keepAlivePermanentFailure.
        state.keepAlivePermanentFailure = true
        stopRobotExtras(context)
        assertFalse("clearLocalData/stopRobotExtras limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)

        state.keepAlivePermanentFailure = true
        KeepAlive.enabled = { false }
        assertFalse(KeepAlive.start(context))
        assertFalse("KeepAlive desabilitado limpa keepAlivePermanentFailure", state.keepAlivePermanentFailure)
    }

    @Test(timeout = 30_000)
    fun `bug 2 - watchdog restarts KeepAlive when licensed and service is not running even with keepAliveStartRefused false`() {
        val keysDir = temporary.newFolder("wd-restart-fgs")
        val fixedNow = Instant.parse("2026-03-18T15:00:00Z")
        val keys = TestKeys(keysDir)
        val device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activation = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { fixedNow }
        runBlocking {
            activation.initialize()
            val issued = keys.issuer(issuedAt = fixedNow).issuePaid(device, 1, null)
            assertEquals(ActivationResult.ACTIVATED, activation.activate(issued.token))
        }
        ActivationRuntime.setForTest(activation)
        robotLicenseProvider = ::readLicenseFromActivation

        val starts = mutableListOf<Intent>()
        KeepAlive.starter = { _, intent -> starts += intent }
        MessagingSettings(context).setListenerConnected(true)
        RobotWatchState(context).apply {
            keepAliveStartRefused = false
            keepAliveStoppedForLicense = false
        }
        RoboLigadoService.setRunningForTest(false)
        try {
            // Serviço morto pelo sistema/OEM: reinicia mesmo com keepAliveStartRefused == false.
            RobotWatchdog.run(context)
            assertEquals("serviço morto deve ser reiniciado na rodada do vigia", 1, starts.size)

            // Enquanto o início ainda está pendente, não dispara duplicata.
            RobotWatchdog.run(context)
            assertEquals("com início pendente não duplica KeepAlive.start", 1, starts.size)

            // Quando o serviço entrou em primeiro plano (token atendido + isRunning = true), não reinicia.
            KeepAlive.startHandled(starts.single().getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
            RoboLigadoService.setRunningForTest(true)
            RobotWatchdog.run(context)
            assertEquals("com serviço vivo não chama KeepAlive.start", 1, starts.size)

            // Se morrer de novo sem aviso, a próxima rodada reinicia.
            RoboLigadoService.setRunningForTest(false)
            RobotWatchdog.run(context)
            assertEquals("nova queda do serviço reinicia na rodada seguinte", 2, starts.size)
        } finally {
            RoboLigadoService.setRunningForTest(false)
        }
    }

    // ---------- Bug 3: Tokens únicos contra corrida de START_STICKY ----------

    @Test(timeout = 30_000)
    fun `bug 3 - KeepAlive tracks unique start tokens so START_STICKY null intent and invalid tokens never consume a pending start`() {
        val starts = mutableListOf<Intent>()
        KeepAlive.starter = { _, intent -> starts += intent }

        assertTrue(KeepAlive.start(context))
        assertTrue(KeepAlive.start(context))
        val token1 = starts[0].getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L)
        val token2 = starts[1].getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L)
        assertTrue("tokens devem ser positivos", token1 > 0L && token2 > 0L)
        assertNotEquals("cada pedido recebe um token único", token1, token2)
        assertTrue(KeepAlive.isStartPending())

        // Redelivery START_STICKY (intent == null) ou Intent sem extra nunca consomem token pendente.
        val svc = service()
        svc.onStartCommand(null, 0, 10)
        assertTrue("START_STICKY (intent == null) não pode consumir início pendente", KeepAlive.isStartPending())
        svc.onStartCommand(Intent(), 0, 11)
        assertTrue("Intent sem token não pode consumir início pendente", KeepAlive.isStartPending())
        KeepAlive.startHandled(0L)
        KeepAlive.startHandled(-5L)
        assertTrue(KeepAlive.isStartPending())

        // Atender token1 duas vezes nunca consome token2.
        svc.onStartCommand(starts[0], 0, 12)
        assertTrue("token2 ainda está pendente", KeepAlive.isStartPending())
        KeepAlive.startHandled(token1)
        assertTrue("token1 repetido não pode consumir token2", KeepAlive.isStartPending())

        // Falha em starter remove apenas o próprio token e preserva token2.
        KeepAlive.starter = { _, _ -> throw IllegalStateException("recusado") }
        assertFalse(KeepAlive.start(context))
        assertTrue("falha do pedido novo não pode remover token2 ainda pendente", KeepAlive.isStartPending())

        // Atender token2 esvazia o conjunto de pendentes.
        svc.onStartCommand(starts[1], 0, 13)
        assertFalse(KeepAlive.isStartPending())
    }

    @Test(timeout = 30_000)
    fun `bug 3 - pending token expiration is tracked per token so an old expired start never hides a fresh start`() {
        var now = 10_000L
        KeepAlive.clock = { now }
        val starts = mutableListOf<Intent>()
        KeepAlive.starter = { _, intent -> starts += intent }

        assertTrue(KeepAlive.start(context))
        now += 8_000L
        assertTrue(KeepAlive.start(context))
        now += 3_000L // token1 expirou (11 s), token2 ainda é novo (3 s)

        assertTrue("token2 novo mantém início pendente mesmo com token1 vencido", KeepAlive.isStartPending())
        KeepAlive.startHandled(starts[1].getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        assertFalse("depois que token2 foi atendido, token1 vencido não prende stop()", KeepAlive.isStartPending())

        // Teto exato de 64 tokens: ao enviar 70 sem atender, os 6 mais antigos são descartados.
        starts.clear()
        repeat(70) { assertTrue(KeepAlive.start(context)) }
        assertEquals(70, starts.size)
        for (index in 6 until 70) {
            KeepAlive.startHandled(starts[index].getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
        }
        assertFalse("os 6 tokens mais antigos já foram descartados para respeitar o teto de 64", KeepAlive.isStartPending())
    }

    // ---------- Bug 4: RobotWatchdog.arm() checa operationalEnabled ----------

    @Test(timeout = 30_000)
    fun `bug 4 - arm does nothing when robot is not operational`() {
        MessagingSettings(context).operationalEnabled = false
        RobotWatchdog.arm(context)
        assertTrue("não deve armar alarme quando operationalEnabled == false", alarms().isEmpty())
        assertEquals(0L, RobotWatchState(context).nextTickAt)

        clearLocalDataAndStopRobotExtras(context) { MessagingSettings(context).clearLocalData() }
        RobotWatchdog.arm(context)
        assertTrue("após limpar dados não deve rearmar o alarme", alarms().isEmpty())
        assertEquals(0L, RobotWatchState(context).nextTickAt)
    }

    // ---------- Bug 5: BOOT_COMPLETED tardio não apaga aviso vivo deste boot/processo ----------

    @Test(timeout = 30_000)
    fun `bug 5 - late BOOT_COMPLETED never clears activeAlertKind after StoppedWithoutWarning or a live tray alert`() {
        // Caso 1: StoppedWithoutWarning já limpou o aviso herdado do boot anterior; aviso novo é levantado e depois chega BOOT_COMPLETED tardio.
        StoppedWithoutWarning.bootCountProvider = { 10 }
        RobotWatchState(context).lastBootCount = 9
        RobotWatchState(context).activeAlertKind = RobotAlertKind.DESCONECTADO.name

        StoppedWithoutWarning.onAppCreate(context, versionCode = 50)
        assertNull("StoppedWithoutWarning limpa aviso de antes do boot", RobotWatchState(context).activeAlertKind)

        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlertKind.DESCONECTADO.name, RobotWatchState(context).activeAlertKind)
        // Mesmo se a dona descartou o aviso depois, o BOOT_COMPLETED tardio não pode rearmar o alerta.
        manager.cancelAll()

        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = false)
        assertEquals(
            "BOOT_COMPLETED tardio não pode apagar activeAlertKind após o boot já ter sido tratado",
            RobotAlertKind.DESCONECTADO.name,
            RobotWatchState(context).activeAlertKind,
        )

        // Caso 2: BOOT_COUNT indisponível (-1), mas o aviso já está vivo na bandeja deste processo.
        RobotAlerts.resetBootAlertClearedForTest()
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PERMISSAO))
        assertNotNull(alert())

        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = false)
        assertEquals(
            "BOOT_COMPLETED tardio não pode apagar aviso vivo na bandeja",
            RobotAlertKind.PERMISSAO.name,
            RobotWatchState(context).activeAlertKind,
        )

        // Mesmo depois que a dona dispensa a notificação, um 2º BOOT_COMPLETED tardio continua sem apagar activeAlertKind.
        manager.cancelAll()
        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = false)
        assertEquals(
            "bootAlertCleared deve ficar marcado mesmo quando o aviso estava vivo na bandeja",
            RobotAlertKind.PERMISSAO.name,
            RobotWatchState(context).activeAlertKind,
        )

        // Controle: no primeiro BOOT_COMPLETED com bandeja vazia, o aviso herdado do disco é limpo.
        RobotAlerts.resetBootAlertClearedForTest()
        manager.cancelAll()
        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = false)
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    @Test(timeout = 30_000)
    fun `late MY_PACKAGE_REPLACED never clears activeAlertKind after StoppedWithoutWarning or a live tray alert`() {
        // Caso 1: StoppedWithoutWarning já tratou a atualização e a versão nova levantou aviso.
        StoppedWithoutWarning.bootCountProvider = { 10 }
        RobotWatchState(context).lastVersionCode = 50
        RobotWatchState(context).lastBootCount = 10
        RobotWatchState(context).activeAlertKind = RobotAlertKind.DESCONECTADO.name

        StoppedWithoutWarning.onAppCreate(context, versionCode = 51)
        assertNull("StoppedWithoutWarning limpa aviso da versão anterior", RobotWatchState(context).activeAlertKind)

        assertTrue(RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        assertEquals(RobotAlertKind.DESCONECTADO.name, RobotWatchState(context).activeAlertKind)
        manager.cancelAll()

        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = true)
        assertEquals(
            "MY_PACKAGE_REPLACED tardio não pode apagar activeAlertKind após troca de versão já tratada",
            RobotAlertKind.DESCONECTADO.name,
            RobotWatchState(context).activeAlertKind,
        )

        // Caso 2: aviso vivo na bandeja da versão nova quando MY_PACKAGE_REPLACED chega atrasado.
        RobotAlerts.resetBootAlertClearedForTest()
        assertTrue(RobotAlerts(context).raise(RobotAlertKind.PLANO_VENCIDO))
        assertNotNull(alert())

        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = true)
        assertEquals(
            "MY_PACKAGE_REPLACED tardio não pode apagar aviso vivo na bandeja",
            RobotAlertKind.PLANO_VENCIDO.name,
            RobotWatchState(context).activeAlertKind,
        )

        // Mesmo após a dona dispensar, um segundo MY_PACKAGE_REPLACED tardio não apaga activeAlertKind.
        manager.cancelAll()
        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = true)
        assertEquals(
            RobotAlertKind.PLANO_VENCIDO.name,
            RobotWatchState(context).activeAlertKind,
        )

        // Controle: no primeiro MY_PACKAGE_REPLACED com bandeja vazia, o aviso herdado é esquecido.
        RobotAlerts.resetBootAlertClearedForTest()
        manager.cancelAll()
        RobotWatchdog.onBootOrUpdate(context, trayCleared = true, packageReplaced = true)
        assertNull(RobotWatchState(context).activeAlertKind)
    }

    // ---------- Bug 6: TrialReminder e PaidReminder checam prefs antes de zone() e resolvem zone() 1x ----------

    @Test(timeout = 30_000)
    fun `bug 6 - TrialReminder and PaidReminder check notified preference before zone and resolve zone only once`() {
        val trialEnd = Instant.parse("2026-12-27T02:59:59Z")
        val trialNow = Instant.parse("2026-12-25T15:00:00Z") // 12:00 SP, <= 2 dias
        val trialNight = Instant.parse("2026-12-25T03:05:00Z") // 00:05 SP
        val trialView = ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.TRIAL,
            trialExpiresAt = trialEnd,
            trialLicenseId = UUID.fromString("11111111-1111-4111-8111-111111111111"),
        )
        val trialZoneCalls = AtomicInteger(0)
        val trialReminder = TrialReminder(context, zone = { trialZoneCalls.incrementAndGet(); saoPaulo })

        assertFalse(trialReminder.notifyIfDue(trialView, trialNight))
        assertEquals("madrugada consulta zone() uma vez", 1, trialZoneCalls.get())

        trialZoneCalls.set(0)
        assertTrue(trialReminder.notifyIfDue(trialView, trialNow))
        assertEquals("entrega reaproveita zone() e consulta uma única vez", 1, trialZoneCalls.get())

        trialZoneCalls.set(0)
        assertFalse(trialReminder.notifyIfDue(trialView, trialNow))
        assertEquals("já notificado não deve consultar zone()", 0, trialZoneCalls.get())

        val paidEnd = Instant.parse("2026-04-19T02:59:59Z")
        val paidNow = Instant.parse("2026-04-14T15:00:00Z") // 12:00 SP, <= 5 dias
        val paidNight = Instant.parse("2026-04-14T03:05:00Z") // 00:05 SP
        val paidView = ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.PAID,
            expiresAt = paidEnd,
            licenseId = UUID.fromString("33333333-3333-4333-8333-333333333333"),
        )
        val paidZoneCalls = AtomicInteger(0)
        val paidReminder = PaidReminder(context, zone = { paidZoneCalls.incrementAndGet(); saoPaulo })

        assertFalse(paidReminder.notifyIfDue(paidView, paidNight))
        assertEquals("madrugada consulta zone() uma vez", 1, paidZoneCalls.get())

        paidZoneCalls.set(0)
        assertTrue(paidReminder.notifyIfDue(paidView, paidNow))
        assertEquals("entrega reaproveita zone() e consulta uma única vez", 1, paidZoneCalls.get())

        paidZoneCalls.set(0)
        assertFalse(paidReminder.notifyIfDue(paidView, paidNow))
        assertEquals("já notificado não deve consultar zone()", 0, paidZoneCalls.get())
    }

    // ---------- Bug 7: onBootOrUpdate aplica shouldStartKeepAlive(settings) ----------

    @Test(timeout = 30_000)
    fun `bug 7 - onBootOrUpdate skips KeepAlive when paused by owner on VALID or UNREADABLE license and starts on hourly pause`() {
        val starts = mutableListOf<Intent>()
        KeepAlive.starter = { _, intent -> starts += intent }
        val settings = MessagingSettings(context)
        val state = RobotWatchState(context)

        // 1) Licença VALID + pausado pela dona: não sobe e limpa keepAliveStartRefused.
        settings.paused = true
        state.keepAliveStartRefused = true
        robotLicenseProvider = { true }
        RobotWatchdog.onBootOrUpdate(context)
        assertTrue("pausado pela dona (VALID) não sobe KeepAlive no boot", starts.isEmpty())
        assertFalse(state.keepAliveStartRefused)

        // 2) Licença UNREADABLE + pausado pela dona: não sobe e limpa keepAliveStartRefused.
        state.keepAliveStartRefused = true
        state.keepAliveStoppedForLicense = false
        robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
        RobotWatchdog.onBootOrUpdate(context)
        assertTrue("pausado pela dona (UNREADABLE) não sobe KeepAlive no boot", starts.isEmpty())
        assertFalse(state.keepAliveStartRefused)

        // 3) Pausa da hora (volta sozinha): sobe KeepAlive no boot tanto em VALID quanto em UNREADABLE.
        // Limpa a pausa manual da etapa 1 porque pauseForGlobalHourlyLimit() preserva pausa da dona.
        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertTrue(settings.pausedOnlyForHourlyLimit())
        robotLicenseProvider = { true }
        RobotWatchdog.onBootOrUpdate(context)
        assertEquals("pausa da hora (VALID) sobe KeepAlive no boot", 1, starts.size)

        robotLicenseProvider = { throw IllegalStateException("disco ocupado") }
        RobotWatchdog.onBootOrUpdate(context)
        assertEquals("pausa da hora (UNREADABLE) sobe KeepAlive no boot", 2, starts.size)
    }

    // ---------- Lote 0.5.82-B: robotShouldRunForPause, BlindWindowNotice (pending_recorded_at, WakeLock de 1 s, salvar antes de canPost/canal) ----------

    @Test(timeout = 30_000)
    fun `0582-B bug 1 - KeepAlive reconcile and RobotWatchdog use robotShouldRunForPause without double lock-free pause reads`() {
        val keepAliveSource = listOf(
            File("src/main/java/com/barberflow/app/messaging/KeepAlive.kt"),
            File("android-app/src/main/java/com/barberflow/app/messaging/KeepAlive.kt"),
        ).first { it.isFile }.readText()
        val watchdogSource = listOf(
            File("src/main/java/com/barberflow/app/messaging/RobotWatchdog.kt"),
            File("android-app/src/main/java/com/barberflow/app/messaging/RobotWatchdog.kt"),
        ).first { it.isFile }.readText()

        val rawPattern = "!settings.paused || settings.pausedOnlyForHourlyLimit()"
        assertEquals(
            "a única leitura dupla fora de KeepAlive.reconcile deve viver dentro de robotShouldRunForPause",
            1,
            keepAliveSource.windowed(rawPattern.length).count { it == rawPattern },
        )
        assertTrue(keepAliveSource.contains("robotShouldRunForPause(settings)"))
        assertTrue(keepAliveSource.contains("val shouldRun = !settings.pausedAsStored || hourlyPause"))
        assertFalse(
            "RobotWatchdog não pode repetir leitura dupla de pausa fora de underOperationalLock",
            watchdogSource.contains(rawPattern),
        )
        assertEquals(
            "RobotWatchdog deve usar robotShouldRunForPause nos 6 pontos",
            6,
            Regex("""robotShouldRunForPause\(settings\)""").findAll(watchdogSource).count(),
        )
        assertTrue(
            "robotLicenseProvider(app) deve continuar fora de underOperationalLock",
            Regex("""robotShouldRunForPause\(settings\)\s*&&\s+stillInvalid\(\)""")
                .containsMatchIn(watchdogSource) &&
                Regex("""raiseLicenseAlert\(app, settings, view\)\s*\{\s*!robotLicenseProvider\(app\)\s*\}""")
                    .containsMatchIn(watchdogSource),
        )

        // Conferência comportamental: pausa manual bloqueia, pausa da hora permite.
        val settings = MessagingSettings(context)
        settings.paused = true
        assertFalse(robotShouldRunForPause(settings))
        settings.paused = false
        settings.pauseForGlobalHourlyLimit()
        assertTrue(robotShouldRunForPause(settings))
        settings.paused = false
        assertTrue(robotShouldRunForPause(settings))
    }

    @Test(timeout = 30_000)
    fun `0582-B bug 3 - retryPending measures 24h from pending_recorded_at with fallback to window_from and clears key when finished`() {
        var clock = 1_800_000_000_000L
        val oldWindowFrom = clock - 30 * 60 * 60_000L // janela começou há 30 h
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)

        // 1) record() feito agora para janela antiga grava pending_recorded_at = clock; 5 min depois ainda entrega.
        assertTrue(BlindWindowNotice(context, now = { clock }).record(oldWindowFrom, "wa:" + "a".repeat(64), "Ana"))
        assertEquals(clock, prefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))
        // Simula morte do processo preservando disco.
        val snapshot = prefs.all.toMap()
        BlindWindowNotice(context).clear()
        val restore = prefs.edit()
        for ((key, value) in snapshot) {
            when (value) {
                is Long -> restore.putLong(key, value)
                is String -> restore.putString(key, value)
                is Boolean -> restore.putBoolean(key, value)
            }
        }
        assertTrue(restore.commit())

        clock += 5 * 60_000L
        assertTrue(
            "pendência recém-gravada deve sair mesmo com window_from > 24 h",
            BlindWindowNotice(context, now = { clock }).retryPending(),
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        assertNotNull(blindNotice())
        assertFalse("post_pending limpo após entrega", prefs.getBoolean("post_pending", true))
        assertFalse(
            "pending_recorded_at deve ser removido ao concluir entrega",
            prefs.contains(BlindWindowNotice.KEY_PENDING_RECORDED_AT),
        )

        // 2) Expirada após 24 h de pending_recorded_at descarta e remove as duas chaves.
        manager.cancelAll()
        assertTrue(BlindWindowNotice(context, now = { clock }).record(oldWindowFrom, "wa:" + "b".repeat(64), "Bia"))
        val recordedAt = prefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L)
        val snapshot2 = prefs.all.toMap()
        BlindWindowNotice(context).clear()
        val restore2 = prefs.edit()
        for ((key, value) in snapshot2) {
            when (value) {
                is Long -> restore2.putLong(key, value)
                is String -> restore2.putString(key, value)
                is Boolean -> restore2.putBoolean(key, value)
            }
        }
        assertTrue(restore2.commit())

        clock = recordedAt + BlindWindowNotice.PENDING_MAX_AGE_MS + 1L
        assertFalse(BlindWindowNotice(context, now = { clock }).retryPending())
        assertFalse(prefs.getBoolean("post_pending", false))
        assertFalse(prefs.contains("post_pending"))
        assertFalse(prefs.contains(BlindWindowNotice.KEY_PENDING_RECORDED_AT))
        assertFalse(prefs.contains("entries"))
        assertFalse(prefs.contains("window_from"))

        // 3) Instalação antiga sem pending_recorded_at faz fallback para window_from.
        val entries = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "wa:" + "c".repeat(64)).put("name", "Carla"))
            .toString()
        assertTrue(
            prefs.edit()
                .clear()
                .putLong("window_from", clock - BlindWindowNotice.PENDING_MAX_AGE_MS - 1L)
                .putString("entries", entries)
                .putBoolean("post_pending", true)
                .commit(),
        )
        assertFalse(
            "sem pending_recorded_at deve usar window_from como fallback e descartar > 24 h",
            BlindWindowNotice(context, now = { clock }).retryPending(),
        )
        assertFalse(prefs.getBoolean("post_pending", false))
        assertFalse(prefs.contains("post_pending"))
        assertFalse(prefs.contains("entries"))
        assertFalse(prefs.contains("window_from"))
    }

    @Test(timeout = 30_000)
    fun `0582-B bug 4 - schedulePostLocked holds short WakeLock across the 1s delay and releases on replace, clear and delivery`() {
        val windowFrom = 1_800_000_000_000L
        BlindWindowNotice.background = { it.run() }

        // 1) Imediatamente após record(), o WakeLock da espera de 1 s está ativo.
        assertTrue(BlindWindowNotice(context, now = { windowFrom }).record(windowFrom, "wa:" + "d".repeat(64), "Davi"))
        val delayLock1 = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue("WakeLock deve estar ativo durante a espera de 1 s", delayLock1.isHeld)

        // 2) Novo record() substitui o agendamento e libera o WakeLock anterior.
        assertTrue(BlindWindowNotice(context, now = { windowFrom }).record(windowFrom, "wa:" + "e".repeat(64), "Eva"))
        val delayLock2 = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertNotSame(delayLock1, delayLock2)
        assertFalse("WakeLock anterior deve ser liberado ao reagendar", delayLock1.isHeld)
        assertTrue("novo WakeLock deve ficar ativo", delayLock2.isHeld)

        // 3) clear() cancela e libera o WakeLock da espera.
        BlindWindowNotice(context).clear()
        assertFalse("clear() deve liberar o WakeLock da espera", delayLock2.isHeld)

        // 4) Quando o atraso completa, o WakeLock da espera é liberado e o da entrega também é liberado ao terminar.
        assertTrue(BlindWindowNotice(context, now = { windowFrom }).record(windowFrom, "wa:" + "f".repeat(64), "Fabi"))
        val delayLock3 = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue(delayLock3.isHeld)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        val deliveryLock = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertNotSame(delayLock3, deliveryLock)
        assertFalse("WakeLock da espera liberado ao despachar", delayLock3.isHeld)
        assertFalse("WakeLock da entrega liberado após concluir", deliveryLock.isHeld)
        assertNotNull(blindNotice())
    }

    @Test(timeout = 30_000)
    fun `0582-B bug 5 - record saves pending entries before permission or blocked channel check so retryPending delivers after re-enable`() {
        val windowFrom = 1_800_000_000_000L
        val prefs = context.getSharedPreferences(BlindWindowNotice.PREFS_FILE, Context.MODE_PRIVATE)

        // 1) Sem permissão POST_NOTIFICATIONS: devolve false, mas preserva entrada + post_pending + pending_recorded_at.
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(BlindWindowNotice(context, now = { windowFrom }).record(windowFrom, "wa:" + "1".repeat(64), "Ana"))
        assertTrue(prefs.getBoolean("post_pending", false))
        assertEquals(windowFrom, prefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))
        assertNull(blindNotice())

        // 2) Religou permissão, mas canal está bloqueado: acumula novo cliente e ainda mantém pendente.
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.deleteNotificationChannel(BlindWindowNotice.CHANNEL_ID)
        manager.createNotificationChannel(
            android.app.NotificationChannel(BlindWindowNotice.CHANNEL_ID, "bloqueado", NotificationManager.IMPORTANCE_NONE),
        )
        assertFalse(BlindWindowNotice(context, now = { windowFrom + 1_000L }).record(windowFrom, "wa:" + "2".repeat(64), "Bia"))
        assertTrue(prefs.getBoolean("post_pending", false))
        assertEquals(windowFrom + 1_000L, prefs.getLong(BlindWindowNotice.KEY_PENDING_RECORDED_AT, 0L))
        assertNull(blindNotice())

        // 3) Canal liberado (altera a importância sem deletar, pois o Android restaura o bloqueio ao recriar canal deletado):
        requireNotNull(manager.getNotificationChannel(BlindWindowNotice.CHANNEL_ID)).importance =
            NotificationManager.IMPORTANCE_HIGH
        assertFalse(RobotAlerts.isChannelBlocked(context, BlindWindowNotice.CHANNEL_ID))
        assertTrue(BlindWindowNotice(context, now = { windowFrom + 2_000L }).retryPending())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BlindWindowNotice.POST_DELAY_MS))
        val delivered = requireNotNull(blindNotice())
        assertEquals("2 clientes ficaram sem resposta", delivered.title())
        assertFalse(prefs.getBoolean("post_pending", true))
        assertFalse(prefs.contains(BlindWindowNotice.KEY_PENDING_RECORDED_AT))
    }

    private fun Notification.title(): String = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
}
