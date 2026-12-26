package com.barberflow.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Caca K4q (21/12/2026), achado do Gemini da Adega e do Neon (verificado): os toques da tela decidiam com o retrato do Compose, nao com o
 * estado de agora.
 *  - "Atualizar agora" lia `Available(update)` do retrato e chamava `startUpdate` sem conferir, sob a trava, que a tela ainda mostrava essa
 *    versao: entre o toque e a trava o vigia podia retira-la, e a versao retirada baixava e instalava. Agora o botao e uma acao sob a trava
 *    (`startUpdateIfShown`), como o "Tentar de novo".
 *  - `openPermissionSettings` gravava `InstallFailed(PERMISSION_SETTINGS_UNAVAILABLE, versao)` por cima do estado que estivesse la (um
 *    "atualizado" depois da retirada), o que reativava o "Tentar de novo" da versao retirada. Agora so grava se a tela ainda espera a permissao
 *    DESSA versao.
 */
class CacaK4qUpdateTest : CacaK4UpdateBase() {
    private val installerCalls = AtomicInteger()
    private val validatorCalls = AtomicInteger()
    private val downloaderCalls = AtomicInteger()

    private fun countCalls() {
        UpdateRuntime.apkValidator = { _, _, _ -> validatorCalls.incrementAndGet(); ApkValidationResult.Valid }
        UpdateRuntime.apkInstaller = { _, _, _, _, onCreated -> installerCalls.incrementAndGet(); onCreated(61); 61 }
        UpdateRuntime.apkDownloader = { _, _, _, _ -> downloaderCalls.incrementAndGet(); error("sem rede no teste") }
    }

    private fun assertNothingStarted() {
        UpdateRuntime.awaitIdleForTest()
        assertEquals(0, installerCalls.get())
        assertEquals(0, validatorCalls.get())
        assertEquals(0, downloaderCalls.get())
    }

    private fun awaitState(predicate: (UpdateCheckState) -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!predicate(UpdateRuntime.state.value) && System.currentTimeMillis() < deadline) Thread.sleep(10)
    }

    @Test fun `caca K4q - the tap on Update now arrives after the watchdog withdrew the version - nothing is downloaded or installed`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        countCalls()
        val shownWhenTapped = (UpdateRuntime.state.value as UpdateCheckState.Available).update
        UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)

        UpdateRuntime.startUpdateIfShown(app, shownWhenTapped)

        assertEquals("a tela segue em atualizado", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
        assertNothingStarted()
    }

    @Test fun `caca K4q - the tap arrives after another version took the place of the one shown - the version shown now is left alone`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        countCalls()
        val v7 = update(7)
        UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 3_000L)
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)

        UpdateRuntime.startUpdateIfShown(app, v6)

        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
        assertNothingStarted()
    }

    @Test fun `caca K4q control - the tap on the version that is still shown starts the update as before`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        countCalls()

        UpdateRuntime.startUpdateIfShown(app, v6)
        awaitState { it is UpdateCheckState.AwaitingConfirmation }

        assertEquals(UpdateCheckState.AwaitingConfirmation(v6), UpdateRuntime.state.value)
        assertEquals(1, installerCalls.get())
    }

    @Test fun `caca K4q - the settings screen cannot open and the version was withdrawn meanwhile - the screen stays up to date`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.startUpdate(app, v6)
        assertEquals(UpdateCheckState.NeedsPermission(v6), UpdateRuntime.state.value)
        UpdateRuntime.permissionSettingsOpener = {
            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L)
            false
        }

        UpdateRuntime.openPermissionSettings(app)

        assertEquals("a retirada nao volta como falha do \"Tentar de novo\"", UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test fun `caca K4q control - the settings screen cannot open and nothing changed - the failure is shown as before`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.setAvailableUpdateForTest(v6)
        UpdateRuntime.canInstallChecker = { false }
        UpdateRuntime.startUpdate(app, v6)
        assertTrue(UpdateRuntime.state.value is UpdateCheckState.NeedsPermission)
        UpdateRuntime.permissionSettingsOpener = { false }

        UpdateRuntime.openPermissionSettings(app)

        assertEquals(
            UpdateCheckState.InstallFailed(UpdateFailureReason.PERMISSION_SETTINGS_UNAVAILABLE, v6),
            UpdateRuntime.state.value,
        )
    }
}
