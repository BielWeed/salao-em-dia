package com.barberflow.app.update

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4d (21/12/2026): uma leitura atrasada que oferece uma versao MENOR que a oferta atual nao troca a oferta.
 *
 * A 7 esta na tela (manifesto de carimbo 3000). Um CDN atrasado ainda serve o manifesto da 6 (carimbo 1000): antes, a 6 tomava o lugar
 * da 7 na tela e no cache. So uma leitura de carimbo igual ou maior ao da oferta (o canal foi VOLTADO para a 6 de proposito, ver
 * "Retirar uma versao do canal") troca a 7 pela 6.
 */
class CacaK4dUpdateTest : CacaK4UpdateBase() {
    private var readerCalls = 0

    private fun v7OnScreen(issuedAt: Long = 3_000L): Pair<VerifiedUpdate, java.io.File> {
        val (v7, apk7) = cachedOffer(7, issuedAt)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        return v7 to apk7
    }

    private fun assertV7Intact(v7: VerifiedUpdate, apk7: java.io.File) {
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertEquals(v7, UpdateRuntime.availableBannerUpdate.value)
        assertEquals("o cache segue na 7", v7, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(7))
        assertTrue("o APK da 7 segue no disco", apk7.exists())
    }

    @Test fun `caca K4d - the watchdog reads an older manifest that offers a lower version - the offer on screen and the cache stay`() {
        val (v7, apk7) = v7OnScreen()
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 1_000L)

        assertV7Intact(v7, apk7)
    }

    @Test fun `caca K4d - the open-app check reads an older manifest that offers a lower version - the offer on screen and the cache stay`() = runBlocking {
        val (v7, apk7) = v7OnScreen()
        val v6 = update(6)
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(v6, 1_000L) }

        UpdateRuntime.runStartupTasks(app)

        assertTrue("a consulta de fato leu o manifesto", readerCalls > 0)
        assertV7Intact(v7, apk7)
    }

    @Test fun `caca K4d - the manual check reads an older manifest that offers a lower version - the offer and the cache stay`() {
        val (v7, apk7) = v7OnScreen()
        val v6 = update(6)
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(v6, 1_000L) }

        UpdateRuntime.checkForUpdates(app)
        awaitManualCheck()

        assertTrue("a consulta de fato leu o manifesto", readerCalls > 0)
        assertV7Intact(v7, apk7)
    }

    @Test fun `caca K4d - only the cache holds the 7 and the app is closed - a lagging reading of the 6 does not overwrite it`() {
        val (v7, apk7) = cachedOffer(7, issuedAt = 3_000L)
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 1_000L)

        assertEquals("o cache segue na 7", v7, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(7))
        assertNotEquals("a tela nao passou a oferecer a 6", UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertTrue(apk7.exists())
    }

    @Test fun `caca K4d - the channel was put back on the 6 on purpose, a reading as new as the 7 or newer - the 6 replaces the 7 and the apk of the 7 goes`() {
        for (readingStamp in listOf(3_000L, 4_000L)) {
            setUpK4()
            val (_, apk7) = v7OnScreen()
            val v6 = update(6)

            UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = readingStamp)

            assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
            assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
            assertEquals(v6, store.readCachedUpdate())
            assertEquals(readingStamp, store.readCachedOfferIssuedAt(6))
            assertFalse("o APK da 7 retirada sai do disco", apk7.exists())
        }
    }

    @Test fun `caca K4d control - a higher version, or the same one, replaces the offer as before`() {
        v7OnScreen()
        val v8 = update(8)
        UpdateRuntime.publishBackgroundUpdate(app, v8, manifestIssuedAt = 5_000L)
        assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)
        assertEquals(v8, store.readCachedUpdate())
        assertEquals(5_000L, store.readCachedOfferIssuedAt(8))

        // a mesma versao relida por um manifesto mais velho nao rebaixa o carimbo, e a oferta continua na tela
        UpdateRuntime.publishBackgroundUpdate(app, v8, manifestIssuedAt = 4_500L)
        assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)
        assertEquals(5_000L, store.readCachedOfferIssuedAt(8))
    }

    @Test fun `caca K4d control - with no stamp on either side the lower version still replaces the offer as before`() {
        cachedOffer(7, issuedAt = 0L).also { UpdateRuntime.setAvailableUpdateForTest(it.first) }
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = ManifestReading.UNKNOWN_ISSUED_AT)

        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(v6, store.readCachedUpdate())
    }
}
