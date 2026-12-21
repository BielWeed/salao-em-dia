package com.barberflow.app.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import java.security.MessageDigest

/**
 * Caca K3b (21/12/2026): o descarte de uma oferta RETIRADA so vale para uma leitura do canal mais NOVA que a oferta.
 *
 * Antes, `applyNoUpdateAvailable`, o `writeCachedUpdate(null)` da abertura e o do vigia nao comparavam o `issuedAt`: um CDN atrasado
 * (ou uma consulta que comecou antes de o vigia anunciar a versao) respondia "sem versao nova" com o manifesto ANTIGO e apagava o
 * APK valido, abandonava a sessao do instalador e apagava o cache. O J1 ja faz isso para o aviso da bandeja.
 *
 * Regra: a oferta guarda o `issuedAt` do manifesto que a trouxe (junto do cache). So retira quem le um manifesto com carimbo >= o dela.
 * Leitura sem carimbo (0) nao prova nada contra uma oferta carimbada. Oferta sem carimbo (a do cache da 0.5.32 e anteriores, ou de
 * uma costura de teste) NAO tem como ser comparada: vale o comportamento de antes (qualquer leitura que deu certo e sem a versao a
 * retira), porque a alternativa (nunca retirar) deixaria um APK retirado instalavel ate a oferta vencer, e o dano de uma retirada
 * indevida e pequeno e se desfaz sozinho (a proxima leitura boa a traz de volta).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CacaK3bUpdateTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
    private val store: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(app)
    private val nowMs = 1_800_000_000_000L
    private val installed = 5
    private val abandoned = mutableListOf<Int>()
    private val config = UpdateConfiguration(
        manifestUrl = "https://updates.example.test/manifest.json",
        publicKey = java.util.Base64.getEncoder().encodeToString(
            java.security.KeyPairGenerator.getInstance("EC")
                .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().public.encoded,
        ),
    )

    @Before fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        prefs.edit().clear().commit()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { installed }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateBackgroundCheck.alarmBackground = { it.run() }
        UpdateRuntime.ensureStartupCleanup(app)
    }

    @After fun tearDown() {
        UpdateBackgroundCheck.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        prefs.edit().clear().commit()
    }

    private fun apkOnDisk(versionCode: Int): Pair<File, String> {
        val content = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2)
        val file = File(UpdateCleanup.updatesDir(app).apply { mkdirs() }, "$versionCode.apk").apply { writeBytes(content) }
        return file to MessageDigest.getInstance("SHA-256").digest(content).toLowerHex()
    }

    private fun update(versionCode: Int, sha256: String) = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.6.$versionCode",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = sha256,
        expiresAt = nowMs + 86_400_000L,
    )

    /** A 6 foi anunciada por um manifesto assinado em [issuedAt] e baixada e conferida: oferta na tela, no cache (com o carimbo) e o APK no disco. */
    private fun offerStamped(issuedAt: Long): Pair<VerifiedUpdate, File> {
        val (apk, sha) = apkOnDisk(6)
        val offered = update(6, sha)
        store.writeCachedUpdate(offered, issuedAt)
        UpdateRuntime.setAvailableUpdateForTest(offered)
        return offered to apk
    }

    private fun assertOfferIntact(offered: VerifiedUpdate, apk: File, state: UpdateCheckState = UpdateCheckState.Available(offered)) {
        assertEquals(state, UpdateRuntime.state.value)
        assertEquals("a oferta segue na tela", offered, UpdateRuntime.availableBannerUpdate.value)
        assertEquals("o cache segue", offered, store.readCachedUpdate())
        assertTrue("o APK conferido segue no disco", apk.exists())
        assertTrue("nenhuma sessao do instalador foi abandonada", abandoned.isEmpty())
    }

    private fun assertWithdrawn(apk: File) {
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull("a oferta sai da tela", UpdateRuntime.availableBannerUpdate.value)
        assertNull("o cache da oferta sai", store.readCachedUpdate())
        assertFalse("o APK sai do disco", apk.exists())
    }

    // ---------- a leitura mais velha que a oferta nao retira nada ----------

    @Test fun `caca K3b - the watchdog reads an older manifest from a lagging CDN - the offer, the cache and the apk stay`() {
        val (offered, apk) = offerStamped(issuedAt = 2_000L)
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)
        assertOfferIntact(offered, apk)
    }

    @Test fun `caca K3b - the system dialog is open and a lagging CDN answers with an older manifest - the session is not abandoned`() {
        val (offered, apk) = offerStamped(issuedAt = 2_000L)
        UpdateRuntime.setAwaitingInstallForTest(offered, sessionId = 60)
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)
        assertOfferIntact(offered, apk, UpdateCheckState.AwaitingConfirmation(offered))
    }

    @Test fun `caca K3b - the install was cancelled and a lagging CDN answers with an older manifest - the retry and its apk stay`() {
        val (offered, apk) = offerStamped(issuedAt = 2_000L)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, offered)
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, offered), UpdateRuntime.state.value)
        assertEquals(offered, store.readCachedUpdate())
        assertTrue(apk.exists())
    }

    @Test fun `caca K3b - a reading with no stamp proves nothing against a stamped offer`() {
        val (offered, apk) = offerStamped(issuedAt = 2_000L)
        UpdateRuntime.publishBackgroundNoUpdate(app)
        assertOfferIntact(offered, apk)
    }

    @Test fun `caca K3b - the open-app check reads an older manifest - the stamped offer in the cache and on screen stays`() = runBlocking {
        val (offered, apk) = offerStamped(issuedAt = 2_000L)
        UpdateRuntime.manifestReader = { ManifestReading(null, 1_000L) }
        UpdateRuntime.runStartupTasks(app)
        assertOfferIntact(offered, apk)
    }

    @Test fun `caca K3b - the watchdog check reads an older manifest - the cache is not wiped either`() {
        val (offered, apk) = offerStamped(issuedAt = 2_000L)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 1_000L) }
        UpdateBackgroundCheck.runIfDue(app)
        assertOfferIntact(offered, apk)
    }

    // ---------- a corrida da abertura contra o vigia ----------

    @Test fun `caca K3b - race - the open-app check that read the old manifest does not erase the version the watchdog announced meanwhile`() = runBlocking {
        val (apk, sha) = apkOnDisk(6)
        val v6 = update(6, sha)
        // O vigia le o manifesto NOVO (carimbo 2_000) e anuncia a 6 enquanto a abertura ainda esta lendo o VELHO (carimbo 1_000).
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v6, 2_000L) }
        UpdateRuntime.manifestReader = {
            assertTrue("o vigia anunciou a 6 no meio da consulta", UpdateBackgroundCheck.runIfDue(app))
            ManifestReading(null, 1_000L)
        }
        UpdateRuntime.runStartupTasks(app)
        assertOfferIntact(v6, apk)
        assertEquals("a oferta guardou o carimbo do manifesto novo", 2_000L, store.readCachedOfferIssuedAt(6))
    }

    // ---------- o que continua retirando ----------

    @Test fun `caca K3b - a reading as new as the offer, or newer, withdraws it`() {
        for (readingStamp in listOf(2_000L, 3_000L)) {
            setUp()
            val (_, apk) = offerStamped(issuedAt = 2_000L)
            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = readingStamp)
            assertWithdrawn(apk)
        }
    }

    @Test fun `caca K3b - a legacy offer with no stamp, cached by 0_5_32, is still withdrawn by the first successful reading`() {
        val (apk, sha) = apkOnDisk(6)
        val offered = update(6, sha)
        // Cache EXATAMENTE no formato da 0.5.32: so as cinco chaves da oferta, sem carimbo.
        prefs.edit()
            .putInt(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_CODE, offered.versionCode)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_NAME, offered.versionName)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_DOWNLOAD_URL, offered.downloadUrl)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_SHA256, offered.sha256)
            .putLong(SharedPrefsUpdateCheckStore.KEY_CACHED_EXPIRES_AT, offered.expiresAt)
            .commit()
        assertEquals("a 0.5.33 le o cache da 0.5.32", offered, store.readCachedUpdate())
        assertEquals("sem carimbo", ManifestReading.UNKNOWN_ISSUED_AT, store.readCachedOfferIssuedAt(6))
        UpdateRuntime.ensureStartupCleanup(app) // hidrata a oferta do cache na tela
        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)

        assertWithdrawn(apk)
    }

    // ---------- o formato do cache e contrato entre versoes ----------

    @Test fun `caca K3b - the cache keeps the five keys the previous version reads, with the same values, and only adds the stamp`() {
        val (offered, _) = offerStamped(issuedAt = 2_000L)
        val all = prefs.all
        assertEquals(offered.versionCode, all[SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_CODE])
        assertEquals(offered.versionName, all[SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_NAME])
        assertEquals(offered.downloadUrl, all[SharedPrefsUpdateCheckStore.KEY_CACHED_DOWNLOAD_URL])
        assertEquals(offered.sha256, all[SharedPrefsUpdateCheckStore.KEY_CACHED_SHA256])
        assertEquals(offered.expiresAt, all[SharedPrefsUpdateCheckStore.KEY_CACHED_EXPIRES_AT])
        assertEquals(2_000L, store.readCachedOfferIssuedAt(6))
        assertEquals("o carimbo e da versao 6, nao de outra", ManifestReading.UNKNOWN_ISSUED_AT, store.readCachedOfferIssuedAt(7))
        store.writeCachedUpdate(null)
        assertNull(store.readCachedUpdate())
        assertEquals("apagar a oferta apaga o carimbo", ManifestReading.UNKNOWN_ISSUED_AT, store.readCachedOfferIssuedAt(6))
    }

    @Test fun `caca K3b - the stamp never recedes for the same version and is not inherited by another version`() {
        val (_, sha) = apkOnDisk(6)
        val v6 = update(6, sha)
        store.writeCachedUpdate(v6, 2_000L)
        store.writeCachedUpdate(v6, 1_500L) // um CDN atrasado que ainda oferece a 6 nao rebaixa a prova
        assertEquals(2_000L, store.readCachedOfferIssuedAt(6))
        store.writeCachedUpdate(v6, 2_500L)
        assertEquals(2_500L, store.readCachedOfferIssuedAt(6))
        val v7 = update(7, sha)
        store.writeCachedUpdate(v7, 0L)
        assertEquals("a 7 nao herda o carimbo da 6", ManifestReading.UNKNOWN_ISSUED_AT, store.readCachedOfferIssuedAt(7))
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readCachedOfferIssuedAt(6))
    }

    @Test fun `caca K3b - the manual check and the open-app check record the stamp of the manifest that brought the offer`() = runBlocking {
        val (_, sha) = apkOnDisk(6)
        val v6 = update(6, sha)
        UpdateRuntime.manifestReader = { ManifestReading(v6, 4_000L) }
        UpdateRuntime.runStartupTasks(app)
        assertEquals(4_000L, store.readCachedOfferIssuedAt(6))

        prefs.edit().clear().commit()
        UpdateRuntime.resetForTest()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { installed }
        UpdateRuntime.manifestReader = { ManifestReading(v6, 5_000L) }
        UpdateRuntime.checkForUpdates(app)
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value != UpdateCheckState.Available(v6) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(5_000L, store.readCachedOfferIssuedAt(6))
    }
}
