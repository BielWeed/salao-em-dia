package com.barberflow.app.update

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.BadParcelableException
import android.util.AndroidRuntimeException
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateRuntimeGuard05101Test {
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
        drainStartedActivities()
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
        drainStartedActivities()
    }

    private fun drainStartedActivities() {
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) {
            // descarta intents anteriores para isolar cada caso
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

    private fun throwingContext(errorFactory: () -> Throwable): Context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun startActivity(intent: Intent) {
            throw errorFactory()
        }
    }

    @Test(timeout = 30_000)
    fun `launchConfirmationIntent maps runtime exceptions to INSTALL_FAILED and preserves SecurityException`() {
        val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL.5101")

        assertEquals(
            UpdateFailureReason.INSTALL_FAILED,
            UpdateInstaller.launchConfirmationIntent(
                throwingContext { IllegalStateException("binder dead") },
                confirmIntent,
            ),
        )
        assertEquals(
            UpdateFailureReason.INSTALL_FAILED,
            UpdateInstaller.launchConfirmationIntent(
                throwingContext { AndroidRuntimeException("calling startActivity failed") },
                confirmIntent,
            ),
        )
        assertEquals(
            UpdateFailureReason.INSTALL_FAILED,
            UpdateInstaller.launchConfirmationIntent(
                throwingContext { BadParcelableException("corrupted extras") },
                confirmIntent,
            ),
        )
        assertEquals(
            UpdateFailureReason.INSTALL_FAILED,
            UpdateInstaller.launchConfirmationIntent(
                throwingContext { ActivityNotFoundException("no installer activity") },
                confirmIntent,
            ),
        )
        assertEquals(
            UpdateFailureReason.INSTALL_BLOCKED,
            UpdateInstaller.launchConfirmationIntent(
                throwingContext { SecurityException("bal blocked") },
                confirmIntent,
            ),
        )

        // Caminho feliz: abre a confirmação e devolve null.
        assertNull(UpdateInstaller.launchConfirmationIntent(app, confirmIntent))
        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL.5101", started.action)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        // Fluxo integrado via UpdateRuntime.onSecondaryAction: abandona sessão e vira INSTALL_FAILED sem crashar.
        val v6 = sampleUpdate(versionCode = 6)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 505)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(505, confirmIntent, launchedFromReceiver = false),
        )
        UpdateRuntime.onSecondaryAction(throwingContext { AndroidRuntimeException("binder ipc error") })
        assertEquals(listOf(505), abandoned)
        assertEquals(
            UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_FAILED, v6),
            UpdateRuntime.state.value,
        )
        assertNull(UpdateRuntime.activeInstallUpdateForTest())
    }

    @Test(timeout = 30_000)
    fun `launchConfirmationIntent and UpdateInstallReceiver rethrow CancellationException`() {
        val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL.cancel")
        val launchCancelled = CancellationException("launch cancelled")
        try {
            UpdateInstaller.launchConfirmationIntent(
                throwingContext { launchCancelled },
                confirmIntent,
            )
            fail("launchConfirmationIntent deve relançar CancellationException")
        } catch (caught: CancellationException) {
            assertSame(launchCancelled, caught)
        }

        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }
        UpdateRuntime.onResumeInUpdatePanel(app)
        val receiverCancelled = CancellationException("receiver cancelled")
        try {
            UpdateInstallReceiver().onReceive(
                throwingContext { receiverCancelled },
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 601)
                    putExtra(Intent.EXTRA_INTENT, confirmIntent)
                },
            )
            fail("UpdateInstallReceiver deve relançar CancellationException")
        } catch (caught: CancellationException) {
            assertSame(receiverCancelled, caught)
        }
        assertTrue("CancellationException no receiver não deve emitir evento", events.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `cancelled activeJob before session registration clears activeInstallUpdate without blocking later retry`() {
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        val store = SharedPrefsUpdateCheckStore(app)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            assertEquals(v6, UpdateRuntime.activeInstallUpdateForTest())
            UpdateRuntime.cancelActiveJobForTest()
            onCreated(701)
            701
        }

        UpdateRuntime.startUpdate(app, v6)
        UpdateRuntime.awaitIdleForTest()

        assertNull("activeInstallUpdate não pode vazar após cancelamento antes do registro", UpdateRuntime.activeInstallUpdateForTest())
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(listOf(701), abandoned)

        // Sem vazamento de activeInstallUpdate, a substituição por v7 limpa 6.apk normalmente.
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
        assertFalse("6.apk órfão deve ser apagado quando activeInstallUpdate foi limpo", apk6.exists())
        assertTrue("7.apk deve permanecer", apk7.exists())

        // Nova tentativa posterior instala v7 normalmente.
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            onCreated(702)
            702
        }
        UpdateRuntime.startUpdate(app, v7)
        UpdateRuntime.awaitIdleForTest()
        assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.activeInstallUpdateForTest())

        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(702))
        assertEquals(UpdateCheckState.Installed(v7), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.activeInstallUpdateForTest())
    }

    @Test(timeout = 30_000)
    fun `stale cancelled job rejected in prepareAndRegisterSession does not clear activeInstallUpdate of newer attempt`() {
        val job1Entered = CountDownLatch(1)
        val releaseJob1 = CountDownLatch(1)
        val job1Exited = CountDownLatch(1)
        val job2Entered = CountDownLatch(1)
        val releaseJob2 = CountDownLatch(1)

        val (_, v6) = writeCachedApk(6)
        val (_, v7) = writeCachedApk(7)
        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            try {
                job1Entered.countDown()
                assertTrue(releaseJob1.await(5, TimeUnit.SECONDS))
                onCreated(801)
                801
            } finally {
                job1Exited.countDown()
            }
        }
        UpdateRuntime.startUpdate(app, v6)
        assertTrue(job1Entered.await(5, TimeUnit.SECONDS))

        // Substitui por uma nova tentativa (v7) que entra em voo com activeInstallUpdate = v7 e activeSessionId = -1.
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        SharedPrefsUpdateCheckStore(app).writeCachedUpdate(v7, manifestIssuedAt = 3_000L)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            job2Entered.countDown()
            assertTrue(releaseJob2.await(5, TimeUnit.SECONDS))
            onCreated(802)
            802
        }
        UpdateRuntime.startUpdate(app, v7)
        assertTrue(job2Entered.await(5, TimeUnit.SECONDS))
        assertEquals(v7, UpdateRuntime.activeInstallUpdateForTest())

        // Libera o job 1 obsoleto enquanto job 2 ainda tem activeSessionId == -1:
        // job 1 não pode limpar activeInstallUpdate do job 2 nem no prepareAndRegisterSession nem no finally.
        releaseJob1.countDown()
        assertTrue(job1Exited.await(5, TimeUnit.SECONDS))
        Thread.sleep(100L)
        assertEquals(v7, UpdateRuntime.activeInstallUpdateForTest())
        assertTrue("sessão obsoleta 801 deve ser abandonada", 801 in abandoned)
        assertFalse("sessão nova 802 não pode ser abandonada", 802 in abandoned)

        releaseJob2.countDown()
        UpdateRuntime.awaitIdleForTest()
        assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.activeInstallUpdateForTest())

        UpdateInstaller.dispatchInstallEvent(InstallCallbackEvent.Succeeded(802))
        assertEquals(UpdateCheckState.Installed(v7), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.activeInstallUpdateForTest())
    }

    @Test(timeout = 30_000)
    fun `UpdatePresentation guides manual permission path and storage cleanup`() {
        val v6 = sampleUpdate(versionCode = 6)

        val expectedPermissionMessage =
            "Não deu certo: não foi possível abrir a tela de permissão. Abra Configurações › Apps › Salão em Dia e ative 'Permitir desta fonte'."
        assertEquals(
            expectedPermissionMessage,
            formatInstallFailureMessage(UpdateFailureReason.PERMISSION_SETTINGS_UNAVAILABLE),
        )
        val permissionView = presentUpdateState(
            UpdateCheckState.InstallFailed(UpdateFailureReason.PERMISSION_SETTINGS_UNAVAILABLE, v6),
            installedVersionName = "0.5.100",
        )
        assertEquals(expectedPermissionMessage, permissionView.statusMessage)
        assertEquals(UpdateStatusTone.RED, permissionView.statusTone)
        assertTrue(permissionView.showCheckButton)
        assertEquals("Tentar de novo", permissionView.checkButtonLabel)

        val expectedStorageMessage =
            "Não deu certo: falta espaço livre no celular. Libere espaço e tente de novo."
        assertEquals(
            expectedStorageMessage,
            formatInstallFailureMessage(UpdateFailureReason.STORAGE_FULL),
        )
        val storageView = presentUpdateState(
            UpdateCheckState.InstallFailed(UpdateFailureReason.STORAGE_FULL, v6),
            installedVersionName = "0.5.100",
        )
        assertEquals(expectedStorageMessage, storageView.statusMessage)
        assertEquals(UpdateStatusTone.RED, storageView.statusTone)
        assertTrue(storageView.showCheckButton)
        assertEquals("Tentar de novo", storageView.checkButtonLabel)
    }
}
