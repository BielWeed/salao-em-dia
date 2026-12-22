package com.barberflow.app.update

import com.barberflow.licensetool.UpdateKeyVault
import com.barberflow.licensetool.UpdateManifestPublisher
import com.barberflow.licensetool.UpdateManifestRequest
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Teste cruzado ponta a ponta: a chave e o `manifest.json` gerados pelo `:license-tool`
 * são aceitos diretamente pelo `UpdateConfiguration` + `UpdateVerifier` reais do app Android.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateManifestRoundTripTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test(timeout = 30_000)
    fun `manifest published by license-tool is accepted by app UpdateVerifier`() {
        val vaultDir = tempFolder.newFolder("cofre")
        val vault = UpdateKeyVault(vaultDir)
        val publicKeyBase64 = vault.create()

        val apkBytes = "barber-flow-release-apk-roundtrip".toByteArray(Charsets.UTF_8)
        val apkFile = File(tempFolder.root, "android-app-release.apk").apply { writeBytes(apkBytes) }
        val expectedSha256 = MessageDigest.getInstance("SHA-256").digest(apkBytes).toLowerHex()

        val metadataFile = File(tempFolder.root, "output-metadata.json").apply {
            writeText(
                """
                {
                  "version": 3,
                  "artifactType": { "type": "APK", "kind": "Directory" },
                  "applicationId": "com.barberflow.app",
                  "variantName": "release",
                  "elements": [
                    {
                      "type": "SINGLE",
                      "filters": [],
                      "attributes": [],
                      "versionCode": 6,
                      "versionName": "0.5.0",
                      "outputFile": "android-app-release.apk"
                    }
                  ],
                  "elementType": "File"
                }
                """.trimIndent(),
                Charsets.UTF_8,
            )
        }

        val outputFile = File(tempFolder.root, "manifest.json")
        val now = Instant.parse("2026-12-16T15:00:00Z")
        val downloadUrl = "https://github.com/BielWeed/bgod/releases/download/v0.5.0/android-app-release.apk"

        val published = UpdateManifestPublisher(vault, clock = { now }).publish(
            UpdateManifestRequest(
                apkFile = apkFile,
                metadataFile = metadataFile,
                downloadUrl = downloadUrl,
                outputFile = outputFile,
                validityDays = 180,
                firstPublication = true,
            ),
        )

        val manifestJson = outputFile.readText(Charsets.UTF_8)
        val config = UpdateConfiguration(
            manifestUrl = "https://raw.githubusercontent.com/BielWeed/bgod/main/atualizacao/manifest.json",
            publicKey = publicKeyBase64,
        )
        val verifier = UpdateVerifier(config)

        val verified = verifier.verify(
            envelope = manifestJson,
            packageName = "com.barberflow.app",
            currentVersion = 5,
            now = now.toEpochMilli(),
        )
        assertNotNull(verified)
        assertEquals(6, verified!!.versionCode)
        assertEquals("0.5.0", verified.versionName)
        assertEquals(downloadUrl, verified.downloadUrl)
        assertEquals(expectedSha256, verified.sha256)
        assertEquals(published.payload.expiresAt, verified.expiresAt)

        // Mesma versão já instalada: não é atualização.
        assertNull(
            verifier.verify(
                envelope = manifestJson,
                packageName = "com.barberflow.app",
                currentVersion = 6,
                now = now.toEpochMilli(),
            ),
        )

        // Depois de expirar: erro de validade (mensagem neutra), não erro de segurança.
        try {
            verifier.verify(
                envelope = manifestJson,
                packageName = "com.barberflow.app",
                currentVersion = 5,
                now = published.payload.expiresAt,
            )
            fail("Esperava UpdateManifestValidityException após expiresAt")
        } catch (e: UpdateManifestValidityException) {
            assertEquals(UpdateErrorKind.OUT_OF_VALIDITY, classifyUpdateError(e))
        }

        // Assinatura adulterada: rejeição de segurança.
        val tampered = Regex(""""signature"\s*:\s*"[^"]*"""").replace(manifestJson) {
            "\"signature\":\"" + Base64.getEncoder().encodeToString(ByteArray(70)) + "\""
        }
        try {
            verifier.verify(
                envelope = tampered,
                packageName = "com.barberflow.app",
                currentVersion = 5,
                now = now.toEpochMilli(),
            )
            fail("Esperava rejeição de segurança para assinatura adulterada")
        } catch (e: IllegalArgumentException) {
            assertFalse(e is UpdateManifestValidityException)
            assertEquals(UpdateErrorKind.SECURITY_REJECTED, classifyUpdateError(e))
        }
    }
}
