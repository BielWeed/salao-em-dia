package com.barberflow.app.update

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

/**
 * Lote 05111: protecao CAS contra TOCTOU entre `scopeLock` e `UpdateNotification.LOCK`
 * ao limpar avisos de versao retirada.
 *
 * Cobre:
 * - CAS direto em [UpdateNotification.clearIfWithdrawn] (`0 -> v7@3_000L`,
 *   `v6@1_000L -> v7@3_000L`, republicacao `v6@1_000L -> v6@3_000L`, mismatch de carimbo,
 *   correspondencia exata com idempotencia e compatibilidade com defaults nulos);
 * - snapshot numerico (incluindo `0`/`0L`) em [UpdateRuntime.publishBackgroundNoUpdateWithNoticeSnapshot];
 * - preservacao deterministica (sem sleep/flake) de `v7@3_000L` (ou `v6@3_000L` republicada)
 *   postada na janela entre `scopeLock` e `UpdateNotification.LOCK` em:
 *   `hydrateCachedUpdate` (ambos os ramos), `UpdateBackgroundCheck.runIfDue`,
 *   `cleanupDeadInstallSession`, `executeStartupTasks` e `checkForUpdatesLocked`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateClearWithdrawnCas05111Test {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    private val prefs
        get() = app.getSharedPreferences(SharedPrefsUpdateCheckStore.PREFS_NAME, Context.MODE_PRIVATE)

    private val store: SharedPrefsUpdateCheckStore
        get() = SharedPrefsUpdateCheckStore(app)

    private val notifications: NotificationManager
        get() = app.getSystemService(NotificationManager::class.java)

    private lateinit var testConfig: UpdateConfiguration
    private val baseNowMs = 1_800_000_000_000L
    private val installedVersion = 5

    @Before
    fun setUp() {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        testConfig = UpdateConfiguration(
            manifestUrl = "https://updates.example.test/manifest.json",
            publicKey = Base64.getEncoder().encodeToString(keyPair.public.encoded),
        )
        resetScenario()
    }

    @After
    fun tearDown() {
        UpdateBackgroundCheck.cancelAlarm(app)
        UpdateBackgroundCheck.resetForTest()
        UpdateRuntime.resetForTest()
        ActiveInstallSessionStore.clear(app)
        UpdateCleanup.updatesDir(app).deleteRecursively()
        prefs.edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
    }

    private fun resetScenario() {
        UpdateBackgroundCheck.cancelAlarm(app)
        UpdateBackgroundCheck.resetForTest()
        UpdateRuntime.resetForTest()
        ActiveInstallSessionStore.clear(app)
        UpdateCleanup.updatesDir(app).deleteRecursively()
        prefs.edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
        shadowOf(notifications).setNotificationsEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { baseNowMs }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }
        UpdateBackgroundCheck.alarmBackground = { it.run() }
        UpdateInstaller.receiverBackground = { it() }
    }

    private fun apkBytes(tag: Int): ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04, tag.toByte())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun sampleUpdate(versionCode: Int): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/releases/v$versionCode.apk",
        sha256 = sha256Hex(apkBytes(versionCode)),
        expiresAt = baseNowMs + 30L * 86_400_000L,
    )

    private fun writeCachedApk(versionCode: Int): Pair<File, VerifiedUpdate> {
        val bytes = apkBytes(versionCode)
        val dir = UpdateCleanup.updatesDir(app).apply { mkdirs() }
        val file = File(dir, "$versionCode.apk").apply { writeBytes(bytes) }
        return file to sampleUpdate(versionCode)
    }

    private fun seedAwaitingSession(update: VerifiedUpdate, sessionId: Int) {
        ActiveInstallSessionStore.save(app, sessionId = sessionId, update = update, createdAtMs = baseNowMs)
        UpdateRuntime.setAwaitingInstallForTest(update, sessionId = sessionId)
        UpdateInstaller.dispatchInstallEvent(
            InstallCallbackEvent.PendingUserAction(
                sessionId = sessionId,
                confirmIntent = Intent("test.confirm.$sessionId"),
                launchedFromReceiver = false,
            ),
        )
    }

    private fun trayNotice(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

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
        assertFalse("$label nao pode bloquear scopeLock", probe.isAlive)
        assertNull("$label nao deve gerar erro no probe", errorRef.get())
        assertTrue("$label deve rodar fora de scopeLock", acquired.get())
    }

    private fun assertV7NoticeIntact(label: String) {
        assertNotNull("$label: aviso de v7 deve permanecer intacto na bandeja", trayNotice())
        assertFalse("$label: aviso de v7 nao pode ser marcado como limpo", store.isNotificationCleared())
        assertEquals("$label: versao avisada deve ser v7", 7, store.readLastNotifiedVersionCode())
        assertEquals("$label: carimbo do aviso deve ser 3_000L", 3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(
            "$label: carimbo de retirada nao deve ser gravado",
            ManifestReading.UNKNOWN_ISSUED_AT,
            store.readLastNotifiedWithdrawnIssuedAt(),
        )
    }

    @Test(timeout = 30_000)
    fun `clearIfWithdrawn CAS rejects mismatched version or stamp and clears exact match`() {
        val v6 = sampleUpdate(6)
        val v7 = sampleUpdate(7)

        // 1) 0 -> v7@3_000L: snapshot sem aviso previo (0, 0L) impede cancelar v7 recem-postada.
        assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertFalse(
            "CAS (0, 0L) deve rejeitar aviso v7@3_000L",
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 0,
                expectedNotifiedIssuedAt = 0L,
            ),
        )
        assertV7NoticeIntact("0->v7")

        // 1b) Sem aviso previo e ainda (0, 0L): segue retornando false sem gravar retirada.
        resetScenario()
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertFalse(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 0,
                expectedNotifiedIssuedAt = 0L,
            ),
        )
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())

        // 2) v6@1_000L -> v7@3_000L: rejeita troca de versao.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertFalse(
            "CAS (6, 1_000L) deve rejeitar aviso v7@3_000L",
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 1_000L,
            ),
        )
        assertV7NoticeIntact("v6->v7")

        // 3) Republicacao v6@1_000L -> retirada@2_000L -> v6@3_000L: rejeita mismatch de carimbo.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 2_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 1_000L,
            ),
        )
        assertNull(trayNotice())
        assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertFalse(
            "CAS (6, 1_000L) deve rejeitar v6 republicada em 3_000L",
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 1_000L,
            ),
        )
        assertNotNull("v6 republicada deve permanecer na bandeja", trayNotice())
        assertFalse(store.isNotificationCleared())
        assertEquals(6, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())

        // 4) Carimbo divergente com 0L em qualquer lado tambem falha fechado.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertFalse(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 0L,
            ),
        )
        assertNotNull(trayNotice())
        assertFalse(store.isNotificationCleared())

        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        store.writeLastNotifiedVersionCode(6, ManifestReading.UNKNOWN_ISSUED_AT)
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertFalse(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 1_000L,
            ),
        )
        assertNotNull(trayNotice())
        assertFalse(store.isNotificationCleared())

        // 5) Correspondencia exata (6, 1_000L) limpa e eh idempotente.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertTrue(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 1_000L,
            ),
        )
        assertNull(trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
        assertFalse(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 4_000L,
                expectedNotifiedVersionCode = 6,
                expectedNotifiedIssuedAt = 1_000L,
            ),
        )
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())

        // 6) Defaults nulos preservam retrocompatibilidade integral.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        assertTrue(
            UpdateNotification(app).clearIfWithdrawn(
                installedVersionCode = installedVersion,
                readingIssuedAt = 3_000L,
            ),
        )
        assertNull(trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `publishBackgroundNoUpdateWithNoticeSnapshot captures zero and existing notice and rejects stale or disabled`() {
        UpdateRuntime.selfUpdateEnabled = { false }
        val disabled = UpdateRuntime.publishBackgroundNoUpdateWithNoticeSnapshot(app, 3_000L)
        assertFalse(disabled.admitted)
        assertNull(disabled.noticeSnapshot)

        UpdateRuntime.selfUpdateEnabled = { true }
        val noPrior = UpdateRuntime.publishBackgroundNoUpdateWithNoticeSnapshot(app, 3_000L)
        assertTrue(noPrior.admitted)
        assertEquals(UpdateRuntime.NotifiedNoticeSnapshot(versionCode = 0, issuedAt = 0L), noPrior.noticeSnapshot)

        val stale = UpdateRuntime.publishBackgroundNoUpdateWithNoticeSnapshot(app, 2_000L)
        assertFalse(stale.admitted)
        assertNull(stale.noticeSnapshot)
        assertFalse(UpdateRuntime.publishBackgroundNoUpdate(app, 2_000L))

        val v6 = sampleUpdate(6)
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        val withNotice = UpdateRuntime.publishBackgroundNoUpdateWithNoticeSnapshot(app, 4_000L)
        assertTrue(withNotice.admitted)
        assertEquals(UpdateRuntime.NotifiedNoticeSnapshot(versionCode = 6, issuedAt = 3_000L), withNotice.noticeSnapshot)
    }

    @Test(timeout = 30_000)
    fun `hydrateCachedUpdate preserves v7 posted between scopeLock and UpdateNotification LOCK on both withdrawn branches`() {
        for (nullCacheBranch in listOf(true, false)) {
            resetScenario()
            val label = if (nullCacheBranch) "hydrate-null-cache" else "hydrate-cached-v6"
            val sessionId = if (nullCacheBranch) 61 else 62
            val (apk6, v6) = writeCachedApk(6)
            val v7 = sampleUpdate(7)
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
            assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
            seedAwaitingSession(v6, sessionId = sessionId)
            if (nullCacheBranch) {
                store.writeCachedUpdate(null)
            }
            assertTrue(store.admitManifestIssuedAt(3_000L))

            val hookCalls = AtomicInteger(0)
            UpdateRuntime.sessionAbandoner = { _, id ->
                assertEquals(sessionId, id)
                assertScopeLockIsFree(label)
                hookCalls.incrementAndGet()
                assertTrue(
                    "$label: v7@3_000L deve ser postada na janela antes de clearIfWithdrawn",
                    UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L),
                )
            }

            UpdateRuntime.ensureStartupCleanup(app)

            assertEquals("$label: sessionAbandoner deve rodar uma vez", 1, hookCalls.get())
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertNull(store.readCachedUpdate())
            assertFalse("$label: 6.apk retirado deve ser apagado", apk6.exists())
            assertV7NoticeIntact(label)
        }

        // Controle positivo: sem novo aviso na janela, v6 retirada continua sendo limpa.
        resetScenario()
        val (apk6, v6) = writeCachedApk(6)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 63)
        assertTrue(store.admitManifestIssuedAt(3_000L))
        val controlHookCalls = AtomicInteger(0)
        UpdateRuntime.sessionAbandoner = { _, id ->
            assertEquals(63, id)
            assertScopeLockIsFree("hydrate-control")
            controlHookCalls.incrementAndGet()
        }

        UpdateRuntime.ensureStartupCleanup(app)

        assertEquals(1, controlHookCalls.get())
        assertFalse(apk6.exists())
        assertNull(trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `background runIfDue preserves v7 or republished v6 posted between scopeLock and UpdateNotification LOCK`() {
        val v6 = sampleUpdate(6)
        val v7 = sampleUpdate(7)

        // Subcaso 1: 0 -> v7@3_000L (sem aviso previo antes de soltar scopeLock).
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 71)
        assertEquals(0, store.readLastNotifiedVersionCode())
        val hook1 = AtomicInteger(0)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 3_000L) }
        UpdateRuntime.sessionAbandoner = { _, id ->
            assertEquals(71, id)
            assertScopeLockIsFree("bg-0-to-v7")
            hook1.incrementAndGet()
            assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(1, hook1.get())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertEquals("up_to_date", store.readLastBackgroundDiagnostic())
        assertV7NoticeIntact("bg-0-to-v7")

        // Subcaso 2: v6@1_000L -> v7@3_000L.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 72)
        val hook2 = AtomicInteger(0)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 3_000L) }
        UpdateRuntime.sessionAbandoner = { _, id ->
            assertEquals(72, id)
            assertScopeLockIsFree("bg-v6-to-v7")
            hook2.incrementAndGet()
            assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(1, hook2.get())
        assertV7NoticeIntact("bg-v6-to-v7")

        // Subcaso 3: republicacao v6@1_000L -> v6@3_000L na janela.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 73)
        val hook3 = AtomicInteger(0)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 3_000L) }
        UpdateRuntime.sessionAbandoner = { _, id ->
            assertEquals(73, id)
            assertScopeLockIsFree("bg-republish-v6")
            hook3.incrementAndGet()
            store.markNotificationWithdrawn(2_000L)
            assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertEquals(1, hook3.get())
        assertNotNull("v6 republicada deve permanecer intacta na bandeja", trayNotice())
        assertFalse(store.isNotificationCleared())
        assertEquals(6, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())

        // Subcaso 4: controle positivo sem aviso concorrente -> limpa v6 normalmente.
        resetScenario()
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 74)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 3_000L) }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertNull(trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `cleanupDeadInstallSession preserves v7 posted between scopeLock and UpdateNotification LOCK`() {
        val v6 = sampleUpdate(6)
        val v7 = sampleUpdate(7)

        for (withPriorV6Notice in listOf(false, true)) {
            resetScenario()
            val label = if (withPriorV6Notice) "dead-session-v6-to-v7" else "dead-session-0-to-v7"
            val sessionId = if (withPriorV6Notice) 82 else 81
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
            if (withPriorV6Notice) {
                assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
            }
            seedAwaitingSession(v6, sessionId = sessionId)
            assertTrue(store.admitManifestIssuedAt(3_000L))

            val hookCalls = AtomicInteger(0)
            UpdateRuntime.sessionInfoChecker = { _, id ->
                assertEquals(sessionId, id)
                assertScopeLockIsFree("$label-check")
                false
            }
            UpdateRuntime.sessionAbandoner = { _, id ->
                assertEquals(sessionId, id)
                assertScopeLockIsFree("$label-abandon")
                hookCalls.incrementAndGet()
                assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
            }

            UpdateRuntime.onResumeInUpdatePanel(app)

            assertEquals(1, hookCalls.get())
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertV7NoticeIntact(label)
        }

        // Controle positivo: sem novo aviso na janela, v6 retirada continua sendo limpa.
        resetScenario()
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
        seedAwaitingSession(v6, sessionId = 83)
        assertTrue(store.admitManifestIssuedAt(3_000L))
        UpdateRuntime.sessionInfoChecker = { _, id ->
            assertEquals(83, id)
            false
        }

        UpdateRuntime.onResumeInUpdatePanel(app)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `executeStartupTasks preserves v7 posted between scopeLock and UpdateNotification LOCK`() = runBlocking {
        val v6 = sampleUpdate(6)
        val v7 = sampleUpdate(7)

        for (withPriorV6Notice in listOf(false, true)) {
            resetScenario()
            val label = if (withPriorV6Notice) "startup-v6-to-v7" else "startup-0-to-v7"
            val sessionId = if (withPriorV6Notice) 92 else 91
            if (withPriorV6Notice) {
                assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
            }
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
            seedAwaitingSession(v6, sessionId = sessionId)
            val hookCalls = AtomicInteger(0)
            UpdateRuntime.manifestReader = { ManifestReading(null, 3_000L) }
            UpdateRuntime.sessionAbandoner = { _, id ->
                assertEquals(sessionId, id)
                assertScopeLockIsFree(label)
                hookCalls.incrementAndGet()
                assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
            }

            UpdateRuntime.runStartupTasks(app)

            assertEquals(1, hookCalls.get())
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertV7NoticeIntact(label)
        }
    }

    @Test(timeout = 30_000)
    fun `checkForUpdatesLocked preserves v7 posted between scopeLock and UpdateNotification LOCK`() {
        val v6 = sampleUpdate(6)
        val v7 = sampleUpdate(7)

        for (withPriorV6Notice in listOf(false, true)) {
            resetScenario()
            val label = if (withPriorV6Notice) "manual-v6-to-v7" else "manual-0-to-v7"
            if (withPriorV6Notice) {
                assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
            }
            val fetched = AtomicBoolean(false)
            val installedVersionCallsAfterFetch = AtomicInteger(0)
            val raceTriggered = AtomicBoolean(false)
            val raceError = AtomicReference<Throwable?>(null)
            UpdateRuntime.manifestReader = {
                fetched.set(true)
                ManifestReading(null, 3_000L)
            }
            UpdateRuntime.installedVersionCodeProvider = {
                if (fetched.get()) {
                    // 1a chamada ocorre sob scopeLock (currentOfferLocked); 2a ocorre fora (clearWithdrawnNotice).
                    val callIndex = installedVersionCallsAfterFetch.incrementAndGet()
                    if (callIndex == 2 && raceTriggered.compareAndSet(false, true)) {
                        try {
                            assertScopeLockIsFree(label)
                            assertNull("$label: cache deve estar vazio na janela", store.readCachedUpdate())
                            assertEquals(
                                "$label: withdrawnWatermark deve ser 3_000L na janela",
                                3_000L,
                                store.readMaxManifestIssuedAt(),
                            )
                            assertTrue(
                                UpdateNotification(app).notifyIfNew(
                                    v7,
                                    installedVersionCode = installedVersion,
                                    manifestIssuedAt = 3_000L,
                                ),
                            )
                        } catch (error: Throwable) {
                            raceError.compareAndSet(null, error)
                        }
                    }
                }
                installedVersion
            }

            UpdateRuntime.checkForUpdates(app)
            UpdateRuntime.awaitIdleForTest()

            assertNull("$label: erro na corrida antes de clearIfWithdrawn: ${raceError.get()}", raceError.get())
            assertEquals(
                "$label: esperado exatamente 2 chamadas pos-fetch (currentOfferLocked e clearWithdrawnNotice)",
                2,
                installedVersionCallsAfterFetch.get(),
            )
            assertTrue("$label: corrida deve ter disparado antes de clearIfWithdrawn", raceTriggered.get())
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertV7NoticeIntact(label)
        }
    }
}
