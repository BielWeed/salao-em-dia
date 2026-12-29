package com.barberflow.app.update

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateSessionSafety0592Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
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
    }

    private fun apkBytes(tag: Int): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, tag.toByte())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun sampleUpdate(
        versionCode: Int,
        sha256: String,
        expiresAt: Long = nowMs + 86_400_000L,
    ): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = sha256,
        expiresAt = expiresAt,
    )

    private fun writeCachedApk(versionCode: Int): Pair<File, VerifiedUpdate> {
        val bytes = apkBytes(versionCode)
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val file = File(dir, "$versionCode.apk").apply { writeBytes(bytes) }
        return file to sampleUpdate(versionCode = versionCode, sha256 = sha256Hex(bytes))
    }

    private fun awaitJobsWithMainDrain(vararg jobs: Job, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (jobs.any { !it.isCompleted } && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("corrotinas devem concluir dentro de ${timeoutMs}ms", jobs.all { it.isCompleted })
    }

    @Test(timeout = 30_000)
    fun `installWithCommitGate abandons staged session before commit when gate returns false and commits when true`() {
        val apkFile = File(app.cacheDir, "gate-update.apk").apply { writeBytes(apkBytes(6)) }
        val packageInstaller = app.packageManager.packageInstaller
        var committedId = -1
        try {
            var rejectedId = -1
            val rejectedResult = UpdateInstaller.installWithCommitGate(
                context = app,
                apkFile = apkFile,
                expectedVersionCode = 6,
            ) { sessionId ->
                rejectedId = sessionId
                false
            }
            assertEquals(-1, rejectedResult)
            assertTrue("sessão deve ter sido criada antes do portão", rejectedId >= 0)
            assertNull("sessão rejeitada deve ser abandonada", packageInstaller.getSessionInfo(rejectedId))
            assertTrue("nenhuma sessão pendente deve sobrar", packageInstaller.mySessions.isEmpty())

            committedId = UpdateInstaller.installWithCommitGate(
                context = app,
                apkFile = apkFile,
                expectedVersionCode = 6,
            ) { true }
            assertTrue(committedId >= 0)
            assertNotNull("controle: sessão aprovada deve existir", packageInstaller.getSessionInfo(committedId))
        } finally {
            if (committedId >= 0) UpdateInstaller.abandonSession(app, committedId)
            apkFile.delete()
        }
    }

    @Test(timeout = 30_000)
    fun `offer withdrawn replaced expired or installed during apkInstaller rejects commit and cleans state`() {
        val store = SharedPrefsUpdateCheckStore(app)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())

        // (a) Retirada durante apkInstaller antes de onCreated: não registra sessão e vira UpToDate.
        val (apk6a, v6a) = writeCachedApk(6)
        store.writeCachedUpdate(v6a, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
            onCreated(61)
            61
        }
        UpdateRuntime.setAvailableUpdateForTest(v6a)
        UpdateRuntime.startUpdate(app, v6a)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(61), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse(apk6a.exists())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)

        // (b) Substituída por v7 durante apkInstaller antes de onCreated: abandona v6 e mostra Available(v7).
        resetEnvironment()
        abandoned.clear()
        val (apk6b, v6b) = writeCachedApk(6)
        val (apk7b, v7b) = writeCachedApk(7)
        store.writeCachedUpdate(v6b, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7b, manifestIssuedAt = 3_000L))
            onCreated(62)
            62
        }
        UpdateRuntime.setAvailableUpdateForTest(v6b)
        UpdateRuntime.startUpdate(app, v6b)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(62), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse(apk6b.exists())
        assertTrue(apk7b.exists())
        assertEquals(UpdateCheckState.Available(v7b), UpdateRuntime.state.value)
        assertEquals(v7b, UpdateRuntime.availableBannerUpdate.value)

        // (c) Expirada durante apkInstaller antes de onCreated: abandona sessão e vira Failed(EXPIRED).
        resetEnvironment()
        abandoned.clear()
        val (apk6c, v6c) = writeCachedApk(6)
        store.writeCachedUpdate(v6c, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            UpdateRuntime.clockMillis = { v6c.expiresAt }
            onCreated(63)
            63
        }
        UpdateRuntime.setAvailableUpdateForTest(v6c)
        UpdateRuntime.startUpdate(app, v6c)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(63), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse(apk6c.exists())
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)

        // (d) Retirada entre onCreated e o retorno de apkInstaller: abandona sessão recém-criada.
        resetEnvironment()
        abandoned.clear()
        val (apk6d, v6d) = writeCachedApk(6)
        store.writeCachedUpdate(v6d, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(64)
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
            64
        }
        UpdateRuntime.setAvailableUpdateForTest(v6d)
        UpdateRuntime.startUpdate(app, v6d)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(64), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse(apk6d.exists())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)

        // (e) Já instalada durante apkInstaller antes de onCreated: abandona e vira UpToDate.
        resetEnvironment()
        abandoned.clear()
        val (apk6e, v6e) = writeCachedApk(6)
        store.writeCachedUpdate(v6e, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            UpdateRuntime.installedVersionCodeProvider = { 6 }
            onCreated(65)
            65
        }
        UpdateRuntime.setAvailableUpdateForTest(v6e)
        UpdateRuntime.startUpdate(app, v6e)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(65), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse(apk6e.exists())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test(timeout = 30_000)
    fun `pending user action while still Verifying aborts when newer offer superseded withdrawn offer`() {
        val store = SharedPrefsUpdateCheckStore(app)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(66)
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
            // Ainda em Verifying(v6): K4e não pode manter v6 viva quando v7 já substituiu v6.
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(66, Intent("test.confirm.66"), launchedFromReceiver = false),
            )
            66
        }

        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()

        assertEquals(listOf(66), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse("6.apk retirado deve sair", apk6.exists())
        assertTrue("7.apk deve permanecer", apk7.exists())
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
    }

    @Test(timeout = 30_000)
    fun `rotation race when stale onResumeInUpdatePanelFromUi waits to restore does not lose confirmation`() {
        val (_, v6) = writeCachedApk(6)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 71)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(71, Intent("test.confirm.71"), launchedFromReceiver = false),
        )
        assertTrue(UpdateRuntime.hasPendingConfirmationForTest())

        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        try {
            val epoch1 = UpdateRuntime.markPanelResumed()
            val job1 = uiScope.launch {
                runCatching { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch1) }
                    .onFailure { if (it !is kotlinx.coroutines.CancellationException) errors += it }
            }
            val consumeDeadline = System.currentTimeMillis() + 5_000L
            while (UpdateRuntime.hasPendingConfirmationForTest() && System.currentTimeMillis() < consumeDeadline) {
                Thread.sleep(5)
            }
            assertFalse("job1 deve ter consumido confirmIntent antes de Main", UpdateRuntime.hasPendingConfirmationForTest())

            UpdateRuntime.onPauseInUpdatePanel()
            val epoch2 = UpdateRuntime.markPanelResumed()
            val job2 = uiScope.launch {
                runCatching { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch2) }
                    .onFailure { if (it !is kotlinx.coroutines.CancellationException) errors += it }
            }
            Thread.sleep(50)
            assertFalse("job2 deve aguardar handoff de job1 antes de concluir", job2.isCompleted)

            awaitJobsWithMainDrain(job1, job2)
            assertTrue("erros inesperados: $errors", errors.isEmpty())
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull("job2 deve abrir a confirmação restaurada por job1", launched)
            assertEquals("test.confirm.71", launched.action)
            assertNull("confirmação deve abrir apenas uma vez", shadowOf(app).nextStartedActivity)
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
        } finally {
            uiScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `rotation race when onResumeInUpdatePanelFromUi is cancelled lets next resume wait and open confirmation`() {
        val (_, v6) = writeCachedApk(6)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 72)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(72, Intent("test.confirm.72"), launchedFromReceiver = false),
        )

        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val epoch1 = UpdateRuntime.markPanelResumed()
            val job1 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch1) }
            val consumeDeadline = System.currentTimeMillis() + 5_000L
            while (UpdateRuntime.hasPendingConfirmationForTest() && System.currentTimeMillis() < consumeDeadline) {
                Thread.sleep(5)
            }
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())

            UpdateRuntime.onPauseInUpdatePanel()
            val epoch2 = UpdateRuntime.markPanelResumed()
            val job2 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch2) }
            Thread.sleep(50)
            assertFalse("novo resume deve aguardar restauração do anterior cancelado", job2.isCompleted)

            job1.cancel()
            awaitJobsWithMainDrain(job1, job2)
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull("diálogo não pode se perder no cancelamento durante rotação", launched)
            assertEquals("test.confirm.72", launched.action)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
        } finally {
            uiScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `rotation race when onSecondaryActionFromUi is cancelled lets next resume wait and open confirmation`() {
        val (_, v6) = writeCachedApk(6)
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 73)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(73, Intent("test.confirm.73"), launchedFromReceiver = true),
        )
        assertTrue(UpdateRuntime.hasPendingConfirmationForTest())

        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val tapJob = uiScope.launch { UpdateRuntime.onSecondaryActionFromUi(app) }
            val consumeDeadline = System.currentTimeMillis() + 5_000L
            while (UpdateRuntime.hasPendingConfirmationForTest() && System.currentTimeMillis() < consumeDeadline) {
                Thread.sleep(5)
            }
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())

            UpdateRuntime.onPauseInUpdatePanel()
            val epoch2 = UpdateRuntime.markPanelResumed()
            val resumeJob = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch2) }
            Thread.sleep(50)
            assertFalse("ON_RESUME deve aguardar restauração do toque cancelado", resumeJob.isCompleted)

            tapJob.cancel()
            awaitJobsWithMainDrain(tapJob, resumeJob)
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull("ON_RESUME deve abrir confirmação restaurada por onSecondaryActionFromUi", launched)
            assertEquals("test.confirm.73", launched.action)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
        } finally {
            uiScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver abandons staged session on null confirmIntent or ActivityNotFoundException while keeping SecurityException`() {
        val (_, v6) = writeCachedApk(6)
        // Arquivo separado de updatesDir porque enterInstallFailed(INSTALL_FAILED) apaga updatesDir/6.apk.
        val sessionApk = File(app.cacheDir, "receiver-session.apk").apply { writeBytes(apkBytes(6)) }
        val packageInstaller = app.packageManager.packageInstaller
        var session3 = -1
        try {
            // (a) confirmIntent == null
            val session1 = UpdateInstaller.install(app, sessionApk, expectedVersionCode = 6)
            assertNotNull(packageInstaller.getSessionInfo(session1))
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = session1)
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, session1)
                },
            )
            assertNull("sessão sem confirmIntent deve ser abandonada", packageInstaller.getSessionInfo(session1))
            assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v6), UpdateRuntime.state.value)

            // (b) ActivityNotFoundException
            val session2 = UpdateInstaller.install(app, sessionApk, expectedVersionCode = 6)
            assertNotNull(packageInstaller.getSessionInfo(session2))
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = session2)
            val noInstallerContext = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun startActivity(intent: Intent) {
                    throw ActivityNotFoundException("no installer")
                }
            }
            UpdateInstallReceiver().onReceive(
                noInstallerContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, session2)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL"))
                },
            )
            assertNull("sessão com ActivityNotFoundException deve ser abandonada", packageInstaller.getSessionInfo(session2))
            assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v6), UpdateRuntime.state.value)

            // (c) SecurityException mantém sessão viva para reabrir no ON_RESUME.
            session3 = UpdateInstaller.install(app, sessionApk, expectedVersionCode = 6)
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = session3)
            val blockingContext = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun startActivity(intent: Intent) {
                    throw SecurityException("blocked")
                }
            }
            UpdateInstallReceiver().onReceive(
                blockingContext,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, session3)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL"))
                },
            )
            assertNotNull("SecurityException não pode abandonar a sessão", packageInstaller.getSessionInfo(session3))
            assertTrue(UpdateRuntime.hasPendingConfirmationForTest())

            // (d) Evento direto Failed(INSTALL_FAILED) aciona sessionAbandoner fora de scopeLock.
            val abandoned = mutableListOf<Int>()
            val lockFreeInAbandoner = AtomicBoolean(false)
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandoned += id
                val probeError = AtomicReference<Throwable?>(null)
                val probe = Thread {
                    try {
                        UpdateRuntime.withScopeLockForTest { lockFreeInAbandoner.set(true) }
                    } catch (error: Throwable) {
                        probeError.set(error)
                    }
                }.apply { isDaemon = true }
                probe.start()
                probe.join(5_000L)
                assertFalse("probe não pode ficar travado em scopeLock", probe.isAlive)
                assertNull(probeError.get())
            }
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 75)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(75, UpdateFailureReason.INSTALL_FAILED),
            )
            assertEquals(listOf(75), abandoned)
            assertTrue("sessionAbandoner deve rodar fora de scopeLock", lockFreeInAbandoner.get())
        } finally {
            if (session3 >= 0) UpdateInstaller.abandonSession(app, session3)
            sessionApk.delete()
        }
    }

    @Test(timeout = 30_000)
    fun `stale cancelled download job after resetForTest does not clear downloadActive of newer job`() {
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        val (apk8, v8) = writeCachedApk(8)
        apk6.delete()
        apk7.delete()
        apk8.delete()

        val job1Entered = CountDownLatch(1)
        val releaseJob1 = CountDownLatch(1)
        val job2Entered = CountDownLatch(1)
        val releaseJob2 = CountDownLatch(1)
        val downloadCalls = AtomicInteger(0)
        val job2Error = AtomicReference<Throwable?>(null)

        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated -> onCreated(80); 80 }
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            downloadCalls.incrementAndGet()
            job1Entered.countDown()
            releaseJob1.await(5, TimeUnit.SECONDS)
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk").apply { writeBytes(apkBytes(target.versionCode)) }
        }

        try {
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.startUpdate(app, v6)
            assertTrue(job1Entered.await(5, TimeUnit.SECONDS))
            val activeJobField = UpdateRuntime::class.java.getDeclaredField("activeJob").apply { isAccessible = true }
            val job1 = checkNotNull(activeJobField.get(UpdateRuntime) as Job?) { "job1 ativo não encontrado" }

            // resetForTest cancela job1 sem aguardar idle e prepara uma nova execução (job2).
            UpdateRuntime.resetForTest()
            UpdateRuntime.selfUpdateEnabled = { true }
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.canInstallChecker = { true }
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.apkInstaller = { _, _, _, _, onCreated -> onCreated(81); 81 }
            UpdateRuntime.apkDownloader = { dir, target, _, _ ->
                downloadCalls.incrementAndGet()
                job2Entered.countDown()
                if (!releaseJob2.await(5, TimeUnit.SECONDS)) {
                    job2Error.set(AssertionError("releaseJob2 não liberado"))
                }
                dir.mkdirs()
                File(dir, "${target.versionCode}.apk").apply { writeBytes(apkBytes(target.versionCode)) }
            }

            UpdateRuntime.setAvailableUpdateForTest(v7)
            UpdateRuntime.startUpdate(app, v7)
            assertTrue(job2Entered.await(5, TimeUnit.SECONDS))
            assertTrue(UpdateRuntime.isDownloadActiveForTest())

            // Solta job1 para atravessar catch/finally enquanto job2 ainda está ativo.
            releaseJob1.countDown()
            runBlocking { withTimeout(5_000L) { job1.join() } }

            assertTrue("finally de job1 não pode limpar downloadActive de job2", UpdateRuntime.isDownloadActiveForTest())
            UpdateRuntime.startUpdate(app, v8)
            assertEquals("nenhum terceiro download pode iniciar enquanto job2 está ativo", 2, downloadCalls.get())
            assertTrue(UpdateRuntime.state.value is UpdateCheckState.Downloading)

            releaseJob2.countDown()
            UpdateRuntime.awaitIdleForTest()
            assertNull(job2Error.get())
            assertFalse("finally de job2 deve limpar downloadActive", UpdateRuntime.isDownloadActiveForTest())
            assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
        } finally {
            releaseJob1.countDown()
            releaseJob2.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `onResumeInUpdatePanelFromUi skips expireOfferOnScreenIfNeededLocked when consuming confirmation so handoff cannot leak`() {
        val (_, v6) = writeCachedApk(6)
        val clockCalls = AtomicInteger(0)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 76)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(76, Intent("test.confirm.76"), launchedFromReceiver = false),
        )
        UpdateRuntime.clockMillis = {
            if (clockCalls.incrementAndGet() == 1) {
                nowMs
            } else {
                error("expireOfferOnScreenIfNeededLocked não deve rodar após consumir confirmToLaunch")
            }
        }
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        try {
            val epoch1 = UpdateRuntime.markPanelResumed()
            val job1 = uiScope.launch {
                runCatching { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch1) }
                    .onFailure { errors += it }
            }
            awaitJobsWithMainDrain(job1)
            assertTrue("erros inesperados: $errors", errors.isEmpty())
            assertEquals(1, clockCalls.get())
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull(launched)
            assertEquals("test.confirm.76", launched.action)

            // Um próximo ON_RESUME não pode travar em handoff órfão.
            UpdateRuntime.clockMillis = { nowMs }
            val epoch2 = UpdateRuntime.markPanelResumed()
            val job2 = uiScope.launch {
                runCatching { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch2) }
                    .onFailure { errors += it }
            }
            awaitJobsWithMainDrain(job2)
            assertTrue("erros inesperados: $errors", errors.isEmpty())
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            uiScope.cancel()
        }
    }
}
