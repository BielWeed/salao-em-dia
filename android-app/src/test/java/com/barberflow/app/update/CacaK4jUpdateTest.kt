package com.barberflow.app.update

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4j (21/12/2026): o simetrico da K4d. Uma leitura atrasada que oferece uma versao MAIOR que a oferta atual tambem nao a troca.
 *
 * O canal foi VOLTADO da 7 para a 6 (manifesto da 6 com carimbo 3000). A 6 esta na tela. Um CDN atrasado ainda serve o manifesto da 7
 * (carimbo 2000, mais velho): antes, a 7 retirada tomava o lugar da 6 na tela e no cache, e a dona instalava a versao retirada. Regra:
 * qualquer versao DIFERENTE da oferta so a troca com carimbo da leitura igual ou maior que o da oferta.
 */
class CacaK4jUpdateTest : CacaK4UpdateBase() {
    private var readerCalls = 0

    private fun v6OnScreen(issuedAt: Long = 3_000L): Pair<VerifiedUpdate, java.io.File> {
        val (v6, apk6) = cachedOffer(6, issuedAt)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        return v6 to apk6
    }

    private fun assertV6Intact(v6: VerifiedUpdate, apk6: java.io.File) {
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
        assertEquals("o cache segue na 6", v6, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(6))
        assertTrue("o APK da 6 segue no disco", apk6.exists())
    }

    @Test fun `caca K4j - the watchdog reads an older manifest that offers a higher version - the offer on screen and the cache stay`() {
        val (v6, apk6) = v6OnScreen()
        val v7 = update(7)

        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 2_000L)

        assertV6Intact(v6, apk6)
    }

    @Test fun `caca K4j - the open-app check reads an older manifest that offers a higher version - the offer on screen and the cache stay`() = runBlocking {
        val (v6, apk6) = v6OnScreen()
        val v7 = update(7)
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(v7, 2_000L) }

        UpdateRuntime.runStartupTasks(app)

        assertTrue("a consulta de fato leu o manifesto", readerCalls > 0)
        assertV6Intact(v6, apk6)
    }

    @Test fun `caca K4j - the manual check reads an older manifest that offers a higher version - the offer and the cache stay`() {
        val (v6, apk6) = v6OnScreen()
        val v7 = update(7)
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(v7, 2_000L) }

        UpdateRuntime.checkForUpdates(app)
        awaitManualCheck()

        assertTrue("a consulta de fato leu o manifesto", readerCalls > 0)
        assertV6Intact(v6, apk6)
    }

    @Test fun `caca K4j - only the cache holds the 6 and the app is closed - a lagging reading of the 7 does not overwrite it`() {
        val (v6, apk6) = cachedOffer(6, issuedAt = 3_000L)
        val v7 = update(7)

        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 2_000L)

        assertEquals("o cache segue na 6", v6, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(6))
        assertTrue(apk6.exists())
    }

    @Test fun `caca K4j - a reading with no stamp does not replace a stamped offer by a higher version`() {
        val (v6, apk6) = v6OnScreen()
        val v7 = update(7)

        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = ManifestReading.UNKNOWN_ISSUED_AT)

        assertV6Intact(v6, apk6)
    }

    @Test fun `caca K4j control - a higher version from a manifest as new as the offer or newer replaces it`() {
        for (readingStamp in listOf(3_000L, 4_000L)) {
            setUpK4()
            v6OnScreen()
            val v7 = update(7)

            UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = readingStamp)

            assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
            assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
            assertEquals(v7, store.readCachedUpdate())
            assertEquals(readingStamp, store.readCachedOfferIssuedAt(7))
        }
    }

    @Test fun `caca K4j control - an offer with no stamp is replaced by a higher version as before`() {
        v6OnScreen(issuedAt = 0L)
        val v7 = update(7)

        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 2_000L)

        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, store.readCachedUpdate())
    }
}
