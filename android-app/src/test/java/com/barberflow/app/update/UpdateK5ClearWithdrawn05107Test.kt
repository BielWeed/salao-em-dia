package com.barberflow.app.update

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
 * Lote 05107: proteção K5 contra corrida apagando aviso válido de nova versão.
 *
 * Cobre:
 * 1) [UpdateNotification.clearIfWithdrawn] recusa leitura com `readingIssuedAt < max_manifest_issued_at`,
 *    mesmo quando `readingIssuedAt >= last_notified_manifest_issued_at`.
 * 2) [UpdateNotification.clearIfWithdrawn] segue limpando normalmente para `readingIssuedAt ==` ou `>`
 *    `max_manifest_issued_at` (e é idempotente ao repetir).
 * 3) [UpdateRuntime.executeStartupTasks] não aciona `clearWithdrawnNotice` quando uma leitura concorrente
 *    avança `max_manifest_issued_at` antes da rechecagem sob `scopeLock`, e continua acionando fora de
 *    `scopeLock` quando a leitura segue admitida.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateK5ClearWithdrawn05107Test {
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
    private var currentClock = baseNowMs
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
        currentClock = baseNowMs
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { testConfig }
        UpdateRuntime.clockMillis = { currentClock }
        UpdateRuntime.installedVersionCodeProvider = { installedVersion }
        UpdateBackgroundCheck.alarmBackground = { it.run() }
    }

    private fun sampleUpdate(versionCode: Int): VerifiedUpdate = VerifiedUpdate(
        versionCode = versionCode,
        versionName = "0.5.$versionCode",
        downloadUrl = "https://updates.example.test/releases/v$versionCode.apk",
        sha256 = "a".repeat(64),
        expiresAt = baseNowMs + 30L * 86_400_000L,
    )

    private fun trayNotice(): Notification? =
        shadowOf(notifications).getNotification(UpdateNotification.NOTIFICATION_ID)

    private fun postNoticeV6At1000AndRaiseWatermarkTo2000(): VerifiedUpdate {
        val v6 = sampleUpdate(6)
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 2_000L))
        assertEquals(6, store.readLastNotifiedVersionCode())
        assertEquals(1_000L, store.readLastNotifiedManifestIssuedAt())
        assertEquals(2_000L, store.readMaxManifestIssuedAt())
        assertNotNull("aviso da v6 deve estar ativo na bandeja", trayNotice())
        assertFalse(store.isNotificationCleared())
        return v6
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

    @Test(timeout = 30_000)
    fun `clearIfWithdrawn rejects reading below max_manifest_issued_at even when above notice stamp`() {
        postNoticeV6At1000AndRaiseWatermarkTo2000()

        // Leitura 1500 > last_notified_manifest_issued_at (1000), mas < max_manifest_issued_at (2000).
        assertFalse(
            "leitura abaixo da marca d'água K5 não pode limpar aviso válido",
            UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 1_500L),
        )
        assertNotNull("notificação válida deve continuar na bandeja", trayNotice())
        assertFalse("update_notification_cleared não pode virar true", store.isNotificationCleared())
        assertEquals(
            "carimbo de retirada não deve ser gravado",
            ManifestReading.UNKNOWN_ISSUED_AT,
            store.readLastNotifiedWithdrawnIssuedAt(),
        )

        // Bordas adicionais abaixo da marca d'água (watermark - 1, igual ao aviso, 0 e negativo).
        for (staleStamp in listOf(1_999L, 1_000L, ManifestReading.UNKNOWN_ISSUED_AT, -1L)) {
            assertFalse(
                "carimbo $staleStamp abaixo da marca 2000 não pode limpar",
                UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = staleStamp),
            )
            assertNotNull("notificação deve permanecer após carimbo $staleStamp", trayNotice())
            assertFalse(store.isNotificationCleared())
            assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        }
    }

    @Test(timeout = 30_000)
    fun `clearIfWithdrawn clears when reading equals or exceeds max_manifest_issued_at and handles legacy fallback`() {
        // 1) readingIssuedAt == max_manifest_issued_at (2000) limpa normalmente e é idempotente.
        postNoticeV6At1000AndRaiseWatermarkTo2000()
        assertTrue(
            "carimbo igual à marca d'água K5 deve limpar o aviso",
            UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 2_000L),
        )
        assertNull("notificação deve ser cancelada na bandeja", trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())
        assertFalse(
            "segunda chamada após limpeza deve ser idempotente",
            UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 2_500L),
        )
        assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())

        // 2) readingIssuedAt > max_manifest_issued_at (2500) limpa normalmente.
        resetScenario()
        postNoticeV6At1000AndRaiseWatermarkTo2000()
        assertTrue(
            "carimbo maior que a marca d'água K5 deve limpar o aviso",
            UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 2_500L),
        )
        assertNull("notificação deve ser cancelada na bandeja", trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(2_500L, store.readLastNotifiedWithdrawnIssuedAt())

        // 3) Dado legado sem KEY_MAX_MANIFEST_ISSUED_AT explícito usa o fallback (max entre cache e aviso).
        resetScenario()
        val v6 = sampleUpdate(6)
        assertTrue(UpdateNotification(app).notifyIfNew(v6, installedVersionCode = installedVersion, manifestIssuedAt = 1_000L))
        store.writeCachedUpdate(v6, manifestIssuedAt = 2_000L)
        prefs.edit().remove(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT).commit()
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertEquals(2_000L, store.readMaxManifestIssuedAt())

        assertFalse(
            "sem chave explícita, leitura abaixo do fallback (2000) não limpa",
            UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 1_500L),
        )
        assertNotNull(trayNotice())
        assertFalse(store.isNotificationCleared())

        assertTrue(
            "sem chave explícita, leitura igual ao fallback (2000) limpa",
            UpdateNotification(app).clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 2_000L),
        )
        assertNull(trayNotice())
        assertTrue(store.isNotificationCleared())
        assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())
    }

    @Test(timeout = 30_000)
    fun `executeStartupTasks skips clearWithdrawnNotice when concurrent reading raises watermark before scopeLock recheck`() =
        runBlocking {
            val v6 = sampleUpdate(6)
            UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v6, 1_000L) }
            assertTrue("vigia posta aviso inicial da v6 em 1000", UpdateBackgroundCheck.runIfDue(app))
            assertEquals(6, store.readLastNotifiedVersionCode())
            assertEquals(1_000L, store.readLastNotifiedManifestIssuedAt())
            assertEquals(1_000L, store.readMaxManifestIssuedAt())
            assertNotNull(trayNotice())
            assertFalse(store.isNotificationCleared())

            // Avança além da janela de 1 h para executeStartupTasks de fato consultar o canal.
            currentClock += UpdateAutoChecker.INTERVAL_MS + 1_000L

            val startupFetched = AtomicBoolean(false)
            val raceTriggered = AtomicBoolean(false)
            val raceError = AtomicReference<Throwable?>(null)
            val installedVersionCallsAfterRace = AtomicInteger(0)

            UpdateRuntime.manifestReader = {
                startupFetched.set(true)
                ManifestReading(null, 1_500L)
            }
            UpdateRuntime.installedVersionCodeProvider = {
                if (raceTriggered.get()) {
                    installedVersionCallsAfterRace.incrementAndGet()
                }
                installedVersion
            }
            UpdateRuntime.clockMillis = {
                if (startupFetched.get() && raceTriggered.compareAndSet(false, true)) {
                    val concurrentThread = Thread({
                        try {
                            assertEquals(
                                "fetcher de executeStartupTasks já deve ter admitido 1500 antes da corrida",
                                1_500L,
                                store.readMaxManifestIssuedAt(),
                            )
                            assertTrue(
                                "leitura concorrente que mantém v6 ativa em 2000 deve ser aceita",
                                UpdateRuntime.publishBackgroundUpdate(app, v6, 2_000L),
                            )
                            assertEquals(2_000L, store.readMaxManifestIssuedAt())
                        } catch (t: Throwable) {
                            raceError.compareAndSet(null, t)
                        }
                    }, "k5-concurrent-reading").apply { isDaemon = true }
                    concurrentThread.start()
                    concurrentThread.join(5_000L)
                    assertFalse("thread concorrente não pode travar", concurrentThread.isAlive)
                    // Zera após publishBackgroundUpdate para contar apenas chamadas pós-corrida em executeStartupTasks.
                    installedVersionCallsAfterRace.set(0)
                }
                currentClock
            }

            UpdateRuntime.runStartupTasks(app)

            assertTrue("a corrida deve ter ocorrido entre o fetcher e a rechecagem sob scopeLock", raceTriggered.get())
            assertNull("nenhum erro esperado na thread concorrente: ${raceError.get()}", raceError.get())
            assertEquals("checkIfDue não deve registrar falha", 0L, store.readLastFailureMs())
            assertEquals(
                "clearWithdrawnNotice não pode ser acionado quando admitReading retorna false sob scopeLock",
                0,
                installedVersionCallsAfterRace.get(),
            )
            assertEquals(2_000L, store.readMaxManifestIssuedAt())
            assertEquals(v6, store.readCachedUpdate())
            assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
            assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
            assertNotNull("aviso válido da v6 deve permanecer na bandeja", trayNotice())
            assertFalse("aviso válido não pode ser marcado como limpo", store.isNotificationCleared())
            assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
        }

    @Test(timeout = 30_000)
    fun `executeStartupTasks clears withdrawn notice outside scopeLock when reading stays admitted`() =
        runBlocking {
            val v6 = sampleUpdate(6)
            UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v6, 1_000L) }
            assertTrue(UpdateBackgroundCheck.runIfDue(app))
            assertNotNull(trayNotice())
            assertFalse(store.isNotificationCleared())

            currentClock += UpdateAutoChecker.INTERVAL_MS + 1_000L

            val startupFetched = AtomicBoolean(false)
            val clearNoticeCalls = AtomicInteger(0)
            val lockCheckError = AtomicReference<Throwable?>(null)
            val scopeLockWasFree = AtomicBoolean(false)
            UpdateRuntime.manifestReader = {
                startupFetched.set(true)
                ManifestReading(null, 2_000L)
            }
            UpdateRuntime.installedVersionCodeProvider = {
                if (startupFetched.get()) {
                    try {
                        assertScopeLockIsFree("clearWithdrawnNotice")
                        scopeLockWasFree.set(true)
                    } catch (error: Throwable) {
                        lockCheckError.compareAndSet(null, error)
                    }
                    clearNoticeCalls.incrementAndGet()
                }
                installedVersion
            }

            UpdateRuntime.runStartupTasks(app)

            assertNull("clearWithdrawnNotice deve rodar fora de scopeLock: ${lockCheckError.get()}", lockCheckError.get())
            assertTrue("clearWithdrawnNotice deve observar scopeLock livre", scopeLockWasFree.get())
            assertEquals("clearWithdrawnNotice deve ser acionado uma vez fora de scopeLock", 1, clearNoticeCalls.get())
            assertEquals(2_000L, store.readMaxManifestIssuedAt())
            assertNull(store.readCachedUpdate())
            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertNull("aviso de versão retirada deve sair da bandeja", trayNotice())
            assertTrue(store.isNotificationCleared())
            assertEquals(2_000L, store.readLastNotifiedWithdrawnIssuedAt())
        }

    @Test(timeout = 30_000)
    fun `clearIfWithdrawn and admitReading concurrently never deadlock and preserve valid notice`() {
        postNoticeV6At1000AndRaiseWatermarkTo2000()
        val notification = UpdateNotification(app)
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val error = AtomicReference<Throwable?>(null)

        val admitThread = Thread({
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS))
                for (i in 1..80) {
                    assertTrue(UpdateRuntime.admitReading(app, 2_000L + i * 10L))
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }, "k5-admit-thread").apply { isDaemon = true }

        val clearThread = Thread({
            try {
                assertTrue(start.await(5, TimeUnit.SECONDS))
                for (i in 1..80) {
                    assertFalse(notification.clearIfWithdrawn(installedVersionCode = installedVersion, readingIssuedAt = 1_500L))
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }, "k5-clear-thread").apply { isDaemon = true }

        admitThread.start()
        clearThread.start()
        start.countDown()

        assertTrue("não pode haver deadlock entre scopeLock, UpdateNotification.LOCK e STORE_LOCK", done.await(15, TimeUnit.SECONDS))
        assertNull("erro inesperado: ${error.get()}", error.get())
        assertEquals(2_800L, store.readMaxManifestIssuedAt())
        assertNotNull("aviso válido deve permanecer intacto", trayNotice())
        assertFalse(store.isNotificationCleared())
        assertEquals(ManifestReading.UNKNOWN_ISSUED_AT, store.readLastNotifiedWithdrawnIssuedAt())
    }
}
