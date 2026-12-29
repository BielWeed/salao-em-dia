package com.barberflow.app.update

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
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
 * Lote 05110: limpeza seletiva do aviso da bandeja em `UpdateRuntime.hydrateCachedUpdate`.
 *
 * Garante que a retirada detectada na hidratação:
 * - limpa o aviso retirado de `v6` (`2_000L`) e grava `lastWithdrawnIssuedAt = 3_000L` (positivos 1 e 2);
 * - preserva o aviso válido de `v7` (`3_000L`) com `lastWithdrawnIssuedAt == 0L` (negativos 3, 4 e 5);
 * - preserva o aviso anterior da própria `v7` (`2_000L`) quando `v7` (`3_000L`) segue válida na tela
 *   (negativo 6, provando a necessidade da checagem `hasValidOfferOnScreen`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateHydrateWithdrawnNotice05110Test {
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
        UpdateCleanup.updatesDir(app).deleteRecursively()
        prefs.edit().clear().commit()
        notifications.cancelAll()
        notifications.deleteNotificationChannel(UpdateNotification.CHANNEL_ID)
    }

    private fun resetScenario() {
        UpdateBackgroundCheck.cancelAlarm(app)
        UpdateBackgroundCheck.resetForTest()
        UpdateRuntime.resetForTest()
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

    private fun trayNotice(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    @Test(timeout = 30_000)
    fun `1 - null cache with withdrawn onScreen v6 and v6 notice clears tray notice`() {
        val (apk6, v6) = writeCachedApk(6)
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))
        UpdateRuntime.setAvailableUpdateForTest(v6)

        assertNull(store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertNotNull(trayNotice())
        assertEquals(6, store.readLastNotifiedVersionCode())
        assertEquals(2_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(3_000L, store.readMaxManifestIssuedAt())

        UpdateRuntime.ensureStartupCleanup(app)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertNull("aviso retirado de v6 deve sair da bandeja", trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `2 - withdrawn cached v6 with v6 notice clears tray notice for null and v6 onScreen`() {
        for (withV6OnScreen in listOf(false, true)) {
            resetScenario()
            val label = if (withV6OnScreen) "onScreen=v6" else "onScreen=null"
            val (apk6, v6) = writeCachedApk(6)
            store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
            assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
            assertTrue(store.admitManifestIssuedAt(3_000L))
            if (withV6OnScreen) {
                UpdateRuntime.setAvailableUpdateForTest(v6)
                assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
            } else {
                assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
                assertNull(UpdateRuntime.availableBannerUpdate.value)
            }
            assertNotNull("$label deve iniciar com aviso de v6 na bandeja", trayNotice())

            UpdateRuntime.ensureStartupCleanup(app)

            assertNull("$label deve limpar cache retirado de v6", store.readCachedUpdate())
            assertFalse("$label deve apagar 6.apk retirado", apk6.exists())
            assertNull("$label deve limpar banner", UpdateRuntime.availableBannerUpdate.value)
            if (withV6OnScreen) {
                assertEquals("$label deve transicionar para UpToDate", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            } else {
                assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
            }
            assertNull("$label deve limpar aviso retirado de v6", trayNotice())
            assertTrue("$label deve marcar notificação como limpa", store.isNotificationCleared())
            assertEquals(3_000L, store.readLastNotifiedWithdrawnIssuedAt())
        }
    }

    @Test(timeout = 30_000)
    fun `3 - null cache with withdrawn onScreen v6 preserves valid v7 notice`() {
        val (apk6, v6) = writeCachedApk(6)
        val v7 = sampleUpdate(7)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        store.writeCachedUpdate(null)
        assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        assertTrue(store.admitManifestIssuedAt(3_000L))

        assertNull(store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertNotNull(trayNotice())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(3_000L, store.readMaxManifestIssuedAt())

        UpdateRuntime.ensureStartupCleanup(app)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertNotNull("notificação válida de v7 deve permanecer na bandeja", trayNotice())
        assertFalse(store.isNotificationCleared())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        assertFalse(
            "v7 já avisada no mesmo carimbo não duplica",
            UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L),
        )
    }

    @Test(timeout = 30_000)
    fun `4 - withdrawn cached v6 with valid onScreen v7 preserves valid v7 notice`() {
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
        assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)

        assertEquals(v6, store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertNotNull(trayNotice())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(3_000L, store.readMaxManifestIssuedAt())

        UpdateRuntime.ensureStartupCleanup(app)

        assertNull(store.readCachedUpdate())
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertTrue("7.apk válido deve ser preservado", apk7.exists())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertNotNull("notificação válida de v7 deve permanecer na bandeja", trayNotice())
        assertFalse(store.isNotificationCleared())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `5 - withdrawn cached v6 preserves valid v7 notice for null and v6 onScreen`() {
        for (withV6OnScreen in listOf(false, true)) {
            resetScenario()
            val label = if (withV6OnScreen) "onScreen=v6" else "onScreen=null"
            val (apk6, v6) = writeCachedApk(6)
            val v7 = sampleUpdate(7)
            if (withV6OnScreen) {
                assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
                assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
            } else {
                store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
                assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
                assertNull(UpdateRuntime.availableBannerUpdate.value)
            }
            assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 3_000L))
            assertTrue(store.admitManifestIssuedAt(3_000L))
            assertEquals(v6, store.readCachedUpdate())
            assertNotNull("$label deve iniciar com aviso de v7 na bandeja", trayNotice())

            UpdateRuntime.ensureStartupCleanup(app)

            assertNull("$label deve limpar cache retirado de v6", store.readCachedUpdate())
            assertFalse("$label deve apagar 6.apk retirado", apk6.exists())
            assertNull("$label deve limpar banner", UpdateRuntime.availableBannerUpdate.value)
            if (withV6OnScreen) {
                assertEquals("$label deve transicionar para UpToDate", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            } else {
                assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
            }
            assertNotNull("$label deve preservar notificação válida de v7", trayNotice())
            assertFalse("$label não deve marcar notificação como limpa", store.isNotificationCleared())
            assertEquals(7, store.readLastNotifiedVersionCode())
            assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
            assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        }
    }

    @Test(timeout = 30_000)
    fun `6 - withdrawn cached v6 with valid onScreen v7 preserves earlier v7 notice from 2000`() {
        val (apk6, v6) = writeCachedApk(6)
        val (apk7, v7) = writeCachedApk(7)
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 2_000L))
        assertTrue(UpdateNotification(app).notifyIfNew(v7, installedVersionCode = installedVersion, manifestIssuedAt = 2_000L))
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L))
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)

        assertEquals(v6, store.readCachedUpdate())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertNotNull(trayNotice())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(2_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(3_000L, store.readMaxManifestIssuedAt())

        UpdateRuntime.ensureStartupCleanup(app)

        assertNull(store.readCachedUpdate())
        assertFalse("6.apk retirado deve ser apagado", apk6.exists())
        assertTrue("7.apk válido deve ser preservado", apk7.exists())
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertNotNull(
            "aviso anterior da própria v7 (2_000L) deve permanecer enquanto v7 (3_000L) está em tela",
            trayNotice(),
        )
        assertFalse(store.isNotificationCleared())
        assertEquals(7, store.readLastNotifiedVersionCode())
        assertEquals(2_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
    }
}
