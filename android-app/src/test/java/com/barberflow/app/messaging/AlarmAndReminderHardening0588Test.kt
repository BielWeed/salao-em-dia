package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import com.barberflow.app.AppStartup
import com.barberflow.app.BuildConfig
import com.barberflow.app.activation.ActivationPlan
import com.barberflow.app.activation.ActivationProblem
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationView
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.update.ManifestReading
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateCheckReceiver
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import java.io.ByteArrayInputStream
import java.net.URL
import java.security.KeyPairGenerator
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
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
 * Testes de endurecimento dos lotes 0.5.88-L e 0.5.88-Z:
 * - #1: orçamento `maxTimeoutMs` em `UpdateBackgroundCheck.runIfDue` e repasse limitado por `RobotWatchdog.run`;
 * - #2: cancelamento de `TrialReminder`/`PaidReminder` em `stopRobotExtras` e `RobotWatchdog.run` (isolando `RuntimeException`);
 * - #5 (parte 1): `UpdateCheckReceiver.onReceive` finaliza `PendingResult` se `alarmBackground` lançar;
 * - #6: `lateMs` monotônico (`elapsedClock`) no `RobotDiary`, proteção pós-reboot e limpeza de `nextTickElapsed`;
 * - #7: `BatteryReminder.reset` limpa notificação e `last_reminded_at` sem alterar `BatteryReminder.cancel`;
 * - Play: `RobotWatchdog.onBootOrUpdate` limpa atualizador herdado quando `!selfUpdateEnabled()` sem abortar em falha.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlarmAndReminderHardening0588Test {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val updateStore: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(context)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")
    private val listener =
        "${RuntimeEnvironment.getApplication().packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalWatchdogElapsedClock = RobotWatchdog.elapsedClock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner

    private lateinit var testConfig: UpdateConfiguration
    private val updateClock = 1_800_000_000_000L

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun notification(id: Int): Notification? = shadowOf(notifications).getNotification(id)
    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    private fun trialEndsAt() = Instant.parse("2026-12-27T02:59:59Z")
    private fun trialNow() = Instant.parse("2026-12-26T15:00:00Z")
    private fun paidEndsAt() = Instant.parse("2026-04-19T02:59:59Z")
    private fun paidNow() = Instant.parse("2026-04-14T15:00:00Z")

    private fun activeTrialView(licenseId: UUID = UUID.fromString("11111111-1111-4111-8111-111111111111")) =
        ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.TRIAL,
            trialExpiresAt = trialEndsAt(),
            trialLicenseId = licenseId,
        )

    private fun activePaidView(licenseId: UUID = UUID.fromString("33333333-3333-4333-8333-333333333333")) =
        ActivationView(
            initialized = true,
            deviceCode = "ABCD-EFGH",
            activated = true,
            problem = null,
            plan = ActivationPlan.PAID,
            expiresAt = paidEndsAt(),
            licenseId = licenseId,
        )

    private fun postTrialReminder() {
        assertTrue(TrialReminder(context, zone = { saoPaulo }).notifyIfDue(activeTrialView(), trialNow()))
        assertNotNull(notification(TrialReminder.NOTIFICATION_ID))
    }

    private fun postPaidReminder() {
        assertTrue(PaidReminder(context, zone = { saoPaulo }).notifyIfDue(activePaidView(), paidNow()))
        assertNotNull(notification(PaidReminder.NOTIFICATION_ID))
    }

    private fun newPendingResult(): BroadcastReceiver.PendingResult =
        BroadcastReceiver.PendingResult::class.java.getConstructor(
            Int::class.javaPrimitiveType,
            String::class.java,
            Bundle::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            IBinder::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).newInstance(0, null, null, 0, false, false, null, 0, 0)

    private fun attachPendingResult(receiver: BroadcastReceiver, pending: BroadcastReceiver.PendingResult) {
        val method = BroadcastReceiver::class.java.getDeclaredMethod(
            "setPendingResult",
            BroadcastReceiver.PendingResult::class.java,
        )
        method.isAccessible = true
        method.invoke(receiver, pending)
    }

    private fun isPendingFinished(pending: BroadcastReceiver.PendingResult): Boolean {
        val shadow = shadowOf(pending)
        val future = shadow.javaClass.getMethod("getFuture").invoke(shadow) as Future<*>
        return future.isDone
    }

    private class FakeConnection(
        private val code: Int,
        private val body: String,
    ) : HttpsURLConnection(URL("https://updates.example.test/manifest.json")) {
        override fun getResponseCode() = code
        override fun getContentLengthLong() = body.length.toLong()
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getCipherSuite() = "TEST_ONLY"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    @Before
    fun setUp() {
        listOf(
            "messaging_safety",
            "robot_watch",
            "robot_diary",
            BatteryReminder.PREFS_FILE,
            TrialReminder.PREFS_FILE,
            PaidReminder.PREFS_FILE,
            SharedPrefsUpdateCheckStore.PREFS_NAME,
        ).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        notifications.cancelAll()
        shadowOf(alarmManager).scheduledAlarms.clear()

        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        UpdateBackgroundCheck.cancelAlarm(context)
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { null }
        UpdateRuntime.clockMillis = { updateClock }
        UpdateRuntime.installedVersionCodeProvider = { BuildConfig.VERSION_CODE }

        KeepAlive.resetPendingForTest()
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        robotLicenseProvider = { true }
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.clock = System::currentTimeMillis
        RobotWatchdog.elapsedClock = originalWatchdogElapsedClock
        RobotWatchdog.licenseRoundRunner = { null }
        RobotAlerts.resetBootAlertClearedForTest()
        AppStartup.listenerRebinder = { }
        MessagingSettings(context).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
        }
        grantListener(true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun tearDown() {
        AppStartup.listenerRebinder = originalRebinder
        robotLicenseProvider = originalLicense
        KeepAlive.enabled = originalKeepAliveEnabled
        KeepAlive.starter = originalKeepAliveStarter
        KeepAlive.resetPendingForTest()
        RobotWatchdog.background = originalWatchdogBackground
        RobotWatchdog.clock = originalWatchdogClock
        RobotWatchdog.elapsedClock = originalWatchdogElapsedClock
        RobotWatchdog.licenseRoundRunner = originalLicenseRoundRunner
        RobotWatchdogReceiver.resetTickInFlightForTest()
        RobotWatchdog.cancel(context)
        ActivationRuntime.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.cancelAlarm(context)
        UpdateBackgroundCheck.resetForTest()
        MessagingSettings(context).setListenerConnected(false)
        grantListener(false)
        AppDatabase.resetForTest()
    }

    // ---------- Achado #1: maxTimeoutMs em UpdateBackgroundCheck e RobotWatchdog ----------

    @Test(timeout = 15_000)
    fun `runIfDue respects maxTimeoutMs shorter than HARD_TIMEOUT_MS and fails fast with timeout`() {
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        UpdateRuntime.configProvider = { testConfig }
        UpdateBackgroundCheck.fetchTimeoutMs = UpdateBackgroundCheck.HARD_TIMEOUT_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            try {
                release.await(5, TimeUnit.SECONDS)
            } finally {
                exited.countDown()
            }
            ManifestReading(null, updateClock)
        }
        try {
            val startNanos = System.nanoTime()
            val result = UpdateBackgroundCheck.runIfDue(context, maxTimeoutMs = 150L)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertFalse(result)
            assertTrue("runIfDue deve respeitar maxTimeoutMs=150ms (levou ${elapsedMs}ms)", elapsedMs < 1_500L)
            assertEquals("timeout", updateStore.readLastBackgroundDiagnostic())
        } finally {
            release.countDown()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `runIfDue returns false immediately without fetching when maxTimeoutMs is zero or negative`() {
        val fetches = AtomicInteger(0)
        UpdateRuntime.configProvider = { testConfig }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            fetches.incrementAndGet()
            ManifestReading(null, updateClock)
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(context, maxTimeoutMs = 0L))
        assertFalse(UpdateBackgroundCheck.runIfDue(context, maxTimeoutMs = -50L))
        assertEquals("orçamento zerado/negativo não pode abrir consulta", 0, fetches.get())
        assertTrue(updateStore.readLastBackgroundDiagnostic().isNullOrEmpty())
    }

    @Test(timeout = 15_000)
    fun `runIfDue still enforces fetchTimeoutMs when smaller than maxTimeoutMs`() {
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        UpdateRuntime.configProvider = { testConfig }
        UpdateBackgroundCheck.fetchTimeoutMs = 120L
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            try {
                release.await(5, TimeUnit.SECONDS)
            } finally {
                exited.countDown()
            }
            ManifestReading(null, updateClock)
        }
        try {
            val startNanos = System.nanoTime()
            val result = UpdateBackgroundCheck.runIfDue(context, maxTimeoutMs = 5_000L)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertFalse(result)
            assertTrue("fetchTimeoutMs=120ms deve continuar limitando (levou ${elapsedMs}ms)", elapsedMs < 1_500L)
            assertEquals("timeout", updateStore.readLastBackgroundDiagnostic())
        } finally {
            release.countDown()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 15_000)
    fun `runIfDue caps UpdateClient connect and read timeouts to maxTimeoutMs`() {
        val opened = AtomicReference<FakeConnection?>()
        UpdateRuntime.configProvider = { testConfig }
        UpdateBackgroundCheck.manifestReader = null
        UpdateBackgroundCheck.manifestFetcher = null
        UpdateBackgroundCheck.fetchTimeoutMs = UpdateBackgroundCheck.HARD_TIMEOUT_MS
        UpdateBackgroundCheck.connectionOpener = {
            FakeConnection(503, "").also { conn -> opened.set(conn) }
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(context, maxTimeoutMs = 1_500L))
        val connection = requireNotNull(opened.get())
        assertEquals(1_500, connection.connectTimeout)
        assertEquals(1_500, connection.readTimeout)
        assertEquals("network", updateStore.readLastBackgroundDiagnostic())
    }

    @Test(timeout = 30_000)
    fun `watchdog run passes remainingBudgetMs capped to HARD_TIMEOUT_MS into UpdateBackgroundCheck`() {
        var elapsedNow = 10_000L
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        UpdateRuntime.configProvider = { testConfig }
        RobotWatchdog.elapsedClock = { elapsedNow }
        RobotWatchdog.licenseRoundRunner = {
            elapsedNow += 4_499L // sobram 3_001ms dentro do orçamento de 7_500ms
            null
        }
        UpdateBackgroundCheck.fetchTimeoutMs = UpdateBackgroundCheck.HARD_TIMEOUT_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            try {
                release.await(10, TimeUnit.SECONDS)
            } finally {
                exited.countDown()
            }
            ManifestReading(null, updateClock)
        }
        try {
            val startNanos = System.nanoTime()
            RobotWatchdog.run(context)
            val wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertEquals("timeout", updateStore.readLastBackgroundDiagnostic())
            assertTrue("runIfDue deveria encerrar em ~3001ms, não em ${wallMs}ms", wallMs in 2_500L..5_500L)
            assertEquals("vigia continua armado após timeout da atualização", 1, alarms().size)
        } finally {
            release.countDown()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
        }
    }

    // ---------- Achado #5 (parte 1): PendingResult em UpdateCheckReceiver ----------

    @Test
    fun `UpdateCheckReceiver finishes pendingResult when alarmBackground throws synchronously`() {
        val receiver = UpdateCheckReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        UpdateBackgroundCheck.alarmBackground = { throw RejectedExecutionException("executor saturado") }

        val failure = runCatching {
            receiver.onReceive(context, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        }.exceptionOrNull()

        assertTrue(failure is RejectedExecutionException)
        assertTrue("pending.finish() precisa rodar quando o dispatch falha", isPendingFinished(pending))
    }

    @Test
    fun `UpdateCheckReceiver finishes pendingResult once when alarmBackground runs task then throws`() {
        val receiver = UpdateCheckReceiver()
        val pending = newPendingResult()
        attachPendingResult(receiver, pending)
        UpdateRuntime.configProvider = { null }
        UpdateBackgroundCheck.alarmBackground = { task ->
            task.run()
            throw IllegalStateException("erro apos executar")
        }

        val failure = runCatching {
            receiver.onReceive(context, Intent(UpdateBackgroundCheck.ACTION_CHECK))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("erro apos executar", failure?.message)
        assertTrue("pending.finish() deve ter concluído exatamente uma vez", isPendingFinished(pending))
    }

    // ---------- Achado #2 e #7: stopRobotExtras, BatteryReminder.reset e lembretes no vigia ----------

    @Test
    fun `stopRobotExtras cancels TrialReminder PaidReminder and resets BatteryReminder clearing last_reminded_at`() {
        val clock = 1_700_000_000_000L
        postTrialReminder()
        postPaidReminder()
        BatteryReminder(context, now = { clock }).check(false)
        assertNotNull(notification(BatteryReminder.NOTIFICATION_ID))
        val batteryPrefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)
        assertTrue(batteryPrefs.contains("last_reminded_at"))

        stopRobotExtras(context)

        assertNull("TrialReminder deve sair em stopRobotExtras", notification(TrialReminder.NOTIFICATION_ID))
        assertNull("PaidReminder deve sair em stopRobotExtras", notification(PaidReminder.NOTIFICATION_ID))
        assertNull("BatteryReminder deve sair em stopRobotExtras", notification(BatteryReminder.NOTIFICATION_ID))
        assertFalse("reset deve apagar last_reminded_at", batteryPrefs.contains("last_reminded_at"))
        assertNotNull(
            "notified_license_id do teste não deve ser apagado ao limpar dados do robô",
            context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE)
                .getString("notified_license_id", null),
        )
        assertNotNull(
            "notified_license_id do plano pago não deve ser apagado ao limpar dados do robô",
            context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE)
                .getString("notified_license_id", null),
        )

        BatteryReminder(context, now = { clock + 60_000L }).check(false)
        assertNotNull("após reset o lembrete de bateria volta sem esperar 24h", notification(BatteryReminder.NOTIFICATION_ID))
    }

    @Test
    fun `BatteryReminder cancel keeps last_reminded_at while reset clears notification and timestamp`() {
        val clock = 1_700_000_000_000L
        val batteryPrefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)
        BatteryReminder(context, now = { clock }).check(false)
        assertNotNull(notification(BatteryReminder.NOTIFICATION_ID))
        assertEquals(clock, batteryPrefs.getLong("last_reminded_at", -1L))

        BatteryReminder.cancel(context)
        assertNull(notification(BatteryReminder.NOTIFICATION_ID))
        assertEquals("cancel não deve apagar last_reminded_at", clock, batteryPrefs.getLong("last_reminded_at", -1L))
        BatteryReminder(context, now = { clock + 60_000L }).check(false)
        assertNull("cancel mantém a janela de 24h", notification(BatteryReminder.NOTIFICATION_ID))

        BatteryReminder.reset(context)
        assertFalse(batteryPrefs.contains("last_reminded_at"))
        BatteryReminder(context, now = { clock + 60_000L }).check(false)
        assertNotNull("reset permite lembrar novamente de imediato", notification(BatteryReminder.NOTIFICATION_ID))
    }

    @Test
    fun `watchdog run cancels TrialReminder and PaidReminder when license is lost both paused and active`() {
        // 1) Robô pausado sem licença: licenseRound não roda, mas os lembretes ainda devem sair.
        postTrialReminder()
        postPaidReminder()
        MessagingSettings(context).paused = true
        robotLicenseProvider = { false }

        RobotWatchdog.run(context)

        assertNull(notification(TrialReminder.NOTIFICATION_ID))
        assertNull(notification(PaidReminder.NOTIFICATION_ID))

        // 2) Robô ativo sem licença (mesmo com licenseRoundRunner devolvendo null): lembretes saem.
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        postTrialReminder()
        postPaidReminder()
        RobotWatchdog.licenseRoundRunner = { null }

        RobotWatchdog.run(context)

        assertNull(notification(TrialReminder.NOTIFICATION_ID))
        assertNull(notification(PaidReminder.NOTIFICATION_ID))
    }

    @Test
    fun `watchdog run cancels inactive or expired plan reminders while keeping the active plan reminder`() {
        // 1) Plano pago ativo: mantém 7110 e cancela 7109.
        postTrialReminder()
        postPaidReminder()
        RobotWatchdog.licenseRoundRunner = { activePaidView() }
        RobotWatchdog.run(context)
        assertNull(notification(TrialReminder.NOTIFICATION_ID))
        assertNotNull(notification(PaidReminder.NOTIFICATION_ID))

        // 2) Teste ativo: mantém 7109 e cancela 7110.
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        postTrialReminder()
        RobotWatchdog.licenseRoundRunner = { activeTrialView() }
        RobotWatchdog.run(context)
        assertNotNull(notification(TrialReminder.NOTIFICATION_ID))
        assertNull(notification(PaidReminder.NOTIFICATION_ID))

        // 3) Vitalício: cancela ambos.
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        postPaidReminder()
        RobotWatchdog.licenseRoundRunner = {
            ActivationView(true, "ABCD-EFGH", true, null, plan = ActivationPlan.LIFETIME)
        }
        RobotWatchdog.run(context)
        assertNull(notification(TrialReminder.NOTIFICATION_ID))
        assertNull(notification(PaidReminder.NOTIFICATION_ID))

        // 4) Teste vencido e plano vencido: cancelam ambos.
        for (expiredView in listOf(
            ActivationView(true, "ABCD-EFGH", false, ActivationProblem.TRIAL_EXPIRED),
            ActivationView(true, "ABCD-EFGH", false, ActivationProblem.PAID_EXPIRED),
        )) {
            context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            postTrialReminder()
            postPaidReminder()
            RobotWatchdog.licenseRoundRunner = { expiredView }
            RobotWatchdog.run(context)
            assertNull("deve cancelar 7109 em ${expiredView.problem}", notification(TrialReminder.NOTIFICATION_ID))
            assertNull("deve cancelar 7110 em ${expiredView.problem}", notification(PaidReminder.NOTIFICATION_ID))
        }
    }

    @Test
    fun `watchdog run keeps plan reminders on transient read failure and cancels on corrupted storage`() {
        val transientViews = listOf(
            ActivationView(initialized = false, deviceCode = null, activated = false, problem = null),
            ActivationView(true, null, false, ActivationProblem.NO_DEVICE_ID),
            ActivationView(true, "ABCD-EFGH", false, ActivationProblem.STORAGE, storageCorrupted = false),
        )
        for (view in transientViews) {
            context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
            postTrialReminder()
            postPaidReminder()
            RobotWatchdog.licenseRoundRunner = { view }

            RobotWatchdog.run(context)

            assertNotNull("erro transitório não deve apagar 7109 ($view)", notification(TrialReminder.NOTIFICATION_ID))
            assertNotNull("erro transitório não deve apagar 7110 ($view)", notification(PaidReminder.NOTIFICATION_ID))
        }

        RobotWatchdog.licenseRoundRunner = {
            ActivationView(true, "ABCD-EFGH", false, ActivationProblem.STORAGE, storageCorrupted = true)
        }
        RobotWatchdog.run(context)
        assertNull("corrupção permanente deve cancelar 7109", notification(TrialReminder.NOTIFICATION_ID))
        assertNull("corrupção permanente deve cancelar 7110", notification(PaidReminder.NOTIFICATION_ID))
    }

    // ---------- Achado #6: lateMs monotônico (elapsedClock) e limpeza de nextTickElapsed ----------

    @Test
    fun `watchdog does not record false VIGIA_ATRASOU when only wall clock jumps forward`() {
        var elapsedNow = 100_000L
        var wallNow = 1_800_000_000_000L
        RobotWatchdog.elapsedClock = { elapsedNow }
        RobotWatchdog.clock = { wallNow }

        RobotWatchdog.arm(context)
        assertEquals(elapsedNow + RobotWatchdog.INTERVAL_MS, RobotWatchState(context).nextTickElapsed)
        assertEquals(wallNow + RobotWatchdog.INTERVAL_MS, RobotWatchState(context).nextTickAt)

        wallNow += RobotWatchdog.INTERVAL_MS + 60 * 60_000L // relógio de parede +1h
        elapsedNow += RobotWatchdog.INTERVAL_MS + 10_000L // relógio monotônico só 10s atrasado
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))

        assertTrue(
            "salto de relógio de parede não pode gerar VIGIA_ATRASOU",
            RobotDiary(context).events().none { it.type == RobotDiary.VIGIA_ATRASOU },
        )
        assertEquals(
            10_000L,
            context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).getLong("tick_late_max_ms", -1L),
        )
    }

    @Test
    fun `watchdog records VIGIA_ATRASOU when elapsedClock is truly late even if wall clock does not advance`() {
        var elapsedNow = 100_000L
        val wallNow = 1_800_000_000_000L
        RobotWatchdog.elapsedClock = { elapsedNow }
        RobotWatchdog.clock = { wallNow }

        RobotWatchdog.arm(context)
        elapsedNow += RobotWatchdog.INTERVAL_MS + 6 * 60_000L
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))

        val lateEvent = RobotDiary(context).events().single { it.type == RobotDiary.VIGIA_ATRASOU }
        assertEquals(6 * 60_000L, lateEvent.value)
    }

    @Test
    fun `watchdog ignores reboot when elapsedNow is lower than expectedElapsed`() {
        var elapsedNow = 1_000_000L
        var wallNow = 1_800_000_000_000L
        RobotWatchdog.elapsedClock = { elapsedNow }
        RobotWatchdog.clock = { wallNow }

        RobotWatchdog.arm(context)
        elapsedNow = 5_000L // reinício do celular zerou elapsedRealtime
        wallNow += 2 * 60 * 60_000L
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))

        assertTrue(
            "pós-reboot não deve gerar VIGIA_ATRASOU",
            RobotDiary(context).events().none { it.type == RobotDiary.VIGIA_ATRASOU },
        )
        assertEquals(
            0L,
            context.getSharedPreferences("robot_diary", Context.MODE_PRIVATE).getLong("tick_late_max_ms", 0L),
        )
    }

    @Test
    fun `cancel receiver tick and onBootOrUpdate clear nextTickElapsed alongside nextTickAt`() {
        val state = RobotWatchState(context)

        RobotWatchdog.arm(context)
        assertTrue(state.nextTickAt > 0L)
        assertTrue(state.nextTickElapsed > 0L)
        RobotWatchdog.cancel(context)
        assertEquals(0L, state.nextTickAt)
        assertEquals(0L, state.nextTickElapsed)

        RobotWatchdog.arm(context)
        RobotWatchdog.background = { }
        RobotWatchdogReceiver().onReceive(context, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals(0L, state.nextTickAt)
        assertEquals(0L, state.nextTickElapsed)

        RobotWatchdog.background = { it.run() }
        RobotWatchdog.arm(context)
        assertTrue(state.nextTickElapsed > 0L)
        MessagingSettings(context).operationalEnabled = false
        RobotWatchdog.onBootOrUpdate(context)
        assertEquals(0L, state.nextTickAt)
        assertEquals(0L, state.nextTickElapsed)
    }

    // ---------- Lote 0.5.88-Z: limpeza Play no boot e isolamento em reconcilePlanReminders ----------

    @Test
    fun `onBootOrUpdate clears inherited updater in play mode and survives RuntimeException`() {
        val candidate1 = VerifiedUpdate(
            versionCode = BuildConfig.VERSION_CODE + 1,
            versionName = "0.6.${BuildConfig.VERSION_CODE + 1}",
            downloadUrl = "https://updates.example.test/releases/v1.apk",
            sha256 = "a".repeat(64),
            expiresAt = updateClock + 30L * 86_400_000L,
        )
        val candidate2 = candidate1.copy(
            versionCode = BuildConfig.VERSION_CODE + 2,
            versionName = "0.6.${BuildConfig.VERSION_CODE + 2}",
            downloadUrl = "https://updates.example.test/releases/v2.apk",
        )

        // 1) Com selfUpdateEnabled=true, onBootOrUpdate preserva o estado do atualizador próprio.
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateBackgroundCheck.armAlarm(context)
        updateStore.writePendingPermissionReturn(candidate1.versionCode, updateClock)
        assertTrue(UpdateNotification(context).notifyIfNew(candidate1, BuildConfig.VERSION_CODE, updateClock))
        assertEquals(1, alarms().size)
        assertNotNull(updateStore.readPendingPermissionReturn())
        assertNotNull(notification(UpdateNotification.NOTIFICATION_ID))
        assertFalse(updateStore.isNotificationCleared())

        MessagingSettings(context).operationalEnabled = false
        RobotWatchdog.onBootOrUpdate(context, packageReplaced = false)
        assertEquals("APK direto mantém alarme de atualização", 1, alarms().size)
        assertNotNull("APK direto mantém pendência de permissão", updateStore.readPendingPermissionReturn())
        assertNotNull("APK direto mantém aviso de atualização", notification(UpdateNotification.NOTIFICATION_ID))
        assertFalse(updateStore.isNotificationCleared())

        // 2) Em Play (selfUpdateEnabled=false) com packageReplaced=true e robô desligado, limpa tudo e marca cleared=true.
        UpdateRuntime.selfUpdateEnabled = { false }
        RobotWatchdog.onBootOrUpdate(context, packageReplaced = true)
        assertTrue("alarme herdado cancelado em Play no packageReplaced", alarms().isEmpty())
        assertNull("pendência herdada limpa em Play no packageReplaced", updateStore.readPendingPermissionReturn())
        assertNull("aviso herdado removido em Play no packageReplaced", notification(UpdateNotification.NOTIFICATION_ID))
        assertTrue(
            "marca de aviso limpo deve permanecer true após forgetPendingAfterPackageReplaced",
            updateStore.isNotificationCleared(),
        )

        // 3) Em Play no boot normal (packageReplaced=false) com robô ligado, limpa o atualizador herdado e arma o vigia.
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateBackgroundCheck.armAlarm(context)
        updateStore.writePendingPermissionReturn(candidate2.versionCode, updateClock)
        assertTrue(UpdateNotification(context).notifyIfNew(candidate2, BuildConfig.VERSION_CODE, updateClock))
        assertEquals(1, alarms().size)
        assertNotNull(updateStore.readPendingPermissionReturn())
        assertNotNull(notification(UpdateNotification.NOTIFICATION_ID))

        MessagingSettings(context).apply { operationalEnabled = true; paused = false }
        UpdateRuntime.selfUpdateEnabled = { false }
        RobotWatchdog.onBootOrUpdate(context, packageReplaced = false)
        assertTrue(
            "alarme herdado deve sair mesmo com robô ligado",
            alarms().none { shadowOf(it.operation).savedIntent.component?.className == UpdateCheckReceiver::class.java.name },
        )
        assertTrue(
            "alarme do vigia deve continuar armado",
            alarms().any { shadowOf(it.operation).savedIntent.component?.className == RobotWatchdogReceiver::class.java.name },
        )
        assertNull("pendência herdada limpa no boot", updateStore.readPendingPermissionReturn())
        assertNull("aviso herdado removido no boot", notification(UpdateNotification.NOTIFICATION_ID))
        assertTrue(updateStore.isNotificationCleared())

        // 4) Se clearInheritedUpdaterIfDisabled lançar RuntimeException (2ª chamada a selfUpdateEnabled), boot continua.
        RobotWatchdog.cancel(context)
        shadowOf(alarmManager).scheduledAlarms.clear()
        KeepAlive.resetPendingForTest()
        val startCalls = AtomicInteger(0)
        KeepAlive.starter = { _, _ -> startCalls.incrementAndGet() }
        val selfUpdateCalls = AtomicInteger(0)
        UpdateRuntime.selfUpdateEnabled = {
            if (selfUpdateCalls.incrementAndGet() == 1) false else throw RuntimeException("falha simulada na limpeza")
        }
        RobotWatchdog.onBootOrUpdate(context, packageReplaced = false)
        assertEquals("deve entrar em clearInheritedUpdaterIfDisabled", 2, selfUpdateCalls.get())
        assertEquals("vigia continua armado após RuntimeException na limpeza", 1, alarms().size)
        assertEquals("KeepAlive continua iniciando após RuntimeException na limpeza", 1, startCalls.get())
    }

    @Test
    fun `reconcilePlanReminders isolates RuntimeException when canceling TrialReminder or PaidReminder`() {
        val lifetimeView = ActivationView(true, "ABCD-EFGH", true, null, plan = ActivationPlan.LIFETIME)
        RobotWatchdog.licenseRoundRunner = { lifetimeView }

        fun contextFailingPrefs(failingPrefs: String, attempts: AtomicInteger): Context =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                    if (name == failingPrefs) {
                        attempts.incrementAndGet()
                        throw RuntimeException("falha simulada ao abrir preferencias")
                    }
                    return super.getSharedPreferences(name, mode)
                }
            }

        // 1) Falha em TrialReminder não impede cancelar PaidReminder nem aborta RobotWatchdog.run.
        postTrialReminder()
        postPaidReminder()
        val trialAttempts = AtomicInteger(0)
        RobotWatchdog.run(contextFailingPrefs(TrialReminder.PREFS_FILE, trialAttempts), countsAsRound = false)
        assertEquals("TrialReminder deve ter sido tentado", 1, trialAttempts.get())
        assertNotNull("TrialReminder lançou antes de cancelar 7109", notification(TrialReminder.NOTIFICATION_ID))
        assertNull("PaidReminder deve ser cancelado mesmo se TrialReminder falhar", notification(PaidReminder.NOTIFICATION_ID))

        // 2) Simétrico: falha em PaidReminder não impede cancelar TrialReminder nem aborta RobotWatchdog.run.
        context.getSharedPreferences(TrialReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(PaidReminder.PREFS_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        postTrialReminder()
        postPaidReminder()
        val paidAttempts = AtomicInteger(0)
        RobotWatchdog.run(contextFailingPrefs(PaidReminder.PREFS_FILE, paidAttempts), countsAsRound = false)
        assertEquals("PaidReminder deve ter sido tentado", 1, paidAttempts.get())
        assertNull("TrialReminder deve ser cancelado mesmo se PaidReminder falhar", notification(TrialReminder.NOTIFICATION_ID))
        assertNotNull("PaidReminder lançou antes de cancelar 7110", notification(PaidReminder.NOTIFICATION_ID))
    }
}
