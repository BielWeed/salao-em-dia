package com.barberflow.app.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Testes de `0.5.113` (#3 e #4 em [UpdateRuntime]):
 * - #3: `checkForUpdates` ao falhar com `OUT_OF_VALIDITY` / `SECURITY_REJECTED` preserva oferta
 *   mais nova gravada concorrentemente durante a consulta (e continua limpando sem corrida).
 * - #4: `InstallCallbackEvent.Failed` aplica as 3 guardas de oferta obsoleta (já instalada,
 *   vencida ou retirada), limpando cache/APK órfão em vez de exibir erro enganoso.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateRuntimeOffers05113Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val store: SharedPrefsUpdateCheckStore
        get() = SharedPrefsUpdateCheckStore(app)

    private lateinit var testConfig: UpdateConfiguration
    private val baseNowMs = 1_800_000_000_000L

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
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { baseNowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
    }

    private fun simulateRestart(
        clockMs: Long = baseNowMs,
        installedVersion: Int = 5,
        abandoned: MutableList<Int>,
    ) {
        UpdateRuntime.resetForTest()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { clockMs }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.rememberAppContext(app)
    }

    private fun apkBytes(tag: Int): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, tag.toByte())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun sampleUpdate(
        versionCode: Int,
        sha256: String = sha256Hex(apkBytes(versionCode)),
        expiresAt: Long = baseNowMs + 86_400_000L,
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
    fun `checkForUpdates OUT_OF_VALIDITY preserves concurrent newer offer published while blocked`() {
        val v7 = sampleUpdate(versionCode = 7)
        val v8 = sampleUpdate(versionCode = 8)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 1_000L))
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            UpdateRuntime.manifestReader = {
                entered.countDown()
                assertTrue("barreira deve ser liberada", release.await(5L, TimeUnit.SECONDS))
                throw UpdateManifestValidityException()
            }
            UpdateRuntime.checkForUpdates(app)
            assertTrue("checkForUpdates deve entrar em manifestReader", entered.await(5L, TimeUnit.SECONDS))

            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v8, manifestIssuedAt = 5_000L))
            release.countDown()

            assertEquals(
                UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY),
                awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY) },
            )
            UpdateRuntime.awaitIdleForTest()
        } finally {
            release.countDown()
        }

        assertEquals(v8, store.readCachedUpdate())
        assertEquals(v8, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(5_000L, store.readMaxManifestIssuedAt())
        assertEquals(5_000L, store.readCachedOfferIssuedAt(8))
    }

    @Test(timeout = 30_000)
    fun `checkForUpdates preserves unstamped offer and newer same-version stamp while clearing withdrawn offer`() {
        // (a) SECURITY_REJECTED com oferta sem carimbo (UNKNOWN_ISSUED_AT): watermark não sobe, mas cache mudou.
        val v8 = sampleUpdate(versionCode = 8)
        val enteredA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        try {
            UpdateRuntime.manifestReader = {
                enteredA.countDown()
                assertTrue("barreira A deve ser liberada", releaseA.await(5L, TimeUnit.SECONDS))
                throw IllegalArgumentException("Update manifest rejected")
            }
            UpdateRuntime.checkForUpdates(app)
            assertTrue(enteredA.await(5L, TimeUnit.SECONDS))

            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v8, ManifestReading.UNKNOWN_ISSUED_AT))
            releaseA.countDown()

            assertEquals(
                UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED),
                awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED) },
            )
            UpdateRuntime.awaitIdleForTest()
        } finally {
            releaseA.countDown()
        }
        assertEquals(v8, store.readCachedUpdate())
        assertEquals(v8, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readMaxManifestIssuedAt())

        // (b) OUT_OF_VALIDITY com mesma versão v7 republicada com issuedAt maior durante a consulta.
        resetEnvironment()
        val v7 = sampleUpdate(versionCode = 7)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 1_000L))
        val enteredB = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        try {
            UpdateRuntime.manifestReader = {
                enteredB.countDown()
                assertTrue("barreira B deve ser liberada", releaseB.await(5L, TimeUnit.SECONDS))
                throw UpdateManifestValidityException()
            }
            UpdateRuntime.checkForUpdates(app)
            assertTrue(enteredB.await(5L, TimeUnit.SECONDS))

            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 5_000L))
            releaseB.countDown()

            assertEquals(
                UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY),
                awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY) },
            )
            UpdateRuntime.awaitIdleForTest()
        } finally {
            releaseB.countDown()
        }
        assertEquals(v7, store.readCachedUpdate())
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(5_000L, store.readMaxManifestIssuedAt())
        assertEquals(5_000L, store.readCachedOfferIssuedAt(7))

        // (c) OUT_OF_VALIDITY após retirada concorrente (cache vazio, watermark maior) limpa banner sem reter v7.
        resetEnvironment()
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 1_000L))
        val enteredC = CountDownLatch(1)
        val releaseC = CountDownLatch(1)
        try {
            UpdateRuntime.manifestReader = {
                enteredC.countDown()
                assertTrue("barreira C deve ser liberada", releaseC.await(5L, TimeUnit.SECONDS))
                throw UpdateManifestValidityException()
            }
            UpdateRuntime.checkForUpdates(app)
            assertTrue(enteredC.await(5L, TimeUnit.SECONDS))

            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 5_000L))
            releaseC.countDown()

            assertEquals(
                UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY),
                awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY) },
            )
            UpdateRuntime.awaitIdleForTest()
        } finally {
            releaseC.countDown()
        }
        assertNull(store.readCachedUpdate())
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(5_000L, store.readMaxManifestIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `checkForUpdates without concurrent offer still clears pre-existing cache and banner`() {
        val v7 = sampleUpdate(versionCode = 7)

        // OUT_OF_VALIDITY sem corrida.
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 1_000L))
        UpdateRuntime.manifestReader = { throw UpdateManifestValidityException() }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(
            UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY),
            awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY) },
        )
        UpdateRuntime.awaitIdleForTest()
        assertNull(store.readCachedUpdate())
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(1_000L, store.readMaxManifestIssuedAt())

        // SECURITY_REJECTED sem corrida.
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 2_000L))
        UpdateRuntime.manifestReader = { throw IllegalArgumentException("Update manifest rejected") }
        UpdateRuntime.checkForUpdates(app)
        assertEquals(
            UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED),
            awaitState { it == UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED) },
        )
        UpdateRuntime.awaitIdleForTest()
        assertNull(store.readCachedUpdate())
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(2_000L, store.readMaxManifestIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `restored Failed event for withdrawn session clears cache and apk and transitions to UpToDate`() {
        val (apk7, v7) = writeCachedApk(7)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v7, manifestIssuedAt = 1_000L)
        ActiveInstallSessionStore.save(app, sessionId = 71, update = v7, createdAtMs = baseNowMs)
        assertTrue(store.admitManifestIssuedAt(2_000L))
        assertTrue(apk7.exists())

        simulateRestart(abandoned = abandoned)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.Failed(71, UpdateFailureReason.INSTALL_CANCELLED),
        )

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertFalse("7.apk retirado deve ser apagado", apk7.exists())
        assertNull(store.readCachedUpdate())
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(UpdateRuntime.activeInstallUpdateForTest())
        assertEquals(listOf(71), abandoned)
    }

    @Test(timeout = 30_000)
    fun `restored Failed event for installed version clears obsolete apk and transitions cleanly`() {
        // (a) Sem outra oferta no cache -> UpToDate.
        val (apk5, v5) = writeCachedApk(5)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v5, manifestIssuedAt = 1_000L)
        ActiveInstallSessionStore.save(app, sessionId = 55, update = v5, createdAtMs = baseNowMs)

        simulateRestart(installedVersion = 5, abandoned = abandoned)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.Failed(55, UpdateFailureReason.STORAGE_FULL),
        )

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertFalse("5.apk já instalado deve ser apagado", apk5.exists())
        assertNull(store.readCachedUpdate())
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(listOf(55), abandoned)

        // (b) Com oferta válida mais nova no cache -> promove Available(v7) e preserva 7.apk.
        abandoned.clear()
        val (apk5b, v5b) = writeCachedApk(5)
        val (apk7, v7) = writeCachedApk(7)
        store.writeCachedUpdate(v7, manifestIssuedAt = 2_000L)
        ActiveInstallSessionStore.save(app, sessionId = 56, update = v5b, createdAtMs = baseNowMs)

        simulateRestart(installedVersion = 5, abandoned = abandoned)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.Failed(56, UpdateFailureReason.INSTALL_CANCELLED),
        )

        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertFalse("5.apk já instalado deve ser apagado", apk5b.exists())
        assertTrue("7.apk válido em cache deve permanecer", apk7.exists())
        assertEquals(v7, store.readCachedUpdate())
        assertNull(ActiveInstallSessionStore.read(app))
        assertEquals(listOf(56), abandoned)
    }

    @Test(timeout = 30_000)
    fun `restored Failed event for expired session clears cache and apk and transitions to Failed EXPIRED`() {
        val bytes = apkBytes(7)
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val apk7 = File(dir, "7.apk").apply { writeBytes(bytes) }
        val v7 = sampleUpdate(
            versionCode = 7,
            sha256 = sha256Hex(bytes),
            expiresAt = baseNowMs + 1_000L,
        )
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v7, manifestIssuedAt = 1_000L)
        ActiveInstallSessionStore.save(app, sessionId = 72, update = v7, createdAtMs = baseNowMs)

        simulateRestart(clockMs = baseNowMs + 2_000L, installedVersion = 5, abandoned = abandoned)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.Failed(72, UpdateFailureReason.INSTALL_CANCELLED),
        )

        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertFalse("7.apk vencido deve ser apagado", apk7.exists())
        assertNull(store.readCachedUpdate())
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertEquals(listOf(72), abandoned)
    }

    @Test(timeout = 30_000)
    fun `live Failed event for withdrawn offer promotes newer valid cached offer instead of InstallFailed`() {
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeLastNotifiedVersionCode(6, manifestIssuedAt = 1_000L)
        store.writeCachedUpdate(v7, manifestIssuedAt = 2_000L)
        assertTrue(store.admitManifestIssuedAt(2_000L))
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.rememberAppContext(app)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 60)

        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.Failed(60, UpdateFailureReason.INSTALL_CANCELLED),
        )

        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertTrue("7.apk válido em cache deve permanecer", apk7.exists())
        assertEquals(v7, store.readCachedUpdate())
        assertNull(UpdateRuntime.activeInstallUpdateForTest())
        assertEquals(listOf(60), abandoned)
    }
}
