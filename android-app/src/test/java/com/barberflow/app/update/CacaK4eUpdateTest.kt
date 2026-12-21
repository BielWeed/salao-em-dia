package com.barberflow.app.update

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4e (21/12/2026): o canal e retirado da N para a N-1 com o dialogo do sistema aberto para a N.
 *
 * Aparelho na 5, tela em AwaitingConfirmation(7) (manifesto de carimbo 3000). O canal volta para a 6 (carimbo 4000). Antes, a leitura
 * trazia a 6, e o `else -> Unit` do estado "esperando a confirmacao" deixava a sessao da 7 aberta: a dona ainda instalava a versao
 * retirada, e o canal oferecia a 6 so depois de a tela sair desse estado. Agora, com a prova do carimbo (igual ou maior), a sessao da 7
 * e abandonada e a tela passa a oferecer a 6.
 *
 * Decisao registrada: so uma versao MENOR que a da sessao abandona a sessao (e a volta do canal). Uma versao maior ou igual nao mexe no
 * dialogo que a dona esta prestes a confirmar (e o comportamento de antes).
 */
class CacaK4eUpdateTest : CacaK4UpdateBase() {
    private fun v7WaitsForTheSystemDialog(): Pair<VerifiedUpdate, java.io.File> {
        val (v7, apk7) = cachedOffer(7, issuedAt = 3_000L)
        UpdateRuntime.setAwaitingInstallForTest(v7, sessionId = 70)
        return v7 to apk7
    }

    private fun assertMovedToV6(v6: VerifiedUpdate, apk7: java.io.File, v6Stamp: Long) {
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)
        assertEquals(v6, UpdateRuntime.availableBannerUpdate.value)
        assertEquals("a sessao da 7 foi abandonada", listOf(70), abandoned)
        assertEquals("o cache passou para a 6", v6, store.readCachedUpdate())
        assertEquals(v6Stamp, store.readCachedOfferIssuedAt(6))
        assertFalse("o APK da 7 retirada saiu", apk7.exists())
    }

    private fun assertV7Intact(v7: VerifiedUpdate, apk7: java.io.File) {
        assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
        assertTrue("nenhuma sessao abandonada: $abandoned", abandoned.isEmpty())
        assertEquals(v7, store.readCachedUpdate())
        assertTrue(apk7.exists())
    }

    @Test fun `caca K4e - the channel goes back to the previous version while the system dialog is open for the withdrawn one - the session is abandoned and the previous version is offered`() {
        val (_, apk7) = v7WaitsForTheSystemDialog()
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 4_000L)

        assertMovedToV6(v6, apk7, v6Stamp = 4_000L)
    }

    @Test fun `caca K4e - the same on the open-app check`() = runBlocking {
        val (_, apk7) = v7WaitsForTheSystemDialog()
        val v6 = update(6)
        UpdateRuntime.manifestReader = { ManifestReading(v6, 4_000L) }

        UpdateRuntime.runStartupTasks(app)

        assertMovedToV6(v6, apk7, v6Stamp = 4_000L)
    }

    @Test fun `caca K4e - a lagging reading of the previous version, older than the offer, leaves the session of the 7 alone`() {
        val (v7, apk7) = v7WaitsForTheSystemDialog()
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 1_000L)

        assertV7Intact(v7, apk7)
    }

    @Test fun `caca K4e - a higher version arrives while the system dialog is open - the dialog is left alone, as before`() {
        val (v7, apk7) = v7WaitsForTheSystemDialog()
        val v8 = update(8)

        UpdateRuntime.publishBackgroundUpdate(app, v8, manifestIssuedAt = 5_000L)

        assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
        assertTrue("nenhuma sessao abandonada: $abandoned", abandoned.isEmpty())
        assertEquals("o cache segue com a mais nova", v8, store.readCachedUpdate())
        assertTrue(apk7.exists())
    }

    @Test fun `caca K4e - the same version read again while the system dialog is open - the dialog is left alone`() {
        val (v7, apk7) = v7WaitsForTheSystemDialog()

        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 5_000L)

        assertEquals(UpdateCheckState.AwaitingConfirmation(v7), UpdateRuntime.state.value)
        assertTrue(abandoned.isEmpty())
        assertTrue(apk7.exists())
        assertEquals(5_000L, store.readCachedOfferIssuedAt(7))
    }
}
