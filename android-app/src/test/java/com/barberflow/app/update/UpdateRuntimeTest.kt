package com.barberflow.app.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateRuntimeTest {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var testConfig: UpdateConfiguration
    private val nowMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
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

    private fun sampleUpdate(versionCode: Int = 6, versionName: String = "0.5.0", sha256: String = "a".repeat(64)) =
        VerifiedUpdate(
            versionCode = versionCode,
            versionName = versionName,
            downloadUrl = "https://updates.example.test/v$versionCode.apk",
            sha256 = sha256,
            expiresAt = nowMs + 86_400_000L,
        )

    private fun writeCachedApk(versionCode: Int, content: ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2)): Pair<File, String> {
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val file = File(dir, "$versionCode.apk").apply { writeBytes(content) }
        val sha = MessageDigest.getInstance("SHA-256").digest(content).toLowerHex()
        return file to sha
    }

    private fun awaitState(predicate: (UpdateCheckState) -> Boolean): UpdateCheckState {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val current = UpdateRuntime.state.value
            if (predicate(current)) return current
            Thread.sleep(10)
        }
        return UpdateRuntime.state.value
    }

    @Test(timeout = 30_000)
    fun `install failed for incompatible blocked failed or http error deletes cached apk and refetches manifest`() {
        val freshManifestUpdate = sampleUpdate(versionCode = 7, versionName = "0.6.0")

        // 1) Falhas vindas do PackageInstaller: incompatível, bloqueada e falha genérica.
        for (reason in listOf(
            UpdateFailureReason.INSTALL_INCOMPATIBLE,
            UpdateFailureReason.INSTALL_BLOCKED,
            UpdateFailureReason.INSTALL_FAILED,
        )) {
            UpdateRuntime.resetForTest()
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.canInstallChecker = { true }
            UpdateRuntime.ensureStartupCleanup(app)

            val (cachedApk, sha) = writeCachedApk(versionCode = 6)
            val brokenUpdate = sampleUpdate(versionCode = 6, sha256 = sha)
            assertTrue(cachedApk.exists())

            val fetchCalls = AtomicInteger(0)
            UpdateRuntime.manifestFetcher = {
                fetchCalls.incrementAndGet()
                freshManifestUpdate
            }
            UpdateRuntime.setAwaitingInstallForTest(brokenUpdate, sessionId = 50)
            UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(50, reason))

            assertEquals(UpdateCheckState.InstallFailed(reason, brokenUpdate), UpdateRuntime.state.value)
            assertFalse("APK em cache deve ser apagado ao falhar com $reason", cachedApk.exists())

            UpdateRuntime.onSecondaryAction(app)
            val next = awaitState { it is UpdateCheckState.Available }
            assertEquals(UpdateCheckState.Available(freshManifestUpdate), next)
            assertEquals("Tentar de novo após $reason deve buscar o manifesto novamente", 1, fetchCalls.get())
        }

        // 2) Falha HTTP 404/500 no download -> DOWNLOAD_UNAVAILABLE -> apaga cache e busca o manifesto novamente.
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }

        val staleUpdate = sampleUpdate(versionCode = 6, sha256 = "b".repeat(64))
        val fetchCalls = AtomicInteger(0)
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            freshManifestUpdate
        }
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            throw UpdateDownloadException(UpdateDownloadFailure.HTTP_ERROR, "Unexpected HTTP status 404")
        }

        UpdateRuntime.startUpdate(app, staleUpdate)
        val failed = awaitState { it is UpdateCheckState.InstallFailed }
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.DOWNLOAD_UNAVAILABLE, staleUpdate), failed)

        UpdateRuntime.onSecondaryAction(app)
        val refetched = awaitState { it is UpdateCheckState.Available }
        assertEquals(UpdateCheckState.Available(freshManifestUpdate), refetched)
        assertEquals(1, fetchCalls.get())
    }

    @Test(timeout = 30_000)
    fun `install cancelled keeps cached apk and retries install without refetching manifest`() {
        UpdateRuntime.ensureStartupCleanup(app)
        val (cachedApk, sha) = writeCachedApk(versionCode = 6)
        val update = sampleUpdate(versionCode = 6, sha256 = sha)

        val fetchCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(61)
            61
        }

        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 60)
        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(60, UpdateFailureReason.INSTALL_CANCELLED))

        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, update), UpdateRuntime.state.value)
        assertTrue("Cancelamento pelo usuário deve preservar APK válido em cache", cachedApk.exists())

        UpdateRuntime.onSecondaryAction(app)
        val awaiting = awaitState { it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.AwaitingConfirmation(update), awaiting)
        assertEquals(1, installCalls.get())
        assertEquals(0, fetchCalls.get())
    }

    @Test(timeout = 30_000)
    fun `startUpdate enters Preparing synchronously and ignores concurrent checkForUpdates without parallel work`() {
        val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 7, 8, 9)
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).toLowerHex()
        val update = sampleUpdate(versionCode = 6, sha256 = expectedSha)

        val abandonReached = CountDownLatch(1)
        val releaseAbandon = CountDownLatch(1)
        val downloadStarted = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)
        val downloadCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)

        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.sessionAbandoner = { _, _ ->
            abandonReached.countDown()
            assertTrue(releaseAbandon.await(5, TimeUnit.SECONDS))
        }
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            downloadCalls.incrementAndGet()
            downloadStarted.countDown()
            assertTrue(releaseDownload.await(5, TimeUnit.SECONDS))
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk").apply { writeBytes(apkBytes) }
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(90)
            90
        }

        // Mantém uma sessão anterior para pausar o início da corrotina IO exatamente em Preparing.
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 42)
        UpdateRuntime.startUpdate(app, update)

        assertEquals(
            "startUpdate deve publicar Preparing imediatamente antes de concluir no IO",
            UpdateCheckState.Preparing(update),
            UpdateRuntime.state.value,
        )
        assertTrue(abandonReached.await(5, TimeUnit.SECONDS))

        // Tocar "Procurar atualização" imediatamente após "Atualizar agora" não pode rodar em paralelo nem cancelar.
        UpdateRuntime.checkForUpdates(app)
        UpdateRuntime.onSecondaryAction(app)
        assertEquals(UpdateCheckState.Preparing(update), UpdateRuntime.state.value)
        assertEquals(0, fetchCalls.get())

        releaseAbandon.countDown()
        assertTrue(downloadStarted.await(5, TimeUnit.SECONDS))

        // Tocar de novo durante o download também é ignorado.
        UpdateRuntime.checkForUpdates(app)
        assertEquals(0, fetchCalls.get())

        releaseDownload.countDown()
        val finalState = awaitState { it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.AwaitingConfirmation(update), finalState)
        assertEquals(0, fetchCalls.get())
        assertEquals(1, downloadCalls.get())
        assertEquals(1, installCalls.get())
    }

    @Test(timeout = 30_000)
    fun `cancelled download exception never turns into false network InstallFailed`() {
        val update = sampleUpdate(versionCode = 6)
        val downloadAttempted = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)

        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            downloadAttempted.countDown()
            throw UpdateDownloadException(UpdateDownloadFailure.CANCELLED, "Download cancelled")
        }
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }

        UpdateRuntime.startUpdate(app, update)
        assertTrue(downloadAttempted.await(5, TimeUnit.SECONDS))

        val settled = awaitState { it is UpdateCheckState.Available || it is UpdateCheckState.InstallFailed }
        assertEquals(
            "Cancelamento do download deve voltar para Available, nunca virar erro de rede (InstallFailed)",
            UpdateCheckState.Available(update),
            settled,
        )

        // Depois do cancelamento, uma nova busca de atualização volta a funcionar normalmente.
        UpdateRuntime.checkForUpdates(app)
        assertEquals(UpdateCheckState.UpToDate, awaitState { it is UpdateCheckState.UpToDate })
        assertEquals(1, fetchCalls.get())
    }

    @Test(timeout = 30_000)
    fun `checkForUpdates abandons previous PackageInstaller session`() {
        val (apkFile, sha) = writeCachedApk(versionCode = 6)
        val update = sampleUpdate(versionCode = 6, sha256 = sha)
        val packageInstaller = app.packageManager.packageInstaller
        val sessionId = UpdateInstaller.install(app, apkFile, expectedVersionCode = 6)
        assertNotNull("Sessão inicial deve existir", packageInstaller.getSessionInfo(sessionId))

        UpdateRuntime.manifestFetcher = { null }
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = sessionId)

        UpdateRuntime.checkForUpdates(app)
        val finalState = awaitState { it is UpdateCheckState.UpToDate }
        assertEquals(UpdateCheckState.UpToDate, finalState)
        assertNull("checkForUpdates deve abandonar a sessão pendente anterior", packageInstaller.getSessionInfo(sessionId))
    }

    @Test(timeout = 30_000)
    fun `startUpdate abandons previous PackageInstaller session when going to NeedsPermission`() {
        val (apkFile, sha) = writeCachedApk(versionCode = 6)
        val update = sampleUpdate(versionCode = 6, sha256 = sha)
        val packageInstaller = app.packageManager.packageInstaller
        val sessionId = UpdateInstaller.install(app, apkFile, expectedVersionCode = 6)
        assertNotNull("Sessão inicial deve existir", packageInstaller.getSessionInfo(sessionId))

        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = sessionId)

        UpdateRuntime.startUpdate(app, update)

        assertEquals(UpdateCheckState.NeedsPermission(update), UpdateRuntime.state.value)
        assertNull("startUpdate indo para NeedsPermission deve abandonar a sessão anterior", packageInstaller.getSessionInfo(sessionId))
    }

    @Test(timeout = 30_000)
    fun `cancelling runStartupTasks caller does not cancel auto check or lose update banner`() = runBlocking {
        val newerVersion = BuildConfig.VERSION_CODE + 1
        val expected = sampleUpdate(versionCode = newerVersion, versionName = "0.9.0")
        val fetchStarted = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)

        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            fetchStarted.countDown()
            assertTrue(releaseFetch.await(5, TimeUnit.SECONDS))
            expected
        }

        // Simula o LaunchedEffect da aba Hoje sendo cancelado ao trocar para Agenda nos primeiros instantes.
        val callerJob = launch(Dispatchers.Default) {
            UpdateRuntime.runStartupTasks(app)
        }
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
        callerJob.cancel()
        callerJob.join()

        releaseFetch.countDown()
        val settled = awaitState { it is UpdateCheckState.Available }
        assertEquals(UpdateCheckState.Available(expected), settled)
        assertEquals(expected, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(1, fetchCalls.get())
        assertEquals(expected, SharedPrefsUpdateCheckStore(app).readCachedUpdate())
    }

    @Test(timeout = 30_000)
    fun `available update persists across process restart within twelve hour throttle and clears when expired or installed`() = runBlocking {
        val newerVersion = BuildConfig.VERSION_CODE + 1
        val expected = sampleUpdate(versionCode = newerVersion, versionName = "0.9.0")
        val fetchCalls = AtomicInteger(0)
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            expected
        }

        // 1ª abertura: consulta a rede e guarda o aviso.
        UpdateRuntime.runStartupTasks(app)
        assertEquals(1, fetchCalls.get())
        assertEquals(expected, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.Available(expected), UpdateRuntime.state.value)

        // Simula processo encerrado e reaberto 5 minutos depois (dentro da janela de 12 h).
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs + 5L * 60_000L }
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.runStartupTasks(app)
        assertEquals("Reabertura dentro de 12 h não deve refazer requisição de rede", 1, fetchCalls.get())
        assertEquals("Banner de atualização deve reaparecer ao reabrir o app", expected, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(
            "Tela Atualizações deve continuar em Available ao reabrir o app",
            UpdateCheckState.Available(expected),
            UpdateRuntime.state.value,
        )

        // Após atualizar o app para a versão igual/superior, o aviso em cache deve ser limpo.
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs + 10L * 60_000L }
        UpdateRuntime.installedVersionCodeProvider = { newerVersion }
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.runStartupTasks(app)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(SharedPrefsUpdateCheckStore(app).readCachedUpdate())

        // Se o aviso salvo expirou, também deve ser limpo sem aparecer.
        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(expected)
        SharedPrefsUpdateCheckStore(app).writeLastCheckMs(expected.expiresAt - 60_000L)
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { expected.expiresAt }
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.runStartupTasks(app)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(SharedPrefsUpdateCheckStore(app).readCachedUpdate())
    }
}
