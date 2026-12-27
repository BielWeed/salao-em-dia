package com.barberflow.app

import android.Manifest
import android.app.Application
import android.app.BackgroundServiceStartNotAllowedException
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.ServiceInfo
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.KeepAlive
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RoboLigadoService
import com.barberflow.app.messaging.RobotWatchState
import com.barberflow.app.messaging.RobotWatchdog
import com.barberflow.app.messaging.WhatsAppNotificationService
import com.barberflow.app.messaging.robotLicenseProvider
import com.barberflow.app.update.InstallCallbackEvent
import com.barberflow.app.update.SharedPrefsUpdateCheckStore
import com.barberflow.app.update.UpdateCleanup
import com.barberflow.app.update.UpdateConfiguration
import com.barberflow.app.update.UpdateFailureReason
import com.barberflow.app.update.UpdateInstallReceiver
import com.barberflow.app.update.UpdateInstaller
import com.barberflow.app.update.UpdateRuntime
import com.barberflow.app.update.VerifiedUpdate
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateInstallerFgsGuard05100Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalLicense = robotLicenseProvider
    private val originalForeground = RoboLigadoService.foregroundStarter
    private val originalBackground = RoboLigadoService.background
    private val originalListenerBackground = WhatsAppNotificationService.background
    private val originalStopper = RoboLigadoService.stopper
    private val originalClock = KeepAlive.clock

    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        val keys = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keys.public.encoded),
        )
        resetUpdateState()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        MessagingSettings(app).apply {
            operationalEnabled = true
            paused = false
        }
        KeepAlive.enabled = { true }
        robotLicenseProvider = { true }
        RoboLigadoService.background = { it.run() }
        WhatsAppNotificationService.background = { it.run() }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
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
        RobotWatchdog.cancel(app)
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        app.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        drainStartedActivities()
    }

    private fun resetUpdateState() {
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        drainStartedActivities()
    }

    private fun drainStartedActivities() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) {
            // descarta intents anteriores para isolar cada caso
        }
    }

    private fun sampleUpdate(versionCode: Int = 6): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = "a".repeat(64),
        expiresAt = nowMs + 86_400_000L,
    )

    private fun awaitJobsWithMainDrain(vararg jobs: Job, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (jobs.any { !it.isCompleted } && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("corrotinas devem concluir dentro de ${timeoutMs}ms", jobs.all { it.isCompleted })
    }

    @Test(timeout = 30_000)
    fun `receiver IllegalStateException keeps worker alive and emits PendingUserAction`() {
        val throwingContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startActivity(intent: Intent) {
                throw IllegalStateException("binder failure")
            }
        }
        val events = CopyOnWriteArrayList<InstallCallbackEvent>()
        val firstLatch = CountDownLatch(1)
        val secondLatch = CountDownLatch(1)
        UpdateInstaller.setEventListener { event ->
            events.add(event)
            if (event.sessionId == 301) firstLatch.countDown()
            if (event.sessionId == 302) secondLatch.countDown()
        }
        UpdateRuntime.onResumeInUpdatePanel(app)

        UpdateInstallReceiver().onReceive(
            throwingContext,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 301)
                putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.301"))
            },
        )
        assertTrue("worker nao pode morrer com IllegalStateException", firstLatch.await(5, TimeUnit.SECONDS))

        // Confirma que o receiverWorker real segue vivo para processar eventos seguintes.
        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 302)
            },
        )
        assertTrue("receiverWorker deve continuar ativo apos RuntimeException", secondLatch.await(5, TimeUnit.SECONDS))

        val pending = events[0] as InstallCallbackEvent.PendingUserAction
        assertEquals(301, pending.sessionId)
        assertFalse(pending.launchedFromReceiver)
        assertFalse(pending.attemptedReceiverLaunch)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL.301", pending.confirmIntent?.action)
        assertEquals(InstallCallbackEvent.Succeeded(302), events[1])

        // Fluxo real no UpdateRuntime: guarda para ON_RESUME sem atraso de settle e abre ao voltar.
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            resetUpdateState()
            UpdateInstaller.receiverBackground = { it() }
            UpdateRuntime.confirmResumeReopenDelayMs = 5_000L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(sampleUpdate(), sessionId = 303)
            UpdateInstallReceiver().onReceive(
                throwingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 303)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.303"))
                },
            )
            assertTrue(UpdateRuntime.hasPendingConfirmationForTest())
            val epoch = UpdateRuntime.markPanelResumed()
            val job = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch) }
            awaitJobsWithMainDrain(job)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL.303", shadowOf(app).nextStartedActivity?.action)
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver ActivityNotFoundException still abandons session and fails`() {
        UpdateInstaller.receiverBackground = { it() }
        val packageInstaller = app.packageManager.packageInstaller
        val sessionId = packageInstaller.createSession(
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
        )
        assertNotNull(packageInstaller.getSessionInfo(sessionId))
        val throwingContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException("no installer UI")
            }
        }
        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }
        UpdateRuntime.onResumeInUpdatePanel(app)

        try {
            UpdateInstallReceiver().onReceive(
                throwingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.$sessionId"))
                },
            )

            assertNull("ActivityNotFoundException deve abandonar a sessao", packageInstaller.getSessionInfo(sessionId))
            assertEquals(
                listOf(InstallCallbackEvent.Failed(sessionId, UpdateFailureReason.INSTALL_FAILED)),
                events,
            )
        } finally {
            UpdateInstaller.abandonSession(app, sessionId)
        }
    }

    @Test(timeout = 30_000)
    fun `roboLigado enterForeground skips manifest retry on start not allowed`() {
        val state = RobotWatchState(app)
        val cases = listOf(
            ForegroundServiceStartNotAllowedException("app em segundo plano") to true,
            BackgroundServiceStartNotAllowedException("segundo plano") to true,
            SecurityException("sem permissao") to false,
        )
        for ((failure, expectedCanRetry) in cases) {
            state.clearKeepAliveFailure()
            state.keepAliveStartRefused = false
            state.keepAlivePermanentFailure = false
            val seenTypes = mutableListOf<Int>()
            RoboLigadoService.foregroundStarter = { _, _, _, type ->
                seenTypes.add(type)
                throw failure
            }
            val service = Robolectric.buildService(RoboLigadoService::class.java).create().get()
            val result = service.onStartCommand(Intent(), 0, 1)

            assertEquals(Service.START_NOT_STICKY, result)
            assertEquals(listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE), seenTypes)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(expectedCanRetry, state.keepAliveStartRefused)
            assertEquals(!expectedCanRetry, state.keepAlivePermanentFailure)
            assertNotNull(state.keepAliveFailure)
        }
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `roboLigado enterForeground keeps manifest fallback on IllegalArgumentException`() {
        val seenTypes = mutableListOf<Int>()
        RoboLigadoService.foregroundStarter = { svc, id, notification, type ->
            seenTypes.add(type)
            if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) {
                throw IllegalArgumentException("tipo nao suportado no Android 13")
            }
            ServiceCompat.startForeground(svc, id, notification, type)
        }
        val service = Robolectric.buildService(RoboLigadoService::class.java).create().get()
        val result = service.onStartCommand(Intent(), 0, 1)

        assertEquals(Service.START_STICKY, result)
        assertEquals(
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST,
            ),
            seenTypes,
        )
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(RoboLigadoService.isRunning)

        // Quando o fallback MANIFEST tambem falha com IllegalArgumentException, continua tentando 2 vezes e canRetry = false.
        RoboLigadoService.setRunningForTest(false)
        val state = RobotWatchState(app)
        state.clearKeepAliveFailure()
        state.keepAliveStartRefused = true
        val failingTypes = mutableListOf<Int>()
        RoboLigadoService.foregroundStarter = { _, _, _, type ->
            failingTypes.add(type)
            throw IllegalArgumentException("tipo invalido")
        }
        val failedService = Robolectric.buildService(RoboLigadoService::class.java).create().get()
        val failedResult = failedService.onStartCommand(Intent(), 0, 2)

        assertEquals(Service.START_NOT_STICKY, failedResult)
        assertEquals(
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST,
            ),
            failingTypes,
        )
        assertFalse(state.keepAliveStartRefused)
    }
}
