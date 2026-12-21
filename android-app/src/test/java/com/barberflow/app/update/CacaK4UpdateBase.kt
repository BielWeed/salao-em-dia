package com.barberflow.app.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

/**
 * Cenario comum da caca K4 (21/12/2026): aparelho na versao 5, canal configurado, relogio parado, sessao do instalador abandonada
 * registrada em [abandoned]. Os dados sao inventados (o repositorio e publico).
 *
 * A "oferta" de uma versao e: o `VerifiedUpdate`, o carimbo `issuedAt` do manifesto que a trouxe (no cache, como a 0.5.33 grava) e o
 * APK conferido no disco. A tela so mostra uma oferta quando o teste a poe la (`UpdateRuntime.set...ForTest`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
abstract class CacaK4UpdateBase {
    protected val app: Application get() = ApplicationProvider.getApplicationContext()
    protected val prefs get() = app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
    protected val store: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(app)
    protected val nowMs = 1_800_000_000_000L
    protected val installed = 5
    protected val abandoned = mutableListOf<Int>()
    protected val config = UpdateConfiguration(
        manifestUrl = "https://updates.example.test/manifest.json",
        publicKey = java.util.Base64.getEncoder().encodeToString(
            java.security.KeyPairGenerator.getInstance("EC")
                .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().public.encoded,
        ),
    )

    @Before fun setUpK4() {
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

    @After fun tearDownK4() {
        UpdateBackgroundCheck.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        prefs.edit().clear().commit()
    }

    protected fun apkFile(versionCode: Int): File = File(UpdateCleanup.updatesDir(app).apply { mkdirs() }, "$versionCode.apk")

    /** A versao [versionCode] com um APK conferido no disco (conteudo proprio da versao, entao o SHA-256 tambem). */
    protected fun update(versionCode: Int): VerifiedUpdate {
        val content = byteArrayOf(0x50, 0x4B, 0x03, 0x04, versionCode.toByte())
        apkFile(versionCode).writeBytes(content)
        return VerifiedUpdate(
            versionCode = versionCode,
            versionName = "0.6.$versionCode",
            downloadUrl = "https://updates.example.test/v$versionCode.apk",
            sha256 = MessageDigest.getInstance("SHA-256").digest(content).toLowerHex(),
            expiresAt = nowMs + 86_400_000L,
        )
    }

    /** A oferta da [versionCode] guardada no cache com o carimbo [issuedAt] (0 = sem carimbo), com o APK no disco. Nao poe nada na tela. */
    protected fun cachedOffer(versionCode: Int, issuedAt: Long): Pair<VerifiedUpdate, File> {
        val offered = update(versionCode)
        store.writeCachedUpdate(offered, issuedAt)
        return offered to apkFile(versionCode)
    }

    /** O cache EXATAMENTE no formato da 0.5.32: so as cinco chaves da oferta, sem carimbo. */
    protected fun writeCacheLikeVersion0532(offered: VerifiedUpdate) {
        prefs.edit()
            .putInt(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_CODE, offered.versionCode)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_NAME, offered.versionName)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_DOWNLOAD_URL, offered.downloadUrl)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_SHA256, offered.sha256)
            .putLong(SharedPrefsUpdateCheckStore.KEY_CACHED_EXPIRES_AT, offered.expiresAt)
            .commit()
    }

    /** Espera a consulta manual (`checkForUpdates`) sair de "Checking". */
    protected fun awaitManualCheck() {
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value is UpdateCheckState.Checking && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(100)
    }
}
