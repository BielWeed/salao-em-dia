package com.barberflow.app

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.BadParcelableException
import android.provider.Settings
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.ReturnToRobotReceiver
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.RobotWatchdogReceiver
import com.barberflow.app.messaging.robotLicenseProvider
import com.barberflow.app.update.ManifestReading
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateBackgroundCheck
import com.barberflow.app.update.UpdateCheckReceiver
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateNotification
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IntentAndGoAsync0590Test {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val alarmManager: AlarmManager get() = app.getSystemService(AlarmManager::class.java)
    private val notifications: NotificationManager get() = app.getSystemService(NotificationManager::class.java)
    private val updateStore: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(app)
    private val listener: String
        get() = "${app.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService"

    private val originalRebinder = AppStartup.listenerRebinder
    private val originalLicense = robotLicenseProvider
    private val originalKeepAliveEnabled = KeepAlive.enabled
    private val originalKeepAliveStarter = KeepAlive.starter
    private val originalWatchdogBackground = RobotWatchdog.background
    private val originalWatchdogClock = RobotWatchdog.clock
    private val originalWatchdogElapsedClock = RobotWatchdog.elapsedClock
    private val originalLicenseRoundRunner = RobotWatchdog.licenseRoundRunner

    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L
    private var rebinds = 0

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms
    private fun updateNotification(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    private fun grantListener(granted: Boolean) =
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", if (granted) listener else "")

    private fun sampleUpdate(versionCode: Int = BuildConfig.VERSION_CODE + 1): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.90",
        downloadUrl = "https://updates.example.test/salao-$versionCode.apk",
        sha256 = "b".repeat(64),
        expiresAt = nowMs + 30L * 86_400_000L,
    )

    @Before
    fun setUp() {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        ReturnToRobotReceiver.resetForTest()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().clear().commit()
        notifications.cancelAll()
        KeepAlive.resetPendingForTest()
        RobotAlerts.resetBootAlertClearedForTest()
        RobotWatchdogReceiver.resetTickInFlightForTest()

        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { BuildConfig.VERSION_CODE }

        rebinds = 0
        AppStartup.listenerRebinder = { rebinds++ }
        robotLicenseProvider = { true }
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> }
        RobotWatchdog.background = { it.run() }
        RobotWatchdog.clock = { nowMs }
        RobotWatchdog.elapsedClock = originalWatchdogElapsedClock
        RobotWatchdog.licenseRoundRunner = { null }
        MessagingSettings(app).apply {
            setListenerConnected(false)
            operationalEnabled = true
            paused = false
        }
        grantListener(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        ShadowLog.clear()
    }

    @After
    fun tearDown() {
        RobotWatchdog.cancel(app)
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
        ReturnToRobotReceiver.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().clear().commit()
        notifications.cancelAll()
        grantListener(false)
        ShadowLog.clear()
        AppDatabase.resetForTest()
    }

    // ---------- MainActivity: Intent externa malformada ----------

    @Test
    fun `MainActivity safe extra helpers swallow RuntimeException with static log and rethrow Error`() {
        val badIntent = ThrowingIntent(app, MainActivity::class.java)

        ShadowLog.clear()
        assertFalse(MainActivity.wantsOpenUpdates(badIntent))
        assertFalse(MainActivity.wantsOpenActivation(badIntent))
        assertFalse(MainActivity.wantsOpenRoboGuia(badIntent))
        assertFalse(MainActivity.wantsOpenBateria(badIntent))
        assertNull(MainActivity.requestedTab(badIntent))
        assertTrue(MainActivity.safeGetBooleanExtra(badIntent, MainActivity.EXTRA_OPEN_UPDATES, true))
        assertNull(MainActivity.safeGetStringExtra(badIntent, MainActivity.EXTRA_NOTIFICATION_TOKEN))
        MainActivity.safeRemoveExtra(badIntent, MainActivity.EXTRA_OPEN_UPDATES)

        val warnings = ShadowLog.getLogsForTag("MainActivity")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue("esperava Log.w para leitura/remoção com BadParcelableException", warnings.isNotEmpty())
        assertTrue(
            "log estático não pode vazar detalhes da exceção nem nomes de extras",
            warnings.none { it.contains("secret-evil-parcelable") || it.contains("EXTRA_") },
        )

        val oomIntent = ThrowingIntent(
            app,
            MainActivity::class.java,
            booleanBehavior = { throw OutOfMemoryError("fatal-oom") },
            stringBehavior = { throw AssertionError("fatal-assert") },
            removeBehavior = { throw AssertionError("fatal-remove") },
        )
        assertTrue(
            runCatching { MainActivity.safeGetBooleanExtra(oomIntent, MainActivity.EXTRA_OPEN_UPDATES, false) }
                .exceptionOrNull() is OutOfMemoryError,
        )
        assertTrue(
            runCatching { MainActivity.safeGetStringExtra(oomIntent, MainActivity.EXTRA_NOTIFICATION_TOKEN) }
                .exceptionOrNull() is AssertionError,
        )
        assertTrue(
            runCatching { MainActivity.safeRemoveExtra(oomIntent, MainActivity.EXTRA_OPEN_UPDATES) }
                .exceptionOrNull() is AssertionError,
        )
    }

    @Test
    fun `MainActivity handles BadParcelableException on onCreate and onNewIntent without crashing or corrupting state`() {
        val badCreateIntent = ThrowingIntent(app, MainActivity::class.java)
        val badNewIntent = ThrowingIntent(app, MainActivity::class.java)

        Robolectric.buildActivity(MainActivity::class.java, badCreateIntent).setup().use { controller ->
            val activity = controller.get()
            assertFalse("cold start com Parcelable inválido não pode encerrar o app", activity.isFinishing)

            // onNewIntent malicioso também não pode crashear.
            controller.newIntent(badNewIntent)
            assertFalse("onNewIntent com Parcelable inválido não pode encerrar o app", activity.isFinishing)

            // Um Intent válido subsequente continua sendo lido e limpo normalmente.
            val validUpdates = MainActivity.openUpdatesIntent(app)
            controller.newIntent(validUpdates)
            assertFalse(MainActivity.wantsOpenUpdates(activity.intent))
            assertNull(activity.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
        }

        val warnings = ShadowLog.getLogsForTag("MainActivity")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue("esperava Log.w ao ignorar extras malformados", warnings.isNotEmpty())
        assertTrue(warnings.none { it.contains("secret-evil-parcelable") })
    }

    @Test
    fun `MainActivity tolerates BadParcelableException when reading token or clearing extras after valid flag`() {
        val removeCalls = mutableListOf<String?>()
        val mixedIntent = ThrowingIntent(
            app,
            MainActivity::class.java,
            booleanBehavior = { key -> key == MainActivity.EXTRA_OPEN_UPDATES },
            stringBehavior = { key ->
                if (key == MainActivity.EXTRA_OPEN_TAB) null
                else throw BadParcelableException("secret-evil-token")
            },
            removeBehavior = { key ->
                removeCalls += key
                throw BadParcelableException("secret-evil-remove")
            },
        )

        Robolectric.buildActivity(MainActivity::class.java, mixedIntent).setup().use { controller ->
            val activity = controller.get()
            assertFalse(activity.isFinishing)
            assertEquals("deve tentar limpar todas as 6 chaves mesmo se removeExtra falhar", 6, removeCalls.size)

            val validActivation = MainActivity.openActivationIntent(app, source = "trial")
            controller.newIntent(validActivation)
            assertFalse(MainActivity.wantsOpenActivation(activity.intent))
            assertNull(activity.intent.getStringExtra(MainActivity.EXTRA_NOTIFICATION_TOKEN))
        }

        val warnings = ShadowLog.getLogsForTag("MainActivity")
            .filter { it.type == Log.WARN }
            .mapNotNull { it.msg }
        assertTrue(warnings.none { it.contains("secret-evil-token") || it.contains("secret-evil-remove") })
    }

    // ---------- RobotWatchdog: goAsync() atrasado na fila single-thread ----------

    @Test
    fun `RobotWatchdog skips network when goAsyncStartedElapsed shows 7s spent in queue while keeping alarm and local checks`() {
        val fetches = AtomicInteger(0)
        val licenseRounds = AtomicInteger(0)
        var elapsedNow = 17_000L
        RobotWatchdog.elapsedClock = { elapsedNow }
        RobotWatchdog.licenseRoundRunner = {
            licenseRounds.incrementAndGet()
            null
        }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            fetches.incrementAndGet()
            ManifestReading(sampleUpdate(), nowMs)
        }

        // 7_000ms aguardados na fila (restam 500ms para o teto de 7_500ms).
        RobotWatchdog.run(app, goAsyncStartedElapsed = 10_000L)

        assertEquals("com 7s na fila deve pular UpdateBackgroundCheck", 0, fetches.get())
        assertEquals("com 500ms exatos ainda pode rodar checagem local de licença", 1, licenseRounds.get())
        assertEquals("deve manter o próximo alarme armado", 1, alarms().size)
        assertEquals("deve manter checagem local sem rede (rebind)", 1, rebinds)
        assertEquals(0, updateStore.readLastNotifiedVersionCode())

        // 7_200ms na fila (restam 300ms < 500ms): pula também a rodada local opcional da licença/banco.
        rebinds = 0
        elapsedNow = 27_200L
        RobotWatchdog.run(app, goAsyncStartedElapsed = 20_000L)

        assertEquals(0, fetches.get())
        assertEquals("com menos de 500ms deve pular licenseRound opcional", 1, licenseRounds.get())
        assertEquals(1, alarms().size)
        assertEquals("checagem local obrigatória de religar continua funcionando", 1, rebinds)
    }

    @Test(timeout = 30_000)
    fun `RobotWatchdog caps UpdateBackgroundCheck timeout using elapsed time since goAsyncStartedElapsed`() {
        val elapsedNow = 14_000L // 4_000ms já gastos na fila -> restam 3_500ms
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        RobotWatchdog.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.fetchTimeoutMs = UpdateBackgroundCheck.HARD_TIMEOUT_MS
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            try {
                release.await(10, TimeUnit.SECONDS)
            } finally {
                exited.countDown()
            }
            ManifestReading(null, nowMs)
        }
        try {
            val startNanos = System.nanoTime()
            RobotWatchdog.run(app, goAsyncStartedElapsed = 10_000L)
            val wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

            assertEquals("timeout", updateStore.readLastBackgroundDiagnostic())
            assertTrue("runIfDue deveria encerrar em ~3500ms, não em ${wallMs}ms", wallMs in 2_900L..5_500L)
            assertEquals(1, alarms().size)
        } finally {
            release.countDown()
            assertTrue(exited.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `RobotWatchdogReceiver captures goAsyncStartedElapsed before queueing ACTION_TICK and ACTION_TIME_CHANGED`() {
        val queued = mutableListOf<Runnable>()
        val fetches = AtomicInteger(0)
        var elapsedNow = 10_000L
        RobotWatchdog.background = { task -> queued += task }
        RobotWatchdog.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            fetches.incrementAndGet()
            ManifestReading(sampleUpdate(), nowMs)
        }

        // 1) ACTION_TICK enfileirado em t=10s, executado só em t=17s (7s de espera na fila).
        RobotWatchdogReceiver().onReceive(app, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals(1, queued.size)
        elapsedNow = 17_000L
        queued.removeAt(0).run()

        assertEquals("rede deve ser pulada quando o tick esperou 7s na fila", 0, fetches.get())
        assertEquals(1, alarms().size)
        assertEquals(1, rebinds)

        // tickInFlight foi liberado: novo ACTION_TICK entra na fila.
        RobotWatchdogReceiver().onReceive(app, Intent(RobotWatchdog.ACTION_TICK))
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals("sem atraso na fila, o próximo tick consulta a rede", 1, fetches.get())

        // 2) ACTION_TIME_CHANGED também propaga goAsyncStartedElapsed quando dispara run().
        updateStore.writeLastBackgroundCheckMs(0L)
        updateStore.writeLastBackgroundSuccessMs(0L)
        RobotWatchState(app).keepAliveStoppedForLicense = true
        elapsedNow = 30_000L
        RobotWatchdogReceiver().onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        assertEquals(1, queued.size)
        elapsedNow = 37_000L
        queued.removeAt(0).run()

        assertEquals("ACTION_TIME_CHANGED atrasado 7s também pula a rede", 1, fetches.get())
        assertEquals(1, alarms().size)
    }

    // ---------- UpdateBackgroundCheck: orçamento antes de publicar / notificar ----------

    @Test
    fun `UpdateBackgroundCheck defers publish and notify without losing update state when fetch leaves under 250ms`() {
        val candidate = sampleUpdate()
        var elapsedNow = 1_000L
        UpdateBackgroundCheck.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            elapsedNow += 5_800L // restam 200ms de HARD_TIMEOUT_MS (6_000ms)
            ManifestReading(candidate, 5_000L)
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(0, updateStore.readLastNotifiedVersionCode())
        assertEquals(0L, updateStore.readLastBackgroundCheckMs())
        assertEquals(0L, updateStore.readLastBackgroundSuccessMs())
        assertEquals(0L, updateStore.readLastBackgroundFailureMs())
        assertNull(updateStore.readCachedUpdate())
        assertEquals(0L, updateStore.readMaxManifestIssuedAt())
        assertNull(updateNotification())

        // Próximo tick com orçamento normal publica, notifica e marca sucesso.
        elapsedNow = 10_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(candidate, 5_000L) }
        assertTrue(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(candidate.versionCode, updateStore.readLastNotifiedVersionCode())
        assertEquals(nowMs, updateStore.readLastBackgroundSuccessMs())
        assertEquals(candidate.versionCode, updateStore.readCachedVersionCode())
        assertNotNull(updateNotification())
    }

    @Test
    fun `UpdateBackgroundCheck skips notify and commitSuccess when budget expires after publishBackgroundUpdate`() {
        val candidate = sampleUpdate()
        var elapsedReads = 0
        UpdateBackgroundCheck.elapsedClock = {
            elapsedReads += 1
            // 1=runStartedElapsed, 2=remainingAfterFetchMs, 3=remainingBeforePublishMs, 4=remainingBeforeNotifyMs
            if (elapsedReads >= 4) 6_800L else 1_000L
        }
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(candidate, 6_000L) }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(candidate.versionCode, updateStore.readCachedVersionCode())
        assertEquals("não pode marcar notificado se notifyIfNew não rodou", 0, updateStore.readLastNotifiedVersionCode())
        assertEquals("não pode queimar janela de 1h sem concluir notificação", 0L, updateStore.readLastBackgroundCheckMs())
        assertEquals(0L, updateStore.readLastBackgroundSuccessMs())
        assertNull(updateNotification())

        // Rodada seguinte conclui notificação e commitSuccess sem esconder a atualização.
        UpdateBackgroundCheck.elapsedClock = { 20_000L }
        assertTrue(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(candidate.versionCode, updateStore.readLastNotifiedVersionCode())
        assertEquals(nowMs, updateStore.readLastBackgroundSuccessMs())
        assertNotNull(updateNotification())
    }

    @Test
    fun `UpdateBackgroundCheck defers withdrawal cleanup when fetch leaves under 250ms`() {
        val existing = sampleUpdate()
        updateStore.writeCachedUpdate(existing, manifestIssuedAt = 4_000L)
        assertTrue(UpdateNotification(app).notifyIfNew(existing, BuildConfig.VERSION_CODE, manifestIssuedAt = 4_000L))
        var elapsedNow = 1_000L
        UpdateBackgroundCheck.elapsedClock = { elapsedNow }
        UpdateBackgroundCheck.manifestReader = { _, _, _ ->
            elapsedNow += 5_850L // restam 150ms < MIN_PUBLISH_BUDGET_MS (250ms)
            ManifestReading(null, 5_000L)
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(existing.versionCode, updateStore.readCachedVersionCode())
        assertEquals(4_000L, updateStore.readMaxManifestIssuedAt())
        assertEquals(0L, updateStore.readLastBackgroundCheckMs())
        assertEquals(0L, updateStore.readLastBackgroundSuccessMs())
        assertNotNull("não deve limpar aviso quando orçamento acabou antes de confirmar retirada", updateNotification())
    }

    // ---------- Receivers: Intent nula ----------

    @Test
    fun `receivers ignore null intent without throwing or dispatching work`() {
        RobotWatchdog.background = { throw AssertionError("RobotWatchdogReceiver não deve despachar com intent nula") }
        ReturnToRobotReceiver.background = { throw AssertionError("ReturnToRobotReceiver não deve despachar com intent nula") }
        UpdateBackgroundCheck.alarmBackground = { throw AssertionError("UpdateCheckReceiver não deve despachar com intent nula") }

        RobotWatchdogReceiver().onReceive(app, null)
        ReturnToRobotReceiver().onReceive(app, null)
        UpdateCheckReceiver().onReceive(app, null)

        assertTrue(alarms().isEmpty())
        assertEquals(0, rebinds)
    }

    private class ThrowingIntent(
        context: Context,
        cls: Class<*>,
        private val booleanBehavior: (String?) -> Boolean = { throw BadParcelableException("secret-evil-parcelable") },
        private val stringBehavior: (String?) -> String? = { throw BadParcelableException("secret-evil-parcelable") },
        private val removeBehavior: (String?) -> Unit = { throw BadParcelableException("secret-evil-parcelable") },
    ) : Intent(context, cls) {
        override fun getBooleanExtra(name: String?, defaultValue: Boolean): Boolean = booleanBehavior(name)
        override fun getStringExtra(name: String?): String? = stringBehavior(name)
        override fun removeExtra(name: String?) = removeBehavior(name)
    }
}
