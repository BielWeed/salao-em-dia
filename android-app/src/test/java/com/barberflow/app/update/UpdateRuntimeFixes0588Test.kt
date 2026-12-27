package com.barberflow.app.update

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateRuntimeFixes0588Test {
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
        resetTestEnvironment()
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

    private fun resetTestEnvironment() {
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
    }

    private fun apkPayload(tag: Int): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, tag.toByte())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun sampleUpdate(
        versionCode: Int,
        sha256: String,
        expiresAt: Long = nowMs + 86_400_000L,
    ) = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = sha256,
        expiresAt = expiresAt,
    )

    private fun writeApk(versionCode: Int, bytes: ByteArray = apkPayload(versionCode)): Pair<File, String> {
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val file = File(dir, "$versionCode.apk").apply { writeBytes(bytes) }
        return file to sha256Hex(bytes)
    }

    private fun runAndDrainMain(block: suspend () -> Unit) {
        val error = AtomicReference<Throwable?>(null)
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val job = uiScope.launch {
            try {
                block()
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            val timedOut = !job.isCompleted
            job.cancel()
            assertFalse("corrotina UI deve concluir dentro do prazo", timedOut)
            error.get()?.let { throw it }
        } finally {
            uiScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `offer withdrawn during download aborts before apkInstaller deletes apk and becomes UpToDate`() {
        val apk6Bytes = apkPayload(6)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha256Hex(apk6Bytes))
        val store = SharedPrefsUpdateCheckStore(app)
        val installCalls = AtomicInteger(0)
        val updatesDir = UpdateCleanup.updatesDir(app)

        // Grava o carimbo apenas no cache (sem passar por hydrate/accept), cobrindo também o rememberOfferStamp pré-download.
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        store.writePendingPermissionReturn(v6.versionCode, nowMs)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk.part").writeBytes(byteArrayOf(1, 2, 3))
            val downloaded = File(dir, "${target.versionCode}.apk").apply { writeBytes(apk6Bytes) }
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
            downloaded
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(61)
            61
        }

        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()

        assertEquals("apkInstaller não deve ser chamado para oferta retirada", 0, installCalls.get())
        assertTrue("nenhuma sessão do PackageInstaller pode ser criada", app.packageManager.packageInstaller.mySessions.isEmpty())
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse("6.apk retirado deve ser apagado", File(updatesDir, "6.apk").exists())
        assertFalse("6.apk.part retirado deve ser apagado", File(updatesDir, "6.apk.part").exists())
        assertEquals(3_000L, store.readMaxManifestIssuedAt())
        assertNull(store.readCachedUpdate())
        assertNull(store.readPendingPermissionReturn())
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test(timeout = 30_000)
    fun `offer replaced by newer cached offer during download aborts withdrawn install and transitions to Available of new offer`() {
        val apk6Bytes = apkPayload(6)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha256Hex(apk6Bytes))
        val (apk7, sha7) = writeApk(7)
        val v7 = sampleUpdate(versionCode = 7, sha256 = sha7)
        val store = SharedPrefsUpdateCheckStore(app)
        val installedVersions = CopyOnWriteArrayList<Int>()
        val updatesDir = UpdateCleanup.updatesDir(app)

        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            dir.mkdirs()
            val downloaded = File(dir, "${target.versionCode}.apk").apply { writeBytes(apk6Bytes) }
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
            downloaded
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, expectedVersionCode, _, onCreated ->
            installedVersions.add(expectedVersionCode)
            onCreated(70 + expectedVersionCode)
            70 + expectedVersionCode
        }

        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()

        assertTrue("v6 retirada não pode chegar ao apkInstaller", installedVersions.isEmpty())
        assertNull(ActiveInstallSessionStore.read(app))
        assertFalse("6.apk retirado deve ser apagado", File(updatesDir, "6.apk").exists())
        assertTrue("7.apk válido em cache deve permanecer", apk7.exists())
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)

        // Controle: após a transição, iniciar a v7 continua funcionando normalmente.
        UpdateRuntime.startUpdate(app, v7)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(listOf(7), installedVersions.toList())
        assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
    }

    @Test(timeout = 30_000)
    fun `offer withdrawn and then republished with higher stamp during download still installs normally`() {
        val apk6Bytes = apkPayload(6)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha256Hex(apk6Bytes))
        val store = SharedPrefsUpdateCheckStore(app)
        val installCalls = AtomicInteger(0)
        val apk6 = File(UpdateCleanup.updatesDir(app), "6.apk")

        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            dir.mkdirs()
            val downloaded = File(dir, "${target.versionCode}.apk").apply { writeBytes(apk6Bytes) }
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 4_000L))
            downloaded
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(62)
            62
        }

        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()

        assertEquals(1, installCalls.get())
        assertTrue(apk6.exists())
        assertEquals(4_000L, store.readMaxManifestIssuedAt())
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
    }

    @Test(timeout = 30_000)
    fun `unstamped offer proceeds when watermark rises while stamped cached offer withdrawn during validation aborts`() {
        val apk6Bytes = apkPayload(6)
        val sha6 = sha256Hex(apk6Bytes)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha6)
        val store = SharedPrefsUpdateCheckStore(app)
        val installCalls = AtomicInteger(0)

        // Subcaso 1: oferta sem carimbo (0L) não é abortada falsamente quando a marca d'água sobe.
        store.writeCachedUpdate(v6, ManifestReading.UNKNOWN_ISSUED_AT)
        assertTrue(store.admitManifestIssuedAt(3_000L))
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            dir.mkdirs()
            File(dir, "${target.versionCode}.apk").apply { writeBytes(apk6Bytes) }
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(63)
            63
        }
        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(1, installCalls.get())
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)

        // Subcaso 2: APK já em cache (pula downloader) retirado durante apkValidator aborta antes de apkInstaller.
        resetTestEnvironment()
        installCalls.set(0)
        val (cachedApk6, _) = writeApk(6, apk6Bytes)
        val store2 = SharedPrefsUpdateCheckStore(app)
        store2.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            throw AssertionError("downloader não deve ser chamado com 6.apk íntegro em cache")
        }
        UpdateRuntime.apkValidator = { _, _, _ ->
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
            ApkValidationResult.Valid
        }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(64)
            64
        }
        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(0, installCalls.get())
        assertFalse("6.apk retirado durante validação deve ser apagado", cachedApk6.exists())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
    }

    @Test(timeout = 30_000)
    fun `offer withdrawn while cached replacement expires before install becomes UpToDate`() {
        val apk6Bytes = apkPayload(6)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha256Hex(apk6Bytes), expiresAt = nowMs + 86_400_000L)
        val v7 = sampleUpdate(versionCode = 7, sha256 = sha256Hex(apkPayload(7)), expiresAt = nowMs + 5_000L)
        val store = SharedPrefsUpdateCheckStore(app)
        val installCalls = AtomicInteger(0)
        val apk6 = File(UpdateCleanup.updatesDir(app), "6.apk")

        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkDownloader = { dir, target, _, _ ->
            dir.mkdirs()
            val downloaded = File(dir, "${target.versionCode}.apk").apply { writeBytes(apk6Bytes) }
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
            UpdateRuntime.clockMillis = { v7.expiresAt }
            downloaded
        }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(65)
            65
        }

        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()

        assertEquals(0, installCalls.get())
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test(timeout = 30_000)
    fun `onResumeInUpdatePanel immediately expires Available InstallFailed and NeedsPermission`() {
        val scenarios = listOf(
            "Available" to { u: VerifiedUpdate -> UpdateRuntime.setAvailableUpdateForTest(u) },
            "InstallFailed(INSTALL_CANCELLED)" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, u)
            },
            "InstallFailed(INSTALL_FAILED)" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_FAILED, u)
            },
            "NeedsPermission" to { u: VerifiedUpdate ->
                UpdateRuntime.canInstallChecker = { false }
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.startUpdate(app, u)
            },
        )
        for ((label, enterState) in scenarios) {
            resetTestEnvironment()
            val (apk6, sha6) = writeApk(6)
            val v6 = sampleUpdate(versionCode = 6, sha256 = sha6, expiresAt = nowMs + 10_000L)
            val store = SharedPrefsUpdateCheckStore(app)
            store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
            store.writePendingPermissionReturn(v6.versionCode, nowMs)
            enterState(v6)

            UpdateRuntime.clockMillis = { v6.expiresAt }
            UpdateRuntime.onResumeInUpdatePanel(app)

            assertEquals("$label vencido deve virar Failed(EXPIRED)", UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
            assertNull("$label vencido deve limpar banner", UpdateRuntime.availableBannerUpdate.value)
            assertNull("$label vencido deve limpar cache", store.readCachedUpdate())
            assertNull("$label vencido deve limpar pendingPermissionReturn", store.readPendingPermissionReturn())
            assertFalse("$label vencido deve apagar 6.apk", apk6.exists())
        }

        // Available vencida sem cache (somente em memória) também expira imediatamente no ON_RESUME.
        resetTestEnvironment()
        val (apk6NoCache, sha6NoCache) = writeApk(6)
        val v6NoCache = sampleUpdate(versionCode = 6, sha256 = sha6NoCache, expiresAt = nowMs + 10_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6NoCache)
        UpdateRuntime.clockMillis = { v6NoCache.expiresAt }
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertFalse(apk6NoCache.exists())
    }

    @Test(timeout = 30_000)
    fun `onResumeInUpdatePanelFromUi expires Available and InstallFailed while keeping valid offer intact`() {
        val (apk6, sha6) = writeApk(6)
        val v6 = sampleUpdate(versionCode = 6, sha256 = sha6, expiresAt = nowMs + 10_000L)
        val store = SharedPrefsUpdateCheckStore(app)
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)

        // Controle: 1 ms antes do vencimento permanece Available com APK intacto.
        UpdateRuntime.clockMillis = { v6.expiresAt - 1L }
        val validEpoch = UpdateRuntime.markPanelResumed()
        runAndDrainMain { UpdateRuntime.onResumeInUpdatePanelFromUi(app, validEpoch) }
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
        assertTrue(apk6.exists())

        // No instante exato do vencimento expira imediatamente.
        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.clockMillis = { v6.expiresAt }
        val expiredEpoch = UpdateRuntime.markPanelResumed()
        runAndDrainMain { UpdateRuntime.onResumeInUpdatePanelFromUi(app, expiredEpoch) }
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse(apk6.exists())

        // Também expira InstallFailed via caminho *FromUi.
        resetTestEnvironment()
        val (apk7, sha7) = writeApk(7)
        val v7 = sampleUpdate(versionCode = 7, sha256 = sha7, expiresAt = nowMs + 10_000L)
        val store2 = SharedPrefsUpdateCheckStore(app)
        store2.writeCachedUpdate(v7, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, v7)
        UpdateRuntime.clockMillis = { v7.expiresAt }
        val failedEpoch = UpdateRuntime.markPanelResumed()
        runAndDrainMain { UpdateRuntime.onResumeInUpdatePanelFromUi(app, failedEpoch) }
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store2.readCachedUpdate())
        assertFalse(apk7.exists())
    }
}
