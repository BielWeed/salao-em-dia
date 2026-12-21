package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4m (21/12/2026), achado do Gemini (verificado): a K4e abandonava a sessao do dialogo do sistema sempre que a oferta que SAI era da
 * sessao... ou de qualquer outra, porque o teste era "a tela esta esperando o dialogo". Com o prazo da 6 vencido e a 8 no cache, a oferta
 * "atual" passava a ser a 8 (do cache); o canal voltando para a 7 (que NAO e menor que a 6 da sessao) derrubava a sessao da 6 sem motivo.
 * Agora a sessao so e abandonada com uma versao MENOR que a dela e com a prova do carimbo dela.
 */
class CacaK4mUpdateTest : CacaK4UpdateBase() {
    @Test fun `caca K4m - the session waits for the 6 that expired, the cache holds the 8, the channel goes back to the 7 - the session of the 6 is not abandoned`() {
        val v6 = update(6).copy(expiresAt = nowMs - 1_000L)
        UpdateRuntime.setAwaitingInstallForTest(v6, 60)
        val v8 = update(8)
        store.writeCachedUpdate(v8, 4_000L)
        val v7 = update(7)

        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 5_000L)

        assertTrue("a sessao da 6 segue aberta", abandoned.isEmpty())
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertEquals("a 7 ficou no cache", v7, store.readCachedUpdate())
        assertEquals(5_000L, store.readCachedOfferIssuedAt(7))
    }

    @Test fun `caca K4m control - the session waits for the 7, the channel goes back to the 6 with the proof - the session is abandoned and the 6 is offered`() {
        val (v7, _) = cachedOffer(7, issuedAt = 3_000L)
        UpdateRuntime.setAwaitingInstallForTest(v7, 70)
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 4_000L)

        assertEquals(listOf(70), abandoned)
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(v6, store.readCachedUpdate())
    }
}
