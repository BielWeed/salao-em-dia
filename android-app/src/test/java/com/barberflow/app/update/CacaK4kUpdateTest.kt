package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Caca K4k (21/12/2026): a falha de instalacao que manda consultar o canal de novo (INTEGRITY_FAILED, INVALID_PACKAGE, ...) e o
 * "Tentar de novo" dela apagavam o cache da oferta SEM olhar a versao: a 7 baixando, o vigia gravando a 8 no cache, a 7 falhando na
 * conferencia, e o cache da 8 ia embora junto. Agora so apaga o cache se ele ainda e da versao que falhou, sob a trava da tela.
 */
class CacaK4kUpdateTest : CacaK4UpdateBase() {
    private fun awaitInstallFailed() {
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value !is UpdateCheckState.InstallFailed && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("a falha de instalacao chegou", UpdateRuntime.state.value is UpdateCheckState.InstallFailed)
    }

    /** A 7 em conferencia (a validacao fica presa ate o `release`); devolve a 7 e a trava que a solta. */
    private fun startV7WithValidatorHeld(result: ApkValidationResult): Pair<VerifiedUpdate, CountDownLatch> {
        val (v7, _) = cachedOffer(7, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v7)
        val inValidation = CountDownLatch(1)
        val release = CountDownLatch(1)
        UpdateRuntime.apkValidator = { _, _, _ ->
            inValidation.countDown()
            release.await(10, TimeUnit.SECONDS)
            result
        }
        UpdateRuntime.startUpdate(app, v7)
        assertTrue("o APK da 7 esta sendo conferido", inValidation.await(10, TimeUnit.SECONDS))
        return v7 to release
    }

    @Test fun `caca K4k - the 7 fails the check while the watchdog stored the 8 - the cache of the 8 stays`() {
        val (_, release) = startV7WithValidatorHeld(ApkValidationResult.Invalid(ApkValidationError.PACKAGE_MISMATCH))
        val v8 = update(8)
        UpdateRuntime.publishBackgroundUpdate(app, v8, manifestIssuedAt = 3_000L)
        assertEquals("o vigia gravou a 8 enquanto a 7 era conferida", v8, store.readCachedUpdate())

        release.countDown()
        UpdateRuntime.awaitIdleForTest()

        // Desde a 0.5.99 (failOperationFromWorker), a falha da 7 já substituída pela 8 (carimbo maior)
        // transiciona direto para Available(v8) em vez de sobrescrever a tela com InstallFailed(v7).
        assertEquals(UpdateCheckState.Available(v8), UpdateRuntime.state.value)
        assertEquals(v8, UpdateRuntime.availableBannerUpdate.value)
        assertEquals("o cache segue na 8", v8, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(8))
        assertTrue("o APK da 8 segue no disco", apkFile(8).exists())
        assertFalse("o APK da 7, que falhou, sai", apkFile(7).exists())
    }

    @Test fun `caca K4k control - the 7 fails the check and the cache is still the 7 - the cache and the apk of the 7 go`() {
        val (v7, release) = startV7WithValidatorHeld(ApkValidationResult.Invalid(ApkValidationError.PACKAGE_MISMATCH))

        release.countDown()
        awaitInstallFailed()

        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INVALID_PACKAGE, v7), UpdateRuntime.state.value)
        assertNull("o cache da 7 que falhou sai", store.readCachedUpdate())
        assertFalse(apkFile(7).exists())
    }

    @Test fun `caca K4k - Try again on a failure that asks for a new check while the cache holds the 8 - the cache of the 8 stays`() {
        val (v7, _) = cachedOffer(7, issuedAt = 2_000L)
        val v8 = update(8)
        store.writeCachedUpdate(v8, 3_000L)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INVALID_PACKAGE, v7)
        UpdateRuntime.manifestReader = { throw java.io.IOException("offline") }

        UpdateRuntime.onSecondaryAction(app)
        awaitManualCheck()

        assertEquals("o cache segue na 8", v8, store.readCachedUpdate())
        assertEquals(3_000L, store.readCachedOfferIssuedAt(8))
        assertFalse("o APK da 7 sai", apkFile(7).exists())
        assertTrue(apkFile(8).exists())
    }

    @Test fun `caca K4k control - Try again with the cache still on the failed version - the cache goes as before`() {
        val (v7, _) = cachedOffer(7, issuedAt = 2_000L)
        UpdateRuntime.setInstallFailedForTest(UpdateFailureReason.INVALID_PACKAGE, v7)
        UpdateRuntime.manifestReader = { throw java.io.IOException("offline") }

        UpdateRuntime.onSecondaryAction(app)
        awaitManualCheck()

        assertNull(store.readCachedUpdate())
        assertFalse(apkFile(7).exists())
    }
}
