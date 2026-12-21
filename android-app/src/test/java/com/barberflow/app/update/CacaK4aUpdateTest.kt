package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4a (21/12/2026): o carimbo da oferta que esta NA TELA nao pode depender do cache, que guarda uma versao so.
 *
 * Cenario: a tela espera o dialogo do sistema para a 6 (carimbo 2000) e a 7 chega (carimbo 3000) e sobrescreve o cache. Antes, uma
 * leitura atrasada de carimbo 1000 ("sem versao nova") perguntava ao cache o carimbo da 6, recebia "desconhecido" (o cache agora e da
 * 7), tratava a 6 como oferta sem carimbo, a retirava, abandonava a sessao e ainda apagava o cache da 7.
 */
class CacaK4aUpdateTest : CacaK4UpdateBase() {
    /** A 6 espera o dialogo do sistema (sessao 60), e a 7 chega pelo vigia e vai para o cache; a tela segue na 6. */
    private fun v6WaitsForTheSystemDialogAndV7LandsInTheCache(v6Stamp: Long): Triple<VerifiedUpdate, java.io.File, VerifiedUpdate> {
        val (v6, apk6) = cachedOffer(6, issuedAt = v6Stamp)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 60)
        val v7 = update(7)
        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L)
        assertEquals("a tela segue na 6", UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertEquals("o cache e da 7", v7, store.readCachedUpdate())
        return Triple(v6, apk6, v7)
    }

    @Test fun `caca K4a - a newer version lands in the cache while the old one waits for the system dialog - a lagging reading does not retire the one on screen`() {
        val (v6, apk6, v7) = v6WaitsForTheSystemDialogAndV7LandsInTheCache(v6Stamp = 2_000L)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)

        assertEquals("a 6 segue esperando o dialogo", UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertTrue("a sessao do instalador nao foi abandonada: $abandoned", abandoned.isEmpty())
        assertTrue("o APK da 6 segue no disco", apk6.exists())
        assertEquals("o cache da 7 segue", v7, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(7))
    }

    @Test fun `caca K4a - the retirement of the version on screen proven by its own stamp does not erase the cache of the other version`() {
        val (_, apk6, v7) = v6WaitsForTheSystemDialogAndV7LandsInTheCache(v6Stamp = 2_000L)

        // 2500: mais nova que o manifesto da 6 (2000) e mais velha que o da 7 (3000). Retira a 6; a 7 e de depois da leitura.
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_500L)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertEquals("a sessao da 6 foi abandonada", listOf(60), abandoned)
        assertFalse("o APK da 6 saiu", apk6.exists())
        assertEquals("o cache da 7 NAO e apagado pela retirada da 6", v7, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(7))
    }

    @Test fun `caca K4a - a version on screen with no known stamp is still retired by a reading, and the cache of the other version stays`() {
        val (_, apk6, v7) = v6WaitsForTheSystemDialogAndV7LandsInTheCache(v6Stamp = 0L)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertFalse(apk6.exists())
        assertEquals("o cache da 7 segue", v7, store.readCachedUpdate())
    }

    @Test fun `caca K4a control - nothing in the cache but the version on screen - the old rule is the same`() {
        val (v6, apk6) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAwaitingInstallForTest(v6, sessionId = 60)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)
        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertTrue(apk6.exists())

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_000L)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(store.readCachedUpdate())
        assertFalse(apk6.exists())
        assertEquals(listOf(60), abandoned)
    }
}
