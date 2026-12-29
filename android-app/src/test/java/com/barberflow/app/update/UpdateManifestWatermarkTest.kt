package com.barberflow.app.update

import android.app.Notification
import android.app.NotificationManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Marca d'água persistida do maior `issuedAt` de manifesto válido já lido do canal.
 *
 * Defeito coberto: quando uma retirada (manifesto da versão instalada com carimbo posterior) limpa cache, tela, aviso e APK,
 * o carimbo da própria retirada se perdia; uma leitura atrasada de CDN com a versão retirada e carimbo antigo voltava a ser aceita.
 */
class UpdateManifestWatermarkTest : CacaK4UpdateBase() {
    private val installedV6 = 6
    private var currentClock = nowMs

    @Before
    fun setUpWatermark() {
        currentClock = nowMs
        abandoned.clear()
        UpdateRuntime.clockMillis = { currentClock }
        UpdateRuntime.installedVersionCodeProvider = { installedV6 }
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications.cancelAll()
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun tearDownWatermark() {
        app.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private fun resetScenario() {
        setUpK4()
        setUpWatermark()
    }

    private fun trayNotice(): Notification? =
        shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(UpdateNotification.NOTIFICATION_ID)

    /** Simula morte e volta do processo: zera estado em memória mantendo SharedPreferences e arquivos em disco. */
    private fun simulateProcessRestart() {
        UpdateBackgroundCheck.resetForTest()
        UpdateRuntime.resetForTest()
        UpdateRuntime.selfUpdateEnabled = { true }
        UpdateRuntime.configProvider = { config }
        UpdateRuntime.clockMillis = { currentClock }
        UpdateRuntime.installedVersionCodeProvider = { installedV6 }
        UpdateRuntime.canInstallChecker = { true }
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Valid }
        UpdateRuntime.sessionAbandoner = { _, id -> abandoned += id }
        UpdateBackgroundCheck.alarmBackground = { it.run() }
        UpdateRuntime.ensureStartupCleanup(app)
    }

    private fun writeLegacyStampedCache(offered: VerifiedUpdate, issuedAt: Long) {
        prefs.edit()
            .putInt(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_CODE, offered.versionCode)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_NAME, offered.versionName)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_DOWNLOAD_URL, offered.downloadUrl)
            .putString(SharedPrefsUpdateCheckStore.KEY_CACHED_SHA256, offered.sha256)
            .putLong(SharedPrefsUpdateCheckStore.KEY_CACHED_EXPIRES_AT, offered.expiresAt)
            .putLong(SharedPrefsUpdateCheckStore.KEY_CACHED_ISSUED_AT, issuedAt)
            .putInt(SharedPrefsUpdateCheckStore.KEY_CACHED_ISSUED_AT_VERSION, offered.versionCode)
            .remove(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT)
            .commit()
    }

    private fun writeLegacyNotice(versionCode: Int, issuedAt: Long, cleared: Boolean = true) {
        prefs.edit()
            .putInt(SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_VERSION_CODE, versionCode)
            .putLong(SharedPrefsUpdateCheckStore.KEY_LAST_NOTIFIED_MANIFEST_ISSUED_AT, issuedAt)
            .putBoolean(SharedPrefsUpdateCheckStore.KEY_NOTIFICATION_CLEARED, cleared)
            .remove(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT)
            .commit()
    }

    /**
     * Passos 1–3 do cenário do defeito: oferta 7 (carimbo 1000) em cache, tela, aviso e APK; retirada (versão instalada 6,
     * carimbo 2000) limpa tudo; processo morre e volta; relógio passa de 1 h.
     */
    private fun offerV7WithdrawAt2000AndRestart(withPriorTrayNotice: Boolean = true): VerifiedUpdate {
        val v7 = update(7)
        val apk7 = apkFile(7)
        assertTrue(apk7.exists())

        if (withPriorTrayNotice) {
            UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 1_000L) }
            assertTrue("vigia anuncia a oferta 7", UpdateBackgroundCheck.runIfDue(app))
            assertNotNull(trayNotice())
        } else {
            UpdateRuntime.manifestReader = { ManifestReading(v7, 1_000L) }
            UpdateRuntime.checkForUpdates(app)
            awaitManualCheck()
        }
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(v7, store.readCachedUpdate())

        // Retirada: manifesto da versão instalada (6) com carimbo 2000.
        currentClock += UpdateBackgroundCheck.INTERVAL_MS + 1_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 2_000L) }
        UpdateBackgroundCheck.runIfDue(app)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertNull(trayNotice())
        assertFalse("APK da versão retirada saiu do disco", apk7.exists())
        assertEquals(2_000L, store.readMaxManifestIssuedAt())

        // Processo morre e volta; avança a janela de 1 h para a próxima leitura de fato ir ao canal.
        simulateProcessRestart()
        currentClock += UpdateAutoChecker.INTERVAL_MS + 1_000L
        return v7
    }

    // 1. Cenário completo do defeito, com processo morto no meio, nos três caminhos (manual, abertura e vigia).
    // Sem o conserto: sem marca d'água em disco, após limpar cache/tela/aviso a leitura atrasada (7, 1000) é aceita nos 3 caminhos.
    @Test
    fun `1 - withdrawn version with older stamp stays rejected after process death across manual, open-app and watchdog paths`() =
        runBlocking {
            // Caminho 1: consulta manual
            val v7Manual = offerV7WithdrawAt2000AndRestart()
            var manualCalls = 0
            UpdateRuntime.manifestReader = { manualCalls++; ManifestReading(v7Manual, 1_000L) }

            UpdateRuntime.checkForUpdates(app)
            awaitManualCheck()

            assertEquals("consulta manual de fato leu o canal", 1, manualCalls)
            assertNull("cache segue limpo", store.readCachedUpdate())
            assertNull("banner não volta", UpdateRuntime.availableBannerUpdate.value)
            assertEquals(UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY), UpdateRuntime.state.value)
            assertNull("aviso não volta", trayNotice())

            // Caminho 2: abertura do app (runStartupTasks)
            resetScenario()
            val v7Startup = offerV7WithdrawAt2000AndRestart()
            var startupCalls = 0
            UpdateRuntime.manifestReader = { startupCalls++; ManifestReading(v7Startup, 1_000L) }

            UpdateRuntime.runStartupTasks(app)

            assertEquals("abertura do app de fato leu o canal", 1, startupCalls)
            assertNull("cache segue limpo", store.readCachedUpdate())
            assertNull("banner não volta", UpdateRuntime.availableBannerUpdate.value)
            assertFalse("tela não oferece versão retirada", UpdateRuntime.state.value is UpdateCheckState.Available)
            assertNull("aviso não volta", trayNotice())

            // Caminho 3: vigia em segundo plano (sem aviso prévio da 7 para também cobrir bloqueio da notificação na bandeja)
            resetScenario()
            val v7Watchdog = offerV7WithdrawAt2000AndRestart(withPriorTrayNotice = false)
            var watchdogCalls = 0
            UpdateBackgroundCheck.manifestReader = { _, _, _ -> watchdogCalls++; ManifestReading(v7Watchdog, 1_000L) }

            assertFalse("vigia não posta notificação de versão retirada", UpdateBackgroundCheck.runIfDue(app))

            assertEquals("vigia de fato leu o canal", 1, watchdogCalls)
            assertNull("cache segue limpo", store.readCachedUpdate())
            assertNull("banner não volta", UpdateRuntime.availableBannerUpdate.value)
            assertFalse("tela não oferece versão retirada", UpdateRuntime.state.value is UpdateCheckState.Available)
            assertNull("aviso na bandeja não volta", trayNotice())
            assertEquals("versão retirada não foi marcada como avisada", 0, store.readLastNotifiedVersionCode())
        }

    // 2. Igual passa; maior passa e sobe a marca; 0 não grava nem recusa.
    // Sem o conserto: a marca não existe em disco e não sobe para 3000/3500; após retirada em 3500, a leitura (8, 3000) voltaria.
    @Test
    fun `2 - equal stamp passes, higher stamp passes and raises watermark, zero never writes or rejects`() {
        val v7 = update(7)
        val v8 = update(8)

        // Carimbo 0 nunca grava a chave nem recusa.
        assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, ManifestReading.UNKNOWN_ISSUED_AT))
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, ManifestReading.UNKNOWN_ISSUED_AT))
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertEquals(0L, store.readMaxManifestIssuedAt())

        // Sobe a marca para 2000 na retirada.
        assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, 2_000L))
        assertEquals(2_000L, store.readMaxManifestIssuedAt())
        assertEquals(2_000L, prefs.getLong(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT, 0L))

        // Igual (2000) passa tanto com oferta quanto sem oferta.
        assertTrue("carimbo igual com oferta passa", UpdateRuntime.publishBackgroundUpdate(app, v7, 2_000L))
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(2_000L, store.readMaxManifestIssuedAt())
        assertTrue("carimbo igual sem oferta passa", UpdateRuntime.publishBackgroundNoUpdate(app, 2_000L))
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertEquals(2_000L, store.readMaxManifestIssuedAt())

        // Carimbo 0 com marca 2000 já gravada mantém comportamento atual (não recusa) e não altera a marca.
        assertTrue("0 não é recusado pela marca d'água", UpdateRuntime.publishBackgroundUpdate(app, v7, ManifestReading.UNKNOWN_ISSUED_AT))
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals("0 não rebaixa a marca", 2_000L, store.readMaxManifestIssuedAt())

        // Maior (3000) passa e sobe a marca para 3000.
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v8, 3_000L))
        assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)
        assertEquals(3_000L, store.readMaxManifestIssuedAt())

        // Retirada em 3500 sobe a marca; após reiniciar o processo, 3000 (< 3500) passa a ser recusado.
        assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, 3_500L))
        assertEquals(3_500L, store.readMaxManifestIssuedAt())
        simulateProcessRestart()
        assertFalse("3000 é estritamente menor que a marca 3500", UpdateRuntime.publishBackgroundUpdate(app, v8, 3_000L))
        assertNull(store.readCachedUpdate())
        assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
    }

    // 3. Semente a partir do cache e do aviso gravados por versão anterior (sem a chave nova).
    // Sem o conserto: cache vencido e aviso já limpo não protegem contra leitura atrasada; e cache+aviso não usam max(cache, aviso).
    @Test
    fun `3 - watermark seeds from legacy cache and notice when the new key is absent`() {
        val v7 = update(7)
        val v8 = update(8)

        // 3a) Semente apenas do cache gravado por versão anterior (sem a chave nova e oferta já vencida, fora de isStaleAgainstKnownOffers).
        writeLegacyStampedCache(v7.copy(expiresAt = currentClock - 1_000L), issuedAt = 2_000L)
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertEquals(2_000L, store.readMaxManifestIssuedAt())
        assertFalse("leitura 1500 < semente do cache (2000) recusada", UpdateRuntime.publishBackgroundUpdate(app, v8, 1_500L))
        assertNotEquals(v8, store.readCachedUpdate())

        // 3b) Semente apenas do aviso gravado por versão anterior (cache vazio, aviso já limpo, sem a chave nova).
        resetScenario()
        writeLegacyNotice(versionCode = 7, issuedAt = 2_000L, cleared = true)
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertNull(store.readCachedUpdate())
        assertEquals(2_000L, store.readMaxManifestIssuedAt())
        assertFalse("leitura 1500 < semente do aviso (2000) recusada", UpdateRuntime.publishBackgroundUpdate(app, v8, 1_500L))
        assertNull(store.readCachedUpdate())
        assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)

        // 3c) Cache e aviso juntos sem a chave nova: semeia em max(carimbo do cache, carimbo do aviso).
        resetScenario()
        writeLegacyStampedCache(v7, issuedAt = 2_000L)
        writeLegacyNotice(versionCode = 7, issuedAt = 2_500L, cleared = false)
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertEquals(2_500L, store.readMaxManifestIssuedAt())
        // 2200 > carimbo do cache (2000), então isStaleAgainstKnownOffers sozinho aceitaria; a semente max(2000, 2500) recusa.
        assertFalse("leitura 2200 < max(2000, 2500) recusada", UpdateRuntime.publishBackgroundUpdate(app, v8, 2_200L))
        assertEquals(v7, store.readCachedUpdate())

        resetScenario()
        writeLegacyStampedCache(v7, issuedAt = 2_500L)
        writeLegacyNotice(versionCode = 7, issuedAt = 2_000L, cleared = false)
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))
        assertEquals(2_500L, store.readMaxManifestIssuedAt())
        assertFalse("leitura 2200 < max(2500, 2000) recusada", UpdateRuntime.publishBackgroundUpdate(app, v8, 2_200L))
        assertEquals(v7, store.readCachedUpdate())
    }

    // 4. Retirada com operação em curso grava a marca em disco (com cache preenchido e também com cache vazio).
    // Sem o conserto: a retirada em curso limpa o cache sem guardar 2000/2500; após reiniciar, (7, 1000) volta a ser aceita.
    @Test(timeout = 30_000)
    fun `4 - withdrawal during an in-flight operation records the watermark on disk`() {
        val (v7, apk7) = cachedOffer(7, issuedAt = 1_000L)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        val inValidation = CountDownLatch(1)
        val release = CountDownLatch(1)
        UpdateRuntime.apkValidator = { _, _, _ ->
            inValidation.countDown()
            release.await(10, TimeUnit.SECONDS)
            ApkValidationResult.Valid
        }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated -> onCreated(71); 71 }

        try {
            UpdateRuntime.startUpdate(app, v7)
            assertTrue("operação em curso (Verifying)", inValidation.await(10, TimeUnit.SECONDS))
            assertEquals(UpdateCheckState.Verifying(v7), UpdateRuntime.state.value)

            // Retirada chega pelo vigia enquanto o APK está sendo conferido.
            UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 2_000L) }
            UpdateBackgroundCheck.runIfDue(app)

            assertEquals("marca gravada mesmo com operação em curso", 2_000L, store.readMaxManifestIssuedAt())
            assertEquals(2_000L, prefs.getLong(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT, 0L))
            assertNull("cache da oferta retirada foi limpo", store.readCachedUpdate())
            assertTrue("APK em conferência não é apagado no meio da operação", apk7.exists())

            // Mesmo com o cache já vazio durante a operação, nova leitura com carimbo maior sobe a marca.
            assertTrue(UpdateRuntime.publishBackgroundNoUpdate(app, 2_500L))
            assertEquals(2_500L, store.readMaxManifestIssuedAt())
        } finally {
            release.countDown()
        }

        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value !is UpdateCheckState.AwaitingConfirmation && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        // Após reiniciar o processo, leitura atrasada da 7 (1000) é recusada pela marca gravada durante a operação.
        simulateProcessRestart()
        assertFalse(UpdateRuntime.publishBackgroundUpdate(app, v7, 1_000L))
        assertNull(store.readCachedUpdate())
        assertFalse(UpdateRuntime.state.value is UpdateCheckState.Available)
    }

    // 5. Leitura recusada não gasta a janela de 1 h (abertura, vigia e manual) e a tela manual não diz "versão mais nova".
    // Sem o conserto: UpdateAutoChecker/checkForUpdates gravam last_check na leitura recusada (travando 1 h) e a manual mostra UpToDate.
    @Test
    fun `5 - rejected reading does not consume the one hour window and manual screen shows try later instead of up to date`() =
        runBlocking {
            // 5a) Abertura do app: leitura recusada não grava last_auto_check_ms nem last_auto_failure_ms; nova tentativa 1 min depois consulta.
            val v7Open = offerV7WithdrawAt2000AndRestart()
            val v8 = update(8)
            val prevAutoCheck = store.readLastCheckMs()
            var openCalls = 0
            UpdateRuntime.manifestReader = {
                openCalls++
                if (openCalls == 1) ManifestReading(v7Open, 1_000L) else ManifestReading(v8, 3_000L)
            }

            UpdateRuntime.runStartupTasks(app)
            assertEquals(1, openCalls)
            assertEquals("leitura recusada não gasta janela de 1 h da abertura", prevAutoCheck, store.readLastCheckMs())
            assertEquals(0L, store.readLastFailureMs())
            assertNull(store.readCachedUpdate())

            currentClock += 60_000L // apenas 1 min depois (dentro de 1 h)
            UpdateRuntime.runStartupTasks(app)
            assertEquals("sem gastar a janela, a abertura consulta de novo e aceita a 8", 2, openCalls)
            assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)
            assertEquals(v8, store.readCachedUpdate())

            // 5b) Vigia em segundo plano: leitura recusada não grava last_background_check_ms nem last_background_success_ms.
            resetScenario()
            val v7Bg = offerV7WithdrawAt2000AndRestart()
            val v8Bg = update(8)
            val prevBgCheck = store.readLastBackgroundCheckMs()
            val prevBgSuccess = store.readLastBackgroundSuccessMs()
            var bgCalls = 0
            UpdateBackgroundCheck.manifestReader = { _, _, _ ->
                bgCalls++
                if (bgCalls == 1) ManifestReading(v7Bg, 1_000L) else ManifestReading(v8Bg, 3_000L)
            }

            assertFalse(UpdateBackgroundCheck.runIfDue(app))
            assertEquals(1, bgCalls)
            assertEquals("leitura recusada não gasta janela de 1 h do vigia", prevBgCheck, store.readLastBackgroundCheckMs())
            assertEquals("leitura recusada não grava sucesso do vigia", prevBgSuccess, store.readLastBackgroundSuccessMs())
            assertEquals(0L, store.readLastBackgroundFailureMs())
            assertNull(store.readCachedUpdate())

            currentClock += 60_000L // apenas 1 min depois (dentro de 1 h)
            assertTrue("sem gastar a janela, o vigia consulta de novo e avisa a 8", UpdateBackgroundCheck.runIfDue(app))
            assertEquals(2, bgCalls)
            assertEquals(v8Bg, store.readCachedUpdate())
            assertNotNull(trayNotice())

            // 5c) Consulta manual sem oferta na tela: com leitura recusada (com ou sem oferta no manifesto), mostra "tente mais tarde",
            // nunca "Você está na versão mais nova.", e não grava last_auto_check_ms.
            for (withOffer in listOf(false, true)) {
                resetScenario()
                val withdrawnV7 = offerV7WithdrawAt2000AndRestart()
                val staleReading = if (withOffer) ManifestReading(withdrawnV7, 1_000L) else ManifestReading(null, 1_000L)
                val prevManualCheck = store.readLastCheckMs()
                var manualCalls = 0
                UpdateRuntime.manifestReader = { manualCalls++; staleReading }

                UpdateRuntime.checkForUpdates(app)
                awaitManualCheck()

                assertEquals(1, manualCalls)
                assertEquals("consulta manual recusada não gasta janela de 1 h", prevManualCheck, store.readLastCheckMs())
                assertEquals(UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY), UpdateRuntime.state.value)
                val presented = presentUpdateState(UpdateRuntime.state.value, installedVersionName = "0.6.6")
                assertEquals(UPDATE_OUT_OF_VALIDITY_MESSAGE, presented.statusMessage)
                assertNotEquals(UPDATE_UP_TO_DATE_MESSAGE, presented.statusMessage)
                assertNull(store.readCachedUpdate())
                assertNull(UpdateRuntime.availableBannerUpdate.value)
            }
        }

    // 6. Depois da retirada (2000) e de uma leitura atrasada recusada (7, 1000), a versão corrigida 8 (3000) é aceita e avisada.
    // Sem o conserto: a leitura atrasada (7, 1000) é aceita e gasta a janela de 1 h, bloqueando a chegada da 8 (3000) 5 min depois.
    @Test
    fun `6 - after withdrawal at 2000 and rejected stale reading, fixed version 8 at 3000 is accepted and notified`() {
        val v7 = offerV7WithdrawAt2000AndRestart()
        val v8 = update(8)

        // CDN atrasado ainda entrega a 7 (1000): recusada sem gastar 1 h.
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 1_000L) }
        assertFalse(UpdateBackgroundCheck.runIfDue(app))
        assertNull(store.readCachedUpdate())
        assertNull(trayNotice())

        // 5 min depois sai a versão corrigida 8 (3000): aceita, gravada com marca 3000 e avisada na bandeja.
        currentClock += 5L * 60_000L
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v8, 3_000L) }
        assertTrue("versão corrigida 8 deve gerar notificação", UpdateBackgroundCheck.runIfDue(app))

        assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)
        assertEquals(v8, UpdateRuntime.availableBannerUpdate.value)
        assertEquals(v8, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(8))
        assertEquals(3_000L, store.readMaxManifestIssuedAt())
        assertNotNull("aviso da 8 na bandeja", trayNotice())
        assertEquals(8, store.readLastNotifiedVersionCode())
        assertEquals(3_000L, store.readLastNotifiedManifestIssuedAt())
    }

    // 7. O canal volta da 7 para a 6 com a consulta manual em voo (o vigia só escreve no cache) e a consulta traz um manifesto velho.
    // Sem o conserto: a tela volta para a 7 retirada, e "Atualizar agora" a instalaria.
    @Test(timeout = 30_000)
    fun `7 - channel goes back while a manual check is in flight - a stale answer puts the newest known offer on screen, not the withdrawn one`() {
        UpdateRuntime.installedVersionCodeProvider = { 5 }
        for (withOffer in listOf(false, true)) {
            resetScenario()
            UpdateRuntime.installedVersionCodeProvider = { 5 }
            val v6 = update(6)
            val v7 = update(7)
            val stale = if (withOffer) ManifestReading(v7, 3_000L) else ManifestReading(null, 2_000L)
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, 3_000L))
            assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            UpdateRuntime.manifestReader = {
                reading.countDown()
                release.await(10, TimeUnit.SECONDS)
                stale
            }
            try {
                UpdateRuntime.checkForUpdates(app)
                assertTrue("a consulta manual está em voo", reading.await(10, TimeUnit.SECONDS))
                assertTrue("a volta para a 6 é legítima", UpdateRuntime.publishBackgroundUpdate(app, v6, 4_000L))
                assertEquals("com a consulta em voo, a 6 vai só para o cache", v6, store.readCachedUpdate())
            } finally {
                release.countDown()
            }
            awaitManualCheck()

            assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
            assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
            assertEquals(v6, store.readCachedUpdate())
            assertFalse("o APK da 7 retirada saiu do disco", apkFile(7).exists())
        }
    }

    // 8. Quem vem de uma versão sem a marca: a limpeza da abertura apaga o cache da versão que acabou de ser instalada, e com ele iria o
    // único carimbo conhecido. Sem o conserto: a semente some antes da primeira leitura, e um manifesto mais velho entra.
    @Test
    fun `8 - the seed of a previous app version survives the cleanup of the version just installed`() {
        writeLegacyStampedCache(update(6), issuedAt = 2_000L)
        assertFalse(prefs.contains(SharedPrefsUpdateCheckStore.KEY_MAX_MANIFEST_ISSUED_AT))

        simulateProcessRestart() // o app abre já na 6
        store.writeCachedUpdate(null)

        assertEquals(2_000L, store.readMaxManifestIssuedAt())
        val v7 = update(7)
        assertFalse(UpdateRuntime.publishBackgroundUpdate(app, v7, 1_000L))
        assertNull(store.readCachedUpdate())
        assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, 3_000L))
    }

    // 9. A retirada mais comum: o canal volta para a versão JÁ instalada (6) com a consulta manual em voo. O cache fica vazio e só a tela
    // ainda lembra da 7. Sem o conserto: a resposta velha devolve a 7 à tela, e o APK dela, conferido no disco, instala sem rede.
    @Test(timeout = 30_000)
    fun `9 - channel goes back to the installed version while a manual check is in flight - the withdrawn one leaves the screen and the disk`() {
        for (withOffer in listOf(false, true)) {
            resetScenario()
            val v7 = update(7)
            assertTrue(UpdateRuntime.publishBackgroundUpdate(app, v7, 3_000L))
            assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
            assertTrue(apkFile(7).exists())
            val stale = if (withOffer) ManifestReading(v7, 3_000L) else ManifestReading(null, 2_000L)
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            UpdateRuntime.manifestReader = {
                reading.countDown()
                release.await(10, TimeUnit.SECONDS)
                stale
            }
            try {
                UpdateRuntime.checkForUpdates(app)
                assertTrue("a consulta manual está em voo", reading.await(10, TimeUnit.SECONDS))
                assertTrue("a retirada é legítima", UpdateRuntime.publishBackgroundNoUpdate(app, 4_000L))
            } finally {
                release.countDown()
            }
            awaitManualCheck()

            assertEquals(UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY), UpdateRuntime.state.value)
            assertNull(UpdateRuntime.availableBannerUpdate.value)
            assertNull(store.readCachedUpdate())
            assertFalse("o APK da versão retirada saiu do disco", apkFile(7).exists())
        }
    }

    // 10. O vigia recusou uma leitura velha: o diagnóstico diz isso, em vez de continuar contando a consulta anterior.
    @Test
    fun `10 - the watchdog leaves a trace of a stale manifest`() {
        val v7 = offerV7WithdrawAt2000AndRestart()
        assertEquals("up_to_date", store.readLastBackgroundDiagnostic())
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 1_000L) }

        assertFalse(UpdateBackgroundCheck.runIfDue(app))

        assertEquals("stale_manifest", store.readLastBackgroundDiagnostic())
    }

    // 11. O processo morreu entre gravar a marca (2000) e retirar a oferta 7 (1000): a do disco não volta à tela, nem o APK fica.
    // Sem o conserto: a abertura mostrava a 7 retirada e "Atualizar agora" a instalava do disco.
    @Test
    fun `11 - an offer on disk older than the watermark does not come back when the app opens`() {
        val v7 = update(7)
        val apk7 = apkFile(7)
        store.writeCachedUpdate(v7, 1_000L)
        assertTrue(store.admitManifestIssuedAt(2_000L))

        simulateProcessRestart()

        assertFalse("a tela não oferece a versão retirada", UpdateRuntime.state.value is UpdateCheckState.Available)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse("o APK saiu do disco", apk7.exists())

        // Controle: a oferta do manifesto mais novo já lido volta como sempre.
        store.writeCachedUpdate(v7, 2_000L)
        simulateProcessRestart()
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
    }

    // 12. O processo morreu entre gravar a marca (2000) e tirar o aviso da versão 7 (1000) da bandeja: ao reabrir, o aviso some.
    // Sem o conserto: cache e APK saíam na abertura, mas a notificação de nova versão continuava na bandeja.
    @Test
    fun `12 - a tray notice older than the watermark is cleared when the app opens`() {
        val v7 = update(7)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7, 1_000L) }
        assertTrue("vigia anuncia a versão 7", UpdateBackgroundCheck.runIfDue(app))
        assertNotNull("aviso da 7 está na bandeja", trayNotice())
        assertEquals(1_000L, store.readLastNotifiedManifestIssuedAt())
        assertTrue(store.admitManifestIssuedAt(2_000L))

        simulateProcessRestart()

        assertNull("aviso de versão retirada saiu da bandeja", trayNotice())
        assertTrue(store.isNotificationCleared())

        // Controle: aviso com carimbo 2000 (igual à marca) continua na bandeja.
        resetScenario()
        val v7Fresh = update(7)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(v7Fresh, 2_000L) }
        assertTrue("vigia anuncia a versão 7 no manifesto 2000", UpdateBackgroundCheck.runIfDue(app))
        assertNotNull(trayNotice())
        assertEquals(2_000L, store.readMaxManifestIssuedAt())

        simulateProcessRestart()

        assertNotNull("aviso do manifesto mais novo já lido continua na bandeja", trayNotice())
        assertFalse(store.isNotificationCleared())
    }
}
