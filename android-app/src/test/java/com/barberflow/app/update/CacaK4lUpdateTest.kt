package com.barberflow.app.update

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4l (21/12/2026), achado do Gemini (verificado): o cache guarda uma versao e a tela pode estar em outra. Com a tela na 6 (esperando o
 * dialogo do sistema) e a 7 ja no cache (carimbo 3000), uma leitura atrasada da 6 (carimbo 1500) gravava a 6 POR CIMA da 7 no cache, porque a
 * oferta "atual" e a da tela (a mesma versao da leitura) e so ela era conferida. Agora o cache tambem e conferido: uma versao diferente da que
 * ele guarda so a troca com carimbo igual ou maior que o dela.
 */
class CacaK4lUpdateTest : CacaK4UpdateBase() {
    private var readerCalls = 0

    /** A tela espera o dialogo da 6 (carimbo 2000, sessao 60) e a 7 (3000) ja esta no cache. */
    private fun v6WaitingAndV7InCache(): Pair<VerifiedUpdate, VerifiedUpdate> {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAwaitingInstallForTest(v6, 60)
        val v7 = update(7)
        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L)
        assertEquals("o vigia gravou a 7 no cache", v7, store.readCachedUpdate())
        assertEquals("a tela segue esperando o dialogo da 6", UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        return v6 to v7
    }

    private fun assertV7StillInCache(v7: VerifiedUpdate) {
        assertEquals("o cache segue na 7", v7, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(7))
    }

    @Test fun `caca K4l - the watchdog reads an older manifest of the version on screen while a newer one is in the cache - the cache stays on the newer one`() {
        val (v6, v7) = v6WaitingAndV7InCache()

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 1_500L)

        assertV7StillInCache(v7)
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertTrue("a sessao do dialogo segue", abandoned.isEmpty())
    }

    @Test fun `caca K4l - the open-app check reads an older manifest of the version on screen while a newer one is in the cache - the cache stays on the newer one`() = runBlocking {
        val (v6, v7) = v6WaitingAndV7InCache()
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(v6, 1_500L) }

        UpdateRuntime.runStartupTasks(app)

        assertTrue("a consulta de fato rodou", readerCalls > 0)
        assertV7StillInCache(v7)
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
    }

    @Test fun `caca K4l - the manual check reads an older manifest of the version on screen while a newer one is in the cache - the cache stays on the newer one`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        val v7 = update(7)
        store.writeCachedUpdate(v7, 3_000L)
        UpdateRuntime.manifestReader = { readerCalls++; ManifestReading(v6, 1_500L) }

        UpdateRuntime.checkForUpdates(app)
        awaitManualCheck()

        assertTrue("a consulta de fato rodou", readerCalls > 0)
        assertV7StillInCache(v7)
        // Achado da Adega (22/12): recusada a leitura, a tela fica com a oferta conhecida de MAIOR carimbo, nao com a que ela mostrava.
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
    }

    @Test fun `caca K4l control - a manifest of the version on screen as new as the one in the cache puts that version back in the cache`() {
        for (readingStamp in listOf(3_000L, 4_000L)) {
            setUpK4()
            val (v6, _) = v6WaitingAndV7InCache()

            UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = readingStamp)

            assertEquals(v6, store.readCachedUpdate())
            assertEquals(readingStamp, store.readCachedOfferIssuedAt(6))
        }
    }
}
