package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4c (21/12/2026): "Procurar atualizacao" (a consulta manual) obedece a mesma regra do carimbo das outras rotas.
 *
 * Antes, quando a consulta voltava sem versao nova, ela apagava a oferta, o cache e punha "atualizado" sem olhar o `issuedAt`: um CDN
 * atrasado (manifesto mais velho que o da oferta) zerava tudo. E, mesmo quando a retirada era de verdade, o APK baixado ficava no disco.
 */
class CacaK4cUpdateTest : CacaK4UpdateBase() {
    private fun offerOnScreen(issuedAt: Long): Pair<VerifiedUpdate, java.io.File> {
        val (offered, apk) = cachedOffer(6, issuedAt)
        UpdateRuntime.setAvailableUpdateForTest(offered)
        return offered to apk
    }

    private var readerCalls = 0

    private fun manualCheckReads(issuedAt: Long) {
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(null, issuedAt) }
        UpdateRuntime.checkForUpdates(app)
        awaitManualCheck()
        assertTrue("a consulta de fato leu o manifesto (o teste nao passa por uma saida antecipada)", readerCalls > 0)
    }

    @Test fun `caca K4c - the manual check reads an older manifest from a lagging CDN - the offer, the cache and the apk stay`() {
        val (offered, apk) = offerOnScreen(issuedAt = 2_000L)

        manualCheckReads(issuedAt = 1_000L)

        assertEquals("a tela volta a oferta que ainda vale", UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertEquals(offered, UpdateRuntime.availableBannerUpdate.value)
        assertEquals("o cache segue", offered, store.readCachedUpdate())
        assertEquals(2_000L, store.readCachedOfferIssuedAt(6))
        assertTrue("o APK conferido segue no disco", apk.exists())
    }

    @Test fun `caca K4c - the manual check reads a manifest with no stamp - it proves nothing against a stamped offer`() {
        val (offered, apk) = offerOnScreen(issuedAt = 2_000L)

        manualCheckReads(issuedAt = ManifestReading.UNKNOWN_ISSUED_AT)

        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertEquals(offered, store.readCachedUpdate())
        assertTrue(apk.exists())
    }

    @Test fun `caca K4c - the manual check reads a manifest as new as the offer - the offer, the cache and the downloaded apk go`() {
        val (_, apk) = offerOnScreen(issuedAt = 2_000L)

        manualCheckReads(issuedAt = 2_000L)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
        assertFalse("o APK da versao retirada sai do disco", apk.exists())
    }

    @Test fun `caca K4c - the manual check on an offer with no stamp, cached by 0_5_32, still withdraws it and removes the apk`() {
        val offered = update(6)
        val apk = apkFile(6)
        writeCacheLikeVersion0532(offered)
        UpdateRuntime.ensureStartupCleanup(app) // hidrata a oferta do cache na tela
        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)

        manualCheckReads(issuedAt = 1_000L)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(store.readCachedUpdate())
        assertFalse(apk.exists())
    }

    @Test fun `caca K4c control - the manual check with nothing on offer says up to date`() {
        manualCheckReads(issuedAt = 1_000L)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertNull(store.readCachedUpdate())
    }
}
