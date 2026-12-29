package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Caca K4f (21/12/2026): o vigia acorda com o app fechado (tela em Idle) e le que a oferta guardada foi retirada. Antes, ele apagava o
 * cache mas deixava o APK baixado em `filesDir/updates/N.apk` (e o `.part`) no disco. Agora o arquivo da versao retirada sai junto.
 */
class CacaK4fUpdateTest : CacaK4UpdateBase() {
    private fun partFile(versionCode: Int) = File(apkFile(versionCode).parentFile, "$versionCode.apk.part")

    @Test fun `caca K4f - the watchdog wakes with the app closed and the offer was withdrawn - the cache, the apk and the part file go`() {
        val (_, apk6) = cachedOffer(6, issuedAt = 2_000L)
        partFile(6).writeBytes(byteArrayOf(1, 2, 3))
        assertNull("o app esta fechado: nada na tela", UpdateRuntime.availableBannerUpdate.value)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L)

        assertNull(store.readCachedUpdate())
        assertFalse("o APK da versao retirada sai", apk6.exists())
        assertFalse("o .part tambem", partFile(6).exists())
    }

    @Test fun `caca K4f - the watchdog reads an older manifest with the app closed - the cache and the apk stay`() {
        val (offered, apk6) = cachedOffer(6, issuedAt = 2_000L)

        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 1_000L)

        assertEquals(offered, store.readCachedUpdate())
        assertTrue(apk6.exists())
    }

    @Test fun `caca K4f - the whole watchdog check wipes the apk of the withdrawn version`() {
        val (_, apk6) = cachedOffer(6, issuedAt = 2_000L)
        UpdateBackgroundCheck.manifestReader = { _, _, _ -> ManifestReading(null, 3_000L) }

        UpdateBackgroundCheck.runIfDue(app)

        assertNull(store.readCachedUpdate())
        assertFalse(apk6.exists())
    }

    @Test(timeout = 30_000)
    fun `caca K4f - the apk being verified for installation is not deleted under it when the withdrawal arrives`() {
        val (offered, apk6) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(offered)
        val inValidation = CountDownLatch(1)
        val release = CountDownLatch(1)
        UpdateRuntime.apkValidator = { _, _, _ ->
            inValidation.countDown()
            release.await(10, TimeUnit.SECONDS)
            ApkValidationResult.Valid
        }
        val installCalls = AtomicInteger(0)
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated ->
            installCalls.incrementAndGet()
            onCreated(61)
            61
        }

        try {
            UpdateRuntime.startUpdate(app, offered)
            assertTrue("o APK esta sendo conferido", inValidation.await(10, TimeUnit.SECONDS))

            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L)

            assertTrue("o APK que esta sendo conferido nao e apagado debaixo da operacao", apk6.exists())
        } finally {
            release.countDown()
        }
        UpdateRuntime.awaitIdleForTest()
        assertEquals(0, installCalls.get())
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNull(UpdateRuntime.availableBannerUpdate.value)
        assertFalse(apk6.exists())
    }
}
