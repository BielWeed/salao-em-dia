package com.barberflow.app.update

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class UpdateInstallerTest {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        UpdateRuntime.resetForTest()
        UpdateInstaller.receiverBackground = { it() }
    }

    @After
    fun tearDown() {
        UpdateRuntime.resetForTest()
    }

    @Test(timeout = 30_000)
    fun `manifest declares install packages permission and unexported receiver`() {
        @Suppress("DEPRECATION")
        val pkgInfo = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val requested = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "AndroidManifest deve declarar REQUEST_INSTALL_PACKAGES",
            "android.permission.REQUEST_INSTALL_PACKAGES" in requested,
        )

        val component = ComponentName(app, UpdateInstallReceiver::class.java)
        @Suppress("DEPRECATION")
        val receiverInfo = app.packageManager.getReceiverInfo(component, 0)
        assertFalse("UpdateInstallReceiver não pode ser exportado", receiverInfo.exported)
    }

    @Test(timeout = 30_000)
    fun `commit pending intent is explicit and uses FLAG_MUTABLE on API 31 plus`() {
        val intent = UpdateInstaller.createCommitIntent(app, expectedVersionCode = 6)
        assertEquals(UpdateInstallReceiver::class.java.name, intent.component?.className)
        assertEquals(UpdateInstaller.ACTION_INSTALL_RESULT, intent.action)
        assertEquals(6, intent.getIntExtra(UpdateInstaller.EXTRA_EXPECTED_VERSION_CODE, -1))

        val flagsApi34 = UpdateInstaller.pendingIntentFlags()
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE, flagsApi34)

        val pendingIntent = UpdateInstaller.createCommitPendingIntent(app, sessionId = 42, expectedVersionCode = 6)
        assertNotNull(pendingIntent)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [30])
    fun `commit pending intent omits FLAG_MUTABLE below API 31`() {
        val flagsApi30 = UpdateInstaller.pendingIntentFlags()
        assertEquals(PendingIntent.FLAG_UPDATE_CURRENT, flagsApi30)
        assertEquals(0, flagsApi30 and PendingIntent.FLAG_MUTABLE)

        val pendingIntent = UpdateInstaller.createCommitPendingIntent(app, sessionId = 43, expectedVersionCode = 6)
        assertNotNull(pendingIntent)
    }

    @Test(timeout = 30_000)
    fun `receiver launches Android confirmation intent with NEW_TASK on STATUS_PENDING_USER_ACTION`() {
        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }
        UpdateRuntime.onResumeInUpdatePanel(app)

        val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")
        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 77)
            putExtra(Intent.EXTRA_INTENT, confirmIntent)
        }

        UpdateInstallReceiver().onReceive(app, broadcast)

        val started = shadowOf(app).nextStartedActivity
        assertNotNull("receiver deve abrir a tela de confirmação do Android", started)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", started.action)
        assertTrue(
            "EXTRA_INTENT deve receber FLAG_ACTIVITY_NEW_TASK",
            (started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
        )
        assertEquals(1, events.size)
        val pending = events.single() as InstallCallbackEvent.PendingUserAction
        assertEquals(77, pending.sessionId)
        assertTrue(pending.launchedFromReceiver)
        assertNotNull(pending.confirmIntent)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", pending.confirmIntent?.action)
    }

    @Test(timeout = 30_000)
    fun `background confirmation intent is stored in UpdateRuntime and opened once on resume`() {
        val sampleUpdate = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.5.0",
            downloadUrl = "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            sha256 = "a".repeat(64),
            expiresAt = System.currentTimeMillis() + 86_400_000L,
        )
        UpdateRuntime.setAwaitingInstallForTest(sampleUpdate, sessionId = 88)

        val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")
        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 88)
            putExtra(Intent.EXTRA_INTENT, confirmIntent)
        }

        // App em segundo plano (UpdatePanel não está em ON_RESUME): receiver não tenta startActivity
        // para evitar bloqueio BAL silencioso no Android 10–16.
        UpdateInstallReceiver().onReceive(app, broadcast)
        assertNull("receiver em segundo plano não deve chamar startActivity", shadowOf(app).nextStartedActivity)

        // Ao voltar para o UpdatePanel (ON_RESUME), abre a tela de confirmação do Android uma única vez.
        UpdateRuntime.onResumeInUpdatePanel(app)
        val resumedLaunch = shadowOf(app).nextStartedActivity
        assertNotNull("ON_RESUME deve abrir o confirmIntent guardado", resumedLaunch)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", resumedLaunch.action)

        // Novo ON_RESUME não pode reabrir em loop.
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull("confirmIntent só deve ser aberto uma vez", shadowOf(app).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun `receiver skips startActivity when screen is non-interactive even if panel is resumed and opens once on resume`() {
        val sampleUpdate = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.5.0",
            downloadUrl = "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            sha256 = "a".repeat(64),
            expiresAt = System.currentTimeMillis() + 86_400_000L,
        )
        val powerManager = app.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).turnScreenOn(false)
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(sampleUpdate, sessionId = 90)

        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 90)
            putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL"))
        }
        UpdateInstallReceiver().onReceive(app, broadcast)
        assertNull("tela apagada não deve tentar startActivity no receiver", shadowOf(app).nextStartedActivity)

        shadowOf(powerManager).turnScreenOn(true)
        UpdateRuntime.onResumeInUpdatePanel(app)
        val resumed = shadowOf(app).nextStartedActivity
        assertNotNull("ON_RESUME com tela ligada deve abrir o confirmIntent guardado", resumed)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", resumed.action)

        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun `receiver runs work on receiverBackground and skips dispatch when selfUpdateEnabled is false`() {
        val queued = mutableListOf<() -> Unit>()
        UpdateInstaller.receiverBackground = { task -> queued.add(task) }
        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }

        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 15)
        }

        UpdateRuntime.selfUpdateEnabled = { false }
        UpdateInstallReceiver().onReceive(app, broadcast)
        assertTrue("selfUpdateEnabled=false não deve agendar trabalho", queued.isEmpty())
        assertTrue(events.isEmpty())

        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateInstallReceiver().onReceive(app, broadcast)
        assertEquals(1, queued.size)
        assertTrue("trabalho deve rodar no executor em segundo plano", events.isEmpty())

        queued.single().invoke()
        assertEquals(listOf(InstallCallbackEvent.Succeeded(15)), events)
    }

    @Test(timeout = 30_000)
    fun `receiver maps STATUS_FAILURE_TIMEOUT to INSTALL_CANCELLED on API 34 plus`() {
        assertEquals(
            UpdateFailureReason.INSTALL_CANCELLED,
            mapPackageInstallerStatusToFailure(PackageInstaller.STATUS_FAILURE_TIMEOUT),
        )
        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }
        UpdateInstallReceiver().onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_TIMEOUT)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 13)
            },
        )
        assertEquals(
            listOf(InstallCallbackEvent.Failed(13, UpdateFailureReason.INSTALL_CANCELLED)),
            events,
        )
    }

    @Test(timeout = 30_000)
    @Config(sdk = [33])
    fun `mapPackageInstallerStatusToFailure keeps status 8 as INSTALL_FAILED below API 34`() {
        assertEquals(
            UpdateFailureReason.INSTALL_FAILED,
            mapPackageInstallerStatusToFailure(PackageInstaller.STATUS_FAILURE_TIMEOUT),
        )
    }

    @Test(timeout = 30_000)
    fun `button in awaiting confirmation opens stored confirm intent once without looping on resume`() {
        val sampleUpdate = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.5.0",
            downloadUrl = "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            sha256 = "a".repeat(64),
            expiresAt = System.currentTimeMillis() + 86_400_000L,
        )
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(sampleUpdate, sessionId = 89)

        val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")
        val broadcast = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 89)
            putExtra(Intent.EXTRA_INTENT, confirmIntent)
        }
        UpdateInstallReceiver().onReceive(app, broadcast)
        assertNotNull(shadowOf(app).nextStartedActivity)

        // Como o painel já estava em primeiro plano, o próximo ON_RESUME não reabre sozinho.
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull(shadowOf(app).nextStartedActivity)

        // Tocar no botão do estado "Toque em Atualizar na tela do Android" abre o confirmIntent guardado.
        UpdateRuntime.onSecondaryAction(app)
        val buttonLaunch = shadowOf(app).nextStartedActivity
        assertNotNull("toque no botão deve abrir o confirmIntent guardado", buttonLaunch)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", buttonLaunch.action)
    }

    @Test(timeout = 30_000)
    fun `install abandons previous pending session before creating another`() {
        val apkFile = File(app.cacheDir, "dummy-update.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x01, 0x02))
        }
        try {
            val packageInstaller = app.packageManager.packageInstaller
            val firstSession = UpdateInstaller.install(app, apkFile, expectedVersionCode = 6)
            assertNotNull("primeira sessão deve existir", packageInstaller.getSessionInfo(firstSession))

            val secondSession = UpdateInstaller.install(
                context = app,
                apkFile = apkFile,
                expectedVersionCode = 6,
                previousSessionId = firstSession,
            )

            assertNotEquals(firstSession, secondSession)
            assertNull("sessão anterior deve ser abandonada", packageInstaller.getSessionInfo(firstSession))
            assertEquals(listOf(secondSession), packageInstaller.mySessions.map { it.sessionId })
        } finally {
            apkFile.delete()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver delivers success and mapped failures and ignores foreign actions`() {
        val events = mutableListOf<InstallCallbackEvent>()
        UpdateInstaller.setEventListener { events.add(it) }
        val receiver = UpdateInstallReceiver()

        receiver.onReceive(app, Intent("com.other.ACTION"))
        assertTrue(events.isEmpty())

        receiver.onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 10)
            },
        )
        receiver.onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 11)
            },
        )
        receiver.onReceive(
            app,
            Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_STORAGE)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, 12)
            },
        )

        assertEquals(
            listOf(
                InstallCallbackEvent.Succeeded(10),
                InstallCallbackEvent.Failed(11, UpdateFailureReason.INSTALL_CANCELLED),
                InstallCallbackEvent.Failed(12, UpdateFailureReason.STORAGE_FULL),
            ),
            events,
        )
    }

    @Test(timeout = 30_000)
    fun `openUnknownSourcesSettings opens ACTION_MANAGE_UNKNOWN_APP_SOURCES for app package`() {
        assertTrue(UpdateInstaller.openUnknownSourcesSettings(app))
        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, started.action)
        assertEquals(Uri.parse("package:${app.packageName}"), started.data)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [26])
    fun `apk inspector extracts legacy signatures and versionCode on API 26`() {
        val info = PackageInfo().apply {
            packageName = "com.barberflow.app"
            @Suppress("DEPRECATION")
            versionCode = 9
            @Suppress("DEPRECATION")
            signatures = arrayOf(Signature(byteArrayOf(0x01, 0x02, 0x03, 0x04)))
        }

        val extracted = UpdateApkValidator.extractArchiveInfo(info)
        assertNotNull(extracted)
        assertEquals("com.barberflow.app", extracted!!.packageName)
        assertEquals(9L, extracted.versionCode)
        assertEquals(1, extracted.signingCertDigests.size)
        assertEquals(64, extracted.signingCertDigests.single().length)
    }

    @Test(timeout = 30_000)
    @Config(sdk = [28])
    fun `apk inspector falls back to GET_SIGNATURES on API 28 when signingInfo is null`() {
        val certBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        val expectedDigest = MessageDigest.getInstance("SHA-256").digest(certBytes).toLowerHex()
        val requestedFlags = mutableListOf<Int>()

        @Suppress("DEPRECATION")
        val inspector = AndroidApkInspector(app) { _, _, flag ->
            requestedFlags.add(flag)
            when (flag) {
                PackageManager.GET_SIGNING_CERTIFICATES -> PackageInfo().apply {
                    packageName = "com.barberflow.app"
                    longVersionCode = 6L
                    signingInfo = null
                }
                PackageManager.GET_SIGNATURES -> PackageInfo().apply {
                    packageName = "com.barberflow.app"
                    longVersionCode = 6L
                    signingInfo = null
                    signatures = arrayOf(Signature(certBytes))
                }
                else -> null
            }
        }

        val extracted = inspector.readArchive(File(app.cacheDir, "fake-api28.apk"))
        assertNotNull(extracted)
        assertEquals("com.barberflow.app", extracted!!.packageName)
        assertEquals(6L, extracted.versionCode)
        assertEquals(setOf(expectedDigest), extracted.signingCertDigests)
        @Suppress("DEPRECATION")
        assertEquals(
            listOf(PackageManager.GET_SIGNING_CERTIFICATES, PackageManager.GET_SIGNATURES),
            requestedFlags,
        )
    }

    @Test(timeout = 30_000)
    fun `apk inspector extracts longVersionCode on API 28 plus`() {
        val info = PackageInfo().apply {
            packageName = "com.barberflow.app"
            longVersionCode = 12L
        }
        assertEquals(12L, UpdateApkValidator.extractLongVersionCode(info))
    }

    @Test(timeout = 30_000)
    fun `shared prefs update check store persists timestamp`() {
        val store = SharedPrefsUpdateCheckStore(app)
        assertEquals(0L, store.readLastCheckMs())
        store.writeLastCheckMs(1_234_567_890L)
        assertEquals(1_234_567_890L, SharedPrefsUpdateCheckStore(app).readLastCheckMs())
    }

    @Test(timeout = 30_000)
    fun `BAL race when panel pauses between check and startActivity marks confirmation for resume and opens once on return`() {
        val nowMs = 1_800_000_000_000L
        val sampleUpdate = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.5.0",
            downloadUrl = "https://github.com/BielWeed/bgod/releases/download/v0.5.0/app.apk",
            sha256 = "a".repeat(64),
            expiresAt = nowMs + 86_400_000L,
        )
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.installedVersionCodeProvider = { 5 }

        // Subcaso 1: usuário sai/apaga a tela ENTRE o check e o retorno de startActivity (BAL silencioso no Android 10–16).
        UpdateRuntime.onResumeInUpdatePanel(app)
        UpdateRuntime.setAwaitingInstallForTest(sampleUpdate, sessionId = 91)
        val pausingContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startActivity(intent: Intent) {
                // Simula o sistema pausando o painel enquanto startActivity do receiver é bloqueado silenciosamente.
                UpdateRuntime.onPauseInUpdatePanel()
            }
        }
        val broadcast1 = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 91)
            putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.1"))
        }
        UpdateInstallReceiver().onReceive(pausingContext, broadcast1)
        assertNull("startActivity do receiver não abriu a tela real", shadowOf(app).nextStartedActivity)

        UpdateRuntime.onResumeInUpdatePanel(app)
        val reopened1 = shadowOf(app).nextStartedActivity
        assertNotNull("ao voltar ao UpdatePanel deve abrir a confirmação uma vez", reopened1)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL.1", reopened1.action)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull("não pode reabrir em loop", shadowOf(app).nextStartedActivity)

        // Subcaso 2: ON_PAUSE chega logo após o receiver retornar sem exceção.
        UpdateRuntime.setAwaitingInstallForTest(sampleUpdate, sessionId = 92)
        val broadcast2 = Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 92)
            putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.2"))
        }
        UpdateInstallReceiver().onReceive(app, broadcast2)
        assertNotNull(shadowOf(app).nextStartedActivity)

        UpdateRuntime.onPauseInUpdatePanel()
        UpdateRuntime.onResumeInUpdatePanel(app)
        val reopened2 = shadowOf(app).nextStartedActivity
        assertNotNull("ON_PAUSE após call do receiver reabre uma vez ao retornar", reopened2)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL.2", reopened2.action)
        UpdateRuntime.onResumeInUpdatePanel(app)
        assertNull("segunda retomada não reabre", shadowOf(app).nextStartedActivity)
    }

    @Test(timeout = 30_000)
    fun `receiver restores persisted session after process death for pending user action and terminal failure`() {
        val nowMs = 1_800_000_000_000L
        val sampleUpdate = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.5.0",
            downloadUrl = "https://updates.example.test/v6.apk",
            sha256 = "a".repeat(64),
            expiresAt = nowMs + 86_400_000L,
        )
        val store = SharedPrefsUpdateCheckStore(app)
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val apkFile = File(dir, "6.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        val previousSessionInfoChecker = UpdateRuntime.sessionInfoChecker
        try {
            store.writeCachedUpdate(sampleUpdate, 2_000L)
            ActiveInstallSessionStore.save(app, sessionId = 101, update = sampleUpdate, createdAtMs = nowMs)

            // Simula morte do processo mantendo SharedPreferences intacto.
            UpdateRuntime.resetForTest()
            UpdateInstaller.receiverBackground = { it() }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            UpdateRuntime.sessionInfoChecker = { _, id -> id == 101 }

            // ID de sessão divergente nunca restaura sessão persistida.
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_BLOCKED)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 999)
                },
            )
            assertNotNull("sessão persistida 101 permanece após broadcast de outra sessão", ActiveInstallSessionStore.read(app))

            // STATUS_PENDING_USER_ACTION recriando o processo em background restaura e guarda confirmIntent para ON_RESUME.
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 101)
                    putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL.101"))
                },
            )
            assertNull("em background não tenta startActivity", shadowOf(app).nextStartedActivity)
            assertEquals(UpdateCheckState.AwaitingConfirmation(sampleUpdate), UpdateRuntime.state.value)
            assertTrue("confirmIntent deve ficar salvo para ON_RESUME", UpdateRuntime.hasPendingConfirmationForTest())
            UpdateRuntime.onResumeInUpdatePanel(app)
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull("ON_RESUME abre confirmIntent da sessão restaurada", launched)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL.101", launched.action)

            // Nova morte de processo seguida por falha final (refetchReason) reflete falha e limpa APK, cache e sessão.
            UpdateRuntime.resetForTest()
            UpdateInstaller.receiverBackground = { it() }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            UpdateRuntime.sessionInfoChecker = { _, id -> id == 101 }
            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_BLOCKED)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 101)
                },
            )
            assertEquals(
                UpdateCheckState.InstallFailed(UpdateFailureReason.INSTALL_BLOCKED, sampleUpdate),
                UpdateRuntime.state.value,
            )
            assertNull("sessão persistida deve ser limpa na falha final", ActiveInstallSessionStore.read(app))
            assertNull("cache deve ser limpo em INSTALL_BLOCKED", store.readCachedUpdate())
            assertFalse("APK em cache deve ser apagado em INSTALL_BLOCKED", apkFile.exists())
        } finally {
            UpdateRuntime.sessionInfoChecker = previousSessionInfoChecker
            apkFile.delete()
            app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @Test(timeout = 30_000)
    fun `receiver restores persisted session on success after process death and clears persisted state`() {
        val nowMs = 1_800_000_000_000L
        val sampleUpdate = VerifiedUpdate(
            versionCode = 6,
            versionName = "0.5.0",
            downloadUrl = "https://updates.example.test/v6.apk",
            sha256 = "a".repeat(64),
            expiresAt = nowMs + 86_400_000L,
        )
        val store = SharedPrefsUpdateCheckStore(app)
        try {
            store.writeCachedUpdate(sampleUpdate, 2_000L)
            ActiveInstallSessionStore.save(app, sessionId = 102, update = sampleUpdate, createdAtMs = nowMs)

            UpdateRuntime.resetForTest()
            UpdateInstaller.receiverBackground = { it() }
            UpdateRuntime.clockMillis = { nowMs }
            UpdateRuntime.installedVersionCodeProvider = { 5 }

            UpdateInstallReceiver().onReceive(
                app,
                Intent(UpdateInstaller.ACTION_INSTALL_RESULT).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 102)
                },
            )

            assertEquals(UpdateCheckState.Installed(sampleUpdate), UpdateRuntime.state.value)
            assertNull("sessão persistida deve ser limpa no sucesso", ActiveInstallSessionStore.read(app))
            assertNull("cache da versão instalada deve ser limpo", store.readCachedUpdate())
        } finally {
            app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }
}
