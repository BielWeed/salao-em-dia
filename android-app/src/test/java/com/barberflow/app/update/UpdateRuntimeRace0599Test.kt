package com.barberflow.app.update

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
class UpdateRuntimeRace0599Test {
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
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        drainStartedActivities()
    }

    private fun resetEnvironment() {
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, android.content.Context.MODE_PRIVATE)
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
            // descarta intents anteriores para isolar o cenário
        }
    }

    private fun apkBytes(tag: Int): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, tag.toByte())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun sampleUpdate(
        versionCode: Int,
        sha256: String = sha256Hex(apkBytes(versionCode)),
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

    private fun assertScopeLockIsFree(label: String) {
        val acquired = AtomicBoolean(false)
        val errorRef = AtomicReference<Throwable?>(null)
        val probe = Thread {
            try {
                UpdateRuntime.withScopeLockForTest { acquired.set(true) }
            } catch (error: Throwable) {
                errorRef.set(error)
            }
        }.apply { isDaemon = true }
        probe.start()
        probe.join(5_000L)
        assertFalse("$label não pode bloquear scopeLock", probe.isAlive)
        assertNull("$label não deve gerar erro no probe", errorRef.get())
        assertTrue("$label deve rodar fora de scopeLock", acquired.get())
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
    fun `worker failure respects withdrawal replacement expiration and preserves apk for retryable errors`() {
        try {
            // (a) apkValidator falha após retirada: vira UpToDate sem InstallFailed.
            val (apk6a, v6a) = writeCachedApk(6)
            val store = SharedPrefsUpdateCheckStore(app)
            store.writeCachedUpdate(v6a, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6a)
            UpdateRuntime.apkValidator = { _, _, _ ->
                assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
                ApkValidationResult.Invalid(ApkValidationError.PACKAGE_MISMATCH)
            }
            UpdateRuntime.startUpdate(app, v6a)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertNull(UpdateRuntime.availableBannerUpdate.value)
            assertNull(store.readCachedUpdate())
            assertFalse("6.apk retirado deve ser apagado", apk6a.exists())

            // (b) Download lança NETWORK_ERROR após substituição por v7: vira Available(v7).
            resetEnvironment()
            val (apk6b, v6b) = writeCachedApk(6)
            val (apk7b, v7b) = writeCachedApk(7)
            apk6b.delete()
            val storeB = SharedPrefsUpdateCheckStore(app)
            storeB.writeCachedUpdate(v6b, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6b)
            UpdateRuntime.apkDownloader = { _, _, _, _ ->
                assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7b, manifestIssuedAt = 3_000L))
                throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "offline")
            }
            UpdateRuntime.startUpdate(app, v6b)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.Available(v7b), UpdateRuntime.state.value)
            assertEquals(v7b, UpdateRuntime.availableBannerUpdate.value)
            assertFalse(apk6b.exists())
            assertTrue("7.apk substituto deve permanecer", apk7b.exists())

            // (c) DOWNLOAD_NETWORK sem retirada/expiração preserva APK e cache.
            resetEnvironment()
            val (apk6c, v6c) = writeCachedApk(6)
            val storeC = SharedPrefsUpdateCheckStore(app)
            storeC.writeCachedUpdate(v6c, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6c)
            // Força download mesmo com arquivo em cache adulterando apenas o retorno do downloader.
            val staleBytes = apkBytes(6)
            apk6c.writeBytes(byteArrayOf(0x01, 0x02))
            UpdateRuntime.apkDownloader = { dir, target, _, _ ->
                dir.mkdirs()
                File(dir, "${target.versionCode}.apk").writeBytes(staleBytes)
                throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "sem rede")
            }
            UpdateRuntime.startUpdate(app, v6c)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.DOWNLOAD_NETWORK, v6c), UpdateRuntime.state.value)
            assertTrue("DOWNLOAD_NETWORK não deve apagar APK quando não há retirada", apk6c.exists())
            assertEquals(v6c, storeC.readCachedUpdate())

            // (d) STORAGE_FULL no instalador abandona sessão fora de scopeLock e preserva APK/cache.
            resetEnvironment()
            val (apk6d, v6d) = writeCachedApk(6)
            val storeD = SharedPrefsUpdateCheckStore(app)
            val abandonedD = Collections.synchronizedList(mutableListOf<Int>())
            storeD.writeCachedUpdate(v6d, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6d)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedD += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
                onCreated(71)
                throw IOException("no space left on device")
            }
            UpdateRuntime.startUpdate(app, v6d)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(listOf(71), abandonedD)
            assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.STORAGE_FULL, v6d), UpdateRuntime.state.value)
            assertTrue("STORAGE_FULL não deve apagar APK quando não há retirada", apk6d.exists())
            assertEquals(v6d, storeD.readCachedUpdate())

            // (e) Falha no instalador após expiração abandona sessão fora de scopeLock e vira EXPIRED.
            resetEnvironment()
            val (apk6e, v6e) = writeCachedApk(6)
            val storeE = SharedPrefsUpdateCheckStore(app)
            val abandonedE = Collections.synchronizedList(mutableListOf<Int>())
            storeE.writeCachedUpdate(v6e, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6e)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedE += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
                onCreated(72)
                UpdateRuntime.clockMillis = { v6e.expiresAt }
                throw IOException("boom")
            }
            UpdateRuntime.startUpdate(app, v6e)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(listOf(72), abandonedE)
            assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
            assertFalse(apk6e.exists())
            assertNull(storeE.readCachedUpdate())
        } finally {
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `integrity failure in worker handles replacement and preserves normal refetch cleanup`() {
        try {
            // (a) SHA inválido após substituição por v7 vira Available(v7) e apaga 6.apk.
            val (apk6, v6) = writeCachedApk(6)
            val (apk7, v7) = writeCachedApk(7)
            apk6.delete()
            val store = SharedPrefsUpdateCheckStore(app)
            store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.apkDownloader = { dir, target, _, _ ->
                dir.mkdirs()
                val badApk = File(dir, "${target.versionCode}.apk").apply {
                    writeBytes(byteArrayOf(0x50, 0x4B, 0x09, 0x09))
                }
                assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
                badApk
            }
            UpdateRuntime.startUpdate(app, v6)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
            assertFalse(apk6.exists())
            assertTrue(apk7.exists())

            // (b) Sem retirada/expiração, INTEGRITY_FAILED apaga APK e limpa cache.
            resetEnvironment()
            val (apk6b, v6b) = writeCachedApk(6)
            apk6b.delete()
            val storeB = SharedPrefsUpdateCheckStore(app)
            storeB.writeCachedUpdate(v6b, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6b)
            UpdateRuntime.apkDownloader = { dir, target, _, _ ->
                dir.mkdirs()
                File(dir, "${target.versionCode}.apk").apply {
                    writeBytes(byteArrayOf(0x50, 0x4B, 0x09, 0x09))
                }
            }
            UpdateRuntime.startUpdate(app, v6b)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INTEGRITY_FAILED, v6b), UpdateRuntime.state.value)
            assertFalse(apk6b.exists())
            assertNull(storeB.readCachedUpdate())
        } finally {
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `missing install permission checks withdrawal replacement and expiration outside scopeLock`() {
        try {
            // (a) Retirada enquanto canInstallChecker roda fora de scopeLock -> UpToDate.
            val (apk6a, v6a) = writeCachedApk(6)
            val storeA = SharedPrefsUpdateCheckStore(app)
            storeA.writeCachedUpdate(v6a, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6a)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.canInstallChecker = {
                if (UpdateRuntime.state.value is UpdateCheckState.Verifying) {
                    assertScopeLockIsFree("canInstallChecker")
                    assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L))
                    false
                } else {
                    true
                }
            }
            UpdateRuntime.startUpdate(app, v6a)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertNull(UpdateRuntime.availableBannerUpdate.value)
            assertFalse(apk6a.exists())

            // (b) Substituição por v7 durante canInstallChecker -> Available(v7).
            resetEnvironment()
            val (apk6b, v6b) = writeCachedApk(6)
            val (apk7b, v7b) = writeCachedApk(7)
            SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v6b, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6b)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.canInstallChecker = {
                if (UpdateRuntime.state.value is UpdateCheckState.Verifying) {
                    assertScopeLockIsFree("canInstallChecker")
                    assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7b, manifestIssuedAt = 3_000L))
                    false
                } else {
                    true
                }
            }
            UpdateRuntime.startUpdate(app, v6b)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.Available(v7b), UpdateRuntime.state.value)
            assertFalse(apk6b.exists())
            assertTrue(apk7b.exists())

            // (c) Expiração durante canInstallChecker -> Failed(EXPIRED).
            resetEnvironment()
            val (apk6c, v6c) = writeCachedApk(6)
            SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v6c, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6c)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.canInstallChecker = {
                if (UpdateRuntime.state.value is UpdateCheckState.Verifying) {
                    UpdateRuntime.clockMillis = { v6c.expiresAt }
                    false
                } else {
                    true
                }
            }
            UpdateRuntime.startUpdate(app, v6c)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
            assertFalse(apk6c.exists())

            // (d) Controle: sem retirada/expiração, vira NeedsPermission e abandona sessão fora de scopeLock.
            resetEnvironment()
            val (_, v6d) = writeCachedApk(6)
            val abandonedD = Collections.synchronizedList(mutableListOf<Int>())
            SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v6d, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAwaitingInstallForTest(v6d, sessionId = 80)
            ActiveInstallSessionStore.save(app, sessionId = 80, update = v6d, createdAtMs = nowMs)
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedD += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.canInstallChecker = {
                if (UpdateRuntime.state.value is UpdateCheckState.Verifying) {
                    ActiveInstallSessionStore.save(app, sessionId = 81, update = v6d, createdAtMs = nowMs)
                    false
                } else {
                    true
                }
            }
            UpdateRuntime.startUpdate(app, v6d)
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.NeedsPermission(v6d), UpdateRuntime.state.value)
            assertEquals(listOf(80, 81), abandonedD)
        } finally {
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `hydrateCachedUpdate withdraws matching cached offer across states and preserves refetch error`() {
        val scenarios = listOf(
            "Available" to { u: VerifiedUpdate -> UpdateRuntime.setAvailableUpdateForTest(u) },
            "NeedsPermission" to { u: VerifiedUpdate ->
                UpdateRuntime.canInstallChecker = { false }
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.startUpdate(app, u)
            },
            "AwaitingConfirmation" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setAwaitingInstallForTest(u, sessionId = 84)
            },
            "InstallFailedRetryable" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.DOWNLOAD_NETWORK, u)
            },
            "InstallFailedRefetch" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_FAILED, u)
            },
        )
        try {
            for ((label, enterState) in scenarios) {
                resetEnvironment()
                val (apk6, v6) = writeCachedApk(6)
                val store = SharedPrefsUpdateCheckStore(app)
                val abandoned = Collections.synchronizedList(mutableListOf<Int>())
                UpdateRuntime.sessionAbandoner = { _, id ->
                    abandoned += id
                    assertScopeLockIsFree("sessionAbandoner")
                }
                store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
                store.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
                assertTrue(store.admitManifestIssuedAt(3_000L))
                enterState(v6)
                store.writePendingPermissionReturn(6, nowMs)

                UpdateRuntime.ensureStartupCleanup(app)

                assertNull("$label deve limpar cache retirado", store.readCachedUpdate())
                assertNull("$label deve limpar banner retirado", UpdateRuntime.availableBannerUpdate.value)
                assertNull("$label deve limpar pendingPermissionReturn", store.readPendingPermissionReturn())
                assertFalse("$label deve apagar 6.apk retirado", apk6.exists())
                assertTrue("$label deve limpar aviso retirado", store.isNotificationCleared())
                assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
                if (label == "InstallFailedRefetch") {
                    assertEquals(
                        UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v6),
                        UpdateRuntime.state.value,
                    )
                } else {
                    assertEquals("$label deve transicionar para UpToDate", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
                }
                if (label == "AwaitingConfirmation") {
                    assertEquals(listOf(84), abandoned)
                }
            }
        } finally {
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `hydrateCachedUpdate with null cache withdraws matching onScreen offer and preserves refetch error`() {
        val scenarios = listOf(
            "Available" to { u: VerifiedUpdate -> UpdateRuntime.setAvailableUpdateForTest(u) },
            "NeedsPermission" to { u: VerifiedUpdate ->
                UpdateRuntime.canInstallChecker = { false }
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.startUpdate(app, u)
            },
            "AwaitingConfirmation" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setAwaitingInstallForTest(u, sessionId = 85)
            },
            "InstallFailedRetryable" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.DOWNLOAD_NETWORK, u)
            },
            "InstallFailedRefetch" to { u: VerifiedUpdate ->
                UpdateRuntime.setAvailableUpdateForTest(u)
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_FAILED, u)
            },
        )
        try {
            for ((label, enterState) in scenarios) {
                resetEnvironment()
                val (apk6, v6) = writeCachedApk(6)
                val store = SharedPrefsUpdateCheckStore(app)
                val abandoned = Collections.synchronizedList(mutableListOf<Int>())
                UpdateRuntime.sessionAbandoner = { _, id ->
                    abandoned += id
                    assertScopeLockIsFree("sessionAbandoner")
                }
                // Cache nulo, carimbo conhecido apenas pelo aviso anterior e marca d'água maior.
                store.writeLastNotifiedVersionCode(6, manifestIssuedAt = 2_000L)
                assertTrue(store.admitManifestIssuedAt(3_000L))
                assertNull(store.readCachedUpdate())
                enterState(v6)
                store.writePendingPermissionReturn(6, nowMs)

                UpdateRuntime.ensureStartupCleanup(app)

                assertNull("$label deve limpar banner retirado", UpdateRuntime.availableBannerUpdate.value)
                assertNull("$label deve limpar pendingPermissionReturn", store.readPendingPermissionReturn())
                assertFalse("$label deve apagar 6.apk retirado", apk6.exists())
                assertTrue("$label deve limpar aviso retirado", store.isNotificationCleared())
                assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
                if (label == "InstallFailedRefetch") {
                    assertEquals(
                        UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v6),
                        UpdateRuntime.state.value,
                    )
                } else {
                    assertEquals("$label deve transicionar para UpToDate", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
                }
                if (label == "AwaitingConfirmation") {
                    assertEquals(listOf(85), abandoned)
                }
            }
        } finally {
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver pause waits settle delay so late failure aborted cancels reopen`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val v6 = sampleUpdate(versionCode = 6)
            UpdateRuntime.confirmResumeReopenDelayMs = 600L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 93)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(93, Intent("test.confirm.93"), launchedFromReceiver = true),
            )
            drainStartedActivities()
            UpdateRuntime.onPauseInUpdatePanel()

            val resumeEpoch = UpdateRuntime.markPanelResumed()
            val resumeJob = uiScope.launch {
                UpdateRuntime.onResumeInUpdatePanelFromUi(app, resumeEpoch)
            }
            Thread.sleep(30L)
            assertFalse("resume após pausa do receiver deve aguardar settle delay", resumeJob.isCompleted)
            assertNull("não pode reabrir antes do settle delay", shadowOf(app).nextStartedActivity)

            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(93, UpdateFailureReason.INSTALL_CANCELLED),
            )
            awaitJobsWithMainDrain(resumeJob)

            assertNull("broadcast de cancelamento tardio deve impedir reabertura", shadowOf(app).nextStartedActivity)
            assertEquals(
                UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, v6),
                UpdateRuntime.state.value,
            )
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver pause reopens after delay and preserves delay across rotation cancel`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // (a) Sem cancelamento: aguarda atraso e reabre uma única vez.
            val v6 = sampleUpdate(versionCode = 6)
            UpdateRuntime.confirmResumeReopenDelayMs = 150L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 94)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(94, Intent("test.confirm.94"), launchedFromReceiver = true),
            )
            drainStartedActivities()
            UpdateRuntime.onPauseInUpdatePanel()

            val startedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochA = UpdateRuntime.markPanelResumed()
            val jobA = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochA) }
            awaitJobsWithMainDrain(jobA)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - startedMs
            assertTrue("deve aguardar janela de estabilização (elapsed=${elapsedMs}ms)", elapsedMs >= 100L)
            val reopened = shadowOf(app).nextStartedActivity
            assertNotNull(reopened)
            assertEquals("test.confirm.94", reopened.action)
            assertNull(shadowOf(app).nextStartedActivity)

            // (b) Cancelamento por pausa antes de Main restaura fromReceiverPause = true para o próximo resume.
            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 150L
            UpdateRuntime.onResumeInUpdatePanel(app)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 95)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(95, Intent("test.confirm.95"), launchedFromReceiver = true),
            )
            drainStartedActivities()
            UpdateRuntime.onPauseInUpdatePanel()

            val epoch1 = UpdateRuntime.markPanelResumed()
            val job1 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch1) }
            val consumeDeadline = System.currentTimeMillis() + 5_000L
            while (UpdateRuntime.hasPendingConfirmationForTest() && System.currentTimeMillis() < consumeDeadline) {
                Thread.sleep(5)
            }
            assertFalse("job1 deve ter consumido confirmIntent após o primeiro delay", UpdateRuntime.hasPendingConfirmationForTest())

            UpdateRuntime.confirmResumeReopenDelayMs = 800L
            UpdateRuntime.onPauseInUpdatePanel()
            val epoch2 = UpdateRuntime.markPanelResumed()
            val job2 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch2) }

            awaitJobsWithMainDrain(job1)
            assertTrue("job1 deve restaurar confirmIntent", UpdateRuntime.hasPendingConfirmationForTest())
            assertFalse("job2 deve preservar settle delay após restauração", job2.isCompleted)
            assertNull(shadowOf(app).nextStartedActivity)

            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(95, UpdateFailureReason.INSTALL_CANCELLED),
            )
            awaitJobsWithMainDrain(job2)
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
    fun `non receiver confirmation NeedsPermission and Available resume with zero settle delay`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val v6 = sampleUpdate(versionCode = 6)
            UpdateRuntime.confirmResumeReopenDelayMs = 5_000L

            // (a) Confirmação que não veio de pausa do receiver.
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 96)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(96, Intent("test.confirm.96"), launchedFromReceiver = false),
            )
            val t0 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochA = UpdateRuntime.markPanelResumed()
            val jobA = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochA) }
            awaitJobsWithMainDrain(jobA)
            val elapsedA = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - t0
            assertTrue("sem pausa do receiver não pode atrasar (${elapsedA}ms)", elapsedA < 1_000L)
            assertEquals("test.confirm.96", shadowOf(app).nextStartedActivity?.action)

            // (b) Estado Available.
            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 5_000L
            UpdateRuntime.setAvailableUpdateForTest(v6)
            val t1 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochB = UpdateRuntime.markPanelResumed()
            val jobB = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochB) }
            awaitJobsWithMainDrain(jobB)
            val elapsedB = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - t1
            assertTrue("Available não pode atrasar (${elapsedB}ms)", elapsedB < 1_000L)

            // (c) Estado NeedsPermission.
            resetEnvironment()
            UpdateRuntime.confirmResumeReopenDelayMs = 5_000L
            UpdateRuntime.canInstallChecker = { false }
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.startUpdate(app, v6)
            assertEquals(UpdateCheckState.NeedsPermission(v6), UpdateRuntime.state.value)
            val t2 = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
            val epochC = UpdateRuntime.markPanelResumed()
            val jobC = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epochC) }
            awaitJobsWithMainDrain(jobC)
            val elapsedC = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) - t2
            assertTrue("NeedsPermission não pode atrasar (${elapsedC}ms)", elapsedC < 1_000L)
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `dead install session cleans up session abandons outside lock preserves apk and ignores late broadcasts`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val activeSessionIdField = UpdateRuntime::class.java
            .getDeclaredField("activeSessionId")
            .apply { isAccessible = true }
        try {
            // (a) Caminho onResumeInUpdatePanelFromUi com sessão morta + broadcast tardio STATUS_FAILURE_ABORTED.
            val (apk6a, v6) = writeCachedApk(6)
            val checkedUi = Collections.synchronizedList(mutableListOf<Int>())
            val abandonedUi = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionInfoChecker = { _, id ->
                checkedUi += id
                assertScopeLockIsFree("sessionInfoChecker")
                false
            }
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedUi += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            ActiveInstallSessionStore.save(app, sessionId = 91, update = v6, createdAtMs = nowMs)
            UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 91)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(91, Intent("test.confirm.91"), launchedFromReceiver = false),
            )
            val epoch1 = UpdateRuntime.markPanelResumed()
            val job1 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch1) }
            awaitJobsWithMainDrain(job1)
            assertEquals(listOf(91), checkedUi)
            assertEquals(listOf(91), abandonedUi)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
            assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
            assertNull(UpdateRuntime.activeInstallUpdateForTest())
            assertNull(ActiveInstallSessionStore.read(app))
            assertTrue("APK conferido deve ser preservado", apk6a.exists())
            assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
            assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(91, UpdateFailureReason.INSTALL_CANCELLED),
            )
            assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)

            // (b) Caminho síncrono onResumeInUpdatePanel com sessão morta + broadcast tardio STATUS_SUCCESS.
            resetEnvironment()
            val (apk6b, v6b) = writeCachedApk(6)
            val checkedSync = Collections.synchronizedList(mutableListOf<Int>())
            val abandonedSync = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionInfoChecker = { _, id ->
                checkedSync += id
                assertScopeLockIsFree("sessionInfoChecker")
                false
            }
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedSync += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            ActiveInstallSessionStore.save(app, sessionId = 92, update = v6b, createdAtMs = nowMs)
            UpdateRuntime.setAwaitingInstallForTest(v6b, sessionId = 92)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(92, Intent("test.confirm.92"), launchedFromReceiver = false),
            )
            UpdateRuntime.onResumeInUpdatePanel(app)
            assertEquals(listOf(92), checkedSync)
            assertEquals(listOf(92), abandonedSync)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse(UpdateRuntime.hasPendingConfirmationForTest())
            assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
            assertNull(UpdateRuntime.activeInstallUpdateForTest())
            assertNull(ActiveInstallSessionStore.read(app))
            assertTrue("APK conferido deve ser preservado", apk6b.exists())
            assertEquals(UpdateCheckState.Available(v6b), UpdateRuntime.state.value)
            assertEquals(v6b, UpdateRuntime.availableBannerUpdate.value)
            UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(92))
            assertEquals(UpdateCheckState.Available(v6b), UpdateRuntime.state.value)

            // (c) Sessão real criada pelo instalador padrão e abandonada no PackageInstaller.
            resetEnvironment()
            val (realApk6, realV6) = writeCachedApk(6)
            SharedPrefsUpdateCheckStore(app).writeCachedUpdate(realV6, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(realV6)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.startUpdate(app, realV6)
            UpdateRuntime.awaitIdleForTest()
            val realSessionId = ActiveInstallSessionStore.read(app)?.sessionId
            assertNotNull("sessão real deve estar persistida", realSessionId)
            val id = realSessionId!!
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.PendingUserAction(id, Intent("test.confirm.real"), launchedFromReceiver = false),
            )
            app.packageManager.packageInstaller.abandonSession(id)
            assertNull(app.packageManager.packageInstaller.getSessionInfo(id))
            val abandonedReal = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionAbandoner = { _, sessionId ->
                abandonedReal += sessionId
                assertScopeLockIsFree("sessionAbandoner")
            }
            UpdateRuntime.onResumeInUpdatePanel(app)
            assertNull("defaultSessionInfoChecker deve bloquear sessão abandonada", shadowOf(app).nextStartedActivity)
            assertEquals(listOf(id), abandonedReal)
            assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
            assertNull(UpdateRuntime.activeInstallUpdateForTest())
            assertNull(ActiveInstallSessionStore.read(app))
            assertTrue("APK conferido deve ser preservado", realApk6.exists())
            assertEquals(UpdateCheckState.Available(realV6), UpdateRuntime.state.value)
            assertEquals(realV6, UpdateRuntime.availableBannerUpdate.value)
            UpdateInstaller.dispatchInstallEvent(
                InstallCallbackEvent.Failed(id, UpdateFailureReason.INSTALL_CANCELLED),
            )
            assertEquals(UpdateCheckState.Available(realV6), UpdateRuntime.state.value)
        } finally {
            uiScope.cancel()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `stale cancelled worker failure does not overwrite newer job or delete its apk`() {
        val job1Entered = CountDownLatch(1)
        val releaseJob1 = CountDownLatch(1)
        val job2Entered = CountDownLatch(1)
        val releaseJob2 = CountDownLatch(1)
        try {
            val (apk6, v6) = writeCachedApk(6)
            apk6.delete()
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.apkDownloader = { _, _, _, _ ->
                job1Entered.countDown()
                releaseJob1.await(5, TimeUnit.SECONDS)
                throw UpdateDownloadException(UpdateDownloadFailure.INVALID_URL, "stale refetch failure")
            }
            UpdateRuntime.startUpdate(app, v6)
            assertTrue(job1Entered.await(5, TimeUnit.SECONDS))
            val activeJobField = UpdateRuntime::class.java.getDeclaredField("activeJob").apply { isAccessible = true }
            val job1 = checkNotNull(activeJobField.get(UpdateRuntime) as Job?) { "job1 ativo não encontrado" }

            UpdateRuntime.resetForTest()
            UpdateRuntime.selfUpdateEnabled = { true }
            UpdateRuntime.configProvider = { testConfig }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.canInstallChecker = { true }
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            val store = SharedPrefsUpdateCheckStore(app)
            store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
            UpdateRuntime.apkInstaller = { _, _, _, _, onCreated -> onCreated(88); 88 }
            UpdateRuntime.apkDownloader = { dir, target, _, _ ->
                dir.mkdirs()
                val file = File(dir, "${target.versionCode}.apk").apply { writeBytes(apkBytes(target.versionCode)) }
                job2Entered.countDown()
                releaseJob2.await(5, TimeUnit.SECONDS)
                file
            }
            UpdateRuntime.startUpdate(app, v6)
            assertTrue(job2Entered.await(5, TimeUnit.SECONDS))
            assertTrue("novo 6.apk deve existir", apk6.exists())

            releaseJob1.countDown()
            runBlocking { withTimeout(5_000L) { job1.join() } }

            assertTrue("job1 stale não pode apagar 6.apk do job2", apk6.exists())
            assertEquals(v6, store.readCachedUpdate())
            assertTrue("job1 stale não pode sobrescrever Downloading do job2", UpdateRuntime.state.value is UpdateCheckState.Downloading)

            releaseJob2.countDown()
            UpdateRuntime.awaitIdleForTest()
            assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        } finally {
            releaseJob1.countDown()
            releaseJob2.countDown()
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `hydrateCachedUpdate with withdrawn cached v7 withdraws different onScreen v6 across states`() {
        val scenarios = listOf(
            "AwaitingConfirmation" to { u: VerifiedUpdate ->
                UpdateRuntime.setAwaitingInstallForTest(u, sessionId = 86)
            },
            "NeedsPermission" to { u: VerifiedUpdate ->
                UpdateRuntime.canInstallChecker = { false }
                UpdateRuntime.startUpdate(app, u)
            },
            "InstallFailedRetryable" to { u: VerifiedUpdate ->
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.DOWNLOAD_NETWORK, u)
            },
            "InstallFailedRefetch" to { u: VerifiedUpdate ->
                UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_FAILED, u)
            },
            "AwaitingConfirmationExpired" to { u: VerifiedUpdate ->
                UpdateRuntime.setAwaitingInstallForTest(u, sessionId = 87)
                UpdateRuntime.clockMillis = { u.expiresAt }
            },
        )
        try {
            for ((label, enterState) in scenarios) {
                resetEnvironment()
                val (apk6, v6) = writeCachedApk(6)
                val v7ExpiresAt = if (label == "AwaitingConfirmationExpired") v6.expiresAt + 1_000L else nowMs + 86_400_000L
                val (apk7, baseV7) = writeCachedApk(7)
                val v7 = baseV7.copy(expiresAt = v7ExpiresAt)
                val store = SharedPrefsUpdateCheckStore(app)
                val abandoned = Collections.synchronizedList(mutableListOf<Int>())
                UpdateRuntime.sessionAbandoner = { _, id ->
                    abandoned += id
                    assertScopeLockIsFree("sessionAbandoner")
                }

                // Processo quente recebeu v6 (carimbo 1_000L em offerStamps), entrou no estado em tela e depois teve v7 em cache.
                assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 1_000L))
                enterState(v6)
                store.writePendingPermissionReturn(6, nowMs)
                store.writeCachedUpdate(v7, manifestIssuedAt = 2_000L)
                store.writeLastNotifiedVersionCode(7, manifestIssuedAt = 2_000L)
                assertTrue(store.admitManifestIssuedAt(3_000L))

                UpdateRuntime.ensureStartupCleanup(app)

                assertNull("$label deve limpar cache retirado de v7", store.readCachedUpdate())
                assertNull("$label deve limpar banner", UpdateRuntime.availableBannerUpdate.value)
                assertNull("$label deve limpar pendingPermissionReturn", store.readPendingPermissionReturn())
                assertFalse("$label deve apagar 7.apk retirado", apk7.exists())
                assertFalse("$label deve apagar 6.apk retirado ou expirado", apk6.exists())
                assertTrue("$label deve limpar aviso retirado", store.isNotificationCleared())
                assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
                when (label) {
                    "InstallFailedRefetch" -> {
                        assertEquals(
                            UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v6),
                            UpdateRuntime.state.value,
                        )
                    }
                    "AwaitingConfirmationExpired" -> {
                        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
                        assertEquals(listOf(87), abandoned)
                    }
                    else -> {
                        assertEquals("$label deve transicionar para UpToDate", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
                    }
                }
                if (label == "AwaitingConfirmation") {
                    assertEquals(listOf(86), abandoned)
                }
            }
        } finally {
            UpdateRuntime.resetForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `hydrateCachedUpdate preserves onScreen v6 when stamp is unknown or cached v7 is valid`() {
        try {
            // (a) v7 em cache foi retirado, mas onScreen v6 tem carimbo desconhecido (0L): v7 sai e v6 fica na tela.
            val (apk6a, v6a) = writeCachedApk(6)
            val (apk7a, v7a) = writeCachedApk(7)
            val storeA = SharedPrefsUpdateCheckStore(app)
            val abandonedA = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionAbandoner = { _, id -> abandonedA += id }
            UpdateRuntime.setAvailableUpdateForTest(v6a)
            UpdateRuntime.setAwaitingInstallForTest(v6a, sessionId = 88)
            storeA.writeCachedUpdate(v7a, manifestIssuedAt = 2_000L)
            storeA.writeLastNotifiedVersionCode(7, manifestIssuedAt = 2_000L)
            assertTrue(storeA.admitManifestIssuedAt(3_000L))

            UpdateRuntime.ensureStartupCleanup(app)

            assertNull("v7 retirado deve sair do cache", storeA.readCachedUpdate())
            assertFalse("7.apk retirado deve ser apagado", apk7a.exists())
            assertTrue("aviso de v7 retirado deve ser limpo", storeA.isNotificationCleared())
            assertEquals(UpdateCheckState.AwaitingConfirmation(v6a), UpdateRuntime.state.value)
            assertTrue("sessão de v6 com stamp == 0L não pode ser abandonada", abandonedA.isEmpty())
            assertTrue("6.apk de v6 com stamp == 0L deve permanecer no disco", apk6a.exists())

            // (b) v7 em cache ainda é válido (stamp == watermark): preserva K4e/K4m e mantém AwaitingConfirmation(v6).
            resetEnvironment()
            val (apk6b, v6b) = writeCachedApk(6)
            val (apk7b, v7b) = writeCachedApk(7)
            val storeB = SharedPrefsUpdateCheckStore(app)
            val abandonedB = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionAbandoner = { _, id -> abandonedB += id }
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6b, manifestIssuedAt = 1_000L))
            UpdateRuntime.setAwaitingInstallForTest(v6b, sessionId = 89)
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7b, manifestIssuedAt = 3_000L))

            UpdateRuntime.ensureStartupCleanup(app)

            assertEquals(v7b, storeB.readCachedUpdate())
            assertTrue("7.apk válido deve permanecer no disco", apk7b.exists())
            assertEquals(UpdateCheckState.AwaitingConfirmation(v6b), UpdateRuntime.state.value)
            assertTrue("sessão de v6 não pode cair quando v7 em cache é válido (K4e/K4m)", abandonedB.isEmpty())
            assertTrue("6.apk da sessão ativa deve permanecer no disco", apk6b.exists())
        } finally {
            UpdateRuntime.resetForTest()
        }
    }
}
