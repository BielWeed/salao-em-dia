package com.barberflow.app.update

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
        UpdateInstaller.receiverBackground = { it() }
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
        UpdateRuntime.installedVersionCodeProvider = { 5 }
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
        UpdateRuntime.installedVersionCodeProvider = { 5 }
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
    fun `available update persists across process restart within one hour throttle and clears when expired or installed`() = runBlocking {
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

        // Simula processo encerrado e reaberto 5 minutos depois (dentro da janela de 1 h).
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs + 5L * 60_000L }
        UpdateRuntime.manifestFetcher = {
            fetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.runStartupTasks(app)
        assertEquals("Reabertura dentro de 1 h não deve refazer requisição de rede", 1, fetchCalls.get())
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

    @Test(timeout = 30_000)
    fun `startup auto check and cache hydration publish available update after Failed or InstallFailed`() = runBlocking {
        var currentNow = nowMs
        UpdateRuntime.clockMillis = { currentNow }

        val firstNewer = VerifiedUpdate(
            versionCode = BuildConfig.VERSION_CODE + 1,
            versionName = "0.9.1",
            downloadUrl = "https://updates.example.test/v1.apk",
            sha256 = "a".repeat(64),
            expiresAt = currentNow + 7L * 86_400_000L,
        )
        val secondNewer = VerifiedUpdate(
            versionCode = BuildConfig.VERSION_CODE + 2,
            versionName = "0.9.2",
            downloadUrl = "https://updates.example.test/v2.apk",
            sha256 = "b".repeat(64),
            expiresAt = currentNow + 7L * 86_400_000L,
        )

        // 1) Após Failed(NETWORK), a checagem de 1 h publica Available e o banner.
        UpdateRuntime.manifestFetcher = { throw IOException("offline") }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.NETWORK), awaitState { it is UpdateCheckState.Failed })
        assertNull(UpdateRuntime.availableBannerUpdate.value)

        currentNow += UpdateAutoChecker.INTERVAL_MS
        UpdateRuntime.manifestFetcher = { firstNewer }
        UpdateRuntime.runStartupTasks(app)
        assertEquals(UpdateCheckState.Available(firstNewer), UpdateRuntime.state.value)
        assertEquals(firstNewer, UpdateRuntime.availableBannerUpdate.value)

        // 2) Após InstallFailed (sem cache salvo), a próxima checagem de 1 h publica Available e o banner.
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeCachedUpdate(null)
        UpdateRuntime.setAvailableUpdateForTest(null)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.DOWNLOAD_NETWORK, firstNewer)
        assertEquals(
            UpdateCheckState.InstallFailed(UpdateFailureReason.DOWNLOAD_NETWORK, firstNewer),
            UpdateRuntime.state.value,
        )
        assertNull(UpdateRuntime.availableBannerUpdate.value)

        currentNow += UpdateAutoChecker.INTERVAL_MS
        UpdateRuntime.manifestFetcher = { secondNewer }
        UpdateRuntime.runStartupTasks(app)
        assertEquals(UpdateCheckState.Available(secondNewer), UpdateRuntime.state.value)
        assertEquals(secondNewer, UpdateRuntime.availableBannerUpdate.value)

        // 3) Dentro da janela de 1 h, hydrateCachedUpdate também recupera de Failed e InstallFailed sem rede.
        store.writeCachedUpdate(secondNewer)
        store.writeLastCheckMs(currentNow)
        val autoFetchCalls = AtomicInteger(0)

        UpdateRuntime.manifestFetcher = { throw IOException("offline") }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.NETWORK), awaitState { it is UpdateCheckState.Failed })
        UpdateRuntime.setAvailableUpdateForTest(null)

        UpdateRuntime.manifestFetcher = {
            autoFetchCalls.incrementAndGet()
            null
        }
        UpdateRuntime.runStartupTasks(app)
        assertEquals("Dentro de 1 h a hidratação não deve refazer requisição de rede", 0, autoFetchCalls.get())
        assertEquals(UpdateCheckState.Available(secondNewer), UpdateRuntime.state.value)
        assertEquals(secondNewer, UpdateRuntime.availableBannerUpdate.value)

        UpdateRuntime.setAvailableUpdateForTest(null)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.DOWNLOAD_NETWORK, secondNewer)
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(0, autoFetchCalls.get())
        assertEquals(UpdateCheckState.Available(secondNewer), UpdateRuntime.state.value)
        assertEquals(secondNewer, UpdateRuntime.availableBannerUpdate.value)
    }

    @Test(timeout = 30_000)
    fun `needs permission marks still-denied on resume, allows recheck, and updates target when newer version arrives`() = runBlocking {
        var currentNow = nowMs
        UpdateRuntime.clockMillis = { currentNow }

        val oldVersionCode = BuildConfig.VERSION_CODE + 1
        val newVersionCode = BuildConfig.VERSION_CODE + 2
        val oldUpdate = VerifiedUpdate(
            versionCode = oldVersionCode,
            versionName = "0.9.1",
            downloadUrl = "https://updates.example.test/v$oldVersionCode.apk",
            sha256 = "a".repeat(64),
            expiresAt = currentNow + 60_000L,
        )
        val newApkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 10, 20, 30)
        val newApkSha = MessageDigest.getInstance("SHA-256").digest(newApkBytes).toLowerHex()
        val newerUpdate = VerifiedUpdate(
            versionCode = newVersionCode,
            versionName = "0.9.2",
            downloadUrl = "https://updates.example.test/v$newVersionCode.apk",
            sha256 = newApkSha,
            expiresAt = currentNow + 7L * 86_400_000L,
        )

        val downloadedVersion = AtomicInteger(-1)
        val installedVersion = AtomicInteger(-1)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            downloadedVersion.set(target.versionCode)
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk").apply { writeBytes(newApkBytes) }
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, expectedVersionCode, _, onCreated ->
            installedVersion.set(expectedVersionCode)
            onCreated(77)
            77
        }

        // 1) Sem permissão -> entra em NeedsPermission(oldUpdate, permissionStillDenied = false).
        UpdateRuntime.setAvailableUpdateForTest(oldUpdate)
        UpdateRuntime.startUpdate(app, oldUpdate)
        assertEquals(
            UpdateCheckState.NeedsPermission(oldUpdate, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )

        // 2) ON_RESUME sem ter ido aos Ajustes (ex.: rotação) mantém permissionStillDenied = false.
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(oldUpdate, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )

        // 2b) Volta dos Ajustes ainda sem permissão -> marca permissionStillDenied = true para orientar o barbeiro.
        UpdateRuntime.openPermissionSettings(app)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(oldUpdate, permissionStillDenied = true),
            UpdateRuntime.state.value,
        )

        // 3) Passa 1 h (oldUpdate já venceu) e sai newerUpdate -> executeStartupTasks volta para Available(newerUpdate) sem baixar sozinho.
        currentNow += UpdateAutoChecker.INTERVAL_MS
        assertTrue(isUpdateExpired(oldUpdate, currentNow))
        UpdateRuntime.manifestFetcher = { newerUpdate }
        UpdateRuntime.runStartupTasks(app)
        assertEquals(
            UpdateCheckState.Available(newerUpdate),
            UpdateRuntime.state.value,
        )
        assertEquals(newerUpdate, UpdateRuntime.availableBannerUpdate.value)

        // 4) Ao liberar a permissão depois, não baixa newerUpdate sozinho; ao tocar em atualizar, baixa e instala a versão nova (nunca a antiga nem EXPIRED).
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(150)
        assertEquals(UpdateCheckState.Available(newerUpdate), UpdateRuntime.state.value)
        assertEquals(-1, downloadedVersion.get())
        assertEquals(-1, installedVersion.get())

        UpdateRuntime.startUpdate(app, newerUpdate)
        val awaiting = awaitState { it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.AwaitingConfirmation(newerUpdate), awaiting)
        assertEquals(newVersionCode, downloadedVersion.get())
        assertEquals(newVersionCode, installedVersion.get())

        // 5) Em NeedsPermission, a saída "Procurar atualização" sai do estado e consulta o manifesto.
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { currentNow }
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.startUpdate(app, newerUpdate)
        assertEquals(UpdateCheckState.NeedsPermission(newerUpdate), UpdateRuntime.state.value)

        UpdateRuntime.manifestFetcher = { null }
        UpdateRuntime.onSecondaryAction(app)
        assertEquals(UpdateCheckState.UpToDate, awaitState { it is UpdateCheckState.UpToDate })
    }

    @Test(timeout = 30_000)
    fun `manual check rejection for security or out of validity clears banner and cache while network failure preserves them`() {
        val cachedUpdate = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1, versionName = "0.9.5")
        val store = SharedPrefsUpdateCheckStore(app)

        // Popula banner e cache via consulta bem-sucedida.
        UpdateRuntime.manifestFetcher = { cachedUpdate }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(UpdateCheckState.Available(cachedUpdate), awaitState { it is UpdateCheckState.Available })
        assertEquals(cachedUpdate, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(cachedUpdate, store.readCachedUpdate())

        // 1) Erro de rede (passageiro) preserva banner e cache.
        UpdateRuntime.manifestFetcher = { throw IOException("offline") }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.NETWORK), awaitState { it is UpdateCheckState.Failed })
        assertEquals(cachedUpdate, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(cachedUpdate, store.readCachedUpdate())

        // 2) SECURITY_REJECTED limpa banner e cache (não reaparece ao reabrir o app).
        UpdateRuntime.manifestFetcher = { throw IllegalArgumentException("Update manifest rejected") }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(
            UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED),
            awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED) },
        )
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())

        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.ensureStartupCleanup(app)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)

        // 3) OUT_OF_VALIDITY também limpa banner e cache (não reaparece ao reabrir o app).
        UpdateRuntime.manifestFetcher = { cachedUpdate }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(UpdateCheckState.Available(cachedUpdate), awaitState { it is UpdateCheckState.Available })
        assertEquals(cachedUpdate, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(cachedUpdate, store.readCachedUpdate())

        UpdateRuntime.manifestFetcher = { throw UpdateManifestValidityException() }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(
            UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY),
            awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY) },
        )
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())

        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.ensureStartupCleanup(app)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
    }

    @Test(timeout = 30_000)
    fun `U6 needs permission only marks still-denied after returning from openPermissionSettings, not on rotation resume`() {
        val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 11, 22, 33)
        val apkSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).toLowerHex()
        val update = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1, versionName = "0.9.6", sha256 = apkSha)
        var settingsOpened = 0

        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.permissionSettingsOpener = {
            settingsOpened++
            true
        }
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk").apply { writeBytes(apkBytes) }
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(81)
            81
        }

        UpdateRuntime.startUpdate(app, update)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )

        // Simula rotação (ON_PAUSE -> ON_RESUME) sem abrir Ajustes: não pode dizer que a permissão "ainda não foi liberada".
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(0, settingsOpened)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )

        // Se falhar ao abrir Ajustes, entra em InstallFailed e não deixa flag pendente para a próxima tentativa.
        UpdateRuntime.permissionSettingsOpener = { false }
        UpdateRuntime.openPermissionSettings(app)
        assertEquals(
            UpdateCheckState.InstallFailed(UpdateFailureReason.PERMISSION_SETTINGS_UNAVAILABLE, update),
            UpdateRuntime.state.value,
        )
        UpdateRuntime.startUpdate(app, update)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )

        // Após ida real aos Ajustes e retorno ainda sem permissão -> marca permissionStillDenied = true.
        UpdateRuntime.permissionSettingsOpener = {
            settingsOpened++
            true
        }
        UpdateRuntime.openPermissionSettings(app)
        assertEquals(1, settingsOpened)
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = true),
            UpdateRuntime.state.value,
        )

        // Girar de novo depois da ida real preserva permissionStillDenied = true.
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = true),
            UpdateRuntime.state.value,
        )

        // Quando a permissão é finalmente liberada, ON_RESUME retoma a instalação normalmente.
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.AwaitingConfirmation(update),
            awaitState { it is UpdateCheckState.AwaitingConfirmation },
        )
    }

    @Test(timeout = 30_000)
    fun `when SELF_UPDATE_ENABLED is false runtime acts as NotConfigured and never checks downloads installs or schedules alarm`() =
        runBlocking {
            val fetchCalls = AtomicInteger(0)
            val downloadCalls = AtomicInteger(0)
            val installCalls = AtomicInteger(0)
            val canInstallCalls = AtomicInteger(0)
            val settingsCalls = AtomicInteger(0)
            val alarmManager = app.getSystemService(AlarmManager::class.java)
            shadowOf(alarmManager).scheduledAlarms.clear()

            // O APK de venda deixou o alarme de ~4 h armado e um aviso de versão nova na bandeja; a versão Play
            // instalada por cima (mesma chave) precisa apagar os dois na abertura.
            UpdateRuntime.selfUpdateEnabled = { true }
            UpdateBackgroundCheck.armAlarm(app)
            assertTrue("pré-condição: alarme herdado do APK", shadowOf(alarmManager).scheduledAlarms.isNotEmpty())
            val notifications = app.getSystemService(NotificationManager::class.java)
            notifications.notify(
                UpdateNotification.NOTIFICATION_ID,
                NotificationCompat.Builder(app, "x").setSmallIcon(android.R.drawable.stat_sys_download_done).build(),
            )
            assertEquals(1, shadowOf(notifications).allNotifications.size)

            UpdateRuntime.selfUpdateEnabled = { false }
            UpdateRuntime.manifestFetcher = {
                fetchCalls.incrementAndGet()
                sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1)
            }
            UpdateRuntime.apkDownloader = { _, _, _, _ ->
                downloadCalls.incrementAndGet()
                error("não deve baixar quando SELF_UPDATE_ENABLED é false")
            }
            UpdateRuntime.apkInstaller = { _, _, _, _, _ ->
                installCalls.incrementAndGet()
                error("não deve instalar quando SELF_UPDATE_ENABLED é false")
            }
            UpdateRuntime.canInstallChecker = {
                canInstallCalls.incrementAndGet()
                true
            }
            UpdateRuntime.permissionSettingsOpener = {
                settingsCalls.incrementAndGet()
                true
            }
            UpdateBackgroundCheck.alarmBackground = { it.run() }

            assertNull(UpdateRuntime.configuredOrNull())
            assertEquals(UpdateCheckState.NotConfigured, UpdateRuntime.initialStateFromBuildConfig())

            val candidate = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1)
            // Quem instala a versão Play por cima do APK herda as preferências: uma atualização guardada pelo
            // atualizador antigo não pode acender o aviso "versão nova" (ele levaria a uma tela sem botão).
            SharedPrefsUpdateCheckStore(app).writeCachedUpdate(candidate)
            UpdateRuntime.ensureStartupCleanup(app)
            assertNull("cache herdado do APK não acende o aviso na versão Play", UpdateRuntime.availableBannerUpdate.value)
            UpdateRuntime.runStartupTasks(app)
            assertTrue("alarme herdado do APK cancelado na abertura", shadowOf(alarmManager).scheduledAlarms.isEmpty())
            assertTrue("aviso herdado do APK sai da bandeja", shadowOf(notifications).allNotifications.isEmpty())
            UpdateRuntime.checkForUpdates(app)
            UpdateRuntime.startUpdate(app, candidate)
            UpdateRuntime.openPermissionSettings(app)
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.onSecondaryAction(app)
            UpdateRuntime.publishBackgroundUpdate(app, candidate)

            UpdateBackgroundCheck.armAlarm(app)
            UpdateBackgroundCheck.ensureAlarmArmed(app)
            assertFalse(UpdateBackgroundCheck.runIfDue(app))
            UpdateCheckReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            UpdateCheckReceiver().onReceive(app, Intent(UpdateBackgroundCheck.ACTION_CHECK))
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 99)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL"))
                },
            )

            assertNull(UpdateRuntime.availableBannerUpdate.value)
            assertEquals(0, fetchCalls.get())
            assertEquals(0, downloadCalls.get())
            assertEquals(0, installCalls.get())
            assertEquals(0, canInstallCalls.get())
            assertEquals(0, settingsCalls.get())
            assertTrue("não deve agendar alarme de atualização quando SELF_UPDATE_ENABLED é false", shadowOf(alarmManager).scheduledAlarms.isEmpty())
            assertNull("UpdateInstallReceiver não deve abrir atividade quando SELF_UPDATE_ENABLED é false", shadowOf(app).nextStartedActivity)
        }

    @Test(timeout = 30_000)
    fun `newer version arriving while in permission settings with process alive offers it without auto-downloading`() {
        val v2 = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1, versionName = "0.9.10")
        val v3 = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 2, versionName = "0.9.11")
        val downloadCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)

        fun configureMocks(canInstall: Boolean) {
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.canInstallChecker = { canInstall }
            UpdateRuntime.permissionSettingsOpener = { true }
            UpdateRuntime.apkDownloader = { _, _, _, _ ->
                downloadCalls.incrementAndGet()
                error("não pode baixar V3 sozinho sem o dono vê-la")
            }
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
                installCalls.incrementAndGet()
                onCreated(88)
                88
            }
        }

        // 1) Checagem em segundo plano traz V3 enquanto o dono foi aos Ajustes permitir a V2 (processo vivo).
        configureMocks(canInstall = false)
        UpdateRuntime.setAvailableUpdateForTest(v2)
        UpdateRuntime.startUpdate(app, v2)
        assertEquals(UpdateCheckState.NeedsPermission(v2), UpdateRuntime.state.value)
        UpdateRuntime.openPermissionSettings(app)

        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v3, manifestIssuedAt = 2_000L))
        assertEquals(
            "chegar V3 durante os Ajustes deve voltar para a oferta da V3",
            UpdateCheckState.Available(v3),
            UpdateRuntime.state.value,
        )
        assertEquals(v3, UpdateRuntime.availableBannerUpdate.value)
        assertNull(SharedPrefsUpdateCheckStore(app).readPendingPermissionReturn())

        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v3), UpdateRuntime.state.value)
        assertEquals("volta dos Ajustes não pode baixar V3 sozinho", 0, downloadCalls.get())
        assertEquals("volta dos Ajustes não pode instalar V3 sozinho", 0, installCalls.get())

        // 2) Hidratação do cache com V3 mais nova enquanto a tela está em NeedsPermission(V2) segue a mesma regra.
        UpdateRuntime.resetForTest()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        configureMocks(canInstall = false)
        UpdateRuntime.setAvailableUpdateForTest(v2)
        UpdateRuntime.startUpdate(app, v2)
        UpdateRuntime.openPermissionSettings(app)
        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v3, 3_000L)

        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(UpdateCheckState.Available(v3), UpdateRuntime.state.value)
        assertNull(SharedPrefsUpdateCheckStore(app).readPendingPermissionReturn())

        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.onResumeInUpdatePanel(app)
        Thread.sleep(200)
        assertEquals(UpdateCheckState.Available(v3), UpdateRuntime.state.value)
        assertEquals(0, downloadCalls.get())
        assertEquals(0, installCalls.get())
    }

    @Test(timeout = 30_000)
    fun `returning from permission settings for the same version with process alive still resumes automatically`() {
        val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 15, 25, 35)
        val apkSha = MessageDigest.getInstance("SHA-256").digest(apkBytes).toLowerHex()
        val v2 = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1, versionName = "0.9.10", sha256 = apkSha)
        val v2Resigned = v2.copy(expiresAt = nowMs + 2L * 86_400_000L)
        val downloadCalls = AtomicInteger(0)
        val installCalls = AtomicInteger(0)

        fun configureMocks() {
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.canInstallChecker = { false }
            UpdateRuntime.permissionSettingsOpener = { true }
            UpdateRuntime.apkDownloader = { dir, target, _, _ ->
                downloadCalls.incrementAndGet()
                dir.mkdirs()
                File(dir, "${target.versionCode}.apk").apply { writeBytes(apkBytes) }
            }
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
                val id = 90 + installCalls.incrementAndGet()
                onCreated(id)
                id
            }
        }

        // 1) Caso comum: pediu V2, foi aos Ajustes, liberou a permissão e voltou -> retoma V2 sozinho.
        configureMocks()
        UpdateRuntime.setAvailableUpdateForTest(v2)
        UpdateRuntime.startUpdate(app, v2)
        assertEquals(UpdateCheckState.NeedsPermission(v2), UpdateRuntime.state.value)
        UpdateRuntime.openPermissionSettings(app)

        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.AwaitingConfirmation(v2),
            awaitState { it is UpdateCheckState.AwaitingConfirmation },
        )
        assertEquals(1, downloadCalls.get())
        assertEquals(1, installCalls.get())

        // 2) Checagem em segundo plano que traz a MESMA versão V2 (ex.: reassinada) durante os Ajustes continua retomando sozinho.
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        configureMocks()
        UpdateRuntime.setAvailableUpdateForTest(v2)
        UpdateRuntime.startUpdate(app, v2)
        UpdateRuntime.openPermissionSettings(app)

        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v2Resigned, manifestIssuedAt = 2_000L))
        assertEquals(UpdateCheckState.NeedsPermission(v2Resigned), UpdateRuntime.state.value)

        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.AwaitingConfirmation(v2Resigned),
            awaitState { it is UpdateCheckState.AwaitingConfirmation },
        )
        assertEquals(2, downloadCalls.get())
        assertEquals(2, installCalls.get())
    }

    @Test(timeout = 30_000)
    fun `onResumeInUpdatePanel binds confirmation intent to its sessionId`() {
        val updateV1 = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1, versionName = "0.9.11")
        val updateV2 = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 2, versionName = "0.9.12")
        val abandonedSessions = java.util.Collections.synchronizedList(mutableListOf<Int>())

        // 1) Sessão continua igual quando startActivity falha -> abandona a sessão 71 e mostra InstallFailed.
        UpdateRuntime.sessionAbandoner = { _, sessionId -> abandonedSessions += sessionId }
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.setAwaitingInstallForTest(updateV1, sessionId = 71)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(71, Intent("test.confirm.71"), launchedFromReceiver = false),
        )
        val failingContext = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException("no installer")
            }
        }
        UpdateRuntime.onResumeInUpdatePanel(failingContext)
        assertEquals(
            UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, updateV1),
            UpdateRuntime.state.value,
        )
        assertEquals(listOf(71), abandonedSessions)

        // 2) Sessão é trocada para 72 durante startActivity que falha -> não abandona 72 nem marca erro em updateV2.
        abandonedSessions.clear()
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.setAwaitingInstallForTest(updateV1, sessionId = 71)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(71, Intent("test.confirm.71"), launchedFromReceiver = false),
        )
        val switchingContext = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                UpdateRuntime.setAwaitingInstallForTest(updateV2, sessionId = 72)
                throw SecurityException("blocked")
            }
        }
        UpdateRuntime.onResumeInUpdatePanel(switchingContext)
        assertEquals(UpdateCheckState.AwaitingConfirmation(updateV2), UpdateRuntime.state.value)
        assertTrue("Sessão nova não pode ser abandonada pela falha da antiga", abandonedSessions.isEmpty())

        // 3) Sem sessão ativa (-1), Intent pendente órfão nunca é lançado.
        val launchCalls = AtomicInteger(0)
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.setAwaitingInstallForTest(updateV1, sessionId = 73)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(73, Intent("test.confirm.73"), launchedFromReceiver = false),
        )
        UpdateRuntime.setAwaitingInstallForTest(updateV1, sessionId = -1)
        val countingContext = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                launchCalls.incrementAndGet()
            }
        }
        UpdateRuntime.onResumeInUpdatePanel(countingContext)
        assertEquals(0, launchCalls.get())
    }

    @Test(timeout = 30_000)
    fun `verifying does not overwrite terminal Failed installer event delivered before apkInstaller returns`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val (cachedApk, sha) = writeCachedApk(versionCode = 6)
        val update = sampleUpdate(versionCode = 6, sha256 = sha)
        assertTrue(cachedApk.exists())
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }

        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(77)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(77, UpdateFailureReason.INSTALL_CANCELLED),
            )
            77
        }
        UpdateRuntime.startUpdate(app, update)
        val failed = awaitState { it is UpdateCheckState.InstallFailed || it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, update), failed)
        assertTrue("APK conferido permanece no cache em cancelamento/timeout", cachedApk.exists())
    }

    @Test(timeout = 30_000)
    fun `verifying does not overwrite terminal Succeeded installer event delivered before apkInstaller returns`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val (_, sha) = writeCachedApk(versionCode = 6)
        val update = sampleUpdate(versionCode = 6, sha256 = sha)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }

        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(78)
            UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(78))
            78
        }
        UpdateRuntime.startUpdate(app, update)
        val installed = awaitState { it is UpdateCheckState.Installed || it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.Installed(update), installed)
    }

    @Test(timeout = 30_000)
    fun `verifying does not transition to AwaitingConfirmation when activeSessionId is missing`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val (_, sha) = writeCachedApk(versionCode = 6)
        val update = sampleUpdate(versionCode = 6, sha256 = sha)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, _ -> 79 }

        UpdateRuntime.startUpdate(app, update)
        val settled = awaitState { it is UpdateCheckState.Available || it is UpdateCheckState.AwaitingConfirmation }
        assertEquals(UpdateCheckState.Available(update), settled)
    }

    @Test(timeout = 30_000)
    fun `onSecondaryAction launches stored confirmation outside scopeLock`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val update = sampleUpdate(versionCode = 6)
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 95)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(95, Intent("test.confirm.95"), launchedFromReceiver = true),
        )

        var lockAcquiredDuringStartActivity = false
        val probeContext = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                val worker = Thread {
                    UpdateRuntime.withScopeLockForTest {
                        lockAcquiredDuringStartActivity = true
                    }
                }
                worker.start()
                worker.join(5_000L)
                assertFalse("startActivity não pode segurar scopeLock", worker.isAlive)
            }
        }

        UpdateRuntime.onSecondaryAction(probeContext)
        assertTrue("thread auxiliar deve conseguir adquirir scopeLock durante startActivity", lockAcquiredDuringStartActivity)
    }

    @Test(timeout = 30_000)
    fun `stale onResumeInUpdatePanelFromUi epoch after pause does not reopen or mark panel resumed`() {
        val update = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 96)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(96, Intent("test.confirm.96"), launchedFromReceiver = false),
        )

        fun runAndDrainMain(block: suspend () -> Unit) {
            var error: Throwable? = null
            val job = CoroutineScope(Dispatchers.Default).launch {
                try {
                    block()
                } catch (t: Throwable) {
                    error = t
                }
            }
            val deadline = System.currentTimeMillis() + 5_000L
            while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val timedOut = !job.isCompleted
            job.cancel()
            assertFalse("corrotina UI deve concluir dentro do prazo", timedOut)
            error?.let { throw it }
        }

        val staleEpoch = UpdateRuntime.markPanelResumed()
        UpdateRuntime.onPauseInUpdatePanel()
        runAndDrainMain { UpdateRuntime.onResumeInUpdatePanelFromUi(app, staleEpoch) }

        assertFalse("epoch antigo não pode remarcar painel como resumido", UpdateRuntime.canLaunchConfirmationFromReceiver(app))
        assertNull("epoch antigo não pode abrir confirmação com tela pausada", shadowOf(app).nextStartedActivity)

        val freshEpoch = UpdateRuntime.markPanelResumed()
        runAndDrainMain { UpdateRuntime.onResumeInUpdatePanelFromUi(app, freshEpoch) }
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull("novo epoch válido deve abrir confirmação pendente uma vez", launched)
        assertEquals("test.confirm.96", launched.action)

        runAndDrainMain { UpdateRuntime.onResumeInUpdatePanelFromUi(app, freshEpoch) }
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun `openPermissionSettingsFromUi rolls back pending permission when cancelled before Main launch`() {
        val update = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1)
        val store = SharedPrefsUpdateCheckStore(app)
        val openerCalls = AtomicInteger(0)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.permissionSettingsOpener = {
            openerCalls.incrementAndGet()
            true
        }
        UpdateRuntime.setAvailableUpdateForTest(update)
        UpdateRuntime.startUpdate(app, update)
        assertEquals(UpdateCheckState.NeedsPermission(update), UpdateRuntime.state.value)

        // Sem drenar Looper.getMainLooper(): IO prepara a marca e fica retido antes de Main.immediate.
        val job = CoroutineScope(Dispatchers.Default).launch {
            UpdateRuntime.openPermissionSettingsFromUi(app)
        }
        val prepareDeadline = System.currentTimeMillis() + 5_000L
        while (store.readPendingPermissionReturn() == null && System.currentTimeMillis() < prepareDeadline) {
            Thread.sleep(5)
        }
        assertNotNull("preparePermissionSettings deve ter gravado a marca antes do cancelamento", store.readPendingPermissionReturn())

        job.cancel()
        val finishDeadline = System.currentTimeMillis() + 5_000L
        while (!job.isCompleted && System.currentTimeMillis() < finishDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val timedOut = !job.isCompleted
        job.cancel()
        assertFalse("rollback após cancelamento deve concluir", timedOut)
        assertEquals("opener não deve rodar após cancelamento", 0, openerCalls.get())
        assertNull("pending_permission_return deve ser revertido no cancelamento", store.readPendingPermissionReturn())

        // awaitingPermissionSettingsReturn também voltou a false: um ON_RESUME ainda sem permissão não marca denied.
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(
            UpdateCheckState.NeedsPermission(update, permissionStillDenied = false),
            UpdateRuntime.state.value,
        )
    }

    @Test(timeout = 30_000)
    fun `onSecondaryActionFromUi restores pending confirmation when cancelled before Main launch`() {
        val update = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1)
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 97)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(97, Intent("test.confirm.97"), launchedFromReceiver = true),
        )
        assertTrue(UpdateRuntime.hasPendingConfirmationForTest())

        val job = CoroutineScope(Dispatchers.Default).launch {
            UpdateRuntime.onSecondaryActionFromUi(app)
        }
        val consumeDeadline = System.currentTimeMillis() + 5_000L
        while (UpdateRuntime.hasPendingConfirmationForTest() && System.currentTimeMillis() < consumeDeadline) {
            Thread.sleep(5)
        }
        assertFalse("onSecondaryActionLocked deve ter consumido confirmIntent antes do cancelamento", UpdateRuntime.hasPendingConfirmationForTest())

        job.cancel()
        val finishDeadline = System.currentTimeMillis() + 5_000L
        while (!job.isCompleted && System.currentTimeMillis() < finishDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val timedOut = !job.isCompleted
        job.cancel()
        assertFalse("restauração após cancelamento deve concluir", timedOut)
        assertNull("confirmação não deve abrir após cancelamento", shadowOf(app).nextStartedActivity)
        assertTrue("confirmIntent deve ser restaurado no cancelamento", UpdateRuntime.hasPendingConfirmationForTest())

        // Próximo ON_RESUME ainda consegue abrir a confirmação restaurada uma única vez.
        UpdateRuntime.onResumeInUpdatePanel(app)
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals("test.confirm.97", launched.action)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun `onResumeInUpdatePanelFromUi restores pending confirmation when cancelled before Main launch`() {
        val update = sampleUpdate(versionCode = BuildConfig.VERSION_CODE + 1)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 98)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(98, Intent("test.confirm.98"), launchedFromReceiver = false),
        )
        assertTrue(UpdateRuntime.hasPendingConfirmationForTest())

        val epoch = UpdateRuntime.markPanelResumed()
        val job = CoroutineScope(Dispatchers.Default).launch {
            UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch)
        }
        val consumeDeadline = System.currentTimeMillis() + 5_000L
        while (UpdateRuntime.hasPendingConfirmationForTest() && System.currentTimeMillis() < consumeDeadline) {
            Thread.sleep(5)
        }
        assertFalse("onResumeInUpdatePanelInternal deve ter consumido confirmIntent antes do cancelamento", UpdateRuntime.hasPendingConfirmationForTest())

        job.cancel()
        val finishDeadline = System.currentTimeMillis() + 5_000L
        while (!job.isCompleted && System.currentTimeMillis() < finishDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        val timedOut = !job.isCompleted
        job.cancel()
        assertFalse("restauração após cancelamento deve concluir", timedOut)
        assertNull("confirmação não deve abrir após cancelamento", shadowOf(app).nextStartedActivity)
        assertTrue("confirmIntent deve ser restaurado no cancelamento", UpdateRuntime.hasPendingConfirmationForTest())

        UpdateRuntime.onResumeInUpdatePanel(app)
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals("test.confirm.98", launched.action)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun `startUpdateIfShownFromUi survives cancelling UI scope right after tap`() {
        val versionCode = BuildConfig.VERSION_CODE + 1
        val (_, sha) = writeCachedApk(versionCode)
        val update = sampleUpdate(versionCode = versionCode, sha256 = sha)
        val installerCalls = AtomicInteger(0)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installerCalls.incrementAndGet()
            onCreated(88)
            88
        }
        UpdateRuntime.setAvailableUpdateForTest(update)

        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val lockReleased = CountDownLatch(1)
        val called = CountDownLatch(1)
        val dispatched = AtomicReference<Job?>(null)
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val locker = Thread {
            try {
                UpdateRuntime.withScopeLockForTest {
                    lockAcquired.countDown()
                    releaseLock.await(5, TimeUnit.SECONDS)
                }
            } finally {
                lockReleased.countDown()
            }
        }
        try {
            locker.start()
            assertTrue("thread auxiliar deve segurar scopeLock", lockAcquired.await(5, TimeUnit.SECONDS))

            val uiJob = uiScope.launch {
                dispatched.set(UpdateRuntime.startUpdateIfShownFromUi(app, update))
                called.countDown()
            }
            assertTrue("despacho no escopo do runtime não deve bloquear esperando scopeLock", called.await(5, TimeUnit.SECONDS))

            uiScope.cancel()
            assertFalse("escopo da UI deve estar cancelado", uiScope.isActive)
            val finishDeadline = System.currentTimeMillis() + 5_000L
            while (!uiJob.isCompleted && System.currentTimeMillis() < finishDeadline) Thread.sleep(5)
            assertTrue("corrotina da UI deve terminar após cancelamento", uiJob.isCompleted)
            assertNotNull("trabalho no escopo do runtime deve ter sido criado", dispatched.get())

            releaseLock.countDown()
            assertTrue(lockReleased.await(5, TimeUnit.SECONDS))

            val finalState = awaitState { it is UpdateCheckState.AwaitingConfirmation }
            assertEquals(UpdateCheckState.AwaitingConfirmation(update), finalState)
            assertEquals("atualização deve iniciar mesmo com escopo da UI cancelado", 1, installerCalls.get())
        } finally {
            releaseLock.countDown()
            uiScope.cancel()
            locker.join(5_000L)
        }
    }

    @Test(timeout = 30_000)
    fun `startUpdateIfShownFromUi ignores version withdrawn before scopeLock is acquired`() {
        val versionCode = BuildConfig.VERSION_CODE + 2
        val (_, sha) = writeCachedApk(versionCode)
        val update = sampleUpdate(versionCode = versionCode, sha256 = sha)
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeCachedUpdate(update, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(update)

        val installerCalls = AtomicInteger(0)
        val validatorCalls = AtomicInteger(0)
        val downloaderCalls = AtomicInteger(0)
        UpdateRuntime.apkValidator = { _, _, _ -> validatorCalls.incrementAndGet(); ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installerCalls.incrementAndGet()
            onCreated(89)
            89
        }
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            downloaderCalls.incrementAndGet()
            error("sem rede no teste")
        }

        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val lockReleased = CountDownLatch(1)
        val called = CountDownLatch(1)
        val dispatched = AtomicReference<Job?>(null)
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val locker = Thread {
            try {
                UpdateRuntime.withScopeLockForTest {
                    lockAcquired.countDown()
                    releaseLock.await(5, TimeUnit.SECONDS)
                    UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L)
                }
            } finally {
                lockReleased.countDown()
            }
        }
        try {
            locker.start()
            assertTrue(lockAcquired.await(5, TimeUnit.SECONDS))

            val uiJob = uiScope.launch {
                dispatched.set(UpdateRuntime.startUpdateIfShownFromUi(app, update))
                called.countDown()
            }
            assertTrue(called.await(5, TimeUnit.SECONDS))
            uiScope.cancel()
            val uiDeadline = System.currentTimeMillis() + 5_000L
            while (!uiJob.isCompleted && System.currentTimeMillis() < uiDeadline) Thread.sleep(5)
            assertTrue(uiJob.isCompleted)

            releaseLock.countDown()
            assertTrue(lockReleased.await(5, TimeUnit.SECONDS))

            val runtimeJob = dispatched.get()
            assertNotNull(runtimeJob)
            val jobDeadline = System.currentTimeMillis() + 5_000L
            while (!runtimeJob!!.isCompleted && System.currentTimeMillis() < jobDeadline) Thread.sleep(5)
            assertTrue("trabalho no escopo do runtime deve concluir", runtimeJob.isCompleted)

            assertEquals("versão retirada sob scopeLock não pode iniciar", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertEquals(0, installerCalls.get())
            assertEquals(0, validatorCalls.get())
            assertEquals(0, downloaderCalls.get())
        } finally {
            releaseLock.countDown()
            uiScope.cancel()
            locker.join(5_000L)
        }
    }

    @Test(timeout = 30_000)
    fun `replacing offer with higher version deletes orphan apk while keeping active awaiting confirmation session apk`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val (apk6, sha6) = writeCachedApk(6, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 6))
        val (apk7, sha7) = writeCachedApk(7, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 7))
        val (apk8, sha8) = writeCachedApk(8, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 8))
        val (apk9, sha9) = writeCachedApk(9, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 9))
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha6)
        val v7 = sampleUpdate(versionCode = 7, sha256 = sha7)
        val v8 = sampleUpdate(versionCode = 8, sha256 = sha8)
        val v9 = sampleUpdate(versionCode = 9, sha256 = sha9)
        val v10 = sampleUpdate(versionCode = 10, sha256 = "c".repeat(64))

        // 1) Tela em Available(6), cache em 7 -> chega 8 (maior) -> 6.apk e 7.apk saem, 8.apk fica.
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeCachedUpdate(v7, 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v8, manifestIssuedAt = 3_000L))
        assertFalse("6.apk substituído por versão maior deve sair", apk6.exists())
        assertFalse("7.apk do cache substituído por versão maior deve sair", apk7.exists())
        assertTrue("8.apk atual deve ficar", apk8.exists())
        assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)

        // 2) Consulta manual trocando 8 por 9 (maior) também apaga 8.apk.
        UpdateRuntime.manifestReader = { ManifestReading(v9, 4_000L) }
        UpdateRuntime.checkForUpdates(app)
        val settled = awaitState { it == UpdateCheckState.Available(v9) }
        assertEquals(UpdateCheckState.Available(v9), settled)
        assertFalse("8.apk substituído na consulta manual deve sair", apk8.exists())
        assertTrue("9.apk atual deve ficar", apk9.exists())

        // 3) Sessão ativa em AwaitingConfirmation(9): chegada de 10 mantém 9.apk intacto.
        UpdateRuntime.setAwaitingInstallForTest(v9, sessionId = 90)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v10, manifestIssuedAt = 5_000L))
        assertEquals(UpdateCheckState.AwaitingConfirmation(v9), UpdateRuntime.state.value)
        assertTrue("APK da sessão ativa não pode ser apagado ao chegar versão maior", apk9.exists())
    }

    @Test(timeout = 30_000)
    fun `ensureStartupCleanup keeps cached valid future apk and deletes orphan future apks and expired persisted session`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val (apk6, _) = writeCachedApk(6, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 6))
        val (apk7, sha7) = writeCachedApk(7, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 7))
        val (apk8, sha8) = writeCachedApk(8, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 8))
        val valid7 = sampleUpdate(versionCode = 7, sha256 = sha7)
        val expired8 = sampleUpdate(versionCode = 8, sha256 = sha8).copy(expiresAt = nowMs - 1_000L)
        val abandoned = mutableListOf<Int>()
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }

        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(valid7, 2_000L)
        ActiveInstallSessionStore.save(app, sessionId = 88, update = expired8, createdAtMs = nowMs - 60_000L)

        UpdateRuntime.ensureStartupCleanup(app)

        assertFalse("6.apk órfão deve ser apagado", apk6.exists())
        assertTrue("7.apk válido em cache deve ser mantido", apk7.exists())
        assertFalse("8.apk de sessão expirada deve ser apagado", apk8.exists())
        assertEquals(listOf(88), abandoned)
        assertNull("sessão expirada deve ser limpa", ActiveInstallSessionStore.read(app))
        assertEquals(UpdateCheckState.Available(valid7), UpdateRuntime.state.value)

        // Controle: sessão persistida viva após morte do processo é abandonada (sem pendingConfirmIntent),
        // limpa do disco e volta para Available(live9) preservando 9.apk quando não há oferta válida no cache.
        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(null)
        val (apk9, sha9) = writeCachedApk(9, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 9))
        val live9 = sampleUpdate(versionCode = 9, sha256 = sha9)
        val realSession = UpdateInstaller.install(app, apk9, expectedVersionCode = 9)
        ActiveInstallSessionStore.save(app, sessionId = realSession, update = live9, createdAtMs = nowMs)
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }

        UpdateRuntime.ensureStartupCleanup(app)

        assertEquals(UpdateCheckState.Available(live9), UpdateRuntime.state.value)
        assertEquals(live9, UpdateRuntime.availableBannerUpdate.value)
        assertTrue("APK da sessão viva abandonada deve ser mantido", apk9.exists())
        assertNull("sessão órfã deve ser limpa após morte do processo", ActiveInstallSessionStore.read(app))
        assertNull(
            "sessão órfã deve ser abandonada no PackageInstaller",
            app.packageManager.packageInstaller.getSessionInfo(realSession),
        )

        // Controle 2: sessão persistida viva de v9 com v10 válida no cache abandona v9, apaga 9.apk,
        // mantém 10.apk e promove Available(v10) em vez de voltar para a oferta mais velha.
        val (apk10, sha10) = writeCachedApk(10, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 10))
        val v10 = sampleUpdate(versionCode = 10, sha256 = sha10)
        val realSessionWithCache = UpdateInstaller.install(app, apk9, expectedVersionCode = 9)
        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v10, 3_000L)
        ActiveInstallSessionStore.save(app, sessionId = realSessionWithCache, update = live9, createdAtMs = nowMs)
        UpdateRuntime.resetForTest()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }

        UpdateRuntime.ensureStartupCleanup(app)

        assertEquals(UpdateCheckState.Available(v10), UpdateRuntime.state.value)
        assertEquals(v10, UpdateRuntime.availableBannerUpdate.value)
        assertFalse("9.apk da sessão substituída por v10 deve ser apagado", apk9.exists())
        assertTrue("10.apk válido em cache deve ser mantido", apk10.exists())
        assertNull("sessão órfã de v9 deve ser limpa", ActiveInstallSessionStore.read(app))
        assertNull(
            "sessão órfã de v9 deve ser abandonada no PackageInstaller",
            app.packageManager.packageInstaller.getSessionInfo(realSessionWithCache),
        )
    }

    @Test(timeout = 30_000)
    fun `hydrateCachedUpdate clears expired offer state across Available InstallFailed AwaitingConfirmation and NeedsPermission and deletes apk`() {
        val states = listOf(
            "Available" to { u: VerifiedUpdate -> UpdateRuntime.setAvailableUpdateForTest(u) },
            "InstallFailed" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, u)
            },
            "AwaitingConfirmation" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setAwaitingInstallForTest(u, sessionId = 44)
            },
            "NeedsPermission" to { u: VerifiedUpdate ->
                UpdateRuntime.canInstallChecker = { false }
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.startUpdate(app, u)
            },
        )
        for ((label, setupState) in states) {
            UpdateRuntime.resetForTest()
            UpdateCleanup.updatesDir(app).deleteRecursively()
            app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit()
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            UpdateRuntime.canInstallChecker = { true }
            val abandoned = mutableListOf<Int>()
            UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }

            val (apk6, sha6) = writeCachedApk(6, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 6))
            val valid6 = sampleUpdate(versionCode = 6, sha256 = sha6).copy(expiresAt = nowMs + 10_000L)
            SharedPrefsUpdateCheckStore(app).writeCachedUpdate(valid6, 2_000L)
            setupState(valid6)

            // Avança relógio até vencer e executa hidratação (com cache expirado).
            UpdateRuntime.clockMillis = { valid6.expiresAt }
            UpdateRuntime.ensureStartupCleanup(app)

            assertEquals("$label expirado deve ir para Failed(EXPIRED)", UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
            assertNull("$label expirado deve limpar banner", UpdateRuntime.availableBannerUpdate.value)
            assertNull("$label expirado deve limpar cache", SharedPrefsUpdateCheckStore(app).readCachedUpdate())
            assertFalse("$label expirado deve apagar APK", apk6.exists())
            if (label == "AwaitingConfirmation") {
                assertEquals(listOf(44), abandoned)
            }

            // Também limpa se o cache já estiver ausente (null) enquanto o estado vencido ficou na tela.
            UpdateRuntime.resetForTest()
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            UpdateRuntime.canInstallChecker = { true }
            setupState(valid6)
            UpdateRuntime.clockMillis = { valid6.expiresAt }
            UpdateRuntime.ensureStartupCleanup(app)
            assertEquals("$label expirado sem cache deve ir para Failed(EXPIRED)", UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        }
    }

    @Test(timeout = 30_000)
    fun `executeStartupTasks offline or in cooldown clears expired offer state across Available InstallFailed AwaitingConfirmation and NeedsPermission`() =
        runBlocking {
            val states = listOf(
                "Available" to { u: VerifiedUpdate -> UpdateRuntime.setAvailableUpdateForTest(u) },
                "InstallFailed" to { u: VerifiedUpdate ->
                    UpdateRuntime.setAvailableUpdateForTest(u)
                    UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, u)
                },
                "AwaitingConfirmation" to { u: VerifiedUpdate ->
                    UpdateRuntime.setAvailableUpdateForTest(u)
                    UpdateRuntime.setAwaitingInstallForTest(u, sessionId = 45)
                },
                "NeedsPermission" to { u: VerifiedUpdate ->
                    UpdateRuntime.canInstallChecker = { false }
                    UpdateRuntime.setAvailableUpdateForTest(u)
                    UpdateRuntime.startUpdate(app, u)
                },
            )
            for (cooldownMode in listOf(false, true)) {
                for ((label, setupState) in states) {
                    UpdateRuntime.resetForTest()
                    UpdateCleanup.updatesDir(app).deleteRecursively()
                    app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().clear().commit()
                    UpdateRuntime.configProvider = { testConfig }
                    UpdateRuntime.clockMillis = { nowMs }
                    UpdateRuntime.installedVersionCodeProvider = { 5 }
                    UpdateRuntime.canInstallChecker = { true }
                    val abandoned = mutableListOf<Int>()
                    UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }

                    val (apk6, sha6) = writeCachedApk(6, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 6))
                    val valid6 = sampleUpdate(versionCode = 6, sha256 = sha6).copy(expiresAt = nowMs + 10_000L)
                    val store = SharedPrefsUpdateCheckStore(app)
                    store.writeCachedUpdate(valid6, 2_000L)
                    setupState(valid6)
                    if (cooldownMode) {
                        store.writeLastCheckMs(valid6.expiresAt - 60_000L)
                        UpdateRuntime.manifestFetcher = { throw IOException("não deveria consultar no cooldown") }
                        UpdateRuntime.clockMillis = { valid6.expiresAt }
                    } else {
                        // No modo offline, a oferta ainda vale em hydrateCachedUpdate e vence antes do retorno com falha de rede,
                        // exercitando diretamente o ramo else de executeStartupTasks.
                        UpdateRuntime.clockMillis = { nowMs }
                        UpdateRuntime.manifestFetcher = {
                            UpdateRuntime.clockMillis = { valid6.expiresAt }
                            throw IOException("offline")
                        }
                    }

                    UpdateRuntime.runStartupTasks(app)

                    val mode = if (cooldownMode) "cooldown" else "offline"
                    assertEquals("$label ($mode) expirado deve ir para Failed(EXPIRED)", UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
                    assertNull("$label ($mode) deve limpar banner", UpdateRuntime.availableBannerUpdate.value)
                    assertFalse("$label ($mode) deve apagar APK", apk6.exists())
                    if (label == "AwaitingConfirmation") {
                        assertEquals(listOf(45), abandoned)
                    }
                }
            }
        }

    @Test(timeout = 30_000)
    fun `persisted session failure after process death clears refetch apk cache and persisted session while cancelled preserves apk`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val (apk6, sha6) = writeCachedApk(6, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 6))
        val update = sampleUpdate(versionCode = 6, sha256 = sha6)
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeCachedUpdate(update, 2_000L)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(77)
            77
        }
        UpdateRuntime.startUpdate(app, update)
        assertEquals(UpdateCheckState.AwaitingConfirmation(update), awaitState { it is UpdateCheckState.AwaitingConfirmation })
        assertEquals(77, ActiveInstallSessionStore.read(app)?.sessionId)

        // Morte do processo -> CANCELLED preserva APK e cache, mas limpa sessão persistida.
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        UpdateRuntime.canInstallChecker = { true }
        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 77)
            },
        )
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, update), UpdateRuntime.state.value)
        assertNull(ActiveInstallSessionStore.read(app))
        assertTrue("CANCELLED deve preservar APK", apk6.exists())
        assertEquals(update, store.readCachedUpdate())

        // Nova sessão -> morte do processo -> INSTALL_INCOMPATIBLE limpa APK, cache e sessão persistida.
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(78)
            78
        }
        UpdateRuntime.startUpdate(app, update)
        assertEquals(UpdateCheckState.AwaitingConfirmation(update), awaitState { it is UpdateCheckState.AwaitingConfirmation })
        assertEquals(78, ActiveInstallSessionStore.read(app)?.sessionId)

        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        UpdateRuntime.canInstallChecker = { true }
        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 78)
            },
        )
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_INCOMPATIBLE, update), UpdateRuntime.state.value)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse("INSTALL_INCOMPATIBLE deve apagar APK", apk6.exists())
        assertNull("INSTALL_INCOMPATIBLE deve limpar cache", store.readCachedUpdate())
    }

    @Test(timeout = 30_000)
    fun `pending user action respects K4e for live lower session with newer cached offer and shows cached offer when restored session is obsolete or withdrawn`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val store = SharedPrefsUpdateCheckStore(app)
        val abandoned = mutableListOf<Int>()
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.ensureStartupCleanup(app)

        val (apk5, sha5) = writeCachedApk(5, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 5))
        val (apk6, sha6) = writeCachedApk(6, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 6))
        val (apk7, sha7) = writeCachedApk(7, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 7))
        val v5 = sampleUpdate(versionCode = 5, sha256 = sha5)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha6)
        val v7 = sampleUpdate(versionCode = 7, sha256 = sha7)

        // (a) Sessão viva v6 (stamp 2_000L) com v7 (stamp 3_000L) no cache: K4e preserva a sessão em confirmação.
        store.writeCachedUpdate(v6, 2_000L)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 60)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(3_000L, store.readMaxManifestIssuedAt())

        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(60, Intent("test.confirm.60"), launchedFromReceiver = false),
        )
        assertEquals("K4e deve preservar AwaitingConfirmation(v6)", UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertTrue("sessão viva v6 não deve ser abandonada: $abandoned", abandoned.isEmpty())
        assertTrue("APK da sessão viva v6 deve permanecer", apk6.exists())
        assertTrue("confirmIntent da sessão viva v6 deve ficar guardado", UpdateRuntime.hasPendingConfirmationForTest())

        // (b1) Sessão restaurada retirada v6 (stamp 2_000L < watermark 3_000L) com v7 válida no cache:
        // abandona v6, apaga 6.apk, preserva v7 e mostra Available(v7) em vez de UpToDate.
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        assertTrue(apk6.exists())
        // Grava o carimbo da v6 apenas em notificação para que offerIssuedAtLocked(v6) devolva 2_000L sem sobrescrever v7 no cache.
        store.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
        ActiveInstallSessionStore.save(app, sessionId = 61, update = v6, createdAtMs = nowMs)

        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 61)
                putExtra(Intent.EXTRA_INTENT, Intent("test.confirm.61"))
            },
        )
        assertEquals(listOf(61), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertTrue("7.apk válido em cache deve permanecer", apk7.exists())
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)

        // (b2) Sessão restaurada obsoleta v5 (<= installed 5) com v7 válida no cache:
        // abandona v5, apaga 5.apk, preserva v7 e mostra Available(v7) em vez de UpToDate.
        abandoned.clear()
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        ActiveInstallSessionStore.save(app, sessionId = 55, update = v5, createdAtMs = nowMs)

        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 55)
                putExtra(Intent.EXTRA_INTENT, Intent("test.confirm.55"))
            },
        )
        assertEquals(listOf(55), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse("5.apk obsoleto deve ser apagado", apk5.exists())
        assertTrue("7.apk válido em cache deve permanecer", apk7.exists())
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)

        // (c) Sessão restaurada retirada com cache da própria versão (sem outra oferta válida) -> limpa tudo e mostra UpToDate.
        abandoned.clear()
        val (apk8, sha8) = writeCachedApk(8, byteArrayOf(0x50, 0x4B, 0x03, 0x04, 8))
        val v8 = sampleUpdate(versionCode = 8, sha256 = sha8)
        store.writeCachedUpdate(v8, 4_000L)
        assertTrue(store.admitManifestIssuedAt(5_000L))
        ActiveInstallSessionStore.save(app, sessionId = 81, update = v8, createdAtMs = nowMs)
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }

        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 81)
                putExtra(Intent.EXTRA_INTENT, Intent("test.confirm.81"))
            },
        )
        assertEquals(listOf(81), abandoned)
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(store.readCachedUpdate())
        assertFalse("8.apk retirado deve ser apagado", apk8.exists())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)

        // Validação de ActiveInstallSessionStore.save(): entrada inválida limpa sessão anterior em vez de gravar lixo.
        ActiveInstallSessionStore.save(app, sessionId = 90, update = v7, createdAtMs = nowMs)
        assertNotNull(ActiveInstallSessionStore.read(app))
        ActiveInstallSessionStore.save(app, sessionId = 90, update = v7.copy(downloadUrl = "http://insecure.test/a.apk"), createdAtMs = nowMs)
        assertNull(ActiveInstallSessionStore.read(app))
        ActiveInstallSessionStore.save(app, sessionId = 90, update = v7, createdAtMs = nowMs)
        ActiveInstallSessionStore.save(app, sessionId = 90, update = v7.copy(sha256 = "INVALID"), createdAtMs = nowMs)
        assertNull(ActiveInstallSessionStore.read(app))
    }
}
