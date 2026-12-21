package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caca K4n (21/12/2026), achado do Gemini (verificado): o carimbo da oferta que a K4a guarda na memoria nao vinha do disco. Com o processo
 * novo, `hydrateCachedUpdate` punha a 7 na tela sem lembrar o carimbo dela (3000); se a instalacao falhava (e o cache da 7 saia), uma leitura
 * atrasada da 6 (1000) via a 7 como oferta SEM carimbo e a trocava. Agora o carimbo do disco entra na memoria quando a oferta e hidratada.
 */
class CacaK4nUpdateTest : CacaK4UpdateBase() {
    private fun awaitInstallFailed() {
        val deadline = System.currentTimeMillis() + 10_000L
        while (UpdateRuntime.state.value !is UpdateCheckState.InstallFailed && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("a falha de instalacao chegou", UpdateRuntime.state.value is UpdateCheckState.InstallFailed)
    }

    @Test fun `caca K4n - a new process shows the 7 from the cache, the install fails and the cache goes - a lagging reading of the 6 does not replace the 7`() {
        val (v7, _) = cachedOffer(7, issuedAt = 3_000L)
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals("a oferta voltou do disco para a tela", UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        UpdateRuntime.apkValidator = { _, _, _ -> ApkValidationResult.Invalid(ApkValidationError.PACKAGE_MISMATCH) }
        UpdateRuntime.startUpdate(app, v7)
        awaitInstallFailed()
        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INVALID_PACKAGE, v7), UpdateRuntime.state.value)
        assertNull("a falha tirou o cache da 7", store.readCachedUpdate())
        val v6 = update(6)

        UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 1_000L)

        assertEquals(UpdateCheckState.InstallFailed(UpdateFailureReason.INVALID_PACKAGE, v7), UpdateRuntime.state.value)
        assertNull("a 6 atrasada nao entrou no cache", store.readCachedUpdate())
    }
}
