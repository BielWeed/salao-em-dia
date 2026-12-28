package com.barberflow.app.update

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePresentationTest {
    private val sampleUpdate = VerifiedUpdate(
        versionCode = 6,
        versionName = "0.5.0",
        downloadUrl = "https://github.com/barberflow/app/releases/download/v0.5.0/barberflow.apk",
        sha256 = "a".repeat(64),
        expiresAt = 2_000L,
    )

    @Test(timeout = 30_000)
    fun `not configured shows friendly gray message and hides check button`() {
        val view = presentUpdateState(UpdateCheckState.NotConfigured, installedVersionName = "0.4.0")
        assertEquals("0.4.0", view.versionLabel)
        assertEquals(
            "As atualizações automáticas ainda não foram ligadas neste aparelho. Quando houver versão nova, o suporte te envia.",
            view.statusMessage,
        )
        assertEquals(UpdateStatusTone.GRAY, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.progressFraction)
        assertNull(view.installAction)
        assertFalse(view.showCheckButton)
        assertFalse(view.checkButtonEnabled)
        assertFalse(view.showPrivacyNote)
    }

    @Test(timeout = 30_000)
    fun `idle state allows manual check without claiming up to date`() {
        val view = presentUpdateState(UpdateCheckState.Idle, installedVersionName = "0.4.0")
        assertEquals("0.4.0", view.versionLabel)
        assertEquals(UpdateStatusTone.GRAY, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Procurar atualização", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
        assertTrue(view.showPrivacyNote)
    }

    @Test(timeout = 30_000)
    fun `checking shows searching text progress and disables repeat click`() {
        val view = presentUpdateState(UpdateCheckState.Checking, installedVersionName = "0.4.0")
        assertEquals("Procurando versão nova…", view.statusMessage)
        assertEquals(UpdateStatusTone.GRAY, view.statusTone)
        assertTrue(view.isChecking)
        assertNull(view.progressFraction)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Procurar atualização", view.checkButtonLabel)
        assertFalse(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `up to date shows green confirmation and keeps check button`() {
        val view = presentUpdateState(UpdateCheckState.UpToDate, installedVersionName = "0.4.0")
        assertEquals("Você está na versão mais nova.", view.statusMessage)
        assertEquals(UpdateStatusTone.GREEN, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Procurar atualização", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `preparing state shows friendly progress message and hides action buttons`() {
        val view = presentUpdateState(UpdateCheckState.Preparing(sampleUpdate), installedVersionName = "0.4.0")
        assertEquals(UPDATE_PREPARING_MESSAGE, view.statusMessage)
        assertEquals(UpdateStatusTone.GRAY, view.statusTone)
        assertTrue(view.isChecking)
        assertNull(view.progressFraction)
        assertNull(view.installAction)
        assertFalse(view.showCheckButton)
        assertFalse(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `available update shows Atualizar agora button without browser flow`() {
        val view = presentUpdateState(UpdateCheckState.Available(sampleUpdate), installedVersionName = "0.4.0")
        assertEquals("Versão nova disponível: 0.5.0", view.statusMessage)
        assertEquals(UpdateStatusTone.ORANGE, view.statusTone)
        assertFalse(view.isChecking)

        val action = view.installAction
        assertNotNull(action)
        assertEquals("Atualizar para 0.5.0", action!!.title)
        assertEquals("Atualizar agora", action.buttonLabel)
        assertEquals(UpdateActionKind.START_UPDATE, action.kind)
        assertFalse("não deve mencionar navegador", action.hint.lowercase().contains("navegador"))
        assertFalse("a explicação deve ser uma frase simples sem quebra de linha", action.hint.contains("\n"))

        assertTrue(view.showCheckButton)
        assertEquals("Procurar atualização", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `downloading state shows exact percentage when total is known and indeterminate when unknown`() {
        val known = presentUpdateState(
            UpdateCheckState.Downloading(sampleUpdate, bytesDownloaded = 420L, totalBytes = 1_000L),
            installedVersionName = "0.4.0",
        )
        assertEquals("Baixando… 42%", known.statusMessage)
        assertEquals(UpdateStatusTone.GRAY, known.statusTone)
        assertTrue(known.isChecking)
        assertEquals(0.42f, known.progressFraction!!, 0.0001f)
        assertNull(known.installAction)
        assertFalse(known.showCheckButton)

        val unknown = presentUpdateState(
            UpdateCheckState.Downloading(sampleUpdate, bytesDownloaded = 512L, totalBytes = null),
            installedVersionName = "0.4.0",
        )
        assertEquals("Baixando…", unknown.statusMessage)
        assertTrue(unknown.isChecking)
        assertNull(unknown.progressFraction)
        assertNull(unknown.installAction)
        assertFalse(unknown.showCheckButton)
    }

    @Test(timeout = 30_000)
    fun `verifying state shows checking file message with progress and hides buttons`() {
        val view = presentUpdateState(UpdateCheckState.Verifying(sampleUpdate), installedVersionName = "0.4.0")
        assertEquals("Conferindo o arquivo…", view.statusMessage)
        assertEquals(UpdateStatusTone.GRAY, view.statusTone)
        assertTrue(view.isChecking)
        assertNull(view.progressFraction)
        assertNull(view.installAction)
        assertFalse(view.showCheckButton)
    }

    @Test(timeout = 30_000)
    fun `needs permission state guides user to allow Salao em Dia to install updates`() {
        val view = presentUpdateState(UpdateCheckState.NeedsPermission(sampleUpdate), installedVersionName = "0.4.0")
        assertEquals("Falta uma permissão", view.statusMessage)
        assertEquals(UpdateStatusTone.ORANGE, view.statusTone)
        assertFalse(view.isChecking)

        val action = view.installAction
        assertNotNull(action)
        assertEquals("Falta uma permissão", action!!.title)
        assertTrue(action.hint.contains("Permita que o Salão em Dia instale atualizações"))
        assertEquals("Permitir atualizações", action.buttonLabel)
        assertEquals(UpdateActionKind.OPEN_PERMISSION, action.kind)
        assertTrue(view.showCheckButton)
        assertEquals("Procurar atualização", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `needs permission after still-denied resume shows clear guidance and keeps check button`() {
        val view = presentUpdateState(
            UpdateCheckState.NeedsPermission(sampleUpdate, permissionStillDenied = true),
            installedVersionName = "0.4.0",
        )
        assertEquals(UPDATE_PERMISSION_STILL_DENIED_MESSAGE, view.statusMessage)
        assertTrue(view.statusMessage.contains("A permissão ainda não foi liberada"))
        assertTrue(view.statusMessage.contains("Permitir desta fonte"))
        assertEquals(UpdateStatusTone.ORANGE, view.statusTone)
        assertFalse(view.isChecking)

        val action = view.installAction
        assertNotNull(action)
        assertEquals("Falta uma permissão", action!!.title)
        assertEquals("Permitir atualizações", action.buttonLabel)
        assertEquals(UpdateActionKind.OPEN_PERMISSION, action.kind)
        assertTrue(view.showCheckButton)
        assertEquals("Procurar atualização", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `awaiting confirmation prompts user to tap Atualizar on Android screen`() {
        val view = presentUpdateState(
            UpdateCheckState.AwaitingConfirmation(sampleUpdate),
            installedVersionName = "0.4.0",
        )
        assertEquals("Toque em Atualizar na tela do Android", view.statusMessage)
        assertEquals(UpdateStatusTone.ORANGE, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Tentar de novo", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `installed state shows green completion message`() {
        val view = presentUpdateState(UpdateCheckState.Installed(sampleUpdate), installedVersionName = "0.4.0")
        assertEquals("Atualização concluída.", view.statusMessage)
        assertEquals(UpdateStatusTone.GREEN, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
    }

    @Test(timeout = 30_000)
    fun `install failed states show Nao deu certo prefix and Tentar de novo button`() {
        for (reason in UpdateFailureReason.entries) {
            val view = presentUpdateState(
                UpdateCheckState.InstallFailed(reason, sampleUpdate),
                installedVersionName = "0.4.0",
            )
            assertTrue(
                "esperava prefixo 'Não deu certo: ' para $reason; veio '${view.statusMessage}'",
                view.statusMessage.startsWith("Não deu certo: "),
            )
            assertEquals(UpdateStatusTone.RED, view.statusTone)
            assertFalse(view.isChecking)
            assertNull(view.installAction)
            assertTrue(view.showCheckButton)
            assertEquals("Tentar de novo", view.checkButtonLabel)
            assertTrue(view.checkButtonEnabled)
        }
    }

    @Test(timeout = 30_000)
    fun `network failure shows friendly retry message and Tentar de novo button`() {
        val view = presentUpdateState(UpdateCheckState.Failed(UpdateErrorKind.NETWORK), installedVersionName = "0.4.0")
        assertEquals("Não deu para procurar agora. Confira a internet e tente de novo.", view.statusMessage)
        assertEquals(UpdateStatusTone.RED, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Tentar de novo", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `security rejection shows exact refusal message without technical jargon`() {
        val view = presentUpdateState(
            UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED),
            installedVersionName = "0.4.0",
        )
        assertEquals(
            "Esta atualização não passou na conferência de segurança e foi recusada.",
            view.statusMessage,
        )
        assertEquals(UpdateStatusTone.RED, view.statusTone)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Tentar de novo", view.checkButtonLabel)
    }

    @Test(timeout = 30_000)
    fun `expired check asks user to retry`() {
        val view = presentUpdateState(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED), installedVersionName = "0.4.0")
        assertEquals(UPDATE_EXPIRED_MESSAGE, view.statusMessage)
        assertEquals(UpdateStatusTone.RED, view.statusTone)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Tentar de novo", view.checkButtonLabel)
    }

    @Test(timeout = 30_000)
    fun `out of validity manifest shows neutral non-alarming message`() {
        val view = presentUpdateState(
            UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY),
            installedVersionName = "0.4.0",
        )
        assertEquals(
            "Não deu para confirmar a atualização agora. Tente mais tarde.",
            view.statusMessage,
        )
        assertEquals(UpdateStatusTone.GRAY, view.statusTone)
        assertFalse(view.isChecking)
        assertNull(view.installAction)
        assertTrue(view.showCheckButton)
        assertEquals("Tentar de novo", view.checkButtonLabel)
        assertTrue(view.checkButtonEnabled)
    }

    @Test(timeout = 30_000)
    fun `classifyUpdateError distinguishes validity window security rejections and network errors`() {
        assertEquals(
            UpdateErrorKind.OUT_OF_VALIDITY,
            classifyUpdateError(UpdateManifestValidityException()),
        )
        assertEquals(
            UpdateErrorKind.SECURITY_REJECTED,
            classifyUpdateError(IllegalArgumentException("Update manifest rejected")),
        )
        assertEquals(
            UpdateErrorKind.NETWORK,
            classifyUpdateError(IllegalArgumentException("Update endpoint unavailable")),
        )
        assertEquals(
            UpdateErrorKind.NETWORK,
            classifyUpdateError(IllegalArgumentException("Update deadline exceeded")),
        )
        assertEquals(
            UpdateErrorKind.NETWORK,
            classifyUpdateError(IllegalArgumentException("Manifest too large")),
        )
        assertEquals(
            UpdateErrorKind.NETWORK,
            classifyUpdateError(IOException("timeout")),
        )
        assertEquals(
            UpdateErrorKind.NETWORK,
            classifyUpdateError(RuntimeException("unexpected")),
        )
    }

    @Test(timeout = 30_000)
    fun `classifyDownloadFailure and classifyApkValidationFailure map each technical cause cleanly`() {
        assertEquals(
            UpdateFailureReason.INTEGRITY_FAILED,
            classifyDownloadFailure(UpdateDownloadException(UpdateDownloadFailure.HASH_MISMATCH, "hash")),
        )
        assertEquals(
            UpdateFailureReason.DOWNLOAD_TOO_LARGE,
            classifyDownloadFailure(UpdateDownloadException(UpdateDownloadFailure.TOO_LARGE, "big")),
        )
        assertEquals(
            UpdateFailureReason.DOWNLOAD_TIMEOUT,
            classifyDownloadFailure(UpdateDownloadException(UpdateDownloadFailure.TIMEOUT, "slow")),
        )
        assertEquals(
            UpdateFailureReason.DOWNLOAD_SECURITY,
            classifyDownloadFailure(UpdateDownloadException(UpdateDownloadFailure.TOO_MANY_REDIRECTS, "loops")),
        )
        assertEquals(
            UpdateFailureReason.DOWNLOAD_UNAVAILABLE,
            classifyDownloadFailure(UpdateDownloadException(UpdateDownloadFailure.HTTP_ERROR, "Unexpected HTTP status 404")),
        )
        assertTrue(
            formatInstallFailureMessage(UpdateFailureReason.DOWNLOAD_UNAVAILABLE)
                .contains("não está disponível"),
        )
        assertEquals(
            UpdateFailureReason.INVALID_PACKAGE,
            classifyApkValidationFailure(ApkValidationError.PACKAGE_MISMATCH),
        )
        assertTrue(
            formatInstallFailureMessage(UpdateFailureReason.INVALID_PACKAGE)
                .contains("não é do Salão em Dia"),
        )
        assertTrue(UPDATE_PRIVACY_NOTE.contains("do salão"))
        assertEquals(
            UpdateFailureReason.INVALID_PACKAGE,
            classifyApkValidationFailure(ApkValidationError.SIGNING_CERTIFICATE_MISMATCH),
        )
        assertEquals(
            UpdateFailureReason.INTEGRITY_FAILED,
            classifyApkValidationFailure(ApkValidationError.VERSION_NOT_NEWER),
        )
    }

    @Test(timeout = 30_000)
    fun `formatInstalledVersion trims blanks and falls back safely`() {
        assertEquals("0.4.0", formatInstalledVersion("0.4.0"))
        assertEquals("0.4.0", formatInstalledVersion("  0.4.0  "))
        assertEquals("—", formatInstalledVersion(""))
        assertEquals("—", formatInstalledVersion("   "))
    }

    @Test(timeout = 30_000)
    fun `isUpdateExpired treats exact expiration timestamp and later as expired`() {
        assertFalse(isUpdateExpired(sampleUpdate, nowEpochMs = 1_999L))
        assertTrue(isUpdateExpired(sampleUpdate, nowEpochMs = 2_000L))
        assertTrue(isUpdateExpired(sampleUpdate, nowEpochMs = 2_001L))
    }

    @Test(timeout = 30_000)
    fun `no state exposes technical jargon or browser references to the user`() {
        val forbidden = listOf("url", "chave", "assinatura", "sha", "manifesto", "apk", "bytes", "http", "navegador", "browser", "download")
        val states = buildList<UpdateCheckState> {
            add(UpdateCheckState.NotConfigured)
            add(UpdateCheckState.Idle)
            add(UpdateCheckState.Checking)
            add(UpdateCheckState.UpToDate)
            add(UpdateCheckState.Available(sampleUpdate))
            add(UpdateCheckState.Preparing(sampleUpdate))
            add(UpdateCheckState.Downloading(sampleUpdate, bytesDownloaded = 42, totalBytes = 100))
            add(UpdateCheckState.Downloading(sampleUpdate, bytesDownloaded = 42, totalBytes = null))
            add(UpdateCheckState.Verifying(sampleUpdate))
            add(UpdateCheckState.NeedsPermission(sampleUpdate))
            add(UpdateCheckState.NeedsPermission(sampleUpdate, permissionStillDenied = true))
            add(UpdateCheckState.AwaitingConfirmation(sampleUpdate))
            add(UpdateCheckState.Installed(sampleUpdate))
            add(UpdateCheckState.Failed(UpdateErrorKind.NETWORK))
            add(UpdateCheckState.Failed(UpdateErrorKind.SECURITY_REJECTED))
            add(UpdateCheckState.Failed(UpdateErrorKind.EXPIRED))
            add(UpdateCheckState.Failed(UpdateErrorKind.OUT_OF_VALIDITY))
            for (reason in UpdateFailureReason.entries) {
                add(UpdateCheckState.InstallFailed(reason, sampleUpdate))
            }
        }
        for (state in states) {
            val view = presentUpdateState(state, installedVersionName = "0.4.0")
            val texts = listOfNotNull(
                view.versionLabel,
                view.statusMessage,
                view.checkButtonLabel,
                view.installAction?.title,
                view.installAction?.hint,
                view.installAction?.buttonLabel,
                if (view.showPrivacyNote) UPDATE_PRIVACY_NOTE else null,
            )
            for (text in texts) {
                val lowered = text.lowercase()
                for (term in forbidden) {
                    assertFalse("termo proibido '$term' apareceu em '$text' ($state)", lowered.contains(term))
                }
            }
        }
        assertEquals(
            "Não deu certo: a internet falhou ao baixar a atualização.",
            formatInstallFailureMessage(UpdateFailureReason.DOWNLOAD_NETWORK),
        )
    }

    @Test(timeout = 30_000)
    fun `formatDownloadProgress avoids Long overflow on huge totals and handles bounds safely`() {
        val (fullMsg, fullFrac) = formatDownloadProgress(Long.MAX_VALUE, Long.MAX_VALUE)
        assertEquals("Baixando… 100%", fullMsg)
        assertEquals(1.0f, fullFrac!!, 0.0001f)

        val (almostMsg, almostFrac) = formatDownloadProgress(Long.MAX_VALUE - 1L, Long.MAX_VALUE)
        assertEquals("Baixando… 99%", almostMsg)
        assertEquals(0.99f, almostFrac!!, 0.0001f)

        val (halfMsg, halfFrac) = formatDownloadProgress(Long.MAX_VALUE / 2L, Long.MAX_VALUE)
        assertEquals("Baixando… 49%", halfMsg)
        assertEquals(0.49f, halfFrac!!, 0.0001f)

        val aboveFastPath = Long.MAX_VALUE / 100L + 1L
        val (aboveFullMsg, aboveFullFrac) = formatDownloadProgress(aboveFastPath, aboveFastPath)
        assertEquals("Baixando… 100%", aboveFullMsg)
        assertEquals(1.0f, aboveFullFrac!!, 0.0001f)

        val (aboveHalfMsg, aboveHalfFrac) = formatDownloadProgress(aboveFastPath, aboveFastPath * 2L)
        assertEquals("Baixando… 50%", aboveHalfMsg)
        assertEquals(0.50f, aboveHalfFrac!!, 0.0001f)

        val (aboveOneMsg, aboveOneFrac) = formatDownloadProgress(aboveFastPath, Long.MAX_VALUE)
        assertEquals("Baixando… 1%", aboveOneMsg)
        assertEquals(0.01f, aboveOneFrac!!, 0.0001f)

        val (smallMsg, smallFrac) = formatDownloadProgress(29L, 100L)
        assertEquals("Baixando… 29%", smallMsg)
        assertEquals(0.29f, smallFrac!!, 0.0001f)

        val (clampedOverMsg, clampedOverFrac) = formatDownloadProgress(Long.MAX_VALUE, 1_000L)
        assertEquals("Baixando… 100%", clampedOverMsg)
        assertEquals(1.0f, clampedOverFrac!!, 0.0001f)

        val (clampedNegMsg, clampedNegFrac) = formatDownloadProgress(-10L, Long.MAX_VALUE)
        assertEquals("Baixando… 0%", clampedNegMsg)
        assertEquals(0.0f, clampedNegFrac!!, 0.0001f)

        for (invalidTotal in listOf(null, 0L, -5L)) {
            val (indeterminateMsg, indeterminateFrac) = formatDownloadProgress(500L, invalidTotal)
            assertEquals("Baixando…", indeterminateMsg)
            assertNull(indeterminateFrac)
        }

        val downloadingFull = presentUpdateState(
            UpdateCheckState.Downloading(sampleUpdate, bytesDownloaded = Long.MAX_VALUE, totalBytes = Long.MAX_VALUE),
            installedVersionName = "0.4.0",
        )
        assertEquals("Baixando… 100%", downloadingFull.statusMessage)
        assertEquals(1.0f, downloadingFull.progressFraction!!, 0.0001f)
        assertTrue(downloadingFull.isChecking)

        val downloadingHalf = presentUpdateState(
            UpdateCheckState.Downloading(sampleUpdate, bytesDownloaded = Long.MAX_VALUE / 2L, totalBytes = Long.MAX_VALUE),
            installedVersionName = "0.4.0",
        )
        assertEquals("Baixando… 49%", downloadingHalf.statusMessage)
        assertEquals(0.49f, downloadingHalf.progressFraction!!, 0.0001f)
    }
}
