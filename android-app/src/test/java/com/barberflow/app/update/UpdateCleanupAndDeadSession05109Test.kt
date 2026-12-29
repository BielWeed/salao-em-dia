package com.barberflow.app.update

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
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
class UpdateCleanupAndDeadSession05109Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val store: SharedPrefsUpdateCheckStore
        get() = SharedPrefsUpdateCheckStore(app)

    private val notifications: NotificationManager
        get() = app.getSystemService(NotificationManager::class.java)

    private val activeSessionIdField = UpdateRuntime::class.java
        .getDeclaredField("activeSessionId")
        .apply { isAccessible = true }

    private lateinit var testConfig: UpdateConfiguration
    private var nowMs: Long = 1_800_000_000_000L
    private var installedVersion: Int = 5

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
        UpdateBackgroundCheck.cancelAlarm(app)
        UpdateRuntime.resetForTest()
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        notifications.cancelAll()
        drainStartedActivities()
    }

    private fun resetEnvironment() {
        UpdateBackgroundCheck.cancelAlarm(app)
        UpdateRuntime.resetForTest()
        UpdateBackgroundCheck.alarmBackground = { it.run() }
        UpdateInstaller.receiverBackground = { it() }
        UpdateCleanup.updatesDir(app).deleteRecursively()
        app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        notifications.cancelAll()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
        nowMs = 1_800_000_000_000L
        installedVersion = 5
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { nowMs }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }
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
        expiresAt: Long = nowMs + 86_400_000L,
    ): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/v$versionCode.apk",
        sha256 = sha256Hex(apkBytes(versionCode)),
        expiresAt = expiresAt,
    )

    private fun writeCachedApk(
        versionCode: Int,
        expiresAt: Long = nowMs + 86_400_000L,
    ): Pair<File, VerifiedUpdate> {
        val bytes = apkBytes(versionCode)
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val file = File(dir, "$versionCode.apk").apply { writeBytes(bytes) }
        return file to sampleUpdate(versionCode = versionCode, expiresAt = expiresAt)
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

    private fun seedAwaitingSession(update: VerifiedUpdate, sessionId: Int) {
        ActiveInstallSessionStore.save(app, sessionId = sessionId, update = update, createdAtMs = nowMs)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = sessionId)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(
                sessionId = sessionId,
                confirmIntent = Intent("test.confirm.$sessionId"),
                launchedFromReceiver = false,
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `ACTION_MY_PACKAGE_REPLACED keeps part file during active download and cleans when idle`() {
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val olderApk = File(dir, "4.apk").apply { writeBytes(apkBytes(4)) }
        val currentApk = File(dir, "5.apk").apply { writeBytes(apkBytes(5)) }
        val partFile = File(dir, "6.apk.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val newerApk = File(dir, "7.apk").apply { writeBytes(apkBytes(7)) }
        val v6 = sampleUpdate(versionCode = 6)

        val downloadEntered = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)
        try {
            UpdateRuntime.setAvailableUpdateForTest(v6)
            UpdateRuntime.apkDownloader = { _, _, _, _ ->
                downloadEntered.countDown()
                releaseDownload.await(5, TimeUnit.SECONDS)
                throw UpdateDownloadException(UpdateDownloadFailure.NETWORK_ERROR, "offline")
            }
            UpdateRuntime.startUpdate(app, v6)
            assertTrue("download deve iniciar", downloadEntered.await(5, TimeUnit.SECONDS))

            assertEquals(0, UpdateRuntime.cleanOldUpdatesAfterPackageReplaced(app))
            UpdateCheckReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertTrue(".part não pode ser apagado durante download", partFile.exists())
            assertTrue("4.apk não deve ser apagado durante download", olderApk.exists())
            assertTrue("5.apk não deve ser apagado durante download", currentApk.exists())
            assertTrue("7.apk deve permanecer", newerApk.exists())

            releaseDownload.countDown()
            UpdateRuntime.awaitIdleForTest()
            assertEquals(
                UpdateCheckState.InstallFailed(UpdateFailureReason.DOWNLOAD_NETWORK, v6),
                UpdateRuntime.state.value,
            )
            assertTrue(".part ainda deve existir antes da faxina ociosa", partFile.exists())

            UpdateCheckReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertFalse("ocioso deve apagar .part", partFile.exists())
            assertFalse("ocioso deve apagar 4.apk", olderApk.exists())
            assertFalse("ocioso deve apagar 5.apk", currentApk.exists())
            assertTrue("ocioso deve preservar 7.apk futuro", newerApk.exists())
            assertEquals(0, UpdateRuntime.cleanOldUpdatesAfterPackageReplaced(app))
        } finally {
            releaseDownload.countDown()
        }
    }

    @Test(timeout = 30_000)
    fun `dead session cleanup ignores stale sessionId when newer session 99 became active`() {
        val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // (a) Caminho onResumeInUpdatePanelFromUi.
            val (apk6a, v6) = writeCachedApk(6)
            val (apk7a, v7) = writeCachedApk(7)
            val abandonedUi = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedUi += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            UpdateRuntime.sessionInfoChecker = { _, id ->
                assertScopeLockIsFree("sessionInfoChecker")
                if (id == 91) {
                    seedAwaitingSession(v7, sessionId = 99)
                    false
                } else {
                    id == 99
                }
            }
            seedAwaitingSession(v6, sessionId = 91)
            val epoch1 = UpdateRuntime.markPanelResumed()
            val job1 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch1) }
            awaitJobsWithMainDrain(job1)
            assertTrue("sessão 99 não pode ser abandonada nem a 91 stale", abandonedUi.isEmpty())
            assertNull(shadowOf(app).nextStartedActivity)
            assertEquals(99, activeSessionIdField.getInt(UpdateRuntime))
            assertEquals(99, ActiveInstallSessionStore.read(app)?.sessionId)
            assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
            assertTrue("confirmIntent da sessão 99 deve permanecer", UpdateRuntime.hasPendingConfirmationForTest())
            assertTrue(apk6a.exists())
            assertTrue(apk7a.exists())

            // Handoff da sessão 91 foi concluído no finally: nova retomada abre a sessão 99 normalmente.
            val epoch2 = UpdateRuntime.markPanelResumed()
            val job2 = uiScope.launch { UpdateRuntime.onResumeInUpdatePanelFromUi(app, epoch2) }
            awaitJobsWithMainDrain(job2)
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull("handoff concluído permite abrir sessão 99", launched)
            assertEquals("test.confirm.99", launched.action)

            // (b) Caminho síncrono onResumeInUpdatePanel.
            resetEnvironment()
            val (apk6b, v6b) = writeCachedApk(6)
            val (_, v7b) = writeCachedApk(7)
            val abandonedSync = Collections.synchronizedList(mutableListOf<Int>())
            UpdateRuntime.sessionAbandoner = { _, id ->
                abandonedSync += id
                assertScopeLockIsFree("sessionAbandoner")
            }
            UpdateRuntime.sessionInfoChecker = { _, id ->
                assertScopeLockIsFree("sessionInfoChecker")
                if (id == 92) {
                    seedAwaitingSession(v7b, sessionId = 99)
                    false
                } else {
                    id == 99
                }
            }
            seedAwaitingSession(v6b, sessionId = 92)
            UpdateRuntime.onResumeInUpdatePanel(app)
            assertTrue(abandonedSync.isEmpty())
            assertNull(shadowOf(app).nextStartedActivity)
            assertEquals(99, activeSessionIdField.getInt(UpdateRuntime))
            assertEquals(99, ActiveInstallSessionStore.read(app)?.sessionId)
            assertEquals(UpdateCheckState.AwaitingConfirmation(v7b), UpdateRuntime.state.value)
            assertTrue(UpdateRuntime.hasPendingConfirmationForTest())
            assertTrue(apk6b.exists())
        } finally {
            uiScope.cancel()
        }
    }

    @Test(timeout = 30_000)
    fun `dead session with expired offer abandons session deletes apk and transitions to Failed EXPIRED`() {
        val (apk6, v6) = writeCachedApk(versionCode = 6, expiresAt = nowMs + 60_000L)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandoned += id
            assertScopeLockIsFree("sessionAbandoner")
        }
        UpdateRuntime.sessionInfoChecker = { _, _ ->
            assertScopeLockIsFree("sessionInfoChecker")
            // Expira após onResumeInUpdatePanelInternal para exercitar o ramo dentro de cleanupDeadInstallSession.
            nowMs = v6.expiresAt + 1_000L
            false
        }
        seedAwaitingSession(v6, sessionId = 61)

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(listOf(61), abandoned)
        assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse("APK expirado deve ser apagado", apk6.exists())
    }

    @Test(timeout = 30_000)
    fun `dead session with withdrawn offer abandons session deletes apk and transitions to UpToDate`() {
        // Subcaso 1: sem substituta em cache — limpa notificação de v6 e grava lastWithdrawnIssuedAt.
        val (apk6, v6) = writeCachedApk(6)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = 5, manifestIssuedAt = 2_000L))
        assertNotNull(shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID))
        assertEquals(6, store.readLastNotifiedVersionCode())
        assertEquals(2_000L, store.readLastNotifiedManifestIssuedAt())
        seedAwaitingSession(v6, sessionId = 62)
        assertTrue(store.admitManifestIssuedAt(3_000L))
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandoned += id
            assertScopeLockIsFree("sessionAbandoner")
        }
        UpdateRuntime.sessionInfoChecker = { _, _ ->
            assertScopeLockIsFree("sessionInfoChecker")
            false
        }

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(listOf(62), abandoned)
        assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse("APK retirado deve ser apagado", apk6.exists())
        assertNull(
            "notificação de v6 retirada deve sair da bandeja",
            shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID),
        )
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())

        // Subcaso 2 (K4m): v6 (2_000L) substituída no cache por v7 (3_000L) com notificação ativa de v7.
        resetEnvironment()
        val (apk6b, v6b) = writeCachedApk(6)
        val (apk7b, v7b) = writeCachedApk(7)
        val abandonedB = Collections.synchronizedList(mutableListOf<Int>())
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6b, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6b, sessionId = 66)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7b, manifestIssuedAt = 3_000L))
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6b), UpdateRuntime.state.value)
        assertEquals(v7b, store.readCachedUpdate())
        assertTrue(
            UpdateNotification(app).notifyIfNew(
                v7b,
                installedVersionCode = 5,
                manifestIssuedAt = 3_000L,
                requireActiveOffer = true,
            ),
        )
        assertNotNull(shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID))
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandonedB += id
            assertScopeLockIsFree("sessionAbandoner")
        }
        UpdateRuntime.sessionInfoChecker = { _, _ ->
            assertScopeLockIsFree("sessionInfoChecker")
            false
        }

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(listOf(66), abandonedB)
        assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(UpdateCheckState.Available(v7b), UpdateRuntime.state.value)
        assertEquals(v7b, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(v7b, store.readCachedUpdate())
        assertFalse("6.apk retirado deve ser apagado", apk6b.exists())
        assertTrue("7.apk deve ser preservado", apk7b.exists())
        assertNotNull(
            "notificação ativa de v7 deve permanecer",
            shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID),
        )
        assertFalse(store.isNotificationCleared())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        assertTrue(
            UpdateRuntime.withOfferStateLock {
                UpdateRuntime.isActiveNonWithdrawnOfferLocked(app, v7b, 3_000L)
            },
        )
        assertFalse(
            "v7 já avisada no mesmo carimbo não duplica",
            UpdateNotification(app).notifyIfNew(v7b, installedVersionCode = 5, manifestIssuedAt = 3_000L),
        )
    }

    @Test(timeout = 30_000)
    fun `dead session with newer cached offer v7 transitions to Available v7 and deletes v6 apk`() {
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 63)
        // K4m mantém AwaitingConfirmation(v6) enquanto v7 entra no cache com o mesmo carimbo (sem retirada).
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 2_000L))
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertEquals(v7, store.readCachedUpdate())
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandoned += id
            assertScopeLockIsFree("sessionAbandoner")
        }
        UpdateRuntime.sessionInfoChecker = { _, _ ->
            assertScopeLockIsFree("sessionInfoChecker")
            false
        }

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(listOf(63), abandoned)
        assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(v7, store.readCachedUpdate())
        assertFalse("6.apk deve ser apagado ao promover v7", apk6.exists())
        assertTrue("7.apk deve ser preservado", apk7.exists())
    }

    @Test(timeout = 30_000)
    fun `dead session for already installed version abandons session deletes apk and transitions to UpToDate`() {
        // Grava v5 (< 6) no cache para discriminar clearCachedUpdateIfAtMost(6) de clearCachedUpdateIfVersion(6).
        val (apk6, v6) = writeCachedApk(6)
        val v5 = sampleUpdate(versionCode = 5)
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v5, manifestIssuedAt = 2_000L)
        seedAwaitingSession(v6, sessionId = 64)
        installedVersion = 6
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandoned += id
            assertScopeLockIsFree("sessionAbandoner")
        }
        UpdateRuntime.sessionInfoChecker = { _, _ ->
            assertScopeLockIsFree("sessionInfoChecker")
            false
        }

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(listOf(64), abandoned)
        assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
        assertNull(ActiveInstallSessionStore.read(app))
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse("6.apk já instalado deve ser apagado", apk6.exists())

        // Subcaso: já instalada v6 com oferta mais nova v7 válida em cache preserva v7 e promove Available(v7).
        resetEnvironment()
        val (apk6b, v6b) = writeCachedApk(6)
        val (apk7b, v7b) = writeCachedApk(7)
        val abandonedB = Collections.synchronizedList(mutableListOf<Int>())
        store.writeCachedUpdate(v7b, manifestIssuedAt = 2_000L)
        seedAwaitingSession(v6b, sessionId = 65)
        installedVersion = 6
        UpdateRuntime.sessionAbandoner = { _, id ->
            abandonedB += id
            assertScopeLockIsFree("sessionAbandoner")
        }
        UpdateRuntime.sessionInfoChecker = { _, _ ->
            assertScopeLockIsFree("sessionInfoChecker")
            false
        }

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(listOf(65), abandonedB)
        assertEquals(-1, activeSessionIdField.getInt(UpdateRuntime))
        assertNull(ActiveInstallSessionStore.read(app))
        assertEquals(UpdateCheckState.Available(v7b), UpdateRuntime.state.value)
        assertEquals(v7b, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(v7b, store.readCachedUpdate())
        assertFalse("6.apk já instalado deve ser apagado", apk6b.exists())
        assertTrue("7.apk futuro deve ser preservado", apk7b.exists())
    }
}
