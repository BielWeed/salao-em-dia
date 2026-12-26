package com.barberflow.app.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Caca K2c (21/12/2026): uma versao que o canal RETIROU nao pode ser instalada pelo "Tentar de novo".
 *
 * A instalacao cancelada deixa a tela em `InstallFailed` (motivo fora de `refetchReasons`) com o APK conferido guardado no disco. Se
 * uma consulta que DEU CERTO le o canal e ele ja nao oferece a versao, a tela continuava mostrando "a instalacao foi cancelada [Tentar
 * de novo]", e o botao instalava do disco o APK retirado. O robo mantem o processo vivo por dias: esse estado durava.
 *
 * Agora a consulta bem-sucedida que nao acha versao valida trata `InstallFailed` com motivo fora de `refetchReasons` (e
 * `AwaitingConfirmation`, com o dialogo do sistema aberto) como retirada: apaga a oferta, o cache e o APK daquela versao, abandona a
 * sessao e vai para `UpToDate`. As falhas de `refetchReasons` seguem na tela (UpdateWithdrawnNoticeTest): o botao delas ja consulta o canal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CacaK2cUpdateTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val store: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(app)
    private val nowMs = 1_800_000_000_000L
    private val installed = 5
    private val abandoned = mutableListOf<Int>()
    private val installCalls = AtomicInteger(0)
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
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { installed }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(61)
            61
        }
        UpdateRuntime.ensureStartupCleanup(app)
    }

    @After fun tearDown() {
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun cachedApk(versionCode: Int): Pair<File, String> {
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

    /** A 6 foi oferecida, baixada e conferida; a dona cancelou o dialogo do sistema. O cache guarda a oferta e o APK segue no disco. */
    private fun installCancelled(): Pair<VerifiedUpdate, File> {
        val (apk, sha) = cachedApk(6)
        val offered = update(6, sha)
        store.writeCachedUpdate(offered)
        UpdateRuntime.setAvailableUpdateForTest(offered)
        UpdateRuntime.setAwaitingInstallForTest(offered, sessionId = 60)
        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(60, UpdateFailureReason.INSTALL_CANCELLED))
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, offered), UpdateRuntime.state.value)
        assertTrue("cancelar preserva o APK conferido", apk.exists())
        return offered to apk
    }

    private fun assertWithdrawn(apk: File) {
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull("a oferta sai da tela", UpdateRuntime.availableBannerUpdate.value)
        assertNull("o cache da oferta sai", store.readCachedUpdate())
        assertFalse("o APK da versao retirada sai do disco", apk.exists())
    }

    @Test fun `caca K2c - install cancelled and the open-app check reads a channel without the version - nothing is left to retry`() = runBlocking {
        val (_, apk) = installCancelled()
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }

        UpdateRuntime.runStartupTasks(app)

        assertWithdrawn(apk)
        UpdateRuntime.onSecondaryAction(app) // o botao que sobra e "Verificar": nunca instala do disco
        UpdateRuntime.awaitIdleForTest()
        assertEquals("a versao retirada nao foi instalada", 0, installCalls.get())
    }

    @Test fun `caca K2c - install cancelled and the watchdog reads a channel without the version - nothing is left to retry`() {
        val (_, apk) = installCancelled()

        UpdateRuntime.publishBackgroundNoUpdate(app)

        assertWithdrawn(apk)
        // Evita consulta DNS real para updates.example.test ao drenar o checkForUpdates disparado por "Verificar".
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.onSecondaryAction(app)
        UpdateRuntime.awaitIdleForTest()
        assertEquals("a versao retirada nao foi instalada", 0, installCalls.get())
    }

    @Test fun `caca K2c - the system dialog is open and the channel withdraws the version - the session is abandoned and nothing is left to confirm`() {
        val (_, sha) = cachedApk(6)
        val offered = update(6, sha)
        store.writeCachedUpdate(offered)
        UpdateRuntime.setAvailableUpdateForTest(offered)
        UpdateRuntime.setAwaitingInstallForTest(offered, sessionId = 60)

        UpdateRuntime.publishBackgroundNoUpdate(app)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertEquals("a sessao do dialogo aberto e abandonada", listOf(60), abandoned)
        assertNull(store.readCachedUpdate())
        assertFalse(File(UpdateCleanup.updatesDir(app), "6.apk").exists())
        // Evita consulta DNS real para updates.example.test ao drenar o checkForUpdates disparado por "Verificar".
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.onSecondaryAction(app)
        UpdateRuntime.awaitIdleForTest()
        assertEquals("a versao retirada nao foi instalada", 0, installCalls.get())
    }

    @Test fun `caca K2c control - the channel still offers the version - the cancelled install keeps the apk and the retry is offered`() = runBlocking {
        val (offered, apk) = installCancelled()
        UpdateRuntime.manifestReader = { ManifestReading(offered, 2_000L) }

        UpdateRuntime.runStartupTasks(app)

        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertTrue("o canal ainda oferece: o APK conferido fica", apk.exists())
        assertEquals(offered, store.readCachedUpdate())
        assertTrue(abandoned.isEmpty())
    }

    @Test fun `caca K2c control - a check that FAILED proves nothing - the offer and the apk stay`() = runBlocking {
        val (offered, apk) = installCancelled()
        UpdateRuntime.manifestReader = { throw java.io.IOException("sem rede") }

        UpdateRuntime.runStartupTasks(app)

        // A abertura do app devolve a oferta guardada (cache) a tela: o que importa e que a falha de rede nao retira nada.
        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertTrue(apk.exists())
        assertEquals(offered, store.readCachedUpdate())
        assertTrue(abandoned.isEmpty())
    }
}
