package com.barberflow.app.update

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateInstallerVerifier05100Test {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val keys = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keys.public.encoded),
        )
        resetEnvironment()
    }

    @After
    fun tearDown() {
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        drainStartedActivities()
    }

    private fun resetEnvironment() {
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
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

    private fun sampleUpdate(
        versionCode: Int = 6,
        sha256: String = "a".repeat(64),
        downloadUrl: String = "https://updates.example.test/v$versionCode.apk",
    ): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = downloadUrl,
        sha256 = sha256,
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

    private fun signedEnvelope(payload: JSONObject): String {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(bytes)
            sign()
        }
        return JSONObject()
            .put("payload", Base64.getEncoder().encodeToString(bytes))
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .toString()
    }

    private fun manifestPayload(issuedAt: Long, expiresAt: Long = 2_000L): JSONObject =
        JSONObject()
            .put("packageName", "com.barberflow.app")
            .put("versionCode", 6)
            .put("versionName", "0.5.6")
            .put("issuedAt", issuedAt)
            .put("expiresAt", expiresAt)
            .put("downloadUrl", "https://updates.example.test/v6.apk")
            .put("sha256", "a".repeat(64))

    @Test(timeout = 30_000)
    fun `startActivity pausing panel before epoch check waits settle delay and cancels on failure aborted`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val v6 = sampleUpdate(versionCode = 6)
            val pausingContext = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun startActivity(intent: Intent) {
                    UpdateRuntime.onPauseInUpdatePanel()
                }
            }

            // (a) Confirma flags emitidas pelo receiver quando startActivity pausa o painel antes do check de epoch.
            val captured = mutableListOf<InstallCallbackEvent>()
            UpdateInstaller.setEventListener { captured.add(it) }
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateInstallReceiver().onReceive(
                pausingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 100)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.100"))
                },
            )
            val pendingEvent = captured.single() as InstallCallbackEvent.PendingUserAction
            assertFalse(pendingEvent.launchedFromReceiver)
            assertTrue(pendingEvent.attemptedReceiverLaunch)

            // (b) Fluxo real: aguarda confirmResumeReopenDelayMs e STATUS_FAILURE_ABORTED cancela a reabertura.
            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 600L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 101)
            UpdateInstallReceiver().onReceive(
                pausingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 101)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.101"))
                },
            )
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(UpdateRuntime.hasPendingConfirmationForTest())

            val epochAbort = UpdateRuntime.markPanelResumed()
            val abortJob = uiScope.launch {
                UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochAbort)
            }
            Thread.sleep(30L)
            assertFalse("deve aguardar confirmResumeReopenDelayMs", abortJob.isCompleted)
            assertNull("nao pode reabrir antes do settle delay", shadowOf(app).nextStartedActivity)

            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 101)
                },
            )
            awaitJobsWithMainDrain(abortJob)
            assertNull("STATUS_FAILURE_ABORTED deve cancelar reabertura", shadowOf(app).nextStartedActivity)
            assertEquals(
                UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, v6),
                UpdateRuntime.state.value,
            )
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())

            // (c) Sem cancelamento: aguarda o atraso e reabre uma unica vez.
            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 150L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 102)
            UpdateInstallReceiver().onReceive(
                pausingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 102)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.102"))
                },
            )
            assertNull(shadowOf(app).nextStartedActivity)

            val startedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochReopen = UpdateRuntime.markPanelResumed()
            val reopenJob = uiScope.launch {
                UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochReopen)
            }
            awaitJobsWithMainDrain(reopenJob)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - startedMs
            assertTrue("deve aguardar janela de estabilizacao (elapsed=${elapsedMs}ms)", elapsedMs >= 100L)
            val reopened = shadowOf(app).nextStartedActivity
            assertNotNull(reopened)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL.102", reopened.action)
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `attemptedReceiverLaunch keeps settle delay even if pause races after foreground epoch check`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val v6 = sampleUpdate(versionCode = 6)
            UpdateRuntime.confirmResumeReopenDelayMs = 600L
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 103)
            UpdateRuntime.onPauseInUpdatePanel()
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(
                    sessionId = 103,
                    confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL.103"),
                    launchedFromReceiver = true,
                    attemptedReceiverLaunch = true,
                ),
            )
            val epoch = UpdateRuntime.markPanelResumed()
            val job = uiScope.launch {
                UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch)
            }
            Thread.sleep(30L)
            assertFalse("pausa concorrente apos tentativa do receiver deve aguardar settle delay", job.isCompleted)
            assertNull(shadowOf(app).nextStartedActivity)

            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(103, UpdateFailureReason.INSTALL_CANCELLED),
            )
            awaitJobsWithMainDrain(job)
            assertNull(shadowOf(app).nextStartedActivity)
            assertEquals(
                UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, v6),
                UpdateRuntime.state.value,
            )
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver launch skipped in background or on SecurityException keeps zero settle delay`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val v6 = sampleUpdate(versionCode = 6)

            // (a) launchEpoch == null (painel em segundo plano).
            val bgEvents = mutableListOf<InstallCallbackEvent>()
            UpdateInstaller.setEventListener { bgEvents.add(it) }
            UpdateRuntime.onPauseInUpdatePanel()
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 201)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.201"))
                },
            )
            val bgEvent = bgEvents.single() as InstallCallbackEvent.PendingUserAction
            assertFalse(bgEvent.launchedFromReceiver)
            assertFalse(bgEvent.attemptedReceiverLaunch)

            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 5_000L
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 201)
            UpdateRuntime.onPauseInUpdatePanel()
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 201)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.201"))
                },
            )
            val t0 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochBg = UpdateRuntime.markPanelResumed()
            val jobBg = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochBg) }
            awaitJobsWithMainDrain(jobBg)
            val elapsedBg = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - t0
            assertTrue("background sem startActivity nao pode atrasar (${elapsedBg}ms)", elapsedBg < 1_000L)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL.201", shadowOf(app).nextStartedActivity?.action)

            // (b) SecurityException em startActivity.
            val throwingContext = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun startActivity(intent: Intent) {
                    throw SecurityException("BAL blocked")
                }
            }
            resetEnvironment()
            val secEvents = mutableListOf<InstallCallbackEvent>()
            UpdateInstaller.setEventListener { secEvents.add(it) }
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateInstallReceiver().onReceive(
                throwingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 202)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.202"))
                },
            )
            val secEvent = secEvents.single() as InstallCallbackEvent.PendingUserAction
            assertFalse(secEvent.launchedFromReceiver)
            assertFalse(secEvent.attemptedReceiverLaunch)

            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 5_000L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 202)
            UpdateInstallReceiver().onReceive(
                throwingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 202)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.202"))
                },
            )
            val t1 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochSec = UpdateRuntime.markPanelResumed()
            val jobSec = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochSec) }
            awaitJobsWithMainDrain(jobSec)
            val elapsedSec = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - t1
            assertTrue("SecurityException nao pode atrasar (${elapsedSec}ms)", elapsedSec < 1_000L)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL.202", shadowOf(app).nextStartedActivity?.action)

            // (c) Compatibilidade do default de attemptedReceiverLaunch com launchedFromReceiver.
            assertFalse(
                InstallCallbackEvent.PendingUserAction(1, Intent("a"), launchedFromReceiver = false)
                    .attemptedReceiverLaunch,
            )
            assertTrue(
                InstallCallbackEvent.PendingUserAction(2, Intent("b"), launchedFromReceiver = true)
                    .attemptedReceiverLaunch,
            )
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `verifier rejects signed manifest with issuedAt zero and accepts issuedAt one`() {
        val verifier = UpdateVerifier(testConfig)
        val zeroEnvelope = signedEnvelope(manifestPayload(issuedAt = 0L, expiresAt = 2_000L))
        try {
            verifier.verifyReading(zeroEnvelope, "com.barberflow.app", 1, 1_000L)
            fail("Esperava rejeicao de seguranca para issuedAt == 0L")
        } catch (error: IllegalArgumentException) {
            assertFalse("Nao deve ser UpdateManifestValidityException", error is UpdateManifestValidityException)
            assertEquals("Update manifest rejected", error.message)
        }

        val oneEnvelope = signedEnvelope(manifestPayload(issuedAt = 1L, expiresAt = 2_000L))
        val reading = verifier.verifyReading(oneEnvelope, "com.barberflow.app", 1, 1_000L)
        assertEquals(1L, reading.issuedAt)
        assertEquals(6, reading.update?.versionCode)
    }

    @Test(timeout = 30_000)
    fun `downloader sends identity accept encoding across redirects and fails with storage error for invalid updatesDir`() {
        val payload = "salao-apk-identity-encoding-test".toByteArray(Charsets.UTF_8)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload).toLowerHex()
        val initialUrl = "https://updates.example.test/v6-redirect.apk"
        val finalUrl = "https://cdn.example.test/v6-final.apk"
        val update = sampleUpdate(versionCode = 6, sha256 = sha256, downloadUrl = initialUrl)

        // (a) Diretorio novo criado + Accept-Encoding: identity em requisicao inicial e redirect.
        val newUpdatesDir = File(tempFolder.root, "new-updates-dir")
        assertFalse(newUpdatesDir.exists())
        val connections = mutableListOf<FakeHttpsConnection>()
        val downloader = UpdateDownloader(
            updatesDir = newUpdatesDir,
            open = { url ->
                val conn = if (url.toString() == initialUrl) {
                    FakeHttpsConnection(
                        url = url,
                        code = 302,
                        headers = mapOf("Location" to finalUrl),
                    )
                } else {
                    FakeHttpsConnection(
                        url = url,
                        code = 200,
                        streamFactory = { ByteArrayInputStream(payload) },
                        declaredLength = payload.size.toLong(),
                    )
                }
                connections.add(conn)
                conn
            },
        )
        val downloaded = downloader.download(update)
        assertTrue(newUpdatesDir.isDirectory)
        assertArrayEquals(payload, downloaded.readBytes())
        assertEquals(2, connections.size)
        for (conn in connections) {
            assertEquals("identity", conn.recordedRequestHeaders["Accept-Encoding"])
            assertEquals("application/octet-stream", conn.recordedRequestHeaders["Accept"])
            assertEquals(UpdateDownloader.USER_AGENT, conn.recordedRequestHeaders["User-Agent"])
        }

        // (b) updatesDir apontando para arquivo regular falha com STORAGE_ERROR antes de abrir conexao.
        val regularFile = File(tempFolder.root, "updates-is-a-file").apply { writeText("occupied", Charsets.UTF_8) }
        var opened = false
        val fileDownloader = UpdateDownloader(
            updatesDir = regularFile,
            open = { url ->
                opened = true
                FakeHttpsConnection(url = url, code = 200)
            },
        )
        try {
            fileDownloader.download(sampleUpdate(versionCode = 7, sha256 = sha256))
            fail("Esperava STORAGE_ERROR quando updatesDir e arquivo regular")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.STORAGE_ERROR, error.failure)
        }
        assertFalse("nao deve abrir conexao quando updatesDir e invalido", opened)
        assertEquals("occupied", regularFile.readText(Charsets.UTF_8))

        // (c) updatesDir inexistente cujo pai e arquivo regular tambem falha com STORAGE_ERROR.
        val nestedUnderFile = File(regularFile, "child")
        val nestedDownloader = UpdateDownloader(
            updatesDir = nestedUnderFile,
            open = { url ->
                opened = true
                FakeHttpsConnection(url = url, code = 200)
            },
        )
        try {
            nestedDownloader.download(sampleUpdate(versionCode = 8, sha256 = sha256))
            fail("Esperava STORAGE_ERROR quando mkdirs falha")
        } catch (error: UpdateDownloadException) {
            assertEquals(UpdateDownloadFailure.STORAGE_ERROR, error.failure)
        }
        assertFalse("nao deve abrir conexao quando mkdirs falha", opened)
    }

    private class FakeHttpsConnection(
        url: URL,
        private val code: Int,
        private val streamFactory: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) },
        private val declaredLength: Long = -1L,
        private val headers: Map<String, String> = emptyMap(),
    ) : HttpsURLConnection(url) {
        val recordedRequestHeaders = LinkedHashMap<String, String>()

        override fun setRequestProperty(key: String, value: String) {
            recordedRequestHeaders[key] = value
            super.setRequestProperty(key, value)
        }

        override fun getResponseCode(): Int = code
        override fun getContentLengthLong(): Long = declaredLength
        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        override fun getInputStream(): InputStream = streamFactory()
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getCipherSuite(): String = "TEST_ONLY"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
