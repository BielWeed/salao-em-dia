package com.barberflow.app.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Caca K3c (21/12/2026): depois de a versao RETIRADA sair da tela, nem um evento atrasado do instalador nem um toque velho em "Tentar
 * de novo" podem traze-la de volta.
 *
 * Antes, `handleInstallEvent` lia `activeSessionId` e depois escrevia o estado, e `onSecondaryAction` lia o estado e depois chamava
 * `startUpdate`, tudo fora de `scopeLock`: a retirada (que roda sob `scopeLock`) podia acontecer no meio, e o evento/toque que ja tinha
 * passado da checagem escrevia por cima dela (InstallFailed/AwaitingConfirmation da versao retirada, ou um download dela).
 *
 * Como a corrida e reproduzida sem esperar sorte: o teste segura `scopeLock` (a "retirada em andamento"), dispara o evento/toque numa
 * outra thread e espera ela BLOQUEAR (com a trava) ou terminar (sem ela); so entao a retirada acontece e a trava e solta.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CacaK3cUpdateTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val store: SharedPrefsUpdateCheckStore get() = SharedPrefsUpdateCheckStore(app)
    private val nowMs = 1_800_000_000_000L
    private val installed = 5
    private val abandoned = mutableListOf<Int>()
    private val installCalls = AtomicInteger(0)
    private val downloadCalls = AtomicInteger(0)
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
        UpdateRuntime.apkDownloader = { _, _, _, _ ->
            downloadCalls.incrementAndGet()
            throw IOException("a versao retirada nao pode ser baixada de novo")
        }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(61)
            61
        }
        UpdateRuntime.manifestReader = { ManifestReading(null, 2_000L) }
        UpdateRuntime.ensureStartupCleanup(app)
    }

    @After fun tearDown() {
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun offered(): Pair<VerifiedUpdate, File> {
        val content = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2)
        val apk = File(UpdateCleanup.updatesDir(app).apply { mkdirs() }, "6.apk").apply { writeBytes(content) }
        val update = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.6.6",
            downloadUrl = "https://updates.example.test/v6.apk",
            sha256 = MessageDigest.getInstance("SHA-256").digest(content).toLowerHex(),
            expiresAt = nowMs + 86_400_000L,
        )
        store.writeCachedUpdate(update)
        UpdateRuntime.setAvailableUpdateForTest(update)
        return update to apk
    }

    private fun awaitBlocked(thread: Thread) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (thread.state != Thread.State.BLOCKED && thread.isAlive && System.currentTimeMillis() < deadline) Thread.sleep(5)
    }

    private fun settle() {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val s = UpdateRuntime.state.value
            if (s !is UpdateCheckState.Checking && s !is UpdateCheckState.Preparing && s !is UpdateCheckState.Downloading) break
            Thread.sleep(10)
        }
        Thread.sleep(150)
    }

    @Test fun `caca K3c - an installer event that arrives while the version is being withdrawn does not bring the retired version back`() {
        val (update, apk) = offered()
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 60)

        var event: Thread? = null
        UpdateRuntime.withScopeLockForTest {
            // A retirada esta em andamento (segura a trava da tela). O instalador entrega "cancelado" da sessao 60 agora.
            event = Thread {
                UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(60, UpdateFailureReason.INSTALL_CANCELLED))
            }.also { it.start() }
            awaitBlocked(event!!)
            assertEquals(
                "o evento nao pode mudar a tela no meio da retirada",
                UpdateCheckState.AwaitingConfirmation(update),
                UpdateRuntime.state.value,
            )
            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_000L)
        }
        event!!.join(5_000)

        assertEquals("a retirada vale: o evento atrasado nao a desfaz", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse(apk.exists())
        assertEquals(listOf(60), abandoned)
    }

    @Test fun `caca K3c - a stale tap on Try again does not download or install the version that was withdrawn meanwhile`() {
        val (update, apk) = offered()
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, update)

        var tap: Thread? = null
        UpdateRuntime.withScopeLockForTest {
            // A dona toca em "Tentar de novo" (a tela ainda mostra a falha) no meio da retirada.
            tap = Thread { UpdateRuntime.onSecondaryAction(app) }.also { it.start() }
            awaitBlocked(tap!!)
            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_000L)
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertFalse(apk.exists())
        }
        tap!!.join(5_000)
        settle()

        assertEquals("o toque velho nao baixou a versao retirada", 0, downloadCalls.get())
        assertEquals("nem a instalou", 0, installCalls.get())
        assertNull("o cache da versao retirada segue apagado", store.readCachedUpdate())
        assertFalse(apk.exists())
        assertTrue("a tela nao voltou a oferecer a versao retirada", UpdateRuntime.state.value !is UpdateCheckState.InstallFailed)
        assertTrue(UpdateRuntime.state.value !is UpdateCheckState.Available)
    }

    @Test fun `caca K3c control - an installer event with the session still current is applied`() {
        val (update, _) = offered()
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 60)
        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(60, UpdateFailureReason.INSTALL_CANCELLED))
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_CANCELLED, update), UpdateRuntime.state.value)
    }

    @Test fun `caca K3c control - an installer event that arrives after the withdrawal finished is ignored`() {
        val (update, _) = offered()
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = 60)
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_000L)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Failed(60, UpdateFailureReason.INSTALL_CANCELLED))
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.PendingUserAction(60, confirmIntent = null, launchedFromReceiver = true))
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test fun `caca K3c control - Try again with the offer still valid installs the checked apk as before`() {
        val (update, _) = offered()
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INSTALL_CANCELLED, update)
        UpdateRuntime.onSecondaryAction(app)
        val deadline = System.currentTimeMillis() + 5_000L
        while (installCalls.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals("o apk conferido esta no disco: instala sem baixar", 1, installCalls.get())
        assertEquals(0, downloadCalls.get())
    }
}
