package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4g (21/12/2026): cache SEM carimbo (gravado pela 0.5.32) usa o carimbo do AVISO da bandeja como reserva, quando o aviso e da
 * MESMA versao da oferta.
 *
 * Por que da para amarrar com seguranca: `last_notified_version_code` e `last_notified_manifest_issued_at` sao gravados na MESMA
 * `apply` (`writeLastNotifiedVersionCode`), entao o carimbo do aviso e sempre do manifesto que trouxe aquela versao. Ele e um
 * limite inferior do carimbo da oferta (o aviso sai uma vez por versao, na primeira leitura que a trouxe): errar para esse lado so
 * deixa a retirada um pouco mais facil do que com o carimbo exato, e continua melhor que "sem carimbo", que e retirar com qualquer leitura.
 */
class CacaK4gUpdateTest : CacaK4UpdateBase() {
    /** A 6 no cache no formato da 0.5.32 (sem carimbo), na tela, com APK; o aviso da bandeja da 6 guardou [noticeStamp]. */
    private fun legacyOfferWithNoticeOfSameVersion(noticeStamp: Long): Pair<VerifiedUpdate, java.io.File> {
        val offered = update(6)
        writeCacheLikeVersion0532(offered)
        store.writeLastNotifiedVersionCode(6, noticeStamp)
        UpdateRuntime.ensureStartupCleanup(app) // hidrata a oferta do cache na tela
        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertEquals("sem carimbo no cache", ManifestReading.UNKNOWN_ISSUED_AT, store.readCachedOfferIssuedAt(6))
        return offered to apkFile(6)
    }

    @Test fun `caca K4g - a lagging reading older than the notice of the same version does not withdraw the legacy offer`() {
        val (offered, apk) = legacyOfferWithNoticeOfSameVersion(noticeStamp = 2_000L)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)

        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertEquals(offered, store.readCachedUpdate())
        assertTrue(apk.exists())
    }

    @Test fun `caca K4g - a reading as new as the notice of the same version, or newer, withdraws the legacy offer`() {
        for (readingStamp in listOf(2_000L, 3_000L)) {
            setUpK4()
            val (_, apk) = legacyOfferWithNoticeOfSameVersion(noticeStamp = 2_000L)

            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = readingStamp)

            assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
            assertNull(store.readCachedUpdate())
            assertFalse(apk.exists())
        }
    }

    @Test fun `caca K4g - the cache of the legacy offer on its own, with the app closed, is also protected by the notice`() {
        val offered = update(6)
        writeCacheLikeVersion0532(offered)
        store.writeLastNotifiedVersionCode(6, 2_000L)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)
        assertEquals(offered, store.readCachedUpdate())
        assertTrue(apkFile(6).exists())

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_000L)
        assertNull(store.readCachedUpdate())
    }

    @Test fun `caca K4g - a notice of ANOTHER version is not a stamp for this offer - the legacy rule applies`() {
        val offered = update(6)
        writeCacheLikeVersion0532(offered)
        store.writeLastNotifiedVersionCode(7, 5_000L) // aviso da 7, nao da 6
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)

        // Leitura sem carimbo: se o 5000 da 7 valesse para a 6, ela nao a retiraria. (Desde a K5, uma de 1000 nem entraria.)
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 0L)

        assertEquals("sem amarra segura, vale o de antes: a leitura retira", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(store.readCachedUpdate())
    }

    @Test fun `caca K4g - a notice with no stamp, from an older version of the app, changes nothing`() {
        val offered = update(6)
        writeCacheLikeVersion0532(offered)
        store.writeLastNotifiedVersionCode(6) // sem carimbo (0)
        UpdateRuntime.ensureStartupCleanup(app)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)

        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(store.readCachedUpdate())
    }

    @Test fun `caca K4g - the stamp in the cache wins over the notice`() {
        val (offered, apk) = cachedOffer(6, issuedAt = 2_500L)
        UpdateRuntime.setAvailableUpdateForTest(offered)
        store.writeLastNotifiedVersionCode(6, 1_000L)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 2_200L)

        assertEquals(UpdateCheckState.Available(offered), UpdateRuntime.state.value)
        assertTrue(apk.exists())
    }
}
